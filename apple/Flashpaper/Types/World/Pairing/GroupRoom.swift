// GroupRoom.swift

import CryptoKit
import Foundation

/// Shared wire format with Android `GroupRoom.kt`, described in `google/docs/group-rooms.md`.
/// Both platforms run `fixtures/group-room.json`.
nonisolated enum GroupRoom {
    private static let domain = "Flashpaper/room/v1/"

    static func derive(_ secret: Data, salt: Data = Data(), _ info: String) -> Data {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret), salt: salt,
                               info: Data((domain + info).utf8), outputByteCount: 32).withUnsafeBytes { Data($0) }
    }

    static func scope(group: UUID, owner: Data) -> Data {
        withUnsafeBytes(of: group.uuid) { Data($0) } + owner
    }

    static func iCloudTag(_ userRecordName: String, room: Data) -> Data {
        derive(Data(userRecordName.utf8), salt: room, "icloud").prefix(16)
    }

    fileprivate static func seal(_ plain: Data, key: Data, _ label: String, context: Data = Data()) throws -> String {
        let box = try ChaChaPoly.seal(plain, using: SymmetricKey(data: key),
                                      authenticating: Data((domain + label).utf8) + context).combined.pushBase64
        guard (64...512).contains(box.utf8.count) else { throw PushError.invalid }
        return box
    }

    fileprivate static func open(_ box: String, key: Data, _ label: String, context: Data = Data()) throws -> Data {
        guard (64...512).contains(box.utf8.count), let bytes = Data(pushBase64: box) else { throw PushError.invalid }
        return try ChaChaPoly.open(.init(combined: bytes), using: SymmetricKey(data: key),
                                   authenticating: Data((domain + label).utf8) + context)
    }

    /// Everything one phone derives for one group from its identity key.
    struct Secrets {
        private let secret: Data
        private let scope: Data

        init(_ key: Curve25519.KeyAgreement.PrivateKey, group: UUID, owner: Data) {
            self.init(secret: key.rawRepresentation, group: group, owner: owner)
        }

        init(secret: Data, group: UUID, owner: Data) {
            self.secret = secret
            scope = GroupRoom.scope(group: group, owner: owner)
        }

        private func fixed(_ info: String) -> Data { GroupRoom.derive(secret, salt: scope, info) }
        private func changing(_ epoch: UInt32, _ info: String) -> Data {
            GroupRoom.derive(secret, salt: scope + withUnsafeBytes(of: epoch.bigEndian) { Data($0) }, info)
        }

        var room: Data { fixed("room") }
        var admin: String { fixed("admin").pushBase64 }
        var card: String { fixed("card").pushBase64 }
        var credential: String { fixed("card owner").pushBase64 }
        var selfGrantKey: Data { fixed("self") }
        func roomKey(_ epoch: UInt32) -> Data { changing(epoch, "key") }
        func standing(_ epoch: UInt32) -> Data { changing(epoch, "standing") }
        func inbox(_ epoch: UInt32) -> Data { changing(epoch, "inbox") }
        func inboxCredential(_ epoch: UInt32) -> String { changing(epoch, "inbox owner").pushBase64 }
    }

    /// A link or a standing secret, seen by the phone that issues it and by the phone that uses it.
    struct Invitation {
        let id: String
        let grantKey: Data

        init(secret: Data) {
            id = GroupRoom.derive(secret, "invite").pushBase64
            grantKey = GroupRoom.derive(secret, "grant")
        }
    }

    struct Grant: Equatable {
        let room: Data
        let epoch: UInt32
        let key: Data

        var encoded: Data {
            Data("FPR1".utf8) + room + withUnsafeBytes(of: epoch.bigEndian) { Data($0) } + key
        }

        func seal(_ grantKey: Data) throws -> String { try GroupRoom.seal(encoded, key: grantKey, "grant") }

        static func open(_ box: String, key: Data) throws -> Self { try Self(decoding: GroupRoom.open(box, key: key, "grant")) }

        init(room: Data, epoch: UInt32, key: Data) {
            self.room = room
            self.epoch = epoch
            self.key = key
        }

        init(decoding data: Data) throws {
            var reader = try PacketReader(data, magic: "FPR1", count: 72)
            room = try reader.bytes(32)
            epoch = try reader.integer()
            key = try reader.bytes(32)
        }
    }

    struct Card: Codable, Equatable, Sendable {
        static let noInbox = Data(count: 32)
        static let noTag = Data(count: 16)

        var epoch: UInt32
        var isOwner = false
        var isCloud = false
        var peer: Data
        var inbox: Data
        var generation: Int64
        var iCloudTag = noTag
        var name: String

        var isReachable: Bool { inbox != Self.noInbox }

        func encoded() throws -> Data {
            let name = Data(PeerDriveInfo.clampUTF8(name, limit: 64).utf8)
            guard peer.count == 32, inbox.count == 32, iCloudTag.count == 16,
                  (1...PhoneMembership.maxGeneration).contains(generation) else { throw PushError.invalid }
            var data = Data("FPC1".utf8)
            withUnsafeBytes(of: epoch.bigEndian) { data.append(contentsOf: $0) }
            data.append((isOwner ? 1 : 0) | (isCloud ? 2 : 0))
            data += peer + inbox
            withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
            data += iCloudTag
            data.append(UInt8(name.count))
            return data + name
        }

        func seal(_ key: Data, id: String) throws -> String {
            guard let context = Data(pushBase64: id) else { throw PushError.invalid }
            return try GroupRoom.seal(encoded(), key: key, "card", context: context)
        }

        static func open(_ box: String, key: Data, id: String) throws -> Self {
            guard let context = Data(pushBase64: id) else { throw PushError.invalid }
            return try Self(decoding: GroupRoom.open(box, key: key, "card", context: context))
        }

        init(epoch: UInt32, isOwner: Bool = false, isCloud: Bool = false, peer: Data, inbox: Data,
             generation: Int64, iCloudTag: Data = noTag, name: String) {
            self.epoch = epoch
            self.isOwner = isOwner
            self.isCloud = isCloud
            self.peer = peer
            self.inbox = inbox
            self.generation = generation
            self.iCloudTag = iCloudTag
            self.name = name
        }

        init(decoding data: Data) throws {
            var reader = try PacketReader(data, magic: "FPC1")
            epoch = try reader.integer()
            let flags = try reader.byte()
            guard flags <= 3 else { throw PushError.invalid }
            isOwner = flags & 1 != 0
            isCloud = flags & 2 != 0
            peer = try reader.bytes(32)
            inbox = try reader.bytes(32)
            generation = try reader.integer()
            iCloudTag = try reader.bytes(16)
            let length = try Int(reader.byte())
            guard length <= 64, (1...PhoneMembership.maxGeneration).contains(generation),
                  peer.contains(where: { $0 != 0 }),
                  let text = String(data: try reader.bytes(length), encoding: .utf8) else { throw PushError.invalid }
            name = FlashPreview(sender: text, type: 1).sender
            try reader.finish()
        }
    }

    /// Carries a pairwise box to an inbox route, so a phone can send to somebody who has never seen its key.
    struct Envelope: Equatable {
        let sender: Data
        let box: String

        func seal(_ key: Data, inbox: Data) throws -> String {
            guard sender.count == 32, let box = Data(pushBase64: box) else { throw PushError.invalid }
            return try GroupRoom.seal(sender + box, key: key, "envelope", context: inbox)
        }

        static func open(_ box: String, key: Data, inbox: Data) throws -> Self {
            let plain = try GroupRoom.open(box, key: key, "envelope", context: inbox)
            guard plain.count > 60 else { throw PushError.invalid }
            return Self(sender: Data(plain.prefix(32)), box: Data(plain.dropFirst(32)).pushBase64)
        }
    }

    struct Offer: Equatable {
        static let magic = Data("FPO1".utf8)
        let group: UUID
        let generation: Int64
        let secret: Data
        var id = UUID()
        var sent = PeerDriveMedia.nowMS

        var encoded: Data {
            var data = Self.magic
            withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
            data += secret
            withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: sent.bigEndian) { data.append(contentsOf: $0) }
            return data
        }

        static func decode(_ data: Data, now: Int64) throws -> Self {
            var reader = try PacketReader(data, magic: "FPO1", count: 84)
            let offer = try Self(group: reader.uuid(), generation: reader.integer(), secret: reader.bytes(32),
                                 id: reader.uuid(), sent: reader.integer())
            guard PeerPacketClock.isValidMilliseconds(offer.sent, now: now) else { throw PushError.invalid }
            return offer
        }
    }

    /// Asks another phone to read the room again.
    struct Hello: Equatable {
        static let magic = Data("FPH1".utf8)
        enum Kind: UInt8 { case joined = 1, changed = 2 }
        let kind: Kind
        let group: UUID
        var id = UUID()
        var sent = PeerDriveMedia.nowMS

        var encoded: Data {
            var data = Self.magic
            data.append(kind.rawValue)
            withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: sent.bigEndian) { data.append(contentsOf: $0) }
            return data
        }

        static func decode(_ data: Data, now: Int64) throws -> Self {
            var reader = try PacketReader(data, magic: "FPH1", count: 45)
            guard let kind = Kind(rawValue: try reader.byte()) else { throw PushError.invalid }
            let hello = try Self(kind: kind, group: reader.uuid(), id: reader.uuid(), sent: reader.integer())
            guard PeerPacketClock.isValidMilliseconds(hello.sent, now: now) else { throw PushError.invalid }
            return hello
        }
    }

    /// What iCloud members read from the group's record.
    struct CloudInvite: Equatable {
        let secret: Data
        let owner: Data

        var encoded: Data { Data("FPS1".utf8) + secret + owner }

        init(secret: Data, owner: Data) {
            self.secret = secret
            self.owner = owner
        }

        init(decoding data: Data) throws {
            var reader = try PacketReader(data, magic: "FPS1", count: 68)
            secret = try reader.bytes(32)
            owner = try reader.bytes(32)
        }
    }
}

private nonisolated struct PacketReader {
    private var rest: Data

    init(_ data: Data, magic: String, count: Int? = nil) throws {
        guard data.prefix(4) == Data(magic.utf8), count == nil || data.count == count else { throw PushError.invalid }
        rest = data.dropFirst(4)
    }

    mutating func bytes(_ count: Int) throws -> Data {
        guard rest.count >= count else { throw PushError.invalid }
        defer { rest = rest.dropFirst(count) }
        return Data(rest.prefix(count))
    }

    mutating func byte() throws -> UInt8 { try bytes(1)[0] }

    mutating func integer<T: FixedWidthInteger>() throws -> T {
        try bytes(MemoryLayout<T>.size).reduce(0) { $0 << 8 | T($1) }
    }

    mutating func uuid() throws -> UUID {
        try bytes(16).withUnsafeBytes { UUID(uuid: $0.loadUnaligned(as: uuid_t.self)) }
    }

    func finish() throws {
        guard rest.isEmpty else { throw PushError.invalid }
    }
}

// MARK: - Relay requests

nonisolated struct RoomRequest: Encodable, Equatable {
    var action: String
    var room: String?
    var admin: String?
    var card: String?
    var owner: String?
    var box: String?
    var invite: String?
    var route: String?
    var version: Int?
    var drop: [String]?
    var grants: [String: String]?
}

nonisolated struct RoomReply: Decodable, Equatable {
    struct Card: Decodable, Equatable {
        let box: String
        let at: Int64
    }

    let version: Int
    let cards: [String: Card]
    var grant: String?
}
