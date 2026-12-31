// SpotifyAndGroupTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import AuthenticationServices
import AVFoundation
import CloudKit
import Combine
import Contacts
import ContactsUI
import CoreHaptics
import CoreImage
import CoreLocation
import CryptoKit
import Darwin
import Foundation
import ImageIO
import MapKit
import MediaPlayer
import Metal
import PencilKit
import Synchronization
import SpotifyiOS
import Testing
import UIKit
@testable import Flashpaper

private nonisolated final class SpotifyFixtureProtocol: URLProtocol, @unchecked Sendable {
    static let commands = Mutex<[String]>([])
    static let privateSession = Mutex(false)
    static let playbackStatusOverride = Mutex<(status: Int, retryAfter: String?)?>(nil)
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        guard let url = request.url else { return }
        let status: Int
        let body: String
        var headers: [String: String]?
        if url.absoluteString == "https://accounts.spotify.com/api/token", request.httpMethod == "POST" {
            status = 200
            body = #"{"access_token":"mock","expires_in":3600,"refresh_token":"rotated"}"#
        } else if url.host == "api.spotify.com", request.value(forHTTPHeaderField: "Authorization") == "Bearer mock" {
            switch (request.httpMethod, url.path, url.query) {
            case ("GET", "/v1/me/player", nil):
                if let override = Self.playbackStatusOverride.withLock({ $0 }) {
                    status = override.status
                    if let retry = override.retryAfter { headers = ["Retry-After": retry] }
                    body = ""
                } else {
                    status = 200
                    let hidden = Self.privateSession.withLock { $0 }
                    body = """
                    {"device":{"id":"phone","is_private_session":\(hidden),"is_restricted":false},"is_playing":true,"progress_ms":10000,
                    "item":{"id":"11dFghVXANMlKmJXsNCbNl","name":"Example","duration_ms":180000,"type":"track",
                    "artists":[{"name":"Artist"}],"album":{"images":[]}}}
                    """
                }
            case ("PUT", "/v1/me/player/play", nil) where request.value(forHTTPHeaderField: "Content-Type") == "application/json":
                var bytes = request.httpBody ?? Data()
                if let stream = request.httpBodyStream {
                    stream.open()
                    defer { stream.close() }
                    var buffer = [UInt8](repeating: 0, count: 512)
                    let count = stream.read(&buffer, maxLength: buffer.count)
                    if count > 0 { bytes = Data(buffer.prefix(count)) }
                }
                let payload = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any]
                status = payload?["uris"] as? [String] == ["spotify:track:11dFghVXANMlKmJXsNCbNl"] ? 204 : 403
                if let ms = payload?["position_ms"] as? Int {
                    Self.commands.withLock { $0.append("start@\(ms)") }
                }
                body = ""
            case ("PUT", "/v1/me/player/pause", "device_id=phone"):
                Self.commands.withLock { $0.append("pause phone") }
                status = 204
                body = ""
            case ("PUT", "/v1/me/player/play", nil), ("PUT", "/v1/me/player/pause", nil),
                 ("PUT", "/v1/me/player/seek", "position_ms=5000"):
                status = 204
                body = ""
            default:
                status = 403
                body = ""
            }
        } else {
            status = 400
            body = ""
        }
        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil, headerFields: headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        if !body.isEmpty { client?.urlProtocol(self, didLoad: Data(body.utf8)) }
        client?.urlProtocolDidFinishLoading(self)
    }
}

/// Records App Remote connections without reaching the Spotify app.
private nonisolated final class FakeSpotifyRemote: SPTAppRemote, @unchecked Sendable {
    private let counts = Mutex((connects: 0, disconnects: 0))
    var connects: Int { counts.withLock { $0.connects } }
    var disconnects: Int { counts.withLock { $0.disconnects } }

    static func make() -> FakeSpotifyRemote {
        let configuration = SPTConfiguration(clientID: "fixture", redirectURL: URL(string: SpotifyAuthorization.redirect)!)
        return FakeSpotifyRemote(configuration: configuration, logLevel: .none)
    }

    override var isConnected: Bool { false }
    override var playerAPI: (any SPTAppRemotePlayerAPI)? { nil }
    override var imageAPI: (any SPTAppRemoteImageAPI)? { nil }
    override func connect() { counts.withLock { $0.connects += 1 } }
    override func disconnect() { counts.withLock { $0.disconnects += 1 } }
}

private nonisolated final class FakeSpotifyTrack: NSObject, SPTAppRemoteTrack, SPTAppRemoteArtist, SPTAppRemoteAlbum,
    @unchecked Sendable {
    let name: String
    let uri: String
    let duration: UInt = 180_000
    var artist: any SPTAppRemoteArtist { self }
    var album: any SPTAppRemoteAlbum { self }
    let isSaved = false
    let isEpisode = false
    let isPodcast = false
    let isAdvertisement = false
    let imageIdentifier = ""

    init(id: String, name: String) {
        self.name = name
        uri = "spotify:track:" + id
    }
}

private nonisolated final class FakeSpotifyState: NSObject, SPTAppRemotePlayerState, SPTAppRemotePlaybackRestrictions,
    SPTAppRemotePlaybackOptions, @unchecked Sendable {
    let track: any SPTAppRemoteTrack
    let playbackPosition = 1000
    let playbackSpeed: Float = 1
    let isPaused = false
    var playbackRestrictions: any SPTAppRemotePlaybackRestrictions { self }
    var playbackOptions: any SPTAppRemotePlaybackOptions { self }
    let contextTitle = ""
    let contextURI = URL(string: "spotify:fixture")!
    let canSkipNext = false
    let canSkipPrevious = false
    let canRepeatTrack = false
    let canRepeatContext = false
    let canToggleShuffle = false
    let canSeek = true
    let isShuffling = false
    let repeatMode = SPTAppRemotePlaybackOptionsRepeatMode.off

    init(id: String, name: String) {
        track = FakeSpotifyTrack(id: id, name: name)
    }
}

/// A browser sign-in that never calls its completion handler.
private final class SilentSpotifyWebLogin: SpotifyWebLogin {
    var presentationContextProvider: (any ASWebAuthenticationPresentationContextProviding)?
    private(set) var started = false
    private(set) var cancelled = false
    func start() -> Bool {
        started = true
        return true
    }
    func cancel() { cancelled = true }
}

private final class SpotifyBox<Value> {
    var value: Value
    init(_ value: Value) { self.value = value }
}

private func spotifyEventually(_ condition: () -> Bool) async throws {
    let deadline = ContinuousClock.now + .seconds(5)
    while !condition(), ContinuousClock.now < deadline {
        try await Task.sleep(for: .milliseconds(10))
    }
    try #require(condition())
}

@Suite("Spotify and music provider selection", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
@MainActor
struct SpotifyTests {
    private let id = "11dFghVXANMlKmJXsNCbNl"

    @Test func retryDelaysUseBoundedWholeSeconds() {
        #expect(SpotifyRetryPolicy.delay(from: nil) == 30)
        #expect(SpotifyRetryPolicy.delay(from: "0") == 0)
        #expect(SpotifyRetryPolicy.delay(from: " 12 ") == 12)
        #expect(SpotifyRetryPolicy.delay(from: "300") == 300)
        #expect(SpotifyRetryPolicy.delay(from: "301") == 300)
        #expect(SpotifyRetryPolicy.delay(from: String(repeating: "9", count: 400)) == 300)
        for invalid in ["", "-1", "+1", "1.5", "1e3", "NaN", "Wed, 21 Oct 2015 07:28:00 GMT"] {
            #expect(SpotifyRetryPolicy.delay(from: invalid) == 30)
        }
    }

    @Test func loginAttemptFinishesOnlyOnce() async throws {
        let expected = try #require(URL(string: "com.joeblau.flashpaper.spotify://callback?code=fixture"))
        let callback = try await withCheckedThrowingContinuation { continuation in
            let attempt = SpotifyLoginAttempt(continuation)
            attempt.finish(.success(expected))
            attempt.finish(.failure(SpotifyError.signIn))
        }
        #expect(callback == expected)
    }

    private func browserSignIn(cancel: (SpotifyClient, Task<Void, Error>) throws -> Void) async throws {
        try #require(!MusicProvider.spotifyInstalled)
        let scope = try #require(AccountScope(recordName: "_spotify_test"))
        let client = SpotifyClient(clientID: UUID().uuidString.replacingOccurrences(of: "-", with: ""), accountScope: scope)
        let session = SilentSpotifyWebLogin()
        client.makeWebLogin = { _, _ in session }
        let window = UIWindow()
        let connect = Task { try await client.connect(from: window) }
        try await spotifyEventually { session.started }
        #expect(client.isConnecting)
        try cancel(client, connect)
        // Without a callback from the session, the attempt itself must resume the caller.
        try await spotifyEventually { !client.isConnecting }
        await #expect(throws: CancellationError.self) { try await connect.value }
        #expect(session.cancelled)
        #expect(!client.isConnected)
    }

    @Test func cancellingBrowserSignInFinishesWithoutASessionCallback() async throws {
        try await browserSignIn { _, connect in connect.cancel() }
    }

    @Test func disconnectingFinishesAPendingBrowserSignIn() async throws {
        try await browserSignIn { client, _ in try client.disconnect() }
    }

    @Test func phonePlayerDelegateCallbacksReachListenersOnTheMainThread() async {
        let remote = FakeSpotifyRemote.make()
        let player = SpotifyPhonePlayer(remote: remote)
        let state = FakeSpotifyState(id: id, name: "Example")
        let stateOnMain = await withCheckedContinuation { continuation in
            var resumed = false
            player.watchPreview {
                guard !resumed else { return }
                resumed = true
                continuation.resume(returning: Thread.isMainThread)
            }
            Task.detached { player.playerStateDidChange(state) }
        }
        #expect(stateOnMain)
        let disconnectOnMain = await withCheckedContinuation { continuation in
            var resumed = false
            player.watchPreview {
                guard !resumed else { return }
                resumed = true
                continuation.resume(returning: Thread.isMainThread)
            }
            Task.detached { player.appRemote(remote, didDisconnectWithError: nil) }
        }
        #expect(disconnectOnMain)
        #expect(remote.disconnects == 1)
    }

    @Test func phonePlayerIgnoresAConnectionThatCompletesAfterStop() async throws {
        let remote = FakeSpotifyRemote.make()
        let player = SpotifyPhonePlayer(remote: remote)
        var events = 0
        player.start { _ in events += 1 }
        #expect(remote.connects == 1)
        player.send(.start(try #require(SpotifyTrackID(id))))
        player.stop()
        #expect(remote.disconnects == 1)
        Task.detached { player.appRemoteDidEstablishConnection(remote) }
        try await Task.sleep(for: .milliseconds(200))
        // A late connection must not subscribe, send the queued start or tear down again.
        #expect(remote.disconnects == 1)
        #expect(events == 0)
    }

    private func connectedSpotifyClient(
        account: String = "_spotify_test",
        monotonicNow: @escaping () -> ContinuousClock.Instant = { .now }
    ) throws -> (SpotifyClient, cleanup: () -> Void) {
        let scope = try #require(AccountScope(recordName: account))
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let key = SpotifyClient.refreshTokenKey(clientID: clientID, account: scope)
        let store = GenericPasswordStore()
        try store.storeKey(SymmetricKey(data: Data("fixture".utf8)), account: key)
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SpotifyFixtureProtocol.self]
        let client = SpotifyClient(clientID: clientID, configuration: config, accountScope: scope, monotonicNow: monotonicNow)
        return (client, {
            try? store.deleteKey(account: key)
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment) }
            Current.musicSyncSubject.send(originalSync)
        })
    }

    @Test func phonePlayerArrivingAfterThePanelLeavesIsStoppedUnstarted() async throws {
        let (client, cleanup) = try connectedSpotifyClient()
        defer { cleanup() }
        // A preview keeps the request alive after the panel leaves its window.
        client.beginPreview(try #require(SpotifyTrackID(id)), device: nil)
        defer { client.releasePreview() }
        let pending = SpotifyBox<CheckedContinuation<SpotifyPhonePlayer?, Never>?>(nil)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client, phonePlayer: {
            await withCheckedContinuation { pending.value = $0 }
        })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        defer { window.isHidden = true }
        window.addSubview(panel)
        try await spotifyEventually { pending.value != nil }
        panel.removeFromSuperview()
        let remote = FakeSpotifyRemote.make()
        pending.value?.resume(returning: SpotifyPhonePlayer(remote: remote))
        try await spotifyEventually { remote.disconnects > 0 }
        #expect(remote.connects == 0)
    }

    @Test func eventsFromAReplacedPhonePlayerAreIgnored() async throws {
        let (client, cleanup) = try connectedSpotifyClient()
        defer { cleanup() }
        let remotes = [FakeSpotifyRemote.make(), FakeSpotifyRemote.make()]
        let players = remotes.map(SpotifyPhonePlayer.init(remote:))
        let queue = SpotifyBox(players)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client, phonePlayer: {
            queue.value.isEmpty ? nil : queue.value.removeFirst()
        })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        defer {
            panel.removeFromSuperview()
            players.forEach { $0.stop() }
            window.isHidden = true
        }
        window.addSubview(panel)
        try await spotifyEventually { remotes[0].connects == 1 }
        // The panel drops the first player and asks for a new one.
        panel.receive(.unavailable)
        panel.useNowPlaying()
        try await spotifyEventually { remotes[1].connects == 1 }
        players[0].playerStateDidChange(FakeSpotifyState(id: "4uLU6hMCjMI75M1A2tKUQC", name: "Stale"))
        try await Task.sleep(for: .milliseconds(200))
        #expect(panel.title.text != "Stale")
        players[1].playerStateDidChange(FakeSpotifyState(id: id, name: "Fresh"))
        try await spotifyEventually { panel.title.text == "Fresh" }
    }

    @Test func phonePlayerSongsAreNotSharedDuringPrivateSessions() async throws {
        let (client, cleanup) = try connectedSpotifyClient()
        defer {
            SpotifyFixtureProtocol.privateSession.withLock { $0 = false }
            cleanup()
        }
        SpotifyFixtureProtocol.privateSession.withLock { $0 = true }
        let shared = "4uLU6hMCjMI75M1A2tKUQC"
        MusicProvider.attach(SpotifyTrack(id: try #require(SpotifyTrackID(shared)), title: "Shared", artist: nil,
                                          artworkURL: nil))
        let remote = FakeSpotifyRemote.make()
        let player = SpotifyPhonePlayer(remote: remote)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client, phonePlayer: { player })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        defer {
            panel.removeFromSuperview()
            player.stop()
            window.isHidden = true
        }
        window.addSubview(panel)
        try await spotifyEventually { remote.connects == 1 }
        player.playerStateDidChange(FakeSpotifyState(id: id, name: "Private song"))
        // Catch the phone state as soon as it is shown, before the Web API answers.
        for _ in 0 ..< 1000 where panel.title.text != "Private song" { await Task.yield() }
        try #require(panel.title.text == "Private song")
        // App Remote doesn't say whether the session is private, so nothing new is shared yet.
        #expect(MusicProvider.attachedSpotify?.id.value == shared)
        try await spotifyEventually { panel.title.text == "Not Playing" }
        #expect(MusicProvider.attachedSpotify == nil)
        #expect(!panel.toggle.isEnabled)

        // Once the Web API reports a normal session, the phone song is shared again.
        SpotifyFixtureProtocol.privateSession.withLock { $0 = false }
        MusicProvider.attach(SpotifyTrack(id: try #require(SpotifyTrackID(shared)), title: "Shared", artist: nil,
                                          artworkURL: nil))
        let next = "0VjIjW4GlUZAMYd2vXMi3b"
        player.playerStateDidChange(FakeSpotifyState(id: next, name: "Public song"))
        try await spotifyEventually { MusicProvider.attachedSpotify?.id.value == next }
        #expect(panel.title.text == "Public song")
    }

    @Test func playerUpdatesArriveOnTheMainActor() async {
        let onMain = await withCheckedContinuation { continuation in
            Task.detached {
                SpotifyMainActor.deliver {
                    continuation.resume(returning: Thread.isMainThread)
                }
            }
        }
        #expect(onMain)
    }

    @Test func onlyTheLatestPhonePlaybackRequestIsCurrent() {
        var request = SpotifyPlaybackRequest()
        let stale = request.begin()
        let current = request.begin()
        #expect(!request.isCurrent(stale))
        #expect(request.isCurrent(current))
        request.invalidate()
        #expect(!request.isCurrent(current))
    }

    @Test func providerSelectionRespectsOverridesAndPlayback() {
        func choose(_ selection: MusicProvider, apple: Bool, spotify: Bool, installed: Bool = true) -> MusicProvider {
            selection.resolve(applePlaying: apple, spotifyConnected: spotify,
                              appleInstalled: installed, spotifyInstalled: true)
        }
        #expect(choose(.automatic, apple: true, spotify: true) == .appleMusic)
        #expect(choose(.automatic, apple: false, spotify: true) == .spotify)
        #expect(choose(.automatic, apple: false, spotify: false) == .appleMusic)
        #expect(choose(.automatic, apple: false, spotify: false, installed: false) == .spotify)
        #expect(choose(.appleMusic, apple: false, spotify: true) == .appleMusic)
        #expect(choose(.spotify, apple: true, spotify: false) == .spotify)
        #expect(MusicProvider.appleMusic.icon != nil && MusicProvider.spotify.icon != nil)
        #expect(SpotifyClient.shared.isConfigured)
    }

    @Test func unverifiedPhoneTrackCannotBeManuallySharedAnd204ClearsStaleAttachment() async throws {
        let (client, cleanup) = try connectedSpotifyClient()
        defer {
            SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = nil }
            cleanup()
        }
        SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = (204, nil) }
        let shared = "4uLU6hMCjMI75M1A2tKUQC"
        MusicProvider.attach(SpotifyTrack(id: try #require(SpotifyTrackID(shared)), title: "Old Song", artist: nil, artworkURL: nil))
        let remote = FakeSpotifyRemote.make()
        let player = SpotifyPhonePlayer(remote: remote)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client, phonePlayer: { player })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        defer {
            panel.removeFromSuperview()
            player.stop()
            window.isHidden = true
        }
        window.addSubview(panel)
        try await spotifyEventually { remote.connects == 1 }
        player.playerStateDidChange(FakeSpotifyState(id: id, name: "Unverified Song"))
        for _ in 0 ..< 1000 where panel.title.text != "Unverified Song" { await Task.yield() }
        // While privacy check is pending, toggle must be disabled and programmatic selectTrack must refuse to attach.
        #expect(!panel.toggle.isEnabled)
        panel.toggle.isOn = true
        panel.toggle.sendActions(for: .valueChanged)
        #expect(MusicProvider.attachedSpotify?.id.value != id)
        // Once HTTP 204 arrives, unverified phone track is hidden and stale prior attachment is cleared.
        try await spotifyEventually { MusicProvider.attachedSpotify == nil && panel.title.text == "Not Playing" }
        #expect(!panel.toggle.isEnabled)
    }

    @Test func spotifyClientIsolatesTokensPerAccountAndTracksBackoffMonotonically() async throws {
        let clock = SpotifyBox(ContinuousClock.now)
        let (client, cleanup) = try connectedSpotifyClient(account: "_acctA", monotonicNow: { clock.value })
        defer {
            SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = nil }
            cleanup()
        }
        #expect(client.isConnected)

        // HTTP 429 uses monotonic clock and clears on account switch.
        SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = (429, "10") }
        await #expect(throws: SpotifyError.busy) { _ = try await client.playback() }
        SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = nil }
        await #expect(throws: SpotifyError.busy) { _ = try await client.playback() }
        clock.value = clock.value + .seconds(11)
        let state = try await client.playback()
        #expect(state?.track?.id.value == id)

        // Switching to Account B clears Account A's tokens, retry cooldown, and attached track.
        MusicProvider.attach(SpotifyTrack(id: try #require(SpotifyTrackID(id)), title: "A", artist: nil, artworkURL: nil))
        SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = (429, "200") }
        await #expect(throws: SpotifyError.busy) { _ = try await client.playback() }
        SpotifyFixtureProtocol.playbackStatusOverride.withLock { $0 = nil }
        client.switchAccount(to: "_acctB")
        #expect(!client.isConnected)
        #expect(MusicProvider.attachedSpotify == nil)
        // Switching back to Account A restores Account A's scoped Keychain token with retryAfter cleared.
        client.switchAccount(to: "_acctA")
        #expect(client.isConnected)
        let restored = try await client.playback()
        #expect(restored?.track?.id.value == id)
        // Unscoped nil account refuses connection.
        client.switchAccount(to: nil)
        #expect(!client.isConnected)
    }

    @Test func refreshAndRemoteControlsUseOnlyTheConnectedAccount() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SpotifyFixtureProtocol.self]
        let scope = try #require(AccountScope(recordName: "_spotify_test"))
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let key = SpotifyClient.refreshTokenKey(clientID: clientID, account: scope)
        let store = GenericPasswordStore()
        try store.storeKey(SymmetricKey(data: Data("fixture".utf8)), account: key)
        defer { try? store.deleteKey(account: key) }
        let client = SpotifyClient(clientID: clientID, configuration: config, accountScope: scope)
        #expect(client.isConnected)
        let playback = try await client.playback()
        #expect(playback?.track?.artist == "Artist")
        #expect(playback?.track?.id.value == id)
        let rotated: SymmetricKey? = try store.readKey(account: key)
        #expect(rotated?.rawRepresentation == Data("rotated".utf8))
        try await client.send(.pause)
        try await client.send(.seek(5000))
        try await client.send(.play)
        let selected = try #require(SpotifyTrackID(id))
        try await client.send(.start(selected))
        let different = try #require(SpotifyTrackID("4uLU6hMCjMI75M1A2tKUQC"))
        await #expect(throws: SpotifyError.restricted) { try await client.send(.start(different)) }
        #expect(client.isConnected)
        await #expect(throws: SpotifyError.restricted) { try await client.send(.seek(7000)) }
        try client.disconnect()
        #expect(!client.isConnected)
        let deleted: SymmetricKey? = try store.readKey(account: key)
        #expect(deleted == nil)
        await #expect(throws: SpotifyError.signIn) { try await client.send(.pause) }
    }

    @Test func restoredAccountStaysConnectedWithoutPlaybackAndUpdatesBothViewsOnDisconnect() throws {
        let scope = try #require(AccountScope(recordName: "_spotify_test"))
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let key = SpotifyClient.refreshTokenKey(clientID: clientID, account: scope)
        let store = GenericPasswordStore()
        try store.storeKey(SymmetricKey(data: Data("saved".utf8)), account: key)
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        defer {
            try? store.deleteKey(account: key)
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        let client = SpotifyClient(clientID: clientID, accountScope: scope)
        let settings = MusicSettingsViewController(client: client)
        settings.loadViewIfNeeded()
        let status = IndexPath(row: 0, section: 1)
        func accountText() -> String? {
            let row = settings.tableView(settings.tableView, cellForRowAt: status)
            return (row.contentConfiguration as? UIListContentConfiguration)?.text
        }
        #expect(accountText() == "Connected")
        settings.tableView(settings.tableView, didSelectRowAt: status)
        #expect(client.isConnected)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
        panel.receive(.state(nil, canSeek: false))
        let connected = try #require(panel.descendant(UILabel.self, label: "Spotify connected"))
        #expect(!connected.isHidden)
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") == nil)
        let track = SpotifyTrack(id: try #require(SpotifyTrackID(id)), title: "National Treasures", artist: nil, artworkURL: nil)
        MusicProvider.attach(track)
        panel.receive(.state(nil, canSeek: false))
        #expect(MusicProvider.attachedSpotify == nil)
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") == nil)
        #expect(!connected.isHidden)
        try client.disconnect()
        #expect(connected.isHidden)
        #expect(accountText() == "Connect Spotify")
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") != nil)
    }

    @Test func spotifyAuthorizationRoutesOnlyToTheRegisteredCallback() {
        let callback = SpotifyAuthorization.redirect
        #expect(SpotifyPhoneLogin.isCallback(URL(string: callback + "?code=example&state=example")!))
        #expect(!SpotifyPhoneLogin.isCallback(URL(string: callback + ".invalid?code=example")!))
        #expect(!SpotifyPhoneLogin.isCallback(URL(string: callback + "/other")!))
        #expect(!SpotifyPhoneLogin.isCallback(URL(string: "https://example.com/callback")!))
    }

    @Test func automaticOffersSpotifyForOtherAudioOnlyWhenInstalled() {
        for installed in [false, true] {
            let choice = MusicProvider.automatic.resolve(applePlaying: false, spotifyConnected: false,
                                                         appleInstalled: true, spotifyInstalled: installed,
                                                         otherAudioPlaying: true)
            #expect(choice == (installed ? MusicProvider.spotify : .appleMusic))
        }
        #expect(MusicProvider.automatic.resolve(applePlaying: true, spotifyConnected: true,
                                               appleInstalled: true, spotifyInstalled: true, otherAudioPlaying: true) == .appleMusic)
    }

    @Test func nowPlayingFollowsTrackChangesOnlyWhenSharing() throws {
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        defer {
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        let client = SpotifyClient(clientID: UUID().uuidString.replacingOccurrences(of: "-", with: ""))
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
        panel.frame.size.width = 375
        panel.layoutIfNeeded()
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") != nil)
        func state(_ track: String, playing: Bool) -> SpotifyPlayback {
            SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                            item: .init(id: track, name: track, type: "track", duration_ms: 140000,
                                        artists: [.init(name: "Singer")], album: nil),
                            progress_ms: 34000, is_playing: playing)
        }
        let first = state(id, playing: true)
        panel.receive(.state(first, canSeek: true))
        let toggle = try #require(panel.descendant(UISwitch.self, label: L10n.titleMusicSync))
        let slider = try #require(panel.descendant(UISlider.self, label: "Spotify song position"))
        #expect(panel.descendant(UIButton.self, label: "Pause") != nil)
        #expect(slider.value == 34 && slider.isEnabled)
        #expect(toggle.isEnabled && !toggle.isOn)
        #expect(MusicProvider.attachedSpotify == nil)
        toggle.isOn = true
        toggle.sendActions(for: .valueChanged)
        #expect(MusicProvider.attachedSpotify?.id.value == id)
        let next = state("4uLU6hMCjMI75M1A2tKUQC", playing: false)
        panel.receive(.state(next, canSeek: false))
        #expect(panel.descendant(UIButton.self, label: "Play") != nil)
        #expect(!slider.isEnabled)
        #expect(MusicProvider.attachedSpotify?.id == next.track?.id)
        panel.receive(.state(nil, canSeek: false))
        #expect(!toggle.isEnabled && MusicProvider.attachedSpotify == nil)
        panel.receive(.state(next, canSeek: true))
        #expect(MusicProvider.attachedSpotify == nil && !toggle.isOn)
    }

    @Test func nowPlayingUsesLiveArtworkAndPlaybackControls() throws {
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        defer {
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        let panel = SpotifyMusicView(keyboardHeight: 347, client: SpotifyClient(clientID: ""))
        let options = try #require(panel.descendant(UIButton.self, label: "Spotify options"))
        let playing = SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                                      item: .init(id: id, name: "Live song", type: "track", duration_ms: 120000,
                                                  artists: [.init(name: "Live artist")], album: nil),
                                      progress_ms: 21000, is_playing: true)
        panel.receive(.state(playing, canSeek: true))
        #expect(panel.title.text == "Live song" && panel.artist.text == "Live artist")
        #expect(!panel.toggle.isOn && MusicProvider.attachedSpotify == nil)
        panel.toggle.isOn = true
        panel.toggle.sendActions(for: .valueChanged)
        panel.receive(.state(playing, canSeek: false))
        let cover = try #require(UIImage(systemName: "music.note"))
        panel.receive(.artwork(try #require(SpotifyTrackID(id)), cover))
        #expect(panel.title.text == "Live song" && panel.artist.text == "Live artist")
        #expect(options.menu?.children.map(\.title) == ["Add Audio File"])
        #expect(MusicProvider.attachedSpotify?.id.value == id)
        #expect(panel.cover.image === cover)
        #expect(!panel.scrubber.isEnabled && panel.scrubber.value == 21)
        #expect(panel.toggle.isOn)
        panel.receive(.state(nil, canSeek: false))
        #expect(MusicProvider.attachedSpotify == nil && !panel.toggle.isOn)
    }

    @Test func attachedNowPlayingKeepsCreditsAndPreviewsFromTheChosenPosition() async throws {
        let scope = try #require(AccountScope(recordName: "_spotify_test"))
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let store = GenericPasswordStore()
        let key = SpotifyClient.refreshTokenKey(clientID: clientID, account: scope)
        try store.storeKey(SymmetricKey(data: Data("fixture".utf8)), account: key)
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        defer {
            try? store.deleteKey(account: key)
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        SpotifyFixtureProtocol.commands.withLock { $0.removeAll() }
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SpotifyFixtureProtocol.self]
        let client = SpotifyClient(clientID: clientID, configuration: config, accountScope: scope)
        let track = SpotifyTrack(id: try #require(SpotifyTrackID(id)), title: "Example", artist: "Singer, Guest",
                                 artworkURL: nil, durationMS: 180000)
        MusicProvider.attach(track)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
        panel.frame.size.width = 420
        #expect(panel.options.menu?.children.map(\.title) == ["Refresh Now Playing", "Add Audio File"])
        let snapshot = MovieMetadataSnapshot.capture(group: "Test")
        #expect(snapshot.music?.title == "Example")
        #expect(snapshot.music?.artist == "Singer, Guest")
        #expect(snapshot.music?.clip == nil)
        #expect(panel.heading.text == L10n.titleMusicSync)
        #expect(panel.artist.text == "Singer, Guest")
        panel.layoutIfNeeded()
        let apple = MusicPlaybackView(keyboardHeight: 347, player: PreviewPlayer())
        apple.frame = panel.frame
        apple.configure(artwork: nil, title: "Example", artist: "Singer, Guest", position: 0, duration: 180)
        apple.layoutIfNeeded()
        for (lhs, rhs) in [(panel.cover, apple.cover), (panel.playPause, apple.playPause),
                           (panel.rewind, apple.rewind), (panel.scrubber, apple.scrubber)] as [(UIView, UIView)] {
            let rect = lhs.convert(lhs.bounds, to: panel)
            #expect(rect == rhs.convert(rhs.bounds, to: apple))
            #expect(rect.height >= 44 && rect.width >= 44)
        }
        let slider = panel.scrubber
        #expect(slider.isEnabled && slider.maximumValue == 180)
        slider.value = 26
        slider.sendActions(for: .valueChanged)
        panel.rewind.sendActions(for: .touchUpInside)
        #expect(slider.accessibilityValue == "0:21 of 3:00")
        slider.sendActions(for: .touchDown)
        slider.value = 44
        slider.sendActions(for: .valueChanged)
        slider.sendActions(for: .touchCancel)
        #expect(slider.value == 21)
        #expect(client.previewID == nil)
        panel.playPause.sendActions(for: .touchUpInside)
        var deadline = ContinuousClock.now + .seconds(10)
        while !panel.playPause.isSelected, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(client.previewID?.value == id)
        #expect(panel.playPause.isSelected)
        client.finishPreview()
        client.finishPreview()
        deadline = ContinuousClock.now + .seconds(10)
        while SpotifyFixtureProtocol.commands.withLock({ $0.count }) < 2, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let commands = SpotifyFixtureProtocol.commands.withLock { $0 }
        #expect(commands == ["start@21000", "pause phone"])
        #expect(client.previewID == nil)
    }

    @Test func spotifyProgressStopsWhenThePanelLeavesItsWindow() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        defer { window.isHidden = true }
        let panel = SpotifyMusicView(keyboardHeight: 347, client: SpotifyClient(clientID: ""))
        window.addSubview(panel)
        panel.receive(.state(SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                                            item: .init(id: id, name: "Live", type: "track", duration_ms: 120000,
                                                        artists: nil, album: nil),
                                            progress_ms: 1000, is_playing: true), canSeek: true))
        panel.removeFromSuperview()
        let position = panel.scrubber.value
        try await Task.sleep(for: .milliseconds(650))
        #expect(panel.scrubber.value == position)
    }

    @Test func externalTrackChangesEndPreviewOwnershipAndCancelScrubs() throws {
        let client = SpotifyClient(clientID: "")
        let panel = SpotifyMusicView(keyboardHeight: 328, client: client)
        let first = try #require(SpotifyTrackID(id))
        func state(_ id: String) -> SpotifyPlayback {
            SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                            item: .init(id: id, name: "Title", type: "track", duration_ms: 72000,
                                        artists: [.init(name: "Artist")], album: nil),
                            progress_ms: 2300, is_playing: true)
        }
        panel.receive(.state(state(id), canSeek: true))
        #expect(client.previewID == nil)
        client.beginPreview(first, device: nil)
        panel.scrubber.sendActions(for: .touchDown)
        panel.scrubber.value = 40
        panel.scrubber.sendActions(for: .valueChanged)
        panel.receive(.state(state("4uLU6hMCjMI75M1A2tKUQC"), canSeek: true))
        panel.scrubber.sendActions(for: .touchUpInside)
        #expect(panel.scrubber.value == 2.3)
        #expect(client.previewID == nil)
    }

    @Test func onlySpotifyTrackLinksAreAccepted() throws {
        let track = try #require(SpotifyTrackID(id))
        for link in ["spotify:track:\(id)", "https://open.spotify.com/track/\(id)?si=ignored",
                     "https://open.spotify.com/intl-es/track/\(id)"] {
            #expect(SpotifyTrackID(link: link) == track)
        }
        for link in ["spotify:track:1", "spotify:track:\(id)/", "https://open.spotify.com/artist/\(id)",
                     "https://open.spotify.com@evil.example/track/\(id)", "https://open.spotify.com.evil.example/track/\(id)"] {
            #expect(SpotifyTrackID(link: link) == nil)
        }
        #expect(PlaybackSong(title: "Song", artist: nil, songID: "spotify:track:invalid") == nil)
    }

    @Test func spotifySignInVerifiesTheCallbackAndPKCE() throws {
        let challenge = SpotifyAuthorization.challenge(for: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        #expect(challenge == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
        let auth = SpotifyAuthorization(clientID: "public-client")
        let redirect = SpotifyAuthorization.redirect
        let valid = try #require(URL(string: "\(redirect)?state=\(auth.state)&code=valid"))
        #expect(try auth.code(from: valid) == "valid")
        for link in ["\(redirect)?state=invalid&code=valid", "\(redirect)?state=\(auth.state)&error=access_denied",
                     "\(redirect)/different?state=\(auth.state)&code=valid"] {
            let callback = try #require(URL(string: link))
            #expect(throws: SpotifyError.self) { try auth.code(from: callback) }
        }
        let request = SpotifyAuthorization.tokenRequest(["code": "test+code&more"])
        #expect(request.httpBody == Data("code=test%2Bcode%26more".utf8))
    }

    @Test func privateListeningAndNonMusicAreExcluded() throws {
        func track(_ kind: String, hidden: Bool) throws -> SpotifyTrack? {
            let response = """
            {"device":{"is_private_session":\(hidden),"is_restricted":false},"is_playing":true,"progress_ms":5000,
            "item":{"id":"\(id)","name":"Example","duration_ms":180000,"type":"\(kind)",
            "artists":[{"name":"One"},{"name":"Two"}],"album":{"images":[]}}}
            """
            return try JSONDecoder().decode(SpotifyPlayback.self, from: Data(response.utf8)).track
        }
        #expect(try track("track", hidden: false)?.artist == "One, Two")
        #expect(try track("track", hidden: true) == nil)
        #expect(try track("episode", hidden: false) == nil)
    }

    @Test func songLinkSurvivesMovieExportWithoutStartingAppleMusic() async throws {
        let track = SpotifyTrack(id: try #require(SpotifyTrackID(id)), title: "Example", artist: "Artist", artworkURL: nil)
        let original = MusicProvider.preference
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let movie: MovieMetadataSnapshot
        do {
            defer {
                MusicProvider.preference = original
                if let attachment { MusicProvider.attach(attachment) }
                Current.musicSyncSubject.send(originalSync)
            }
            MusicProvider.preference = .spotify
            MusicProvider.attach(track)
            movie = MovieMetadataSnapshot.capture(group: "Example")
            #expect(movie.music?.clip == nil && !movie.syncsAppleMusic)
            #expect(!MusicProvider.syncsAppleMusic)
            MusicProvider.preference = .appleMusic
            #expect(!Current.musicSyncSubject.value && MusicProvider.attachedSpotify == nil)
        }
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mov")
        defer { try? FileManager.default.removeItem(at: file) }
        try await writeSyntheticPortraitMovie(to: file, metadata: movie.items)
        let items = try await AVURLAsset(url: file).load(.metadata)
        let parsed = await items.loadPlaybackMetadata()
        #expect(parsed.songId == track.id.uri)
        #expect(parsed.title == track.title && parsed.artist == track.artist)
        let song = try #require(PlaybackSong(title: parsed.title, artist: parsed.artist, songID: parsed.songId))
        #expect(song.musicURL == track.id.url)
    }

    @Test func spotifyCardUsesKeyboardHeightAndExplicitSharing() throws {
        let panel = SpotifyMusicView(keyboardHeight: 328, client: SpotifyClient(clientID: ""))
        panel.frame.size.width = 375
        panel.layoutIfNeeded()
        #expect(panel.bounds.height == 328)
        let toggle = try #require(panel.descendant(UISwitch.self, label: L10n.titleMusicSync))
        #expect(!toggle.isOn && !toggle.isEnabled)
        #expect(panel.descendant(UIPasteControl.self) == nil)
        let options = try #require(panel.descendant(UIButton.self, label: "Spotify options"))
        #expect(options.showsMenuAsPrimaryAction)
        #expect(panel.pasteConfiguration == nil)
        #expect(options.menu?.children.map(\.title) == ["Add Audio File"])
        #expect(!toggle.isOn)
    }
}

@Suite("Group icons", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct GroupIconTests {
    @Test(arguments: [false, true])
    func memberTilesFillRowsInOrderAndLeaveUnusedSlotsEmpty(thumbnail: Bool) throws {
        let red = makeSolidImage(size: CGSize(width: 6, height: 4), color: .red)
        let green = makeSolidImage(size: CGSize(width: 4, height: 6), color: .green)
        let pixel = try #require(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                          space: CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        let bytes = try #require(pixel.data).assumingMemoryBound(to: UInt8.self)
        for (count, side) in [(1, 1), (2, 2), (3, 2), (4, 2), (5, 3), (6, 3), (9, 3), (10, 4), (16, 4)] {
            #expect(GroupMemberGrid.columns(for: count) == side)
            let people = (0..<count).map { GroupMemberGrid.Portrait(photo: $0.isMultiple(of: 2) ? red : green) }
            let image = try #require(GroupIcon(mark: .members).image(members: people, thumbnail: thumbnail).cgImage)
            #expect(image.width == (thumbnail ? 144 : 512))
            let width = CGFloat(image.width) / CGFloat(side)
            let height = width
            for slot in 0..<(side * side) {
                let center = CGRect(x: (CGFloat(slot % side) + 0.5) * width,
                                    y: (CGFloat(slot / side) + 0.5) * height, width: 1, height: 1)
                let sample = try #require(image.cropping(to: center))
                pixel.draw(sample, in: CGRect(x: 0, y: 0, width: 1, height: 1))
                if slot < count {
                    let channel = bytes[slot % 2]
                    let fade = thumbnail ? 0 : max(0, (center.minY / CGFloat(image.height) - 0.58) / 0.42)
                    let expected = 255 * (1 - 0.72 * fade)
                    #expect(abs(CGFloat(channel) - expected) < 12, "Missing portrait or incorrect gradient in slot \(slot) of \(count)")
                } else {
                    #expect(bytes[0] < 80 && bytes[1] < 80 && bytes[2] < 80)
                }
            }
        }
    }

    @Test func memberGridSizesUseOnlyTheOtherPeopleInTheGroup() {
        let members = (0..<18).map { index in
            GroupMemberGrid.Member(id: CKRecord.ID(recordName: "person-\(index)"),
                                   isOwner: index == 0, accepted: true, name: nil)
        }
        for (count, side) in [(1, 1), (2, 1), (3, 2), (5, 2), (6, 3), (10, 3), (11, 4), (16, 4), (17, 4), (18, 4)] {
            let group = Array(members.prefix(count))
            for viewer in group.compactMap(\.id) {
                let visible = GroupMemberGrid.roster(group, excluding: viewer)
                #expect(!visible.contains { $0.id == viewer })
                #expect(visible.count == min(count - 1, 16))
                #expect(GroupMemberGrid.roster(group, excluding: viewer, limit: .max).count == count - 1)
                #expect(GroupMemberGrid.columns(for: visible.count) == side)
            }
        }
    }

    @Test func memberRosterKeepsOwnerFirstAndSkipsPendingAndDuplicateParticipants() {
        func member(_ name: String, owner: Bool = false, accepted: Bool = true) -> GroupMemberGrid.Member {
            .init(id: CKRecord.ID(recordName: name), isOwner: owner, accepted: accepted, name: name)
        }
        let people = [member("b"), member("z", owner: true, accepted: false), member("a"),
                      member("b"), member("invited", accepted: false), member(CKCurrentUserDefaultName)]
        let viewer = CKRecord.ID(recordName: "b")
        #expect(GroupMemberGrid.roster(people, excluding: viewer).map(\.name) == ["z", "a"])
        let other = CKRecord.ID(recordName: "a")
        #expect(GroupMemberGrid.roster(people.reversed(), excluding: other).map(\.name) == ["z", "b"])
    }

    @Test func memberPortraitUsesProfileAssetWithNameAndAnonymousFallbacks() throws {
        let alias = CKRecord(recordType: .userAlias)
        alias[UserAliasKey.name] = "Alex Lee"
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let photo = makeSolidImage(size: CGSize(width: 8, height: 8), color: .red)
        try #require(photo.pngData()).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        alias[UserAliasKey.avatar] = CKAsset(fileURL: url)
        let portrait = GroupMemberGrid.Portrait(alias: alias, fallback: "Alex")
        #expect(portrait.name == "Alex Lee")
        #expect(portrait.photo?.size == photo.size)
        let blank = CKRecord(recordType: .userAlias)
        blank[UserAliasKey.name] = ProfileName.placeholder
        #expect(CKContainer.preferredAlias(blank, over: alias) === alias)
        #expect(CKContainer.preferredAlias(alias, over: blank) === alias)
        let nameOnly = CKRecord(recordType: .userAlias)
        nameOnly[UserAliasKey.name] = "Alex Lee"
        #expect(CKContainer.preferredAlias(nameOnly, over: alias) === alias)
        #expect(CKContainer.preferredAlias(alias, over: nameOnly) === alias)
        alias[UserAliasKey.avatar] = nil
        alias[UserAliasKey.name] = ProfileName.placeholder
        let fallback = GroupMemberGrid.Portrait(alias: alias, fallback: "Alex")
        #expect(fallback.name == "Alex" && fallback.photo == nil)
        let anonymous = GroupMemberGrid.Portrait(alias: nil)
        #expect(anonymous.name == nil && anonymous.photo == nil)
    }

    @Test @MainActor func membersModeReopensInEditorAndClearsReusedGroupTiles() throws {
        let icon = GroupIcon(mark: .members)
        let data = try icon.pngData()
        #expect(GroupIcon.read(from: data) == icon)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try data.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Friends"
        group[GroupKey.avatar] = CKAsset(fileURL: url)
        let editor = GroupEditorViewController(group: group)
        editor.loadViewIfNeeded()
        let members = try #require(editor.view.descendant(UIButton.self, label: "Members"))
        let symbol = try #require(editor.view.descendant(UIButton.self, label: "Friends"))
        let tint = try #require(editor.view.descendant(UIButton.self, label: "Rose"))
        #expect(members.isSelected && !tint.isEnabled)
        symbol.sendActions(for: .touchUpInside)
        #expect(symbol.isSelected && !members.isSelected && tint.isEnabled)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == true)
        members.sendActions(for: .touchUpInside)
        #expect(members.isSelected && !symbol.isSelected && !tint.isEnabled)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == false)

        let camera = ContactCollectionViewCell(frame: .zero)
        let menu = MyGroupCollectionViewCell(frame: .zero)
        camera.configure(record: group)
        menu.configure(record: group)
        for cell: UICollectionViewCell in [camera, menu] {
            let avatar = try #require(cell.descendant(GroupAvatarView.self))
            #expect(avatar.image != nil)
            cell.prepareForReuse()
            #expect(avatar.image == nil)
        }
    }

    @Test func availableGroupSymbolsAreUniqueAndEditableAfterSaving() throws {
        #expect(!GroupIcon.symbols.isEmpty)
        #expect(Set(GroupIcon.symbols.map(\.0)).count == GroupIcon.symbols.count)
        for (symbol, _) in GroupIcon.symbols {
            #expect(UIImage(systemName: symbol) != nil)
            let icon = GroupIcon(mark: .symbol(symbol), tint: .teal)
            let avatar = try icon.pngData()
            #expect(UIImage(data: avatar)?.size == CGSize(width: 512, height: 512))
            #expect(GroupIcon.read(from: avatar) == icon)
        }
    }

    @Test func `keyboard emoji round trip with skin tones flags and joined characters`() throws {
        let emoji = ["👍🏽", "🇮🇹", "🏳️‍🌈", "👩🏾‍🚀", "1️⃣", "❤️", "🪩"]
        for (value, tint) in zip(emoji, GroupIcon.Tint.allCases) {
            let icon = GroupIcon(mark: .emoji(value), tint: tint)
            let avatar = try icon.pngData()
            #expect(GroupIcon.read(from: avatar) == icon)
        }
        for character in "word #1*字" {
            #expect(!GroupIcon.isEmoji(character))
        }
    }

    @Test func `regular photos and unsupported icon data are not interpreted as editable icons`() throws {
        let photo = try #require(GroupIcon().image().pngData())
        #expect(GroupIcon.read(from: photo) == nil)
        for mark in [GroupIcon.Mark.symbol("unknown"), .emoji("abc"), .emoji("🌵🌵")] {
            let data = try GroupIcon(mark: mark).pngData()
            #expect(GroupIcon.read(from: data) == nil)
        }
    }

    @Test("Group photos preserve a bounded aspect ratio without upscaling")
    @MainActor
    func boundedGroupPhotos() throws {
        #expect(UIImage.groupPhotoSize(for: CGSize(width: 1200, height: 400)) == CGSize(width: 512, height: 171))
        #expect(UIImage.groupPhotoSize(for: CGSize(width: 400, height: 1200)) == CGSize(width: 171, height: 512))
        #expect(UIImage.groupPhotoSize(for: CGSize(width: 40, height: 80)) == CGSize(width: 40, height: 80))
        #expect(UIImage.groupPhotoSize(for: CGSize(width: 1700, height: 100)) == nil)
        #expect(UIImage.groupPhotoSize(for: CGSize(width: 0, height: 100)) == nil)
        #expect(UIImage.groupPhotoSize(for: CGSize(width: 100, height: CGFloat.infinity)) == nil)
        let scaled = try #require(makeSolidImage(size: CGSize(width: 1200, height: 400), color: .orange).groupPhoto())
        #expect(scaled.size == CGSize(width: 512, height: 171))
    }

    @Test("Symbol rows include every available icon in groups of five")
    @MainActor
    func derivedSymbolRows() throws {
        let symbols = (0..<12).map { index in
            (GroupIcon.symbols[index % GroupIcon.symbols.count].0, "Option \(index)")
        }
        let editor = GroupEditorViewController(symbols: symbols)
        editor.loadViewIfNeeded()
        for (_, label) in symbols {
            #expect(editor.view.descendant(UIButton.self, label: label) != nil)
        }
        func stacks(in view: UIView) -> [UIStackView] {
            let current = (view as? UIStackView).map { [$0] } ?? []
            return current + view.subviews.flatMap { stacks(in: $0) }
        }
        let rows = stacks(in: editor.view).filter { stack in
            !stack.arrangedSubviews.isEmpty && stack.arrangedSubviews.allSatisfy {
                $0.accessibilityLabel?.hasPrefix("Option ") == true
            }
        }
        #expect(rows.map { $0.arrangedSubviews.count } == [5, 5, 2])
    }

    @Test("Stale photo results are ignored and failures restore editing controls")
    @MainActor
    func photoSelectionRecovery() async throws {
        let editor = GroupEditorViewController()
        editor.loadViewIfNeeded()
        let name = try #require(editor.view.descendant(UITextField.self, label: L10n.titleGroupName))
        name.text = "Friends"
        name.sendActions(for: .editingChanged)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == true)
        let preview = try #require(editor.view.descendant(GroupAvatarView.self))
        let photoButton = try #require(editor.view.descendant(UIButton.self, label: "Photo"))
        var completions: [(UIImage?, Error?) -> Void] = []
        editor.loadGroupPhoto = { _, completion in completions.append(completion) }

        editor.loadPhoto(from: NSItemProvider())
        editor.loadPhoto(from: NSItemProvider())
        #expect(completions.count == 2)
        #expect(!name.isEnabled && !photoButton.isEnabled)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == false)
        completions[1](makeSolidImage(size: CGSize(width: 8, height: 8), color: .red), nil)
        for _ in 0..<10 where preview.image?.size != CGSize(width: 8, height: 8) { await Task.yield() }
        #expect(preview.image?.size == CGSize(width: 8, height: 8))
        completions[0](makeSolidImage(size: CGSize(width: 12, height: 12), color: .blue), nil)
        for _ in 0..<3 { await Task.yield() }
        #expect(preview.image?.size == CGSize(width: 8, height: 8))

        editor.loadPhoto(from: NSItemProvider())
        #expect(completions.count == 3)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == false)
        completions[2](nil, NSError(domain: "SyntheticPhotoFixture", code: 1))
        for _ in 0..<10 where editor.navigationItem.rightBarButtonItem?.isEnabled != true { await Task.yield() }
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == true)
        #expect(name.isEnabled && photoButton.isEnabled)
        #expect(photoButton.configuration?.showsActivityIndicator == false)
        #expect(preview.image?.size == CGSize(width: 8, height: 8))
    }
}

@MainActor
private final class ProximitySessionFixture: ProximityPairingSession {
    var offer: PhoneMembership?
    private(set) var starts = 0
    private(set) var stops = 0
    func start() { starts += 1 }
    func confirm() {}
    func stop() { stops += 1 }
}

@Suite("Tap-to-Pair Proximity Pairing", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct ProximityPairingTests {
    @Test("Invite preview labels are public and never change the group opened by the app")
    func phoneInvitePreview() throws {
        let now: Int64 = 1_800_000_000_123
        let offer = GroupSignal(action: .invite, group: UUID(), generation: now,
                                title: "Weekend 🚀", sentAt: now / 1000)
        let link = try PhoneGroupLink(owner: Data(0..<32), offer: offer)
        let shared = link.sharingURL(admin: "Jo + Zoë & #1").absoluteString
        let base = "https://flashpaper-app.web.app/join/invite?group=Weekend%20%F0%9F%9A%80"
        #expect(shared == base + "&admin=Jo%20%2B%20Zo%C3%AB%20%26%20%231#" + link.bytes.pushBase64)
        #expect(link.sharingURL(admin: "Flashpaper User").absoluteString == base + "#" + link.bytes.pushBase64)
        let changed = shared.replacingOccurrences(of: "Weekend", with: "Other")
        #expect(try PhoneGroupLink(changed, now: now).url == link.url)
        #expect(try PhoneGroupLink(shared.replacingOccurrences(of: "invite?", with: "?"), now: now).route == link.route)
        #expect(throws: PushError.self) {
            try PhoneGroupLink(shared.replacingOccurrences(of: "web.app", with: "web.app.invalid"), now: now)
        }
    }

    @Test("Drive peer snapshots, profiles and rosters agree with Android on the encrypted wire format")
    func phoneProfileWireFormat() throws {
        let now: Int64 = 1700000000123
        let nowSec: Int64 = 1700000000
        let group = try #require(UUID(uuidString: "12345678-abcd-4000-8000-000000000002"))
        let tid = try #require(UUID(uuidString: "cafebabe-0000-4000-8000-000000000009"))
        let key = Data(0..<32)
        let row = PhoneMembership(group: group, title: "Content", peer: Data(0..<32), owned: true,
                                  generation: now, state: .member, viaLink: true)
        let joined = PhoneMembership(group: group, title: "Content", peer: Data(32..<64), owned: false,
                                     generation: now, state: .member, viaLink: true)

        // FPD0: Drive reader email & display name announcement
        let info = try PeerDriveInfo(email: "  ALICE@Example.COM ", displayName: "Alice 🌞", sentAt: nowSec, id: tid)
        #expect(try info.encode().pushBase64 == "RlBEMAAAAABlU_EAyv66vgAAQACAAAAAAAAACRFhbGljZUBleGFtcGxlLmNvbQpBbGljZSDwn4ye")
        #expect(try PeerDriveInfo.decode(info.encode(), now: nowSec) == info)
        #expect(throws: PushError.self) { try PeerDriveInfo(email: "not-an-email") }

        // FPD2: Delivery ACK & roster refresh request
        let ack = PeerDriveAck(kind: .media, group: group, generation: now, toOwner: false, id: tid, sent: now)
        #expect(ack.encode().pushBase64 == "RlBEMgESNFZ4q81AAIAAAAAAAAACAAABi8_laHsAyv66vgAAQACAAAAAAAAACQAAAYvP5Wh7")
        #expect(try PeerDriveAck.decode(ack.encode(), now: now) == ack)
        let req = PeerDriveAck(kind: .rosterRequest, group: group, generation: now, toOwner: true, id: tid, sent: now)
        #expect(req.encode().pushBase64 == "RlBEMgQSNFZ4q81AAIAAAAAAAAACAAABi8_laHsByv66vgAAQACAAAAAAAAACQAAAYvP5Wh7")
        #expect(req.matches(row, inbound: true) && !req.matches(row, inbound: false))
        #expect(req.matches(joined, inbound: false))
        for placeholder in ["Flashpaper User", "flashpaper", "Flashpaper Member", "Android", "iPhone", "-"] {
            #expect(FlashPreview(sender: placeholder, type: 1).sender.isEmpty)
            #expect(PhoneProfile(name: placeholder).name == nil)
        }
        #expect(FlashPreview.groupTitle("Android") == "Android")

        // FPD3: Encrypted Drive snapshot pointer for roster & profile
        let jon = CKRecord.ID(recordName: "jon")
        let alias = CKRecord(recordType: .userAlias)
        alias[UserAliasKey.name] = "Jon C."
        let blank = CKRecord(recordType: .userAlias)
        blank[UserAliasKey.name] = ProfileName.placeholder
        let other = CKRecord.ID(recordName: "other")
        let cloud = [
            GroupMemberGrid.Member(id: jon, isOwner: false, accepted: true, name: "Jonathan"),
            GroupMemberGrid.Member(id: other, isOwner: false, accepted: true, name: " Prasanth "),
            GroupMemberGrid.Member(id: nil, isOwner: false, accepted: true, name: "Ellins"),
        ]
        let people = [GroupMemberGrid.Portrait(name: "Joe")] + cloud.map { $0.portrait(aliases: [jon: alias, other: blank]) }
        #expect(people.map(\.name) == ["Joe", "Jon C.", "Prasanth", "Ellins"])
        let body = try #require(PhoneRoster.encode(people, showMembers: true))
        #expect(body.count == 38)
        let snap = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.rosterKind,
            group: group,
            generation: now,
            toOwner: false,
            id: tid,
            sent: now,
            size: body.count,
            contentKey: key,
            fileID: "snapFile_99"
        )
        #expect(try snap.encode().pushBase64 == "RlBEMwcSNFZ4q81AAIAAAAAAAAACAAABi8_laHsAyv66vgAAQACAAAAAAAAACQAAAYvP5Wh7AAAAJgABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fC3NuYXBGaWxlXzk5")
        #expect(snap.blobAAD.pushBase64 == "Rmxhc2hwYXBlci9kcml2ZS1tZXRhL3YxABI0VnirzUAAgAAAAAAAAAIHyv66vgAAQACAAAAAAAAACQAAACY")
        #expect(try PeerDriveSnapshot.decode(snap.encode(), now: now) == snap)
        #expect(snap.matches(joined, inbound: true) && !snap.matches(row, inbound: true))
        let invalidRosterToOwner = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.rosterKind, group: group, generation: now, toOwner: true,
            id: tid, sent: now, size: body.count, contentKey: key, fileID: "snapFile_99"
        )
        #expect(throws: PushError.self) { try invalidRosterToOwner.encode() }
        #expect(PhoneProfile(payload: Data([110]), sent: now) == nil)
        #expect(PhoneProfile(payload: Data([1, 0xff]), sent: now) == nil)
        #expect(PhoneProfile(name: "Flashpaper User", jpeg: Data([1, 2, 3])).jpeg == nil)
    }

    @Test("Full-size peer downloads survive temporary file cleanup and reject size mismatches")
    func fullSizePeerDownload() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        for size in [1_311_362, 2_257_671] {
            let bytes = Data(repeating: 0x53, count: size)
            let group = UUID(), id = UUID()
            let sealed = try PeerDriveMedia.seal(plaintext: bytes, group: group, type: 1, id: id)
            let pointer = PeerDriveMedia(type: 1, group: group, generation: 1, toOwner: true, id: id,
                                         sent: PeerDriveMedia.nowMS, size: size, contentKey: sealed.key,
                                         fileID: "fixture", senderName: "")
            try sealed.ciphertext.write(to: file)
            for delta in [-1, 1] {
                #expect(throws: (any Error).self) { try PeerStorage.readDelivery(file, limit: size + 28 + delta) }
            }
            let body = try PeerStorage.readDelivery(file, limit: size + 28)
            try FileManager.default.removeItem(at: file)
            #expect(try pointer.open(ciphertext: body) == bytes)
        }
    }

    @Test("Read-only CloudKit pointers keep the root UUID and full share GUID")
    func privateSharePointer() throws {
        let root = UUID().uuidString
        let parts = try PeerStorage.shareParts("cks_" + root + "_ab_C-d")
        #expect(parts.name == root)
        #expect(parts.guid == "ab_C-d")
        for bad in ["cks_invalid_abc", "cks_" + root + "_", "cks_" + root + "_../bad",
                    "cks_" + root + "_" + String(repeating: "a", count: 88)] {
            #expect(throws: (any Error).self) { try PeerStorage.shareParts(bad) }
        }
    }

    @Test("Anonymous Drive downloads stay on the fixed API endpoint and require a valid file ID")
    func downloadRequest() throws {
        let request = try PeerStorage.request(id: "abc_123-A", key: "fixture")
        #expect(request.url?.absoluteString == "https://www.googleapis.com/drive/v3/files/abc_123-A?alt=media")
        #expect(request.value(forHTTPHeaderField: "Authorization") == nil)
        #expect(request.value(forHTTPHeaderField: "X-Goog-Api-Key") == "fixture")
        #expect(throws: (any Error).self) { try PeerStorage.request(id: "../bad", key: "fixture") }
        #expect(throws: (any Error).self) { try PeerStorage.request(id: "abc", key: "") }
    }

    @MainActor @Test("Drive profile and roster snapshots round-trip encrypted payloads and stay scoped to the exact membership")
    func iPhoneMemberPhotos() async throws {
        let now = PeerDriveMedia.nowMS
        let group = UUID()
        let owner = PhoneMembership(group: group, title: "Friends", peer: Data(0..<32), owned: true,
                                    generation: now, state: .member, viaLink: true)
        let joined = PhoneMembership(group: group, title: "Friends", peer: Data(32..<64), owned: false,
                                     generation: now, state: .member, viaLink: true)
        let refresh = try PeerDriveAck.decode(PeerDriveAck(
            kind: .rosterRequest, group: group, generation: now, toOwner: true, id: UUID(), sent: now
        ).encode(), now: now)
        #expect(refresh.kind == .rosterRequest && refresh.matches(owner, inbound: true))
        let url = URL.randomURL
        defer { try? FileManager.default.removeItem(at: url) }
        try #require(makeSolidImage(size: CGSize(width: 150, height: 100), color: .blue).pngData()).write(to: url)
        var people = [GroupMemberGrid.Portrait]()
        for (sender, recipient, name) in [(owner, joined, "Owner 🌞"), (joined, owner, "Élodie")] {
            let alias = CKRecord(recordType: .userAlias)
            alias[UserAliasKey.name] = name
            alias[UserAliasKey.avatar] = CKAsset(fileURL: url)
            let payload = await PhoneRoster.profilePayload(alias)
            let snapID = UUID()
            let sealed = try PeerDriveSnapshot.seal(plaintext: payload, group: group, kind: PeerDriveSnapshot.profileKind, id: snapID)
            let pointer = PeerDriveSnapshot(
                kind: PeerDriveSnapshot.profileKind, group: group, generation: now, toOwner: !sender.owned,
                id: snapID, sent: now, size: payload.count, contentKey: sealed.key, fileID: "profile_file_1"
            )
            let decodedPointer = try PeerDriveSnapshot.decode(pointer.encode(), now: now)
            #expect(decodedPointer.matches(recipient, inbound: true))
            #expect(!decodedPointer.matches(sender, inbound: true))
            let plain = try decodedPointer.open(ciphertext: sealed.ciphertext)
            let received = try #require(PhoneProfile(payload: plain, sent: decodedPointer.sent))
            #expect(received.name == name)
            #expect(received.portrait.photo?.size == CGSize(width: 96, height: 96))
            people.append(received.portrait)
        }
        let body = try #require(PhoneRoster.encode(people, showMembers: true))
        let rosterID = UUID()
        let sealedRoster = try PeerDriveSnapshot.seal(plaintext: body, group: group, kind: PeerDriveSnapshot.rosterKind, id: rosterID)
        let rosterPointer = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.rosterKind, group: group, generation: now, toOwner: false,
            id: rosterID, sent: now, size: body.count, contentKey: sealedRoster.key, fileID: "roster_file_1"
        )
        let decodedRosterPointer = try PeerDriveSnapshot.decode(rosterPointer.encode(), now: now)
        #expect(decodedRosterPointer.matches(joined, inbound: true) && !decodedRosterPointer.matches(owner, inbound: true))
        let plainRoster = try decodedRosterPointer.open(ciphertext: sealedRoster.ciphertext)
        let decoded = await PhoneRoster.decode(plainRoster, sent: decodedRosterPointer.sent)
        let roster = try #require(decoded)
        #expect(roster.showMembers && roster.people.map(\.name) == ["Owner 🌞", "Élodie"])
        #expect(roster.people.allSatisfy { $0.portrait.photo != nil })
        var tamperedCiphertext = sealedRoster.ciphertext
        tamperedCiphertext[0] ^= 1
        #expect(throws: (any Error).self) { try decodedRosterPointer.open(ciphertext: tamperedCiphertext) }
        for bad in [body.dropLast(), body + Data([0]), Data([2, 0, 1, 0, 0, 0]), Data([0, 0, 0]),
                    Data([1, 0, 1, 1, 0xff, 0, 0]), Data([1, 0, 1, 0, 0x80, 1])] {
            #expect(PhoneRoster(payload: bad, sent: now) == nil)
        }
        let directory = URL.randomURL
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = PhoneProfileCache(directory: directory)
        let local = owner.peer
        #expect(!cache.update(roster, row: owner, local: local))
        #expect(cache.update(roster, row: joined, local: local))
        #expect(cache.roster(joined, local: local) == roster)
        let rejoined = PhoneMembership(group: group, title: "Friends", peer: joined.peer, owned: false,
                                       generation: now + 1, state: .member)
        #expect(!decodedRosterPointer.matches(rejoined, inbound: true))
        #expect(cache.roster(rejoined, local: local) == nil)
        let rotated = Data(64..<96)
        #expect(cache.roster(joined, local: rotated) == nil)
        cache.migrate(joined, local: local, to: joined, newLocal: rotated)
        #expect(cache.roster(joined, local: local) == nil)
        #expect(cache.roster(joined, local: rotated) == roster)
        let changed = try #require(PhoneRoster.encode([people[0]], showMembers: false))
        let update = try #require(PhoneRoster(payload: changed, sent: now + 10))
        #expect(cache.update(update, row: joined, local: rotated))
        // Identical snapshot returns false; authenticated roster with an earlier wall-clock
        // timestamp is still applied so backward sender clock jumps never lock out updates (F175).
        #expect(!cache.update(update, row: joined, local: rotated))
        let rolledBack = try #require(PhoneRoster(payload: body, sent: now - 10))
        #expect(cache.update(rolledBack, row: joined, local: rotated))
        #expect(cache.roster(joined, local: rotated) == rolledBack)
        #expect(cache.update(update, row: joined, local: rotated))
        #expect(cache.roster(joined, local: rotated) == update)
        cache.remove(joined, local: rotated)
        #expect(cache.roster(joined, local: rotated) == nil)
    }

    @MainActor @Test("Only the current public profile can recover an expired CloudKit avatar")
    func expiredProfileAsset() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let alias = CKRecord(recordType: .userAlias)
        let creator = CKRecord.ID(recordName: "account")
        alias[UserAliasKey.creator] = CKRecord.Reference(recordID: creator, action: .none)
        alias[UserAliasKey.name] = "Jo"
        let url = URL.randomURL
        let image = try #require(makeSolidImage(size: CGSize(width: 80, height: 80), color: .purple).pngData())
        try image.write(to: url)
        alias[UserAliasKey.avatar] = CKAsset(fileURL: url)
        defaults.set(creator.recordName, forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: alias), forKey: Constant.userAccount)
        defaults.set(image, forKey: Constant.currentUserAvatar)
        try FileManager.default.removeItem(at: url)
        #expect(PhoneRoster.publishedPortrait(alias, defaults: defaults).photo != nil)
        defaults.set("another", forKey: Constant.currentUserRecordName)
        #expect(PhoneRoster.publishedPortrait(alias, defaults: defaults).photo == nil)
        defaults.set(creator.recordName, forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: CKRecord(recordType: .userAlias)), forKey: Constant.userAccount)
        #expect(PhoneRoster.publishedPortrait(alias, defaults: defaults).photo == nil)
        let zone = CKRecordZone.ID(zoneName: "shared", ownerName: creator.recordName)
        #expect(GroupMemberGrid.participantID(nil, isOwner: true, zone: zone) == creator)
        #expect(GroupMemberGrid.participantID(nil, isOwner: false, zone: zone) == nil)
        #expect(GroupMemberGrid.participantID(nil, isOwner: true, zone: .default) == nil)
    }

    @MainActor @Test("Phone names and photos survive reopening and stay scoped to the exact membership")
    func phoneProfileCache() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = PhoneProfileCache(directory: directory)
        let local = Data(32..<64)
        let group = UUID()
        func row(_ byte: UInt8, generation: Int64 = 123, state: PhoneMembership.State = .member,
                 owner: Bool = true, id: UUID? = nil) -> PhoneMembership {
            PhoneMembership(group: id ?? group, title: "Content", peer: Data(repeating: byte, count: 32),
                            owned: owner, generation: generation, state: state, viaLink: byte == 1)
        }
        let doodle = row(1)
        let jpeg = try #require(makeSolidImage(size: CGSize(width: 64, height: 64), color: .orange).jpegData(compressionQuality: 0.8))
        let packet = Data([6]) + Data("Doodle".utf8) + jpeg
        let profile = try #require(PhoneProfile(payload: packet, sent: 124))
        #expect(cache.update(profile, row: doodle, local: local))
        // Legacy metadata hints (sent == 0) never overwrite an explicit FPD3 profile (F169).
        #expect(!cache.update(PhoneProfile(name: "Old"), row: doodle, local: local))
        // Identical explicit profiles return false; backward clock steps still apply explicit updates (F175).
        #expect(!cache.update(profile, row: doodle, local: local))
        let rolledBackProfile = PhoneProfile(name: "RolledBack", jpeg: jpeg, sent: 123)
        #expect(cache.update(rolledBackProfile, row: doodle, local: local))
        #expect(cache.read(doodle, local: local)?.name == "RolledBack")
        #expect(cache.update(profile, row: doodle, local: local))
        #expect(!cache.update(profile, row: row(2, state: .invited), local: local))
        let stored = try #require(PhoneProfileCache(directory: directory).read(doodle, local: local))
        #expect(stored.name == "Doodle")
        #expect(stored.portrait.photo != nil)
        #expect(cache.read(doodle, local: Data(64..<96)) == nil)
        #expect(cache.read(row(1, generation: 125), local: local) == nil)
        #expect(cache.read(row(1, owner: false), local: local) == nil)
        #expect(cache.read(row(1, state: .closed), local: local) == nil)
        let rows = [row(2), row(3, state: .joining), doodle, row(4, owner: false), row(5, id: UUID()), doodle]
        let visible = GroupMemberGrid.phoneMembers(in: rows, group: group.uuidString)
        #expect(visible == [doodle, row(2)])
        #expect(GroupMemberGrid.phoneMembers(in: rows, group: group.uuidString, excluding: doodle.peer) == [row(2)])
        let body = try #require(PhoneRoster.encode([stored.portrait], showMembers: true))
        #expect(body.prefix(4) == Data([1, 0, 1, 6]))
        #expect(UIImage(data: body.dropFirst(12))?.size.width == 96)
        cache.remove(doodle, local: local)
        #expect(cache.read(doodle, local: local) == nil)
    }

    @Test("Apple and Android share Drive media pointers, AAD-bound ciphertext, and reject expired or tampered payloads")
    func mediaWireFormat() throws {
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let senderChannel = try PeerChannel(local: a, peer: b.publicKey.rawRepresentation)
        let receiverChannel = try PeerChannel(local: b, peer: a.publicKey.rawRepresentation)
        let now: Int64 = 1700000000123
        let group = try #require(UUID(uuidString: "12345678-abcd-4000-8000-000000000002"))
        let tid = try #require(UUID(uuidString: "cafebabe-0000-4000-8000-000000000009"))
        let key = Data(0..<32)

        let pointer = PeerDriveMedia(
            type: 3, group: group, generation: now, toOwner: true, id: tid,
            sent: now, size: 3, contentKey: key, fileID: "1AbC_dEf-0123456789", senderName: "Doodle"
        )
        let wire = try pointer.encode()
        #expect(wire.pushBase64 == "RlBEMQMSNFZ4q81AAIAAAAAAAAACAAABi8_laHsByv66vgAAQACAAAAAAAAACQAAAYvP5Wh7AAAAAwABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fEzFBYkNfZEVmLTAxMjM0NTY3ODkGRG9vZGxl")
        #expect(pointer.blobAAD.pushBase64 == "Rmxhc2hwYXBlci9kcml2ZS1tZWRpYS92MQASNFZ4q81AAIAAAAAAAAACA8r-ur4AAEAAgAAAAAAAAAkAAAAD")

        // Fits cleanly inside the 512-char encrypted PeerChannel push box (even with max 128B fileID + 64B sender)
        let sealedBox = try senderChannel.sealBytes(wire)
        let decoded = try PeerDriveMedia.decode(try receiverChannel.decrypt(sealedBox), now: now)
        #expect(decoded == pointer)
        let maxPointer = PeerDriveMedia(
            type: 3, group: group, generation: now, toOwner: false, id: tid, sent: now, size: 1024,
            contentKey: key, fileID: String(repeating: "a", count: 128), senderName: String(repeating: "z", count: 64)
        )
        let maxBox = try senderChannel.sealBytes(try maxPointer.encode())
        #expect(maxBox.count <= 512)
        #expect(try PeerDriveMedia.decode(try receiverChannel.decrypt(maxBox), now: now) == maxPointer)

        // One Drive upload serves multiple members with different join generations (generation excluded from blob AAD)
        let plain = Data([1, 2, 3])
        let sealed = try PeerDriveMedia.seal(plaintext: plain, group: group, type: 3, id: tid)
        let memberA = PeerDriveMedia(type: 3, group: group, generation: now, toOwner: false, id: tid, sent: now,
                                     size: plain.count, contentKey: sealed.key, fileID: "drive1", senderName: "Joe")
        let memberB = PeerDriveMedia(type: 3, group: group, generation: now - 5000, toOwner: false, id: tid, sent: now,
                                     size: plain.count, contentKey: sealed.key, fileID: "drive1", senderName: "Joe")
        #expect(try memberA.open(ciphertext: sealed.ciphertext) == plain)
        #expect(try memberB.open(ciphertext: sealed.ciphertext) == plain)
        // Tampered ciphertext or mismatched group/type/id fails Poly1305 AAD check
        var badCiphertext = sealed.ciphertext
        badCiphertext[10] ^= 1
        #expect(throws: (any Error).self) { try memberA.open(ciphertext: badCiphertext) }
        let wrongGroup = PeerDriveMedia(type: 3, group: UUID(), generation: now, toOwner: false, id: tid, sent: now,
                                        size: plain.count, contentKey: sealed.key, fileID: "drive1", senderName: "Joe")
        #expect(throws: (any Error).self) { try wrongGroup.open(ciphertext: sealed.ciphertext) }

        var row = PhoneMembership(group: decoded.group, title: "Media", peer: a.publicKey.rawRepresentation,
                                  owned: true, generation: now, state: .member)
        #expect(decoded.matches(row, inbound: true))
        #expect(!decoded.matches(row, inbound: false))
        let other = PhoneMembership(group: decoded.group, title: "Media", peer: Data(64..<96),
                                    owned: true, generation: now - 1, state: .member)
        let newer = PhoneMembership(group: decoded.group, title: "Media", peer: Data(96..<128),
                                    owned: true, generation: now + PeerDriveMedia.dayMS + 1, state: .member)
        let wrong = PhoneMembership(group: UUID(), title: "Media", peer: Data(128..<160),
                                    owned: true, generation: now, state: .member)
        #expect(decoded.forwardingTargets(from: row, members: [other, newer, row, wrong]) == [other])
        row.state = .closed
        #expect(decoded.forwardingTargets(from: row, members: [other]).isEmpty)
        #expect(!decoded.matches(row, inbound: true))
        #expect(throws: (any Error).self) { try PeerDriveMedia.decode(wire.dropLast(), now: now) }
        #expect(throws: (any Error).self) { try PeerDriveMedia.decode(wire, now: now + PeerDriveMedia.dayMS + 1) }
    }

    @Test("Paired media commits are idempotent when a retry follows an interrupted receipt")
    func interruptedMediaCommit() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let inbox = root.appendingPathComponent("inbox", isDirectory: true)
        let id = UUID()
        let sent: Int64 = 1_700_000_000_123
        let first = try PhoneMedia.commitToInbox(plaintext: Data([1, 2, 3, 4]), type: 1, id: id, sent: sent, inbox: inbox)
        #expect(try Data(contentsOf: first) == Data([1, 2, 3, 4]))

        let repeated = try PhoneMedia.commitToInbox(plaintext: Data([1, 2, 3, 4]), type: 1, id: id, sent: sent, inbox: inbox)
        #expect(repeated == first)
        #expect(try FileManager.default.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil).count == 1)
        #expect(try inbox.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    @Test("Incoming media notices use the confirmed group and original sender")
    func flashNotificationPreview() throws {
        let group = try #require(UUID(uuidString: "12345678-abcd-4000-8000-000000000002"))
        let notice = try #require(UUID(uuidString: "cafebabe-0000-4000-8000-000000000001"))
        let now: Int64 = 1700000000123
        let row = PhoneMembership(group: group, title: "Friends 🌎", peer: Data(0..<32), owned: false,
                                  generation: now, state: .member)
        var signal = GroupSignal(action: .groupMedia, group: group, generation: now, sentAt: now / 1000, id: notice,
                                 preview: FlashPreview(sender: "Joe Blau", type: 1))
        let hex = "4650473109000000006553f100cafebabe00004000800000000000000112345678abcd400080000000000000020000018bcfe5687b504a6f6520426c6175"
        let bytes = try signal.encode()
        #expect(bytes.map { String(format: "%02x", $0) }.joined() == hex)
        let decoded = try GroupSignal.decode(bytes, now: now / 1000)
        let effect = try #require(GroupEffect.apply(decoded, from: row.peer, rows: [row], now: now))
        #expect(effect.entry.title == "Friends 🌎")
        #expect(effect.notificationBody(peerLabel: "Owner") == "Joe Blau sent a photo.")
        #expect(GroupEffect.apply(decoded, from: Data(32..<64), rows: [row], now: now) == nil)
        #expect(decoded.action.delivery == "notify")
        #expect(GroupSignal.Action.invite.delivery == "group")

        signal.preview = FlashPreview(sender: "Joe Blau", type: 4)
        let video = try #require(GroupEffect.apply(signal, from: row.peer, rows: [row], now: now))
        #expect(video.notificationBody(peerLabel: "Owner") == "Joe Blau sent a video.")
        signal.preview = FlashPreview(sender: String(repeating: "🌎", count: 70), type: 3)
        let longName = try signal.encode()
        #expect(longName.count <= 163)
        #expect(try GroupSignal.decode(longName, now: now / 1000) == signal)
        signal.preview = nil
        #expect(try GroupSignal.decode(signal.encode(), now: now / 1000) == signal)
    }

    @Test("Paired group frames match Android, including Unicode names and the push box size limit")
    func groupWireFormat() throws {
        let id = try #require(UUID(uuidString: "12345678-abcd-4000-8000-000000000002"))
        let notice = try #require(UUID(uuidString: "cafebabe-0000-4000-8000-000000000001"))
        let signal = GroupSignal(action: .invite, group: id, generation: 1700000000123, title: "Friends 🌎",
                                 sentAt: 1700000000, id: notice)
        let bytes = try signal.encode()
        let hex = "4650473101000000006553f100cafebabe00004000800000000000000112345678abcd400080000000000000020000018bcfe5687b467269656e647320f09f8c8e"
        #expect(bytes.map { String(format: "%02x", $0) }.joined() == hex)
        #expect(try GroupSignal.decode(bytes, now: signal.sentAt) == signal)
        #expect(throws: (any Error).self) { try GroupSignal.decode(bytes, now: signal.sentAt + 86401) }
        #expect(throws: (any Error).self) { try GroupSignal.decode(bytes.prefix(52), now: signal.sentAt) }
        #expect(throws: (any Error).self) { try GroupSignal.decode(bytes + Data([255]), now: signal.sentAt) }
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let sender = try PeerChannel(local: a, peer: b.publicKey.rawRepresentation)
        let receiver = try PeerChannel(local: b, peer: a.publicKey.rawRepresentation)
        for code: UInt8 in 1...10 {
            let action = try #require(GroupSignal.Action(rawValue: code))
            let frame = GroupSignal(action: action, group: id, generation: signal.generation,
                                    title: action == .invite || action == .update ? String(repeating: "a", count: 109) : "",
                                    sentAt: signal.sentAt, id: notice)
            let box = try sender.sealBytes(frame.encode())
            #expect(box.count <= 256)
            #expect(try GroupSignal.decode(receiver.decrypt(box), now: signal.sentAt) == frame)
        }
        // Rolling-upgrade compatibility: GroupSignal.decode still accepts 110-byte legacy titles and normalizes to 109 bytes (F082).
        let legacy110 = GroupSignal(action: .invite, group: id, generation: signal.generation,
                                    title: String(repeating: "a", count: 110), sentAt: signal.sentAt, id: notice)
        #expect(try GroupSignal.decode(legacy110.encode(), now: signal.sentAt).title == String(repeating: "a", count: 109))
        var bad = signal
        bad.title = String(repeating: "a", count: 111)
        #expect(throws: (any Error).self) { try bad.encode() }
    }

    @Test("Phone group invitations require a matching owner, peer, generation and explicit acceptance")
    func phoneMembership() throws {
        let now: Int64 = 1700000000123
        let android = Data(0..<32)
        let ios = Data(32..<64)
        let invite = PhoneMembership(group: UUID(), title: "Friends", peer: android, owned: true, generation: now, state: .invited)
        let incoming = try #require(GroupEffect.apply(invite.signal(.invite), from: ios, rows: [], now: now)?.entry)
        #expect(!incoming.owned && incoming.state == .invited)
        let earlyCancel = try #require(GroupEffect.apply(invite.signal(.remove), from: ios, rows: [], now: now))
        #expect(GroupEffect.apply(invite.signal(.invite), from: ios, rows: [earlyCancel.entry], now: now) == nil)
        #expect(GroupEffect.apply(invite.signal(.confirm), from: ios, rows: [incoming], now: now) == nil)
        let join = incoming.signal(.join)
        #expect(GroupEffect.apply(join, from: android, rows: [], now: now) == nil)
        #expect(GroupEffect.apply(join, from: ios, rows: [invite], now: now) == nil)
        #expect(GroupEffect.apply(join, from: android, rows: [invite], now: now + 86_400_001) == nil)
        let stale = GroupSignal(action: .join, group: invite.group, generation: now - 1)
        #expect(GroupEffect.apply(stale, from: android, rows: [invite], now: now) == nil)
        let accepted = try #require(GroupEffect.apply(join, from: android, rows: [invite], now: now))
        #expect(accepted.entry.state == .member)
        #expect(accepted.replies.first?.1 == .confirm)
        let retry = try #require(GroupEffect.apply(join, from: android, rows: [accepted.entry], now: now))
        #expect(retry.message == nil && retry.replies.first?.1 == .confirm)
        var waiting = incoming
        waiting.state = .joining
        let joined = try #require(GroupEffect.apply(invite.signal(.confirm), from: ios, rows: [waiting], now: now)?.entry)
        #expect(joined.state == .member)
        let closed = try #require(GroupEffect.apply(invite.signal(.remove), from: ios, rows: [joined], now: now)?.entry)
        #expect(closed.state == .closed)
        #expect(GroupEffect.apply(invite.signal(.invite), from: ios, rows: [closed], now: now) == nil)
        #expect(GroupEffect.apply(invite.signal(.confirm), from: ios, rows: [closed], now: now) == nil)

        let second = PhoneMembership(group: invite.group, title: "Friends", peer: Data(64..<96),
                                     owned: true, generation: now, state: .member)
        let other = PhoneMembership(group: UUID(), title: "Other", peer: android, owned: true, generation: now, state: .member)
        let roster = [accepted.entry, second, other]
        let tap = invite.signal(.sendTap)
        #expect(GroupEffect.apply(tap, from: android, rows: [invite], now: now) == nil)
        let effect = try #require(GroupEffect.apply(tap, from: android, rows: roster, now: now))
        #expect(effect.replies.count == 1 && effect.replies.first?.0 == second && effect.replies.first?.1 == .groupTap)
        let leave = try #require(GroupEffect.apply(joined.signal(.leave), from: android, rows: roster, now: now))
        let remaining = [second, other, leave.entry]
        #expect(GroupEffect.apply(tap, from: android, rows: remaining, now: now) == nil)
        #expect(GroupEffect.apply(other.signal(.sendTap), from: android, rows: remaining, now: now) != nil)
    }

    @Test("Title updates, repeated history and clock skew preserve phone membership compatibility")
    func titleClockAndHistory() throws {
        let title = normalizeGroupTitle("  " + String(repeating: "🌎", count: 40))
        #expect(title.utf8.count <= 110 && !title.contains("\u{FFFD}"))
        #expect(normalizeGroupTitle(" Flashpaper ") == "Flashpaper")
        let now: Int64 = 1_700_000_000_123
        let row = PhoneMembership(group: UUID(), title: "Old", peer: Data(0..<32), owned: false,
                                  generation: now, state: .member)
        let update = GroupSignal(action: .update, group: row.group, generation: row.generation,
                                 title: title, sentAt: now / 1000 + 600)
        let decoded = try GroupSignal.decode(update.encode(), now: now / 1000)
        #expect(GroupEffect.apply(decoded, from: row.peer, rows: [row], now: now)?.entry.title == title)
        #expect(throws: (any Error).self) { try GroupSignal.decode(update.encode(), now: now / 1000 + 90_000) }
        let rollback = GroupSignal(action: .update, group: row.group, generation: now + 200_000_000,
                                   title: title, sentAt: now / 1000)
        #expect(try GroupSignal.decode(rollback.encode(), now: now / 1000) == rollback)
        let closed = PhoneMembership(group: row.group, title: title, peer: row.peer, owned: false,
                                     generation: now - 1, state: .closed)
        #expect(mergeMembershipHistory([closed, row]) == [row])
        var sameGenerationClosed = row
        sameGenerationClosed.state = .closed
        let merged = mergeMembershipHistory([row, sameGenerationClosed])
        #expect(merged.count == 1 && merged.first?.state == .closed)
        let rejoin = GroupSignal(action: .invite, group: row.group, generation: now + 1, title: title,
                                 sentAt: now / 1000)
        #expect(GroupEffect.apply(rejoin, from: row.peer, rows: [closed], now: now) != nil)
    }

    @MainActor @Test("Invitation generations increase across wall clock rollback")
    func invitationGenerationRollback() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let push = PeerPush(defaults: defaults)
        let key = Curve25519.KeyAgreement.PrivateKey()
        let group = UUID()
        let first = push.nextInvitationGeneration(for: group, key: key, now: 1_800_000_000_123)
        let second = push.nextInvitationGeneration(for: group, key: key, now: 1_700_000_000_123)
        #expect(second > first)
        let link = try PhoneGroupLink(owner: key.publicKey.rawRepresentation,
            offer: GroupSignal(action: .invite, group: group, generation: second, title: "Group", sentAt: second / 1000))
        #expect(link.offer.generation == second)
    }

    @MainActor @Test("Re-pairing an already-joined group returns the existing membership while closed tombstones stay rejected")
    func receiveOfferPreservesActiveMemberAndRejectsClosed() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let now: Int64 = 1_800_000_000_000
        defaults.set(true, forKey: "pairedPhones." + local.publicKey.rawRepresentation.base64EncodedString()
            + "." + peer.base64EncodedString())
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local })
        push.membershipClock = { Date(timeIntervalSince1970: TimeInterval(now) / 1000) }

        let group = UUID()
        let existing = PhoneMembership(group: group, title: "Friends", peer: peer, owned: false,
                                       generation: now - 5_000, state: .member)
        _ = push.put(existing, key: local)
        let offer = try GroupSignal(action: .invite, group: group, generation: now, title: "Friends", sentAt: now / 1000).encode()
        let received = try push.receiveOffer(offer, peer: peer)
        #expect(received == existing)

        let closedGroup = UUID()
        let tombstone = PhoneMembership(group: closedGroup, title: "Closed", peer: peer, owned: false,
                                        generation: now, state: .closed)
        _ = push.put(tombstone, key: local)
        let closedOffer = try GroupSignal(action: .invite, group: closedGroup, generation: now, title: "Closed", sentAt: now / 1000).encode()
        #expect(throws: PushError.self) { _ = try push.receiveOffer(closedOffer, peer: peer) }
    }

    #if FLASHPAPER_NEARBY_TESTS
    // Use a signed iPhone with an Android peer in the complementary Join Group or Share Group mode.
    // Stop at verification. The test never accepts a code or records a new peer.
    @Test("Nearby discovery reaches the verification prompt with a physical Android phone")
    @MainActor
    func discoversAndroidDevice() async throws {
        try await checkPhonePairing(advertising: false)
    }

    @Test("Nearby advertising reaches verification with an Android phone in discovery mode")
    @MainActor
    func advertisesToAndroidDevice() async throws {
        try await checkPhonePairing(advertising: true)
    }

    @MainActor
    private func checkPhonePairing(advertising: Bool) async throws {
        var state: PhonePairingSession.State = .searching
        let session = PhonePairingSession(group: advertising ? UUID() : nil) { state = $0 }
        defer { session.stop() }
        session.start()
        for _ in 0..<150 {
            switch state {
            case let .verify(code):
                // Android mirrors Nearby's five-character, uppercased web-safe Base64 prefix.
                let validFormat = code.wholeMatch(of: /[A-Z0-9_-]{5}/) != nil
                #expect(validFormat)
                return
            case let .failed(message):
                Issue.record("Nearby discovery failed. \(message)")
                return
            default:
                try await Task.sleep(for: .milliseconds(200))
            }
        }
        Issue.record("No Android verification prompt appeared within 30 seconds.")
    }
    #endif

    @Test("Paired notifications match Android and an independent X25519/HKDF/ChaChaPoly fixture")
    func peerPushWireFormat() throws {
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let sender = try PeerChannel(local: a, peer: b.publicKey.rawRepresentation)
        let receiver = try PeerChannel(local: b, peer: a.publicKey.rawRepresentation)
        #expect(sender.destination == "jYNwSTIGyC1jpdUTf6vVOhRrz8M3QkvElFvS875jQxE")
        #expect(sender.destination == receiver.incoming)
        #expect(sender.incoming == receiver.destination)
        #expect(receiver.incoming != receiver.destination)
        #expect(receiver.incoming != receiver.owner)
        let fixture = "AQIDBAUGBwgJCgsM87JA7JSugIpXxhNCbbBURLejwxfvT8ghf1n7kUJdPiVET1xrmdmSlCKctY-gZm0Lr9Zke2uVpqD-aqIgYFmeuSHsPxebxnghJkdJ9b4hr4pG1Biwv6yDssD2wcvSfrZYDcJRGA"
        let notice = try receiver.open(fixture, now: 1700000000)
        #expect(notice.id.uuidString == "CAFEBABE-0000-4000-8000-000000000001")
        let roundTrip = try receiver.open(sender.seal(notice), now: 1700000000)
        #expect(roundTrip == notice)
        #expect(throws: (any Error).self) { try sender.open(fixture, now: 1700000000) }
        #expect(throws: (any Error).self) { try receiver.open(fixture, now: 1700086401) }
        #expect(throws: (any Error).self) { try receiver.open("B" + fixture.dropFirst(), now: 1700000000) }
        #expect(throws: (any Error).self) { try PeerChannel(local: a, peer: a.publicKey.rawRepresentation) }
        #expect(throws: (any Error).self) { try PeerChannel(local: a, peer: Data(count: 32)) }
    }

    @Test("Direct pairing accepts only a different phone’s public key and matches Android receipts")
    func phoneWireFormat() {
        let own = Data(repeating: 1, count: 32)
        let peer = Data(0..<32)
        let frame = Data("FPD1".utf8) + peer
        #expect(PhonePairingWire.service == "com.joeblau.flashpaper.device.v1")
        #expect(PhonePairingWire.supports(PhonePairingWire.android))
        #expect(PhonePairingWire.supports(PhonePairingWire.ios))
        #expect(!PhonePairingWire.supports(Data("other".utf8)))
        #expect(PhonePairingWire.identity(peer) == frame)
        #expect(PhonePairingWire.readIdentity(frame, own: own) == peer)
        #expect(PhonePairingWire.readIdentity(frame, own: peer) == nil)
        #expect(PhonePairingWire.readIdentity(frame.dropLast(), own: own) == nil)
        #expect(PhonePairingWire.readIdentity(PhonePairingWire.identity(Data(count: 32)), own: own) == nil)
        #expect(PhonePairingWire.receipt(peer) == Data("FPA1".utf8) + peer)
        #expect(PhonePairingWire.readIdentity(PhonePairingWire.receipt(peer), own: own) == nil)
    }

    @Test("Proximity sessions stop on disappearance, backgrounding and deallocation")
    @MainActor
    func pairingSessionLifecycle() async throws {
        let previousGroups = Current.cloudKitGroupsSubject.value
        Current.cloudKitGroupsSubject.send([])
        let fixture = ProximitySessionFixture()
        var controller: ProximityPairingViewController?
        controller = ProximityPairingViewController()
        controller?.refreshGroups = {}
        controller?.makePairingSession = { _, _ in fixture }
        controller?.loadViewIfNeeded()
        controller?.viewWillAppear(false)
        #expect(fixture.starts == 1)
        controller?.viewDidDisappear(false)
        #expect(fixture.stops == 1)
        controller?.viewWillAppear(false)
        #expect(fixture.starts == 2)
        NotificationCenter.default.post(name: UIApplication.didEnterBackgroundNotification, object: nil)
        #expect(fixture.stops == 2)
        controller?.viewWillAppear(false)
        #expect(fixture.starts == 3)
        controller = nil
        for _ in 0..<20 where fixture.stops < 3 {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(fixture.stops == 3)
        Current.cloudKitGroupsSubject.send(previousGroups)
    }

    @Test("Nearby sharing waits for the first group snapshot")
    @MainActor
    func pairingWaitsForGroups() async throws {
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer { Current.cloudKitGroupsSubject.send(previousGroups) }
        Current.cloudKitGroupsSubject.send(nil)
        let group = CKRecord(recordType: .group, recordID: .init(recordName: UUID().uuidString))
        let fixture = ProximitySessionFixture()
        var requestedGroups = [UUID?]()
        let controller = ProximityPairingViewController(initialGroup: group)
        controller.refreshGroups = {}
        controller.makePairingSession = { id, _ in
            requestedGroups.append(id)
            return fixture
        }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UINavigationController(rootViewController: controller)
        window.isHidden = false
        defer { window.isHidden = true }
        controller.loadViewIfNeeded()
        controller.viewWillAppear(false)
        #expect(requestedGroups.isEmpty)
        #expect(controller.statusTitleLabel.text == "Loading Groups…")
        #expect(controller.actionButton.isHidden)

        Current.cloudKitGroupsSubject.send([group])
        let deadline = ContinuousClock.now + .seconds(2)
        while requestedGroups.isEmpty && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(requestedGroups == [UUID(uuidString: group.recordID.recordName)])
        #expect(fixture.starts == 1)
        controller.viewDidDisappear(false)
        #expect(fixture.stops == 1)
    }

    @Test("ProximityPairingViewController renders host, joiner, and joined states cleanly")
    @MainActor
    func pairingViewControllerStates() {
        let vc = ProximityPairingViewController()
        vc.loadViewIfNeeded()

        vc.renderPhone(.searching)
        #expect(vc.statusTitleLabel.text == "Looking for a Group")
        #expect(vc.actionButton.isHidden)
        vc.renderPhone(.verify("AX2F3"))
        #expect(vc.actionButton.configuration?.title == "Codes Match")
        vc.renderPhone(.failed("Try again"))
        #expect(vc.actionButton.configuration?.title == "Try Again")
    }

    @Test("Pairing cleanup recognizes dismissal by a parent controller")
    @MainActor
    func parentDismissalStopsPairing() {
        final class DismissingParent: UIViewController {
            override var isBeingDismissed: Bool { true }
        }
        let parent = DismissingParent()
        let child = ProximityPairingViewController()
        parent.addChild(child)
        #expect(ProximityPairingViewController.isDismissing(child))
        let presenter = UIViewController()
        let other = ProximityPairingViewController()
        presenter.addChild(other)
        #expect(!ProximityPairingViewController.isDismissing(other))
    }

    @Test("Disappearing selected group stops advertising instead of silently substituting another owned group (F029)")
    @MainActor
    func disappearingSelectedGroupNeverSubstitutesAnotherGroup() async throws {
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer { Current.cloudKitGroupsSubject.send(previousGroups) }
        let family = CKRecord(recordType: .group, recordID: .init(recordName: UUID().uuidString))
        family[GroupKey.name] = "Family"
        let party = CKRecord(recordType: .group, recordID: .init(recordName: UUID().uuidString))
        party[GroupKey.name] = "Party"
        Current.cloudKitGroupsSubject.send([party, family])

        var startedGroups = [UUID?]()
        let fixture = ProximitySessionFixture()
        let vc = ProximityPairingViewController()
        vc.refreshGroups = {}
        vc.makePairingSession = { id, _ in
            startedGroups.append(id)
            return fixture
        }
        vc.loadViewIfNeeded()
        vc.modeControl.selectedSegmentIndex = 1
        vc.viewWillAppear(false)
        #expect(vc.selectedGroup?.recordID == party.recordID)
        #expect(startedGroups == [UUID(uuidString: party.recordID.recordName)])

        // Searching and verify render the active group name prominently.
        vc.renderPhone(.searching)
        #expect(vc.statusTitleLabel.text?.contains("Party") == true)
        vc.renderPhone(.verify("AX2F3"))
        #expect(vc.statusTitleLabel.text == "AX2F3")
        #expect(vc.distancePillLabel.isHidden == false)
        #expect(vc.distancePillLabel.text?.contains("Party") == true)
        #expect(vc.statusSubtitleLabel.text?.contains("Party") == true)

        // Party disappears from CloudKit leaving private group Family: MUST NOT substitute Family!
        vc.syncAvailableGroups([family])
        #expect(vc.selectedGroup == nil)
        #expect(fixture.stops == 1)
        #expect(startedGroups.count == 1)
        #expect(vc.statusTitleLabel.text == "Select a Group to Share")
    }

    @Test("Transient didBecomeActive without backgrounding never tears down active verification or paired offer (F093)")
    @MainActor
    func transientBecomeActivePreservesActiveHandshake() throws {
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer { Current.cloudKitGroupsSubject.send(previousGroups) }
        Current.cloudKitGroupsSubject.send([])

        let fixture = ProximitySessionFixture()
        let vc = ProximityPairingViewController()
        vc.refreshGroups = {}
        vc.makePairingSession = { _, _ in fixture }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UINavigationController(rootViewController: vc)
        window.isHidden = false
        window.layoutIfNeeded()
        defer { window.isHidden = true }

        #expect(vc.viewIfLoaded?.window != nil)
        #expect(fixture.starts == 1)
        #expect(fixture.stops == 0)
        vc.renderPhone(.verify("9K4M2"))

        // Non-backgrounding interruption (permission prompt / Control Center / Face ID) -> didBecomeActive only.
        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        #expect(fixture.stops == 0)
        #expect(fixture.starts == 1)
        #expect(vc.statusTitleLabel.text == "9K4M2")

        // Backgrounding while searching stops and sets stoppedForBackground; becoming active restarts cleanly.
        vc.renderPhone(.searching)
        NotificationCenter.default.post(name: UIApplication.didEnterBackgroundNotification, object: nil)
        #expect(fixture.stops == 1)
        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        #expect(fixture.starts == 2)

        // Backgrounding while already .paired preserves the completed state without stopping/restarting.
        vc.renderPhone(.paired(known: false))
        NotificationCenter.default.post(name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        #expect(fixture.stops == 1)
        #expect(fixture.starts == 2)
    }

    @Test("mergeSavedGroupIntoSnapshot makes newly saved groups immediately visible even when refresh failed (F107)")
    @MainActor
    func mergeSavedGroupIntoSnapshotPublishesImmediately() {
        let subject = CurrentValueSubject<[CKRecord]?, Never>(nil)
        let account = CKRecord.ID(recordName: "_owner_f107")
        let saved = CKRecord(recordType: .group, recordID: .init(recordName: UUID().uuidString))
        saved[GroupKey.name] = "Fresh"
        CKContainer.mergeSavedGroupIntoSnapshot(saved, account: account, subject: subject)
        #expect(subject.value?.contains(where: { $0.recordID == saved.recordID }) == true)
    }
}

@Suite("Server Message Flush & Retention", .timeLimit(.minutes(2)))
struct ServerMessageFlushTests {
    @Test("MessageFlushWindow computes accurate 1-week, 1-month, 1-year, and all cutoffs")
    func flushWindowCutoffs() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(secondsFromGMT: 0))
        let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 12, day: 12, hour: 12)))

        let weekCutoff = try #require(MessageFlushWindow.oneWeek.cutoffDate(relativeTo: now, calendar: calendar))
        let monthCutoff = try #require(MessageFlushWindow.oneMonth.cutoffDate(relativeTo: now, calendar: calendar))
        let yearCutoff = try #require(MessageFlushWindow.oneYear.cutoffDate(relativeTo: now, calendar: calendar))

        #expect(weekCutoff == calendar.date(from: DateComponents(year: 2026, month: 12, day: 5, hour: 12)))
        #expect(monthCutoff == calendar.date(from: DateComponents(year: 2026, month: 11, day: 12, hour: 12)))
        #expect(yearCutoff == calendar.date(from: DateComponents(year: 2025, month: 12, day: 12, hour: 12)))
        #expect(MessageFlushWindow.all.cutoffDate(relativeTo: now, calendar: calendar) == nil)
    }

    @Test("shouldFlush enforces age cutoffs and protects other members' messages in shared zones")
    func shouldFlushAgeAndScopeBoundaries() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(secondsFromGMT: 0))
        let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 12, day: 12, hour: 12)))
        let eightDaysAgo = try #require(calendar.date(byAdding: .day, value: -8, to: now))
        let twoDaysAgo = try #require(calendar.date(byAdding: .day, value: -2, to: now))

        // Owner's private SharedZone: all expired messages are eligible regardless of recipient.
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_friendB",
            scope: .private,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // Newer than 1 week is preserved.
        #expect(!MessageRoutingHelper.shouldFlush(
            creationDate: twoDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_me",
            scope: .private,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // In someone else's shared zone: messages between two other users are NEVER flushed.
        #expect(!MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_friendB",
            scope: .shared,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // In someone else's shared zone: expired messages sent by me OR addressed to me ARE flushed.
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_me",
            scope: .shared,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_me",
            creatorRecordName: "_friendB",
            scope: .shared,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // Window `.all` matches even recent messages belonging to this scope/user.
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: twoDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_me",
            scope: .private,
            currentUserRecordName: "_me",
            window: .all,
            now: now,
            calendar: calendar
        ))
    }

    @Test("Legacy public cleanup is limited to the sender or addressed recipient")
    func publicCleanupPermissions() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: now, recipientRecordName: "me", creatorRecordName: "other",
            scope: .public, currentUserRecordName: "me", window: .all, now: now
        ))
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: now, recipientRecordName: "other", creatorRecordName: "me",
            scope: .public, currentUserRecordName: "me", window: .all, now: now
        ))
        #expect(!MessageRoutingHelper.shouldFlush(
            creationDate: now, recipientRecordName: "other", creatorRecordName: "someone-else",
            scope: .public, currentUserRecordName: "me", window: .all, now: now
        ))
    }

    @Test("Persisted timers recover from backward wall-clock changes")
    func wallClockRecovery() {
        #expect(WallClock.isDue(nil, now: 1_000, interval: 10))
        #expect(!WallClock.isDue(995, now: 1_000, interval: 10))
        #expect(WallClock.isDue(990, now: 1_000, interval: 10))
        #expect(WallClock.isDue(1_100, now: 1_000, interval: 10))
        #expect(WallClock.elapsed(since: 1_100, now: 1_000) == 0)
    }

    @Test("AutoFlushPolicy persists selected retention window cleanly per AccountScope")
    func autoFlushPolicyPersistence() throws {
        let suiteName = "app.flashpaper.tests.flush.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let scope = try #require(AccountScope(recordName: "_flush_test"))

        #expect(AutoFlushPolicy.current(account: scope, defaults: defaults) == .off)
        #expect(AutoFlushPolicy.off.flushWindow == nil)

        for policy in [AutoFlushPolicy.oneWeek, .oneMonth, .oneYear, .off] {
            AutoFlushPolicy.setCurrent(policy, account: scope, defaults: defaults)
            #expect(AutoFlushPolicy.current(account: scope, defaults: defaults) == policy)
        }
    }

    @Test("requiresPublicLinkUpgrade flags private and read-only shares")
    func sharePublicPermissionCheck() {
        let root = CKRecord(recordType: .group)
        let share = CKShare(rootRecord: root)
        share.publicPermission = .none
        #expect(CKContainer.requiresPublicLinkUpgrade(for: share))
        share.publicPermission = .readOnly
        #expect(CKContainer.requiresPublicLinkUpgrade(for: share))
        share.publicPermission = .readWrite
        #expect(!CKContainer.requiresPublicLinkUpgrade(for: share))
    }
}

/// Samples the process phys_footprint on a background thread and reports the peak above the value at
/// creation. Unlike resident_size_max, it measures only the window around the call under test.
nonisolated final class PeakFootprintSampler: @unchecked Sendable {
    private let lock = NSLock()
    private var running = true
    private var peak: UInt64
    private let baseline: UInt64
    private let finished = DispatchSemaphore(value: 0)

    static func footprint() -> UInt64 {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
        let status = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        return status == KERN_SUCCESS ? info.phys_footprint : 0
    }

    /// Memory-budget tests take turns so one test's large buffers never count against another's window.
    static func measure(_ body: () async throws -> Void) async rethrows -> UInt64 {
        await MemoryBudgetGate.shared.acquire()
        let sampler = PeakFootprintSampler()
        do {
            try await body()
        } catch {
            _ = sampler.stop()
            await MemoryBudgetGate.shared.release()
            throw error
        }
        let peak = sampler.stop()
        await MemoryBudgetGate.shared.release()
        return peak
    }

    init() {
        baseline = Self.footprint()
        peak = baseline
        let thread = Thread { [self] in
            while self.sample() { usleep(500) }
            self.finished.signal()
        }
        thread.qualityOfService = .userInteractive
        thread.start()
    }

    private func sample() -> Bool {
        let value = Self.footprint()
        lock.lock()
        defer { lock.unlock() }
        peak = max(peak, value)
        return running
    }

    func stop() -> UInt64 {
        _ = sample()
        lock.lock()
        running = false
        lock.unlock()
        finished.wait()
        lock.lock()
        defer { lock.unlock() }
        return peak > baseline ? peak - baseline : 0
    }
}

actor MemoryBudgetGate {
    static let shared = MemoryBudgetGate()
    private var busy = false
    private var waiters = [CheckedContinuation<Void, Never>]()

    func acquire() async {
        if busy {
            await withCheckedContinuation { waiters.append($0) }
        }
        busy = true
    }

    func release() {
        if waiters.isEmpty { busy = false } else { waiters.removeFirst().resume() }
    }
}

private nonisolated final class Pack3PeerStorageProtocol: URLProtocol, @unchecked Sendable {
    enum Mode: Sendable {
        case exact(status: Int, body: Data)
        case streamChunks(status: Int, expectedLength: Int64, chunks: [Data])
        case redirectChain(hops: [String], finalBody: Data)
    }

    static let mode = Mutex<Mode>(.exact(status: 200, body: Data()))
    static let seenRequests = Mutex<[URLRequest]>([])
    static let deliveredChunks = Mutex<Int>(0)

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        Self.seenRequests.withLock { $0.append(request) }
        guard let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.badURL))
            return
        }
        switch Self.mode.withLock({ $0 }) {
        case let .exact(status, body):
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                                           headerFields: ["Content-Length": "\(body.count)"])!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            if !body.isEmpty {
                client?.urlProtocol(self, didLoad: body)
            }
            client?.urlProtocolDidFinishLoading(self)

        case let .streamChunks(status, expectedLength, chunks):
            var headers = [String: String]()
            if expectedLength >= 0 {
                headers["Content-Length"] = "\(expectedLength)"
            }
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            for chunk in chunks {
                Self.deliveredChunks.withLock { $0 += 1 }
                client?.urlProtocol(self, didLoad: chunk)
            }
            client?.urlProtocolDidFinishLoading(self)

        case let .redirectChain(hops, finalBody):
            let count = Self.seenRequests.withLock { $0.count }
            if count <= hops.count, let nextURL = URL(string: hops[count - 1]) {
                let redirectResponse = HTTPURLResponse(
                    url: url,
                    statusCode: 302,
                    httpVersion: "HTTP/1.1",
                    headerFields: ["Location": nextURL.absoluteString]
                )!
                var nextRequest = request
                nextRequest.url = nextURL
                client?.urlProtocol(self, wasRedirectedTo: nextRequest, redirectResponse: redirectResponse)
                return
            }
            let response = HTTPURLResponse(url: url, statusCode: 206, httpVersion: "HTTP/1.1",
                                           headerFields: ["Content-Length": "\(finalBody.count)"])!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: finalBody)
            client?.urlProtocolDidFinishLoading(self)
        }
    }
}

private nonisolated final class LockedBox<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: Value

    init(_ initial: Value) { self.storage = initial }

    func withLock<R>(_ body: (inout Value) -> R) -> R {
        lock.lock()
        defer { lock.unlock() }
        return body(&storage)
    }
}

@MainActor
@Suite("Pack 3 Cross-Platform Delivery & Media Invariants", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct Pack3DeliveryAndMediaTests {
    private struct IsolatedHarness {
        let suite: String
        let defaults: UserDefaults
        let scratch: URL
        let inbox: URL
        let push: PeerPush
        let notifications: InboxNotificationReconciler
        let sentPayloads: LockedBox<[[String: String]]>
        let removedNotifications: LockedBox<[String]>
        let account: String

        func cleanup() {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: scratch)
        }
    }

    private func makeHarness(
        identity: Curve25519.KeyAgreement.PrivateKey,
        legacyIdentity: Curve25519.KeyAgreement.PrivateKey? = nil,
        account: String = "_pack3_acc_a",
        failForRoutes: LockedBox<Set<String>>? = nil
    ) throws -> IsolatedHarness {
        let suite = "pack3.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defaults.set(account, forKey: Constant.currentUserRecordName)
        let scratch = FileManager.default.temporaryDirectory.appendingPathComponent("pack3-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        let inbox = scratch.appendingPathComponent("inbox", isDirectory: true)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        let sent = LockedBox<[[String: String]]>([])
        let removed = LockedBox<[String]>([])
        let bridge = NotificationCenterBridge(
            add: { _ in },
            setBadgeCount: { _ in },
            deliveredRequests: { [] },
            removeDelivered: { ids in removed.withLock { $0.append(contentsOf: ids) } }
        )
        let notifications = InboxNotificationReconciler(defaults: defaults, bridge: bridge, account: account)
        let push = PeerPush(
            defaults: defaults,
            credentials: PeerCredentialStore(directory: scratch.appendingPathComponent("credentials")),
            transport: { body in
                if let failForRoutes, let route = body["route"],
                   failForRoutes.withLock({ $0.contains(route) }) {
                    throw PushError.rejected(503)
                }
                sent.withLock { $0.append(body) }
            },
            identity: { identity },
            legacyIdentity: { legacyIdentity },
            applicationState: { .active },
            removeDelivered: { ids in removed.withLock { $0.append(contentsOf: ids) } }
        )
        push.profiles = PhoneProfileCache(directory: scratch.appendingPathComponent("profiles"))
        return IsolatedHarness(
            suite: suite,
            defaults: defaults,
            scratch: scratch,
            inbox: inbox,
            push: push,
            notifications: notifications,
            sentPayloads: sent,
            removedNotifications: removed,
            account: account
        )
    }

    private func pair(_ defaults: UserDefaults, local: Curve25519.KeyAgreement.PrivateKey, peer: Data) {
        defaults.set(
            true,
            forKey: "pairedPhones." + local.publicKey.rawRepresentation.base64EncodedString()
                + "." + peer.base64EncodedString()
        )
    }

    private func makeJPEG(color: UIColor = .systemBlue, size: CGSize = CGSize(width: 48, height: 48)) throws -> Data {
        let renderer = UIGraphicsImageRenderer(size: size)
        let image = renderer.image { ctx in
            color.setFill()
            ctx.fill(CGRect(origin: .zero, size: size))
        }
        return try #require(image.jpegData(compressionQuality: 0.8))
    }

    private func decodeSentPackets(
        _ payloads: [[String: String]],
        local: Curve25519.KeyAgreement.PrivateKey,
        peer: Curve25519.KeyAgreement.PrivateKey
    ) throws -> [Data] {
        let receiver = try PeerChannel(local: peer, peer: local.publicKey.rawRepresentation)
        var out = [Data]()
        for item in payloads {
            guard let route = item["route"], route == receiver.incoming,
                  let box = item["box"],
                  let plain = try? receiver.decrypt(box) else { continue }
            out.append(plain)
        }
        return out
    }

    @Test("F015: Key rotation synchronously migrates pending media, snapshots, tracked uploads, outbound pointers, and seen IDs")
    func keyRotationSynchronouslyMigratesPhoneMediaQueues() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let oldRemote = Curve25519.KeyAgreement.PrivateKey()
        let newRemote = Curve25519.KeyAgreement.PrivateKey()
        let oldPeer = oldRemote.publicKey.rawRepresentation
        let newPeer = newRemote.publicKey.rawRepresentation
        let h = try makeHarness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: oldPeer)

        let nowSec = Int64(Date().timeIntervalSince1970)
        let nowMS = nowSec * 1000
        let group = UUID()
        let row = PhoneMembership(group: group, title: "Group", peer: oldPeer, owned: true,
                                  generation: nowMS, state: .member)
        _ = h.push.put(row, key: local)

        let deletedFiles = Mutex<[String]>([])
        let downloadShouldFail = Mutex(true)
        let transport = PeerDeliveryTransport(
            upload: { _ in "cks_\(UUID().uuidString)_guid1" },
            download: { _, _ in
                if downloadShouldFail.withLock({ $0 }) { throw PeerStorage.Failure.unavailable }
                return Data()
            },
            delete: { fileID, _ in deletedFiles.withLock { $0.append(fileID) } },
            sweepExpired: { _, _, _ in 0 },
            purgeAll: { _ in }
        )
        let media = PhoneMedia(
            push: h.push,
            transport: transport,
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in },
            rosterSnapshot: { _ in nil },
            profilePayload: { nil }
        )

        let oldChannel = try PeerChannel(local: local, peer: oldPeer)
        let newChannel = try PeerChannel(local: local, peer: newPeer)
        let seenID = UUID()
        h.push.markMediaSeen(seenID.uuidString, route: oldChannel.incoming, now: nowMS / 1000)

        // Seed pending inbound media, pending inbound snapshot, and an outbound tracked upload.
        let inboundID = UUID()
        let inboundPointer = PeerDriveMedia(
            type: 1, group: group, generation: nowMS, toOwner: true, id: inboundID,
            sent: nowMS, size: 4, contentKey: Data(repeating: 1, count: 32), fileID: "drive_in_1", senderName: "Sam"
        )
        _ = await media.handleIncomingMediaPointer(inboundPointer, peer: oldPeer, route: oldChannel.incoming, systemAlert: false, replacingRemoteBox: "")
        let snapPointer = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.profileKind, group: group, generation: nowMS, toOwner: true,
            id: UUID(), sent: nowMS, size: 4, contentKey: Data(repeating: 2, count: 32), fileID: "drive_snap_1"
        )
        _ = await media.handleIncomingSnapshot(snapPointer, peer: oldPeer, route: oldChannel.incoming)

        let sentID = UUID()
        try await media.enqueue(
            PhonePayload(bytes: Data([1, 2, 3, 4]), type: 1, targets: [row], sender: "Owner"),
            id: sentID
        )
        let uploadedFileID = try #require(media.trackedUploadFileIDsForTesting.first)
        #expect(media.trackedUploadPendingPeersForTesting(fileID: uploadedFileID) == [oldPeer.pushBase64])

        // Rotate remote peer key: PhoneMedia queues and seen-media IDs must migrate synchronously.
        h.push.migrateRemotePeer(from: oldPeer, to: newPeer, under: local)
        #expect(h.push.hasSeenMedia(seenID.uuidString, route: newChannel.incoming, now: nowMS / 1000))
        #expect(media.pendingMediaCountForTesting == 1)
        #expect(media.pendingSnapshotCountForTesting == 1)
        #expect(media.trackedUploadPendingPeersForTesting(fileID: uploadedFileID) == [newPeer.pushBase64])

        // An FPD2 ACK arriving from the rotated peer must clear pendingPeers and delete the blob.
        let ack = PeerDriveAck(kind: .media, group: group, generation: nowMS, toOwner: true, id: sentID, sent: nowMS)
        let ackResult = await media.handleAck(ack, peer: newPeer)
        #expect(ackResult == .newData)
        #expect(deletedFiles.withLock { $0 } == [uploadedFileID])
    }

    @Test("F016: PhoneMedia scopes storage per account, blocks cross-account access, and migrates bare legacy keys once")
    func phoneMediaAccountIsolationAndLegacyMigration() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try makeHarness(identity: local, account: "_acc_A")
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)

        // Seed bare legacy key before migration.
        h.defaults.set(Data("legacy-blob".utf8), forKey: PhoneMedia.pendingMediaBaseKey)
        PhoneMedia.migrateLegacyStorage(for: "_acc_A", defaults: h.defaults)
        #expect(h.defaults.data(forKey: PhoneMedia.pendingMediaBaseKey) == nil)
        let scopeA = try #require(AccountScope(recordName: "_acc_A"))
        #expect(h.defaults.data(forKey: scopeA.key(PhoneMedia.pendingMediaBaseKey)) == Data("legacy-blob".utf8))
        h.defaults.removeObject(forKey: scopeA.key(PhoneMedia.pendingMediaBaseKey))

        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let row = PhoneMembership(group: group, title: "Group", peer: peer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(row, key: local)
        let deleted = Mutex<[String]>([])
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_accA" },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { id, _ in deleted.withLock { $0.append(id) } },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: "_acc_A",
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        let tid = UUID()
        try await media.enqueue(PhonePayload(bytes: Data([9, 8, 7]), type: 1, targets: [row], sender: "A"), id: tid)
        #expect(media.trackedUploadFileIDsForTesting.count == 1)

        // Switch to account B: account A's queue is completely invisible and cannot be deleted by B's ACK.
        h.defaults.set("_acc_B", forKey: Constant.currentUserRecordName)
        media.switchAccount(to: "_acc_B")
        #expect(media.trackedUploadFileIDsForTesting.isEmpty)
        let ack = PeerDriveAck(kind: .media, group: group, generation: nowMS, toOwner: true, id: tid, sent: nowMS)
        _ = await media.handleAck(ack, peer: peer)
        #expect(deleted.withLock { $0 }.isEmpty)

        // Signed out (`nil`) blocks persisted storage access completely.
        media.switchAccount(to: nil)
        #expect(media.trackedUploadFileIDsForTesting.isEmpty)

        // Switching back to account A restores A's tracked upload intact.
        h.defaults.set("_acc_A", forKey: Constant.currentUserRecordName)
        media.switchAccount(to: "_acc_A")
        #expect(media.trackedUploadFileIDsForTesting.count == 1)
    }

    @Test("F019: Cross-identity membership merge suppresses legacy rows closed on current identity and closes across all identities")
    func crossIdentityMembershipDeduplicationAndClosing() async throws {
        let current = Curve25519.KeyAgreement.PrivateKey()
        let legacy = Curve25519.KeyAgreement.PrivateKey()
        let peerKey = Curve25519.KeyAgreement.PrivateKey()
        let peer = peerKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: current, legacyIdentity: legacy)
        defer { h.cleanup() }
        // Deliberately pair ONLY on legacy (not current) to verify current's closed tombstone still suppresses legacy.
        pair(h.defaults, local: legacy, peer: peer)

        let nowMS: Int64 = 1_800_000_000_000
        h.push.membershipClock = { Date(timeIntervalSince1970: TimeInterval(nowMS) / 1000) }
        let group = UUID()
        let legacyActive = PhoneMembership(group: group, title: "Friends", peer: peer, owned: true,
                                           generation: nowMS, state: .member)
        let currentClosed = PhoneMembership(group: group, title: "Friends", peer: peer, owned: true,
                                            generation: nowMS, state: .closed)
        _ = h.push.put(legacyActive, key: legacy)
        _ = h.push.put(currentClosed, key: current)

        // Merged memberships MUST honor the closed tombstone from `current` and hide the stale `legacy` row.
        #expect(h.push.memberships().isEmpty)

        // Now test closing an active group duplicated across BOTH identities via endMembership.
        pair(h.defaults, local: current, peer: peer)
        let group2 = UUID()
        let activeLegacy = PhoneMembership(group: group2, title: "Dual", peer: peer, owned: true,
                                           generation: nowMS, state: .member)
        let activeCurrent = PhoneMembership(group: group2, title: "Dual", peer: peer, owned: true,
                                            generation: nowMS + 1, state: .member)
        _ = h.push.put(activeLegacy, key: legacy)
        _ = h.push.put(activeCurrent, key: current)
        #expect(h.push.memberships().count == 1)

        try await h.push.endMembership(activeCurrent)
        #expect(h.push.memberships().isEmpty)
        // tapGroup on a closed membership must reject and not transmit any taps (route revokes from endMembership are expected).
        h.sentPayloads.withLock { $0.removeAll() }
        await #expect(throws: PushError.self) {
            try await h.push.tapGroup(activeCurrent)
        }
        #expect(h.sentPayloads.withLock { $0.filter { $0["action"] != "revoke" } }.isEmpty)
    }

    @Test("F022, F045, F081: Owner defers FPD2 ACK until sibling forwarding and CloudKit bridge succeed, without duplicating inbox")
    func ownerAckWaitsForForwardAndCloudBridge() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let senderKey = Curve25519.KeyAgreement.PrivateKey()
        let siblingKey = Curve25519.KeyAgreement.PrivateKey()
        let senderPeer = senderKey.publicKey.rawRepresentation
        let siblingPeer = siblingKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: owner)
        defer { h.cleanup() }
        pair(h.defaults, local: owner, peer: senderPeer)
        pair(h.defaults, local: owner, peer: siblingPeer)

        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let senderRow = PhoneMembership(group: group, title: "Family", peer: senderPeer, owned: true,
                                        generation: nowMS - 1000, state: .member)
        let siblingRow = PhoneMembership(group: group, title: "Family", peer: siblingPeer, owned: true,
                                         generation: nowMS - 1000, state: .member)
        _ = h.push.put(senderRow, key: owner)
        _ = h.push.put(siblingRow, key: owner)

        let plaintext = Data("hello-flash".utf8)
        let incomingID = UUID()
        let sealed = try PeerDriveMedia.seal(plaintext: plaintext, group: group, type: 1, id: incomingID)
        let pointer = PeerDriveMedia(
            type: 1, group: group, generation: senderRow.generation, toOwner: true,
            id: incomingID, sent: nowMS, size: plaintext.count, contentKey: sealed.key,
            fileID: "drive_from_sender", senderName: "Sender"
        )
        let senderChannel = try PeerChannel(local: owner, peer: senderPeer)

        let bridgeFail = Mutex(true)
        let bridgeCalls = Mutex(0)
        let forwardUploadFail = Mutex(false)
        let forwardUploads = Mutex(0)

        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in
                    if forwardUploadFail.withLock({ $0 }) { throw CancellationError() }
                    forwardUploads.withLock { $0 += 1 }
                    return "cks_\(UUID().uuidString)_fwd1"
                },
                download: { _, _ in sealed.ciphertext },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { bridgedGroup, bridgedData, bridgedType, expectedAcc, _ in
                bridgeCalls.withLock { $0 += 1 }
                #expect(bridgedGroup == group)
                #expect(bridgedData == plaintext)
                #expect(bridgedType == 1)
                #expect(expectedAcc == h.account)
                if bridgeFail.withLock({ $0 }) {
                    throw PeerStorage.Failure.unavailable
                }
            }
        )

        // Attempt 1: CloudKit bridge fails -> inbox committed once, sibling forwarded, but NO FPD2 ACK and NOT marked seen!
        _ = await media.handleIncomingMediaPointer(pointer, peer: senderPeer, route: senderChannel.incoming, systemAlert: false, replacingRemoteBox: "")
        let inboxAfterFirst = try FileManager.default.contentsOfDirectory(at: h.inbox, includingPropertiesForKeys: nil)
        #expect(inboxAfterFirst.count == 1)
        #expect(forwardUploads.withLock { $0 } == 1)
        #expect(bridgeCalls.withLock { $0 } == 1)
        #expect(!h.push.hasSeenMedia(incomingID.uuidString, route: senderChannel.incoming, now: nowMS / 1000))
        #expect(media.pendingMediaCountForTesting == 1)
        let acksAfterFirst = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: owner, peer: senderKey)
            .filter { $0.prefix(4) == PeerDriveAck.magic }
        #expect(acksAfterFirst.isEmpty)

        // Attempt 2: CloudKit bridge succeeds -> no duplicate inbox file or duplicate forward upload, AND FPD2 ACK is sent!
        bridgeFail.withLock { $0 = false }
        await media.syncPendingDownloads()
        let inboxAfterSecond = try FileManager.default.contentsOfDirectory(at: h.inbox, includingPropertiesForKeys: nil)
        #expect(inboxAfterSecond.count == 1)
        #expect(forwardUploads.withLock { $0 } == 1)
        #expect(bridgeCalls.withLock { $0 } == 2)
        #expect(h.push.hasSeenMedia(incomingID.uuidString, route: senderChannel.incoming, now: nowMS / 1000))
        #expect(media.pendingMediaCountForTesting == 0)
        let acksAfterSecond = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: owner, peer: senderKey)
            .compactMap { try? PeerDriveAck.decode($0, now: nowMS) }
        #expect(acksAfterSecond.count == 1 && acksAfterSecond.first?.id == incomingID)

        // Verify F045 CloudKit -> PhoneMedia bridge target filtering and deterministic transfer UUIDs.
        let otherGroupRow = PhoneMembership(group: UUID(), title: "Other", peer: siblingPeer, owned: true,
                                            generation: nowMS, state: .member)
        let joinedRow = PhoneMembership(group: group, title: "Family", peer: siblingPeer, owned: false,
                                        generation: nowMS, state: .member)
        let futureRow = PhoneMembership(group: group, title: "Family", peer: Data(repeating: 9, count: 32), owned: true,
                                        generation: nowMS + PeerDriveMedia.dayMS + 100, state: .member)
        let targets = MessageRoutingHelper.bridgeTargetMemberships(
            for: group,
            createdAtMS: nowMS,
            in: [senderRow, siblingRow, otherGroupRow, joinedRow, futureRow]
        )
        #expect(targets == [senderRow, siblingRow])
        let id1 = MessageRoutingHelper.deterministicBridgeTransferID(groupID: group, recordName: "msg-1")
        let id2 = MessageRoutingHelper.deterministicBridgeTransferID(groupID: group, recordName: "msg-1")
        let id3 = MessageRoutingHelper.deterministicBridgeTransferID(groupID: group, recordName: "msg-2")
        #expect(id1 == id2 && id1 != id3)
    }

    @Test("F036: Group share validation restricts acceptance strictly to Group records in SharedZone")
    func groupShareValidationRejectsPhoneDeliveries() {
        #expect(CKContainer.isAllowedGroupShare(
            containerIdentifier: CKContainer.flashpaperContainerIdentifier,
            zoneName: CKContainer.sharedZoneName,
            rootRecordType: .group
        ))
        #expect(CKContainer.isAllowedGroupShare(
            containerIdentifier: CKContainer.flashpaperContainerIdentifier,
            zoneName: CKContainer.sharedZoneName,
            rootRecordType: nil
        ))
        #expect(!CKContainer.isAllowedGroupShare(
            containerIdentifier: CKContainer.flashpaperContainerIdentifier,
            zoneName: PeerStorage.deliveryZoneName,
            rootRecordType: PeerStorage.deliveryRecordType
        ))
        #expect(!CKContainer.isAllowedGroupShare(
            containerIdentifier: CKContainer.flashpaperContainerIdentifier,
            zoneName: CKContainer.sharedZoneName,
            rootRecordType: PeerStorage.deliveryRecordType
        ))
        #expect(!CKContainer.isAllowedGroupShare(
            containerIdentifier: "iCloud.com.other.app",
            zoneName: CKContainer.sharedZoneName,
            rootRecordType: .group
        ))
    }

    @Test("F048: GroupAvatarCache survives purged CKAsset temp files, scopes by account, and identifies records needing refetch")
    func groupAvatarCacheDurabilityAndRefetchDetection() throws {
        let scratch = FileManager.default.temporaryDirectory.appendingPathComponent("f048-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: scratch) }

        let accA = try #require(AccountScope(recordName: "_f048_A"))
        let accB = try #require(AccountScope(recordName: "_f048_B"))
        let bytes = try makeJPEG(color: .systemGreen)

        let zoneID = CKRecordZone.ID(zoneName: CKContainer.sharedZoneName, ownerName: CKCurrentUserDefaultName)
        let tempAsset1 = scratch.appendingPathComponent("asset1.jpg")
        try bytes.write(to: tempAsset1)
        let rec1 = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "g1", zoneID: zoneID))
        rec1[GroupKey.avatar] = CKAsset(fileURL: tempAsset1)

        let tempAsset2 = scratch.appendingPathComponent("asset2.jpg")
        try bytes.write(to: tempAsset2)
        let rec2 = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "g2", zoneID: zoneID))
        rec2[GroupKey.avatar] = CKAsset(fileURL: tempAsset2)

        // Cache rec1 only, then delete BOTH underlying temp files (simulating CloudKit cache purge).
        GroupAvatarCache.cacheReadableAvatars(for: [rec1], scope: .private, account: accA, base: scratch)
        try FileManager.default.removeItem(at: tempAsset1)
        try FileManager.default.removeItem(at: tempAsset2)

        #expect(GroupAvatarCache.avatarData(for: rec1, scope: .private, account: accA, base: scratch) == bytes)
        #expect(GroupAvatarCache.avatarData(for: rec1, scope: .private, account: accB, base: scratch) == nil)
        #expect(GroupAvatarCache.recordsNeedingAvatarRefetch(in: [rec1, rec2], scope: .private, account: accA, base: scratch) == [rec2.recordID])

        // Pruning while retaining no records removes cached avatar file.
        GroupAvatarCache.prune(retaining: [], scopes: [], account: accA, base: scratch)
        #expect(GroupAvatarCache.avatarData(for: rec1, scope: .private, account: accA, base: scratch) == nil)
    }

    @Test("F074: Partial multi-recipient enqueue retries failed FPD1 pointers and prunes unpaired peers")
    func partialMultiRecipientEnqueueRetryAndUnpairPrune() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peerAKey = Curve25519.KeyAgreement.PrivateKey()
        let peerBKey = Curve25519.KeyAgreement.PrivateKey()
        let peerA = peerAKey.publicKey.rawRepresentation
        let peerB = peerBKey.publicKey.rawRepresentation
        let peerBChannel = try PeerChannel(local: local, peer: peerB)
        let failRoutes = LockedBox<Set<String>>([peerBChannel.destination])
        let h = try makeHarness(identity: local, failForRoutes: failRoutes)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peerA)
        pair(h.defaults, local: local, peer: peerB)

        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let rowA = PhoneMembership(group: group, title: "Squad", peer: peerA, owned: true, generation: nowMS, state: .member)
        let rowB = PhoneMembership(group: group, title: "Squad", peer: peerB, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(rowA, key: local)
        _ = h.push.put(rowB, key: local)

        let deleted = Mutex<[String]>([])
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_multi" },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { id, _ in deleted.withLock { $0.append(id) } },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        // Peer B push fails during enqueue -> durable retry entry is recorded and enqueue succeeds for Peer A.
        let tid1 = UUID()
        try await media.enqueue(PhonePayload(bytes: Data([1, 2, 3]), type: 1, targets: [rowA, rowB], sender: "Owner"), id: tid1)
        #expect(media.outboundPointerCountForTesting == 1)

        // Recover Peer B route and run refresh() -> retryPendingOutboundPointers delivers FPD1 to Peer B.
        failRoutes.withLock { $0.removeAll() }
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(media.outboundPointerCountForTesting == 0)
        let sentToB = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: local, peer: peerBKey)
            .compactMap { try? PeerDriveMedia.decode($0, now: nowMS) }
        #expect(sentToB.count == 1 && sentToB.first?.id == tid1)

        // Second send where Peer B fails, then Peer B is unpaired: retirePeer must prune retry & pendingPeers.
        _ = failRoutes.withLock { $0.insert(peerBChannel.destination) }
        let tid2 = UUID()
        try await media.enqueue(PhonePayload(bytes: Data([4, 5, 6]), type: 1, targets: [rowA, rowB], sender: "Owner"), id: tid2)
        #expect(media.outboundPointerCountForTesting == 1)
        let secondFileID = try #require(media.trackedUploadFileIDsForTesting.last)
        _ = h.push.unpair(peerB)
        #expect(media.outboundPointerCountForTesting == 0)
        #expect(media.trackedUploadPendingPeersForTesting(fileID: secondFileID) == [peerA.pushBase64])

        // Now Peer A ACKs -> blob is immediately deleted without waiting 24h for unpaired Peer B.
        let ackA = PeerDriveAck(kind: .media, group: group, generation: nowMS, toOwner: true, id: tid2, sent: nowMS)
        _ = await media.handleAck(ackA, peer: peerA)
        #expect(deleted.withLock { $0 }.contains(secondFileID))
    }

    @Test("The owner's group picture reaches a joined phone, updates when it changes and is resent on request")
    func groupPictureReachesJoinedPhone() async throws {
        let ownerKey = Curve25519.KeyAgreement.PrivateKey()
        let memberKey = Curve25519.KeyAgreement.PrivateKey()
        let owner = try makeHarness(identity: ownerKey), member = try makeHarness(identity: memberKey)
        defer { owner.cleanup(); member.cleanup() }
        let ownerPeer = ownerKey.publicKey.rawRepresentation, memberPeer = memberKey.publicKey.rawRepresentation
        pair(owner.defaults, local: ownerKey, peer: memberPeer)
        pair(member.defaults, local: memberKey, peer: ownerPeer)
        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let ownedRow = PhoneMembership(group: group, title: "Trip", peer: memberPeer, owned: true, generation: nowMS, state: .member)
        let joinedRow = PhoneMembership(group: group, title: "Trip", peer: ownerPeer, owned: false, generation: nowMS, state: .member)
        _ = owner.push.put(ownedRow, key: ownerKey)
        _ = member.push.put(joinedRow, key: memberKey)

        let blobs = Mutex<[String: Data]>([:])
        let transport = PeerDeliveryTransport(
            upload: { data in let id = "cks_\(UUID().uuidString)_picture"; blobs.withLock { $0[id] = data }; return id },
            download: { id, _ in
                guard let data = blobs.withLock({ $0[id] }) else { throw PeerStorage.Failure.notFound }
                return data
            },
            delete: { id, _ in _ = blobs.withLock { $0.removeValue(forKey: id) } },
            sweepExpired: { _, _, _ in 0 },
            purgeAll: { _ in }
        )
        let avatar = LockedBox(try #require(makeSolidImage(size: CGSize(width: 800, height: 600), color: .red).pngData()))
        func media(_ h: IsolatedHarness, picture: PhoneMedia.RosterSnapshotProvider?) -> PhoneMedia {
            PhoneMedia(push: h.push, transport: transport, notifications: h.notifications, account: h.account,
                       nowMS: { nowMS }, inboxDirectory: h.inbox, loadInbox: {}, cloudBridge: { _, _, _, _, _ in },
                       rosterSnapshot: { _ in nil }, pictureSnapshot: picture, profilePayload: { nil })
        }
        let sender = media(owner, picture: { _ in PhoneGroupPicture.encode(avatar.withLock { $0 }) })
        let receiver = media(member, picture: nil)
        func snapshots() throws -> [PeerDriveSnapshot] {
            try decodeSentPackets(owner.sentPayloads.withLock { $0 }, local: ownerKey, peer: memberKey)
                .compactMap { try? PeerDriveSnapshot.decode($0, now: nowMS) }
        }

        sender.refresh()
        await sender.waitForSyncForTesting()
        let first = try #require(try snapshots().last)
        #expect(first.kind == PeerDriveSnapshot.pictureKind && !first.toOwner)
        #expect(await receiver.handleIncomingSnapshot(first, peer: ownerPeer) == .newData)
        let red = try #require(member.push.groupPicture(for: joinedRow))
        #expect(red.size == CGSize(width: 512, height: 512))

        // Nothing changed, so nothing is sent again.
        sender.refresh()
        await sender.waitForSyncForTesting()
        #expect(try snapshots().count == 1)

        avatar.withLock { $0 = makeSolidImage(size: CGSize(width: 512, height: 512), color: .blue).pngData()! }
        sender.groupsDidChange()
        while try snapshots().count < 2 { try await Task.sleep(for: .milliseconds(10)) }
        await sender.waitForSyncForTesting()
        let second = try #require(try snapshots().last)
        _ = await receiver.handleIncomingSnapshot(second, peer: ownerPeer)
        #expect(member.push.groupPicture(for: joinedRow)?.pngData() != red.pngData())

        let request = PeerDriveAck(kind: .rosterRequest, group: group, generation: nowMS, toOwner: true, id: UUID(), sent: nowMS)
        _ = await sender.handleAck(request, peer: memberPeer)
        #expect(try snapshots().count == 3)

        // A member grid takes over from the picture, and only an owner may describe the group.
        let grid = try #require(PhoneRoster.encode([.init(name: "Joe", photo: nil)], showMembers: true))
        member.push.storeRoster(grid, sent: nowMS, for: joinedRow, local: memberPeer)
        #expect(member.push.groupPicture(for: joinedRow) == nil)
        #expect(PhoneGroupPicture.encode(try GroupIcon(mark: .members).pngData()) == nil)
        #expect(PhoneGroupPicture.encode(try GroupIcon(mark: .emoji("🔥")).pngData()) != nil)
        #expect(await PhoneGroupPicture.decode(Data("not a picture".utf8)) == nil)
        #expect(throws: (any Error).self) {
            try PeerDriveSnapshot(kind: PeerDriveSnapshot.pictureKind, group: group, generation: nowMS, toOwner: true, id: UUID(),
                                  sent: nowMS, size: 10, contentKey: Data(count: 32), fileID: "cks_x").encode()
        }
    }

    @Test("Inviting several people makes one link each and keeps the links made before a failure")
    func batchInviteLinks() async throws {
        var made = 0
        func link() throws -> URL { made += 1; return URL(string: "https://example.com/\(made)")! }
        #expect(Set(try await PeerPush.collectLinks(count: 5) { try link() }).count == 5)
        #expect(try await PeerPush.collectLinks(count: 500) { try link() }.count == PeerPush.maximumBatchLinks)
        made = 0
        let partial = try await PeerPush.collectLinks(count: 5) {
            if made == 3 { throw PushError.rejected(429) }
            return try link()
        }
        #expect(partial.count == 3)
        await #expect(throws: PushError.self) { _ = try await PeerPush.collectLinks(count: 2) { throw PushError.unavailable } }
    }

    @Test("A failed push to the only recipient keeps the uploaded video and delivers it later")
    func singleRecipientPushFailureIsRetried() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peerKey = Curve25519.KeyAgreement.PrivateKey()
        let peer = peerKey.publicKey.rawRepresentation
        let failRoutes = LockedBox<Set<String>>([try PeerChannel(local: local, peer: peer).destination])
        let h = try makeHarness(identity: local, failForRoutes: failRoutes)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)
        let nowMS: Int64 = 1_800_000_000_000
        let row = PhoneMembership(group: UUID(), title: "Duo", peer: peer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(row, key: local)
        let deleted = Mutex<[String]>([])
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_single" },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { id, _ in deleted.withLock { $0.append(id) } },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )
        let id = UUID()
        try await media.enqueue(PhonePayload(bytes: Data([1, 2, 3]), type: 3, targets: [row], sender: "Owner"), id: id)
        #expect(media.outboundPointerCountForTesting == 1)
        #expect(deleted.withLock { $0 }.isEmpty)

        failRoutes.withLock { $0.removeAll() }
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(media.outboundPointerCountForTesting == 0)
        let sent = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: local, peer: peerKey)
            .compactMap { try? PeerDriveMedia.decode($0, now: nowMS) }
        #expect(sent.map(\.id) == [id])
    }

    @Test("F076, F168: Photo-only profile decodes cleanly and corrupt FPD3 snapshots are discarded without sending FPD2 ACK")
    func photoOnlyProfileAndCorruptFPD3NoAck() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let memberKey = Curve25519.KeyAgreement.PrivateKey()
        let memberPeer = memberKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: owner)
        defer { h.cleanup() }
        pair(h.defaults, local: owner, peer: memberPeer)

        // 0-byte name + valid JPEG decodes as a photo-only PhoneProfile (F076).
        let jpeg = try makeJPEG(color: .systemOrange)
        let photoOnly = try #require(PhoneProfile(payload: Data([0]) + jpeg, sent: 1_800_000_000_000))
        #expect(photoOnly.name == nil && photoOnly.jpeg != nil)

        // Corrupt FPD3 payload (invalid UTF-8 name length 255) must NOT trigger FPD2 ACK (F168).
        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let row = PhoneMembership(group: group, title: "Art", peer: memberPeer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(row, key: owner)

        let corruptPayload = Data([255, 0xFF, 0xFE])
        let snapID = UUID()
        let sealed = try PeerDriveSnapshot.seal(plaintext: corruptPayload, group: group, kind: PeerDriveSnapshot.profileKind, id: snapID)
        let pointer = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.profileKind, group: group, generation: nowMS, toOwner: true,
            id: snapID, sent: nowMS, size: corruptPayload.count, contentKey: sealed.key, fileID: "drive_corrupt"
        )
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_unused" },
                download: { _, _ in sealed.ciphertext },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        _ = await media.handleIncomingSnapshot(pointer, peer: memberPeer, route: try PeerChannel(local: owner, peer: memberPeer).incoming)
        #expect(media.pendingSnapshotCountForTesting == 0)
        let acks = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: owner, peer: memberKey)
            .filter { $0.prefix(4) == PeerDriveAck.magic }
        #expect(acks.isEmpty)
    }

    @Test("F077: Renaming a group preserves cached member PhoneProfile via ProfileCacheKey")
    func groupRenamePreservesPhoneProfileCache() throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try makeHarness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)

        let group = UUID()
        let initial = PhoneMembership(group: group, title: "Old Title", peer: peer, owned: true, generation: 100, state: .member)
        _ = h.push.put(initial, key: local)
        let jpeg = try makeJPEG(color: .systemTeal)
        h.push.remember(.explicit(PhoneProfile(name: "Taylor", jpeg: jpeg, sent: 200)), for: initial, local: local.publicKey.rawRepresentation)

        let renamed = PhoneMembership(group: group, title: "Renamed Title", peer: peer, owned: true, generation: 100, state: .member)
        #expect(ProfileCacheKey(row: initial, local: local.publicKey.rawRepresentation) == ProfileCacheKey(row: renamed, local: local.publicKey.rawRepresentation))
        _ = h.push.put(renamed, key: local)
        let cached = try #require(h.push.profiles.read(renamed, local: local.publicKey.rawRepresentation))
        #expect(cached.name == "Taylor" && cached.jpeg != nil)
    }

    @Test("F080: Early FPD1/FPD3 during joining never burn replay IDs, delivered alerts sort FPG1 first, and duplicate FPD1 re-ACKs")
    func joiningRaceReplayPreservationOrderingAndDuplicateAck() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let ownerKey = Curve25519.KeyAgreement.PrivateKey()
        let ownerPeer = ownerKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: ownerPeer)

        let nowSec = Int64(Date().timeIntervalSince1970)
        let nowMS: Int64 = nowSec * 1000
        let group = UUID()
        let joiningRow = PhoneMembership(group: group, title: "Club", peer: ownerPeer, owned: false,
                                         generation: nowMS, state: .joining)
        _ = h.push.put(joiningRow, key: local)

        let plaintext = Data("after-confirm".utf8)
        let mediaID = UUID()
        let sealed = try PeerDriveMedia.seal(plaintext: plaintext, group: group, type: 1, id: mediaID)
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_x" },
                download: { _, _ in sealed.ciphertext },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        let sender = try PeerChannel(local: ownerKey, peer: local.publicKey.rawRepresentation)
        let pointer = PeerDriveMedia(
            type: 1, group: group, generation: nowMS, toOwner: false, id: mediaID,
            sent: nowMS, size: plaintext.count, contentKey: sealed.key, fileID: "drive_early", senderName: "Owner"
        )
        let fpd1Box = try sender.sealBytes(pointer.encode())
        let confirmBox = try sender.sealBytes(
            GroupSignal(action: .confirm, group: group, generation: nowMS, sentAt: nowSec).encode()
        )
        let snapBox = try sender.sealBytes(
            PeerDriveSnapshot(
                kind: PeerDriveSnapshot.rosterKind, group: group, generation: nowMS, toOwner: false,
                id: UUID(), sent: nowMS, size: 10, contentKey: Data(repeating: 3, count: 32), fileID: "drive_r"
            ).encode()
        )

        // Delivered Notification Center ordering must prioritize FPG1 (.confirm) < FPD3 < FPD1.
        let ordered = h.push.orderedDeliveredPeerPayloads([
            ("fpd1", ["route": sender.destination, "box": fpd1Box]),
            ("fpd3", ["route": sender.destination, "box": snapBox]),
            ("confirm", ["route": sender.destination, "box": confirmBox]),
        ])
        #expect(ordered.map(\.identifier) == ["confirm", "fpd3", "fpd1"])

        // FPD1 arriving while still `.joining` returns `.noData` WITHOUT recording its replay ID.
        let earlyResult = await h.push.receive(["route": sender.destination, "box": fpd1Box])
        #expect(earlyResult == .noData)
        #expect(media.pendingMediaCountForTesting == 0)

        // Confirm membership, then re-deliver the exact same FPD1 -> now downloads and commits cleanly!
        _ = await h.push.receive(["route": sender.destination, "box": confirmBox])
        let deliveredResult = await h.push.receive(["route": sender.destination, "box": fpd1Box])
        #expect(deliveredResult == .newData)
        #expect(try FileManager.default.contentsOfDirectory(at: h.inbox, includingPropertiesForKeys: nil).count == 1)

        // Re-delivering the already-seen FPD1 must NOT re-enqueue download, and MUST re-emit FPD2 ACK (rate-limited).
        h.sentPayloads.withLock { $0.removeAll() }
        var mono = ContinuousClock.now
        let mediaDup = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_x" },
                download: { _, _ in Issue.record("Should not re-download seen media"); throw PeerStorage.Failure.invalid },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            monotonicNow: { mono },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )
        _ = mediaDup // binds as h.push.mediaObserver
        let dupResult = await h.push.receive(["route": sender.destination, "box": fpd1Box])
        #expect(dupResult == .noData)
        let dupAcks = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: local, peer: ownerKey)
            .compactMap { try? PeerDriveAck.decode($0, now: nowMS) }
        #expect(dupAcks.count == 1 && dupAcks.first?.id == mediaID)
        // Immediate second duplicate within cooldown is rate-limited.
        h.sentPayloads.withLock { $0.removeAll() }
        _ = await h.push.receive(["route": sender.destination, "box": fpd1Box])
        #expect(h.sentPayloads.withLock { $0 }.isEmpty)
        mono = mono + .seconds(31)
        _ = await h.push.receive(["route": sender.destination, "box": fpd1Box])
        #expect(!h.sentPayloads.withLock { $0 }.isEmpty)
    }

    @Test("F086, F180, F181: PeerStorage classifies backends, rejects unsupported/mismatched pointers without discarding pending media, and rejects blank keys")
    func peerStorageBackendClassificationAndRetention() async throws {
        let root = UUID().uuidString
        #expect(try PeerStorage.parseBackend("cks_\(root)_abC-1") == .cloudKitShare(name: root, guid: "abC-1", environment: nil))
        #expect(try PeerStorage.parseBackend("ckd_\(root)_abC-1") == .cloudKitShare(name: root, guid: "abC-1", environment: .development))
        #expect(try PeerStorage.parseBackend("ckp_\(root)_abC-1") == .cloudKitShare(name: root, guid: "abC-1", environment: .production))
        #expect(try PeerStorage.parseBackend("ck1_\(root)") == .cloudKitPublic(recordName: "ck1_\(root)"))
        #expect(try PeerStorage.parseBackend("snapFile_99") == .googleDrive(fileID: "snapFile_99"))
        #expect(try PeerStorage.parseBackend("ck2_\(root)_future") == .unsupported(prefix: "ck2_"))
        #expect(try PeerStorage.parseBackend("cks2_\(root)_future") == .unsupported(prefix: "cks2_"))

        // Downloading unsupported format or mismatched CloudKit environment throws typed non-discardable failures.
        let storage = PeerStorage()
        await #expect(throws: PeerStorage.Failure.unsupportedFormat) {
            _ = try await storage.download(fileID: "ck2_\(root)_future", limit: 128)
        }
        let wrongEnvPrefix = PeerStorage.currentCloudKitEnvironment == .development ? "ckp_" : "ckd_"
        let wrongEnv = PeerStorage.currentCloudKitEnvironment == .development
            ? PeerStorage.CloudKitEnvironment.production
            : .development
        await #expect(throws: PeerStorage.Failure.environmentMismatch(expected: PeerStorage.currentCloudKitEnvironment, actual: wrongEnv)) {
            _ = try await storage.download(fileID: "\(wrongEnvPrefix)\(root)_guid1", limit: 128)
        }

        // Blank / whitespace API key is rejected (F181).
        #expect(throws: PeerStorage.Failure.invalid) {
            _ = try PeerStorage.request(id: "drive123", key: "   \n\t  ")
        }

        // PhoneMedia retains pending media on unsupportedFormat/environmentMismatch, but discards on Failure.invalid (F086/F089/F180).
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try makeHarness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)
        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let row = PhoneMembership(group: group, title: "G", peer: peer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(row, key: local)
        let route = try PeerChannel(local: local, peer: peer).incoming

        let errorToThrow = Mutex<PeerStorage.Failure>(.unsupportedFormat)
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_x" },
                download: { _, _ in throw errorToThrow.withLock { $0 } },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        let ptr = PeerDriveMedia(
            type: 1, group: group, generation: nowMS, toOwner: true, id: UUID(),
            sent: nowMS, size: 10, contentKey: Data(repeating: 4, count: 32), fileID: "ck2_\(root)_future", senderName: "A"
        )
        _ = await media.handleIncomingMediaPointer(ptr, peer: peer, route: route, systemAlert: false, replacingRemoteBox: "")
        #expect(media.pendingMediaCountForTesting == 1)

        errorToThrow.withLock { $0 = .environmentMismatch(expected: .development, actual: .production) }
        await media.syncPendingDownloads()
        #expect(media.pendingMediaCountForTesting == 1)

        errorToThrow.withLock { $0 = .invalid }
        await media.syncPendingDownloads()
        #expect(media.pendingMediaCountForTesting == 0)
    }

    @Test("F089, F112, F139: PeerStorage enforces streaming didWriteData byte ceiling, Range 206, and bounded credential-stripping HTTPS redirects")
    func peerStorageStreamingGuardAndRedirectPolicy() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [Pack3PeerStorageProtocol.self]

        // 1. Limit above 64 MiB + 1 MiB ceiling is rejected immediately (F112).
        #expect(throws: PeerStorage.Failure.invalid) {
            _ = try PeerStorage.request(id: "file1", key: "secret", limit: PeerStorage.maximumDownloadBytes + 1)
        }

        // 2. Valid Range header + HTTP 206 succeeds.
        let req = try PeerStorage.request(id: "file1", key: "api-key-123", limit: 8)
        #expect(req.value(forHTTPHeaderField: "Range") == "bytes=0-8")
        Pack3PeerStorageProtocol.seenRequests.withLock { $0.removeAll() }
        Pack3PeerStorageProtocol.mode.withLock { $0 = .exact(status: 206, body: Data(repeating: 0xAA, count: 8)) }
        let ok = try await PeerStorage.executeDownload(request: req, limit: 8, configuration: config)
        #expect(ok == Data(repeating: 0xAA, count: 8))

        // 3. Oversized chunked stream (unknown Content-Length) cancels via didWriteData -> Failure.invalid (F089).
        Pack3PeerStorageProtocol.seenRequests.withLock { $0.removeAll() }
        Pack3PeerStorageProtocol.mode.withLock {
            $0 = .streamChunks(status: 200, expectedLength: -1, chunks: [Data(repeating: 1, count: 6), Data(repeating: 2, count: 6)])
        }
        await #expect(throws: PeerStorage.Failure.invalid) {
            _ = try await PeerStorage.executeDownload(request: req, limit: 8, configuration: config)
        }

        // 4. Allowlisted redirect to googleusercontent.com follows redirect AND strips X-Goog-Api-Key & X-Ios-Bundle-Identifier (F139).
        Pack3PeerStorageProtocol.seenRequests.withLock { $0.removeAll() }
        Pack3PeerStorageProtocol.mode.withLock {
            $0 = .redirectChain(
                hops: ["https://lh3.googleusercontent.com/drive-blob/file1"],
                finalBody: Data(repeating: 0xBB, count: 8)
            )
        }
        let redirected = try await PeerStorage.executeDownload(request: req, limit: 8, configuration: config)
        #expect(redirected == Data(repeating: 0xBB, count: 8))
        let requests = Pack3PeerStorageProtocol.seenRequests.withLock { $0 }
        #expect(requests.count == 2)
        #expect(requests[0].value(forHTTPHeaderField: "X-Goog-Api-Key") == "api-key-123")
        #expect(requests[1].url?.host == "lh3.googleusercontent.com")
        #expect(requests[1].value(forHTTPHeaderField: "X-Goog-Api-Key") == nil)
        #expect(requests[1].value(forHTTPHeaderField: "X-Ios-Bundle-Identifier") == nil)
        #expect(requests[1].value(forHTTPHeaderField: "Range") == "bytes=0-8")

        // 5. Redirects to evil host, HTTP downgrade, userinfo URL, or >5 hops are rejected with .unavailable (F139).
        for badHop in [
            "https://evil.example.com/file1",
            "http://www.googleapis.com/file1",
            "https://user:pass@www.googleapis.com/file1",
            "https://www.googleapis.com:8443/file1",
        ] {
            Pack3PeerStorageProtocol.seenRequests.withLock { $0.removeAll() }
            Pack3PeerStorageProtocol.mode.withLock { $0 = .redirectChain(hops: [badHop], finalBody: Data(repeating: 1, count: 8)) }
            await #expect(throws: PeerStorage.Failure.unavailable) {
                _ = try await PeerStorage.executeDownload(request: req, limit: 8, configuration: config)
            }
        }
        Pack3PeerStorageProtocol.seenRequests.withLock { $0.removeAll() }
        Pack3PeerStorageProtocol.mode.withLock {
            $0 = .redirectChain(
                hops: (1...6).map { "https://lh\($0).googleusercontent.com/hop\($0)" },
                finalBody: Data(repeating: 1, count: 8)
            )
        }
        await #expect(throws: PeerStorage.Failure.unavailable) {
            _ = try await PeerStorage.executeDownload(request: req, limit: 8, configuration: config)
        }
    }

    @Test("F108: PhotoLibraryAsset detects MP4 vs QuickTime video container formats from ftyp header and extension fallback")
    func videoContainerFormatDetection() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("f108-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        // MP4 bytes saved with a .mov extension still resolve as public.mpeg-4 via ftyp header.
        let mp4Header = Data([0, 0, 0, 0x18]) + Data("ftypisom".utf8) + Data(repeating: 0, count: 12)
        let disguisedMP4 = dir.appendingPathComponent("clip.mov")
        try mp4Header.write(to: disguisedMP4)
        #expect(PhotoLibraryAsset.videoContainerFormat(for: disguisedMP4) == .mpeg4)

        // QuickTime bytes saved with a .mp4 extension resolve as com.apple.quicktime-movie via ftyp header.
        let qtHeader = Data([0, 0, 0, 0x14]) + Data("ftypqt  ".utf8) + Data(repeating: 0, count: 8)
        let disguisedMOV = dir.appendingPathComponent("clip.mp4")
        try qtHeader.write(to: disguisedMOV)
        #expect(PhotoLibraryAsset.videoContainerFormat(for: disguisedMOV) == .quickTime)

        // Unreadable / non-ISO fallback uses path extension.
        let fallbackMP4 = dir.appendingPathComponent("missing.mp4")
        let fallbackMOV = dir.appendingPathComponent("missing.mov")
        #expect(PhotoLibraryAsset.videoContainerFormat(for: fallbackMP4) == .mpeg4)
        #expect(PhotoLibraryAsset.videoContainerFormat(for: fallbackMOV) == .quickTime)
    }

    @Test("F138, F163: Failed deletion preserves empty-pendingPeers retry entry, terminal invalid evicts, key reset & flush clear tracked uploads")
    func deliveryDeletionRetryKeyResetAndFlush() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try makeHarness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)

        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let row = PhoneMembership(group: group, title: "G", peer: peer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(row, key: local)

        let deleteError = Mutex<Error?>(PeerStorage.Failure.unavailable)
        let deleteAttempts = Mutex<[String]>([])
        let purgeCalls = Mutex(0)
        let sweepCalls = Mutex(0)
        let root1 = UUID().uuidString
        let root2 = UUID().uuidString
        let nextUploadID = Mutex("cks_\(root1)_g1")

        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in nextUploadID.withLock { $0 } },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { id, _ in
                    deleteAttempts.withLock { $0.append(id) }
                    if let err = deleteError.withLock({ $0 }) { throw err }
                },
                sweepExpired: { _, _, _ in
                    sweepCalls.withLock { $0 += 1 }
                    return 1
                },
                purgeAll: { _ in purgeCalls.withLock { $0 += 1 } }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        let tid1 = UUID()
        try await media.enqueue(PhonePayload(bytes: Data([1, 2, 3]), type: 1, targets: [row], sender: "A"), id: tid1)
        let file1 = "cks_\(root1)_g1"
        // ACK arrives while transport.delete fails -> pendingPeers is durably cleared to empty, entry retained for retry (F163).
        _ = await media.handleAck(PeerDriveAck(kind: .media, group: group, generation: nowMS, toOwner: true, id: tid1, sent: nowMS), peer: peer)
        #expect(media.trackedUploadPendingPeersForTesting(fileID: file1) == [])

        // Terminal Failure.invalid during retry evicts the tracked entry cleanly (F138).
        deleteError.withLock { $0 = PeerStorage.Failure.invalid }
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(media.trackedUploadPendingPeersForTesting(fileID: file1) == nil)
        #expect(sweepCalls.withLock { $0 } == 1)
        // Second sync within 6h does not repeat zone sweep.
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(sweepCalls.withLock { $0 } == 1)

        // didFlushDeliveryRecordNames removes matching cks_<recordName>_... uploads; purgeAllForKeyReset invokes purgeAll.
        nextUploadID.withLock { $0 = "cks_\(root2)_g2" }
        try await media.enqueue(PhonePayload(bytes: Data([4, 5]), type: 1, targets: [row], sender: "A"), id: UUID())
        #expect(media.trackedUploadFileIDsForTesting == ["cks_\(root2)_g2"])
        media.didFlushDeliveryRecordNames([root2], account: h.account)
        #expect(media.trackedUploadFileIDsForTesting.isEmpty)

        await media.purgeAllForKeyReset()
        #expect(purgeCalls.withLock { $0 } == 1)

        // Verify PhoneDelivery flush-window cutoff helper (F138).
        let nowDate = Date(timeIntervalSince1970: 1_800_000_000)
        #expect(MessageRoutingHelper.shouldFlushPhoneDelivery(creationDate: nowDate.addingTimeInterval(-8 * 86_400), window: .oneWeek, now: nowDate))
        #expect(!MessageRoutingHelper.shouldFlushPhoneDelivery(creationDate: nowDate.addingTimeInterval(-2 * 86_400), window: .oneWeek, now: nowDate))
        #expect(MessageRoutingHelper.shouldFlushPhoneDelivery(creationDate: nil, window: .all, now: nowDate))
    }

    @Test("F146: ProfileName.syncCachedAvatar preserves cached avatar on rename/conflict with purged CKAsset fileURL and clears when avatar removed")
    func profileSyncCachedAvatarPreservation() throws {
        let suite = "f146.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let ownerID = CKRecord.ID(recordName: "_f146_user")
        let alias = CKRecord(recordType: .userAlias, recordID: CKRecord.ID(recordName: "alias-1"))
        alias[UserAliasKey.creator] = CKRecord.Reference(recordID: ownerID, action: .none)
        let avatarBytes = try makeJPEG(color: .systemPurple)
        let temp = FileManager.default.temporaryDirectory.appendingPathComponent("f146-\(UUID().uuidString).jpg")
        try avatarBytes.write(to: temp)
        alias[UserAliasKey.avatar] = CKAsset(fileURL: temp)

        defaults.set(ownerID.recordName, forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: alias), forKey: Constant.userAccount)
        ProfileName.syncCachedAvatar(for: alias, uploadedAvatar: avatarBytes, defaults: defaults)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == avatarBytes)

        // Simulate rename-only save / serverRecordChanged where CKAsset points to a purged temp file.
        try FileManager.default.removeItem(at: temp)
        ProfileName.syncCachedAvatar(for: alias, uploadedAvatar: nil, defaults: defaults)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == avatarBytes)

        // Explicitly removing the avatar clears the cache.
        alias[UserAliasKey.avatar] = nil
        defaults.set(try CKRecord.archive(record: alias), forKey: Constant.userAccount)
        ProfileName.syncCachedAvatar(for: alias, uploadedAvatar: nil, defaults: defaults)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == nil)
    }

    @Test("F147: Remote inbox refresh indicator is decoupled from local inboxURLsSubject")
    func remoteInboxRefreshDecoupledFromLocalState() {
        let originalRemote = Current.isFetchingRemoteInboxSubject.value
        let originalInbox = Current.inboxURLsSubject.value
        defer {
            Current.isFetchingRemoteInboxSubject.send(originalRemote)
            Current.inboxURLsSubject.send(originalInbox)
        }
        Current.inboxURLsSubject.send(.completedFetching([]))
        Current.isFetchingRemoteInboxSubject.send(true)
        #expect(Current.isFetchingRemoteInboxSubject.value == true)
        if case .completedFetching = Current.inboxURLsSubject.value {} else {
            Issue.record("Local inbox snapshot should remain .completedFetching while remote fetch runs")
        }
        Current.isFetchingRemoteInboxSubject.send(false)
        #expect(Current.isFetchingRemoteInboxSubject.value == false)
    }

    @Test("F157: SnapshotCacheKey scopes profile and roster publishing by generation and local identity")
    func snapshotCacheKeyPublishesAcrossRejoinGenerations() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try makeHarness(identity: owner)
        defer { h.cleanup() }
        pair(h.defaults, local: owner, peer: peer)

        let group = UUID()
        let gen1Row = PhoneMembership(group: group, title: "Crew", peer: peer, owned: true, generation: 1000, state: .member)
        let gen2Row = PhoneMembership(group: group, title: "Crew", peer: peer, owned: true, generation: 2000, state: .member)
        let k1 = PhoneMedia.SnapshotCacheKey(row: gen1Row, local: owner.publicKey.rawRepresentation)
        let k2 = PhoneMedia.SnapshotCacheKey(row: gen2Row, local: owner.publicKey.rawRepresentation)
        let k3 = PhoneMedia.SnapshotCacheKey(row: gen1Row, local: Data(repeating: 7, count: 32))
        #expect(k1 != k2 && k1 != k3)

        let rosterUploads = Mutex(0)
        let rosterBody = try #require(PhoneRoster.encode([.init(name: "Owner")], showMembers: true))
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in
                    rosterUploads.withLock { $0 += 1 }
                    return "cks_\(UUID().uuidString)_r"
                },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { 1_800_000_000_000 },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in },
            rosterSnapshot: { _ in rosterBody },
            profilePayload: { nil }
        )

        _ = h.push.put(gen1Row, key: owner)
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(rosterUploads.withLock { $0 } == 1)
        // Same generation with unchanged roster digest is deduplicated.
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(rosterUploads.withLock { $0 } == 1)
        // Rejoining at generation 2000 MUST publish a fresh roster even with identical roster bytes!
        _ = h.push.put(gen2Row, key: owner)
        media.refresh()
        await media.waitForSyncForTesting()
        #expect(rosterUploads.withLock { $0 } == 2)
    }

    @Test("F161: Transfer IDs are composite-scoped, case-normalized, keyed by fileID on upload, and re-minted on owner forward")
    func transferIDIsolationAndFreshForwardUUID() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let senderKey = Curve25519.KeyAgreement.PrivateKey()
        let siblingKey = Curve25519.KeyAgreement.PrivateKey()
        let senderPeer = senderKey.publicKey.rawRepresentation
        let siblingPeer = siblingKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: owner)
        defer { h.cleanup() }
        pair(h.defaults, local: owner, peer: senderPeer)
        pair(h.defaults, local: owner, peer: siblingPeer)

        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let senderRow = PhoneMembership(group: group, title: "G", peer: senderPeer, owned: true, generation: nowMS, state: .member)
        let siblingRow = PhoneMembership(group: group, title: "G", peer: siblingPeer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(senderRow, key: owner)
        _ = h.push.put(siblingRow, key: owner)

        let uploadCounter = Mutex(0)
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in
                    let n = uploadCounter.withLock { $0 += 1; return $0 }
                    return "cks_\(UUID().uuidString)_f\(n)"
                },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )

        // Two uploads with the SAME transferID produce distinct fileIDs and must NOT overwrite each other.
        let sharedTID = UUID()
        try await media.enqueue(PhonePayload(bytes: Data([1]), type: 1, targets: [senderRow], sender: "O"), id: sharedTID)
        try await media.enqueue(PhonePayload(bytes: Data([2]), type: 1, targets: [siblingRow], sender: "O"), id: sharedTID)
        #expect(media.trackedUploadFileIDsForTesting.count == 2)

        // Same transferID arriving on two different routes stays distinct in pendingMedia.
        let route1 = try PeerChannel(local: owner, peer: senderPeer).incoming
        let route2 = try PeerChannel(local: owner, peer: siblingPeer).incoming
        let ptr1 = PeerDriveMedia(type: 1, group: group, generation: nowMS, toOwner: true, id: sharedTID,
                                  sent: nowMS, size: 3, contentKey: Data(repeating: 1, count: 32), fileID: "d1", senderName: "A")
        let ptr2 = PeerDriveMedia(type: 1, group: group, generation: nowMS, toOwner: true, id: sharedTID,
                                  sent: nowMS, size: 3, contentKey: Data(repeating: 2, count: 32), fileID: "d2", senderName: "B")
        _ = await media.handleIncomingMediaPointer(ptr1, peer: senderPeer, route: route1, systemAlert: false, replacingRemoteBox: "")
        _ = await media.handleIncomingMediaPointer(ptr2, peer: siblingPeer, route: route2, systemAlert: false, replacingRemoteBox: "")
        #expect(media.pendingMediaCountForTesting == 2)

        // Case-insensitive seen media matching.
        h.push.markMediaSeen(sharedTID.uuidString.uppercased(), route: route1, now: nowMS / 1000)
        #expect(h.push.hasSeenMedia(sharedTID.uuidString.lowercased(), route: route1, now: nowMS / 1000))

        // Forwarding from sender to sibling mints a FRESH local UUID (F161) and uses local nowMS (F176).
        let incomingID = UUID()
        let plain = Data("forward-me".utf8)
        let sealed = try PeerDriveMedia.seal(plaintext: plain, group: group, type: 1, id: incomingID)
        let staleSentMS = nowMS - 10 * 3600 * 1000
        let mediaForward = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_fwd" },
                download: { _, _ in sealed.ciphertext },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )
        h.sentPayloads.withLock { $0.removeAll() }
        let stalePtr = PeerDriveMedia(
            type: 1, group: group, generation: nowMS, toOwner: true, id: incomingID,
            sent: staleSentMS, size: plain.count, contentKey: sealed.key, fileID: "d_stale", senderName: "Sender"
        )
        _ = await mediaForward.handleIncomingMediaPointer(stalePtr, peer: senderPeer, route: route1, systemAlert: false, replacingRemoteBox: "")
        let forwarded = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: owner, peer: siblingKey)
            .compactMap { try? PeerDriveMedia.decode($0, now: nowMS) }
        let fwdPointer = try #require(forwarded.first)
        #expect(fwdPointer.id != incomingID)
        #expect(fwdPointer.sent == nowMS)
    }

    @Test("F165, F166: Monotonic syncGeneration prevents stale task cleanup clobber and pending discard reconciles notifications")
    func syncGenerationAndPendingMediaDiscardReconciliation() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try makeHarness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)

        let nowMS: Int64 = 1_800_000_000_000
        let group = UUID()
        let row = PhoneMembership(group: group, title: "G", peer: peer, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(row, key: local)
        let route = try PeerChannel(local: local, peer: peer).incoming

        // F166: Invalid download discards pending media and clears InboxNotificationReconciler alert.
        let mediaID = UUID()
        let notifID = PhoneMedia.pendingNotificationID(route: route, id: mediaID)
        h.notifications.recordPendingPeerMedia(notifID)
        #expect(h.notifications.pendingMediaCount == 1)

        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_x" },
                download: { _, _ in throw PeerStorage.Failure.invalid },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in }
        )
        let ptr = PeerDriveMedia(type: 1, group: group, generation: nowMS, toOwner: true, id: mediaID,
                                 sent: nowMS, size: 5, contentKey: Data(repeating: 5, count: 32), fileID: "bad", senderName: "A")
        _ = await media.handleIncomingMediaPointer(ptr, peer: peer, route: route, systemAlert: false, replacingRemoteBox: "")
        #expect(media.pendingMediaCountForTesting == 0)
        #expect(h.notifications.pendingMediaCount == 0)
        #expect(h.removedNotifications.withLock { $0 }.contains(InboxNotificationReconciler.peerMediaNotificationIdentifier(for: notifID)))

        // F165: Starting refresh -> stop -> immediately starting refresh must not let cancelled task clear syncTask.
        let enteredSweep = AsyncStream<Void>.makeStream()
        let releaseSweep = AsyncStream<Void>.makeStream()
        let mediaSync = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_s" },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in
                    enteredSweep.continuation.yield()
                    for await _ in releaseSweep.stream { break }
                    return 0
                },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in },
            rosterSnapshot: { _ in nil },
            profilePayload: { nil }
        )
        mediaSync.refresh()
        mediaSync.stop()
        mediaSync.refresh()
        var enteredIter = enteredSweep.stream.makeAsyncIterator()
        _ = await enteredIter.next()
        #expect(mediaSync.isSyncRunning)
        releaseSweep.continuation.yield()
        releaseSweep.continuation.finish()
        await mediaSync.waitForSyncForTesting()
        #expect(!mediaSync.isSyncRunning)
    }

    @Test("F167, F169, F175: Receiving member FPD3 profile fans out roster to siblings, FPD0 hints never wipe avatars, and backward clocks update")
    func ownerProfileFanOutHintPreservationAndClockRollback() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let memberAKey = Curve25519.KeyAgreement.PrivateKey()
        let memberBKey = Curve25519.KeyAgreement.PrivateKey()
        let peerA = memberAKey.publicKey.rawRepresentation
        let peerB = memberBKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: owner)
        defer { h.cleanup() }
        pair(h.defaults, local: owner, peer: peerA)
        pair(h.defaults, local: owner, peer: peerB)

        let nowSec: Int64 = 1_800_000_000
        let nowMS: Int64 = nowSec * 1000
        let group = UUID()
        let rowA = PhoneMembership(group: group, title: "Band", peer: peerA, owned: true, generation: nowMS, state: .member)
        let rowB = PhoneMembership(group: group, title: "Band", peer: peerB, owned: true, generation: nowMS, state: .member)
        _ = h.push.put(rowA, key: owner)
        _ = h.push.put(rowB, key: owner)

        let jpeg = try makeJPEG(color: .systemPink)
        let profile1Payload = PhoneProfile(name: "Alice", jpeg: jpeg, sent: nowMS).payload
        let snap1ID = UUID()
        let sealed1 = try PeerDriveSnapshot.seal(plaintext: profile1Payload, group: group, kind: PeerDriveSnapshot.profileKind, id: snap1ID)
        let profile2Payload = PhoneProfile(name: "AliceRenamed", jpeg: jpeg, sent: nowMS - 5000).payload
        let snap2ID = UUID()
        let sealed2 = try PeerDriveSnapshot.seal(plaintext: profile2Payload, group: group, kind: PeerDriveSnapshot.profileKind, id: snap2ID)

        let blobs: [String: Data] = ["f_prof1": sealed1.ciphertext, "f_prof2": sealed2.ciphertext]
        let rosterBody = try #require(PhoneRoster.encode([.init(name: "Owner"), .init(name: "Alice")], showMembers: true))
        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_roster" },
                download: { id, _ in
                    guard let data = blobs[id] else { throw PeerStorage.Failure.notFound }
                    return data
                },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { nowMS },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in },
            rosterSnapshot: { _ in rosterBody },
            profilePayload: { nil }
        )

        let ptr1 = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.profileKind, group: group, generation: nowMS, toOwner: true,
            id: snap1ID, sent: nowMS, size: profile1Payload.count, contentKey: sealed1.key, fileID: "f_prof1"
        )
        _ = await media.handleIncomingSnapshot(ptr1, peer: peerA, route: try PeerChannel(local: owner, peer: peerA).incoming)

        // F167: Member B MUST receive the fanned-out FPD3 roster snapshot!
        let rostersToB = try decodeSentPackets(h.sentPayloads.withLock { $0 }, local: owner, peer: memberBKey)
            .compactMap { try? PeerDriveSnapshot.decode($0, now: nowMS) }
            .filter { $0.kind == PeerDriveSnapshot.rosterKind }
        #expect(rostersToB.count == 1)

        // F169: Subsequent FPD0 display-name hint must NOT overwrite explicit FPD3 profile or wipe its JPEG.
        let senderAChannel = try PeerChannel(local: memberAKey, peer: owner.publicKey.rawRepresentation)
        let fpd0 = try PeerDriveInfo(email: "alice@example.com", displayName: "HintName", sentAt: nowSec, id: UUID()).encode()
        _ = await h.push.receive(["route": senderAChannel.destination, "box": try senderAChannel.sealBytes(fpd0)])
        let afterHint = try #require(h.push.profiles.read(rowA, local: owner.publicKey.rawRepresentation))
        #expect(afterHint.name == "Alice" && afterHint.jpeg != nil)

        // F175: Subsequent explicit FPD3 profile with an EARLIER sender timestamp (clock rollback) MUST apply!
        let ptr2 = PeerDriveSnapshot(
            kind: PeerDriveSnapshot.profileKind, group: group, generation: nowMS, toOwner: true,
            id: snap2ID, sent: nowMS - 5000, size: profile2Payload.count, contentKey: sealed2.key, fileID: "f_prof2"
        )
        _ = await media.handleIncomingSnapshot(ptr2, peer: peerA, route: try PeerChannel(local: owner, peer: peerA).incoming)
        let afterRollback = try #require(h.push.profiles.read(rowA, local: owner.publicKey.rawRepresentation))
        #expect(afterRollback.name == "AliceRenamed" && afterRollback.jpeg != nil)
    }

    @Test("F174: All peer wire decoders share the unified ±86,400s clock window and reject extra fields/bytes")
    func peerPacketClockAndStrictFraming() throws {
        let a = Curve25519.KeyAgreement.PrivateKey()
        let b = Curve25519.KeyAgreement.PrivateKey()
        let bNext = Curve25519.KeyAgreement.PrivateKey()
        let channelA = try PeerChannel(local: a, peer: b.publicKey.rawRepresentation)
        let nowSec: Int64 = 1_800_000_000
        let nowMS: Int64 = nowSec * 1000
        let group = UUID()
        let id = UUID()

        // 1. PeerChannel.parseTap accepts +86_400s and rejects +86_401s and extra JSON keys.
        let futureTap = try JSONEncoder().encode(PeerNotice(v: 1, id: id, sentAt: Int(nowSec + 86_400), kind: .tap))
        #expect(try channelA.parseTap(futureTap, now: Int(nowSec)).id == id)
        let tooFutureTap = try JSONEncoder().encode(PeerNotice(v: 1, id: id, sentAt: Int(nowSec + 86_401), kind: .tap))
        #expect(throws: PushError.self) { _ = try channelA.parseTap(tooFutureTap, now: Int(nowSec)) }
        let extraKeyTap = Data("{\"v\":1,\"id\":\"\(id.uuidString)\",\"sentAt\":\(nowSec),\"kind\":\"tap\",\"extra\":true}".utf8)
        #expect(throws: PushError.self) { _ = try channelA.parseTap(extraKeyTap, now: Int(nowSec)) }

        // 2. PeerKeyRotate FPK1 / FPK2 accept +86_400s and reject +86_401s and slice offsets work.
        let rotBytes = try PeerKeyRotate.create(oldKey: b, newKey: bNext, peer: a.publicKey.rawRepresentation, sentAt: nowSec + 86_400, id: id)
        let slicedRot = (Data([0xFF]) + rotBytes).dropFirst()
        #expect(try PeerKeyRotate.decodeAndVerify(slicedRot, localKey: a, oldPeerPublicKey: b.publicKey.rawRepresentation, now: nowSec).id == id)
        #expect(throws: PushError.self) {
            _ = try PeerKeyRotate.decodeAndVerify(rotBytes, localKey: a, oldPeerPublicKey: b.publicKey.rawRepresentation, now: nowSec - 1)
        }
        let ackRot = try PeerKeyRotate.encodeAck(oldPublicKey: b.publicKey.rawRepresentation, id: id, sentAt: nowSec + 86_400)
        #expect(try PeerKeyRotate.decodeAck(ackRot, expectedOldPublicKey: b.publicKey.rawRepresentation, now: nowSec) == id)
        #expect(throws: PushError.self) {
            _ = try PeerKeyRotate.decodeAck(ackRot, expectedOldPublicKey: b.publicKey.rawRepresentation, now: nowSec - 1)
        }

        // 3. GroupSignal, PeerDriveInfo, PeerDriveMedia, PeerDriveAck, PeerDriveSnapshot all accept +86_400s and reject +86_401s.
        let sigBytes = try GroupSignal(action: .sendTap, group: group, generation: nowMS, sentAt: nowSec + 86_400, id: id).encode()
        #expect(try GroupSignal.decode(sigBytes, now: nowSec).id == id)
        #expect(throws: PushError.self) { _ = try GroupSignal.decode(sigBytes, now: nowSec - 1) }

        let infoBytes = try PeerDriveInfo(email: "a@b.co", displayName: "A", sentAt: nowSec + 86_400, id: id).encode()
        #expect(try PeerDriveInfo.decode(infoBytes, now: nowSec).id == id)
        #expect(throws: PushError.self) { _ = try PeerDriveInfo.decode(infoBytes, now: nowSec - 1) }

        let mediaBytes = try PeerDriveMedia(type: 1, group: group, generation: nowMS, toOwner: true, id: id,
                                            sent: nowMS + 86_400_000, size: 10, contentKey: Data(repeating: 1, count: 32),
                                            fileID: "abc", senderName: "A").encode()
        #expect(try PeerDriveMedia.decode(mediaBytes, now: nowMS).id == id)
        #expect(throws: PushError.self) { _ = try PeerDriveMedia.decode(mediaBytes, now: nowMS - 1) }

        let ackBytes = PeerDriveAck(kind: .media, group: group, generation: nowMS, toOwner: true, id: id, sent: nowMS + 86_400_000).encode()
        #expect(try PeerDriveAck.decode(ackBytes, now: nowMS).id == id)
        #expect(throws: PushError.self) { _ = try PeerDriveAck.decode(ackBytes, now: nowMS - 1) }

        let snapBytes = try PeerDriveSnapshot(kind: PeerDriveSnapshot.profileKind, group: group, generation: nowMS, toOwner: true,
                                              id: id, sent: nowMS + 86_400_000, size: 10, contentKey: Data(repeating: 1, count: 32),
                                              fileID: "abc").encode()
        #expect(try PeerDriveSnapshot.decode(snapBytes, now: nowMS).id == id)
        #expect(throws: PushError.self) { _ = try PeerDriveSnapshot.decode(snapBytes, now: nowMS - 1) }
    }

    @Test("F192: Roster request throttle uses monotonic clock and is immune to wall-clock rollbacks")
    func rosterRequestMonotonicThrottle() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let memberKey = Curve25519.KeyAgreement.PrivateKey()
        let memberPeer = memberKey.publicKey.rawRepresentation
        let h = try makeHarness(identity: owner)
        defer { h.cleanup() }
        pair(h.defaults, local: owner, peer: memberPeer)

        var wallMS: Int64 = 1_800_000_000_000
        var mono = ContinuousClock.now
        let group = UUID()
        let row = PhoneMembership(group: group, title: "G", peer: memberPeer, owned: true, generation: wallMS, state: .member)
        _ = h.push.put(row, key: owner)
        let rosterBody = try #require(PhoneRoster.encode([.init(name: "Owner")], showMembers: true))

        let media = PhoneMedia(
            push: h.push,
            transport: PeerDeliveryTransport(
                upload: { _ in "cks_\(UUID().uuidString)_x" },
                download: { _, _ in throw PeerStorage.Failure.unavailable },
                delete: { _, _ in },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: h.notifications,
            account: h.account,
            nowMS: { wallMS },
            monotonicNow: { mono },
            inboxDirectory: h.inbox,
            loadInbox: {},
            cloudBridge: { _, _, _, _, _ in },
            rosterSnapshot: { _ in rosterBody },
            profilePayload: { nil }
        )

        let req1 = PeerDriveAck(kind: .rosterRequest, group: group, generation: wallMS, toOwner: true, id: UUID(), sent: wallMS)
        #expect(await media.handleAck(req1, peer: memberPeer) == .newData)
        #expect(h.sentPayloads.withLock { $0.count } == 1)

        // Roll wall clock backward by 1 hour while monotonic clock only moved 1s -> STILL throttled!
        wallMS -= 3_600_000
        mono = mono + .seconds(1)
        let req2 = PeerDriveAck(kind: .rosterRequest, group: group, generation: row.generation, toOwner: true, id: UUID(), sent: wallMS)
        #expect(await media.handleAck(req2, peer: memberPeer) == .noData)
        #expect(h.sentPayloads.withLock { $0.count } == 1)

        // Advance monotonic clock past 5s -> allowed!
        mono = mono + .seconds(5)
        let req3 = PeerDriveAck(kind: .rosterRequest, group: group, generation: row.generation, toOwner: true, id: UUID(), sent: wallMS)
        #expect(await media.handleAck(req3, peer: memberPeer) == .newData)
        #expect(h.sentPayloads.withLock { $0.count } == 2)
    }
}
