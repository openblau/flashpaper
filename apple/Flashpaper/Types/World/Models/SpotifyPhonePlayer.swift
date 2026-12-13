// SpotifyPhonePlayer.swift
// Copyright (c) 2026 Flashpaper, LLC

import SpotifyiOS
import UIKit

/// The Spotify app handles consent for the account the listener is using.
/// Only an explicit Play tap supplies a track. Ordinary sign-in is silent.
final class SpotifyPhoneLogin: NSObject, @preconcurrency SPTSessionManagerDelegate {
    struct Credentials {
        let refresh: String
        let access: String
        let expiration: Date
    }

    private var manager: SPTSessionManager?
    private var pending: CheckedContinuation<Credentials, Error>?
    private var timeout: Task<Void, Never>?

    func authorize(clientID: String, starting track: SpotifyTrackID?) async throws -> Credentials {
        guard pending == nil else { throw SpotifyError.signIn }
        let configuration = SPTConfiguration(clientID: clientID, redirectURL: URL(string: SpotifyAuthorization.redirect)!)
        configuration.playURI = track?.uri
        let manager = SPTSessionManager(configuration: configuration, delegate: self)
        self.manager = manager
        return try await withCheckedThrowingContinuation { continuation in
            pending = continuation
            timeout = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(120)) } catch { return }
                self?.cancel()
            }
            manager.initiateSession(with: [.appRemoteControl, .userReadPlaybackState, .userModifyPlaybackState],
                                    options: .clientOnly, campaign: nil)
        }
    }

    func handle(_ url: URL) {
        guard let manager, Self.isCallback(url) else { return }
        _ = manager.application(UIApplication.shared, open: url, options: [:])
    }

    static func isCallback(_ url: URL) -> Bool {
        guard var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return false }
        parts.query = nil
        parts.fragment = nil
        return parts.string == SpotifyAuthorization.redirect
    }

    func cancel() { finish(.failure(SpotifyError.signIn)) }

    private func finish(_ result: Result<Credentials, Error>) {
        timeout?.cancel()
        timeout = nil
        manager?.delegate = nil
        manager = nil
        let continuation = pending
        pending = nil
        continuation?.resume(with: result)
    }

    func sessionManager(manager: SPTSessionManager, didInitiate session: SPTSession) {
        guard manager === self.manager else { return }
        finish(.success(Credentials(refresh: session.refreshToken, access: session.accessToken, expiration: session.expirationDate)))
    }

    func sessionManager(manager: SPTSessionManager, didFailWith error: Error) {
        guard manager === self.manager else { return }
        finish(.failure(error))
    }
}

/// The music panel can hand off a playing preview when the keyboard closes.
final class SpotifyPhonePlayer: NSObject, @preconcurrency SPTAppRemoteDelegate, @preconcurrency SPTAppRemotePlayerStateDelegate {
    enum Event {
        case state(SpotifyPlayback?, canSeek: Bool)
        case artwork(SpotifyTrackID, UIImage)
        case unavailable
        case restricted
    }

    private let remote: SPTAppRemote
    private var listener: ((Event) -> Void)?
    private var timeout: Task<Void, Never>?
    private var currentID: SpotifyTrackID?
    private(set) var playingID: SpotifyTrackID?
    var isConnected: Bool { remote.isConnected }
    private var pendingSeek: (id: SpotifyTrackID, position: Int)?
    private var queuedStart: SpotifyClient.Command?

    init(clientID: String, token: String) {
        let config = SPTConfiguration(clientID: clientID, redirectURL: URL(string: SpotifyAuthorization.redirect)!)
        remote = SPTAppRemote(configuration: config, logLevel: .none)
        super.init()
        remote.connectionParameters.accessToken = token
    }

    func start(_ listener: @escaping (Event) -> Void) {
        self.listener = listener
        remote.delegate = self
        timeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(3)) } catch { return }
            self?.fail()
        }
        remote.connect()
    }

    func stop() {
        timeout?.cancel()
        timeout = nil
        listener = nil
        remote.delegate = nil
        remote.disconnect()
    }

    func watchPreview(onEnd: @escaping () -> Void) {
        let id = playingID
        listener = { [weak self] event in
            if case .unavailable = event { onEnd() }
            else if self?.playingID != id { onEnd() }
        }
    }

    func pauseAndDisconnect(ifPlaying id: SpotifyTrackID) {
        guard playingID == id, let player = remote.playerAPI else { stop(); return }
        listener = nil
        // Keep the socket alive until Spotify acknowledges the pause.
        timeout = Task { [self] in
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            stop()
        }
        player.pause { [weak self] _, _ in self?.stop() }
    }

    private func fail() {
        let listener = self.listener
        stop()
        listener?(.unavailable)
    }

    func appRemoteDidEstablishConnection(_ appRemote: SPTAppRemote) {
        guard let player = remote.playerAPI else { fail(); return }
        player.delegate = self
        player.subscribe { [weak self] _, error in
            if error != nil { self?.fail() }
        }
        player.getPlayerState { [weak self] result, _ in
            guard let self, self.timeout != nil, let state = result as? SPTAppRemotePlayerState else { return }
            self.playerStateDidChange(state)
        }
        if let queuedStart {
            self.queuedStart = nil
            send(queuedStart)
        }
    }

    func appRemote(_ appRemote: SPTAppRemote, didFailConnectionAttemptWithError error: Error?) { fail() }
    func appRemote(_ appRemote: SPTAppRemote, didDisconnectWithError error: Error?) { fail() }

    func refreshState() {
        remote.playerAPI?.getPlayerState { [weak self] result, error in
            guard let self, listener != nil else { return }
            guard error == nil, let state = result as? SPTAppRemotePlayerState else { fail(); return }
            playerStateDidChange(state)
        }
    }

    func playerStateDidChange(_ state: SPTAppRemotePlayerState) {
        guard let listener else { return }
        timeout?.cancel()
        timeout = nil
        let track = state.track
        guard !track.isAdvertisement, !track.isEpisode, !track.isPodcast,
              let id = SpotifyTrackID(link: track.uri) else {
            currentID = nil
            playingID = nil
            listener(.state(nil, canSeek: false))
            return
        }
        playingID = state.isPaused ? nil : id
        // App Remote has separate play and seek commands. Wait for the target
        // track so a late state from the previous song cannot seek that song.
        if let pendingSeek, pendingSeek.id == id {
            self.pendingSeek = nil
            if state.playbackRestrictions.canSeek { send(.seek(pendingSeek.position)) }
        }
        let playback = SpotifyPlayback(
            device: .init(is_private_session: nil, is_restricted: false),
            item: .init(id: id.value, name: track.name, type: "track", duration_ms: Int(clamping: track.duration),
                        artists: [.init(name: track.artist.name)], album: nil),
            progress_ms: state.playbackPosition, is_playing: !state.isPaused)
        listener(.state(playback, canSeek: state.playbackRestrictions.canSeek))
        guard id != currentID else { return }
        currentID = id
        remote.imageAPI?.fetchImage(forItem: track, with: CGSize(width: 320, height: 320)) { [weak self] image, _ in
            guard let self, self.currentID == id, let image = image as? UIImage else { return }
            self.listener?(.artwork(id, image))
        }
    }

    // An installed Spotify app can still resolve pasted links when a
    // developer account doesn't have access to the Web API catalog.
    func fetchCredits(for id: SpotifyTrackID, completion: @escaping (String, String) -> Void) {
        remote.contentAPI?.fetchContentItem(forURI: id.uri) { result, _ in
            guard let item = result as? SPTAppRemoteContentItem, item.uri == id.uri,
                  let title = item.title, !title.isEmpty,
                  let artist = item.subtitle, !artist.isEmpty else { return }
            completion(title, artist)
        }
    }

    func send(_ command: SpotifyClient.Command) {
        if case .start = command, !remote.isConnected {
            queuedStart = command
            return
        }
        guard let player = remote.playerAPI else { fail(); return }
        pendingSeek = nil
        let completion: SPTAppRemoteCallback = { [weak self] _, error in
            if error != nil {
                self?.pendingSeek = nil
                self?.listener?(.restricted)
            }
        }
        switch command {
        case .play: player.resume(completion)
        case let .start(id, position):
            if position > 0 { pendingSeek = (id, position) }
            player.play(id.uri, callback: completion)
        case .pause: player.pause(completion)
        case let .seek(ms): player.seek(toPosition: max(0, ms), callback: completion)
        }
    }
}
