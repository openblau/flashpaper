// PhoneProfiles.swift

import CloudKit
import CryptoKit
import ImageIO
import UIKit

// FPP1 is an unmatched ACK on older clients. Only a peer that replies with a
// profile can receive a roster. Neither packet is staged, forwarded or notified.
nonisolated extension MediaFrame {
    static let profileID = UUID(uuidString: "46505031-0000-0000-0000-000000000000")!
    static let profile: UInt8 = 6
    static let roster: UInt8 = 7

    static func profileRequest(for row: PhoneMembership, now: Int64 = now) -> Self {
        Self(type: 5, group: row.group, generation: row.generation, toOwner: !row.owned,
             id: profileID, sent: now, size: 1)
    }

    var isProfileRequest: Bool { type == 5 && id == Self.profileID && size == 1 && offset == 0 }

    func profileResponse(name: String?, jpeg: Data?, now: Int64) -> Data {
        let body = PhoneProfile(name: name, jpeg: jpeg, sent: now).payload
        return Self(type: Self.profile, group: group, generation: generation, toOwner: !toOwner,
                    id: id, sent: now, size: body.count).encode(body)
    }

    var isProfile: Bool { type == Self.profile && id == Self.profileID && offset == 0 && size <= 32_878 }
    var isRoster: Bool { type == Self.roster && id == Self.profileID && offset == 0 && size <= Self.chunk && !toOwner }

    static func rosterRequest(for row: PhoneMembership, now: Int64 = now) -> Self {
        Self(type: 5, group: row.group, generation: row.generation, toOwner: true,
             id: profileID, sent: now, size: 2)
    }

    // A second reserved ACK lets an already subscribed member refresh a stale
    // list without reconnecting or interrupting a transfer. Older owners ignore it.
    var isRosterRequest: Bool {
        type == 5 && id == Self.profileID && size == 2 && offset == 0 && toOwner
    }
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

    // Older phones can supply a name or photo on a direct flash. A delayed
    // flash must never replace a newer explicit profile.
    func merging(_ old: Self?) -> Self? {
        guard let old else { return self }
        guard sent >= old.sent else { return nil }
        if sent > 0 { return self == old ? nil : self }
        guard name != nil || jpeg != nil else { return nil }
        let next = Self(name: old.name ?? name, jpeg: old.jpeg ?? jpeg, sent: sent)
        return next == old ? nil : next
    }
}

// Keep profile bytes out of membership equality and out of account backups.
struct PhoneProfileCache {
    var directory = URL.cachesDirectory.appendingPathComponent("phone-profiles", isDirectory: true)

    private func url(_ row: PhoneMembership, local: Data) -> URL {
        let key = "\(local.pushBase64).\(row.cameraID).\(row.owned).\(row.generation)"
        return directory.appendingPathComponent(Data(SHA256.hash(data: Data(key.utf8))).pushBase64)
    }

    func read(_ row: PhoneMembership, local: Data) -> PhoneProfile? {
        guard row.state == .member, let bytes = try? Data(contentsOf: url(row, local: local)) else { return nil }
        return try? PropertyListDecoder().decode(PhoneProfile.self, from: bytes)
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

    func remove(_ row: PhoneMembership, local: Data) {
        try? FileManager.default.removeItem(at: url(row, local: local))
    }
}

extension PeerPush {
    func profile(for row: PhoneMembership) -> PhoneProfile? {
        guard let local = localKey(for: row)?.publicKey.rawRepresentation else { return nil }
        return profiles.read(row, local: local)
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

nonisolated enum PhoneRoster {
    typealias Portrait = GroupMemberGrid.Portrait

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
        return await encode(group: group, people: [Portrait(alias: owner)] + cloud + phones)
    }

    @concurrent private static func encode(group: CKRecord, people: [Portrait]) async -> Data? {
        let icon = (group[GroupKey.avatar] as? CKAsset)?.fileURL.flatMap { try? Data(contentsOf: $0) }
        return encode(people, showMembers: icon.flatMap { GroupIcon.read(from: $0) }?.mark == .members)
    }

    // One bounded snapshot. Reserve space for every name before adding JPEGs.
    static func encode(_ people: [Portrait], showMembers: Bool) -> Data? {
        guard (1...1024).contains(people.count) else { return nil }
        var data = Data([showMembers ? 1 : 0, UInt8(people.count >> 8), UInt8(truncatingIfNeeded: people.count)])
        let names = people.map { Data(FlashPreview(sender: ProfileName.sender($0.name), type: 1).sender.utf8) }
        var remaining = MediaFrame.chunk - data.count - names.reduce(0) { $0 + 3 + $1.count }
        for (person, name) in zip(people, names) {
            if Task.isCancelled { return nil }
            data.append(UInt8(name.count))
            data.append(name)
            var photo = Data()
            if remaining > 0, let image = person.photo, image.size.width > 0, image.size.height > 0 {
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
                if jpeg.count <= min(remaining, 32_768) { photo = jpeg }
            }
            data.append(UInt8(photo.count >> 8))
            data.append(UInt8(truncatingIfNeeded: photo.count))
            data.append(photo)
            remaining -= photo.count
        }
        return data
    }
}


nonisolated extension PhoneRoster {
    struct Snapshot {
        let showMembers: Bool
        let people: [Portrait]
    }

    static func decode(_ payload: Data) -> Snapshot? {
        guard payload.count >= 6, payload[0] <= 1 else { return nil }
        let count = Int(payload[1]) << 8 | Int(payload[2])
        guard (1...1024).contains(count) else { return nil }
        var cursor = 3
        func take(_ length: Int) -> Data? {
            guard length >= 0, cursor + length <= payload.count else { return nil }
            defer { cursor += length }
            return payload.subdata(in: cursor..<cursor + length)
        }
        var people = [Portrait]()
        for index in 0..<count {
            guard let length = take(1).flatMap({ $0.first.map(Int.init) }), length <= 109,
                  let raw = take(length), let name = String(data: raw, encoding: .utf8),
                  let size = take(2), let photo = take(Int(size[0]) << 8 | Int(size[1])), photo.count <= 32_768
            else { return nil }
            let usable = ProfileName.sender(FlashPreview(sender: name, type: 1).sender)
            let jpeg = photo.isEmpty ? nil : PhoneProfile(name: nil, jpeg: photo).jpeg
            people.append(Portrait(name: usable ?? (index == 0 ? "Group owner" : "Member"),
                                   photo: jpeg.flatMap { UIImage(data: $0) }))
        }
        guard cursor == payload.count else { return nil }
        return Snapshot(showMembers: payload[0] == 1, people: people)
    }
}

struct StoredPhoneRoster: Codable {
    let sent: Int64
    let payload: Data
}

struct PhoneRosterCache {
    var directory = URL.cachesDirectory.appendingPathComponent("phone-rosters", isDirectory: true)

    private func url(_ row: PhoneMembership, local: Data) -> URL {
        let key = "\(local.pushBase64).\(row.cameraID).\(row.owned).\(row.generation)"
        return directory.appendingPathComponent(Data(SHA256.hash(data: Data(key.utf8))).pushBase64)
    }

    func read(_ row: PhoneMembership, local: Data) -> StoredPhoneRoster? {
        guard row.state == .member, !row.owned, let data = try? Data(contentsOf: url(row, local: local)),
              let stored = try? PropertyListDecoder().decode(StoredPhoneRoster.self, from: data),
              PhoneRoster.decode(stored.payload) != nil else { return nil }
        return stored
    }

    func update(_ stored: StoredPhoneRoster, row: PhoneMembership, local: Data) -> Bool {
        guard row.state == .member, !row.owned, PhoneRoster.decode(stored.payload) != nil,
              stored.sent >= (read(row, local: local)?.sent ?? 0) else { return false }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try PropertyListEncoder().encode(stored).write(to: url(row, local: local),
                options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return true
        } catch { return false }
    }

    func remove(_ row: PhoneMembership, local: Data) {
        try? FileManager.default.removeItem(at: url(row, local: local))
    }
}

extension PeerPush {
    private var rosterCache: PhoneRosterCache { PhoneRosterCache() }

    // Resolve by row, not peer: a peer paired under both identities can hold a row only under legacy.
    func roster(for row: PhoneMembership) -> PhoneRoster.Snapshot? {
        guard let key = localKey(for: row) else { return nil }
        return rosterCache.read(row, local: key.publicKey.rawRepresentation).flatMap { PhoneRoster.decode($0.payload) }
    }

    func storeRoster(_ payload: Data, sent: Int64, for row: PhoneMembership, local: Data) {
        guard local == localKey(for: row)?.publicKey.rawRepresentation, memberships().contains(row),
              rosterCache.update(StoredPhoneRoster(sent: sent, payload: payload), row: row, local: local) else { return }
        groupChanges.send()
    }

    func requestPhoneRoster(_ row: PhoneMembership) {
        guard !row.owned, row.state == .member, memberships().contains(row) else { return }
        PhoneMedia.shared.requestRoster(row)
    }
}
