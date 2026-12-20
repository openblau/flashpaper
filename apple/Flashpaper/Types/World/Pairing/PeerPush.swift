// PeerPush.swift

import CloudKit
import Combine
import CryptoKit
import FirebaseAppCheck
import FirebaseCore
import FirebaseMessaging
import Foundation
import os
import UIKit
import UserNotifications

nonisolated extension Data {
    var pushBase64: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    init?(pushBase64 string: String) {
        var base = string.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        base += String(repeating: "=", count: (4 - base.count % 4) % 4)
        self.init(base64Encoded: base)
        guard pushBase64 == string else { return nil }
    }
}

/// Only a verified pair can derive both directions. The registration credential
/// also needs the receiving phone's private key. It never goes to the sender.
nonisolated struct PeerChannel {
    let destination: String
    let incoming: String
    let owner: String
    let mediaSend: SymmetricKey
    let mediaReceive: SymmetricKey
    let sendingKey: SymmetricKey
    let receivingKey: SymmetricKey

    init(local: Curve25519.KeyAgreement.PrivateKey, peer: Data) throws {
        let own = local.publicKey.rawRepresentation
        guard peer != own else { throw PushError.invalid }
        let shared = try local.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: peer))
        func derive(_ label: String, _ recipient: Data) -> SymmetricKey {
            shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: recipient,
                sharedInfo: Data("flashpaper/peer-push/v1/\(label)".utf8), outputByteCount: 32)
        }
        let inbound = derive("route", own).withUnsafeBytes { Data($0) }
        incoming = inbound.pushBase64
        destination = derive("route", peer).withUnsafeBytes { Data($0).pushBase64 }
        mediaSend = derive("media", peer)
        mediaReceive = derive("media", own)
        sendingKey = derive("box", peer)
        receivingKey = derive("box", own)
        owner = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: local.rawRepresentation),
            salt: inbound, info: Data("flashpaper/peer-push/v1/owner".utf8), outputByteCount: 32)
            .withUnsafeBytes { Data($0).pushBase64 }
    }

    func seal(_ notice: PeerNotice) throws -> String {
        try sealBytes(JSONEncoder().encode(notice))
    }

    func sealBytes(_ data: Data) throws -> String {
        let box = try ChaChaPoly.seal(data, using: sendingKey).combined.pushBase64
        guard box.count <= 512 else { throw PushError.invalid }
        return box
    }

    func open(_ box: String, now: Int = Int(Date().timeIntervalSince1970)) throws -> PeerNotice {
        try parseTap(decrypt(box), now: now)
    }

    func decrypt(_ box: String) throws -> Data {
        guard (64...512).contains(box.utf8.count), let bytes = Data(pushBase64: box) else { throw PushError.invalid }
        return try ChaChaPoly.open(.init(combined: bytes), using: receivingKey)
    }

    func parseTap(_ data: Data, now: Int) throws -> PeerNotice {
        let notice = try JSONDecoder().decode(PeerNotice.self, from: data)
        guard notice.v == 1, (now - 86400...now + Int(phoneClockSkewSeconds)).contains(notice.sentAt) else { throw PushError.invalid }
        return notice
    }
}

nonisolated struct PeerNotice: Codable, Equatable {
    enum Kind: String, Codable { case tap }
    var v = 1
    var id = UUID()
    var sentAt = Int(Date().timeIntervalSince1970)
    var kind: Kind = .tap
}

/// Authenticated in-band key rotation control packets (`FPK1` / `FPK2`) matching PeerPush.kt 1:1.
/// Older app versions silently ignore `FPK1` without notifying and continue operating on the
/// legacy route until they upgrade, converging seamlessly once both sides update.
nonisolated struct PeerKeyRotate: Equatable, Sendable {
    static let magic = Data("FPK1".utf8)
    static let ackMagic = Data("FPK2".utf8)
    private static let proofDomain = Data("flashpaper/key-rotate/v1".utf8)

    let sentAt: Int64
    let id: UUID
    let newPublicKey: Data
    let proof: Data

    static func create(oldKey: Curve25519.KeyAgreement.PrivateKey,
                       newKey: Curve25519.KeyAgreement.PrivateKey,
                       peer: Data,
                       sentAt: Int64 = Int64(Date().timeIntervalSince1970),
                       id: UUID = UUID()) throws -> Data {
        let oldPub = oldKey.publicKey.rawRepresentation
        let newPub = newKey.publicKey.rawRepresentation
        guard oldPub != newPub, newPub != peer else { throw PushError.invalid }
        let nextChannel = try PeerChannel(local: newKey, peer: peer)
        let idData = withUnsafeBytes(of: id.uuid) { Data($0) }
        let proof = Data(HMAC<SHA256>.authenticationCode(
            for: proofDomain + oldPub + newPub + idData,
            using: nextChannel.sendingKey
        ).prefix(16))
        var out = magic
        withUnsafeBytes(of: sentAt.bigEndian) { out.append(contentsOf: $0) }
        out.append(idData)
        out.append(newPub)
        out.append(proof)
        return out
    }

    static func decodeAndVerify(_ data: Data,
                                localKey: Curve25519.KeyAgreement.PrivateKey,
                                oldPeerPublicKey: Data,
                                now: Int64) throws -> Self {
        guard data.count == 76, data.prefix(4) == magic else { throw PushError.invalid }
        let sentAt = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int64.self)) }
        guard (now - 86_400...now + phoneClockSkewSeconds).contains(sentAt) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 12, as: uuid_t.self)) }
        let idData = Data(data[12..<28])
        let newPub = Data(data[28..<60])
        let proof = Data(data[60..<76])
        guard newPub != localKey.publicKey.rawRepresentation,
              newPub != oldPeerPublicKey,
              newPub.contains(where: { $0 != 0 }) else { throw PushError.invalid }
        let nextChannel = try PeerChannel(local: localKey, peer: newPub)
        let expected = Data(HMAC<SHA256>.authenticationCode(
            for: proofDomain + oldPeerPublicKey + newPub + idData,
            using: nextChannel.receivingKey
        ).prefix(16))
        guard proof == expected else { throw PushError.invalid }
        return Self(sentAt: sentAt, id: id, newPublicKey: newPub, proof: proof)
    }

    static func encodeAck(oldPublicKey: Data, id: UUID, sentAt: Int64 = Int64(Date().timeIntervalSince1970)) throws -> Data {
        guard oldPublicKey.count == 32 else { throw PushError.invalid }
        var out = ackMagic
        withUnsafeBytes(of: sentAt.bigEndian) { out.append(contentsOf: $0) }
        withUnsafeBytes(of: id.uuid) { out.append(contentsOf: $0) }
        out.append(oldPublicKey)
        return out
    }

    static func decodeAck(_ data: Data, expectedOldPublicKey: Data, now: Int64) throws -> UUID {
        guard data.count == 60, data.prefix(4) == ackMagic else { throw PushError.invalid }
        let sentAt = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int64.self)) }
        guard (now - 86_400...now + phoneClockSkewSeconds).contains(sentAt) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 12, as: uuid_t.self)) }
        let oldPub = Data(data[28..<60])
        guard oldPub == expectedOldPublicKey else { throw PushError.invalid }
        return id
    }
}

@MainActor enum PeerHandoff {
    static func run(
        registerRoute: () async throws -> Void,
        sendAcknowledgement: () async throws -> Void,
        revokeOldRoute: () async throws -> Void
    ) async throws {
        try await registerRoute()
        try await sendAcknowledgement()
        try await revokeOldRoute()
    }
}

nonisolated enum PushError: Error { case invalid, unavailable, rejected(Int) }

@MainActor
final class PeerPush: NSObject, MessagingDelegate {
    static let shared: PeerPush = {
        let push = PeerPush()
        push.onCameraTilesRenamed { renames in
            PeerPush.renameTiles(renames, account: Current.cloudKitUserSubject.value?.stableAccountIdentifier,
                                 defaults: .standard, pages: Current.groupPages)
        }
        return push
    }()
    let profiles = PhoneProfileCache()
    let groupChanges = PassthroughSubject<Void, Never>()
    let defaults: UserDefaults
    typealias Transport = @MainActor ([String: String]) async throws -> Void
    typealias IdentityProvider = @MainActor () -> Curve25519.KeyAgreement.PrivateKey?
    typealias ApplicationState = @MainActor () -> UIApplication.State
    typealias RemoveDelivered = @MainActor ([String]) -> Void

    private let endpoint = URL(string: "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush")!
    private let transport: Transport?
    private let identityProvider: IdentityProvider?
    private let legacyIdentityProvider: IdentityProvider?
    private let applicationState: ApplicationState
    private let removeDelivered: RemoveDelivered
    let credentials: PeerCredentialStore
    /// The latest ordered replay-history maintenance for migrated or retired routes.
    private(set) var mediaMaintenance: Task<Void, Never>?
    private(set) var token: String?
    var hasAPNSToken = false
    private(set) var registration: Task<Void, Never>?
    private var driveObservation: AnyCancellable?
    private var departureRetry: Task<Void, Never>?
    /// Revocation of the previous account's routes; registration waits for it so it never races a re-register.
    private(set) var accountRetirement: Task<Void, Never>?
    private var rateLimitRetry: Task<Void, Never>?
    /// How long registration pauses after peerPush answers HTTP 429 before resuming where it stopped.
    var rateLimitPause: Duration = .seconds(60)
    /// Short backoff when joining right after pairing while the owner's phone is still registering its route.
    var joinRetryDelays: [Duration] = [.milliseconds(1500), .milliseconds(2500), .milliseconds(4000)]
    /// Every peerPush request is spaced to at most `requestBudget` per rolling `requestWindow`, below the
    /// server's 90 per caller per minute, so registration, tap, group and media bursts never hit 429.
    var requestBudget = 80
    var requestWindow: Duration = .seconds(60)
    private var recentRequests = [ContinuousClock.Instant]()
    /// Wall clock for phone-group membership bookkeeping; tests move it to simulate clock changes.
    var membershipClock: () -> Date = { Date() }
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "PeerPush")

    init(
        defaults: UserDefaults = .standard,
        credentials: PeerCredentialStore = .shared,
        transport: Transport? = nil,
        identity: IdentityProvider? = nil,
        legacyIdentity: IdentityProvider? = nil,
        token: String? = nil,
        applicationState: ApplicationState? = nil,
        removeDelivered: RemoveDelivered? = nil
    ) {
        self.defaults = defaults
        self.credentials = credentials
        self.transport = transport
        identityProvider = identity
        legacyIdentityProvider = legacyIdentity
        self.token = token
        self.applicationState = applicationState ?? { UIApplication.shared.applicationState }
        self.removeDelivered = removeDelivered ?? {
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: $0)
        }
        super.init()
    }

    /// A phone tile's id embeds the remote peer's key, so a remote key rotation renames it. Layers
    /// that save state under tile ids register here to move it to the new id (#85 C0123).
    typealias CameraTileRenameHandler = @MainActor (_ renames: [String: String]) -> Void
    private var cameraTileRenameHandlers: [CameraTileRenameHandler] = []

    func onCameraTilesRenamed(_ handler: @escaping CameraTileRenameHandler) {
        cameraTileRenameHandlers.append(handler)
    }

    /// Moves `account`'s sensor choices and saved tile order from old tile ids to new ones.
    static func renameTiles(_ renames: [String: String], account: String?, defaults: UserDefaults, pages: GroupPages) {
        guard let account, !renames.isEmpty else { return }
        GroupCapturePreferences(defaults: defaults, account: account).renamePhoneTiles(renames, account: account)
        pages.renameTiles(renames, account: account)
    }

    /// Key bootstrap is what makes `identity()` available, so routes register right after it.
    func refreshAfterKeyBootstrap(_ bootstrap: () async -> Void) async {
        await bootstrap()
        refresh()
    }

    /// Signing in can make a stored identity readable again; register its routes then.
    func refreshOnSignIn<Users: Publisher>(_ users: Users) -> AnyCancellable
        where Users.Output == CKRecord?, Users.Failure == Never {
        users.compactMap { $0 }
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.refresh() }
    }

    func configure() {
        if FirebaseApp.app() == nil {
            AppCheck.setAppCheckProviderFactory(AppAttestProviderFactory())
            FirebaseApp.configure()
        }
        Messaging.messaging().delegate = self
        if driveObservation == nil {
            driveObservation = GoogleDriveClient.shared.connectionChanged
                .receive(on: DispatchQueue.main)
                .sink { [weak self] in
                    guard let self else { return }
                    Task {
                        await self.announceDriveInfoToPeers(force: true)
                        PhoneMedia.shared.refresh()
                    }
                }
        }
    }

    func registerAPNS(_ data: Data) {
        let messaging = Messaging.messaging()
        // The backend targets registration tokens through the Admin SDK. Firebase
        // installation IDs use a different addressing API and aren't interchangeable.
        messaging.apnsToken = data
        messaging.isAutoInitEnabled = true
        hasAPNSToken = true
        if token != nil { refresh() }
        Task {
            do { registered(try await messaging.token()) }
            catch { log.error("FCM token unavailable") }
        }
    }

    nonisolated func messaging(_: Messaging, didReceiveRegistrationToken fcmToken: String?) {
        guard let fcmToken, !fcmToken.isEmpty else { return }
        Task { @MainActor in self.registered(fcmToken) }
    }

    func registered(_ value: String) {
        guard !value.isEmpty, token != value else { return }
        token = value
        guard hasAPNSToken else { return }
        refresh()
    }

    func identity() -> Curve25519.KeyAgreement.PrivateKey? {
        if let identityProvider { return identityProvider() }
        guard Current.cloudKitUserSubject.value != nil,
              let store = IdentityKeyStore.current(defaults: defaults),
              !store.hasPendingIdentityUpdate else { return nil }
        return try? store.readKey(Constant.privateEncryptionKey)
    }

    /// Archived pre-rotation X25519 key kept locally during the rolling migration grace window.
    func legacyIdentity() -> Curve25519.KeyAgreement.PrivateKey? {
        if let legacyIdentityProvider { return legacyIdentityProvider() }
        guard Current.cloudKitUserSubject.value != nil else { return nil }
        guard let store = IdentityKeyStore.current(defaults: defaults) else { return nil }
        let rotatedAt = store.rotatedAt
        if rotatedAt > 0,
           WallClock.elapsed(since: rotatedAt, now: Date().timeIntervalSince1970) >= CKContainer.legacyKeyMaxGraceSeconds {
            return nil
        }
        guard let legacy: Curve25519.KeyAgreement.PrivateKey = try? store.readKey(Constant.legacyPrivateEncryptionKey) else {
            return nil
        }
        if let current = identity(), legacy.publicKey.rawRepresentation == current.publicKey.rawRepresentation {
            return nil
        }
        return legacy
    }

    /// Returns whether any paired phones or active phone group memberships still live under the legacy key.
    var hasLegacyPeers: Bool {
        guard let legacy = legacyIdentity() else { return false }
        return !deliveryPeers(legacy).isEmpty
    }

    /// Resolves which local key (`current` or `legacy` grace key) currently owns the relationship with `peer`.
    func localKey(for peer: Data) -> Curve25519.KeyAgreement.PrivateKey? {
        guard let current = identity() else { return nil }
        if deliveryPeers(current).contains(peer) { return current }
        if let legacy = legacyIdentity(), deliveryPeers(legacy).contains(peer) { return legacy }
        return current
    }

    func localKey(for row: PhoneMembership) -> Curve25519.KeyAgreement.PrivateKey? {
        for key in activeIdentities() where rows(key).contains(row) { return key }
        return localKey(for: row.peer)
    }

    func supportsMediaSession(peer: Data, local: Data) -> Bool {
        memberships().contains {
            $0.peer == peer && $0.state == .member && localKey(for: $0)?.publicKey.rawRepresentation == local
        }
    }

    func activeIdentities() -> [Curve25519.KeyAgreement.PrivateKey] {
        guard let current = identity() else { return [] }
        if let legacy = legacyIdentity() { return [current, legacy] }
        return [current]
    }

    func peers(_ key: Curve25519.KeyAgreement.PrivateKey) -> [Data] {
        let prefix = "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "."
        return defaults.dictionaryRepresentation().compactMap { name, value in
            guard name.hasPrefix(prefix), (value as? Bool) == true,
                  let peer = Data(base64Encoded: String(name.dropFirst(prefix.count))), peer.count == 32 else { return nil }
            return peer
        }
    }

    func post(_ body: [String: String]) async throws {
        do {
            try await send(body)
        } catch PushError.rejected(429) where body["action"] == "notify" || body["action"] == "group" {
            // A tap, group change or media hint the server paced is sent again once its minute window has
            // rolled over instead of being dropped. The box carries a replay ID, so a late duplicate is ignored.
            try await Task.sleep(for: rateLimitPause)
            try await send(body)
        }
    }

    /// Waits until another request fits in the rolling budget. Requests are appended in time order.
    private func paceRequest() async throws {
        let clock = ContinuousClock()
        while true {
            let now = clock.now
            recentRequests.removeAll { now - $0 >= requestWindow }
            if recentRequests.count < requestBudget {
                recentRequests.append(now)
                return
            }
            try await clock.sleep(until: recentRequests[0] + requestWindow)
        }
    }

    private func send(_ body: [String: String]) async throws {
        try await paceRequest()
        if let transport { return try await transport(body) }
        let proof = try await AppCheck.appCheck().token(forcingRefresh: false)
        var request = URLRequest(url: endpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(proof.token, forHTTPHeaderField: "X-Firebase-AppCheck")
        request.httpBody = try JSONEncoder().encode(body)
        let (_, response) = try await URLSession.shared.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard status == 204 else { throw PushError.rejected(status) }
    }

    /// Sends a background-only control packet (`FPK1`/`FPK2` key rotation).
    func postSilent(route: String, box: String) async throws {
        try await post(["action": "silent", "route": route, "box": box])
    }

    /// Sends an authenticated silent control packet (`FPD0`, `FPD2`, `FPD3`) to a paired or link-joined peer.
    func sendSilentControl(to peer: Data, payload: Data) async throws {
        guard let key = localKey(for: peer), deliveryPeers(key).contains(peer) else {
            throw PushError.unavailable
        }
        let channel = try PeerChannel(local: key, peer: peer)
        try await postSilent(route: channel.destination, box: try channel.sealBytes(payload))
    }

    /// Sends an authenticated encrypted Google Drive media pointer (`FPD1`) via alert-priority push.
    func sendMediaPointer(to peer: Data, pointer: PeerDriveMedia) async throws {
        guard let key = localKey(for: peer), deliveryPeers(key).contains(peer) else {
            throw PushError.unavailable
        }
        let channel = try PeerChannel(local: key, peer: peer)
        let box = try channel.sealBytes(try pointer.encode())
        try await post(["action": "notify", "route": channel.destination, "box": box])
    }

    private func driveEmailKey(owner: Data, peer: Data) -> String {
        "peer.drive.email." + owner.pushBase64 + "." + peer.pushBase64
    }

    private func driveAnnouncedKey(owner: Data, peer: Data) -> String {
        "peer.drive.announced." + owner.pushBase64 + "." + peer.pushBase64
    }

    func driveEmail(for peer: Data) -> String? {
        guard let key = localKey(for: peer) else { return nil }
        return GoogleDriveAuthorization.normalizedEmail(
            defaults.string(forKey: driveEmailKey(owner: key.publicKey.rawRepresentation, peer: peer))
        )
    }

    func rememberDriveEmail(_ email: String, for peer: Data, under key: Curve25519.KeyAgreement.PrivateKey) {
        guard let normalized = GoogleDriveAuthorization.normalizedEmail(email) else { return }
        let storageKey = driveEmailKey(owner: key.publicKey.rawRepresentation, peer: peer)
        if defaults.string(forKey: storageKey) != normalized {
            defaults.set(normalized, forKey: storageKey)
            groupChanges.send()
        }
    }

    private static let driveInfoReplyCooldownSeconds: TimeInterval = 30

    private func lastDriveAnnouncedTimestamp(owner: Data, peer: Data) -> Double {
        guard let stamp = defaults.string(forKey: driveAnnouncedKey(owner: owner, peer: peer)),
              let sent = Double(stamp.split(separator: "|").last ?? "") else { return 0 }
        return sent
    }

    func shouldReplyDriveInfo(owner: Data, peer: Data, now: TimeInterval, hadEmail: Bool) -> Bool {
        if !hadEmail { return true }
        return WallClock.isDue(
            lastDriveAnnouncedTimestamp(owner: owner, peer: peer),
            now: now,
            interval: Self.driveInfoReplyCooldownSeconds
        )
    }

    /// Announces our connected Google Drive email and display name silently (`FPD0`) to all
    /// confirmed cross-platform peers so they can grant named Drive reader permissions.
    func announceDriveInfoToPeers(force: Bool = false, onlyPeer: Data? = nil) async {
        guard let email = GoogleDriveClient.shared.connectedEmail else { return }
        let name = ProfileName.cachedSender() ?? ""
        let fingerprint = email + "|" + name
        let now = Date().timeIntervalSince1970
        for key in activeIdentities() {
            let owner = key.publicKey.rawRepresentation
            for peer in deliveryPeers(key) {
                if let onlyPeer, peer != onlyPeer { continue }
                let stampKey = driveAnnouncedKey(owner: owner, peer: peer)
                let stamp = defaults.string(forKey: stampKey)
                if !force, let stamp, stamp.hasPrefix(fingerprint + "|"),
                   let sent = Double(stamp.split(separator: "|").last ?? ""),
                   !WallClock.isDue(sent, now: now, interval: 12 * 3600) {
                    continue
                }
                guard let info = try? PeerDriveInfo(email: email, displayName: name),
                      let payload = try? info.encode(),
                      let channel = try? PeerChannel(local: key, peer: peer),
                      let box = try? channel.sealBytes(payload) else { continue }
                do {
                    try await postSilent(route: channel.destination, box: box)
                    defaults.set("\(fingerprint)|\(Int64(now))", forKey: stampKey)
                } catch {
                    log.error("Drive identity announcement deferred")
                }
            }
        }
    }

    func revokeRouteIfUnused(for peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        guard !deliveryPeers(key).contains(peer),
              let channel = try? PeerChannel(local: key, peer: peer) else { return }
        if let token { defaults.removeObject(forKey: stamp(token, channel)) }
        Task {
            try? await post(["action": "revoke", "route": channel.incoming, "owner": channel.owner])
        }
    }

    private func removeRetiredContact(_ peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        discardGroups(with: peer, key: key)
        defaults.removeObject(forKey: "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
        defaults.removeObject(forKey: scope(key) + peer.pushBase64)
        defaults.removeObject(forKey: driveEmailKey(owner: key.publicKey.rawRepresentation, peer: peer))
        defaults.removeObject(forKey: driveAnnouncedKey(owner: key.publicKey.rawRepresentation, peer: peer))
        if var lists = defaults.dictionary(forKey: scope(key) + "lists") as? [String: [Data]] {
            for name in lists.keys { lists[name] = lists[name]?.filter { $0 != peer } }
            defaults.set(lists, forKey: scope(key) + "lists")
        }
        if let channel = try? PeerChannel(local: key, peer: peer) { retireMediaRoute(channel) }
    }

    /// Moves a route's pending Drive metadata and replay history to its successor (#85 C0121/C0129).
    @discardableResult
    func migrateMediaRoute(from old: PeerChannel, to new: PeerChannel) -> Task<Void, Never> {
        enqueueMediaMaintenance { push in
            push.migrateMediaSeen(from: old.incoming, to: new.incoming)
            if push === PeerPush.shared {
                PhoneMedia.shared.migrateRoute(from: old.incoming, to: new.incoming)
            }
        }
    }

    /// Deletes a retired route's pending Drive items and replay history (#85 C0129).
    @discardableResult
    func retireMediaRoute(_ channel: PeerChannel) -> Task<Void, Never> {
        enqueueMediaMaintenance { push in
            push.defaults.removeObject(forKey: "media.seen." + channel.incoming)
            push.defaults.removeObject(forKey: "media.seen.updated." + channel.incoming)
            if push === PeerPush.shared {
                PhoneMedia.shared.retireRoute(channel.incoming)
            }
        }
    }

    private func enqueueMediaMaintenance(_ work: @escaping @MainActor (PeerPush) async -> Void) -> Task<Void, Never> {
        let previous = mediaMaintenance
        let task = Task { @MainActor in
            await previous?.value
            await work(self)
            PhoneMedia.shared.refresh()
        }
        mediaMaintenance = task
        return task
    }

    static let pendingRevokePrefix = "peer.revoke.pending."

    /// Revokes a server registration after its local state is gone. A failure keeps the route and owner
    /// credential in the protected credential store and `refresh()` retries it until the server TTL (#85 C0133).
    func revokeRoute(_ route: String, owner: String) async {
        let slot = Self.pendingRevokePrefix + route
        do {
            try await post(["action": "revoke", "route": route, "owner": owner])
            removeCredential(for: slot)
        } catch {
            let previous = storedCredential(for: slot)
            let first = previous?.count == 2 && previous?[0] == owner ? previous?[1] : nil
            try? saveCredential([owner, first ?? String(Int64(Date().timeIntervalSince1970))], for: slot)
        }
    }

    func retryPendingRevocations() async {
        let live = Set(activeIdentities().flatMap { key in
            deliveryPeers(key).compactMap { try? PeerChannel(local: key, peer: $0).incoming }
        })
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix(Self.pendingRevokePrefix) {
            let route = String(slot.dropFirst(Self.pendingRevokePrefix.count))
            // A route that is wanted again (re-paired) must never be revoked by a stale retry.
            guard let stored = storedCredential(for: slot), stored.count == 2, !live.contains(route) else {
                removeCredential(for: slot)
                continue
            }
            do {
                try await post(["action": "revoke", "route": route, "owner": stored[0]])
                removeCredential(for: slot)
            } catch is CancellationError {
                return
            } catch {
                continue
            }
        }
    }

    /// Revokes any remaining legacy-key routes once the grace window ends.
    func revokeLegacyRoutes() async {
        guard let store = IdentityKeyStore.current(defaults: defaults),
              let legacy = try? store.readKey(Constant.legacyPrivateEncryptionKey) as Curve25519.KeyAgreement.PrivateKey? else { return }
        saveDepartures([], key: legacy)
        for peer in deliveryPeers(legacy) {
            if let channel = try? PeerChannel(local: legacy, peer: peer) {
                if let token { defaults.removeObject(forKey: stamp(token, channel)) }
                await revokeRoute(channel.incoming, owner: channel.owner)
            }
            removeRetiredContact(peer, key: legacy)
        }
        let prefix = "peer.invite." + legacy.publicKey.rawRepresentation.pushBase64 + "."
        for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            if let stored = storedCredential(for: slot), stored.count >= 2 {
                let route = String(slot.dropFirst(prefix.count))
                await revokeRoute(route, owner: stored[1])
            }
            removeCredential(for: slot)
        }
    }

    /// Stops live media sessions, revokes old routes and removes all pairings tied to the retired keys.
    /// Cleanup is scoped to those identities: another account's identity keeps its contacts, queued
    /// media and replay history (#85 C0122).
    func revokeAllForKeyReset(using identities: [Curve25519.KeyAgreement.PrivateKey]? = nil) async {
        PhoneMedia.shared.stop()
        registration?.cancel()
        registration = nil
        departureRetry?.cancel()
        for key in identities ?? activeIdentities() {
            saveDepartures([], key: key)
            let ownerPub = key.publicKey.rawRepresentation
            // Capture rows before contact retirement discards them, so every cached profile is removed.
            let retiredRows = rows(key)
            var retiredPeers = Set(retiredRows.map(\.peer)).union(peers(key))
            for peer in deliveryPeers(key) {
                retiredPeers.insert(peer)
                guard let channel = try? PeerChannel(local: key, peer: peer) else { continue }
                if let token { defaults.removeObject(forKey: stamp(token, channel)) }
                await revokeRoute(channel.incoming, owner: channel.owner)
                removeRetiredContact(peer, key: key)
            }
            for peer in retiredPeers {
                defaults.removeObject(forKey: "peer.rotate.sent." + peer.pushBase64)
                guard let channel = try? PeerChannel(local: key, peer: peer) else { continue }
                retireMediaRoute(channel)
                if let token { defaults.removeObject(forKey: stamp(token, channel)) }
                defaults.removeObject(forKey: "peer.received." + Data(SHA256.hash(data: Data(channel.incoming.utf8))).pushBase64)
            }
            let invitePrefix = "peer.invite." + ownerPub.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(invitePrefix) {
                if let stored = storedCredential(for: slot), stored.count >= 2 {
                    let route = String(slot.dropFirst(invitePrefix.count))
                    await revokeRoute(route, owner: stored[1])
                }
                removeCredential(for: slot)
            }
            for row in retiredRows {
                profiles.remove(row, local: ownerPub)
            }
            let prefixes = [
                scope(key),
                "pairedPhones." + ownerPub.base64EncodedString() + ".",
                invitePrefix,
                "peer.rotate.ack." + ownerPub.pushBase64 + ".",
            ]
            for slot in defaults.dictionaryRepresentation().keys where prefixes.contains(where: { slot.hasPrefix($0) }) {
                defaults.removeObject(forKey: slot)
            }
            defaults.removeObject(forKey: "peer.groups." + ownerPub.pushBase64)
        }
        await mediaMaintenance?.value
        groupChanges.send()
    }

    func resetForAccountChange() {
        registration?.cancel()
        registration = nil
        rateLimitRetry?.cancel()
        rateLimitRetry = nil
        PhoneMedia.shared.stop()
        retireAccountRoutes()
        groupChanges.send()
    }

    /// Identity keys are account-scoped, so once the account changes or signs out nothing would ever revoke
    /// its peer and link routes, and paired phones' alerts would keep reaching this device's token. Local
    /// pairings, links and pending handoffs stay for when the same account returns: `refresh()` waits for
    /// this retirement and re-registers because the registration stamps are cleared here.
    private func retireAccountRoutes() {
        var routes = [(route: String, owner: String)]()
        for key in activeIdentities() {
            for peer in deliveryPeers(key) {
                guard let channel = try? PeerChannel(local: key, peer: peer) else { continue }
                routes.append((channel.incoming, channel.owner))
            }
            let prefix = "peer.invite." + key.publicKey.rawRepresentation.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                guard let stored = storedCredential(for: slot), stored.count >= 2 else { continue }
                routes.append((String(slot.dropFirst(prefix.count)), stored[1]))
            }
        }
        guard !routes.isEmpty else { return }
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix("peer.registration.") {
            defaults.removeObject(forKey: slot)
        }
        let previous = accountRetirement
        accountRetirement = Task {
            await previous?.value
            for (route, owner) in routes {
                do { try await post(["action": "revoke", "route": route, "owner": owner]) }
                catch { log.error("Previous account route revocation failed. The registration will expire.") }
            }
        }
    }

    /// Migrates a remote peer's local pairing, label, lists, groups, and profile cache after verifying `FPK1`.
    func migrateRemotePeer(from oldPeer: Data, to newPeer: Data, under localKey: Curve25519.KeyAgreement.PrivateKey) {
        let localB64 = localKey.publicKey.rawRepresentation.base64EncodedString()
        let oldEntry = "pairedPhones." + localB64 + "." + oldPeer.base64EncodedString()
        let newEntry = "pairedPhones." + localB64 + "." + newPeer.base64EncodedString()
        if defaults.bool(forKey: oldEntry) {
            defaults.set(true, forKey: newEntry)
            defaults.removeObject(forKey: oldEntry)
        }
        let prefix = scope(localKey)
        if let label = defaults.string(forKey: prefix + oldPeer.pushBase64) {
            if defaults.string(forKey: prefix + newPeer.pushBase64) == nil {
                defaults.set(label, forKey: prefix + newPeer.pushBase64)
            }
            defaults.removeObject(forKey: prefix + oldPeer.pushBase64)
        }
        if let savedLists = defaults.dictionary(forKey: prefix + "lists") as? [String: [Data]] {
            let updated = savedLists.mapValues { list in
                var seen = Set<Data>()
                return list.map { $0 == oldPeer ? newPeer : $0 }.filter { seen.insert($0).inserted }
            }
            defaults.set(updated, forKey: prefix + "lists")
        }
        let localPub = localKey.publicKey.rawRepresentation
        let oldDriveKey = driveEmailKey(owner: localPub, peer: oldPeer)
        if let email = defaults.string(forKey: oldDriveKey) {
            defaults.set(email, forKey: driveEmailKey(owner: localPub, peer: newPeer))
            defaults.removeObject(forKey: oldDriveKey)
        }
        defaults.removeObject(forKey: driveAnnouncedKey(owner: localPub, peer: oldPeer))
        let existing = rows(localKey)
        let migrated = existing.map { row -> PhoneMembership in
            guard row.peer == oldPeer else { return row }
            let updated = PhoneMembership(
                group: row.group, title: row.title, peer: newPeer, owned: row.owned,
                generation: row.generation, state: row.state, viaLink: row.viaLink,
                firstSeen: row.firstSeen, lapsed: row.lapsed
            )
            profiles.migrate(row, local: localPub, to: updated, newLocal: localPub)
            return updated
        }
        var tileRenames: [String: String] = [:]
        for (old, new) in zip(existing, migrated) where old.cameraID != new.cameraID {
            tileRenames[old.cameraID] = new.cameraID
        }
        // Saved tile state moves before the rows do, so the regrouped camera reads it under the new id.
        if !tileRenames.isEmpty { cameraTileRenameHandlers.forEach { $0(tileRenames) } }
        // Deterministic history merge keeps the newest generation when the new peer already has a row.
        replaceRows(mergeMembershipHistory(migrated), key: localKey)
        let departures = pendingDepartures(localKey).map { departure in
            guard departure.row.peer == oldPeer else { return departure }
            let row = PhoneMembership(
                group: departure.row.group, title: departure.row.title, peer: newPeer, owned: departure.row.owned,
                generation: departure.row.generation, state: departure.row.state, viaLink: departure.row.viaLink,
                firstSeen: departure.row.firstSeen, lapsed: departure.row.lapsed
            )
            return PendingDeparture(row: row, signal: departure.signal)
        }
        saveDepartures(departures, key: localKey)
        if let oldChannel = try? PeerChannel(local: localKey, peer: oldPeer),
           let newChannel = try? PeerChannel(local: localKey, peer: newPeer) {
            migrateMediaRoute(from: oldChannel, to: newChannel)
        }
    }

    /// Migrates a peer from our archived `legacyKey` to our `currentKey` after verifying `FPK2`.
    func migrateLocalIdentity(for peer: Data,
                              from legacyKey: Curve25519.KeyAgreement.PrivateKey,
                              to currentKey: Curve25519.KeyAgreement.PrivateKey) {
        let legacyB64 = legacyKey.publicKey.rawRepresentation.base64EncodedString()
        let currentB64 = currentKey.publicKey.rawRepresentation.base64EncodedString()
        let oldEntry = "pairedPhones." + legacyB64 + "." + peer.base64EncodedString()
        let newEntry = "pairedPhones." + currentB64 + "." + peer.base64EncodedString()
        if defaults.bool(forKey: oldEntry) {
            defaults.set(true, forKey: newEntry)
            defaults.removeObject(forKey: oldEntry)
        }
        let oldPrefix = scope(legacyKey)
        let newPrefix = scope(currentKey)
        if let label = defaults.string(forKey: oldPrefix + peer.pushBase64) {
            if defaults.string(forKey: newPrefix + peer.pushBase64) == nil {
                defaults.set(label, forKey: newPrefix + peer.pushBase64)
            }
            defaults.removeObject(forKey: oldPrefix + peer.pushBase64)
        }
        if let oldLists = defaults.dictionary(forKey: oldPrefix + "lists") as? [String: [Data]] {
            var newLists = defaults.dictionary(forKey: newPrefix + "lists") as? [String: [Data]] ?? [:]
            var remainingOld = [String: [Data]]()
            for (name, members) in oldLists {
                if members.contains(peer) {
                    var target = newLists[name] ?? []
                    if !target.contains(peer) { target.append(peer) }
                    newLists[name] = target
                }
                let rest = members.filter { $0 != peer }
                if !rest.isEmpty { remainingOld[name] = rest }
            }
            defaults.set(newLists, forKey: newPrefix + "lists")
            defaults.set(remainingOld, forKey: oldPrefix + "lists")
        }
        let legacyPub = legacyKey.publicKey.rawRepresentation
        let currentPub = currentKey.publicKey.rawRepresentation
        let oldDriveKey = driveEmailKey(owner: legacyPub, peer: peer)
        if let email = defaults.string(forKey: oldDriveKey) {
            defaults.set(email, forKey: driveEmailKey(owner: currentPub, peer: peer))
            defaults.removeObject(forKey: oldDriveKey)
        }
        defaults.removeObject(forKey: driveAnnouncedKey(owner: legacyPub, peer: peer))
        let oldRows = rows(legacyKey)
        let moving = oldRows.filter { $0.peer == peer }
        let staying = oldRows.filter { $0.peer != peer }
        var targetRows = rows(currentKey)
        for row in moving {
            profiles.migrate(row, local: legacyPub, to: row, newLocal: currentPub)
            targetRows.append(row)
        }
        replaceRows(mergeMembershipHistory(targetRows), key: currentKey)
        replaceRows(staying, key: legacyKey)
        let oldDepartures = pendingDepartures(legacyKey)
        let movingDepartures = oldDepartures.filter { $0.row.peer == peer }
        saveDepartures(oldDepartures.filter { $0.row.peer != peer }, key: legacyKey)
        if !movingDepartures.isEmpty {
            var targetDepartures = pendingDepartures(currentKey)
            let existingIDs = Set(targetDepartures.map { $0.signal.id })
            targetDepartures.append(contentsOf: movingDepartures.filter { !existingIDs.contains($0.signal.id) })
            saveDepartures(targetDepartures, key: currentKey)
        }
        if let oldChannel = try? PeerChannel(local: legacyKey, peer: peer),
           let newChannel = try? PeerChannel(local: currentKey, peer: peer) {
            migrateMediaRoute(from: oldChannel, to: newChannel)
        }
        defaults.removeObject(forKey: "peer.rotate.sent." + peer.pushBase64)
    }


    // Phone labels and notification lists stay within the active user's local preferences.
    struct Contacts {
        var phones: [Data] = []
        var lists: [String: [Data]] = [:]
        var names: [Data: String] = [:]
    }

    private func scope(_ key: Curve25519.KeyAgreement.PrivateKey) -> String {
        "peerPush." + key.publicKey.rawRepresentation.pushBase64 + "."
    }

    func customLabel(_ peer: Data) -> String? {
        guard let key = localKey(for: peer) else { return nil }
        return ProfileName.usable(defaults.string(forKey: scope(key) + peer.pushBase64))
    }

    func contacts() -> Contacts {
        let keys = activeIdentities()
        guard !keys.isEmpty else { return Contacts() }
        var seen = Set<Data>()
        var phones = [Data]()
        var lists = [String: [Data]]()
        var names = [Data: String]()
        for key in keys {
            let prefix = scope(key)
            let keyPeers = peers(key)
            for peer in keyPeers where seen.insert(peer).inserted {
                phones.append(peer)
                let suffix = SHA256.hash(data: peer).prefix(4).map { String(format: "%02X", $0) }.joined()
                names[peer] = defaults.string(forKey: prefix + peer.pushBase64) ?? "Phone \(suffix)"
            }
            let saved = defaults.dictionary(forKey: prefix + "lists") as? [String: [Data]] ?? [:]
            for (name, members) in saved {
                let valid = members.filter(keyPeers.contains)
                if !valid.isEmpty {
                    var merged = lists[name] ?? []
                    for peer in valid where !merged.contains(peer) { merged.append(peer) }
                    lists[name] = merged
                }
            }
        }
        phones.sort { $0.lexicographicallyPrecedes($1) }
        return Contacts(phones: phones, lists: lists, names: names)
    }

    func saveList(_ name: String, selection: Set<Data>) {
        guard identity() != nil else { return }
        let selected = contacts().phones.filter(selection.contains)
        for key in activeIdentities() {
            var lists = defaults.dictionary(forKey: scope(key) + "lists") as? [String: [Data]] ?? [:]
            let available = Set(peers(key))
            let members = selected.filter(available.contains)
            lists[name] = members.isEmpty ? nil : members
            defaults.set(lists, forKey: scope(key) + "lists")
        }
        groupChanges.send()
    }

    func rename(_ peer: Data, to name: String) {
        guard let key = localKey(for: peer), peers(key).contains(peer) else { return }
        defaults.set(name, forKey: scope(key) + peer.pushBase64)
        groupChanges.send()
    }

    @discardableResult
    func unpair(_ peer: Data) -> Task<Void, Never>? {
        guard let key = localKey(for: peer), peers(key).contains(peer) else { return nil }
        registration?.cancel()
        departureRetry?.cancel()
        discardGroups(with: peer, key: key)
        saveDepartures(pendingDepartures(key).filter { $0.row.peer != peer }, key: key)
        defaults.removeObject(forKey: "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
        defaults.removeObject(forKey: scope(key) + peer.pushBase64)
        defaults.removeObject(forKey: driveEmailKey(owner: key.publicKey.rawRepresentation, peer: peer))
        defaults.removeObject(forKey: driveAnnouncedKey(owner: key.publicKey.rawRepresentation, peer: peer))
        let available = Set(peers(key))
        var lists = defaults.dictionary(forKey: scope(key) + "lists") as? [String: [Data]] ?? [:]
        for (name, members) in lists {
            let valid = members.filter { $0 != peer && available.contains($0) }
            lists[name] = valid.isEmpty ? nil : valid
        }
        defaults.set(lists, forKey: scope(key) + "lists")
        groupChanges.send()
        guard let channel = try? PeerChannel(local: key, peer: peer) else { return nil }
        let retired = retireMediaRoute(channel)
        if let token { defaults.removeObject(forKey: stamp(token, channel)) }
        return Task {
            await retired.value
            await self.revokeRoute(channel.incoming, owner: channel.owner)
        }
    }

    private func stamp(_ token: String, _ channel: PeerChannel) -> String {
        stamp(token, route: channel.incoming)
    }

    private func stamp(_ token: String, route: String) -> String {
        "peer.registration." + Data(SHA256.hash(data: Data((token + route).utf8))).pushBase64
    }

    /// Resumes a registration pass that peerPush paced with HTTP 429. Unregistered routes keep no stamp,
    /// so the next pass continues exactly where this one stopped instead of dropping the remainder.
    private func pauseForRateLimit() {
        guard rateLimitRetry == nil else { return }
        log.error("Peer push registration paused by rate limit")
        let pause = rateLimitPause
        rateLimitRetry = Task {
            try? await Task.sleep(for: pause)
            guard !Task.isCancelled else { return }
            rateLimitRetry = nil
            refresh()
        }
    }

    /// `wanted` is checked again after the register round trip: a route whose identity or pairing went away
    /// meanwhile is revoked with its own owner credential and never stamped, matching Android's registerRoute.
    private func registerChannel(_ channel: PeerChannel, token: String,
                                 wanted: () -> Bool = { true }) async throws {
        let keyStamp = stamp(token, channel)
        guard WallClock.isDue(defaults.double(forKey: keyStamp), now: Date().timeIntervalSince1970, interval: 86400) else { return }
        try await post(["action": "register", "token": token, "route": channel.incoming, "owner": channel.owner])
        if defaults.object(forKey: Self.pendingRevokePrefix + channel.incoming) != nil {
            removeCredential(for: Self.pendingRevokePrefix + channel.incoming)
        }
        guard wanted() else {
            defaults.removeObject(forKey: keyStamp)
            await revokeRoute(channel.incoming, owner: channel.owner)
            return
        }
        defaults.set(Date().timeIntervalSince1970, forKey: keyStamp)
        log.info("Peer push route registered")
    }

    private func savePendingHandoff(_ key: Curve25519.KeyAgreement.PrivateKey, oldPeer: Data, newPeer: Data, id: UUID) {
        let slot = "peer.rotate.ack." + key.publicKey.rawRepresentation.pushBase64 + "." + oldPeer.pushBase64
        // The first-attempt time bounds retries to the replay window (#85 C0137).
        defaults.set([newPeer.pushBase64, id.uuidString, String(Int64(Date().timeIntervalSince1970))], forKey: slot)
    }

    /// Matches Android's ACK_RETRY_WINDOW_MS.
    static let ackRetryWindowSeconds: Int64 = 172_800

    /// Returns `false` when peerPush paced the pass with HTTP 429 and remaining work must wait.
    @discardableResult
    func completePendingHandoffs(token: String, now: Int64 = Int64(Date().timeIntervalSince1970)) async -> Bool {
        for key in activeIdentities() {
            let prefix = "peer.rotate.ack." + key.publicKey.rawRepresentation.pushBase64 + "."
            for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                guard let parts = value as? [String], parts.count == 2 || parts.count == 3,
                      let oldPeer = Data(pushBase64: String(slot.dropFirst(prefix.count))),
                      let newPeer = Data(pushBase64: parts[0]), let id = UUID(uuidString: parts[1]) else { continue }
                let firstAttempt = parts.count == 3 ? Int64(parts[2]) ?? now : now
                if parts.count == 2 { defaults.set(parts + [String(now)], forKey: slot) }
                do {
                    let oldChannel = try PeerChannel(local: key, peer: oldPeer)
                    if now - firstAttempt > Self.ackRetryWindowSeconds {
                        // An unreachable new route must not be registered and posted to forever.
                        defaults.removeObject(forKey: slot)
                        await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
                        continue
                    }
                    if !deliveryPeers(key).contains(newPeer) {
                        try await post(["action": "revoke", "route": oldChannel.incoming, "owner": oldChannel.owner])
                        defaults.removeObject(forKey: slot)
                        continue
                    }
                    let nextChannel = try PeerChannel(local: key, peer: newPeer)
                    try await PeerHandoff.run(
                        registerRoute: { try await self.registerChannel(nextChannel, token: token) },
                        sendAcknowledgement: {
                            let box = try nextChannel.sealBytes(PeerKeyRotate.encodeAck(oldPublicKey: oldPeer, id: id))
                            try await self.postSilent(route: nextChannel.destination, box: box)
                        },
                        revokeOldRoute: {
                            try await self.post(["action": "revoke", "route": oldChannel.incoming, "owner": oldChannel.owner])
                        }
                    )
                    defaults.removeObject(forKey: slot)
                    defaults.removeObject(forKey: stamp(token, oldChannel))
                } catch is CancellationError {
                    return true
                } catch PushError.rejected(429) {
                    return false
                } catch {
                    log.error("Peer key rotation acknowledgement deferred")
                }
            }
        }
        return true
    }

    func pruneRouteMetadata(now: Int64 = Int64(Date().timeIntervalSince1970)) {
        for (slot, value) in defaults.dictionaryRepresentation() {
            if slot.hasPrefix("peer.received."), let history = value as? [String: Int64] {
                let active = Self.activeReplayHistory(history, now: now)
                if active.isEmpty { defaults.removeObject(forKey: slot) }
                else if active != history { defaults.set(active, forKey: slot) }
            } else if slot.hasPrefix("media.seen.updated."), let updated = value as? NSNumber,
                      updated.int64Value < (now - Self.replayRetentionSeconds) * 1000 {
                // Legacy whole-route stamp. Per-ID dictionaries are pruned by their own timestamps below,
                // so only an unmigrated legacy list is dropped together with its stale stamp.
                let route = String(slot.dropFirst("media.seen.updated.".count))
                defaults.removeObject(forKey: slot)
                if defaults.stringArray(forKey: "media.seen." + route) != nil {
                    defaults.removeObject(forKey: "media.seen." + route)
                }
            } else if slot.hasPrefix("media.seen."), !slot.hasPrefix("media.seen.updated."),
                      let history = value as? [String: Int64] {
                let active = Self.activeReplayHistory(history, now: now)
                if active.isEmpty { defaults.removeObject(forKey: slot) }
                else if active != history { defaults.set(active, forKey: slot) }
            } else if slot.hasPrefix("peer.registration."), let stamp = value as? NSNumber,
                      stamp.doubleValue < Double(now - 31 * 86_400) {
                defaults.removeObject(forKey: slot)
            } else if slot.hasPrefix("peer.rotate.sent."), let stamp = value as? NSNumber,
                      stamp.doubleValue < Double(now) - CKContainer.legacyKeyMaxGraceSeconds {
                defaults.removeObject(forKey: slot)
            } else if slot.hasPrefix("peer.rotate.ack."), let parts = value as? [String] {
                // completePendingHandoffs revokes at the window; this backstops inactive identities.
                if parts.count == 2 {
                    defaults.set(parts + [String(now)], forKey: slot)
                } else if parts.count != 3 || (Int64(parts[2]) ?? 0) < now - 2 * Self.ackRetryWindowSeconds {
                    defaults.removeObject(forKey: slot)
                }
            } else if slot.hasPrefix(Self.pendingRevokePrefix) {
                let stored = storedCredential(for: slot)
                if stored?.count != 2 || (Int64(stored?[1] ?? "") ?? 0) < now - 31 * 86_400 {
                    removeCredential(for: slot)
                }
            } else if slot.hasPrefix("peer.invite."), !slot.hasPrefix("peer.invite.generation."),
                      let stored = storedCredential(for: slot), stored.count >= 2 {
                let nowMS = now * 1000
                if (try? PhoneGroupLink(stored[0], now: nowMS, ownerMinted: true)) == nil {
                    let route = String(slot.split(separator: ".").last ?? "")
                    removeCredential(for: slot)
                    Task { try? await self.post(["action": "revoke", "route": route, "owner": stored[1]]) }
                }
            }
        }
    }

    func refresh() {
        pruneRouteMetadata()
        clampMembershipClock()
        PhoneMedia.shared.refresh()
        departureRetry?.cancel()
        departureRetry = Task { await retryDepartures() }
        registration?.cancel()
        guard let token, let current = identity() else { return }
        let legacy = legacyIdentity()
        let retirement = accountRetirement
        // The identity that owns a route is still active and the peer is still paired under `pairedUnder`.
        // A `nil` peer checks only the identities (phone links). A token change alone is not a reason to
        // revoke: the next pass re-registers the same route with the new token, and a revoke could race it.
        func stillWanted(_ key: Curve25519.KeyAgreement.PrivateKey, _ peer: Data?,
                         pairedUnder owner: Curve25519.KeyAgreement.PrivateKey) -> Bool {
            let active = activeIdentities().map(\.publicKey.rawRepresentation)
            guard active.first == current.publicKey.rawRepresentation,
                  active.contains(key.publicKey.rawRepresentation), active.contains(owner.publicKey.rawRepresentation) else {
                return false
            }
            return peer.map { deliveryPeers(owner).contains($0) } ?? true
        }
        registration = Task {
            await retirement?.value
            await retryPendingRevocations()
            // 1. Register routes for all peers under the active key.
            for peer in deliveryPeers(current) {
                guard !Task.isCancelled, self.token == token, identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
                do {
                    try await registerChannel(try PeerChannel(local: current, peer: peer), token: token) {
                        stillWanted(current, peer, pairedUnder: current)
                    }
                } catch is CancellationError { return }
                catch PushError.rejected(429) { return pauseForRateLimit() }
                catch { log.error("Peer push registration deferred") }
            }
            await self.announceDriveInfoToPeers()

            // 2. Gracefully keep legacy-key peers reachable while proposing in-band FPK1 rotation.
            if let legacy {
                for peer in deliveryPeers(legacy) {
                    guard !Task.isCancelled, self.token == token, identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
                    do {
                        let oldChannel = try PeerChannel(local: legacy, peer: peer)
                        let nextChannel = try PeerChannel(local: current, peer: peer)
                        try await registerChannel(oldChannel, token: token) {
                            stillWanted(legacy, peer, pairedUnder: legacy)
                        }
                        // Pre-register the incoming v2 route so the peer's FPK2 ack lands immediately.
                        try await registerChannel(nextChannel, token: token) {
                            stillWanted(current, peer, pairedUnder: legacy)
                        }
                        let sentKey = "peer.rotate.sent." + peer.pushBase64
                        let now = Date().timeIntervalSince1970
                        if WallClock.isDue(defaults.double(forKey: sentKey), now: now, interval: 21_600) {
                            let packet = try PeerKeyRotate.create(oldKey: legacy, newKey: current, peer: peer)
                            let box = try oldChannel.sealBytes(packet)
                            try await postSilent(route: oldChannel.destination, box: box)
                            defaults.set(now, forKey: sentKey)
                        }
                    } catch is CancellationError { return }
                    catch PushError.rejected(429) { return pauseForRateLimit() }
                    catch { log.error("Peer key rotation probe deferred") }
                }
            }
            guard !Task.isCancelled, self.token == token,
                  identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
            guard await completePendingHandoffs(token: token) else { return pauseForRateLimit() }

            // 3. Keep unexpired phone links reachable, including after an account-change retirement.
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            for key in [current] + (legacy.map { [$0] } ?? []) {
                let prefix = "peer.invite." + key.publicKey.rawRepresentation.pushBase64 + "."
                for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                    guard !Task.isCancelled, self.token == token,
                          identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
                    // Stored links were minted here, so a wall-clock rollback must not skip them (#85 C0136).
                    guard let stored = storedCredential(for: slot), stored.count >= 2,
                          let link = try? PhoneGroupLink(stored[0], now: now, ownerMinted: true) else { continue }
                    let keyStamp = stamp(token, route: link.route)
                    guard WallClock.isDue(defaults.double(forKey: keyStamp), now: Date().timeIntervalSince1970, interval: 86400) else {
                        continue
                    }
                    do {
                        try await post(["action": "register", "token": token, "route": link.route, "owner": stored[1]])
                        guard stillWanted(key, nil, pairedUnder: key), storedCredential(for: slot)?.first == stored[0] else {
                            await revokeRoute(link.route, owner: stored[1])
                            continue
                        }
                        defaults.set(Date().timeIntervalSince1970, forKey: keyStamp)
                    } catch is CancellationError { return }
                    catch PushError.rejected(429) { return pauseForRateLimit() }
                    catch { log.error("Invite push registration deferred") }
                }
            }
        }
    }

    func send(_ notice: PeerNotice, to peer: Data) async throws {
        guard let key = localKey(for: peer), peers(key).contains(peer) else { throw PushError.unavailable }
        let channel = try PeerChannel(local: key, peer: peer)
        try await post(["action": "notify", "route": channel.destination, "box": try channel.seal(notice)])
    }

    // iOS can defer background callbacks. When the user opens the app, process
    // delivered group alerts too. All paths share the authenticated replay check.
    func checkDeliveredGroups() async {
        guard identity() != nil else { return }
        await retryLinkRequests()
        let center = UNUserNotificationCenter.current()
        for notification in await center.deliveredNotifications() {
            let payload = notification.request.content.userInfo
            guard notification.request.trigger is UNPushNotificationTrigger,
                  payload["type"] as? String == "peer_sync_v1" else { continue }
            _ = await receive(payload, systemAlert: true, deliveredIdentifier: notification.request.identifier)
        }
    }

    func receiveAlert(route: String, box: String) async -> Bool {
        await receive(["route": route, "box": box], systemAlert: true) == .newData
    }

    func receive(
        _ data: [AnyHashable: Any],
        systemAlert: Bool = false,
        deliveredIdentifier: String? = nil
    ) async -> UIBackgroundFetchResult {
        guard let route = data["route"] as? String, let box = data["box"] as? String, let current = identity() else { return .noData }
        let legacy = legacyIdentity()
        for key in activeIdentities() {
            if let result = await redeemLink(route: route, box: box, key: key) { return result }
        }
        let now = Int(Date().timeIntervalSince1970)

        // Check incoming FPK2 acks on (currentKey, legacyPeers) first so rotating peers finish migrating.
        if let legacy {
            for peer in deliveryPeers(legacy) {
                guard let channel = try? PeerChannel(local: current, peer: peer), route == channel.incoming,
                      let bytes = try? channel.decrypt(box),
                      bytes.prefix(4) == PeerKeyRotate.ackMagic,
                      let ackID = try? PeerKeyRotate.decodeAck(bytes, expectedOldPublicKey: legacy.publicKey.rawRepresentation, now: Int64(now))
                else { continue }
                let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                guard recordReplayID(ackID.uuidString, historyKey: history, now: Int64(now)) else { return .noData }
                migrateLocalIdentity(for: peer, from: legacy, to: current)
                if let oldChannel = try? PeerChannel(local: legacy, peer: peer) {
                    if let token { defaults.removeObject(forKey: stamp(token, oldChannel)) }
                    Task { try? await self.post(["action": "revoke", "route": oldChannel.incoming, "owner": oldChannel.owner]) }
                }
                log.info("Completed graceful peer key rotation")
                return .newData
            }
        }

        for key in activeIdentities() {
            for peer in deliveryPeers(key) {
                guard let channel = try? PeerChannel(local: key, peer: peer), route == channel.incoming,
                      let bytes = try? channel.decrypt(box) else { continue }

                // Handle incoming FPK1 peer key rotation proposal seamlessly.
                if bytes.prefix(4) == PeerKeyRotate.magic {
                    guard let rotate = try? PeerKeyRotate.decodeAndVerify(bytes, localKey: key, oldPeerPublicKey: peer, now: Int64(now)) else {
                        return .noData
                    }
                    let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                    guard recordReplayID(rotate.id.uuidString, historyKey: history, now: Int64(now)) else { return .noData }
                    migrateRemotePeer(from: peer, to: rotate.newPublicKey, under: key)
                    if (try? PeerChannel(local: key, peer: rotate.newPublicKey)) != nil {
                        savePendingHandoff(key, oldPeer: peer, newPeer: rotate.newPublicKey, id: rotate.id)
                        if let fcmToken = self.token {
                            Task { await self.completePendingHandoffs(token: fcmToken) }
                        }
                    }
                    log.info("Migrated paired peer to rotated key")
                    return .newData
                }

                // Handle Drive peer protocol packets (`FPD0`, `FPD1`, `FPD2`, `FPD3`).
                if bytes.prefix(4) == PeerDriveInfo.magic {
                    guard let info = try? PeerDriveInfo.decode(bytes, now: Int64(now)) else { return .noData }
                    let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                    guard recordReplayID("driveinfo:" + info.id.uuidString, historyKey: history, now: Int64(now)) else { return .noData }
                    let hadEmail = driveEmail(for: peer) != nil
                    rememberDriveEmail(info.email, for: peer, under: key)
                    if !info.displayName.isEmpty {
                        for row in memberships() where row.peer == peer && row.state == .member {
                            remember(PhoneProfile(name: info.displayName, sent: Int64(now) * 1000), for: row, local: key.publicKey.rawRepresentation)
                        }
                    }
                    if shouldReplyDriveInfo(
                        owner: key.publicKey.rawRepresentation,
                        peer: peer,
                        now: TimeInterval(now),
                        hadEmail: hadEmail
                    ) {
                        Task { await self.announceDriveInfoToPeers(force: true, onlyPeer: peer) }
                    }
                    PhoneMedia.shared.refresh()
                    log.info("Received authenticated peer Drive info")
                    return .newData
                }

                if bytes.prefix(4) == PeerDriveMedia.magic {
                    guard let pointer = try? PeerDriveMedia.decode(bytes, now: Int64(now) * 1000) else { return .noData }
                    if let deliveredIdentifier, UIApplication.shared.applicationState == .active {
                        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [deliveredIdentifier])
                    }
                    let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                    guard recordReplayID(pointer.id.uuidString, historyKey: history, now: Int64(now)) else { return .noData }
                    return await PhoneMedia.shared.handleIncomingMediaPointer(
                        pointer,
                        peer: peer,
                        route: route,
                        systemAlert: systemAlert,
                        replacingRemoteBox: box
                    )
                }

                if bytes.prefix(4) == PeerDriveAck.magic {
                    guard let ack = try? PeerDriveAck.decode(bytes, now: Int64(now) * 1000) else { return .noData }
                    let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                    guard recordReplayID("ack:\(ack.kind.rawValue):\(ack.id.uuidString)", historyKey: history, now: Int64(now)) else { return .noData }
                    return await PhoneMedia.shared.handleAck(ack, peer: peer)
                }

                if bytes.prefix(4) == PeerDriveSnapshot.magic {
                    guard let snapshot = try? PeerDriveSnapshot.decode(bytes, now: Int64(now) * 1000) else { return .noData }
                    let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                    guard recordReplayID("snap:" + snapshot.id.uuidString, historyKey: history, now: Int64(now)) else { return .noData }
                    return await PhoneMedia.shared.handleIncomingSnapshot(snapshot, peer: peer)
                }

                let signal: GroupSignal?
                let id: String
                if bytes.prefix(4) == Data("FPG1".utf8) {
                    guard let decoded = try? GroupSignal.decode(bytes, now: Int64(now)) else { return .noData }
                    guard decoded.action != .invite || peers(key).contains(peer) else { return .noData }
                    signal = decoded
                    id = decoded.id.uuidString
                } else {
                    guard peers(key).contains(peer), let notice = try? channel.parseTap(bytes, now: now) else { return .noData }
                    signal = nil
                    id = notice.id.uuidString
                }
                let isTapSignal = signal == nil || signal?.action == .sendTap || signal?.action == .groupTap
                let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                func reconcileRemoteCard() {
                    guard let deliveredIdentifier, applicationState() == .active else { return }
                    removeDelivered([deliveredIdentifier])
                }
                let effect: GroupEffect?
                if let signal {
                    let isPaired = peers(key).contains(peer)
                    // An authenticated signal that changes nothing (a replay, or one for a group that is
                    // already closed) still leaves its remote card behind unless it is removed here too.
                    guard let update = applyGroup(signal, peer: peer, key: key, allowPreemptiveRemove: isPaired) else {
                        reconcileRemoteCard()
                        return .noData
                    }
                    reconcileRemoteCard()
                    guard recordReplayID(id, historyKey: history, now: Int64(now)) else { return .noData }
                    effect = update
                } else {
                    reconcileRemoteCard()
                    guard recordReplayID(id, historyKey: history, now: Int64(now)) else { return .noData }
                    effect = nil
                }
                if let effect { await sendReplies(effect, key: key) }

                let isBackground = applicationState() == .background
                let label = contacts().names[peer] ?? "A paired phone"

                if let signal, signal.action.isMedia {
                    // Legacy media hint from older app version; Drive-backed clients use FPD1 pointers.
                    PhoneMedia.shared.refresh()
                    return .noData
                }

                if isTapSignal {
                    let title = effect?.entry.title.isEmpty == false ? effect!.entry.title : "Flashpaper"
                    let body: String
                    if let effect {
                        guard let text = effect.notificationBody(peerLabel: label) else { return .newData }
                        body = text
                    } else {
                        body = label + " sent you a tap."
                    }
                    if isBackground {
                        InboxNotificationReconciler.shared.recordEphemeralPeerTap(id)
                        await InboxNotificationReconciler.shared.postPeerNotification(
                            id: id,
                            title: title,
                            body: body,
                            threadIdentifier: effect?.entry.group.uuidString,
                            isMedia: false,
                            replacingRemoteRoute: systemAlert ? route : nil,
                            replacingRemoteBox: systemAlert ? box : nil,
                            unreadInboxCount: currentUnreadInboxCount(),
                            silent: systemAlert
                        )
                    }
                    log.info("Received authenticated peer push")
                    return .newData
                }

                // Non-media group membership updates (invite, join, confirm).
                guard !systemAlert, isBackground, let effect,
                      let body = effect.notificationBody(peerLabel: label) else { return .newData }
                let content = UNMutableNotificationContent()
                content.title = effect.entry.title.isEmpty ? "Flashpaper" : effect.entry.title
                content.body = body
                content.threadIdentifier = effect.entry.group.uuidString
                content.sound = .default
                try? await UNUserNotificationCenter.current().add(.init(identifier: id, content: content, trigger: nil))
                log.info("Received authenticated peer group update")
                return .newData
            }
        }
        return .noData
    }

    func currentUnreadInboxURLs() -> [URL] {
        if case let .completedFetching(urls) = Current.inboxURLsSubject.value {
            return urls ?? []
        }
        return (try? FileManager.default.contentsOfDirectory(
            at: URL.inboxURL,
            includingPropertiesForKeys: [.isRegularFileKey],
            options: [.skipsHiddenFiles]
        ).filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) ?? true }) ?? []
    }

    private func currentUnreadInboxCount() -> Int {
        currentUnreadInboxURLs().count
    }

    /// Frames are accepted from one day in the past up to the allowed clock skew in the future, so
    /// replay evidence must outlive that whole acceptance window. There is no count-based eviction.
    nonisolated static let replayRetentionSeconds: Int64 = 86_400 + phoneClockSkewSeconds

    /// Stamps written while the clock ran ahead are pulled back to `now`, so evidence recorded
    /// before a clock correction expires one retention period later instead of living until
    /// real time catches up.
    nonisolated static func activeReplayHistory(_ stored: [String: Int64], now: Int64) -> [String: Int64] {
        let cutoff = now - replayRetentionSeconds
        return stored.compactMapValues { stamp in
            let clamped = min(stamp, now)
            return clamped >= cutoff ? clamped : nil
        }
    }

    private func replayHistory(_ historyKey: String, now: Int64) -> [String: Int64] {
        if let stored = defaults.dictionary(forKey: historyKey) as? [String: Int64] {
            let active = Self.activeReplayHistory(stored, now: now)
            if active != stored { defaults.set(active, forKey: historyKey) }
            return active
        }
        let legacy = defaults.stringArray(forKey: historyKey) ?? []
        let migrated = legacy.reduce(into: [String: Int64]()) { $0[$1] = now }
        if !legacy.isEmpty { defaults.set(migrated, forKey: historyKey) }
        return migrated
    }

    func hasSeenMedia(_ id: String, route: String, now: Int64 = Int64(Date().timeIntervalSince1970)) -> Bool {
        replayHistory("media.seen." + route, now: now)[id] != nil
    }

    func markMediaSeen(_ id: String, route: String, now: Int64 = Int64(Date().timeIntervalSince1970)) {
        _ = recordReplayID(id, historyKey: "media.seen." + route, now: now)
    }

    /// Moves replay evidence to a migrated channel, keeping the newest receive time for each ID.
    func migrateMediaSeen(from oldRoute: String, to newRoute: String,
                          now: Int64 = Int64(Date().timeIntervalSince1970)) {
        guard oldRoute != newRoute else { return }
        let merged = replayHistory("media.seen." + oldRoute, now: now)
            .merging(replayHistory("media.seen." + newRoute, now: now)) { max($0, $1) }
        if merged.isEmpty { defaults.removeObject(forKey: "media.seen." + newRoute) }
        else { defaults.set(merged, forKey: "media.seen." + newRoute) }
        defaults.removeObject(forKey: "media.seen." + oldRoute)
        defaults.removeObject(forKey: "media.seen.updated." + oldRoute)
        defaults.removeObject(forKey: "media.seen.updated." + newRoute)
    }

    private func recordReplayID(_ id: String, historyKey: String, now: Int64) -> Bool {
        var activeHistory = replayHistory(historyKey, now: now)
        guard activeHistory[id] == nil else { return false }
        activeHistory[id] = now
        defaults.set(activeHistory, forKey: historyKey)
        return true
    }
}
