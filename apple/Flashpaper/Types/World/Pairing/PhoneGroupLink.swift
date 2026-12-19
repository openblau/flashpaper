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
              offer.title == normalizeGroupTitle(offer.title) else { throw PushError.invalid }
        self.owner = owner
        self.offer = offer
        bytes = try owner + offer.encode()
    }

    init(_ text: String, now: Int64) throws {
        guard text.utf8.count <= 1024, let separator = text.firstIndex(of: "#") else { throw PushError.invalid }
        let path = text[..<separator].prefix { $0 != "?" }
        let token = text[text.index(after: separator)...]
        guard path == Self.landing || path == Self.landing + "invite" || text.hasPrefix(Self.app),
              (115...259).contains(token.utf8.count), let raw = Data(pushBase64: String(token)),
              raw.count > 85 else { throw PushError.invalid }
        let signal = try GroupSignal.decode(Data(raw.dropFirst(32)), now: now / 1000)
        guard signal.generation > now - 86_400_000 else { throw PushError.invalid }
        try self.init(owner: raw.prefix(32), offer: signal)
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
        // Rolling-upgrade compatibility: accept legacy 151-char v1 boxes from un-updated clients
        // while always emitting the 215-char ephemeral + HMAC possession-proof box on send.
        if box.utf8.count == 151 {
            guard let raw = Data(pushBase64: box), raw.count == 113 else { throw PushError.invalid }
            let peer = Data(raw.prefix(32))
            guard peer != owner, peer.contains(where: { $0 != 0 }) else { throw PushError.invalid }
            let bytes = try PeerChannel(local: key, peer: peer).decrypt(Data(raw.dropFirst(32)).pushBase64)
            let join = try GroupSignal.decode(bytes, now: now / 1000)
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
        let join = try GroupSignal.decode(Data(plain.dropFirst(32).prefix(53)), now: now / 1000)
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

extension PeerPush {
    private var linkTime: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    private func ownedRecord(_ group: UUID, in groups: [CKRecord]? = Current.cloudKitGroupsSubject.value) -> CKRecord? {
        groups?.first {
            $0.isOwnedByCurrentUser && UUID(uuidString: $0.recordID.recordName) == group
        }
    }

    private func linkPrefix(_ owner: Data) -> String { "peer.invite." + owner.pushBase64 + "." }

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
        guard identity()?.publicKey.rawRepresentation == owner, ownedRecord(group) != nil else { throw PushError.invalid }
        saveLink(link, credential: credential, now: linkTime)
        let admin = ProfileName.sender(Current.cloudKitUserSubject.value?[UserAliasKey.name] as? String)
            ?? ProfileName.cachedSender()
        return link.sharingURL(admin: admin)
    }

    func saveLink(_ link: PhoneGroupLink, credential: String, now: Int64) {
        let prefix = linkPrefix(link.owner)
        for (name, value) in defaults.dictionaryRepresentation() where name.hasPrefix(prefix) {
            guard let stored = value as? [String], let text = stored.first,
                  (try? PhoneGroupLink(text, now: now)) != nil else {
                if let stored = value as? [String], stored.count >= 2 {
                    let expiredRoute = String(name.dropFirst(prefix.count))
                    let expiredCred = stored[1]
                    Task { try? await self.post(["action": "revoke", "route": expiredRoute, "owner": expiredCred]) }
                }
                defaults.removeObject(forKey: name)
                continue
            }
        }
        let generationSlot = "peer.invite.generation." + link.owner.pushBase64 + "." + link.offer.group.uuidString
        let previous = Int64(defaults.double(forKey: generationSlot))
        defaults.set(max(previous, link.offer.generation), forKey: generationSlot)
        defaults.set([link.url.absoluteString, credential], forKey: prefix + link.route)
    }

    func revokeLinks(for group: UUID, owner: Data) {
        let prefix = linkPrefix(owner)
        let now = linkTime
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let stored = value as? [String], stored.count >= 2 else { continue }
            if let link = try? PhoneGroupLink(stored[0], now: now), link.offer.group != group { continue }
            let route = String(slot.dropFirst(prefix.count))
            let credential = stored[1]
            defaults.removeObject(forKey: slot)
            Task { try? await self.post(["action": "revoke", "route": route, "owner": credential]) }
        }
    }

    func joinLink(_ text: String) async throws {
        let link = try PhoneGroupLink(text, now: linkTime)
        guard let key = identity(), let token else { throw PushError.unavailable }
        let waiting = link.membership(peer: link.owner, owned: false)
        let channel = try PeerChannel(local: key, peer: link.owner)
        let box = try link.request(using: key)
        try await post(["action": "register", "token": token, "route": channel.incoming, "owner": channel.owner])
        guard identity()?.publicKey.rawRepresentation == key.publicKey.rawRepresentation else { throw PushError.invalid }
        let old = rows(key).first { $0.id == waiting.id }
        if let old, old.state == .member { return }
        guard old == waiting || (old?.generation ?? 0) < waiting.generation else { throw PushError.invalid }
        put(waiting, key: key)
        do {
            try await post(["action": "group", "route": link.route, "box": box])
        } catch {
            // The owner may already have consumed this link but its confirmation was lost.
            if old == waiting { return try await joinGroup(waiting) }
            if rows(key).contains(waiting) {
                if let old { put(old, key: key) } else { removePendingLink(waiting, key: key) }
            }
            throw error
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
        guard let stored = defaults.stringArray(forKey: slot), stored.count >= 2 else { return .unknown }
        guard let link = try? PhoneGroupLink(stored[0], now: now), link.route == route else {
            defaults.removeObject(forKey: slot)
            return .ignored
        }
        guard let peer = try? link.claimant(box, key: key, now: now) else { return .ignored }
        let entry = link.membership(peer: peer, owned: true)
        if let old = rows(key).first(where: { $0.id == entry.id }),
           old.state == .member || old.generation >= entry.generation { return .ignored }
        // An alert can be opened before CloudKit loads and disappear from Notification Center.
        // Keep one authenticated request per link alongside its URL and revocation credential.
        guard let groups else {
            if stored.count == 2 { defaults.set(stored + [box], forKey: slot) }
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
        for (slot, value) in defaults.dictionaryRepresentation() where slot.hasPrefix(prefix) {
            guard let stored = value as? [String], stored.count == 3 else { continue }
            requests[String(slot.dropFirst(prefix.count))] = stored[2]
        }
        return requests
    }

    func retryLinkRequests() async {
        guard Current.cloudKitGroupsSubject.value != nil, let key = identity() else { return }
        let owner = key.publicKey.rawRepresentation
        for (route, box) in pendingLinkRequests(for: owner) {
            guard identity()?.publicKey.rawRepresentation == owner else { return }
            _ = await redeemLink(route: route, box: box, key: key)
        }
    }

    func redeemLink(route: String, box: String, key: Curve25519.KeyAgreement.PrivateKey) async -> UIBackgroundFetchResult? {
        switch acceptLink(route: route, box: box, key: key, groups: Current.cloudKitGroupsSubject.value, now: linkTime) {
        case .unknown: return nil
        case .ignored: return .noData
        case let .joined(effect, credential):
            refresh()
            await sendReplies(effect, key: key)
            try? await post(["action": "revoke", "route": route, "owner": credential])
            return .newData
        }
    }
}
