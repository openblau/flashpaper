// PhoneProfiles.swift

import CloudKit
import CryptoKit
import ImageIO
import UIKit

nonisolated enum PhoneProfileUpdate: Equatable, Sendable {
    /// Authenticated explicit `FPD3` profile snapshot; supersedes cached state in arrival order
    /// (never locked out by backward wall-clock jumps) and may intentionally clear name or photo (F169, F175).
    case explicit(PhoneProfile)
    /// Legacy partial metadata hint (`FPD0` displayName or `FPG1 .sendMedia` preview);
    /// fills missing fields only when no explicit `FPD3` profile exists and never wipes a cached JPEG (F169).
    case hint(name: String?, jpeg: Data? = nil)
}

nonisolated struct PhoneProfile: Codable, Equatable, Sendable {
    let name: String?
    let jpeg: Data?
    let sent: Int64

    init(name: String?, jpeg: Data? = nil, sent: Int64 = 0) {
        self.name = ProfileName.sender(FlashPreview(sender: name, type: 1).sender)
        self.jpeg = jpeg.flatMap(Self.validated)
        self.sent = sent
    }

    private init(sanitizedName: String?, sanitizedJPEG: Data?, sent: Int64) {
        self.name = sanitizedName
        self.jpeg = sanitizedJPEG
        self.sent = sent
    }

    init?(payload: Data, sent: Int64) {
        guard let length = payload.first.map(Int.init), length <= 109,
              (1 + length ... 1 + length + 32_768).contains(payload.count),
              let name = String(data: payload.dropFirst().prefix(length), encoding: .utf8) else { return nil }
        self.init(name: name, jpeg: Data(payload.dropFirst(1 + length)), sent: sent)
    }

    private static func validated(_ data: Data) -> Data? {
        guard (1...32_768).contains(data.count),
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetType(source) as String? == "public.jpeg",
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
              let width = info[kCGImagePropertyPixelWidth as String] as? Int, (1...512).contains(width),
              let height = info[kCGImagePropertyPixelHeight as String] as? Int, (1...512).contains(height),
              let cgImage = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
        // Re-encode via ImageIO without source EXIF/metadata so untrusted peer JPEGs are sanitized.
        let clean = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(clean, "public.jpeg" as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, cgImage, [kCGImageDestinationLossyCompressionQuality: 0.8] as CFDictionary)
        guard CGImageDestinationFinalize(dest), (1...32_768).contains(clean.length) else { return nil }
        return clean as Data
    }

    var payload: Data {
        let name = Data((name ?? "").utf8)
        return Data([UInt8(name.count)]) + name + (jpeg ?? Data())
    }

    var portrait: GroupMemberGrid.Portrait {
        .init(name: name, photo: jpeg.flatMap { UIImage(data: $0) })
    }

    /// Merges an explicit `FPD3` profile or legacy metadata hint against cached state without
    /// relying on monotonic sender wall clocks (F169, F175).
    static func applying(_ update: PhoneProfileUpdate, to old: Self?) -> Self? {
        switch update {
        case let .explicit(profile):
            let explicitSent = profile.sent > 0 ? profile.sent : 1
            let candidate = Self(sanitizedName: profile.name, sanitizedJPEG: profile.jpeg, sent: explicitSent)
            guard let old else { return candidate }
            if old.sent > 0 && old.name == candidate.name && old.jpeg == candidate.jpeg {
                return nil
            }
            return candidate
        case let .hint(rawName, rawJPEG):
            let hint = Self(name: rawName, jpeg: rawJPEG, sent: 0)
            return hint.mergingHint(old)
        }
    }

    private func mergingHint(_ old: Self?) -> Self? {
        guard name != nil || jpeg != nil else { return nil }
        guard let old else {
            return Self(sanitizedName: name, sanitizedJPEG: jpeg, sent: 0)
        }
        // Never overwrite an explicit FPD3 profile (or its cached avatar JPEG) with a legacy hint (F169).
        guard old.sent == 0 else { return nil }
        let next = Self(sanitizedName: old.name ?? name, sanitizedJPEG: old.jpeg ?? jpeg, sent: 0)
        return next.name == old.name && next.jpeg == old.jpeg ? nil : next
    }

    // Older phones can supply a name or photo on a direct flash. A legacy hint
    // must never replace an explicit FPD3 profile, while authenticated explicit FPD3
    // profiles always apply in arrival order even across wall-clock rollbacks (F169, F175).
    func merging(_ old: Self?) -> Self? {
        if sent > 0 {
            return Self.applying(.explicit(self), to: old)
        }
        return mergingHint(old)
    }
}

/// Shared cache-file identity used by both `PhoneProfileCache` and `PhoneGroups.store` so
/// mutable group titles never trigger profile/roster cache eviction (F077).
nonisolated struct ProfileCacheKey: Hashable, Sendable {
    let local: Data
    let cameraID: String
    let owned: Bool
    let generation: Int64

    init(row: PhoneMembership, local: Data) {
        self.local = local
        self.cameraID = row.cameraID
        self.owned = row.owned
        self.generation = row.generation
    }

    var fileName: String {
        let key = "\(local.pushBase64).\(cameraID).\(owned).\(generation)"
        return Data(SHA256.hash(data: Data(key.utf8))).pushBase64
    }
}

// Keep profile bytes out of membership equality and out of account backups.
struct PhoneProfileCache {
    var directory = URL.cachesDirectory.appendingPathComponent("phone-profiles", isDirectory: true)

    private func url(_ row: PhoneMembership, local: Data) -> URL {
        url(for: ProfileCacheKey(row: row, local: local))
    }

    private func url(for key: ProfileCacheKey) -> URL {
        directory.appendingPathComponent(key.fileName)
    }

    func read(_ row: PhoneMembership, local: Data) -> PhoneProfile? {
        guard row.state == .member, let bytes = try? Data(contentsOf: url(row, local: local)) else { return nil }
        return try? PropertyListDecoder().decode(PhoneProfile.self, from: bytes)
    }

    func update(_ update: PhoneProfileUpdate, row: PhoneMembership, local: Data) -> Bool {
        guard row.state == .member else { return false }
        let old = read(row, local: local)
        guard let next = PhoneProfile.applying(update, to: old) else { return false }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try PropertyListEncoder().encode(next).write(to: url(row, local: local),
                options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return next.name != old?.name || next.jpeg != old?.jpeg
        } catch { return false }
    }

    func update(_ profile: PhoneProfile, row: PhoneMembership, local: Data) -> Bool {
        guard row.state == .member else { return false }
        let old = read(row, local: local)
        guard let next = profile.merging(old) else { return false }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try PropertyListEncoder().encode(next).write(to: url(row, local: local),
                options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return next.name != old?.name || next.jpeg != old?.jpeg
        } catch { return false }
    }

    func roster(_ row: PhoneMembership, local: Data) -> PhoneRoster? {
        guard !row.owned, row.state == .member,
              let data = try? Data(contentsOf: url(row, local: local).appendingPathExtension("roster")) else { return nil }
        return try? PropertyListDecoder().decode(PhoneRoster.self, from: data)
    }

    func update(_ next: PhoneRoster, row: PhoneMembership, local: Data) -> Bool {
        guard !row.owned, row.state == .member else { return false }
        let old = roster(row, local: local)
        // Accept authenticated FPD3 rosters in arrival order rather than gating on sender wall clocks (F175).
        if let old, next.showMembers == old.showMembers && next.people == old.people {
            return false
        }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try PropertyListEncoder().encode(next).write(to: url(row, local: local).appendingPathExtension("roster"),
                options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return next.showMembers != old?.showMembers || next.people != old?.people
        } catch { return false }
    }

    func picture(_ row: PhoneMembership, local: Data) -> Data? {
        guard !row.owned, row.state == .member else { return nil }
        return try? Data(contentsOf: url(row, local: local).appendingPathExtension("picture"))
    }

    /// `picture` must already be a sanitized `PhoneGroupPicture`.
    func update(picture: Data, row: PhoneMembership, local: Data) -> Bool {
        guard !row.owned, row.state == .member, self.picture(row, local: local) != picture else { return false }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try picture.write(to: url(row, local: local).appendingPathExtension("picture"),
                              options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return true
        } catch { return false }
    }

    func migrate(_ row: PhoneMembership, local: Data, to updated: PhoneMembership, newLocal: Data) {
        guard url(row, local: local) != url(updated, local: newLocal) else { return }
        if let profile = read(row, local: local) {
            _ = update(profile, row: updated, local: newLocal)
        }
        if let snapshot = roster(row, local: local) {
            _ = update(snapshot, row: updated, local: newLocal)
        }
        if let picture = picture(row, local: local) {
            _ = update(picture: picture, row: updated, local: newLocal)
        }
        remove(row, local: local)
    }

    func remove(_ row: PhoneMembership, local: Data) {
        remove(key: ProfileCacheKey(row: row, local: local))
    }

    func remove(key: ProfileCacheKey) {
        let base = url(for: key)
        try? FileManager.default.removeItem(at: base)
        try? FileManager.default.removeItem(at: base.appendingPathExtension("roster"))
        try? FileManager.default.removeItem(at: base.appendingPathExtension("picture"))
    }
}

extension PeerPush {
    func profile(for row: PhoneMembership) -> PhoneProfile? {
        guard let local = localKey(for: row)?.publicKey.rawRepresentation else { return nil }
        let direct = profiles.read(row, local: local)
        guard !row.owned, direct?.jpeg == nil || direct?.name == nil,
              let owner = profiles.roster(row, local: local)?.people.first else { return direct }
        return PhoneProfile(name: direct?.name ?? owner.name, jpeg: direct?.jpeg ?? owner.jpeg)
    }

    // Resolve by row, not peer: a peer paired under both identities can hold a row only under legacy.
    func roster(for row: PhoneMembership) -> PhoneRoster? {
        guard let local = localKey(for: row)?.publicKey.rawRepresentation else { return nil }
        return profiles.roster(row, local: local)
    }

    /// The picture the owner chose for a joined group. A member grid is drawn from the roster instead.
    func groupPicture(for row: PhoneMembership) -> UIImage? {
        guard let local = localKey(for: row)?.publicKey.rawRepresentation,
              profiles.roster(row, local: local)?.showMembers != true else { return nil }
        return profiles.picture(row, local: local).flatMap { UIImage(data: $0) }
    }

    func remember(picture: Data, for row: PhoneMembership, local: Data) {
        guard local == localKey(for: row)?.publicKey.rawRepresentation, memberships().contains(row),
              profiles.update(picture: picture, row: row, local: local) else { return }
        groupChanges.send()
    }

    /// Asks the owner once per launch when this phone has no artwork for a joined group,
    /// for example after joining on an older version or after iOS cleared the cache.
    func requestMissingGroupPicture(_ row: PhoneMembership) {
        guard PhoneGroupPicture.requested.insert(row.id).inserted else { return }
        requestPhoneRoster(row)
    }

    func remember(_ roster: PhoneRoster, for row: PhoneMembership, local: Data) {
        guard local == localKey(for: row)?.publicKey.rawRepresentation, memberships().contains(row),
              profiles.update(roster, row: row, local: local) else { return }
        groupChanges.send()
    }

    func storeRoster(_ payload: Data, sent: Int64, for row: PhoneMembership, local: Data) {
        guard let roster = PhoneRoster(payload: payload, sent: sent) else { return }
        remember(roster, for: row, local: local)
    }

    func requestPhoneRoster(_ row: PhoneMembership) {
        guard !row.owned, row.state == .member, memberships().contains(row) else { return }
        Task { await PhoneMedia.shared.requestRoster(row) }
    }

    func remember(_ update: PhoneProfileUpdate, for row: PhoneMembership, local: Data) {
        guard local == localKey(for: row)?.publicKey.rawRepresentation, memberships().contains(row),
              profiles.update(update, row: row, local: local) else { return }
        groupChanges.send()
    }

    func remember(_ profile: PhoneProfile, for row: PhoneMembership, local: Data) {
        guard local == localKey(for: row)?.publicKey.rawRepresentation, memberships().contains(row),
              profiles.update(profile, row: row, local: local) else { return }
        groupChanges.send()
    }

    func phonePortraits(for group: CKRecord, excluding recipient: Data? = nil) -> [GroupMemberGrid.Portrait] {
        guard group.isOwnedByCurrentUser, identity() != nil else { return [] }
        let rows = GroupMemberGrid.phoneMembers(in: memberships(), group: group.recordID.recordName, excluding: recipient)
        return rows.map { row in
            let profile = profile(for: row)
            // Local nicknames belong to this viewer only.
            let name = recipient == nil ? customLabel(row.peer) ?? profile?.name : profile?.name
            return .init(name: name, photo: profile?.portrait.photo)
        }
    }
}

nonisolated struct PhoneRoster: Codable, Sendable, Equatable {
    static let maxPayloadBytes = 131_072
    typealias Portrait = GroupMemberGrid.Portrait
    let showMembers: Bool
    let people: [PhoneProfile]
    let sent: Int64

    @concurrent static func decode(_ payload: Data, sent: Int64) async -> Self? {
        Self(payload: payload, sent: sent)
    }

    init?(payload: Data, sent: Int64) {
        guard payload.count <= Self.maxPayloadBytes else { return nil }
        var bytes = payload[...]
        guard let flag = bytes.popFirst(), flag <= 1,
              let high = bytes.popFirst(), let low = bytes.popFirst() else { return nil }
        let count = Int(high) << 8 | Int(low)
        guard (1...1024).contains(count) else { return nil }
        var people = [PhoneProfile]()
        for _ in 0..<count {
            guard !Task.isCancelled, let length = bytes.popFirst().map(Int.init),
                  length <= 109, length <= bytes.count,
                  let name = String(data: bytes.prefix(length), encoding: .utf8) else { return nil }
            bytes.removeFirst(length)
            guard let upper = bytes.popFirst(), let lower = bytes.popFirst() else { return nil }
            let size = Int(upper) << 8 | Int(lower)
            guard size <= 32_768, size <= bytes.count else { return nil }
            people.append(PhoneProfile(name: name, jpeg: bytes.prefix(size)))
            bytes.removeFirst(size)
        }
        guard bytes.isEmpty else { return nil }
        self.showMembers = flag == 1
        self.people = people
        self.sent = sent
    }

    // CloudKit's temporary asset URL can disappear after saving or restoring the alias.
    // Only use the local copy for the same public profile and signed-in account.
    static func publishedPortrait(_ alias: CKRecord, defaults: UserDefaults = .standard) -> Portrait {
        let person = Portrait(alias: alias)
        guard person.photo == nil, alias[UserAliasKey.avatar] is CKAsset,
              let creator = alias[UserAliasKey.creator] as? CKRecord.Reference,
              creator.recordID.recordName == defaults.string(forKey: Constant.currentUserRecordName),
              let data = defaults.data(forKey: Constant.userAccount),
              let cached = try? CKRecord.unarchive(data: data), cached.recordID == alias.recordID,
              (cached[UserAliasKey.creator] as? CKRecord.Reference)?.recordID == creator.recordID,
              let avatar = defaults.data(forKey: Constant.currentUserAvatar) else { return person }
        return Portrait(name: person.name, photo: UIImage(data: avatar))
    }

    @concurrent static func profilePayload(_ alias: CKRecord) async -> Data {
        let person = publishedPortrait(alias)
        let name = Data(FlashPreview(sender: person.name, type: 1).sender.utf8)
        return Data([UInt8(name.count)]) + name + thumbnail(person.photo)
    }

    // The first portrait is the owner. Only share display fields, never record
    // IDs, peer keys, contact labels, asset URLs, or the recipient's own row.
    @MainActor static func snapshot(for row: PhoneMembership) async -> Data? {
        guard row.owned, row.state == .member, let owner = Current.cloudKitUserSubject.value,
              let group = Current.cloudKitGroupsSubject.value?.first(where: {
                  $0.isOwnedByCurrentUser && UUID(uuidString: $0.recordID.recordName) == row.group
              }) else { return nil }
        // Never export iCloud participants' private Apple ID legal names into cross-platform rosters.
        guard let cloud = await GroupMemberGrid.portraits(for: group, limit: .max, includeAppleIDFallback: false),
              !Task.isCancelled else { return nil }
        // Another phone's profile may have arrived during the CloudKit lookup.
        let phones = PeerPush.shared.phonePortraits(for: group, excluding: row.peer)
        return await encode(group: group, owner: owner, people: cloud + phones)
    }

    @concurrent private static func encode(group: CKRecord, owner: CKRecord, people: [Portrait]) async -> Data? {
        let icon = GroupAvatarCache.avatarData(for: group)
        return encode([publishedPortrait(owner)] + people, showMembers: icon.flatMap { GroupIcon.read(from: $0) }?.mark == .members)
    }

    private static func thumbnail(_ image: UIImage?, budget: Int = 32_768) -> Data {
        guard budget > 0, let image, image.size.width > 0, image.size.height > 0 else { return Data() }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let side: CGFloat = 96
        let scale = side / min(image.size.width, image.size.height)
        let width = image.size.width * scale, height = image.size.height * scale
        let jpeg = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format)
            .jpegData(withCompressionQuality: 0.72) { _ in
                image.draw(in: CGRect(x: (side - width) / 2, y: (side - height) / 2, width: width, height: height))
            }
        return jpeg.count <= min(budget, 32_768) ? jpeg : Data()
    }

    // One bounded snapshot. Reserve space for every name before adding JPEGs, and verify
    // the serialized entry count and total byte size before returning (F076, F168).
    static func encode(_ people: [Portrait], showMembers: Bool) -> Data? {
        guard (1...1024).contains(people.count) else { return nil }
        let names = people.map { Data(FlashPreview(sender: ProfileName.sender($0.name), type: 1).sender.utf8) }
        let headerAndNamesBytes = 3 + names.reduce(0) { $0 + 3 + $1.count }
        guard headerAndNamesBytes <= Self.maxPayloadBytes else { return nil }
        var remaining = Self.maxPayloadBytes - headerAndNamesBytes
        var body = Data()
        body.reserveCapacity(min(Self.maxPayloadBytes, headerAndNamesBytes + 4096))
        var writtenCount = 0
        for (person, name) in zip(people, names) {
            if Task.isCancelled { return nil }
            guard name.count <= 109 else { return nil }
            body.append(UInt8(name.count))
            body.append(name)
            let photo = thumbnail(person.photo, budget: remaining)
            body.append(UInt8(photo.count >> 8))
            body.append(UInt8(truncatingIfNeeded: photo.count))
            body.append(photo)
            remaining -= photo.count
            writtenCount += 1
        }
        guard writtenCount == people.count, 3 + body.count <= Self.maxPayloadBytes else { return nil }
        var data = Data([showMembers ? 1 : 0, UInt8(writtenCount >> 8), UInt8(truncatingIfNeeded: writtenCount)])
        data.append(body)
        return data
    }
}

/// The owner's chosen group picture, sent to phones that joined without iCloud. Shared format with
/// Android `PhoneGroupPicture.kt`: one square JPEG, at most 512 pixels a side and 128 KiB.
nonisolated enum PhoneGroupPicture {
    static let side = 512
    @MainActor static var requested = Set<PhoneMembership.ID>()

    @MainActor static func snapshot(for row: PhoneMembership) async -> Data? {
        guard row.owned, row.state == .member,
              let group = Current.cloudKitGroupsSubject.value?.first(where: {
                  $0.isOwnedByCurrentUser && UUID(uuidString: $0.recordID.recordName) == row.group
              }) else { return nil }
        return await payload(for: group)
    }

    @concurrent private static func payload(for group: CKRecord) async -> Data? {
        GroupAvatarCache.avatarData(for: group).flatMap(encode)
    }

    /// Nil for the member grid, which every phone draws from its own roster.
    static func encode(_ avatar: Data) -> Data? {
        guard GroupIcon.read(from: avatar)?.mark != .members, let image = UIImage(data: avatar),
              image.size.width > 0, image.size.height > 0 else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let side = CGFloat(side)
        let scale = side / min(image.size.width, image.size.height)
        let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let square = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).image { _ in
            image.draw(in: CGRect(x: (side - size.width) / 2, y: (side - size.height) / 2,
                                  width: size.width, height: size.height))
        }
        for quality in [0.8, 0.6, 0.4, 0.2] {
            if let jpeg = square.jpegData(compressionQuality: quality), jpeg.count <= PhoneRoster.maxPayloadBytes { return jpeg }
        }
        return nil
    }

    /// Re-encodes another phone's JPEG so none of its original bytes or metadata are kept.
    @concurrent static func decode(_ payload: Data) async -> Data? {
        guard (1 ... PhoneRoster.maxPayloadBytes).contains(payload.count),
              let source = CGImageSourceCreateWithData(payload as CFData, nil),
              CGImageSourceGetType(source) as String? == "public.jpeg",
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
              let width = info[kCGImagePropertyPixelWidth as String] as? Int, (1 ... side).contains(width),
              let height = info[kCGImagePropertyPixelHeight as String] as? Int, (1 ... side).contains(height),
              let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
        let clean = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(clean, "public.jpeg" as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, [kCGImageDestinationLossyCompressionQuality: 0.85] as CFDictionary)
        return CGImageDestinationFinalize(destination) ? clean as Data : nil
    }
}
