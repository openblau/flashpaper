import CloudKit
import CryptoKit
import UIKit

/// Public phone key + FPG1 invite. The random invitation ID is a bearer secret.
/// Only its route digest reaches the relay. The redemption echoes the ID inside
/// an authenticated peer box, binding the first valid request to one phone.
nonisolated struct PhoneGroupLink {
    private static let landing = "https://flashpaper-app.web.app/join/"
    static let web = landing + "#"
    static let app = "com.joeblau.flashpaper.join://group/#"
    let owner: Data
    let offer: GroupSignal
    let bytes: Data

    var url: URL { URL(string: Self.web + bytes.pushBase64)! }
    var route: String { Data(SHA256.hash(data: bytes)).pushBase64 }

    // Only the public preview labels go before '#'. Keep stored links and app handoffs bare.
    func sharingURL(admin: String?) -> URL {
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        guard let title = offer.title.addingPercentEncoding(withAllowedCharacters: allowed) else { return url }
        var preview = Self.landing + "invite?group=" + title
        let name = FlashPreview(sender: ProfileName.sender(admin), type: 1).sender
        if !name.isEmpty, let value = name.addingPercentEncoding(withAllowedCharacters: allowed) {
            preview += "&admin=" + value
        }
        return URL(string: preview + "#" + bytes.pushBase64) ?? url
    }

    init(owner: Data, offer: GroupSignal) throws {
        guard owner.count == 32, offer.action == .invite, offer.generation / 1000 == offer.sentAt,
              offer.title == normalizeGroupTitle(offer.title),
              offer.title.utf8.count <= maxNormalizedGroupTitleBytes else { throw PushError.invalid }
        self.owner = owner
        self.offer = offer
        let encoded = try owner + offer.encode()
        guard encoded.count <= 194, encoded.pushBase64.utf8.count <= 259 else { throw PushError.invalid }
        bytes = encoded
    }

    /// `ownerMinted` is only for links this phone created and stored. Their generation came from this phone's
    /// monotonic counter, so a wall clock rolled back past the allowed skew must not make them look future-dated
    /// and get pruned or revoked (#85 C0136). Expiry still uses `now`.
    init(_ text: String, now: Int64, ownerMinted: Bool = false) throws {
        guard text.utf8.count <= 1024, let separator = text.firstIndex(of: "#") else { throw PushError.invalid }
        let path = text[..<separator].prefix { $0 != "?" }
        let token = text[text.index(after: separator)...]
        guard path == Self.landing || path == Self.landing + "invite" || text.hasPrefix(Self.app),
              (115...259).contains(token.utf8.count), let raw = Data(pushBase64: String(token)),
              (86...194).contains(raw.count) else { throw PushError.invalid }
        let body = Data(raw.dropFirst(32))
        let sent = body.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 5, as: Int64.self)) }
        let signal = try GroupSignal.decode(body, now: ownerMinted ? max(now / 1000, sent) : now / 1000)
        guard signal.generation > now - 86_400_000 else { throw PushError.invalid }
        try self.init(owner: raw.prefix(32), offer: signal)
        // The route digests the exact bytes. A pre-#85 title that only decodes after normalization would
        // route elsewhere, so such a link is rejected explicitly (#85 C0140).
        guard bytes == raw else { throw PushError.invalid }
    }

    private static let linkJoinInfo = Data("flashpaper/link-join/v1".utf8)
    private static let linkProofDomain = Data("flashpaper/link-proof/v1".utf8)

    func request(using key: Curve25519.KeyAgreement.PrivateKey) throws -> String {
        let channel = try PeerChannel(local: key, peer: owner)
        let join = GroupSignal(action: .join, group: offer.group, generation: offer.generation,
                               sentAt: offer.sentAt, id: offer.id)
        let ephemeral = Curve25519.KeyAgreement.PrivateKey()
        let ephemeralPub = ephemeral.publicKey.rawRepresentation
        let shared = try ephemeral.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: owner))
        let linkKey = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: owner,
            sharedInfo: Self.linkJoinInfo,
            outputByteCount: 32
        )
        let routeData = Data(route.utf8)
        let proof = Data(HMAC<SHA256>.authenticationCode(
            for: Self.linkProofDomain + routeData + ephemeralPub,
            using: channel.sendingKey
        ).prefix(16))
        let plaintext = key.publicKey.rawRepresentation + (try join.encode()) + proof
        let sealed = try ChaChaPoly.seal(plaintext, using: linkKey, authenticating: routeData).combined
        return (ephemeralPub + sealed).pushBase64
    }

    func claimant(_ box: String, key: Curve25519.KeyAgreement.PrivateKey, now: Int64) throws -> Data {
        guard key.publicKey.rawRepresentation == owner,
              offer.generation > now - 86_400_000 else { throw PushError.invalid }
        // The join echoes this owner-minted offer's sentAt; judge it by the owner's generation clock (#85 C0136).
        let joinClock = max(now, offer.generation) / 1000
        // Rolling-upgrade compatibility: accept legacy 151-char v1 boxes from un-updated clients
        // while always emitting the 215-char ephemeral + HMAC possession-proof box on send.
        if box.utf8.count == 151 {
            guard let raw = Data(pushBase64: box), raw.count == 113 else { throw PushError.invalid }
            let peer = Data(raw.prefix(32))
            guard peer != owner, peer.contains(where: { $0 != 0 }) else { throw PushError.invalid }
            let bytes = try PeerChannel(local: key, peer: peer).decrypt(Data(raw.dropFirst(32)).pushBase64)
            let join = try GroupSignal.decode(bytes, now: joinClock)
            guard join.action == .join, join.id == offer.id, join.sentAt == offer.sentAt,
                  join.generation == offer.generation, join.group == offer.group else { throw PushError.invalid }
            return peer
        }
        guard box.utf8.count == 215,
              let raw = Data(pushBase64: box), raw.count == 161 else { throw PushError.invalid }
        let ephemeralPub = Data(raw.prefix(32))
        let shared = try key.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: ephemeralPub))
        let linkKey = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: owner,
            sharedInfo: Self.linkJoinInfo,
            outputByteCount: 32
        )
        let routeData = Data(route.utf8)
        guard let sealedBox = try? ChaChaPoly.SealedBox(combined: Data(raw.dropFirst(32))),
              let plain = try? ChaChaPoly.open(sealedBox, using: linkKey, authenticating: routeData),
              plain.count == 101 else { throw PushError.invalid }
        let peer = Data(plain.prefix(32))
        guard peer != owner, peer.contains(where: { $0 != 0 }) else { throw PushError.invalid }
        let join = try GroupSignal.decode(Data(plain.dropFirst(32).prefix(53)), now: joinClock)
        guard join.action == .join, join.id == offer.id, join.sentAt == offer.sentAt, join.generation == offer.generation,
              join.group == offer.group else { throw PushError.invalid }
        let channel = try PeerChannel(local: key, peer: peer)
        let expectedProof = Data(HMAC<SHA256>.authenticationCode(
            for: Self.linkProofDomain + routeData + ephemeralPub,
            using: channel.receivingKey
        ).prefix(16))
        guard Data(plain.suffix(16)) == expectedProof else { throw PushError.invalid }
        return peer
    }

    func membership(peer: Data, owned: Bool) -> PhoneMembership {
        PhoneMembership(group: offer.group, title: offer.title, peer: peer, owned: owned,
                        generation: offer.generation, state: owned ? .invited : .joining, viaLink: true)
    }
}

nonisolated enum PeerDataProtection {
    static let writingOption: Data.WritingOptions = .completeFileProtectionUntilFirstUserAuthentication
    static let fileProtection: FileProtectionType = .completeUntilFirstUserAuthentication

    /// Every protected write reports what it applied. The simulator never reports a file's
    /// protection class back, so tests audit these events instead of reading attributes.
    enum Event: Equatable, @unchecked Sendable {
        case write(URL, Data.WritingOptions)
        case protect(URL, FileProtectionType)
    }

    typealias Audit = @Sendable (Event) -> Void
}

nonisolated struct PeerCredentialStore: Sendable {
    static let shared = PeerCredentialStore()

    let directory: URL
    private let audit: PeerDataProtection.Audit?

    init(directory: URL? = nil, audit: PeerDataProtection.Audit? = nil) {
        self.directory = directory ?? URL.applicationSupportDirectory.appendingPathComponent("peer-credentials", isDirectory: true)
        self.audit = audit
    }

    private func url(for account: String) -> URL {
        directory.appendingPathComponent(Data(SHA256.hash(data: Data(account.utf8))).pushBase64)
    }

    func read(_ account: String) -> [String]? {
        guard let data = try? Data(contentsOf: url(for: account)) else { return nil }
        return try? JSONDecoder().decode([String].self, from: data)
    }

    func write(_ values: [String], for account: String) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var protectedDirectory = directory
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try? protectedDirectory.setResourceValues(flags)
        if (try? FileManager.default.setAttributes(
            [.protectionKey: PeerDataProtection.fileProtection],
            ofItemAtPath: directory.path
        )) != nil {
            audit?(.protect(directory, PeerDataProtection.fileProtection))
        }
        let options: Data.WritingOptions = [.atomic, PeerDataProtection.writingOption]
        try JSONEncoder().encode(values).write(to: url(for: account), options: options)
        audit?(.write(url(for: account), options))
    }

    func remove(_ account: String) {
        try? FileManager.default.removeItem(at: url(for: account))
    }
}

extension PeerPush {
    private var linkTime: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    private func ownedRecord(_ group: UUID, in groups: [CKRecord]? = Current.cloudKitGroupsSubject.value) -> CKRecord? {
        groups?.first {
            $0.isOwnedByCurrentUser && UUID(uuidString: $0.recordID.recordName) == group
        }
    }

    private func linkPrefix(_ owner: Data) -> String { "peer.invite." + owner.pushBase64 + "." }

    func storedCredential(for slot: String) -> [String]? {
        if let stored = credentials.read(slot) { return stored }
        guard let legacy = defaults.stringArray(forKey: slot) else { return nil }
        if let _ = try? credentials.write(legacy, for: slot) {
            defaults.set(true, forKey: slot)
        }
        return legacy
    }

    func saveCredential(_ stored: [String], for slot: String) throws {
        try credentials.write(stored, for: slot)
        defaults.set(true, forKey: slot)
    }

    func removeCredential(for slot: String) {
        credentials.remove(slot)
        defaults.removeObject(forKey: slot)
    }

    static let pendingLinkJoinPrefix = "peer.link.join."

    private func pendingLinkJoinSlot(for row: PhoneMembership, key: Curve25519.KeyAgreement.PrivateKey) -> String {
        Self.pendingLinkJoinPrefix + key.publicKey.rawRepresentation.pushBase64 + "." + row.group.uuidString + "." + row.peer.pushBase64
    }

    func savePendingLinkJoin(route: String, box: String, link: PhoneGroupLink? = nil, for row: PhoneMembership,
                             key: Curve25519.KeyAgreement.PrivateKey) {
        try? saveCredential([String(row.generation), route, box] + (link.map { [$0.url.absoluteString] } ?? []),
                            for: pendingLinkJoinSlot(for: row, key: key))
    }

    /// The link itself, so a join that could not reach the group's room can try it again.
    func pendingLink(for row: PhoneMembership, key: Curve25519.KeyAgreement.PrivateKey) -> PhoneGroupLink? {
        guard let stored = storedCredential(for: pendingLinkJoinSlot(for: row, key: key)), stored.count == 4,
              Int64(stored[0]) == row.generation else { return nil }
        return try? PhoneGroupLink(stored[3], now: linkTime)
    }

    func pendingLinkJoin(for row: PhoneMembership, key: Curve25519.KeyAgreement.PrivateKey) -> (route: String, box: String)? {
        guard let stored = storedCredential(for: pendingLinkJoinSlot(for: row, key: key)),
              (3...4).contains(stored.count), Int64(stored[0]) == row.generation else { return nil }
        return (stored[1], stored[2])
    }

    func clearPendingLinkJoin(for row: PhoneMembership, key: Curve25519.KeyAgreement.PrivateKey) {
        removeCredential(for: pendingLinkJoinSlot(for: row, key: key))
    }

    func clearPendingLinkJoins(with peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        let prefix = Self.pendingLinkJoinPrefix + key.publicKey.rawRepresentation.pushBase64 + "."
        let suffix = "." + peer.pushBase64
        for slot in defaults.dictionaryRepresentation().keys where slot.hasPrefix(prefix) && slot.hasSuffix(suffix) {
            removeCredential(for: slot)
        }
    }

    private func storedLinks(of owner: Data) -> [(slot: String, link: PhoneGroupLink)] {
        let prefix = linkPrefix(owner)
        let now = linkTime
        return defaults.dictionaryRepresentation().keys.compactMap { slot in
            guard slot.hasPrefix(prefix), let text = storedCredential(for: slot)?.first,
                  let link = try? PhoneGroupLink(text, now: now, ownerMinted: true) else { return nil }
            return (slot, link)
        }
    }

    func storedLinkGroupIDs(for owner: Data) -> Set<UUID> { Set(storedLinks(of: owner).map(\.link.offer.group)) }

    func storedLinks(for group: UUID) -> [PhoneGroupLink] {
        activeIdentities().flatMap { storedLinks(of: $0.publicKey.rawRepresentation) }.map(\.link).filter { $0.offer.group == group }
    }

    /// Somebody joined with this link through the group's room, which also deleted its push route.
    func burnLink(group: UUID, generation: Int64) {
        for key in activeIdentities() {
            for (slot, link) in storedLinks(of: key.publicKey.rawRepresentation)
                where link.offer.group == group && link.offer.generation == generation {
                removeCredential(for: slot)
            }
        }
    }

    /// The relay accepts 90 requests a minute from one phone. This leaves room for everything else it sends.
    static let maximumBatchLinks = 20

    /// Creates one single-use link for each person. A failure keeps and returns the links that already exist.
    func createLinks(for record: CKRecord, count: Int) async throws -> [URL] {
        try await Self.collectLinks(count: count) { try await self.createLink(for: record) }
    }

    static func collectLinks(count: Int, create: () async throws -> URL) async throws -> [URL] {
        var links = [URL]()
        for _ in 0 ..< min(max(count, 1), maximumBatchLinks) {
            do { links.append(try await create()) } catch {
                if links.isEmpty || error is CancellationError { throw error }
                break
            }
        }
        return links
    }

    /// Invites every phone and returns those that could not be reached, so one failure never blocks the rest.
    func invitePhones(to group: UUID, peers: [Data]) async -> [Data] {
        var failed = [Data]()
        for peer in peers {
            do { try await invitePhone(to: group, peer: peer) } catch { failed.append(peer) }
        }
        return failed
    }

    func createLink(for record: CKRecord) async throws -> URL {
        guard let key = identity(), let token, let group = UUID(uuidString: record.recordID.recordName),
              let saved = ownedRecord(group), saved.recordID == record.recordID else { throw PushError.unavailable }
        let owner = key.publicKey.rawRepresentation
        let generation = nextInvitationGeneration(for: group, key: key, now: linkTime)
        let name = normalizeGroupTitle(saved[GroupKey.name] as? String)
        let offer = GroupSignal(action: .invite, group: group, generation: generation,
                                title: name, sentAt: generation / 1000)
        let link = try PhoneGroupLink(owner: owner, offer: offer)
        let credential = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0).pushBase64 }
        try await post(["action": "register", "token": token, "route": link.route, "owner": credential])
        guard identity()?.publicKey.rawRepresentation == owner, ownedRecord(group) != nil else {
            await revokeRoute(link.route, owner: credential)
            throw PushError.invalid
        }
        try saveLink(link, credential: credential, now: linkTime)
        await rooms.prepare(link)
        let admin = ProfileName.sender(Current.cloudKitUserSubject.value?[UserAliasKey.name] as? String)
            ?? ProfileName.cachedSender()
        return link.sharingURL(admin: admin)
    }

    func saveLink(_ link: PhoneGroupLink, credential: String, now: Int64) throws {
        let prefix = linkPrefix(link.owner)
        for (name, _) in defaults.dictionaryRepresentation() where name.hasPrefix(prefix) {
            guard let stored = storedCredential(for: name), let text = stored.first,
                  (try? PhoneGroupLink(text, now: now, ownerMinted: true)) != nil else {
                if let stored = storedCredential(for: name), stored.count >= 2 {
                    let expiredRoute = String(name.dropFirst(prefix.count))
                    let expiredCred = stored[1]
                    Task { await self.revokeRoute(expiredRoute, owner: expiredCred) }
                }
                removeCredential(for: name)
                continue
            }
        }
        let generationSlot = "peer.invite.generation." + link.owner.pushBase64 + "." + link.offer.group.uuidString
        let previous = (defaults.object(forKey: generationSlot) as? NSNumber)?.int64Value ?? 0
        defaults.set(NSNumber(value: max(previous, link.offer.generation)), forKey: generationSlot)
        try saveCredential([link.url.absoluteString, credential], for: prefix + link.route)
    }

    func revokeLinks(for group: UUID, owner: Data) {
        let prefix = linkPrefix(owner)
        let now = linkTime
        for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let stored = storedCredential(for: slot), stored.count >= 2 else { continue }
            if let link = try? PhoneGroupLink(stored[0], now: now, ownerMinted: true), link.offer.group != group { continue }
            let route = String(slot.dropFirst(prefix.count))
            let credential = stored[1]
            removeCredential(for: slot)
            Task { await self.revokeRoute(route, owner: credential) }
        }
    }

    func joinLink(_ text: String) async throws {
        let link = try PhoneGroupLink(text, now: linkTime)
        guard let key = identity(), let token else { throw PushError.unavailable }
        let waiting = link.membership(peer: link.owner, owned: false)
        if rows(key).contains(where: { $0.id == waiting.id && $0.state == .member }) { return }
        if await rooms.join(link) { return }
        let channel = try PeerChannel(local: key, peer: link.owner)
        let box = try link.request(using: key)
        try await post(["action": "register", "token": token, "route": channel.incoming, "owner": channel.owner])
        guard identity()?.publicKey.rawRepresentation == key.publicKey.rawRepresentation else {
            await revokeRoute(channel.incoming, owner: channel.owner)
            throw PushError.invalid
        }
        let old = rows(key).first { $0.id == waiting.id }
        if let old, old.state == .member { return }
        guard old == waiting || (old?.generation ?? 0) < waiting.generation else { throw PushError.invalid }
        put(waiting, key: key)
        savePendingLinkJoin(route: link.route, box: box, link: link, for: waiting, key: key)
        do {
            try await post(["action": "group", "route": link.route, "box": box])
        } catch is CancellationError {
            throw CancellationError()
        } catch PushError.rejected(404) {
            // The room may have admitted this phone and deleted the route while its replies got lost.
            if await rooms.join(link) { return }
            // Definitive pre-delivery 404 means link.route was revoked or already claimed (F178).
            clearPendingLinkJoin(for: waiting, key: key)
            if old != waiting {
                if let old {
                    put(old, key: key)
                } else {
                    replaceRows(rows(key).filter { !($0.id == waiting.id && $0.generation == waiting.generation) }, key: key)
                }
                revokeRouteIfUnused(for: link.owner, key: key)
                throw PushError.rejected(404)
            }
            return try await joinGroup(waiting, tryPendingLink: false)
        } catch {
            // An ambiguous response cannot prove that the owner did not consume the link, even when an
            // older invite or tombstone existed (F083). Keep the joining row and pending link payload;
            // the owner confirms this generation, and direct-route/retry can finish the join.
            return try await joinGroup(waiting, tryPendingLink: false)
        }
    }

    enum LinkResult {
        case unknown, ignored
        case joined(GroupEffect, credential: String)
    }

    // Keep validation, membership and consumption on the main actor without a suspension.
    func acceptLink(route: String, box: String, key: Curve25519.KeyAgreement.PrivateKey,
                    groups: [CKRecord]?, now: Int64) -> LinkResult {
        let slot = linkPrefix(key.publicKey.rawRepresentation) + route
        guard let stored = storedCredential(for: slot), stored.count >= 2 else { return .unknown }
        guard let link = try? PhoneGroupLink(stored[0], now: now, ownerMinted: true), link.route == route else {
            removeCredential(for: slot)
            return .ignored
        }
        guard let peer = try? link.claimant(box, key: key, now: now) else { return .ignored }
        let entry = link.membership(peer: peer, owned: true)
        if let old = rows(key).first(where: { $0.id == entry.id }),
           old.state == .member || old.generation >= entry.generation { return .ignored }
        // An alert can be opened before CloudKit loads and disappear from Notification Center.
        // Keep one authenticated request per link alongside its URL and revocation credential.
        guard let groups else {
            if stored.count == 2 { try? saveCredential(stored + [box], for: slot) }
            return .ignored
        }
        guard ownedRecord(entry.group, in: groups) != nil,
              let effect = GroupEffect.apply(entry.signal(.join), from: peer, rows: [entry], now: now),
              put(effect.entry, key: key, consumedInvite: slot) else { return .ignored }
        return .joined(effect, credential: stored[1])
    }

    func pendingLinkRequests(for owner: Data) -> [String: String] {
        let prefix = linkPrefix(owner)
        var requests = [String: String]()
        for (slot, _) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let stored = storedCredential(for: slot), stored.count == 3 else { continue }
            requests[String(slot.dropFirst(prefix.count))] = stored[2]
        }
        return requests
    }

    func retryLinkRequests() async {
        guard Current.cloudKitGroupsSubject.value != nil else { return }
        for key in activeIdentities() {
            let owner = key.publicKey.rawRepresentation
            for (route, box) in pendingLinkRequests(for: owner) {
                guard activeIdentities().contains(where: { $0.publicKey.rawRepresentation == owner }) else { return }
                _ = await redeemLink(route: route, box: box, key: key)
            }
        }
    }

    func redeemLink(route: String, box: String, key: Curve25519.KeyAgreement.PrivateKey) async -> UIBackgroundFetchResult? {
        let link = storedCredential(for: linkPrefix(key.publicKey.rawRepresentation) + route)?.first
            .flatMap { try? PhoneGroupLink($0, now: linkTime, ownerMinted: true) }
        switch acceptLink(route: route, box: box, key: key, groups: Current.cloudKitGroupsSubject.value, now: linkTime) {
        case .unknown: return nil
        case .ignored: return .noData
        case let .joined(effect, credential):
            if let link { rooms.linkUsed(link) }
            refresh()
            await sendReplies(effect, key: key)
            await revokeRoute(route, owner: credential)
            return .newData
        }
    }
}
