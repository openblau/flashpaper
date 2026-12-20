// GoogleDriveClient.swift
// Copyright (c) 2026 Flashpaper, LLC

import AuthenticationServices
import Combine
import CryptoKit
import Foundation
import os
import UIKit

nonisolated enum GoogleDriveError: LocalizedError, Equatable {
    case notConfigured
    case notConnected
    case signIn
    case permissionDenied
    case invalidFileID
    case fileTooLarge
    case notFound
    case unavailable

    var errorDescription: String? {
        switch self {
        case .notConfigured:
            "Google Drive isn’t configured in this build."
        case .notConnected:
            "Connect Google Drive in Menu or Group Members to share photos and videos with Android."
        case .signIn:
            "Google Drive couldn’t verify your account. Reconnect and try again."
        case .permissionDenied:
            "Google Drive denied access. Check your account permissions and available storage."
        case .invalidFileID:
            "Invalid Google Drive file reference."
        case .fileTooLarge:
            "This file exceeds the 64 MiB transfer limit."
        case .notFound:
            "This file is no longer available in Google Drive."
        case .unavailable:
            "Couldn’t reach Google Drive. Check your connection and try again."
        }
    }
}

nonisolated struct GoogleDriveAuthorization: Sendable {
    static let scopes = "openid email https://www.googleapis.com/auth/drive.file"

    let clientID: String
    let reversedClientID: String
    let state: String
    let verifier: String

    init(clientID: String, reversedClientID: String, state: String = UUID().uuidString,
         verifier: String = (UUID().uuidString + UUID().uuidString).replacingOccurrences(of: "-", with: "")) {
        self.clientID = clientID
        self.reversedClientID = reversedClientID
        self.state = state
        self.verifier = verifier
    }

    var redirectURI: String { "\(reversedClientID):/oauth2redirect/google" }

    static func challenge(for verifier: String) -> String {
        Data(SHA256.hash(data: Data(verifier.utf8))).pushBase64
    }

    var url: URL {
        var parts = URLComponents(string: "https://accounts.google.com/o/oauth2/v2/auth")!
        parts.queryItems = [
            URLQueryItem(name: "client_id", value: clientID),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "redirect_uri", value: redirectURI),
            URLQueryItem(name: "scope", value: Self.scopes),
            URLQueryItem(name: "state", value: state),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "code_challenge", value: Self.challenge(for: verifier)),
            URLQueryItem(name: "access_type", value: "offline"),
            URLQueryItem(name: "prompt", value: "consent"),
        ]
        return parts.url!
    }

    func code(from callback: URL) throws -> String {
        guard var parts = URLComponents(url: callback, resolvingAgainstBaseURL: false) else {
            throw GoogleDriveError.signIn
        }
        let items = parts.queryItems ?? []
        parts.query = nil
        parts.fragment = nil
        let codes = items.filter { $0.name == "code" }
        guard parts.string == redirectURI,
              items.filter({ $0.name == "state" }).map(\.value) == [state],
              !items.contains(where: { $0.name == "error" }),
              codes.count == 1,
              let code = codes.first?.value, !code.isEmpty else {
            throw GoogleDriveError.signIn
        }
        return code
    }

    static func tokenRequest(_ fields: [String: String], endpoint: URL = URL(string: "https://oauth2.googleapis.com/token")!) -> URLRequest {
        var request = URLRequest(url: endpoint)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var body = URLComponents()
        body.queryItems = fields.map { URLQueryItem(name: $0.key, value: $0.value) }
        request.httpBody = body.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B").data(using: .utf8)
        return request
    }

    static func isValidFileID(_ id: String) -> Bool {
        guard (1...200).contains(id.utf8.count) else { return false }
        return id.utf8.allSatisfy { b in
            (0x30...0x39).contains(b) || (0x41...0x5A).contains(b) || (0x61...0x7A).contains(b) || b == 0x5F || b == 0x2D
        }
    }

    static func normalizedEmail(_ raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              (3...128).contains(trimmed.utf8.count),
              trimmed.contains("@"),
              !trimmed.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) }) else {
            return nil
        }
        return trimmed
    }

    static func multipartBody(metadataJSON: Data, binary: Data, boundary: String) -> Data {
        var data = Data()
        data.append(Data("--\(boundary)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".utf8))
        data.append(metadataJSON)
        data.append(Data("\r\n--\(boundary)\r\nContent-Type: application/octet-stream\r\n\r\n".utf8))
        data.append(binary)
        data.append(Data("\r\n--\(boundary)--\r\n".utf8))
        return data
    }
}

private nonisolated struct DriveCredentialBlob: GenericPasswordConvertible, Codable {
    let refreshToken: String
    let email: String

    var rawRepresentation: Data {
        (try? JSONEncoder().encode(self)) ?? Data()
    }

    init(refreshToken: String, email: String) {
        self.refreshToken = refreshToken
        self.email = email
    }

    init<D: ContiguousBytes>(rawRepresentation: D) throws {
        let data = rawRepresentation.withUnsafeBytes { Data($0) }
        self = try JSONDecoder().decode(Self.self, from: data)
    }
}

private final class GoogleDrivePresentation: NSObject, ASWebAuthenticationPresentationContextProviding {
    let window: UIWindow
    init(_ window: UIWindow) { self.window = window }
    func presentationAnchor(for _: ASWebAuthenticationSession) -> ASPresentationAnchor { window }
}

/// User-owned Google Drive client for cross-platform (iPhone ↔ Android) encrypted media pulls.
/// Matches Android's `PersonalDrive.kt`: encrypted blobs live in the sender's own Drive with
/// explicit per-recipient reader grants (`type: "user", role: "reader"`), never link sharing,
/// and zero media bytes ever transit Flashpaper infrastructure.
@MainActor
final class GoogleDriveClient {
    static let shared = GoogleDriveClient()

    private struct TokenResponse: Decodable {
        let access_token: String
        let expires_in: Int
        let refresh_token: String?
    }

    private struct AboutResponse: Decodable {
        struct User: Decodable { let emailAddress: String? }
        let user: User?
    }

    private struct UserInfoResponse: Decodable {
        let email: String?
    }

    private struct FileIDResponse: Decodable {
        let id: String
    }

    private struct FileListResponse: Decodable {
        struct Entry: Decodable {
            let id: String
            let appProperties: [String: String]?
        }
        let files: [Entry]?
        let nextPageToken: String?
    }

    private let session: URLSession
    private let apiRoot: URL
    private let tokenEndpoint: URL
    private let clientID: String
    private let reversedClientID: String
    private let store = GenericPasswordStore()
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "GoogleDrive")
    private var keychainAccount: String { "com.joeblau.flashpaper.googledrive." + clientID }
    private var refreshToken: String?
    private var access: (token: String, expires: Date)?
    private var login: ASWebAuthenticationSession?
    private var generation = 0
    private var refreshing: Task<Void, Error>?

    let connectionChanged = PassthroughSubject<Void, Never>()
    private(set) var isConnecting = false
    private(set) var connectedEmail: String?

    var isConfigured: Bool { !clientID.isEmpty && !reversedClientID.isEmpty }
    var isConnected: Bool { isConfigured && refreshToken != nil && connectedEmail != nil }

    init(
        clientID: String? = nil,
        reversedClientID: String? = nil,
        apiRoot: URL = URL(string: "https://www.googleapis.com")!,
        tokenEndpoint: URL = URL(string: "https://oauth2.googleapis.com/token")!,
        configuration: URLSessionConfiguration = .ephemeral,
        loadFromKeychain: Bool = true
    ) {
        let plist = Self.loadGoogleServiceInfo()
        self.clientID = clientID ?? plist.clientID
        self.reversedClientID = reversedClientID ?? plist.reversedClientID
        self.apiRoot = apiRoot
        self.tokenEndpoint = tokenEndpoint
        configuration.timeoutIntervalForRequest = 30
        configuration.timeoutIntervalForResource = 120
        session = URLSession(configuration: configuration)
        if loadFromKeychain && isConfigured {
            if let saved: DriveCredentialBlob = try? store.readKey(account: keychainAccount),
               !saved.refreshToken.isEmpty,
               let normalized = GoogleDriveAuthorization.normalizedEmail(saved.email) {
                refreshToken = saved.refreshToken
                connectedEmail = normalized
            }
        }
    }

    private static func loadGoogleServiceInfo() -> (clientID: String, reversedClientID: String) {
        guard let url = Bundle.main.url(forResource: "GoogleService-Info", withExtension: "plist"),
              let data = try? Data(contentsOf: url),
              let dict = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any],
              let client = dict["CLIENT_ID"] as? String,
              let reversed = dict["REVERSED_CLIENT_ID"] as? String else {
            return ("", "")
        }
        return (client, reversed)
    }

    /// For unit tests only: injects an in-memory authorized token & email without Keychain writes.
    func seedForTesting(accessToken: String, email: String, refreshToken: String = "test-refresh") {
        self.refreshToken = refreshToken
        self.connectedEmail = GoogleDriveAuthorization.normalizedEmail(email)
        self.access = (accessToken, Date().addingTimeInterval(3600))
    }

    func connect(from window: UIWindow) async throws {
        guard !isConnected else { return }
        guard isConfigured, !isConnecting else { throw GoogleDriveError.notConfigured }
        isConnecting = true
        connectionChanged.send()
        defer {
            isConnecting = false
            connectionChanged.send()
        }
        let current = generation
        let auth = GoogleDriveAuthorization(clientID: clientID, reversedClientID: reversedClientID)
        let presentation = GoogleDrivePresentation(window)
        defer {
            login = nil
            withExtendedLifetime(presentation) {}
        }
        let callback: URL = try await withCheckedThrowingContinuation { continuation in
            let web = ASWebAuthenticationSession(
                url: auth.url,
                callback: .customScheme(reversedClientID)
            ) { url, error in
                if let url { continuation.resume(returning: url) }
                else { continuation.resume(throwing: error ?? GoogleDriveError.signIn) }
            }
            login = web
            web.presentationContextProvider = presentation
            if !web.start() { continuation.resume(throwing: GoogleDriveError.signIn) }
        }
        let code = try auth.code(from: callback)
        let token = try await exchangeToken([
            "grant_type": "authorization_code",
            "code": code,
            "redirect_uri": auth.redirectURI,
            "code_verifier": auth.verifier,
        ], generation: current)
        guard let newRefresh = token.refresh_token, !newRefresh.isEmpty else {
            throw GoogleDriveError.signIn
        }
        let email = try await fetchAccountEmail(accessToken: token.access_token)
        guard current == generation else { throw CancellationError() }
        try saveCredentials(refreshToken: newRefresh, email: email)
        access = (token.access_token, Date().addingTimeInterval(TimeInterval(token.expires_in) - 60))
        connectionChanged.send()
    }

    func disconnect() throws {
        refreshing?.cancel()
        refreshing = nil
        generation += 1
        login?.cancel()
        login = nil
        try? store.deleteKey(account: keychainAccount)
        refreshToken = nil
        connectedEmail = nil
        access = nil
        connectionChanged.send()
    }

    /// Uploads encrypted ciphertext ONCE to the sender's own Google Drive and grants explicit
    /// named `reader` access to every recipient email before returning the Drive `fileID`.
    /// Never uses link sharing; rolls back and deletes the file if any reader grant fails.
    func uploadEncryptedDelivery(
        ciphertext: Data,
        recipients: Set<String>,
        transferID: String,
        kind: String
    ) async throws -> String {
        let validEmails = recipients.compactMap(GoogleDriveAuthorization.normalizedEmail)
        guard !validEmails.isEmpty, validEmails.count == recipients.count else {
            throw GoogleDriveError.permissionDenied
        }
        guard ciphertext.count <= 64 * 1024 * 1024 + 4096 else {
            throw GoogleDriveError.fileTooLarge
        }

        let metadata: [String: Any] = [
            "name": "Flashpaper encrypted \(kind)",
            "appProperties": [
                "app": "flashpaper-peer",
                "transfer": transferID,
                "kind": kind,
                "created": String(Int64(Date().timeIntervalSince1970 * 1000)),
            ],
        ]
        let metadataJSON = try JSONSerialization.data(withJSONObject: metadata)
        let boundary = "flashpaper-\(UUID().uuidString)"
        let multipart = GoogleDriveAuthorization.multipartBody(
            metadataJSON: metadataJSON,
            binary: ciphertext,
            boundary: boundary
        )

        var components = URLComponents(url: apiRoot.appendingPathComponent("upload/drive/v3/files"), resolvingAgainstBaseURL: false)!
        components.queryItems = [
            URLQueryItem(name: "uploadType", value: "multipart"),
            URLQueryItem(name: "fields", value: "id"),
        ]
        let uploadResponse = try await authorizedRequest(
            url: components.url!,
            method: "POST",
            contentType: "multipart/related; boundary=\(boundary)",
            body: multipart
        )
        let created = try JSONDecoder().decode(FileIDResponse.self, from: uploadResponse)
        guard GoogleDriveAuthorization.isValidFileID(created.id) else {
            throw GoogleDriveError.invalidFileID
        }

        do {
            for email in validEmails.sorted() where email != connectedEmail {
                try await grantReader(fileID: created.id, email: email)
            }
            return created.id
        } catch {
            // Roll back immediately so no orphaned file remains on permission failure.
            try? await delete(fileID: created.id)
            throw error
        }
    }

    func download(fileID: String, limit: Int) async throws -> Data {
        guard GoogleDriveAuthorization.isValidFileID(fileID) else {
            throw GoogleDriveError.invalidFileID
        }
        var components = URLComponents(url: apiRoot.appendingPathComponent("drive/v3/files/\(fileID)"), resolvingAgainstBaseURL: false)!
        components.queryItems = [URLQueryItem(name: "alt", value: "media")]
        let data = try await authorizedRequest(url: components.url!, method: "GET")
        guard data.count <= limit else { throw GoogleDriveError.fileTooLarge }
        return data
    }

    func delete(fileID: String) async throws {
        guard GoogleDriveAuthorization.isValidFileID(fileID) else {
            throw GoogleDriveError.invalidFileID
        }
        let url = apiRoot.appendingPathComponent("drive/v3/files/\(fileID)")
        _ = try await authorizedRequest(url: url, method: "DELETE", missingOK: true)
    }

    /// Removes any expired peer-delivery blobs left in this user's Drive (e.g. if a peer never ACK'd).
    func pruneExpiredDeliveries(maxAgeSeconds: TimeInterval = 86_400) async {
        guard isConnected else { return }
        let cutoffMS = Int64((Date().timeIntervalSince1970 - maxAgeSeconds) * 1000)
        var pageToken: String? = nil
        repeat {
            var components = URLComponents(url: apiRoot.appendingPathComponent("drive/v3/files"), resolvingAgainstBaseURL: false)!
            var items = [
                URLQueryItem(name: "spaces", value: "drive"),
                URLQueryItem(name: "q", value: "trashed = false and 'me' in owners and appProperties has { key='app' and value='flashpaper-peer' }"),
                URLQueryItem(name: "fields", value: "nextPageToken,files(id,appProperties)"),
                URLQueryItem(name: "pageSize", value: "100"),
            ]
            if let pageToken { items.append(URLQueryItem(name: "pageToken", value: pageToken)) }
            components.queryItems = items
            guard let data = try? await authorizedRequest(url: components.url!, method: "GET"),
                  let page = try? JSONDecoder().decode(FileListResponse.self, from: data) else { return }
            for entry in page.files ?? [] {
                guard GoogleDriveAuthorization.isValidFileID(entry.id),
                      let createdRaw = entry.appProperties?["created"],
                      let createdMS = Int64(createdRaw),
                      createdMS < cutoffMS else { continue }
                try? await delete(fileID: entry.id)
            }
            pageToken = page.nextPageToken
        } while pageToken != nil
    }

    // MARK: - Private

    private func grantReader(fileID: String, email: String) async throws {
        var components = URLComponents(
            url: apiRoot.appendingPathComponent("drive/v3/files/\(fileID)/permissions"),
            resolvingAgainstBaseURL: false
        )!
        components.queryItems = [URLQueryItem(name: "sendNotificationEmail", value: "false")]
        let grant: [String: String] = [
            "type": "user",
            "role": "reader",
            "emailAddress": email,
        ]
        let body = try JSONSerialization.data(withJSONObject: grant)
        _ = try await authorizedRequest(
            url: components.url!,
            method: "POST",
            contentType: "application/json; charset=utf-8",
            body: body
        )
    }

    private func fetchAccountEmail(accessToken: String) async throws -> String {
        var components = URLComponents(url: apiRoot.appendingPathComponent("drive/v3/about"), resolvingAgainstBaseURL: false)!
        components.queryItems = [URLQueryItem(name: "fields", value: "user(emailAddress)")]
        var request = URLRequest(url: components.url!)
        request.httpMethod = "GET"
        request.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        if status == 200,
           let about = try? JSONDecoder().decode(AboutResponse.self, from: data),
           let email = GoogleDriveAuthorization.normalizedEmail(about.user?.emailAddress) {
            return email
        }
        log.error("Google Drive about lookup failed (HTTP \(status)); falling back to OpenID userinfo")
        guard apiRoot.host == "www.googleapis.com",
              let userInfoURL = URL(string: "https://openidconnect.googleapis.com/v1/userinfo") else {
            throw GoogleDriveError.signIn
        }
        var userInfoRequest = URLRequest(url: userInfoURL)
        userInfoRequest.httpMethod = "GET"
        userInfoRequest.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        let (infoData, infoResponse) = try await session.data(for: userInfoRequest)
        let infoStatus = (infoResponse as? HTTPURLResponse)?.statusCode ?? 0
        guard infoStatus == 200,
              let info = try? JSONDecoder().decode(UserInfoResponse.self, from: infoData),
              let email = GoogleDriveAuthorization.normalizedEmail(info.email) else {
            log.error("Google OpenID userinfo lookup failed (HTTP \(infoStatus))")
            throw GoogleDriveError.signIn
        }
        return email
    }

    private func saveCredentials(refreshToken: String, email: String) throws {
        let blob = DriveCredentialBlob(refreshToken: refreshToken, email: email)
        try store.storeKey(blob, account: keychainAccount)
        self.refreshToken = refreshToken
        self.connectedEmail = email
    }

    private func exchangeToken(_ fields: [String: String], generation: Int) async throws -> TokenResponse {
        var payload = fields
        payload["client_id"] = clientID
        let (data, response) = try await session.data(for: GoogleDriveAuthorization.tokenRequest(payload, endpoint: tokenEndpoint))
        guard self.generation == generation else { throw CancellationError() }
        let status = (response as? HTTPURLResponse)?.statusCode
        guard status == 200 else {
            log.error("Google Drive token exchange failed (HTTP \(status ?? 0))")
            if fields["grant_type"] == "refresh_token" {
                let err = try? JSONDecoder().decode([String: String].self, from: data)
                if status == 400, err?["error"] == "invalid_grant" {
                    try? disconnect()
                    throw GoogleDriveError.signIn
                }
                throw GoogleDriveError.unavailable
            }
            throw GoogleDriveError.signIn
        }
        return try JSONDecoder().decode(TokenResponse.self, from: data)
    }

    private func validAccessToken() async throws -> String {
        guard let refreshToken else { throw GoogleDriveError.notConnected }
        if (access?.expires ?? .distantPast) <= Date() {
            if let refreshing {
                try await refreshing.value
            } else {
                let current = generation
                let task = Task {
                    let token = try await self.exchangeToken([
                        "grant_type": "refresh_token",
                        "refresh_token": refreshToken,
                    ], generation: current)
                    if let rotated = token.refresh_token, !rotated.isEmpty, let email = self.connectedEmail {
                        try? self.saveCredentials(refreshToken: rotated, email: email)
                    }
                    self.access = (token.access_token, Date().addingTimeInterval(TimeInterval(token.expires_in) - 60))
                }
                refreshing = task
                defer { if current == generation { refreshing = nil } }
                try await task.value
            }
        }
        guard let access else { throw GoogleDriveError.notConnected }
        return access.token
    }

    private func authorizedRequest(
        url: URL,
        method: String,
        contentType: String? = nil,
        body: Data? = nil,
        missingOK: Bool = false,
        retryAuth: Bool = true
    ) async throws -> Data {
        let current = generation
        let token = try await validAccessToken()
        try Task.checkCancellation()
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        if let contentType {
            request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }
        request.httpBody = body
        let (data, response) = try await session.data(for: request)
        guard current == generation else { throw CancellationError() }
        guard let http = response as? HTTPURLResponse else {
            throw GoogleDriveError.unavailable
        }
        switch http.statusCode {
        case 200...299:
            return data
        case 404 where missingOK:
            return Data()
        case 404:
            throw GoogleDriveError.notFound
        case 401 where retryAuth:
            access = nil
            return try await authorizedRequest(
                url: url,
                method: method,
                contentType: contentType,
                body: body,
                missingOK: missingOK,
                retryAuth: false
            )
        case 401:
            throw GoogleDriveError.signIn
        case 403:
            log.error("Google Drive denied request (HTTP 403)")
            throw GoogleDriveError.permissionDenied
        default:
            log.error("Google Drive request failed (HTTP \(http.statusCode))")
            throw GoogleDriveError.unavailable
        }
    }
}
