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
        guard let object = try JSONSerialization.jsonObject(with: data, options: []) as? [String: Any],
              Set(object.keys) == ["v", "id", "sentAt", "kind"] else {
            throw PushError.invalid
        }
        let notice = try JSONDecoder().decode(PeerNotice.self, from: data)
        guard notice.v == 1, PeerPacketClock.isValidSeconds(Int64(notice.sentAt), now: Int64(now)) else {
            throw PushError.invalid
        }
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
        let data = data.startIndex == 0 ? data : Data(data)
        guard data.count == 76, data.prefix(4) == magic else { throw PushError.invalid }
        let sentAt = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int64.self)) }
        guard PeerPacketClock.isValidSeconds(sentAt, now: now) else { throw PushError.invalid }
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
        let data = data.startIndex == 0 ? data : Data(data)
        guard data.count == 60, data.prefix(4) == ackMagic else { throw PushError.invalid }
        let sentAt = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int64.self)) }
        guard PeerPacketClock.isValidSeconds(sentAt, now: now) else { throw PushError.invalid }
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
    var profiles = PhoneProfileCache()
    let groupChanges = PassthroughSubject<Void, Never>()
    let defaults: UserDefaults
    typealias Transport = @MainActor ([String: String]) async throws -> Void
    typealias IdentityProvider = @MainActor () -> Curve25519.KeyAgreement.PrivateKey?
    typealias ApplicationState = @MainActor () -> UIApplication.State
    typealias RemoveDelivered = @MainActor ([String]) -> Void

    private let endpoint = URL(string: "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush")!
    private let transport: Transport?
    var usesInjectedTransport: Bool { transport != nil }
    private(set) lazy var rooms = GroupRooms(push: self, transport: roomTransport)
    private let roomTransport: GroupRooms.Transport?
    private let identityProvider: IdentityProvider?
    private let legacyIdentityProvider: IdentityProvider?
    private let applicationState: ApplicationState
    private let removeDelivered: RemoveDelivered
    let credentials: PeerCredentialStore
    weak var mediaObserver: PhoneMedia?
    var resolvedMedia: PhoneMedia? { mediaObserver ?? (self === PeerPush.shared ? PhoneMedia.shared : nil) }
    /// The latest ordered replay-history maintenance for migrated or retired routes.
    private(set) var mediaMaintenance: Task<Void, Never>?
    private(set) var token: String?
    var hasAPNSToken = false
    private(set) var registration: Task<Void, Never>?
    private var registrationRequested = false
    private var departureRetry: Task<Void, Never>?
    /// Incremented on every unpair, key reset, or account transition to invalidate stale in-flight registrations (F179).
    private var lifecycleGeneration: UInt64 = 0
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
        roomTransport: GroupRooms.Transport? = nil,
        identity: IdentityProvider? = nil,
        legacyIdentity: IdentityProvider? = nil,
        token: String? = nil,
        applicationState: ApplicationState? = nil,
        removeDelivered: RemoveDelivered? = nil
    ) {
        self.defaults = defaults
        self.credentials = credentials
        self.transport = transport
        self.roomTransport = roomTransport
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
        // The server stores one token per route. If a previous token returns, its old
        // stamp no longer proves that the route still points to it.
        if token != nil { clearRegistrationStamps() }
        token = value
        guard hasAPNSToken else { return }
        refresh()
    }

    func identity() -> Curve25519.KeyAgreement.PrivateKey? {
        if let identityProvider { return identityProvider() }
        guard Current.cloudKitUserSubject.value != nil,
              let store = IdentityKeyStore.current(defaults: defaults),
              !store.hasPendingIdentityUpdate else { return nil }
        return try? IdentityKeySet.load(from: store)?.encryption
    }

    /// Archived pre-rotation X25519 key kept locally during the rolling migration grace window.
    func legacyIdentity() -> Curve25519.KeyAgreement.PrivateKey? {
        if let legacyIdentityProvider { return legacyIdentityProvider() }
        guard Current.cloudKitUserSubject.value != nil else { return nil }
        guard let store = IdentityKeyStore.current(defaults: defaults) else { return nil }
        guard LegacyKeyGrace.includesLegacyKey(
            rotatedAt: store.rotatedAt,
            now: Date().timeIntervalSince1970,
            maximum: CKContainer.legacyKeyMaxGraceSeconds
        ) else {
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

    /// Resolves the active local key that holds a Nearby pairing with `peer` (checking `current`, then `legacy`),
    /// so paired-only operations keep working when a legacy-paired peer also link-joins under `current` (F018).
    func pairedLocalKey(for peer: Data) -> Curve25519.KeyAgreement.PrivateKey? {
        activeIdentities().first { peers($0).contains(peer) }
    }

    /// Loads active and legacy private encryption keys for an explicit account recordName even when
    /// `Current.cloudKitUserSubject.value` or `AccountScope.current()` has already been cleared (F097).
    private func identities(forAccount recordName: String?) -> [Curve25519.KeyAgreement.PrivateKey] {
        var result = [Curve25519.KeyAgreement.PrivateKey]()
        var seen = Set<Data>()
        func append(_ key: Curve25519.KeyAgreement.PrivateKey?) {
            guard let key, seen.insert(key.publicKey.rawRepresentation).inserted else { return }
            result.append(key)
        }
        for key in activeIdentities() { append(key) }
        if identityProvider == nil {
            let candidate = recordName
                ?? defaults.string(forKey: Constant.currentUserRecordName)
                ?? defaults.string(forKey: Constant.previousUserRecordName)
            if let store = IdentityKeyStore(recordName: candidate, defaults: defaults) {
                append(try? store.readEncryptionKeyBestEffort())
                append(try? store.readLegacyEncryptionKeyBestEffort())
            }
        }
        return result
    }

    @discardableResult
    func scheduleDepartureRetry() -> Task<Void, Never> {
        departureRetry?.cancel()
        let task = Task { await self.retryDepartures() }
        departureRetry = task
        return task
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
    func sendSilentControl(to peer: Data, payload: Data, group: UUID? = nil) async throws {
        if let group, try await rooms.send(payload, to: peer, group: group, action: "silent") { return }
        guard let key = localKey(for: peer), deliveryPeers(key).contains(peer) else {
            throw PushError.unavailable
        }
        let channel = try PeerChannel(local: key, peer: peer)
        try await postSilent(route: channel.destination, box: try channel.sealBytes(payload))
    }

    /// Sends an authenticated encrypted media pointer (`FPD1`) via alert-priority push.
    func sendMediaPointer(to peer: Data, pointer: PeerDriveMedia) async throws {
        let packet = try pointer.encode()
        if try await rooms.send(packet, to: peer, group: pointer.group, action: "notify") { return }
        guard let key = localKey(for: peer), deliveryPeers(key).contains(peer) else {
            // A member whose inbox is not registered right now can come back, so this send is worth repeating.
            throw rooms.reaches(peer, group: pointer.group) ? PushError.rejected(404) : .unavailable
        }
        let channel = try PeerChannel(local: key, peer: peer)
        let box = try channel.sealBytes(packet)
        try await post(["action": "notify", "route": channel.destination, "box": box])
    }

    /// Every edge that carries flashes: stored memberships and the other members of joined groups.
    func mediaRows() -> [PhoneMembership] { memberships() + rooms.directRows() }

    /// Everyone this phone reaches itself when it sends to `record`.
    func sendTargets(for record: CKRecord) -> [PhoneMembership] {
        let rows = memberships().filter { $0.state == .member }
        if record.recordType == "PhoneGroup" {
            guard let row = rows.first(where: { !$0.owned && $0.cameraID == record.recordID.recordName }) else { return [] }
            return [row] + rooms.directRows(row.group)
        }
        guard let group = UUID(uuidString: record.recordID.recordName) else { return [] }
        return record.isOwnedByCurrentUser ? rows.filter { $0.owned && $0.group == group } : rooms.directRows(group)
    }

    /// Registers the route of a room inbox once a day, or again after a token change.
    func registerInbox(_ route: String, owner: String) async throws {
        guard let token else { throw PushError.unavailable }
        let slot = stamp(token, route: route)
        guard WallClock.isDue(defaults.double(forKey: slot), now: Date().timeIntervalSince1970, interval: 86400) else { return }
        try await post(["action": "register", "token": token, "route": route, "owner": owner])
        guard self.token == token else { throw CancellationError() }
        removeCredential(for: Self.pendingRevokePrefix + route)
        defaults.set(Date().timeIntervalSince1970, forKey: slot)
    }

    func revokeInbox(_ route: String, owner: String) async {
        if let token { defaults.removeObject(forKey: stamp(token, route: route)) }
        await revokeRoute(route, owner: owner)
    }

    private func driveEmailKey(owner: Data, peer: Data) -> String {
        "peer.drive.email." + owner.pushBase64 + "." + peer.pushBase64
    }

    private func driveAnnouncedKey(owner: Data, peer: Data) -> String {
        "peer.drive.announced." + owner.pushBase64 + "." + peer.pushBase64
    }

    func cleanupPairingMetadata(for peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        let ownerPub = key.publicKey.rawRepresentation
        defaults.removeObject(forKey: "pairedPhones." + ownerPub.base64EncodedString() + "." + peer.base64EncodedString())
        defaults.removeObject(forKey: scope(key) + peer.pushBase64)
        defaults.removeObject(forKey: driveEmailKey(owner: ownerPub, peer: peer))
        defaults.removeObject(forKey: driveAnnouncedKey(owner: ownerPub, peer: peer))
        let available = Set(peers(key))
        if var lists = defaults.dictionary(forKey: scope(key) + "lists") as? [String: [Data]] {
            for (name, members) in lists {
                let valid = members.filter { $0 != peer && available.contains($0) }
                lists[name] = valid.isEmpty ? nil : valid
            }
            if lists.isEmpty {
                defaults.removeObject(forKey: scope(key) + "lists")
            } else {
                defaults.set(lists, forKey: scope(key) + "lists")
            }
        }
    }

    func revokeRouteIfUnused(for peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        guard !deliveryPeers(key).contains(peer),
              let channel = try? PeerChannel(local: key, peer: peer) else { return }
        retireMediaRoute(channel)
        if let token { defaults.removeObject(forKey: stamp(token, channel)) }
        Task {
            await self.revokeRoute(channel.incoming, owner: channel.owner)
        }
    }

    private func removeRetiredContact(_ peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        discardGroups(with: peer, key: key)
        clearPendingLinkJoins(with: peer, key: key)
        cleanupPairingMetadata(for: peer, key: key)
        if let channel = try? PeerChannel(local: key, peer: peer) { retireMediaRoute(channel) }
    }

    /// Moves a route's pending Drive metadata and replay history to its successor synchronously so
    /// subsequent `PhoneMedia.refresh()` calls never observe stale peer keys or routes (F015).
    @discardableResult
    func migrateMediaRoute(from old: PeerChannel, to new: PeerChannel,
                           oldPeer: Data? = nil, newPeer: Data? = nil) -> Task<Void, Never> {
        migrateMediaSeen(from: old.incoming, to: new.incoming)
        if let oldPeer, let newPeer {
            resolvedMedia?.migratePeerRoute(from: oldPeer, to: newPeer, oldRoute: old.incoming, newRoute: new.incoming)
        } else {
            resolvedMedia?.migrateRoute(from: old.incoming, to: new.incoming)
        }
        return enqueueMediaMaintenance { _ in }
    }

    /// Deletes a retired route's pending Drive items and replay history synchronously (#85 C0129, F166).
    @discardableResult
    func retireMediaRoute(_ channel: PeerChannel) -> Task<Void, Never> {
        defaults.removeObject(forKey: "media.seen." + channel.incoming)
        defaults.removeObject(forKey: "media.seen.updated." + channel.incoming)
        resolvedMedia?.retireRoute(channel.incoming)
        return enqueueMediaMaintenance { _ in }
    }

    private func enqueueMediaMaintenance(_ work: @escaping @MainActor (PeerPush) async -> Void) -> Task<Void, Never> {
        let previous = mediaMaintenance
        let task = Task { @MainActor in
            await previous?.value
            await work(self)
            self.resolvedMedia?.refresh()
        }
        mediaMaintenance = task
        return task
    }

    static let pendingRevokePrefix = "peer.revoke.pending."
    static let rotateAliasPrefix = "peer.rotate.alias."

    private func stagePendingRevoke(route: String, owner: String, now: Int64 = Int64(Date().timeIntervalSince1970)) {
        let slot = Self.pendingRevokePrefix + route
        let previous = storedCredential(for: slot)
        let first = previous?.count == 2 && previous?[0] == owner ? previous?[1] : nil
        try? saveCredential([owner, first ?? String(now)], for: slot)
    }

    /// Revokes a server registration after its local state is gone. Persists the route and owner
    /// credential in the protected credential store BEFORE posting so even a crash or offline failure
    /// retries durably until the server TTL (#85 C0133, F097).
    @discardableResult
    func revokeRouteReturningSuccess(_ route: String, owner: String) async -> Bool {
        let slot = Self.pendingRevokePrefix + route
        stagePendingRevoke(route: route, owner: owner)
        do {
            try await post(["action": "revoke", "route": route, "owner": owner])
            removeCredential(for: slot)
            return true
        } catch {
            return false
        }
    }

    func revokeRoute(_ route: String, owner: String) async {
        _ = await revokeRouteReturningSuccess(route, owner: owner)
    }

    private func liveIncomingRoutes() -> Set<String> {
        var live = Set<String>()
        let nowMS = Int64(Date().timeIntervalSince1970 * 1000)
        let active = activeIdentities()
        for key in active {
            let ownerPub = key.publicKey.rawRepresentation
            live.formUnion(rooms.liveInboxRoutes(under: ownerPub))
            for peer in deliveryPeers(key) {
                if let channel = try? PeerChannel(local: key, peer: peer) {
                    live.insert(channel.incoming)
                }
            }
            let ackPrefix = "peer.rotate.ack." + ownerPub.pushBase64 + "."
            for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(ackPrefix) {
                guard let parts = value as? [String], (2...4).contains(parts.count),
                      let oldPeer = Data(pushBase64: String(slot.dropFirst(ackPrefix.count))),
                      let newPeer = Data(pushBase64: parts[0]),
                      deliveryPeers(key).contains(newPeer),
                      let oldChannel = try? PeerChannel(local: key, peer: oldPeer) else { continue }
                live.insert(oldChannel.incoming)
            }
            let invitePrefix = "peer.invite." + ownerPub.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(invitePrefix) {
                guard let stored = storedCredential(for: slot), let text = stored.first,
                      let link = try? PhoneGroupLink(text, now: nowMS, ownerMinted: true) else { continue }
                live.insert(link.route)
            }
        }
        if let current = identity(), let legacy = legacyIdentity() {
            let legacyPeers = deliveryPeers(legacy)
            for peer in legacyPeers {
                if let nextChannel = try? PeerChannel(local: current, peer: peer) {
                    live.insert(nextChannel.incoming)
                }
            }
            for alias in legacyPeerAliases(for: legacy) where legacyPeers.contains(alias.newPeer) {
                if let aliasChannel = try? PeerChannel(local: current, peer: alias.oldPeer) {
                    live.insert(aliasChannel.incoming)
                }
            }
        }
        return live
    }

    func retryPendingRevocations() async {
        let live = liveIncomingRoutes()
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix(Self.pendingRevokePrefix) {
            let route = String(slot.dropFirst(Self.pendingRevokePrefix.count))
            // A route that is wanted again (re-paired or re-signed-in) must never be revoked by a stale retry.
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

    private func saveLegacyPeerAlias(oldPeer: Data, newPeer: Data, under legacyKey: Curve25519.KeyAgreement.PrivateKey,
                                     now: Int64 = Int64(Date().timeIntervalSince1970)) {
        guard oldPeer != newPeer else { return }
        let prefix = Self.rotateAliasPrefix + legacyKey.publicKey.rawRepresentation.pushBase64 + "."
        // Chain any existing alias pointing to oldPeer so transitive rotations stay mapped to newPeer.
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let parts = value as? [String], parts.count == 2,
                  let target = Data(pushBase64: parts[0]), target == oldPeer else { continue }
            defaults.set([newPeer.pushBase64, parts[1]], forKey: slot)
        }
        defaults.set([newPeer.pushBase64, String(now)], forKey: prefix + oldPeer.pushBase64)
    }

    func legacyPeerAliases(for legacyKey: Curve25519.KeyAgreement.PrivateKey) -> [(oldPeer: Data, newPeer: Data)] {
        let prefix = Self.rotateAliasPrefix + legacyKey.publicKey.rawRepresentation.pushBase64 + "."
        return defaults.dictionaryRepresentation().compactMap { slot, value in
            guard slot.hasPrefix(prefix),
                  let parts = value as? [String], parts.count == 2,
                  let oldPeer = Data(pushBase64: String(slot.dropFirst(prefix.count))), oldPeer.count == 32,
                  let newPeer = Data(pushBase64: parts[0]), newPeer.count == 32 else { return nil }
            return (oldPeer, newPeer)
        }
    }

    @discardableResult
    private func clearLegacyPeerAliases(matching peer: Data, under legacyKey: Curve25519.KeyAgreement.PrivateKey) -> [Data] {
        let prefix = Self.rotateAliasPrefix + legacyKey.publicKey.rawRepresentation.pushBase64 + "."
        var clearedOldPeers = [Data]()
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let oldPeer = Data(pushBase64: String(slot.dropFirst(prefix.count))) else {
                defaults.removeObject(forKey: slot)
                continue
            }
            let target = (value as? [String]).flatMap { $0.first.flatMap(Data.init(pushBase64:)) }
            if oldPeer == peer || target == peer {
                defaults.removeObject(forKey: slot)
                clearedOldPeers.append(oldPeer)
            }
        }
        return clearedOldPeers
    }

    /// Revokes any remaining legacy-key routes once the grace window ends.
    func revokeLegacyRoutes() async {
        guard let store = IdentityKeyStore.current(defaults: defaults),
              let legacy = try? store.readKey(Constant.legacyPrivateEncryptionKey) as Curve25519.KeyAgreement.PrivateKey? else { return }
        let legacyPub = legacy.publicKey.rawRepresentation
        let current = identity()
        saveDepartures([], key: legacy)
        for peer in deliveryPeers(legacy) {
            if let channel = try? PeerChannel(local: legacy, peer: peer) {
                if let token { defaults.removeObject(forKey: stamp(token, channel)) }
                await revokeRoute(channel.incoming, owner: channel.owner)
            }
            if let current, !deliveryPeers(current).contains(peer),
               let nextChannel = try? PeerChannel(local: current, peer: peer) {
                if let token { defaults.removeObject(forKey: stamp(token, nextChannel)) }
                await revokeRoute(nextChannel.incoming, owner: nextChannel.owner)
            }
            removeRetiredContact(peer, key: legacy)
        }
        let ackPrefix = "peer.rotate.ack." + legacyPub.pushBase64 + "."
        for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(ackPrefix) {
            if let oldPeer = Data(pushBase64: String(slot.dropFirst(ackPrefix.count))),
               let oldChannel = try? PeerChannel(local: legacy, peer: oldPeer) {
                if let token { defaults.removeObject(forKey: stamp(token, oldChannel)) }
                await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
            }
            defaults.removeObject(forKey: slot)
        }
        for alias in legacyPeerAliases(for: legacy) {
            if let current, !deliveryPeers(current).contains(alias.oldPeer),
               let aliasChannel = try? PeerChannel(local: current, peer: alias.oldPeer) {
                if let token { defaults.removeObject(forKey: stamp(token, aliasChannel)) }
                await revokeRoute(aliasChannel.incoming, owner: aliasChannel.owner)
            }
        }
        let aliasPrefix = Self.rotateAliasPrefix + legacyPub.pushBase64 + "."
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix(aliasPrefix) {
            defaults.removeObject(forKey: slot)
        }
        let linkJoinPrefix = Self.pendingLinkJoinPrefix + legacyPub.pushBase64 + "."
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix(linkJoinPrefix) {
            removeCredential(for: slot)
        }
        let prefix = "peer.invite." + legacyPub.pushBase64 + "."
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
        lifecycleGeneration &+= 1
        resolvedMedia?.stop()
        registration?.cancel()
        registration = nil
        departureRetry?.cancel()
        departureRetry = nil
        let targetKeys = identities ?? activeIdentities()
        for key in targetKeys {
            saveDepartures([], key: key)
            let ownerPub = key.publicKey.rawRepresentation
            await rooms.reset(under: ownerPub)
            // Capture rows before contact retirement discards them, so every cached profile is removed.
            let retiredRows = rows(key)
            var retiredPeers = Set(retiredRows.map(\.peer)).union(peers(key))
            let ackPrefix = "peer.rotate.ack." + ownerPub.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(ackPrefix) {
                if let oldPeer = Data(pushBase64: String(slot.dropFirst(ackPrefix.count))),
                   let oldChannel = try? PeerChannel(local: key, peer: oldPeer) {
                    if let token { defaults.removeObject(forKey: stamp(token, oldChannel)) }
                    await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
                }
            }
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
            let linkJoinPrefix = Self.pendingLinkJoinPrefix + ownerPub.pushBase64 + "."
            for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix(linkJoinPrefix) {
                removeCredential(for: slot)
            }
            for row in retiredRows {
                profiles.remove(row, local: ownerPub)
            }
            let prefixes = [
                scope(key),
                "pairedPhones." + ownerPub.base64EncodedString() + ".",
                invitePrefix,
                ackPrefix,
                Self.rotateAliasPrefix + ownerPub.pushBase64 + ".",
            ]
            for slot in defaults.dictionaryRepresentation().keys where prefixes.contains(where: { slot.hasPrefix($0) }) {
                defaults.removeObject(forKey: slot)
            }
            defaults.removeObject(forKey: "peer.groups." + ownerPub.pushBase64)
        }
        await mediaMaintenance?.value
        await resolvedMedia?.purgeAllForKeyReset()
        groupChanges.send()
    }

    func resetForAccountChange(previousAccount: String? = nil, retireRoutes: Bool = true) {
        lifecycleGeneration &+= 1
        registration?.cancel()
        registration = nil
        rateLimitRetry?.cancel()
        rateLimitRetry = nil
        departureRetry?.cancel()
        departureRetry = nil
        resolvedMedia?.stop()
        if retireRoutes {
            retireAccountRoutes(previousAccount: previousAccount)
        }
        rooms.accountChanged()
        groupChanges.send()
    }

    /// Identity keys are account-scoped, so once the account changes or signs out nothing would ever revoke
    /// its peer and link routes, and paired phones' alerts would keep reaching this device's token. Local
    /// pairings, links and pending handoffs stay for when the same account returns: `refresh()` waits for
    /// this retirement and re-registers because the registration stamps are cleared here. Failed revokes
    /// stay persisted in `pendingRevokePrefix` and, in production, rotate the local FCM token (F097).
    private func retireAccountRoutes(previousAccount: String?) {
        var routes = [(route: String, owner: String)]()
        var seenRoutes = Set<String>()
        func addRoute(_ route: String, owner: String) {
            guard seenRoutes.insert(route).inserted else { return }
            routes.append((route, owner))
        }
        let retiredKeys = identities(forAccount: previousAccount)
        for key in retiredKeys {
            let ownerPub = key.publicKey.rawRepresentation
            for inbox in rooms.inboxes(under: ownerPub) { addRoute(inbox.route, owner: inbox.credential) }
            for peer in deliveryPeers(key) {
                guard let channel = try? PeerChannel(local: key, peer: peer) else { continue }
                addRoute(channel.incoming, owner: channel.owner)
            }
            let ackPrefix = "peer.rotate.ack." + ownerPub.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(ackPrefix) {
                guard let oldPeer = Data(pushBase64: String(slot.dropFirst(ackPrefix.count))),
                      let oldChannel = try? PeerChannel(local: key, peer: oldPeer) else { continue }
                addRoute(oldChannel.incoming, owner: oldChannel.owner)
            }
            let prefix = "peer.invite." + ownerPub.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                guard let stored = storedCredential(for: slot), stored.count >= 2 else { continue }
                addRoute(String(slot.dropFirst(prefix.count)), owner: stored[1])
            }
        }
        if retiredKeys.count >= 2 {
            let current = retiredKeys[0]
            let legacy = retiredKeys[1]
            for peer in deliveryPeers(legacy) {
                if let nextChannel = try? PeerChannel(local: current, peer: peer) {
                    addRoute(nextChannel.incoming, owner: nextChannel.owner)
                }
            }
            for alias in legacyPeerAliases(for: legacy) {
                if let aliasChannel = try? PeerChannel(local: current, peer: alias.oldPeer) {
                    addRoute(aliasChannel.incoming, owner: aliasChannel.owner)
                }
            }
        }
        guard !routes.isEmpty else { return }
        clearRegistrationStamps()
        for (route, owner) in routes {
            stagePendingRevoke(route: route, owner: owner)
        }
        let previous = accountRetirement
        accountRetirement = Task {
            await previous?.value
            var anyFailed = false
            for (route, owner) in routes {
                let revoked = await self.revokeRouteReturningSuccess(route, owner: owner)
                if !revoked {
                    anyFailed = true
                    log.error("Previous account route revocation deferred for retry")
                }
            }
            if anyFailed, self.transport == nil, FirebaseApp.app() != nil {
                do {
                    try await Messaging.messaging().deleteToken()
                    self.token = nil
                    if self.hasAPNSToken {
                        let refreshed = try await Messaging.messaging().token()
                        self.registered(refreshed)
                    }
                } catch {
                    log.error("FCM token isolation refresh deferred")
                }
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
                firstSeen: row.firstSeen, lapsed: row.lapsed, titleSentAt: row.titleSentAt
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
        // Migrate PhoneMedia pending media, pending snapshots, tracked uploads, outbound pointers, and
        // media.seen receipts synchronously BEFORE replaceRows triggers PhoneMedia.refresh() (F015).
        let oldChannel = try? PeerChannel(local: localKey, peer: oldPeer)
        let newChannel = try? PeerChannel(local: localKey, peer: newPeer)
        if let oldChannel, let newChannel {
            migrateMediaRoute(from: oldChannel, to: newChannel, oldPeer: oldPeer, newPeer: newPeer)
        }
        // Deterministic history merge keeps the newest generation when the new peer already has a row.
        replaceRows(mergeMembershipHistory(migrated), key: localKey)
        clearPendingLinkJoins(with: oldPeer, key: localKey)
        let departures = pendingDepartures(localKey).map { departure in
            guard departure.row.peer == oldPeer else { return departure }
            let row = PhoneMembership(
                group: departure.row.group, title: departure.row.title, peer: newPeer, owned: departure.row.owned,
                generation: departure.row.generation, state: departure.row.state, viaLink: departure.row.viaLink,
                firstSeen: departure.row.firstSeen, lapsed: departure.row.lapsed, titleSentAt: departure.row.titleSentAt
            )
            return PendingDeparture(row: row, signal: departure.signal,
                                    createdAt: departure.createdAt, firstNotFoundAt: departure.firstNotFoundAt)
        }
        saveDepartures(departures, key: localKey)
        // When a remote peer rotates while our own local legacy rotation is active (simultaneous dual-side FPK1, F021),
        // persist a grace-window alias oldPeer -> newPeer and clear FPK1 send cooldown so outbound FPK1 re-queues on newPeer.
        if let legacy = legacyIdentity(), legacy.publicKey.rawRepresentation == localPub {
            saveLegacyPeerAlias(oldPeer: oldPeer, newPeer: newPeer, under: localKey)
            defaults.removeObject(forKey: "peer.rotate.sent." + oldPeer.pushBase64)
            defaults.removeObject(forKey: "peer.rotate.sent." + newPeer.pushBase64)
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
        // Migrate PhoneMedia state and media.seen synchronously BEFORE replaceRows triggers refresh() (F015).
        if let oldChannel = try? PeerChannel(local: legacyKey, peer: peer),
           let newChannel = try? PeerChannel(local: currentKey, peer: peer) {
            migrateMediaRoute(from: oldChannel, to: newChannel, oldPeer: peer, newPeer: peer)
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
        clearPendingLinkJoins(with: peer, key: legacyKey)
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
        for key in activeIdentities() {
            if let label = ProfileName.usable(defaults.string(forKey: scope(key) + peer.pushBase64)) {
                return label
            }
        }
        return nil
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
        guard let key = pairedLocalKey(for: peer) else { return }
        defaults.set(name, forKey: scope(key) + peer.pushBase64)
        groupChanges.send()
    }

    /// Operates across ALL active identities (`current` and `legacy`) so unpairing never leaves a
    /// legacy pairing or server push route active and never silently no-ops when a peer is paired
    /// under `legacy` while link-joined under `current` (F018, F170, F179).
    @discardableResult
    func unpair(_ peer: Data) -> Task<Void, Never>? {
        let active = activeIdentities()
        guard active.contains(where: { peers($0).contains(peer) }) else { return nil }
        lifecycleGeneration &+= 1
        registration?.cancel()
        registration = nil
        departureRetry?.cancel()
        departureRetry = nil

        var routesToRevoke = [(route: String, owner: String)]()
        var seenRoutes = Set<String>()
        func addRevoke(_ channel: PeerChannel) {
            if let token { defaults.removeObject(forKey: stamp(token, channel)) }
            guard seenRoutes.insert(channel.incoming).inserted else { return }
            routesToRevoke.append((channel.incoming, channel.owner))
        }
        var retiredTasks = [Task<Void, Never>]()
        let current = identity()

        for key in active {
            let ownerPub = key.publicKey.rawRepresentation
            let ackPrefix = "peer.rotate.ack." + ownerPub.pushBase64 + "."
            for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(ackPrefix) {
                let oldPeer = Data(pushBase64: String(slot.dropFirst(ackPrefix.count)))
                let newPeer = (value as? [String]).flatMap { $0.first.flatMap(Data.init(pushBase64:)) }
                if oldPeer == peer || newPeer == peer {
                    if let oldPeer, let oldChannel = try? PeerChannel(local: key, peer: oldPeer) {
                        retiredTasks.append(retireMediaRoute(oldChannel))
                        addRevoke(oldChannel)
                    }
                    defaults.removeObject(forKey: slot)
                }
            }
            for oldPeer in clearLegacyPeerAliases(matching: peer, under: key) {
                if let current, let aliasChannel = try? PeerChannel(local: current, peer: oldPeer) {
                    retiredTasks.append(retireMediaRoute(aliasChannel))
                    addRevoke(aliasChannel)
                }
            }
            let hasRelationship = peers(key).contains(peer)
                || rows(key).contains(where: { $0.peer == peer })
                || pendingDepartures(key).contains(where: { $0.row.peer == peer })
            guard hasRelationship else { continue }
            discardGroups(with: peer, key: key)
            clearPendingLinkJoins(with: peer, key: key)
            saveDepartures(pendingDepartures(key).filter { $0.row.peer != peer }, key: key)
            cleanupPairingMetadata(for: peer, key: key)
            if let channel = try? PeerChannel(local: key, peer: peer) {
                retiredTasks.append(retireMediaRoute(channel))
                addRevoke(channel)
            }
        }
        defaults.removeObject(forKey: "peer.rotate.sent." + peer.pushBase64)
        resolvedMedia?.retirePeer(peer)
        groupChanges.send()
        guard !routesToRevoke.isEmpty else { return nil }
        return Task {
            for retired in retiredTasks { await retired.value }
            for (route, owner) in routesToRevoke {
                await self.revokeRoute(route, owner: owner)
            }
        }
    }

    private func clearRegistrationStamps() {
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix("peer.registration.") {
            defaults.removeObject(forKey: slot)
        }
    }

    private func stamp(_ token: String, _ channel: PeerChannel) -> String {
        stamp(token, route: channel.incoming)
    }

    private func stamp(_ token: String, route: String) -> String {
        // Older builds could revoke a route while leaving a fresh stamp. Re-register
        // once on upgrade instead of waiting up to a day to repair that route.
        "peer.registration.v2." + Data(SHA256.hash(data: Data((token + route).utf8))).pushBase64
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
        guard wanted() else {
            defaults.removeObject(forKey: keyStamp)
            await revokeRoute(channel.incoming, owner: channel.owner)
            return
        }
        // A token refresh queued another pass while this route was in flight. Leave the
        // route live and let that pass register the latest token before continuing.
        if let latest = self.token, latest != token { throw CancellationError() }
        if defaults.object(forKey: Self.pendingRevokePrefix + channel.incoming) != nil {
            removeCredential(for: Self.pendingRevokePrefix + channel.incoming)
        }
        defaults.set(Date().timeIntervalSince1970, forKey: keyStamp)
        log.info("Peer push route registered")
    }

    private func savePendingHandoff(_ key: Curve25519.KeyAgreement.PrivateKey, oldPeer: Data, newPeer: Data, id: UUID) {
        let slot = "peer.rotate.ack." + key.publicKey.rawRepresentation.pushBase64 + "." + oldPeer.pushBase64
        // The first-attempt time bounds retries to the replay window (#85 C0137).
        defaults.set([newPeer.pushBase64, id.uuidString, String(Int64(Date().timeIntervalSince1970))], forKey: slot)
    }

    /// The key that `oldPeer` moved to, as long as it may still use the old one.
    func successor(of oldPeer: Data) -> Data? {
        for key in activeIdentities() {
            let slot = "peer.rotate.ack." + key.publicKey.rawRepresentation.pushBase64 + "." + oldPeer.pushBase64
            if let newPeer = defaults.stringArray(forKey: slot)?.first.flatMap(Data.init(pushBase64:)),
               deliveryPeers(key).contains(newPeer) { return newPeer }
        }
        return nil
    }

    /// Matches Android's ACK_RETRY_WINDOW_MS.
    static let ackRetryWindowSeconds: Int64 = 172_800

    /// Returns `false` when peerPush paced the pass with HTTP 429 and remaining work must wait.
    @discardableResult
    func completePendingHandoffs(token: String, now: Int64 = Int64(Date().timeIntervalSince1970)) async -> Bool {
        let gen = lifecycleGeneration
        for key in activeIdentities() {
            let expectedKeyPub = key.publicKey.rawRepresentation
            let prefix = "peer.rotate.ack." + expectedKeyPub.pushBase64 + "."
            for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                guard let parts = value as? [String], (2...4).contains(parts.count),
                      let oldPeer = Data(pushBase64: String(slot.dropFirst(prefix.count))),
                      let newPeer = Data(pushBase64: parts[0]), let id = UUID(uuidString: parts[1]) else { continue }
                let awaitingInbound = parts.count == 4 && parts[3] == "awaiting_inbound"
                let parsedFirst = parts.count >= 3 ? (Int64(parts[2]) ?? now) : now
                let firstAttempt = min(parsedFirst, now)
                if parts.count == 2 {
                    defaults.set(parts + [String(firstAttempt)], forKey: slot)
                } else if parsedFirst > now {
                    var clamped = parts
                    clamped[2] = String(firstAttempt)
                    defaults.set(clamped, forKey: slot)
                }
                let stillWanted: () -> Bool = {
                    guard !Task.isCancelled, self.lifecycleGeneration == gen else { return false }
                    let active = self.activeIdentities().map(\.publicKey.rawRepresentation)
                    guard active.contains(expectedKeyPub) else { return false }
                    return self.deliveryPeers(key).contains(newPeer)
                }
                do {
                    let oldChannel = try PeerChannel(local: key, peer: oldPeer)
                    if now - firstAttempt > Self.ackRetryWindowSeconds {
                        // An unreachable new route or unconfirmed deferred revocation must not live forever.
                        defaults.removeObject(forKey: slot)
                        defaults.removeObject(forKey: stamp(token, oldChannel))
                        await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
                        continue
                    }
                    if !deliveryPeers(key).contains(newPeer) {
                        defaults.removeObject(forKey: slot)
                        defaults.removeObject(forKey: stamp(token, oldChannel))
                        await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
                        continue
                    }
                    if awaitingInbound {
                        // FPK2 was already sent; keep oldChannel open until inbound traffic arrives on
                        // nextChannel (or ackRetryWindowSeconds elapses) so repeated FPK1s recover dropped FPK2s (F020/F021).
                        continue
                    }
                    let nextChannel = try PeerChannel(local: key, peer: newPeer)
                    try await registerChannel(nextChannel, token: token, wanted: stillWanted)
                    guard stillWanted() else {
                        if activeIdentities().contains(where: { $0.publicKey.rawRepresentation == expectedKeyPub }) {
                            defaults.removeObject(forKey: slot)
                            defaults.removeObject(forKey: stamp(token, oldChannel))
                            await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
                            continue
                        }
                        return true
                    }
                    let box = try nextChannel.sealBytes(PeerKeyRotate.encodeAck(oldPublicKey: oldPeer, id: id))
                    try await postSilent(route: nextChannel.destination, box: box)
                    guard stillWanted() else {
                        if activeIdentities().contains(where: { $0.publicKey.rawRepresentation == expectedKeyPub }) {
                            defaults.removeObject(forKey: slot)
                            defaults.removeObject(forKey: stamp(token, oldChannel))
                            await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
                            continue
                        }
                        return true
                    }
                    // Defer revoking oldChannel until inbound traffic arrives on nextChannel (F020/F021).
                    defaults.set([newPeer.pushBase64, id.uuidString, String(firstAttempt), "awaiting_inbound"], forKey: slot)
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

    private func finalizeAwaitingHandoffs(for peer: Data, under key: Curve25519.KeyAgreement.PrivateKey) async {
        let prefix = "peer.rotate.ack." + key.publicKey.rawRepresentation.pushBase64 + "."
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let parts = value as? [String], (2...4).contains(parts.count),
                  let newPeer = Data(pushBase64: parts[0]), newPeer == peer else { continue }
            defaults.removeObject(forKey: slot)
            if let oldPeer = Data(pushBase64: String(slot.dropFirst(prefix.count))),
               let oldChannel = try? PeerChannel(local: key, peer: oldPeer) {
                if let token { defaults.removeObject(forKey: stamp(token, oldChannel)) }
                await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
            }
        }
    }

    private func completeLocalMigration(
        for peer: Data,
        aliasPeer: Data?,
        from legacy: Curve25519.KeyAgreement.PrivateKey,
        to current: Curve25519.KeyAgreement.PrivateKey
    ) async {
        migrateLocalIdentity(for: peer, from: legacy, to: current)
        // Revoke any legacy pending handoff oldChannels for this peer since we're now on `current`.
        let legacyAckPrefix = "peer.rotate.ack." + legacy.publicKey.rawRepresentation.pushBase64 + "."
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(legacyAckPrefix) {
            guard let parts = value as? [String], let newPeer = parts.first.flatMap(Data.init(pushBase64:)),
                  newPeer == peer else { continue }
            defaults.removeObject(forKey: slot)
            if let oldPeer = Data(pushBase64: String(slot.dropFirst(legacyAckPrefix.count))),
               let oldAckChannel = try? PeerChannel(local: legacy, peer: oldPeer) {
                if let token { defaults.removeObject(forKey: stamp(token, oldAckChannel)) }
                await revokeRoute(oldAckChannel.incoming, owner: oldAckChannel.owner)
            }
        }
        let clearedAliases = clearLegacyPeerAliases(matching: peer, under: legacy)
        if let oldChannel = try? PeerChannel(local: legacy, peer: peer) {
            if let token { defaults.removeObject(forKey: stamp(token, oldChannel)) }
            await revokeRoute(oldChannel.incoming, owner: oldChannel.owner)
        }
        var staleCurrentPeers = Set(clearedAliases)
        if let aliasPeer { staleCurrentPeers.insert(aliasPeer) }
        staleCurrentPeers.remove(peer)
        for stalePeer in staleCurrentPeers where !deliveryPeers(current).contains(stalePeer) {
            if let aliasChannel = try? PeerChannel(local: current, peer: stalePeer) {
                if let token { defaults.removeObject(forKey: stamp(token, aliasChannel)) }
                await revokeRoute(aliasChannel.incoming, owner: aliasChannel.owner)
            }
        }
        if token != nil { refresh() }
    }

    func pruneRouteMetadata(now: Int64 = Int64(Date().timeIntervalSince1970)) {
        let nowDouble = Double(now)
        for (slot, value) in defaults.dictionaryRepresentation() {
            if slot.hasPrefix("peer.received."), let history = value as? [String: Int64] {
                let active = Self.activeReplayHistory(history, now: now)
                if active.isEmpty { defaults.removeObject(forKey: slot) }
                else if active != history { defaults.set(active, forKey: slot) }
            } else if slot.hasPrefix("media.seen.updated."), let updated = value as? NSNumber {
                let clamped = min(updated.int64Value, now * 1000)
                if clamped < (now - Self.replayRetentionSeconds) * 1000 {
                    // Legacy whole-route stamp. Per-ID dictionaries are pruned by their own timestamps below,
                    // so only an unmigrated legacy list is dropped together with its stale stamp.
                    let route = String(slot.dropFirst("media.seen.updated.".count))
                    defaults.removeObject(forKey: slot)
                    if defaults.stringArray(forKey: "media.seen." + route) != nil {
                        defaults.removeObject(forKey: "media.seen." + route)
                    }
                } else if clamped != updated.int64Value {
                    defaults.set(NSNumber(value: clamped), forKey: slot)
                }
            } else if slot.hasPrefix("media.seen."), !slot.hasPrefix("media.seen.updated."),
                      let history = value as? [String: Int64] {
                let active = Self.activeReplayHistory(history, now: now)
                if active.isEmpty { defaults.removeObject(forKey: slot) }
                else if active != history { defaults.set(active, forKey: slot) }
            } else if slot.hasPrefix("peer.registration."), let stamp = value as? NSNumber {
                let clamped = min(stamp.doubleValue, nowDouble)
                if clamped < Double(now - 31 * 86_400) {
                    defaults.removeObject(forKey: slot)
                } else if clamped != stamp.doubleValue {
                    defaults.set(clamped, forKey: slot)
                }
            } else if slot.hasPrefix("peer.rotate.sent."), let stamp = value as? NSNumber {
                let clamped = min(stamp.doubleValue, nowDouble)
                if clamped < nowDouble - CKContainer.legacyKeyMaxGraceSeconds {
                    defaults.removeObject(forKey: slot)
                } else if clamped != stamp.doubleValue {
                    defaults.set(clamped, forKey: slot)
                }
            } else if slot.hasPrefix("peer.rotate.ack."), let parts = value as? [String] {
                // completePendingHandoffs revokes at the window; this backstops inactive identities.
                if parts.count == 2 {
                    defaults.set(parts + [String(now)], forKey: slot)
                } else if !(3...4).contains(parts.count) {
                    defaults.removeObject(forKey: slot)
                } else {
                    let parsed = Int64(parts[2]) ?? 0
                    let clamped = min(parsed, now)
                    if clamped < now - 2 * Self.ackRetryWindowSeconds {
                        defaults.removeObject(forKey: slot)
                    } else if clamped != parsed {
                        var next = parts
                        next[2] = String(clamped)
                        defaults.set(next, forKey: slot)
                    }
                }
            } else if slot.hasPrefix(Self.rotateAliasPrefix), let parts = value as? [String] {
                if parts.count != 2 {
                    defaults.removeObject(forKey: slot)
                } else {
                    let parsed = Int64(parts[1]) ?? 0
                    let clamped = min(parsed, now)
                    if Double(now - clamped) >= CKContainer.legacyKeyMaxGraceSeconds {
                        defaults.removeObject(forKey: slot)
                    } else if clamped != parsed {
                        defaults.set([parts[0], String(clamped)], forKey: slot)
                    }
                }
            } else if slot.hasPrefix("peer.departures.") {
                guard let data = value as? Data,
                      let decoded = try? JSONDecoder().decode([PendingDeparture].self, from: data) else {
                    defaults.removeObject(forKey: slot)
                    continue
                }
                var pruned = decoded.compactMap { departure -> PendingDeparture? in
                    let created = departure.effectiveCreatedAt(now: now)
                    guard now - created < Self.departureMaxAgeSeconds else { return nil }
                    var updated = departure
                    updated.createdAt = created
                    if let first404 = updated.firstNotFoundAt {
                        let clamped404 = min(first404, now)
                        guard now - clamped404 < Self.departureNotFoundMaxAgeSeconds else { return nil }
                        updated.firstNotFoundAt = clamped404
                    }
                    return updated
                }
                if pruned.count > Self.maxPendingDepartures {
                    pruned = Array(pruned.suffix(Self.maxPendingDepartures))
                }
                if pruned.isEmpty {
                    defaults.removeObject(forKey: slot)
                } else if pruned != decoded, let encoded = try? JSONEncoder().encode(pruned) {
                    defaults.set(encoded, forKey: slot)
                }
            } else if slot.hasPrefix(Self.pendingLinkJoinPrefix) {
                let stored = storedCredential(for: slot)
                let generation = stored.flatMap { (3...4).contains($0.count) ? Int64($0[0]) : nil }
                if let generation, now * 1000 >= PhoneMembership.pendingWindowMS,
                   generation < now * 1000 - PhoneMembership.pendingWindowMS {
                    removeCredential(for: slot)
                } else if generation == nil {
                    removeCredential(for: slot)
                }
            } else if slot.hasPrefix(Self.pendingRevokePrefix) {
                let stored = storedCredential(for: slot)
                if stored?.count != 2 {
                    removeCredential(for: slot)
                } else {
                    let parsed = Int64(stored?[1] ?? "") ?? 0
                    let clamped = min(parsed, now)
                    if clamped < now - 31 * 86_400 {
                        removeCredential(for: slot)
                    } else if clamped != parsed, let owner = stored?[0] {
                        try? saveCredential([owner, String(clamped)], for: slot)
                    }
                }
            } else if slot.hasPrefix("peer.invite."), !slot.hasPrefix("peer.invite.generation."),
                      let stored = storedCredential(for: slot), stored.count >= 2 {
                let nowMS = now * 1000
                if (try? PhoneGroupLink(stored[0], now: nowMS, ownerMinted: true)) == nil {
                    let route = String(slot.split(separator: ".").last ?? "")
                    removeCredential(for: slot)
                    Task { await self.revokeRoute(route, owner: stored[1]) }
                }
            }
        }
    }

    func refresh() {
        pruneRouteMetadata()
        clampMembershipClock()
        resolvedMedia?.refresh()
        _ = scheduleDepartureRetry()
        guard token != nil, identity() != nil else {
            registration?.cancel()
            registration = nil
            // Even while signed out or before FCM is ready, drain any durable pending revocations (F097).
            let hasPendingRevokes = defaults.dictionaryRepresentation().keys.contains {
                $0.hasPrefix(Self.pendingRevokePrefix)
            }
            if hasPendingRevokes {
                let previous = accountRetirement
                accountRetirement = Task {
                    await previous?.value
                    await self.retryPendingRevocations()
                }
            }
            return
        }

        // Revocation applies to the whole route, even if a newer token has registered.
        // Finish the in-flight write and coalesce refreshes into one pass with the latest token.
        registrationRequested = true
        guard registration == nil else { return }
        registration = Task {
            while !Task.isCancelled && registrationRequested && rateLimitRetry == nil {
                registrationRequested = false
                await registerRoutes()
            }
            // Explicit teardown may have already installed a different account's task.
            guard !Task.isCancelled else { return }
            registration = nil
            rooms.refresh()
        }
    }

    private func registerRoutes() async {
        await accountRetirement?.value
        guard !Task.isCancelled else { return }
        await retryPendingRevocations()
        guard !Task.isCancelled, let token, let current = identity() else { return }
        let legacy = legacyIdentity()
        let gen = lifecycleGeneration
        // The identity that owns a route is still active and the peer is still paired under `pairedUnder`.
        // A `nil` peer checks only the identities (phone links). A token change alone is not a reason to
        // revoke: the next pass re-registers the same route with the new token, and a revoke could race it.
        func stillWanted(_ key: Curve25519.KeyAgreement.PrivateKey, _ peer: Data?,
                         pairedUnder owner: Curve25519.KeyAgreement.PrivateKey) -> Bool {
            guard !Task.isCancelled, self.lifecycleGeneration == gen else { return false }
            let active = activeIdentities().map(\.publicKey.rawRepresentation)
            guard active.first == current.publicKey.rawRepresentation,
                  active.contains(key.publicKey.rawRepresentation), active.contains(owner.publicKey.rawRepresentation) else {
                return false
            }
            return peer.map { deliveryPeers(owner).contains($0) } ?? true
        }

        // 1. Register routes for all peers under the active key.
        for peer in deliveryPeers(current) {
            guard !Task.isCancelled, self.lifecycleGeneration == gen, self.token == token,
                  identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
            do {
                try await registerChannel(try PeerChannel(local: current, peer: peer), token: token) {
                    stillWanted(current, peer, pairedUnder: current)
                }
            } catch is CancellationError { return }
            catch PushError.rejected(429) { return pauseForRateLimit() }
            catch { log.error("Peer push registration deferred") }
        }

        // 2. Gracefully keep legacy-key peers reachable while proposing in-band FPK1 rotation.
        if let legacy {
            let legacyPeers = deliveryPeers(legacy)
            for peer in legacyPeers {
                guard !Task.isCancelled, self.lifecycleGeneration == gen, self.token == token,
                      identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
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
            // Pre-register `(current, oldPeer)` for active dual-rotation aliases so an in-flight FPK2
            // addressed to `(current, oldPeer)` still lands and converges to `(current, newPeer)` (F021).
            for alias in legacyPeerAliases(for: legacy) {
                guard !Task.isCancelled, self.lifecycleGeneration == gen, self.token == token,
                      identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
                guard legacyPeers.contains(alias.newPeer) else { continue }
                do {
                    let aliasChannel = try PeerChannel(local: current, peer: alias.oldPeer)
                    try await registerChannel(aliasChannel, token: token) {
                        stillWanted(current, alias.newPeer, pairedUnder: legacy)
                    }
                } catch is CancellationError { return }
                catch PushError.rejected(429) { return pauseForRateLimit() }
                catch { log.error("Peer rotation alias registration deferred") }
            }
        }
        guard !Task.isCancelled, self.lifecycleGeneration == gen, self.token == token,
              identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
        guard await completePendingHandoffs(token: token) else { return pauseForRateLimit() }

        // 3. Keep unexpired phone links reachable, including after an account-change retirement.
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        for key in [current] + (legacy.map { [$0] } ?? []) {
            let prefix = "peer.invite." + key.publicKey.rawRepresentation.pushBase64 + "."
            for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                guard !Task.isCancelled, self.lifecycleGeneration == gen, self.token == token,
                      identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
                // Stored links were minted here, so a wall-clock rollback must not skip them (#85 C0136).
                guard let stored = storedCredential(for: slot), stored.count >= 2,
                      let link = try? PhoneGroupLink(stored[0], now: now, ownerMinted: true),
                      // Somebody may have used this link through the room while this phone was off.
                      !rooms.hasUnreadRoom(link.offer.group) else { continue }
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
                    guard self.token == token else { return }
                    defaults.set(Date().timeIntervalSince1970, forKey: keyStamp)
                } catch is CancellationError { return }
                catch PushError.rejected(429) { return pauseForRateLimit() }
                catch { log.error("Invite push registration deferred") }
            }
        }
    }

    func send(_ notice: PeerNotice, to peer: Data) async throws {
        guard let key = pairedLocalKey(for: peer) else { throw PushError.unavailable }
        let channel = try PeerChannel(local: key, peer: peer)
        try await post(["action": "notify", "route": channel.destination, "box": try channel.seal(notice)])
    }

    /// Read-only priority ordering for Notification Center delivered peer payloads so key rotations
    /// (`FPK1`/`FPK2`), link redemptions, and membership transitions (`FPG1`, e.g. `.confirm`) are
    /// always processed ahead of `FPD3` snapshots and `FPD1` media pointers (F080).
    func orderedDeliveredPeerPayloads(
        _ items: [(identifier: String, userInfo: [AnyHashable: Any])]
    ) -> [(identifier: String, userInfo: [AnyHashable: Any])] {
        func priority(for userInfo: [AnyHashable: Any]) -> Int {
            guard let route = userInfo["route"] as? String,
                  let box = userInfo["box"] as? String else { return 4 }
            let keys = activeIdentities()
            if keys.contains(where: { rooms.liveInboxRoutes(under: $0.publicKey.rawRepresentation).contains(route) }) { return 2 }
            for key in keys {
                let slot = "peer.invite." + key.publicKey.rawRepresentation.pushBase64 + "." + route
                if defaults.object(forKey: slot) != nil { return 0 }
            }
            var decrypted: Data?
            if let current = identity(), let legacy = legacyIdentity() {
                for peer in deliveryPeers(legacy) {
                    if let channel = try? PeerChannel(local: current, peer: peer),
                       route == channel.incoming,
                       let bytes = try? channel.decrypt(box) {
                        decrypted = bytes
                        break
                    }
                }
            }
            if decrypted == nil {
                outer: for key in keys {
                    for peer in deliveryPeers(key) {
                        if let channel = try? PeerChannel(local: key, peer: peer),
                           route == channel.incoming,
                           let bytes = try? channel.decrypt(box) {
                            decrypted = bytes
                            break outer
                        }
                    }
                }
            }
            guard let bytes = decrypted, bytes.count >= 4 else { return 4 }
            let magic = bytes.prefix(4)
            if magic == PeerKeyRotate.magic || magic == PeerKeyRotate.ackMagic || magic == Data("FPG1".utf8) {
                return 0
            }
            if magic == PeerDriveInfo.magic || magic == PeerDriveAck.magic {
                return 1
            }
            if magic == PeerDriveSnapshot.magic {
                return 2
            }
            if magic == PeerDriveMedia.magic {
                return 3
            }
            return 4
        }
        return items.enumerated()
            .sorted { lhs, rhs in
                let lp = priority(for: lhs.element.userInfo)
                let rp = priority(for: rhs.element.userInfo)
                return lp != rp ? lp < rp : lhs.offset < rhs.offset
            }
            .map(\.element)
    }

    // iOS can defer background callbacks. When the user opens the app, process
    // delivered group alerts too. All paths share the authenticated replay check.
    func checkDeliveredGroups() async {
        guard identity() != nil else { return }
        await retryLinkRequests()
        let center = UNUserNotificationCenter.current()
        let peerItems: [(identifier: String, userInfo: [AnyHashable: Any])] = await center
            .deliveredNotifications()
            .compactMap { notification in
                let payload = notification.request.content.userInfo
                guard notification.request.trigger is UNPushNotificationTrigger,
                      payload["type"] as? String == "peer_sync_v1" else { return nil }
                return (notification.request.identifier, payload)
            }
        for item in orderedDeliveredPeerPayloads(peerItems) {
            _ = await receive(item.userInfo, systemAlert: true, deliveredIdentifier: item.identifier)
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
        if let result = await rooms.receive(route: route, box: box, systemAlert: systemAlert,
                                            deliveredIdentifier: deliveredIdentifier) { return result }
        let now = Int(Date().timeIntervalSince1970)

        // Check incoming traffic on (currentKey, legacyPeers + dual-rotation aliases) first:
        // ANY authenticated packet that decrypts under PeerChannel(current, candidatePeer) proves
        // the peer has migrated to `current` (F017, F020, F021).
        if let legacy {
            let legacyPeers = deliveryPeers(legacy)
            var candidates = legacyPeers.map { (candidatePeer: $0, resolvedPeer: $0) }
            for alias in legacyPeerAliases(for: legacy) where legacyPeers.contains(alias.newPeer) && alias.oldPeer != alias.newPeer {
                candidates.append((candidatePeer: alias.oldPeer, resolvedPeer: alias.newPeer))
            }
            for candidate in candidates {
                guard let channel = try? PeerChannel(local: current, peer: candidate.candidatePeer),
                      route == channel.incoming,
                      let bytes = try? channel.decrypt(box) else { continue }

                if bytes.prefix(4) == PeerKeyRotate.ackMagic {
                    guard let ackID = try? PeerKeyRotate.decodeAck(
                        bytes, expectedOldPublicKey: legacy.publicKey.rawRepresentation, now: Int64(now)
                    ) else { return .noData }
                    let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                    guard recordReplayID(ackID.uuidString, historyKey: history, now: Int64(now)) else { return .noData }
                    await completeLocalMigration(
                        for: candidate.resolvedPeer,
                        aliasPeer: candidate.candidatePeer != candidate.resolvedPeer ? candidate.candidatePeer : nil,
                        from: legacy,
                        to: current
                    )
                    log.info("Completed graceful peer key rotation")
                    return .newData
                }

                // Non-FPK2 authenticated traffic on (current, peer): migrate local identity immediately
                // and fall through / process the decrypted payload normally so dropped silent FPK2 pushes
                // never deadlock the channel (F017, F020, F021).
                let isAlias = candidate.candidatePeer != candidate.resolvedPeer
                await completeLocalMigration(
                    for: candidate.resolvedPeer,
                    aliasPeer: isAlias ? candidate.candidatePeer : nil,
                    from: legacy,
                    to: current
                )
                if isAlias {
                    if bytes.prefix(4) == PeerKeyRotate.magic,
                       let rotate = try? PeerKeyRotate.decodeAndVerify(
                           bytes, localKey: current, oldPeerPublicKey: candidate.candidatePeer, now: Int64(now)
                       ),
                       rotate.newPublicKey == candidate.resolvedPeer {
                        // Both sides already converged to (current, resolvedPeer).
                        return .newData
                    }
                    return await processDecryptedPacket(
                        bytes,
                        route: route,
                        box: box,
                        key: current,
                        peer: candidate.resolvedPeer,
                        channel: channel,
                        now: now,
                        systemAlert: systemAlert,
                        deliveredIdentifier: deliveredIdentifier
                    )
                }
                break
            }
        }

        for key in activeIdentities() {
            for peer in deliveryPeers(key) {
                guard let channel = try? PeerChannel(local: key, peer: peer), route == channel.incoming,
                      let bytes = try? channel.decrypt(box) else { continue }
                await finalizeAwaitingHandoffs(for: peer, under: key)
                return await processDecryptedPacket(
                    bytes,
                    route: route,
                    box: box,
                    key: key,
                    peer: peer,
                    channel: channel,
                    now: now,
                    systemAlert: systemAlert,
                    deliveredIdentifier: deliveredIdentifier
                )
            }
        }

        // Check deferred-revocation oldChannels (`awaiting_inbound` / pending handoffs): if the rotating
        // peer missed our silent FPK2 and retried FPK1 (or sent traffic) on oldChannel, re-emit FPK2
        // and process any non-FPK1 payload under the migrated peer key (F020, F021).
        for key in activeIdentities() {
            let prefix = "peer.rotate.ack." + key.publicKey.rawRepresentation.pushBase64 + "."
            for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                guard let parts = value as? [String], (2...4).contains(parts.count),
                      let oldPeer = Data(pushBase64: String(slot.dropFirst(prefix.count))),
                      let newPeer = Data(pushBase64: parts[0]),
                      deliveryPeers(key).contains(newPeer),
                      let oldChannel = try? PeerChannel(local: key, peer: oldPeer),
                      route == oldChannel.incoming,
                      let bytes = try? oldChannel.decrypt(box) else { continue }
                let firstAttempt = parts.count >= 3 ? (Int64(parts[2]) ?? Int64(now)) : Int64(now)
                if bytes.prefix(4) == PeerKeyRotate.magic {
                    guard let rotate = try? PeerKeyRotate.decodeAndVerify(
                        bytes, localKey: key, oldPeerPublicKey: oldPeer, now: Int64(now)
                    ), rotate.newPublicKey == newPeer else { return .noData }
                    // Re-arm FPK2 re-emission on nextChannel because the previous silent FPK2 was dropped.
                    defaults.set([newPeer.pushBase64, rotate.id.uuidString, String(min(firstAttempt, Int64(now)))], forKey: slot)
                    if token != nil { refresh() }
                    return .newData
                }
                if parts.count == 4 {
                    defaults.set([parts[0], parts[1], String(min(firstAttempt, Int64(now)))], forKey: slot)
                    if token != nil { refresh() }
                }
                return await processDecryptedPacket(
                    bytes,
                    route: route,
                    box: box,
                    key: key,
                    peer: newPeer,
                    channel: oldChannel,
                    now: now,
                    systemAlert: systemAlert,
                    deliveredIdentifier: deliveredIdentifier
                )
            }
        }
        return .noData
    }

    /// `remoteRoute` is the route the push arrived on when the packet came through a room inbox.
    func processDecryptedPacket(
        _ bytes: Data,
        route: String,
        box: String,
        key: Curve25519.KeyAgreement.PrivateKey,
        peer: Data,
        channel: PeerChannel,
        now: Int,
        systemAlert: Bool,
        deliveredIdentifier: String?,
        remoteRoute: String? = nil
    ) async -> UIBackgroundFetchResult {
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
                if token != nil {
                    // Run handoffs inside the tracked, cancellable registration pass rather than an untracked Task (F179).
                    refresh()
                }
            }
            log.info("Migrated paired peer to rotated key")
            return .newData
        }

        // Handle Drive peer protocol packets (`FPD0`, `FPD1`, `FPD2`, `FPD3`).
        if bytes.prefix(4) == PeerDriveInfo.magic {
            guard let info = try? PeerDriveInfo.decode(bytes, now: Int64(now)) else { return .noData }
            let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
            let replayID = "driveinfo:" + info.id.uuidString.lowercased()
            guard replayHistory(history, now: Int64(now))["driveinfo:" + info.id.uuidString] == nil,
                  recordReplayID(replayID, historyKey: history, now: Int64(now)) else { return .noData }
            if !info.displayName.isEmpty {
                for row in memberships() where row.peer == peer && row.state == .member {
                    // Legacy FPD0 is a name-only hint: never overwrite cached avatar JPEGs or explicit FPD3 profiles (F169, F175).
                    remember(.hint(name: info.displayName), for: row, local: key.publicKey.rawRepresentation)
                }
            }
            resolvedMedia?.refresh()
            log.info("Received authenticated peer Drive info")
            return .newData
        }

        if bytes.prefix(4) == PeerDriveMedia.magic {
            guard let pointer = try? PeerDriveMedia.decode(bytes, now: Int64(now) * 1000) else { return .noData }
            // Validate active .member state BEFORE removing delivered alerts or burning replay IDs (F080).
            guard mediaRows().contains(where: { $0.peer == peer && pointer.matches($0, inbound: true) }) else {
                return .noData
            }
            if let deliveredIdentifier, applicationState() == .active {
                removeDelivered([deliveredIdentifier])
            }
            let canonicalID = pointer.id.uuidString.lowercased()
            // Check hasSeenMedia BEFORE recordReplayID so authenticated duplicate deliveries can
            // re-emit a paced FPD2 ACK when the original ACK was lost (F080).
            if hasSeenMedia(canonicalID, route: route, now: Int64(now)) {
                await (resolvedMedia ?? PhoneMedia.shared).sendDuplicateMediaAck(for: pointer, peer: peer, route: route)
                return .noData
            }
            let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
            guard replayHistory(history, now: Int64(now))[pointer.id.uuidString] == nil,
                  recordReplayID(canonicalID, historyKey: history, now: Int64(now)) else { return .noData }
            return await (resolvedMedia ?? PhoneMedia.shared).handleIncomingMediaPointer(
                pointer,
                peer: peer,
                route: route,
                systemAlert: systemAlert,
                replacingRemoteBox: box,
                remoteRoute: remoteRoute
            )
        }

        if bytes.prefix(4) == PeerDriveAck.magic {
            guard let ack = try? PeerDriveAck.decode(bytes, now: Int64(now) * 1000) else { return .noData }
            let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
            let canonicalAckID = "ack:\(ack.kind.rawValue):\(ack.id.uuidString.lowercased())"
            guard replayHistory(history, now: Int64(now))["ack:\(ack.kind.rawValue):\(ack.id.uuidString)"] == nil,
                  recordReplayID(canonicalAckID, historyKey: history, now: Int64(now)) else { return .noData }
            return await (resolvedMedia ?? PhoneMedia.shared).handleAck(ack, peer: peer)
        }

        if bytes.prefix(4) == PeerDriveSnapshot.magic {
            guard let snapshot = try? PeerDriveSnapshot.decode(bytes, now: Int64(now) * 1000) else { return .noData }
            // Validate active .member state BEFORE burning snap:<id> in 48h replay history (F080).
            guard memberships().contains(where: { $0.peer == peer && snapshot.matches($0, inbound: true) }) else {
                return .noData
            }
            let canonicalID = snapshot.id.uuidString.lowercased()
            if hasSeenMedia("snap:" + canonicalID, route: route, now: Int64(now)) {
                await (resolvedMedia ?? PhoneMedia.shared).sendDuplicateSnapshotAck(for: snapshot, peer: peer, route: route)
                return .noData
            }
            let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
            guard replayHistory(history, now: Int64(now))["snap:" + snapshot.id.uuidString] == nil,
                  recordReplayID("snap:" + canonicalID, historyKey: history, now: Int64(now)) else { return .noData }
            return await (resolvedMedia ?? PhoneMedia.shared).handleIncomingSnapshot(snapshot, peer: peer, route: route)
        }

        if bytes.prefix(4) == GroupRoom.Offer.magic {
            guard let offer = try? GroupRoom.Offer.decode(bytes, now: Int64(now) * 1000) else { return .noData }
            let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
            guard recordReplayID("offer:" + offer.id.uuidString.lowercased(), historyKey: history, now: Int64(now)) else { return .noData }
            await rooms.accept(offer, from: peer)
            return .newData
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
            // Check replay history BEFORE mutating persisted membership state (F079), while only
            // recording replay IDs AFTER applyGroup accepts the transition so out-of-order signals
            // are not prematurely burned (F172).
            if replayHistory(history, now: Int64(now))[id] != nil {
                reconcileRemoteCard()
                return .noData
            }
            let isPaired = peers(key).contains(peer)
            // An authenticated signal that changes nothing (e.g. for a group that is already closed)
            // still leaves its remote card behind unless it is removed here too.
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
        let label = contacts().names[peer] ?? rooms.memberName(peer) ?? "A paired phone"

        if let signal, signal.action.isMedia {
            // Legacy media hint from older app version; Drive-backed clients use FPD1 pointers.
            resolvedMedia?.refresh()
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
                    replacingRemoteRoute: systemAlert ? remoteRoute ?? route : nil,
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
        if let stored = defaults.object(forKey: historyKey) as? [String: Int64] {
            let cutoff = now - Self.replayRetentionSeconds
            guard stored.values.contains(where: { $0 > now || $0 < cutoff }) else { return stored }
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
        let history = replayHistory("media.seen." + route, now: now)
        return history[id.lowercased()] != nil || history[id] != nil
    }

    func markMediaSeen(_ id: String, route: String, now: Int64 = Int64(Date().timeIntervalSince1970)) {
        _ = recordReplayID(id.lowercased(), historyKey: "media.seen." + route, now: now)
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
