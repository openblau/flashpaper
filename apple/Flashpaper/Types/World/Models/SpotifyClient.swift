// SpotifyClient.swift
// Copyright (c) 2026 Flashpaper, LLC

import AuthenticationServices
import Combine
import CryptoKit
import UIKit

nonisolated enum SpotifyError: LocalizedError {
    case signIn, unavailable, restricted, noDevice, busy

    var errorDescription: String? {
        switch self {
        case .signIn: "Spotify couldn’t verify your account. Try again."
        case .unavailable: "Couldn’t reach Spotify. Try again."
        case .restricted: "Spotify didn’t allow this action. Check app access and Premium."
        case .noDevice: "Start a song in Spotify first."
        case .busy: "Spotify is busy. Try again in a moment."
        }
    }
}

nonisolated enum SpotifyRetryPolicy {
    static let fallback: TimeInterval = 30
    static let maximum: TimeInterval = 300

    static func delay(from header: String?) -> TimeInterval {
        guard let text = header?.trimmingCharacters(in: .whitespacesAndNewlines),
              !text.isEmpty, text.utf8.allSatisfy({ (48 ... 57).contains($0) }) else { return fallback }
        guard let seconds = TimeInterval(text), seconds.isFinite else { return maximum }
        return min(seconds, maximum)
    }
}

nonisolated struct SpotifyAuthorization {
    static let scheme = "com.joeblau.flashpaper.spotify"
    static let redirect = scheme + "://callback"
    let clientID: String
    let state = UUID().uuidString
    let verifier = (UUID().uuidString + UUID().uuidString).replacingOccurrences(of: "-", with: "")

    static func challenge(for verifier: String) -> String {
        Data(SHA256.hash(data: Data(verifier.utf8))).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    var url: URL {
        var parts = URLComponents(string: "https://accounts.spotify.com/authorize")!
        parts.queryItems = [
            URLQueryItem(name: "client_id", value: clientID),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "redirect_uri", value: Self.redirect),
            URLQueryItem(name: "scope", value: "user-read-playback-state user-modify-playback-state"),
            URLQueryItem(name: "state", value: state),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "code_challenge", value: Self.challenge(for: verifier))
        ]
        return parts.url!
    }

    func code(from callback: URL) throws -> String {
        guard var parts = URLComponents(url: callback, resolvingAgainstBaseURL: false) else { throw SpotifyError.signIn }
        let items = parts.queryItems ?? []
        parts.query = nil
        let codes = items.filter { $0.name == "code" }
        guard parts.string == Self.redirect, items.filter({ $0.name == "state" }).map(\.value) == [state],
              !items.contains(where: { $0.name == "error" }), codes.count == 1,
              let code = codes.first?.value, !code.isEmpty else { throw SpotifyError.signIn }
        return code
    }

    static func tokenRequest(_ fields: [String: String]) -> URLRequest {
        var request = URLRequest(url: URL(string: "https://accounts.spotify.com/api/token")!)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var body = URLComponents()
        body.queryItems = fields.map { URLQueryItem(name: $0.key, value: $0.value) }
        request.httpBody = body.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B").data(using: .utf8)
        return request
    }
}

private nonisolated struct SpotifyRefreshToken: GenericPasswordConvertible {
    let rawRepresentation: Data
    init<D: ContiguousBytes>(rawRepresentation: D) {
        self.rawRepresentation = rawRepresentation.withUnsafeBytes { Data($0) }
    }
    var value: String { String(decoding: rawRepresentation, as: UTF8.self) }
}

nonisolated struct SpotifyPlayback: Decodable {
    struct Device: Decodable {
        let is_private_session: Bool?
        let is_restricted: Bool?
        var id: String? = nil
    }
    struct Item: Decodable {
        struct Artist: Decodable { let name: String }
        struct Album: Decodable {
            struct Cover: Decodable { let url: URL }
            let images: [Cover]
        }
        let id: String?
        let name: String
        let type: String
        let duration_ms: Int
        let artists: [Artist]?
        let album: Album?

        var track: SpotifyTrack? {
            guard type == "track", let id = id.flatMap(SpotifyTrackID.init(_:)) else { return nil }
            let images = album?.images ?? []
            let names = artists?.map(\.name).filter { !$0.isEmpty }.joined(separator: ", ")
            return SpotifyTrack(id: id, title: name, artist: names?.isEmpty == false ? names : nil,
                                artworkURL: images.dropFirst().first?.url ?? images.first?.url,
                                durationMS: duration_ms > 0 ? duration_ms : nil)
        }
    }
    let device: Device?
    let item: Item?
    let progress_ms: Int?
    let is_playing: Bool

    var track: SpotifyTrack? { device?.is_private_session == true ? nil : item?.track }
}

private final class SpotifyPresentation: NSObject, ASWebAuthenticationPresentationContextProviding {
    let window: UIWindow
    init(_ window: UIWindow) { self.window = window }
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor { window }
}

protocol SpotifyWebLogin: AnyObject {
    var presentationContextProvider: (any ASWebAuthenticationPresentationContextProviding)? { get set }
    func start() -> Bool
    func cancel()
}

extension ASWebAuthenticationSession: SpotifyWebLogin {}

final class SpotifyLoginAttempt {
    private var continuation: CheckedContinuation<URL, Error>?

    init(_ continuation: CheckedContinuation<URL, Error>) {
        self.continuation = continuation
    }

    func finish(_ result: Result<URL, Error>) {
        guard let continuation else { return }
        self.continuation = nil
        continuation.resume(with: result)
    }
}

final class SpotifyClient {
    static let shared = SpotifyClient()

    enum Command {
        case play, pause, start(SpotifyTrackID, positionMS: Int = 0), seek(Int)
        var path: String {
            switch self {
            case .play, .start: "play"
            case .pause: "pause"
            case let .seek(ms): "seek?position_ms=\(max(0, ms))"
            }
        }
    }

    private struct Token: Decodable {
        let access_token: String
        let expires_in: Int
        let refresh_token: String?
    }

    private let session: URLSession
    private let clientID: String
    private let store = GenericPasswordStore()
    private let monotonicNow: () -> ContinuousClock.Instant
    private var accountScope: AccountScope?

    nonisolated static func refreshTokenKey(clientID: String, account: AccountScope) -> String {
        "com.joeblau.flashpaper.spotify.refresh.\(clientID).\(account.identifier)"
    }

    nonisolated static func legacyRefreshTokenKey(clientID: String) -> String {
        "com.joeblau.flashpaper.spotify.refresh." + clientID
    }

    private var key: String? {
        guard let accountScope else { return nil }
        return Self.refreshTokenKey(clientID: clientID, account: accountScope)
    }

    private var refresh: String?
    private var access: (token: String, expires: ContinuousClock.Instant)?
    private var login: (any SpotifyWebLogin)?
    // Kept so cancellation resumes the caller even if the session never calls back.
    private var loginAttempt: SpotifyLoginAttempt?
    var makeWebLogin: (URL, @escaping (URL?, Error?) -> Void) -> any SpotifyWebLogin = { url, completion in
        ASWebAuthenticationSession(url: url, callback: .customScheme(SpotifyAuthorization.scheme)) { url, error in
            completion(url, error)
        }
    }
    let phoneLogin = SpotifyPhoneLogin()
    private var generation = 0
    private(set) var previewID: SpotifyTrackID?
    private var previewDevice: String?
    private var previewPhone: SpotifyPhonePlayer?
    private var pendingPause: Task<Void, Never>?
    private var refreshing: Task<Void, Error>?
    private var retryAfter: ContinuousClock.Instant?
    // Account authorization is independent of whether there is an active player.
    let connectionChanged = PassthroughSubject<Void, Never>()
    private(set) var isConnecting = false
    var isConfigured: Bool { clientID.count == 32 && clientID.allSatisfy(\.isHexDigit) }
    var isConnected: Bool { isConfigured && accountScope != nil && refresh != nil }

    init(clientID: String = Bundle.main.object(forInfoDictionaryKey: "SpotifyClientID") as? String ?? "",
         configuration: URLSessionConfiguration = .ephemeral,
         accountScope: AccountScope? = AccountScope.current(),
         monotonicNow: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.clientID = clientID
        self.accountScope = accountScope
        self.monotonicNow = monotonicNow
        configuration.timeoutIntervalForRequest = 10
        configuration.timeoutIntervalForResource = 18
        session = URLSession(configuration: configuration)
        loadStoredRefreshToken()
    }

    private func loadStoredRefreshToken() {
        refresh = nil
        guard isConfigured, let key else { return }
        let stored: SpotifyRefreshToken? = try? store.readKey(account: key)
        if let value = stored?.value, !value.isEmpty { refresh = value }
    }

    /// Migrates a pre-scoping Spotify refresh token strictly to the established iCloud account
    /// and deletes the unscoped Keychain item so no other account can inherit it.
    func migrateLegacyToken(for account: AccountScope?) {
        guard isConfigured else { return }
        let legacyKey = Self.legacyRefreshTokenKey(clientID: clientID)
        guard let stored: SpotifyRefreshToken = try? store.readKey(account: legacyKey),
              !stored.value.isEmpty else {
            try? store.deleteKey(account: legacyKey)
            return
        }
        if let account {
            let scopedKey = Self.refreshTokenKey(clientID: clientID, account: account)
            if (try? store.readData(account: scopedKey)) == nil {
                do {
                    try store.storeKey(stored, account: scopedKey)
                } catch {
                    return
                }
            }
            if accountScope == account, refresh == nil {
                refresh = stored.value
                connectionChanged.send()
            }
        }
        try? store.deleteKey(account: legacyKey)
    }

    /// Re-scopes the live Spotify session and persisted Keychain lookup to `recordName` (or signs out when `nil`).
    func switchAccount(to recordName: String?) {
        let nextScope = AccountScope(recordName: recordName)
        let scopeChanged = accountScope != nextScope
        releasePreview()
        refreshing?.cancel()
        refreshing = nil
        generation += 1
        cancelWebLogin()
        phoneLogin.cancel()
        retryAfter = nil
        access = nil
        if MusicProvider.attachedSpotify != nil { MusicProvider.clearAttachment() }
        accountScope = nextScope
        loadStoredRefreshToken()
        if scopeChanged || refresh == nil {
            connectionChanged.send()
        }
    }

    func connect(from window: UIWindow, starting track: SpotifyTrackID? = nil) async throws {
        guard !isConnected else { return }
        guard isConfigured, accountScope != nil, !isConnecting else { throw SpotifyError.signIn }
        isConnecting = true
        connectionChanged.send()
        defer {
            isConnecting = false
            connectionChanged.send()
        }
        let current = generation
        if MusicProvider.spotifyInstalled {
            let result = try await phoneLogin.authorize(clientID: clientID, starting: track)
            guard current == generation else { throw CancellationError() }
            try saveRefreshToken(result.refresh)
            let remaining = max(0, result.expiration.timeIntervalSinceNow - 60)
            access = (result.access, monotonicNow() + .seconds(remaining))
            return
        }
        let auth = SpotifyAuthorization(clientID: clientID)
        let presentation = SpotifyPresentation(window)
        defer {
            login = nil
            loginAttempt = nil
            withExtendedLifetime(presentation) {}
        }
        let callback: URL = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                let attempt = SpotifyLoginAttempt(continuation)
                loginAttempt = attempt
                let web = makeWebLogin(auth.url) { url, error in
                    Task { @MainActor in
                        if let url { attempt.finish(.success(url)) }
                        else { attempt.finish(.failure(error ?? SpotifyError.signIn)) }
                    }
                }
                login = web
                web.presentationContextProvider = presentation
                if !web.start() { attempt.finish(.failure(SpotifyError.signIn)) }
            }
        } onCancel: {
            SpotifyMainActor.deliver { [weak self] in self?.cancelWebLogin() }
        }
        try await exchange(["grant_type": "authorization_code", "code": try auth.code(from: callback),
                            "redirect_uri": SpotifyAuthorization.redirect, "code_verifier": auth.verifier],
                           generation: current)
    }

    private func cancelWebLogin() {
        login?.cancel()
        // ASWebAuthenticationSession doesn't promise a completion after cancel().
        loginAttempt?.finish(.failure(CancellationError()))
    }

    func disconnect() throws {
        releasePreview()
        refreshing?.cancel()
        refreshing = nil
        generation += 1
        cancelWebLogin()
        phoneLogin.cancel()
        retryAfter = nil
        if let key {
            try store.deleteKey(account: key)
        }
        refresh = nil
        access = nil
        if MusicProvider.attachedSpotify != nil { MusicProvider.clearAttachment() }
        connectionChanged.send()
    }

    private func exchange(_ fields: [String: String], generation: Int) async throws {
        var fields = fields
        fields["client_id"] = clientID
        let (data, response) = try await session.data(for: SpotifyAuthorization.tokenRequest(fields))
        guard self.generation == generation else { throw CancellationError() }
        let status = (response as? HTTPURLResponse)?.statusCode
        guard status == 200 else {
            // Only a rejected grant invalidates the saved authorization.
            if fields["grant_type"] == "refresh_token" {
                let response = try? JSONDecoder().decode([String: String].self, from: data)
                guard status == 400, response?["error"] == "invalid_grant" else { throw SpotifyError.unavailable }
                try disconnect()
            }
            throw SpotifyError.signIn
        }
        let token = try JSONDecoder().decode(Token.self, from: data)
        if let rotated = token.refresh_token { try saveRefreshToken(rotated) }
        guard refresh != nil else { throw SpotifyError.signIn }
        let lifetime = max(0, TimeInterval(token.expires_in) - 60)
        access = (token.access_token, monotonicNow() + .seconds(lifetime))
    }

    private func saveRefreshToken(_ token: String) throws {
        guard !token.isEmpty, let key else { throw SpotifyError.signIn }
        try store.storeKey(SpotifyRefreshToken(rawRepresentation: Data(token.utf8)), account: key)
        refresh = token
    }

    private func accessToken() async throws -> String {
        guard let refresh, accountScope != nil else { throw SpotifyError.signIn }
        let expired = access.map { $0.expires <= monotonicNow() } ?? true
        if expired {
            // The catalog and the player can request the same rotating token.
            if let refreshing {
                try await refreshing.value
            } else {
                let current = generation
                let task = Task {
                    try await exchange(["grant_type": "refresh_token", "refresh_token": refresh], generation: current)
                }
                refreshing = task
                defer { if current == generation { refreshing = nil } }
                try await task.value
            }
        }
        guard let access else { throw SpotifyError.signIn }
        return access.token
    }

    // Only a user-initiated preview belongs to Flashpaper. Observing Now
    // Playing or sharing a link never gives the camera control of other audio.
    func beginPreview(_ track: SpotifyTrackID, device: String?) {
        releasePreview()
        previewID = track
        previewDevice = device
    }

    func releasePreview() {
        pendingPause?.cancel()
        pendingPause = nil
        previewPhone?.stop()
        previewPhone = nil
        previewID = nil
        previewDevice = nil
    }

    func observePreview(_ state: SpotifyPlayback?) {
        guard let previewID else { return }
        guard let state, state.is_playing, state.track?.id == previewID,
              previewDevice == nil || state.device?.id == previewDevice else {
            releasePreview()
            return
        }
        previewDevice = state.device?.id
    }

    func detachPlayer(_ phone: SpotifyPhonePlayer) {
        guard let previewID, phone.playingID == previewID else { phone.stop(); return }
        previewPhone = phone
        phone.watchPreview { [weak self, weak phone] in
            guard let self, self.previewPhone === phone else { return }
            self.releasePreview()
        }
    }

    // The user can leave the keyboard and record while listening. Stop only
    // the same preview on the same player, without blocking camera teardown.
    func finishPreview() {
        guard let id = previewID else { return }
        let device = previewDevice
        previewID = nil
        previewDevice = nil
        if let phone = previewPhone {
            previewPhone = nil
            phone.pauseAndDisconnect(ifPlaying: id)
            return
        }
        pendingPause = Task { [weak self] in
            guard let self, let state = try? await playback(), !Task.isCancelled,
                  state.track?.id == id, state.is_playing, state.device?.is_restricted == false,
                  state.device?.id == device else { return }
            _ = try? await player(.pause, device: device)
        }
    }

    func phonePlayer() async throws -> SpotifyPhonePlayer? {
        // A reopened panel gets a fresh snapshot and artwork subscription.
        previewPhone?.stop()
        previewPhone = nil
        guard MusicProvider.spotifyInstalled else { return nil }
        return try await SpotifyPhonePlayer(clientID: clientID, token: accessToken())
    }

    private func player(_ command: Command? = nil, device: String? = nil) async throws -> Data? {
        let suffix = command.map { "/" + $0.path } ?? ""
        var url = URL(string: "https://api.spotify.com/v1/me/player" + suffix)!
        if let device { url.append(queryItems: [URLQueryItem(name: "device_id", value: device)]) }
        return try await request(url, command: command)
    }

    private func request(_ url: URL, command: Command? = nil, retry: Bool = true) async throws -> Data? {
        if let retryAfter, monotonicNow() < retryAfter { throw SpotifyError.busy }
        let current = generation
        let token = try await accessToken()
        try Task.checkCancellation()
        var request = URLRequest(url: url)
        request.httpMethod = command == nil ? "GET" : "PUT"
        request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        if case let .start(id, position) = command {
            struct Start: Encodable {
                let uris: [String]
                let position_ms: Int?
            }
            request.httpBody = try JSONEncoder().encode(Start(uris: [id.uri], position_ms: position > 0 ? position : nil))
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await session.data(for: request)
        guard current == generation else { throw CancellationError() }
        guard let http = response as? HTTPURLResponse else { throw SpotifyError.unavailable }
        switch http.statusCode {
        case 200...299: return data.isEmpty ? nil : data
        case 401 where retry:
            self.access = nil
            return try await self.request(url, command: command, retry: false)
        case 401: throw SpotifyError.signIn
        case 403: throw SpotifyError.restricted
        case 404: throw SpotifyError.noDevice
        case 429:
            let delay = SpotifyRetryPolicy.delay(from: http.value(forHTTPHeaderField: "Retry-After"))
            retryAfter = monotonicNow() + .seconds(delay)
            throw SpotifyError.busy
        default: throw SpotifyError.unavailable
        }
    }

    func playback() async throws -> SpotifyPlayback? {
        let data = try await player()
        return try data.map { try JSONDecoder().decode(SpotifyPlayback.self, from: $0) }
    }

    func send(_ command: Command) async throws {
        _ = try await player(command)
    }

    func artwork(for track: SpotifyTrack) async -> UIImage? {
        guard let url = track.artworkURL, url.scheme == "https", let host = url.host,
              host.hasSuffix(".scdn.co") || host.hasSuffix(".spotifycdn.com"),
              let (data, _) = try? await session.data(from: url), data.count < 4_000_000 else { return nil }
        return UIImage(data: data)
    }
}
