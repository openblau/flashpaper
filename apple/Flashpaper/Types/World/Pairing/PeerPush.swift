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
        guard notice.v == 1, (now - 86400...now + 300).contains(notice.sentAt) else { throw PushError.invalid }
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
        guard (now - 86_400...now + 300).contains(sentAt) else { throw PushError.invalid }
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
        guard (now - 86_400...now + 300).contains(sentAt) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 12, as: uuid_t.self)) }
        let oldPub = Data(data[28..<60])
        guard oldPub == expectedOldPublicKey else { throw PushError.invalid }
        return id
    }
}

nonisolated enum PushError: Error { case invalid, unavailable, rejected(Int) }

@MainActor
final class PeerPush: NSObject, MessagingDelegate {
    static let shared = PeerPush()
    let profiles = PhoneProfileCache()
    let groupChanges = PassthroughSubject<Void, Never>()
    let defaults: UserDefaults
    private let endpoint = URL(string: "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush")!
    private(set) var token: String?
    private var registration: Task<Void, Never>?
    private var driveObservation: AnyCancellable?
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "PeerPush")

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        super.init()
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
        Task {
            do { registered(try await messaging.token()) }
            catch { log.error("FCM token unavailable") }
        }
    }

    nonisolated func messaging(_: Messaging, didReceiveRegistrationToken fcmToken: String?) {
        guard let fcmToken, !fcmToken.isEmpty else { return }
        Task { @MainActor in self.registered(fcmToken) }
    }

    private func registered(_ value: String) {
        guard Messaging.messaging().apnsToken != nil else { return }
        guard token != value else { return }
        token = value
        refresh()
    }

    func identity() -> Curve25519.KeyAgreement.PrivateKey? {
        guard Current.cloudKitUserSubject.value != nil else { return nil }
        return try? GenericPasswordStore().readKey(account: Constant.privateEncryptionKey)
    }

    /// Archived pre-rotation X25519 key kept locally during the rolling migration grace window.
    func legacyIdentity() -> Curve25519.KeyAgreement.PrivateKey? {
        guard Current.cloudKitUserSubject.value != nil else { return nil }
        let rotatedAt = defaults.double(forKey: Constant.legacyEncryptionKeyRotatedAt)
        if rotatedAt > 0, Date().timeIntervalSince1970 - rotatedAt >= CKContainer.legacyKeyMaxGraceSeconds {
            return nil
        }
        guard let legacy: Curve25519.KeyAgreement.PrivateKey = try? GenericPasswordStore().readKey(account: Constant.legacyPrivateEncryptionKey) else {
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

    /// Sends a silent background control packet (`FPK1`/`FPK2` key rotation). Falls back to
    /// `action = "notify"` if the backend has not yet rolled out `action = "silent"` (HTTP 400).
    func postSilent(route: String, box: String) async throws {
        do {
            try await post(["action": "silent", "route": route, "box": box])
        } catch PushError.rejected(400) {
            try await post(["action": "notify", "route": route, "box": box])
        }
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

    /// Announces our connected Google Drive email and display name silently (`FPD0`) to all
    /// confirmed cross-platform peers so they can grant named Drive reader permissions.
    func announceDriveInfoToPeers(force: Bool = false) async {
        guard let email = GoogleDriveClient.shared.connectedEmail else { return }
        let name = ProfileName.cachedSender() ?? ""
        let fingerprint = email + "|" + name
        let now = Date().timeIntervalSince1970
        for key in activeIdentities() {
            let owner = key.publicKey.rawRepresentation
            for peer in deliveryPeers(key) {
                let stampKey = driveAnnouncedKey(owner: owner, peer: peer)
                let stamp = defaults.string(forKey: stampKey)
                if !force, let stamp, stamp.hasPrefix(fingerprint + "|"),
                   let sent = Double(stamp.split(separator: "|").last ?? ""),
                   now - sent < 12 * 3600 {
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

    /// Revokes any remaining legacy-key routes once the grace window ends.
    func revokeLegacyRoutes() async {
        guard let legacy = try? GenericPasswordStore().readKey(account: Constant.legacyPrivateEncryptionKey) as Curve25519.KeyAgreement.PrivateKey? else { return }
        for peer in deliveryPeers(legacy) {
            if let channel = try? PeerChannel(local: legacy, peer: peer) {
                if let token { defaults.removeObject(forKey: stamp(token, channel)) }
                try? await post(["action": "revoke", "route": channel.incoming, "owner": channel.owner])
            }
            discardGroups(with: peer, key: legacy)
            defaults.removeObject(forKey: "pairedPhones." + legacy.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
        }
        let prefix = "peer.invite." + legacy.publicKey.rawRepresentation.pushBase64 + "."
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            if let stored = value as? [String], stored.count >= 2 {
                let route = String(slot.dropFirst(prefix.count))
                try? await post(["action": "revoke", "route": route, "owner": stored[1]])
            }
            defaults.removeObject(forKey: slot)
        }
    }

    /// Stops live media sessions and revokes all active peer and invite-link push routes before key rotation.
    func revokeAllForKeyReset() async {
        PhoneMedia.shared.stop()
        registration?.cancel()
        for key in activeIdentities() {
            let ownerPub = key.publicKey.rawRepresentation
            for peer in deliveryPeers(key) {
                guard let channel = try? PeerChannel(local: key, peer: peer) else { continue }
                if let token { defaults.removeObject(forKey: stamp(token, channel)) }
                try? await post(["action": "revoke", "route": channel.incoming, "owner": channel.owner])
            }
            let prefix = "peer.invite." + ownerPub.pushBase64 + "."
            for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
                if let stored = value as? [String], stored.count >= 2 {
                    let route = String(slot.dropFirst(prefix.count))
                    try? await post(["action": "revoke", "route": route, "owner": stored[1]])
                }
                defaults.removeObject(forKey: slot)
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
        var migrated = [PhoneMembership]()
        var seenIDs = Set<PhoneMembership.ID>()
        for row in existing {
            if row.peer == oldPeer {
                let updated = PhoneMembership(
                    group: row.group, title: row.title, peer: newPeer, owned: row.owned,
                    generation: row.generation, state: row.state, viaLink: row.viaLink
                )
                profiles.migrate(row, local: localPub, to: updated, newLocal: localPub)
                if seenIDs.insert(updated.id).inserted { migrated.append(updated) }
            } else if seenIDs.insert(row.id).inserted {
                migrated.append(row)
            }
        }
        replaceRows(migrated, key: localKey)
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
        var targetIDs = Set(targetRows.map(\.id))
        for row in moving {
            profiles.migrate(row, local: legacyPub, to: row, newLocal: currentPub)
            if targetIDs.insert(row.id).inserted { targetRows.append(row) }
        }
        replaceRows(targetRows, key: currentKey)
        replaceRows(staying, key: legacyKey)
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
        guard let key = identity() else { return }
        let items = contacts()
        var lists = items.lists
        let members = items.phones.filter(selection.contains)
        lists[name] = members.isEmpty ? nil : members
        defaults.set(lists, forKey: scope(key) + "lists")
    }

    func rename(_ peer: Data, to name: String) {
        guard let key = localKey(for: peer), peers(key).contains(peer) else { return }
        defaults.set(name, forKey: scope(key) + peer.pushBase64)
        groupChanges.send()
    }

    func unpair(_ peer: Data) {
        guard let key = localKey(for: peer), peers(key).contains(peer) else { return }
        registration?.cancel()
        discardGroups(with: peer, key: key)
        defaults.removeObject(forKey: "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
        defaults.removeObject(forKey: scope(key) + peer.pushBase64)
        defaults.removeObject(forKey: driveEmailKey(owner: key.publicKey.rawRepresentation, peer: peer))
        defaults.removeObject(forKey: driveAnnouncedKey(owner: key.publicKey.rawRepresentation, peer: peer))
        defaults.set(contacts().lists, forKey: scope(key) + "lists")
        guard let channel = try? PeerChannel(local: key, peer: peer) else { return }
        if let token { defaults.removeObject(forKey: stamp(token, channel)) }
        Task {
            do { try await post(["action": "revoke", "route": channel.incoming, "owner": channel.owner]) }
            catch { log.error("Unpaired locally. The remote registration will expire.") }
        }
    }

    private func stamp(_ token: String, _ channel: PeerChannel) -> String {
        "peer.registration." + Data(SHA256.hash(data: Data((token + channel.incoming).utf8))).pushBase64
    }

    private func registerChannel(_ channel: PeerChannel, token: String) async throws {
        let keyStamp = stamp(token, channel)
        guard defaults.double(forKey: keyStamp) < Date().timeIntervalSince1970 - 86400 else { return }
        try await post(["action": "register", "token": token, "route": channel.incoming, "owner": channel.owner])
        defaults.set(Date().timeIntervalSince1970, forKey: keyStamp)
        log.info("Peer push route registered")
    }

    func refresh() {
        PhoneMedia.shared.refresh()
        registration?.cancel()
        guard let token, let current = identity() else { return }
        let legacy = legacyIdentity()
        registration = Task {
            // 1. Register routes for all peers under the active key.
            for peer in deliveryPeers(current) {
                guard !Task.isCancelled, self.token == token, identity()?.publicKey.rawRepresentation == current.publicKey.rawRepresentation else { return }
                do {
                    try await registerChannel(try PeerChannel(local: current, peer: peer), token: token)
                } catch is CancellationError { return }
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
                        try await registerChannel(oldChannel, token: token)
                        // Pre-register the incoming v2 route so the peer's FPK2 ack lands immediately.
                        try await registerChannel(nextChannel, token: token)
                        let sentKey = "peer.rotate.sent." + peer.pushBase64
                        let now = Date().timeIntervalSince1970
                        if defaults.double(forKey: sentKey) < now - 21_600 {
                            let packet = try PeerKeyRotate.create(oldKey: legacy, newKey: current, peer: peer)
                            let box = try oldChannel.sealBytes(packet)
                            try await postSilent(route: oldChannel.destination, box: box)
                            defaults.set(now, forKey: sentKey)
                        }
                    } catch is CancellationError { return }
                    catch { log.error("Peer key rotation probe deferred") }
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
                    if let nextChannel = try? PeerChannel(local: key, peer: rotate.newPublicKey),
                       let ackBytes = try? PeerKeyRotate.encodeAck(oldPublicKey: peer, id: rotate.id),
                       let ackBox = try? nextChannel.sealBytes(ackBytes) {
                        let fcmToken = self.token
                        Task {
                            if let fcmToken {
                                try? await self.post(["action": "register", "token": fcmToken, "route": nextChannel.incoming, "owner": nextChannel.owner])
                            }
                            try? await self.postSilent(route: nextChannel.destination, box: ackBox)
                            try? await self.post(["action": "revoke", "route": channel.incoming, "owner": channel.owner])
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
                    if !hadEmail {
                        Task { await self.announceDriveInfoToPeers(force: true) }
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
                // Only acknowledge a decoded tap or media hint. A background callback may
                // already have handled this same push, so do this before the replay check.
                if let deliveredIdentifier, UIApplication.shared.applicationState == .active,
                   isTapSignal || signal?.action.isMedia == true {
                    UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [deliveredIdentifier])
                }
                let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
                guard recordReplayID(id, historyKey: history, now: Int64(now)) else { return .noData }
                let effect: GroupEffect?
                if let signal {
                    let isPaired = peers(key).contains(peer)
                    guard let update = applyGroup(signal, peer: peer, key: key, allowPreemptiveRemove: isPaired) else { return .noData }
                    effect = update
                } else {
                    effect = nil
                }
                if let effect { await sendReplies(effect, key: key) }

                let isBackground = UIApplication.shared.applicationState == .background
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

    private func recordReplayID(_ id: String, historyKey: String, now: Int64) -> Bool {
        let cutoff = now - 86_400
        let storedHistory = defaults.dictionary(forKey: historyKey) as? [String: Int64] ?? [:]
        var activeHistory = storedHistory.filter { $0.value >= cutoff }
        let legacyIds = defaults.stringArray(forKey: historyKey) ?? []
        guard activeHistory[id] == nil, !legacyIds.contains(id) else { return false }
        activeHistory[id] = now
        if activeHistory.count > 4096 {
            let keep = activeHistory.sorted { $0.value > $1.value }.prefix(4096)
            activeHistory = Dictionary(uniqueKeysWithValues: keep.map { ($0.key, $0.value) })
        }
        defaults.set(activeHistory, forKey: historyKey)
        return true
    }
}
