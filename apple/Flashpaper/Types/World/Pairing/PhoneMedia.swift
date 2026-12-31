// PhoneMedia.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import CryptoKit
import Foundation
import os
import UIKit

nonisolated enum PeerDriveError: LocalizedError, Equatable {
    case deliveryFailed

    var errorDescription: String? {
        switch self {
        case .deliveryFailed:
            "Couldn’t upload this flash to iCloud. Check your connection and try again."
        }
    }
}

/// Shared wire format with Android `PhoneMedia.kt` (`FPD0`).
/// Announces the sender's verified Google Drive reader email and optional display name
/// inside the authenticated `PeerChannel` push box.
nonisolated struct PeerDriveInfo: Equatable, Sendable {
    static let magic = Data("FPD0".utf8)
    let sentAt: Int64
    let id: UUID
    let email: String
    let displayName: String

    init(email: String, displayName: String = "", sentAt: Int64 = Int64(Date().timeIntervalSince1970), id: UUID = UUID()) throws {
        guard let normalized = PeerStorage.normalizedEmail(email) else { throw PushError.invalid }
        self.sentAt = sentAt
        self.id = id
        self.email = normalized
        self.displayName = Self.clampUTF8(FlashPreview(sender: displayName, type: 1).sender, limit: 64)
    }

    func encode() throws -> Data {
        let emailBytes = Data(email.utf8)
        let nameBytes = Data(displayName.utf8)
        guard (3...128).contains(emailBytes.count), nameBytes.count <= 64 else { throw PushError.invalid }
        var data = Self.magic
        withUnsafeBytes(of: sentAt.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
        data.append(UInt8(emailBytes.count))
        data.append(emailBytes)
        data.append(UInt8(nameBytes.count))
        data.append(nameBytes)
        return data
    }

    static func decode(_ data: Data, now: Int64 = Int64(Date().timeIntervalSince1970)) throws -> Self {
        let data = data.startIndex == 0 ? data : Data(data)
        guard data.count >= 30, data.prefix(4) == magic else { throw PushError.invalid }
        let sentAt = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int64.self)) }
        guard PeerPacketClock.isValidSeconds(sentAt, now: now) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 12, as: uuid_t.self)) }
        let emailLen = Int(data[28])
        guard (3...128).contains(emailLen), data.count >= 30 + emailLen else { throw PushError.invalid }
        guard let rawEmail = String(data: data[29..<(29 + emailLen)], encoding: .utf8),
              let email = PeerStorage.normalizedEmail(rawEmail),
              email == rawEmail else { throw PushError.invalid }
        let nameOffset = 29 + emailLen
        let nameLen = Int(data[nameOffset])
        guard nameLen <= 64, data.count == nameOffset + 1 + nameLen else { throw PushError.invalid }
        guard let rawName = String(data: data[(nameOffset + 1)..<data.count], encoding: .utf8) else {
            throw PushError.invalid
        }
        return try Self(email: email, displayName: rawName, sentAt: sentAt, id: id)
    }

    static func clampUTF8(_ value: String, limit: Int) -> String {
        var prefix = value.utf8.prefix(limit)
        while String(bytes: prefix, encoding: .utf8) == nil { prefix = prefix.dropLast() }
        return String(decoding: prefix, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

/// Shared wire format with Android `PhoneMedia.kt` (`FPD1`).
/// Carries the storage ID and fresh 32-byte ChaCha20-Poly1305 content key for an
/// encrypted photo/video stored in iCloud or Google Drive. Zero media transits Flashpaper servers.
nonisolated struct PeerDriveMedia: Codable, Equatable, Sendable {
    static let magic = Data("FPD1".utf8)
    static let maximum = 64 * 1024 * 1024
    static let dayMS: Int64 = 86_400_000
    static let extensions = ["", "jpg", "heic", "mp4", "mov"]
    static var nowMS: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    let type: UInt8
    let group: UUID
    let generation: Int64
    let toOwner: Bool
    let id: UUID
    let sent: Int64
    let size: Int
    let contentKey: Data
    let fileID: String
    let senderName: String

    var isVideo: Bool { type == 3 || type == 4 }

    func matches(_ row: PhoneMembership, inbound: Bool) -> Bool {
        row.matches(group: group, generation: generation, toOwner: toOwner, inbound: inbound)
    }

    func forwardingTargets(from sender: PhoneMembership, members: [PhoneMembership]) -> [PhoneMembership] {
        guard sender.owned, matches(sender, inbound: true) else { return [] }
        let cutoff = sent <= Int64.max - Self.dayMS ? sent + Self.dayMS : Int64.max
        return members.filter {
            $0.owned && $0.group == group && $0.peer != sender.peer &&
                $0.state == .member && $0.generation <= cutoff
        }
    }

    static func blobAAD(group: UUID, type: UInt8, id: UUID, size: Int) -> Data {
        var aad = Data("Flashpaper/drive-media/v1\0".utf8)
        withUnsafeBytes(of: group.uuid) { aad.append(contentsOf: $0) }
        aad.append(type)
        withUnsafeBytes(of: id.uuid) { aad.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(size).bigEndian) { aad.append(contentsOf: $0) }
        return aad
    }

    var blobAAD: Data { Self.blobAAD(group: group, type: type, id: id, size: size) }

    /// The same flash for another member.
    func addressed(to row: PhoneMembership) -> Self {
        Self(type: type, group: group, generation: row.generation, toOwner: row.sendsToOwner, id: id, sent: sent, size: size,
             contentKey: contentKey, fileID: fileID, senderName: senderName)
    }

    func encode() throws -> Data {
        let fileBytes = Data(fileID.utf8)
        let cleanSender = PeerDriveInfo.clampUTF8(FlashPreview(sender: senderName, type: type).sender, limit: 64)
        let senderBytes = Data(cleanSender.utf8)
        guard (1...4).contains(type), (1...PhoneMembership.maxGeneration).contains(generation),
              (1...Self.maximum).contains(size),
              contentKey.count == 32,
              (1...128).contains(fileBytes.count), PeerStorage.isValidFileID(fileID),
              senderBytes.count <= 64 else { throw PushError.invalid }
        var data = Self.magic
        data.append(type)
        withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
        data.append(toOwner ? 1 : 0)
        withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: sent.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(size).bigEndian) { data.append(contentsOf: $0) }
        data.append(contentKey)
        data.append(UInt8(fileBytes.count))
        data.append(fileBytes)
        data.append(UInt8(senderBytes.count))
        data.append(senderBytes)
        return data
    }

    static func decode(_ data: Data, now: Int64 = nowMS) throws -> Self {
        let data = data.startIndex == 0 ? data : Data(data)
        guard data.count >= 92, data.prefix(4) == magic else { throw PushError.invalid }
        let type = data[4]
        guard (1...4).contains(type) else { throw PushError.invalid }
        let group = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 5, as: uuid_t.self)) }
        let generation = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 21, as: Int64.self)) }
        let flags = data[29]
        guard flags <= 1 else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 30, as: uuid_t.self)) }
        let sent = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 46, as: Int64.self)) }
        guard (1...PhoneMembership.maxGeneration).contains(generation),
              PeerPacketClock.isValidMilliseconds(sent, now: now) else { throw PushError.invalid }
        let size = Int(data.withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(fromByteOffset: 54, as: UInt32.self)) })
        guard (1...maximum).contains(size) else { throw PushError.invalid }
        let key = Data(data[58..<90])
        let fileIDLen = Int(data[90])
        guard (1...128).contains(fileIDLen), data.count >= 92 + fileIDLen else { throw PushError.invalid }
        guard let fileID = String(data: data[91..<(91 + fileIDLen)], encoding: .utf8),
              PeerStorage.isValidFileID(fileID) else { throw PushError.invalid }
        let senderOffset = 91 + fileIDLen
        let senderLen = Int(data[senderOffset])
        guard senderLen <= 64, data.count == senderOffset + 1 + senderLen else { throw PushError.invalid }
        guard let rawSender = String(data: data[(senderOffset + 1)..<data.count], encoding: .utf8) else {
            throw PushError.invalid
        }
        return Self(
            type: type,
            group: group,
            generation: generation,
            toOwner: flags == 1,
            id: id,
            sent: sent,
            size: size,
            contentKey: key,
            fileID: fileID,
            senderName: FlashPreview(sender: rawSender, type: type).sender
        )
    }

    static func seal(plaintext: Data, group: UUID, type: UInt8, id: UUID) throws -> (ciphertext: Data, key: Data) {
        let key = SymmetricKey(size: .bits256)
        let aad = blobAAD(group: group, type: type, id: id, size: plaintext.count)
        let sealed = try ChaChaPoly.seal(plaintext, using: key, authenticating: aad).combined
        let rawKey = key.withUnsafeBytes { Data($0) }
        return (sealed, rawKey)
    }

    func open(ciphertext: Data) throws -> Data {
        guard ciphertext.count == size + 28 else { throw PushError.invalid }
        let box = try ChaChaPoly.SealedBox(combined: ciphertext)
        let plain = try ChaChaPoly.open(box, using: SymmetricKey(data: contentKey), authenticating: blobAAD)
        guard plain.count == size else { throw PushError.invalid }
        return plain
    }
}

/// Shared wire format with Android `PhoneMedia.kt` (`FPD2`).
/// Silent delivery receipt ACK (triggers sender Drive deletion) or roster refresh request.
nonisolated struct PeerDriveAck: Equatable, Sendable {
    static let magic = Data("FPD2".utf8)
    enum Kind: UInt8, Sendable {
        case media = 1
        case profile = 2
        case roster = 3
        case rosterRequest = 4
    }

    let kind: Kind
    let group: UUID
    let generation: Int64
    let toOwner: Bool
    let id: UUID
    let sent: Int64

    func matches(_ row: PhoneMembership, inbound: Bool) -> Bool {
        row.matches(group: group, generation: generation, toOwner: toOwner, inbound: inbound)
    }

    func encode() -> Data {
        var data = Self.magic
        data.append(kind.rawValue)
        withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
        data.append(toOwner ? 1 : 0)
        withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: sent.bigEndian) { data.append(contentsOf: $0) }
        return data
    }

    static func decode(_ data: Data, now: Int64 = PeerDriveMedia.nowMS) throws -> Self {
        let data = data.startIndex == 0 ? data : Data(data)
        guard data.count == 54, data.prefix(4) == magic,
              let kind = Kind(rawValue: data[4]) else { throw PushError.invalid }
        let group = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 5, as: uuid_t.self)) }
        let generation = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 21, as: Int64.self)) }
        let toOwnerByte = data[29]
        guard toOwnerByte <= 1 else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 30, as: uuid_t.self)) }
        let sent = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 46, as: Int64.self)) }
        guard (1...PhoneMembership.maxGeneration).contains(generation),
              PeerPacketClock.isValidMilliseconds(sent, now: now) else {
            throw PushError.invalid
        }
        return Self(kind: kind, group: group, generation: generation, toOwner: toOwnerByte == 1, id: id, sent: sent)
    }
}

/// Shared wire format with Android `PhoneMedia.kt` (`FPD3`).
/// Encrypted pointer for a member profile photo (`kind = 6`), the owner's group roster (`kind = 7`) or the owner's
/// group picture (`kind = 8`). Versions before build 34 ignore kind 8.
nonisolated struct PeerDriveSnapshot: Codable, Equatable, Sendable {
    static let magic = Data("FPD3".utf8)
    static let profileKind: UInt8 = 6
    static let rosterKind: UInt8 = 7
    static let pictureKind: UInt8 = 8

    /// Only a group's owner describes the group itself.
    static func isOwnerKind(_ kind: UInt8) -> Bool { kind == rosterKind || kind == pictureKind }

    let kind: UInt8
    let group: UUID
    let generation: Int64
    let toOwner: Bool
    let id: UUID
    let sent: Int64
    let size: Int
    let contentKey: Data
    let fileID: String

    func matches(_ row: PhoneMembership, inbound: Bool) -> Bool {
        row.matches(group: group, generation: generation, toOwner: toOwner, inbound: inbound)
    }

    static func blobAAD(group: UUID, kind: UInt8, id: UUID, size: Int) -> Data {
        var aad = Data("Flashpaper/drive-meta/v1\0".utf8)
        withUnsafeBytes(of: group.uuid) { aad.append(contentsOf: $0) }
        aad.append(kind)
        withUnsafeBytes(of: id.uuid) { aad.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(size).bigEndian) { aad.append(contentsOf: $0) }
        return aad
    }

    var blobAAD: Data { Self.blobAAD(group: group, kind: kind, id: id, size: size) }

    func encode() throws -> Data {
        let fileBytes = Data(fileID.utf8)
        guard kind == Self.profileKind || (Self.isOwnerKind(kind) && !toOwner),
              (1...PhoneMembership.maxGeneration).contains(generation),
              (1...PhoneRoster.maxPayloadBytes).contains(size),
              contentKey.count == 32,
              (1...128).contains(fileBytes.count), PeerStorage.isValidFileID(fileID) else {
            throw PushError.invalid
        }
        var data = Self.magic
        data.append(kind)
        withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
        data.append(toOwner ? 1 : 0)
        withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: sent.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(size).bigEndian) { data.append(contentsOf: $0) }
        data.append(contentKey)
        data.append(UInt8(fileBytes.count))
        data.append(fileBytes)
        return data
    }

    static func decode(_ data: Data, now: Int64 = PeerDriveMedia.nowMS) throws -> Self {
        let data = data.startIndex == 0 ? data : Data(data)
        guard data.count >= 92, data.prefix(4) == magic else { throw PushError.invalid }
        let kind = data[4]
        let group = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 5, as: uuid_t.self)) }
        let generation = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 21, as: Int64.self)) }
        let flags = data[29]
        guard flags <= 1, kind == profileKind || (isOwnerKind(kind) && flags == 0) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 30, as: uuid_t.self)) }
        let sent = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 46, as: Int64.self)) }
        guard (1...PhoneMembership.maxGeneration).contains(generation),
              PeerPacketClock.isValidMilliseconds(sent, now: now) else {
            throw PushError.invalid
        }
        let size = Int(data.withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(fromByteOffset: 54, as: UInt32.self)) })
        guard (1...PhoneRoster.maxPayloadBytes).contains(size) else { throw PushError.invalid }
        let key = Data(data[58..<90])
        let fileIDLen = Int(data[90])
        guard (1...128).contains(fileIDLen), data.count == 91 + fileIDLen else { throw PushError.invalid }
        guard let fileID = String(data: data[91..<(91 + fileIDLen)], encoding: .utf8),
              PeerStorage.isValidFileID(fileID) else { throw PushError.invalid }
        return Self(
            kind: kind,
            group: group,
            generation: generation,
            toOwner: flags == 1,
            id: id,
            sent: sent,
            size: size,
            contentKey: key,
            fileID: fileID
        )
    }

    static func seal(plaintext: Data, group: UUID, kind: UInt8, id: UUID) throws -> (ciphertext: Data, key: Data) {
        let key = SymmetricKey(size: .bits256)
        let aad = blobAAD(group: group, kind: kind, id: id, size: plaintext.count)
        let sealed = try ChaChaPoly.seal(plaintext, using: key, authenticating: aad).combined
        let rawKey = key.withUnsafeBytes { Data($0) }
        return (sealed, rawKey)
    }

    func open(ciphertext: Data) throws -> Data {
        guard ciphertext.count == size + 28 else { throw PushError.invalid }
        let box = try ChaChaPoly.SealedBox(combined: ciphertext)
        let plain = try ChaChaPoly.open(box, using: SymmetricKey(data: contentKey), authenticating: blobAAD)
        guard plain.count == size else { throw PushError.invalid }
        return plain
    }
}

nonisolated struct PhonePayload: Sendable {
    let bytes: Data
    let type: UInt8
    let targets: [PhoneMembership]
    let sender: String?
    /// Also send to people who join the group while the upload is running.
    var toEveryone = false

    @concurrent static func originalSender(file: URL, bytes: Data, type: UInt8) async -> PhoneProfile? {
        let metadata: PlaybackMetadata?
        if type <= 2 {
            metadata = bytes.playbackMetadata
        } else if let android = try? await AndroidMovieMetadata.read(from: file) {
            metadata = android.playback(fallbackDate: Date())
        } else {
            let items = try? await AVURLAsset(url: file).load(.metadata)
            metadata = await items?.loadPlaybackMetadata()
        }
        guard let metadata else { return nil }
        let photo = metadata.thumbnail
        let jpeg = photo.size.width > 0 && max(photo.size.width, photo.size.height) <= 512
            ? photo.jpegData(compressionQuality: 0.75) : nil
        return PhoneProfile(name: metadata.author, jpeg: jpeg)
    }

    @concurrent static func read(_ capture: MediaCapture, targets: [PhoneMembership], sender: String) async throws -> Self {
        let file: URL
        let type: UInt8
        switch capture {
        case let .photo(url): file = url; type = url.pathExtension.lowercased() == "heic" ? 2 : 1
        case let .movie(url): file = url; type = url.pathExtension.lowercased() == "mov" ? 4 : 3
        }
        let bytes = try Data(contentsOf: file, options: .mappedIfSafe)
        guard (1...PeerDriveMedia.maximum).contains(bytes.count) else { throw PushError.invalid }
        let detected = type == 2 && bytes.starts(with: [0xff, 0xd8]) ? UInt8(1) : type
        return Self(bytes: bytes, type: detected, targets: targets, sender: sender, toEveryone: true)
    }
}

/// Injectable storage transport seam for `PhoneMedia` (defaults to live `PeerStorage`).
nonisolated struct PeerDeliveryTransport: Sendable {
    var upload: @Sendable (Data) async throws -> String
    var download: @Sendable (String, Int) async throws -> Data
    var delete: @Sendable (String, AccountScope?) async throws -> Void
    var sweepExpired: @Sendable (TimeInterval, Date, AccountScope) async throws -> Int
    var purgeAll: @Sendable (AccountScope) async -> Void

    static func live(_ storage: PeerStorage = PeerStorage()) -> Self {
        Self(
            upload: { try await storage.upload($0) },
            download: { try await storage.download(fileID: $0, limit: $1) },
            delete: { try await storage.delete(fileID: $0, expectedAccount: $1) },
            sweepExpired: { try await storage.sweepExpiredDeliveries(olderThan: $0, now: $1, account: $2) },
            purgeAll: { await storage.purgeAllDeliveries(account: $0) }
        )
    }
}

private nonisolated struct ActiveTransferKey: Hashable, Sendable {
    enum Kind: UInt8, Hashable, Sendable {
        case media = 1
        case profile = 6
        case roster = 7
        case picture = 8

        init(snapshot: UInt8) { self = Kind(rawValue: snapshot) ?? .profile }
    }

    let route: String
    let kind: Kind
    let id: String

    init(route: String, kind: Kind, id: UUID) {
        self.route = route
        self.kind = kind
        self.id = id.uuidString.lowercased()
    }
}

private nonisolated struct PendingDriveMediaItem: Codable, Equatable, Sendable {
    var peer: Data
    var route: String
    let pointer: PeerDriveMedia
    var committedToInbox: Bool
    var forwardedToPeers: Bool
    var bridgedToCloud: Bool
    var firstSeenMS: Int64

    init(
        peer: Data,
        route: String,
        pointer: PeerDriveMedia,
        committedToInbox: Bool = false,
        forwardedToPeers: Bool = false,
        bridgedToCloud: Bool = false,
        firstSeenMS: Int64 = PeerDriveMedia.nowMS
    ) {
        self.peer = peer
        self.route = route
        self.pointer = pointer
        self.committedToInbox = committedToInbox
        self.forwardedToPeers = forwardedToPeers
        self.bridgedToCloud = bridgedToCloud
        self.firstSeenMS = firstSeenMS
    }

    enum CodingKeys: String, CodingKey {
        case peer, route, pointer, committedToInbox, forwardedToPeers, bridgedToCloud, firstSeenMS
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        peer = try c.decode(Data.self, forKey: .peer)
        route = try c.decode(String.self, forKey: .route)
        pointer = try c.decode(PeerDriveMedia.self, forKey: .pointer)
        committedToInbox = try c.decodeIfPresent(Bool.self, forKey: .committedToInbox) ?? false
        forwardedToPeers = try c.decodeIfPresent(Bool.self, forKey: .forwardedToPeers) ?? false
        bridgedToCloud = try c.decodeIfPresent(Bool.self, forKey: .bridgedToCloud) ?? false
        firstSeenMS = try c.decodeIfPresent(Int64.self, forKey: .firstSeenMS) ?? pointer.sent
    }
}

private nonisolated struct PendingDriveSnapshotItem: Codable, Equatable, Sendable {
    var peer: Data
    var route: String?
    let pointer: PeerDriveSnapshot
    var firstSeenMS: Int64

    init(peer: Data, route: String? = nil, pointer: PeerDriveSnapshot, firstSeenMS: Int64 = PeerDriveMedia.nowMS) {
        self.peer = peer
        self.route = route
        self.pointer = pointer
        self.firstSeenMS = firstSeenMS
    }

    var scopeKey: String { route ?? peer.pushBase64 }

    enum CodingKeys: String, CodingKey {
        case peer, route, pointer, firstSeenMS
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        peer = try c.decode(Data.self, forKey: .peer)
        route = try c.decodeIfPresent(String.self, forKey: .route)
        pointer = try c.decode(PeerDriveSnapshot.self, forKey: .pointer)
        firstSeenMS = try c.decodeIfPresent(Int64.self, forKey: .firstSeenMS) ?? pointer.sent
    }
}

private nonisolated struct TrackedDriveUpload: Codable, Equatable, Sendable {
    let transferID: UUID
    let fileID: String
    var pendingPeers: Set<String>
    var createdAtMS: Int64
    let group: UUID?

    init(transferID: UUID, fileID: String, pendingPeers: Set<String>, createdAtMS: Int64, group: UUID? = nil) {
        self.transferID = transferID
        self.fileID = fileID
        self.pendingPeers = pendingPeers
        self.createdAtMS = createdAtMS
        self.group = group
    }

    enum CodingKeys: String, CodingKey {
        case transferID, fileID, pendingPeers, createdAtMS, group
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        transferID = try c.decode(UUID.self, forKey: .transferID)
        fileID = try c.decode(String.self, forKey: .fileID)
        pendingPeers = try c.decode(Set<String>.self, forKey: .pendingPeers)
        createdAtMS = try c.decode(Int64.self, forKey: .createdAtMS)
        group = try c.decodeIfPresent(UUID.self, forKey: .group)
    }
}

/// Durable retry entry for an undelivered per-recipient `FPD1` pointer after a partial multi-recipient send (F074).
private nonisolated struct PendingOutboundPointer: Codable, Equatable, Sendable {
    let fileID: String
    var peer: Data
    let pointer: PeerDriveMedia
    var createdAtMS: Int64
    /// For `room`: everybody this flash was sent to while the group's room could not be read.
    var known: [Data]? = nil

    /// Stands for members who may have joined before a flash was sent without a look at the room.
    static let room = Data("room".utf8)
}

/// Encrypted delivery engine for cross-platform (iPhone ↔ Android) paired groups.
/// Senders upload one sealed blob per group to their native cloud,
/// notify peers via encrypted `peerPush` pointers (`FPD1`/`FPD3`), and delete blobs once all
/// recipients send back silent `FPD2` delivery receipts (or after 24 hours).
@MainActor
final class PhoneMedia {
    struct SessionID: Hashable {
        let local: Data
        let peer: Data
    }

    /// Scoped in-memory snapshot cache key so rejoining at a higher generation or rotating local
    /// identity always publishes fresh profile and roster snapshots (F157).
    struct SnapshotCacheKey: Hashable, Sendable {
        let local: Data
        let group: UUID
        let peer: Data
        let owned: Bool
        let generation: Int64

        init(row: PhoneMembership, local: Data) {
            self.local = local
            self.group = row.group
            self.peer = row.peer
            self.owned = row.owned
            self.generation = row.generation
        }
    }

    typealias CloudBridgeHandler = @MainActor (_ groupID: UUID, _ plaintext: Data, _ type: UInt8, _ account: String,
                                                  _ alreadyReached: Set<Data>) async throws -> Void
    typealias RosterSnapshotProvider = @MainActor (PhoneMembership) async -> Data?
    typealias ProfilePayloadProvider = @MainActor () async -> Data?

    static let shared = PhoneMedia()

    nonisolated static let pendingMediaBaseKey = "drive.pending.media.v1"
    nonisolated static let pendingSnapshotsBaseKey = "drive.pending.snapshots.v1"
    nonisolated static let trackedUploadsBaseKey = "drive.tracked.uploads.v1"
    nonisolated static let outboundPointersBaseKey = "drive.outbound.pointers.v1"
    nonisolated static let lastZoneSweepBaseKey = "drive.last.zone.sweep.v1"

    nonisolated static let maxTrackedUploads = 256
    nonisolated static let maxOutboundPointers = 256
    nonisolated static let maxDeleteRetryAgeMS: Int64 = 7 * 86_400_000
    nonisolated static let zoneSweepIntervalSeconds: TimeInterval = 6 * 3_600

    private let pushOverride: PeerPush?
    private var push: PeerPush { pushOverride ?? .shared }
    private let transport: PeerDeliveryTransport
    private let notifications: InboxNotificationReconciler
    private let nowMS: () -> Int64
    private let monotonicNow: () -> ContinuousClock.Instant
    private let applicationState: @MainActor () -> UIApplication.State
    private let inboxDirectoryOverride: URL?
    private let loadInboxAction: @MainActor () async -> Void
    private let cloudBridge: CloudBridgeHandler
    private let rosterSnapshotProvider: RosterSnapshotProvider
    private let pictureSnapshotProvider: RosterSnapshotProvider
    private let profilePayloadProvider: ProfilePayloadProvider
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "PhoneMedia")

    private var syncTask: Task<Void, Never>?
    private var syncGeneration: UInt64 = 0

    /// Account-scoped session isolation (F016). `signedOut == true` blocks all persisted reads/writes until switched back.
    private var scopedAccount: String?
    private var signedOut = false

    private var activeDownloads = Set<ActiveTransferKey>()
    private var inFlightDeletions = Set<String>()
    private var lastProfileDigest = [SnapshotCacheKey: Data]()
    private var lastRosterDigest = [SnapshotCacheKey: Data]()
    private var lastPictureDigest = [SnapshotCacheKey: Data]()
    private var lastRosterRequest = [PhoneMembership.ID: ContinuousClock.Instant]()
    private var lastDuplicateAck = [ActiveTransferKey: ContinuousClock.Instant]()

    init(
        push: PeerPush? = nil,
        transport: PeerDeliveryTransport = .live(),
        notifications: InboxNotificationReconciler = .shared,
        account: String? = nil,
        nowMS: @escaping () -> Int64 = { PeerDriveMedia.nowMS },
        monotonicNow: @escaping () -> ContinuousClock.Instant = { ContinuousClock.now },
        applicationState: @escaping @MainActor () -> UIApplication.State = { UIApplication.shared.applicationState },
        inboxDirectory: URL? = nil,
        loadInbox: (@MainActor () async -> Void)? = nil,
        cloudBridge: CloudBridgeHandler? = nil,
        rosterSnapshot: RosterSnapshotProvider? = nil,
        pictureSnapshot: RosterSnapshotProvider? = nil,
        profilePayload: ProfilePayloadProvider? = nil
    ) {
        self.pushOverride = push
        self.transport = transport
        self.notifications = notifications
        self.nowMS = nowMS
        self.monotonicNow = monotonicNow
        self.applicationState = applicationState
        self.inboxDirectoryOverride = inboxDirectory
        self.loadInboxAction = loadInbox ?? { await CKContainer.flashpaper.loadInbox().value }
        self.cloudBridge = cloudBridge ?? { groupID, plaintext, type, expectedAccount, alreadyReached in
            try await CKContainer.flashpaper.bridgePeerMediaToCloud(
                groupID: groupID,
                plaintext: plaintext,
                type: type,
                expectedAccount: expectedAccount,
                skipping: alreadyReached
            )
        }
        self.pictureSnapshotProvider = pictureSnapshot ?? { row in await PhoneGroupPicture.snapshot(for: row) }
        self.rosterSnapshotProvider = rosterSnapshot ?? { row in await PhoneRoster.snapshot(for: row) }
        self.profilePayloadProvider = profilePayload ?? {
            guard let alias = Current.cloudKitUserSubject.value else { return nil }
            return await PhoneRoster.profilePayload(alias)
        }
        self.scopedAccount = account ?? AccountScope.current(defaults: (push ?? .shared).defaults)?.recordName
        if let push {
            push.mediaObserver = self
        }
    }

    /// One-time migration binding pre-existing bare global `PhoneMedia` UserDefaults keys strictly to
    /// `establishedAccount` and removing the bare keys so another iCloud account can never read or prune them (F016).
    nonisolated static func migrateLegacyStorage(for account: String?, defaults: UserDefaults = .standard) {
        let legacyKeys = [
            pendingMediaBaseKey,
            pendingSnapshotsBaseKey,
            trackedUploadsBaseKey,
            outboundPointersBaseKey,
            lastZoneSweepBaseKey,
        ]
        if let scope = AccountScope(recordName: account) {
            for base in legacyKeys {
                let scoped = scope.key(base)
                if defaults.object(forKey: scoped) == nil, let value = defaults.object(forKey: base) {
                    defaults.set(value, forKey: scoped)
                }
            }
        }
        for base in legacyKeys {
            defaults.removeObject(forKey: base)
        }
    }

    nonisolated static func pendingNotificationID(route: String, id: UUID) -> String {
        "\(route):\(id.uuidString.lowercased())"
    }

    private func resolvedAccount() -> String? {
        guard !signedOut else { return nil }
        let currentDefaultsAccount = AccountScope.current(defaults: push.defaults)?.recordName
        if let scopedAccount {
            // If UserDefaults has an established account and it differs from our scoped account,
            // refuse cross-account storage access until `switchAccount(to:)` completes (F016).
            if let currentDefaultsAccount, currentDefaultsAccount != scopedAccount {
                return nil
            }
            return scopedAccount
        }
        return currentDefaultsAccount
    }

    private func storageKey(_ base: String, account: String?) -> String? {
        guard let scope = AccountScope(recordName: account) else { return nil }
        return scope.key(base)
    }

    /// Switches `PhoneMedia` to a new iCloud account (or `nil` on sign-out), cancelling active sync,
    /// invalidating in-flight tasks via `syncGeneration`, and clearing all in-memory caches (F016, F157, F165).
    func switchAccount(to account: String?) {
        stop()
        scopedAccount = account
        signedOut = (account == nil)
        activeDownloads.removeAll()
        inFlightDeletions.removeAll()
        lastProfileDigest.removeAll()
        lastRosterDigest.removeAll()
        lastPictureDigest.removeAll()
        lastRosterRequest.removeAll()
        lastDuplicateAck.removeAll()
    }

    func stop() {
        syncGeneration &+= 1
        syncTask?.cancel()
        syncTask = nil
    }

    var isSyncRunning: Bool { syncTask != nil }

    /// Synchronously migrates pending media, pending snapshots, tracked upload pendingPeers, and
    /// outbound pointer retries across an FPK1/FPK2 key rotation BEFORE `PhoneMedia.refresh()` inspects memberships (F015).
    func migratePeerRoute(from oldPeer: Data, to newPeer: Data, oldRoute: String, newRoute: String) {
        guard let account = resolvedAccount() else { return }
        if oldRoute != newRoute || oldPeer != newPeer {
            let media = loadPendingMedia(account: account).map { item -> PendingDriveMediaItem in
                guard item.route == oldRoute || item.peer == oldPeer else { return item }
                var updated = item
                if item.peer == oldPeer { updated.peer = newPeer }
                if item.route == oldRoute { updated.route = newRoute }
                return updated
            }
            savePendingMedia(media, account: account)

            let snapshots = loadPendingSnapshots(account: account).map { item -> PendingDriveSnapshotItem in
                guard item.peer == oldPeer || item.route == oldRoute else { return item }
                var updated = item
                if item.peer == oldPeer { updated.peer = newPeer }
                if item.route == oldRoute || (item.route == nil && item.peer == oldPeer) { updated.route = newRoute }
                return updated
            }
            savePendingSnapshots(snapshots, account: account)
        }

        if oldPeer != newPeer {
            let oldKey = oldPeer.pushBase64
            let newKey = newPeer.pushBase64
            var uploads = loadTrackedUploads(account: account)
            var uploadsChanged = false
            for idx in uploads.indices where uploads[idx].pendingPeers.remove(oldKey) != nil {
                uploads[idx].pendingPeers.insert(newKey)
                uploadsChanged = true
            }
            if uploadsChanged {
                saveTrackedUploads(uploads, account: account)
            }

            let outbound = loadOutboundPointers(account: account).map { item -> PendingOutboundPointer in
                guard item.peer == oldPeer else { return item }
                var updated = item
                updated.peer = newPeer
                return updated
            }
            saveOutboundPointers(outbound, account: account)
        }
    }

    func migrateRoute(from oldRoute: String, to newRoute: String) {
        guard oldRoute != newRoute, let account = resolvedAccount() else { return }
        let updated = loadPendingMedia(account: account).map { item -> PendingDriveMediaItem in
            guard item.route == oldRoute else { return item }
            var next = item
            next.route = newRoute
            return next
        }
        savePendingMedia(updated, account: account)
        let updatedSnapshots = loadPendingSnapshots(account: account).map { item -> PendingDriveSnapshotItem in
            guard item.route == oldRoute else { return item }
            var next = item
            next.route = newRoute
            return next
        }
        savePendingSnapshots(updatedSnapshots, account: account)
    }

    func retireRoute(_ route: String) {
        guard let account = resolvedAccount() else { return }
        discardPendingMedia(matching: { $0.route == route }, account: account)
        let remainingSnapshots = loadPendingSnapshots(account: account).filter { $0.route != route }
        savePendingSnapshots(remainingSnapshots, account: account)
    }

    /// Prunes queued items and tracked upload expectations for an unpaired/removed peer (F074, F166).
    func retirePeer(_ peer: Data) {
        guard let account = resolvedAccount() else { return }
        discardPendingMedia(matching: { $0.peer == peer }, account: account)
        let remainingSnapshots = loadPendingSnapshots(account: account).filter { $0.peer != peer }
        savePendingSnapshots(remainingSnapshots, account: account)
        let remainingOutbound = loadOutboundPointers(account: account).filter { $0.peer != peer }
        saveOutboundPointers(remainingOutbound, account: account)

        let peerKey = peer.pushBase64
        var uploads = loadTrackedUploads(account: account)
        var emptiedFileIDs = [String]()
        var changed = false
        for index in uploads.indices where uploads[index].pendingPeers.remove(peerKey) != nil {
            changed = true
            if uploads[index].pendingPeers.isEmpty {
                emptiedFileIDs.append(uploads[index].fileID)
            }
        }
        if changed {
            saveTrackedUploads(uploads, account: account)
            for fileID in emptiedFileIDs {
                Task { await self.deleteDelivery(fileID, account: account) }
            }
        }
    }

    /// Purges all local pending/tracked cross-platform state AND all private `PhoneDeliveries`
    /// CloudKit records/CKShares when the user runs Reset Keys (F138, F166).
    func purgeAllForKeyReset() async {
        stop()
        let account = resolvedAccount()
        if let account {
            discardPendingMedia(matching: { _ in true }, account: account)
            savePendingSnapshots([], account: account)
            saveOutboundPointers([], account: account)
            saveTrackedUploads([], account: account)
            if let sweepKey = storageKey(Self.lastZoneSweepBaseKey, account: account) {
                push.defaults.removeObject(forKey: sweepKey)
            }
            if let scope = AccountScope(recordName: account) {
                await transport.purgeAll(scope)
            }
        }
        activeDownloads.removeAll()
        inFlightDeletions.removeAll()
        lastProfileDigest.removeAll()
        lastRosterDigest.removeAll()
        lastPictureDigest.removeAll()
        lastRosterRequest.removeAll()
        lastDuplicateAck.removeAll()
    }

    /// Removes tracked uploads whose underlying `PhoneDelivery` records were deleted by Flush Server Messages (F138).
    func didFlushDeliveryRecordNames(_ recordNames: Set<String>, account: String) {
        guard !recordNames.isEmpty, resolvedAccount() == account else { return }
        let uploads = loadTrackedUploads(account: account)
        var removedFileIDs = Set<String>()
        let remaining = uploads.filter { upload in
            if let parts = try? PeerStorage.shareParts(upload.fileID), recordNames.contains(parts.name) {
                removedFileIDs.insert(upload.fileID)
                return false
            }
            return true
        }
        if remaining.count != uploads.count {
            saveTrackedUploads(remaining, account: account)
            let outbound = loadOutboundPointers(account: account).filter { !removedFileIDs.contains($0.fileID) }
            saveOutboundPointers(outbound, account: account)
        }
    }

    /// Owned groups loaded or were edited. Publish their new roster and picture, even if a sync is already running.
    func groupsDidChange() {
        Task { [weak self] in
            await self?.syncTask?.value
            self?.refresh()
        }
    }

    func refresh() {
        guard push.identity() != nil, let account = resolvedAccount() else { return stop() }
        pruneExpiredLocalState(account: account)
        guard syncTask == nil else { return }
        syncGeneration &+= 1
        let generation = syncGeneration
        syncTask = Task { [weak self] in
            guard let self else { return }
            defer {
                if self.syncGeneration == generation {
                    self.syncTask = nil
                }
            }
            guard self.syncGeneration == generation, !Task.isCancelled else { return }
            await self.retryPendingDeletions(account: account, generation: generation)
            guard self.syncGeneration == generation, !Task.isCancelled else { return }
            await self.retryPendingOutboundPointers(account: account, generation: generation)
            guard self.syncGeneration == generation, !Task.isCancelled else { return }
            await self.syncPendingDownloads(generation: generation)
            guard self.syncGeneration == generation, !Task.isCancelled else { return }
            await self.publishPendingProfilesAndRosters(generation: generation)
            guard self.syncGeneration == generation, !Task.isCancelled else { return }
            await self.sweepExpiredDeliveriesIfDue(account: account, generation: generation)
        }
    }

    /// Requests a fresh roster snapshot from the group owner over silent `FPD2`.
    func requestRoster(_ row: PhoneMembership) async {
        guard !row.owned, row.state == .member else { return }
        let ack = PeerDriveAck(
            kind: .rosterRequest,
            group: row.group,
            generation: row.generation,
            toOwner: true,
            id: UUID(),
            sent: nowMS()
        )
        try? await push.sendSilentControl(to: row.peer, payload: ack.encode(), group: row.group)
    }

    /// Sends a rate-limited `FPD2` ACK for an already-processed duplicate `FPD1` delivery (F080).
    func sendDuplicateMediaAck(for pointer: PeerDriveMedia, peer: Data, route: String) async {
        let key = ActiveTransferKey(route: route, kind: .media, id: pointer.id)
        let now = monotonicNow()
        if let prev = lastDuplicateAck[key], now - prev < .seconds(5) { return }
        lastDuplicateAck[key] = now
        await sendAck(
            kind: .media,
            group: pointer.group,
            generation: pointer.generation,
            toOwner: !pointer.toOwner,
            id: pointer.id,
            peer: peer
        )
    }

    /// Sends a rate-limited `FPD2` ACK for an already-processed duplicate `FPD3` snapshot (F080).
    func sendDuplicateSnapshotAck(for pointer: PeerDriveSnapshot, peer: Data, route: String) async {
        let key = ActiveTransferKey(route: route, kind: .init(snapshot: pointer.kind), id: pointer.id)
        let now = monotonicNow()
        if let prev = lastDuplicateAck[key], now - prev < .seconds(5) { return }
        lastDuplicateAck[key] = now
        await sendAck(
            kind: PeerDriveSnapshot.isOwnerKind(pointer.kind) ? .roster : .profile,
            group: pointer.group,
            generation: pointer.generation,
            toOwner: !pointer.toOwner,
            id: pointer.id,
            peer: peer
        )
    }

    func enqueue(
        _ payload: PhonePayload,
        id: UUID = UUID(),
        sent: Int64? = nil,
        expectedAccount: String? = nil,
        allowActiveSubset: Bool = false
    ) async throws {
        let account = expectedAccount ?? resolvedAccount()
        guard let account, resolvedAccount() == account,
              push.identity() != nil,
              (1...PeerDriveMedia.maximum).contains(payload.bytes.count),
              (1...4).contains(payload.type),
              !payload.targets.isEmpty else { throw PushError.unavailable }

        let initialMembers = push.mediaRows()
        let validatedTargets: [PhoneMembership]
        if allowActiveSubset {
            validatedTargets = payload.targets.filter { $0.state == .member && initialMembers.contains($0) }
            guard !validatedTargets.isEmpty else { return }
        } else {
            for row in payload.targets {
                guard row.state == .member, initialMembers.contains(row) else { throw PushError.invalid }
            }
            validatedTargets = payload.targets
        }

        // Group targets by group UUID so each group send uploads one shared encrypted CloudKit asset.
        let byGroup = Dictionary(grouping: validatedTargets, by: \.group)
        for (index, entry) in byGroup.enumerated() {
            try Task.checkCancellation()
            guard resolvedAccount() == account else { throw CloudKitSyncError.remoteIdentityChanged }

            let (groupID, groupTargets) = entry
            let transferID = index == 0 ? id : UUID()
            let sealed = try PeerDriveMedia.seal(
                plaintext: payload.bytes,
                group: groupID,
                type: payload.type,
                id: transferID
            )
            let fileID = try await CloudRetry.run { try await self.transport.upload(sealed.ciphertext) }

            // Re-verify active account and active memberships after upload suspension (F016, F081).
            guard resolvedAccount() == account else {
                await deleteDelivery(fileID, account: account)
                throw CloudKitSyncError.remoteIdentityChanged
            }
            // Without an answer from the room, somebody who just joined may be missing here.
            var mayHaveMissedMembers = false
            if payload.toEveryone { mayHaveMissedMembers = await push.rooms.freshen(groupID) == .failed }
            let currentMembers = push.mediaRows()
            let activeTargets = payload.toEveryone
                ? currentMembers.filter { $0.group == groupID && $0.state == .member && $0.owned == groupTargets[0].owned }
                : groupTargets.filter { $0.state == .member && currentMembers.contains($0) }
            guard !activeTargets.isEmpty else {
                await deleteDelivery(fileID, account: account)
                if allowActiveSubset { continue }
                throw PushError.invalid
            }

            // Always stamp TrackedDriveUpload.createdAtMS from local upload time, never a stale forwarded sent (F176).
            let uploadNow = nowMS()
            let pointerSent = sent ?? uploadNow
            var peerKeys = Set(activeTargets.map { $0.peer.pushBase64 })
            if mayHaveMissedMembers { peerKeys.insert(PendingOutboundPointer.room.pushBase64) }
            recordTrackedUpload(
                TrackedDriveUpload(
                    transferID: transferID,
                    fileID: fileID,
                    pendingPeers: peerKeys,
                    createdAtMS: uploadNow,
                    group: groupID
                ),
                account: account
            )

            var sentCount = 0
            var permanentlyPrunedPeers = Set<String>()
            var retryablePointers = [PendingOutboundPointer]()

            for (rowIndex, row) in activeTargets.enumerated() {
                if Task.isCancelled || resolvedAccount() != account {
                    if sentCount > 0 {
                        // Persist remaining recipients for retry instead of stranding the uploaded blob (F074).
                        for remaining in activeTargets[rowIndex...] {
                            let remPointer = PeerDriveMedia(
                                type: payload.type,
                                group: remaining.group,
                                generation: remaining.generation,
                                toOwner: remaining.sendsToOwner,
                                id: transferID,
                                sent: pointerSent,
                                size: payload.bytes.count,
                                contentKey: sealed.key,
                                fileID: fileID,
                                senderName: payload.sender ?? ""
                            )
                            retryablePointers.append(PendingOutboundPointer(
                                fileID: fileID,
                                peer: remaining.peer,
                                pointer: remPointer,
                                createdAtMS: uploadNow
                            ))
                        }
                        enqueueOutboundPointers(retryablePointers, account: account)
                    } else {
                        await deleteDelivery(fileID, account: account)
                    }
                    throw Task.isCancelled ? CancellationError() : CloudKitSyncError.remoteIdentityChanged
                }
                guard push.mediaRows().contains(row) else {
                    permanentlyPrunedPeers.insert(row.peer.pushBase64)
                    continue
                }
                let pointer = PeerDriveMedia(
                    type: payload.type,
                    group: row.group,
                    generation: row.generation,
                    toOwner: row.sendsToOwner,
                    id: transferID,
                    sent: pointerSent,
                    size: payload.bytes.count,
                    contentKey: sealed.key,
                    fileID: fileID,
                    senderName: payload.sender ?? ""
                )
                do {
                    try await CloudRetry.run(attempts: 3) {
                        try await self.push.sendMediaPointer(to: row.peer, pointer: pointer)
                    }
                    sentCount += 1
                } catch is CancellationError {
                    if sentCount > 0 {
                        retryablePointers.append(PendingOutboundPointer(
                            fileID: fileID,
                            peer: row.peer,
                            pointer: pointer,
                            createdAtMS: uploadNow
                        ))
                        for remaining in activeTargets[(rowIndex + 1)...] {
                            let remPointer = PeerDriveMedia(
                                type: payload.type,
                                group: remaining.group,
                                generation: remaining.generation,
                                toOwner: remaining.sendsToOwner,
                                id: transferID,
                                sent: pointerSent,
                                size: payload.bytes.count,
                                contentKey: sealed.key,
                                fileID: fileID,
                                senderName: payload.sender ?? ""
                            )
                            retryablePointers.append(PendingOutboundPointer(
                                fileID: fileID,
                                peer: remaining.peer,
                                pointer: remPointer,
                                createdAtMS: uploadNow
                            ))
                        }
                        enqueueOutboundPointers(retryablePointers, account: account)
                    } else {
                        await deleteDelivery(fileID, account: account)
                    }
                    throw CancellationError()
                } catch PushError.unavailable, PushError.invalid {
                    permanentlyPrunedPeers.insert(row.peer.pushBase64)
                } catch {
                    log.error("Peer media pointer delivery queued for durable retry")
                    retryablePointers.append(PendingOutboundPointer(
                        fileID: fileID,
                        peer: row.peer,
                        pointer: pointer,
                        createdAtMS: uploadNow
                    ))
                }
            }

            if !permanentlyPrunedPeers.isEmpty {
                removePendingPeers(permanentlyPrunedPeers, fromFileID: fileID, account: account)
            }

            // The media is safely uploaded. A push that keeps failing is retried later, even for a single recipient.
            if sentCount == 0, retryablePointers.isEmpty {
                removeOutboundPointers(forFileID: fileID, account: account)
                await deleteDelivery(fileID, account: account)
                throw PeerDriveError.deliveryFailed
            }

            if mayHaveMissedMembers {
                let pointer = PeerDriveMedia(
                    type: payload.type, group: groupID, generation: activeTargets[0].generation, toOwner: activeTargets[0].sendsToOwner,
                    id: transferID, sent: pointerSent, size: payload.bytes.count, contentKey: sealed.key, fileID: fileID,
                    senderName: payload.sender ?? ""
                )
                retryablePointers.append(PendingOutboundPointer(fileID: fileID, peer: PendingOutboundPointer.room, pointer: pointer,
                                                                createdAtMS: uploadNow, known: activeTargets.map(\.peer)))
            }
            if !retryablePointers.isEmpty {
                enqueueOutboundPointers(retryablePointers, account: account)
                Task { [weak self] in
                    try? await Task.sleep(for: .seconds(15))
                    self?.refresh()
                }
            }
        }
    }

    /// Called by `PeerPush` when an authenticated `FPD1` Drive media pointer arrives.
    func handleIncomingMediaPointer(
        _ pointer: PeerDriveMedia,
        peer: Data,
        route: String,
        systemAlert: Bool,
        replacingRemoteBox box: String,
        remoteRoute: String? = nil
    ) async -> UIBackgroundFetchResult {
        guard let account = resolvedAccount() else { return .noData }
        let members = push.mediaRows()
        guard let sender = members.first(where: { $0.peer == peer && pointer.matches($0, inbound: true) }) else {
            return .noData
        }
        let canonicalID = pointer.id.uuidString.lowercased()
        if push.hasSeenMedia(canonicalID, route: route, now: nowMS() / 1000) {
            await sendDuplicateMediaAck(for: pointer, peer: peer, route: route)
            return .noData
        }

        let item = PendingDriveMediaItem(peer: peer, route: route, pointer: pointer, firstSeenMS: nowMS())
        enqueuePendingMedia(item, account: account)

        let isBackground = applicationState() == .background
        let label = push.contacts().names[peer] ?? push.rooms.memberName(peer) ?? "A paired phone"
        let senderDisplay = pointer.senderName.isEmpty ? label : pointer.senderName
        let title = sender.title.isEmpty ? "Flashpaper" : sender.title
        let body = "\(senderDisplay) sent a \(pointer.isVideo ? "video" : "photo")."
        let notifID = Self.pendingNotificationID(route: route, id: pointer.id)

        notifications.recordPendingPeerMedia(notifID, foreground: !isBackground)
        if isBackground {
            await notifications.postPeerNotification(
                id: notifID,
                title: title,
                body: body,
                threadIdentifier: sender.group.uuidString,
                isMedia: true,
                replacingRemoteRoute: systemAlert ? remoteRoute ?? route : nil,
                replacingRemoteBox: systemAlert ? box : nil,
                unreadInboxCount: push.currentUnreadInboxURLs().count,
                silent: systemAlert
            )
            await pullMediaInBackground(expectedRoute: route, expectedID: pointer.id)
            if applicationState() == .background {
                notifications.dismissPeerMediaAlerts([notifID])
            }
        } else {
            await downloadMediaItem(item)
            await notifications.reconcile(unreadURLs: push.currentUnreadInboxURLs())
        }
        return .newData
    }

    /// Called by `PeerPush` when an authenticated silent `FPD3` profile/roster Drive pointer arrives.
    func handleIncomingSnapshot(_ pointer: PeerDriveSnapshot, peer: Data, route: String? = nil) async -> UIBackgroundFetchResult {
        guard let account = resolvedAccount(),
              push.memberships().contains(where: { $0.peer == peer && pointer.matches($0, inbound: true) }) else {
            return .noData
        }
        let item = PendingDriveSnapshotItem(peer: peer, route: route, pointer: pointer, firstSeenMS: nowMS())
        enqueuePendingSnapshot(item, account: account)
        await downloadSnapshotItem(item)
        return .newData
    }

    /// Called by `PeerPush` when an authenticated silent `FPD2` ACK or roster request arrives.
    func handleAck(_ ack: PeerDriveAck, peer: Data) async -> UIBackgroundFetchResult {
        guard let account = resolvedAccount(),
              let row = push.mediaRows().first(where: { $0.peer == peer && ack.matches($0, inbound: true) }) else {
            return .noData
        }
        if ack.kind == .rosterRequest {
            guard row.owned else { return .noData }
            // Measure 5-second throttle on a monotonic clock so backward wall-clock jumps never lock it out (F192).
            let now = monotonicNow()
            if let prev = lastRosterRequest[row.id], now - prev < .seconds(5) {
                return .noData
            }
            lastRosterRequest[row.id] = now
            await publishRoster(for: row, force: true)
            await publishPicture(for: row, force: true)
            return .newData
        }

        let peerKey = peer.pushBase64
        var uploads = loadTrackedUploads(account: account)
        var matched = false
        var emptiedFileIDs = [String]()
        for index in uploads.indices where uploads[index].transferID == ack.id {
            if uploads[index].pendingPeers.remove(peerKey) != nil {
                matched = true
                removeOutboundPointer(fileID: uploads[index].fileID, peer: peer, account: account)
                if uploads[index].pendingPeers.isEmpty {
                    emptiedFileIDs.append(uploads[index].fileID)
                }
            }
        }
        guard matched else { return .noData }
        saveTrackedUploads(uploads, account: account)
        for fileID in emptiedFileIDs {
            await deleteDelivery(fileID, account: account)
        }
        return .newData
    }

    func syncPendingDownloads(generation: UInt64? = nil) async {
        guard let account = resolvedAccount() else { return }
        for item in loadPendingMedia(account: account) {
            guard !Task.isCancelled, generation == nil || syncGeneration == generation else { return }
            await downloadMediaItem(item)
        }
        for item in loadPendingSnapshots(account: account) {
            guard !Task.isCancelled, generation == nil || syncGeneration == generation else { return }
            await downloadSnapshotItem(item)
        }
    }

    // MARK: - Private Download, Forwarding & Retry

    /// Queues a flash for members it missed because the room could not be read when it was sent.
    private func addMissedMembers(_ item: PendingOutboundPointer, account: String) async {
        guard await push.rooms.freshen(item.pointer.group) != .failed, resolvedAccount() == account else { return }
        let known = item.known ?? []
        let missed = push.mediaRows().filter {
            $0.group == item.pointer.group && $0.state == .member && ($0.owned || $0.isDirect == true) && !known.contains($0.peer)
        }
        var uploads = loadTrackedUploads(account: account)
        if let index = uploads.firstIndex(where: { $0.fileID == item.fileID }) {
            uploads[index].pendingPeers.formUnion(missed.map(\.peer.pushBase64))
            saveTrackedUploads(uploads, account: account)
            enqueueOutboundPointers(missed.map {
                PendingOutboundPointer(fileID: item.fileID, peer: $0.peer, pointer: item.pointer.addressed(to: $0), createdAtMS: item.createdAtMS)
            }, account: account)
        }
        removeOutboundPointer(fileID: item.fileID, peer: item.peer, account: account)
        removePendingPeers([item.peer.pushBase64], fromFileID: item.fileID, account: account)
    }

    /// True while a member's flash for the rest of an owned group is still waiting on this phone.
    func isForwarding(_ group: UUID) -> Bool {
        loadPendingMedia(account: resolvedAccount()).contains { $0.pointer.toOwner && $0.pointer.group == group }
    }

    private func retryPendingOutboundPointers(account: String, generation: UInt64) async {
        let now = nowMS()
        let cutoff = now - PeerDriveMedia.dayMS
        for item in loadOutboundPointers(account: account) where item.peer == PendingOutboundPointer.room && item.createdAtMS >= cutoff {
            guard !Task.isCancelled, syncGeneration == generation, resolvedAccount() == account else { return }
            await addMissedMembers(item, account: account)
        }
        // A flash whose room still cannot be read waits for the next pass, until it is too old.
        let pending = loadOutboundPointers(account: account).filter {
            $0.peer != PendingOutboundPointer.room || min($0.createdAtMS, now) < cutoff
        }
        guard !pending.isEmpty else { return }

        for item in pending {
            guard !Task.isCancelled, syncGeneration == generation, resolvedAccount() == account else { return }
            let effectiveCreated = min(item.createdAtMS, now)
            if effectiveCreated < cutoff {
                removeOutboundPointer(fileID: item.fileID, peer: item.peer, account: account)
                continue
            }
            let uploads = loadTrackedUploads(account: account)
            guard let upload = uploads.first(where: { $0.fileID == item.fileID }),
                  upload.pendingPeers.contains(item.peer.pushBase64) else {
                removeOutboundPointer(fileID: item.fileID, peer: item.peer, account: account)
                continue
            }
            let isStillMember = push.mediaRows().contains {
                $0.peer == item.peer && item.pointer.matches($0, inbound: false)
            }
            guard isStillMember else {
                removeOutboundPointer(fileID: item.fileID, peer: item.peer, account: account)
                removePendingPeers([item.peer.pushBase64], fromFileID: item.fileID, account: account)
                continue
            }
            do {
                try await push.sendMediaPointer(to: item.peer, pointer: item.pointer)
                removeOutboundPointer(fileID: item.fileID, peer: item.peer, account: account)
            } catch is CancellationError {
                return
            } catch PushError.unavailable, PushError.invalid {
                removeOutboundPointer(fileID: item.fileID, peer: item.peer, account: account)
                removePendingPeers([item.peer.pushBase64], fromFileID: item.fileID, account: account)
            } catch {
                log.error("Outbound peer media pointer retry deferred")
            }
        }
    }

    @MainActor
    private final class BackgroundTaskHandle {
        private var id: UIBackgroundTaskIdentifier = .invalid

        func set(_ id: UIBackgroundTaskIdentifier) {
            self.id = id
        }

        func end(on app: UIApplication) {
            guard id != .invalid else { return }
            let active = id
            id = .invalid
            app.endBackgroundTask(active)
        }
    }

    private func pullMediaInBackground(expectedRoute: String, expectedID: UUID) async {
        let app = UIApplication.shared
        let handle = BackgroundTaskHandle()
        let task = Task { [weak self] in
            guard let self, let account = self.resolvedAccount() else { return }
            let expectedLower = expectedID.uuidString.lowercased()
            if let item = self.loadPendingMedia(account: account).first(where: {
                $0.route == expectedRoute && $0.pointer.id.uuidString.lowercased() == expectedLower
            }) {
                await self.downloadMediaItem(item)
            }
            await self.syncPendingDownloads()
        }
        handle.set(app.beginBackgroundTask(withName: "FlashpaperDriveMediaSync") {
            task.cancel()
            Task { @MainActor in
                handle.end(on: app)
            }
        })
        defer { handle.end(on: app) }
        await task.value
    }

    private func downloadAndOpenMedia(_ pointer: PeerDriveMedia) async throws -> Data {
        let ciphertext = try await transport.download(pointer.fileID, pointer.size + 28)
        return try pointer.open(ciphertext: ciphertext)
    }

    private func downloadAndOpenSnapshot(_ pointer: PeerDriveSnapshot) async throws -> Data {
        let ciphertext = try await transport.download(pointer.fileID, pointer.size + 28)
        return try pointer.open(ciphertext: ciphertext)
    }

    private func downloadMediaItem(_ item: PendingDriveMediaItem) async {
        guard let account = resolvedAccount() else { return }
        let pointer = item.pointer
        let canonicalID = pointer.id.uuidString.lowercased()
        let transferKey = ActiveTransferKey(route: item.route, kind: .media, id: pointer.id)
        guard !activeDownloads.contains(transferKey) else { return }

        let members = push.mediaRows()
        guard let sender = members.first(where: { $0.peer == item.peer && pointer.matches($0, inbound: true) }) else {
            discardPendingMedia(
                matching: { $0.route == item.route && $0.pointer.id.uuidString.lowercased() == canonicalID },
                account: account
            )
            return
        }
        if push.hasSeenMedia(canonicalID, route: item.route, now: nowMS() / 1000) {
            discardPendingMedia(
                matching: { $0.route == item.route && $0.pointer.id.uuidString.lowercased() == canonicalID },
                account: account
            )
            await sendDuplicateMediaAck(for: pointer, peer: item.peer, route: item.route)
            return
        }

        activeDownloads.insert(transferKey)
        defer { activeDownloads.remove(transferKey) }
        let notifID = Self.pendingNotificationID(route: item.route, id: pointer.id)
        notifications.recordPeerMediaProgress(notifID)

        var mutableItem = item
        do {
            let plaintext = try await downloadAndOpenMedia(pointer)

            try Task.checkCancellation()
            guard resolvedAccount() == account else { return }
            let postDownloadMembers = push.mediaRows()
            guard let postSender = postDownloadMembers.first(where: {
                $0.id == sender.id && $0.generation == sender.generation && $0.state == .member
            }) else {
                discardPendingMedia(
                    matching: { $0.route == item.route && $0.pointer.id.uuidString.lowercased() == canonicalID },
                    account: account
                )
                return
            }

            if !mutableItem.committedToInbox {
                let committedURL = try commitToInbox(
                    plaintext: plaintext,
                    type: pointer.type,
                    id: pointer.id,
                    sent: pointer.sent,
                    route: item.route,
                    account: account
                )
                mutableItem.committedToInbox = true
                updatePendingMediaItem(mutableItem, account: account)

                await loadInboxAction()
                let unreadURLs = push.currentUnreadInboxURLs()
                let senderName = push.profile(for: postSender)?.name ?? (pointer.senderName.isEmpty ? nil : pointer.senderName)
                let title: String = if let senderName, !senderName.isEmpty {
                    pointer.isVideo ? L10n.videoFrom(senderName) : L10n.photoFrom(senderName)
                } else {
                    pointer.isVideo ? "New Video" : "New Photo"
                }
                await notifications.resolvePendingPeerMedia(
                    notifID,
                    deliveredTap: DeliveredTapNotification(
                        tapID: committedURL.lastPathComponent,
                        title: title,
                        groupID: pointer.group.uuidString,
                        groupName: postSender.title
                    ),
                    unreadURLs: unreadURLs,
                    postDeliveryAlert: applicationState() == .background
                )
            }

            // Owner-to-member forwarding (both cross-platform peers AND native CloudKit recipients)
            // MUST succeed before marking seen, deleting pendingMedia, and sending FPD2 ACK (F022, F045, F081).
            if postSender.owned {
                // Finds people who joined while this phone was off, and whether the sender reached them itself.
                if !mutableItem.forwardedToPeers { await push.rooms.freshen(pointer.group) }
                try Task.checkCancellation()
                guard resolvedAccount() == account else { return }
                let currentMembers = push.memberships()
                guard let currentSender = currentMembers.first(where: {
                    $0.id == sender.id && $0.generation == sender.generation && $0.state == .member
                }) else { return }

                // A sender with a room card has already sent to everyone else who has one.
                let isDirectSender = push.rooms.reaches(currentSender.peer, group: pointer.group)
                if !mutableItem.forwardedToPeers {
                    let others = pointer.forwardingTargets(from: currentSender, members: currentMembers)
                        .filter { !isDirectSender || !push.rooms.reaches($0.peer, group: pointer.group) }
                    if !others.isEmpty {
                        // Use published profile name or verified senderName — never private local nicknames (F076).
                        let verifiedSenderName = push.profile(for: currentSender)?.name ?? pointer.senderName
                        // Fresh local UUID (F161) and current local upload time (F176); never swallow errors or CancellationError (F022).
                        try await enqueue(
                            PhonePayload(bytes: plaintext, type: pointer.type, targets: others, sender: verifiedSenderName),
                            id: UUID(),
                            sent: nowMS(),
                            expectedAccount: account,
                            allowActiveSubset: true
                        )
                    }
                    mutableItem.forwardedToPeers = true
                    updatePendingMediaItem(mutableItem, account: account)
                }

                if !mutableItem.bridgedToCloud {
                    try Task.checkCancellation()
                    guard resolvedAccount() == account else { return }
                    try await cloudBridge(pointer.group, plaintext, pointer.type, account,
                                          isDirectSender ? push.rooms.reachableCloudTags(pointer.group) : [])
                    mutableItem.bridgedToCloud = true
                    updatePendingMediaItem(mutableItem, account: account)
                }
            }

            try Task.checkCancellation()
            guard resolvedAccount() == account else { return }

            push.markMediaSeen(canonicalID, route: item.route, now: nowMS() / 1000)
            removePendingMedia(route: item.route, id: pointer.id, account: account)
            notifications.dismissPeerMediaAlerts([notifID])

            await sendAck(
                kind: .media,
                group: pointer.group,
                generation: pointer.generation,
                toOwner: !pointer.toOwner,
                id: pointer.id,
                peer: item.peer
            )
        } catch is CancellationError {
            // Never swallow cancellation into a premature ACK; keep pendingMedia intact for retry (F022).
            return
        } catch PeerStorage.Failure.notFound, PeerStorage.Failure.invalid {
            // File expired, removed, or failed strict streaming/size validation (F089, F166).
            discardPendingMedia(
                matching: { $0.route == item.route && $0.pointer.id.uuidString.lowercased() == canonicalID },
                account: account
            )
        } catch PeerStorage.Failure.unsupportedFormat {
            log.error("Peer media uses an unsupported delivery format; waiting for app update")
            notifications.dismissPeerMediaAlerts([notifID])
        } catch let PeerStorage.Failure.environmentMismatch(expected, actual) {
            log.error("Peer media CloudKit environment mismatch: expected \(expected.rawValue, privacy: .public), got \(actual.rawValue, privacy: .public)")
            notifications.dismissPeerMediaAlerts([notifID])
        } catch {
            log.error("Drive media download or forwarding deferred: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func downloadSnapshotItem(_ item: PendingDriveSnapshotItem) async {
        guard let account = resolvedAccount() else { return }
        let pointer = item.pointer
        let canonicalID = pointer.id.uuidString.lowercased()
        let transferKey = ActiveTransferKey(route: item.scopeKey, kind: .init(snapshot: pointer.kind), id: pointer.id)
        guard !activeDownloads.contains(transferKey) else { return }

        guard let row = push.memberships().first(where: { $0.peer == item.peer && pointer.matches($0, inbound: true) }),
              let local = push.localKey(for: row)?.publicKey.rawRepresentation else {
            removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
            return
        }

        activeDownloads.insert(transferKey)
        defer { activeDownloads.remove(transferKey) }

        do {
            let plaintext = try await downloadAndOpenSnapshot(pointer)
            try Task.checkCancellation()
            guard resolvedAccount() == account else { return }

            if pointer.kind == PeerDriveSnapshot.rosterKind {
                guard !row.owned, let roster = await PhoneRoster.decode(plaintext, sent: pointer.sent) else {
                    // Reject corrupt roster payloads explicitly instead of silently ACKing them (F168).
                    log.error("Rejected corrupt FPD3 roster snapshot")
                    removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
                    return
                }
                push.remember(roster, for: row, local: local)
            } else if pointer.kind == PeerDriveSnapshot.pictureKind {
                guard !row.owned, let picture = await PhoneGroupPicture.decode(plaintext) else {
                    log.error("Rejected corrupt FPD3 group picture")
                    removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
                    return
                }
                push.remember(picture: picture, for: row, local: local)
            } else if pointer.kind == PeerDriveSnapshot.profileKind {
                guard let profile = PhoneProfile(payload: plaintext, sent: pointer.sent) else {
                    // Reject corrupt profile payloads explicitly instead of silently ACKing them (F168).
                    log.error("Rejected corrupt FPD3 profile snapshot")
                    removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
                    return
                }
                push.remember(.explicit(profile), for: row, local: local)
                if row.owned {
                    // Fan out updated roster to ALL OTHER active cross-platform members of this group (F167).
                    await fanOutRoster(forGroup: row.group, excluding: row.peer)
                }
            } else {
                removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
                return
            }

            if let route = item.route {
                push.markMediaSeen("snap:" + canonicalID, route: route, now: nowMS() / 1000)
            }
            removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
            await sendAck(
                kind: PeerDriveSnapshot.isOwnerKind(pointer.kind) ? .roster : .profile,
                group: pointer.group,
                generation: pointer.generation,
                toOwner: !pointer.toOwner,
                id: pointer.id,
                peer: item.peer
            )
        } catch is CancellationError {
            return
        } catch PeerStorage.Failure.notFound, PeerStorage.Failure.invalid {
            removePendingSnapshot(scopeKey: item.scopeKey, kind: pointer.kind, id: pointer.id, account: account)
        } catch PeerStorage.Failure.unsupportedFormat {
            log.error("Peer snapshot uses an unsupported delivery format; waiting for app update")
        } catch let PeerStorage.Failure.environmentMismatch(expected, actual) {
            log.error("Peer snapshot CloudKit environment mismatch: expected \(expected.rawValue, privacy: .public), got \(actual.rawValue, privacy: .public)")
        } catch {
            log.error("Drive snapshot download deferred")
        }
    }

    private func fanOutRoster(forGroup group: UUID, excluding senderPeer: Data) async {
        let siblings = push.memberships().filter {
            $0.owned && $0.state == .member && $0.group == group && $0.peer != senderPeer
        }
        for sibling in siblings {
            guard !Task.isCancelled else { return }
            await publishRoster(for: sibling, force: false)
        }
    }

    private func publishPendingProfilesAndRosters(generation: UInt64? = nil) async {
        let payload = await profilePayloadProvider()
        let profileDigest = payload.map { Data(SHA256.hash(data: $0)) }
        for row in push.memberships() where row.state == .member {
            guard !Task.isCancelled, generation == nil || syncGeneration == generation else { return }
            guard let local = push.localKey(for: row)?.publicKey.rawRepresentation else { continue }
            let cacheKey = SnapshotCacheKey(row: row, local: local)
            if let payload, let profileDigest, lastProfileDigest[cacheKey] != profileDigest {
                if await uploadAndSendSnapshot(
                    plaintext: payload,
                    kind: PeerDriveSnapshot.profileKind,
                    row: row,
                    toOwner: !row.owned
                ) {
                    guard generation == nil || syncGeneration == generation else { return }
                    lastProfileDigest[cacheKey] = profileDigest
                }
            }
            if row.owned {
                await publishRoster(for: row, force: false, generation: generation)
                await publishPicture(for: row, force: false, generation: generation)
            }
        }
    }

    /// Sends the owner's group picture when it is new to this member. The roster says when to draw a member grid instead.
    private func publishPicture(for row: PhoneMembership, force: Bool, generation: UInt64? = nil) async {
        guard row.owned, row.state == .member,
              let local = push.localKey(for: row)?.publicKey.rawRepresentation,
              let picture = await pictureSnapshotProvider(row) else { return }
        guard generation == nil || syncGeneration == generation else { return }
        let cacheKey = SnapshotCacheKey(row: row, local: local)
        let digest = Data(SHA256.hash(data: picture))
        guard force || lastPictureDigest[cacheKey] != digest else { return }
        if await uploadAndSendSnapshot(plaintext: picture, kind: PeerDriveSnapshot.pictureKind, row: row, toOwner: false) {
            guard generation == nil || syncGeneration == generation else { return }
            lastPictureDigest[cacheKey] = digest
        }
    }

    private func publishRoster(for row: PhoneMembership, force: Bool, generation: UInt64? = nil) async {
        guard row.owned, row.state == .member,
              let local = push.localKey(for: row)?.publicKey.rawRepresentation,
              let snapshot = await rosterSnapshotProvider(row) else { return }
        guard generation == nil || syncGeneration == generation else { return }
        let cacheKey = SnapshotCacheKey(row: row, local: local)
        let digest = Data(SHA256.hash(data: snapshot))
        guard force || lastRosterDigest[cacheKey] != digest else { return }
        if await uploadAndSendSnapshot(
            plaintext: snapshot,
            kind: PeerDriveSnapshot.rosterKind,
            row: row,
            toOwner: false
        ) {
            guard generation == nil || syncGeneration == generation else { return }
            lastRosterDigest[cacheKey] = digest
        }
    }

    private func uploadAndSendSnapshot(
        plaintext: Data,
        kind: UInt8,
        row: PhoneMembership,
        toOwner: Bool
    ) async -> Bool {
        guard let account = resolvedAccount() else { return false }
        let id = UUID()
        let now = nowMS()
        var uploadedFileID: String?
        do {
            let sealed = try PeerDriveSnapshot.seal(plaintext: plaintext, group: row.group, kind: kind, id: id)
            let fileID = try await transport.upload(sealed.ciphertext)
            uploadedFileID = fileID
            guard resolvedAccount() == account else {
                await deleteDelivery(fileID, account: account)
                return false
            }
            recordTrackedUpload(
                TrackedDriveUpload(
                    transferID: id,
                    fileID: fileID,
                    pendingPeers: [row.peer.pushBase64],
                    createdAtMS: now,
                    group: row.group
                ),
                account: account
            )
            let pointer = PeerDriveSnapshot(
                kind: kind,
                group: row.group,
                generation: row.generation,
                toOwner: toOwner,
                id: id,
                sent: now,
                size: plaintext.count,
                contentKey: sealed.key,
                fileID: fileID
            )
            try await push.sendSilentControl(to: row.peer, payload: pointer.encode(), group: row.group)
            return true
        } catch {
            if let uploadedFileID {
                await deleteDelivery(uploadedFileID, account: account)
            }
            return false
        }
    }

    private func sendAck(kind: PeerDriveAck.Kind, group: UUID, generation: Int64, toOwner: Bool, id: UUID, peer: Data) async {
        let ack = PeerDriveAck(
            kind: kind,
            group: group,
            generation: generation,
            toOwner: toOwner && !push.rooms.directRows(group).contains { $0.peer == peer },
            id: id,
            sent: nowMS()
        )
        try? await push.sendSilentControl(to: peer, payload: ack.encode(), group: group)
    }

    nonisolated static func commitToInbox(
        plaintext: Data,
        type: UInt8,
        id: UUID,
        sent: Int64,
        route: String? = nil,
        inbox: URL? = nil,
        account: String? = nil
    ) throws -> URL {
        let dir = inbox ?? URL.inboxURL(account: account)
        URL.ensureDirectoryExists(dir)
        let ext = PeerDriveMedia.extensions[Int(type)]
        let date = Date(timeIntervalSince1970: TimeInterval(sent) / 1000)
        let canonicalID = id.uuidString.lowercased()
        let dedupID = if let route, !route.isEmpty {
            "peer/\(route)/\(canonicalID)"
        } else {
            "peer/\(canonicalID)"
        }
        let destination = URL.inboxSaveURL(
            in: dir,
            deduplicationID: dedupID,
            pathExtension: ext,
            date: date
        )
        if FileManager.default.fileExists(atPath: destination.path) {
            return destination
        }
        try plaintext.write(to: destination, options: [.atomic, PeerDataProtection.writingOption])
        return destination
    }

    private func commitToInbox(plaintext: Data, type: UInt8, id: UUID, sent: Int64, route: String, account: String?) throws -> URL {
        try Self.commitToInbox(
            plaintext: plaintext,
            type: type,
            id: id,
            sent: sent,
            route: route,
            inbox: inboxDirectoryOverride,
            account: account
        )
    }

    // MARK: - Persistent Account-Scoped Local Queues

    private func loadPendingMedia(account: String?) -> [PendingDriveMediaItem] {
        guard let key = storageKey(Self.pendingMediaBaseKey, account: account),
              let data = push.defaults.data(forKey: key) else { return [] }
        return (try? JSONDecoder().decode([PendingDriveMediaItem].self, from: data)) ?? []
    }

    private func savePendingMedia(_ list: [PendingDriveMediaItem], account: String?) {
        guard let key = storageKey(Self.pendingMediaBaseKey, account: account) else { return }
        if list.isEmpty {
            push.defaults.removeObject(forKey: key)
        } else if let data = try? JSONEncoder().encode(Array(list.suffix(128))) {
            push.defaults.set(data, forKey: key)
        }
    }

    private func enqueuePendingMedia(_ item: PendingDriveMediaItem, account: String?) {
        let canonicalID = item.pointer.id.uuidString.lowercased()
        var list = loadPendingMedia(account: account).filter {
            !($0.route == item.route && $0.pointer.id.uuidString.lowercased() == canonicalID)
        }
        list.append(item)
        savePendingMedia(list, account: account)
    }

    private func updatePendingMediaItem(_ item: PendingDriveMediaItem, account: String?) {
        let canonicalID = item.pointer.id.uuidString.lowercased()
        var list = loadPendingMedia(account: account)
        if let index = list.firstIndex(where: {
            $0.route == item.route && $0.pointer.id.uuidString.lowercased() == canonicalID
        }) {
            list[index] = item
            savePendingMedia(list, account: account)
        }
    }

    private func removePendingMedia(route: String, id: UUID, account: String?) {
        let canonicalID = id.uuidString.lowercased()
        let list = loadPendingMedia(account: account).filter {
            !($0.route == route && $0.pointer.id.uuidString.lowercased() == canonicalID)
        }
        savePendingMedia(list, account: account)
    }

    /// Centralized pending-media discard helper ensuring every removal resolves matching
    /// `InboxNotificationReconciler` alerts and reconciles Notification Center (F166).
    private func discardPendingMedia(
        matching predicate: (PendingDriveMediaItem) -> Bool,
        account: String?,
        reconcile: Bool = true
    ) {
        let existing = loadPendingMedia(account: account)
        let discarded = existing.filter(predicate)
        guard !discarded.isEmpty else { return }
        let remaining = existing.filter { !predicate($0) }
        savePendingMedia(remaining, account: account)
        var idsToDismiss = Set<String>()
        for item in discarded {
            idsToDismiss.insert(Self.pendingNotificationID(route: item.route, id: item.pointer.id))
            idsToDismiss.insert(item.pointer.id.uuidString)
            idsToDismiss.insert(item.pointer.id.uuidString.lowercased())
        }
        notifications.dismissPeerMediaAlerts(idsToDismiss)
        if reconcile {
            let unread = push.currentUnreadInboxURLs()
            Task { [notifications] in
                await notifications.reconcile(unreadURLs: unread)
            }
        }
    }

    private func loadPendingSnapshots(account: String?) -> [PendingDriveSnapshotItem] {
        guard let key = storageKey(Self.pendingSnapshotsBaseKey, account: account),
              let data = push.defaults.data(forKey: key) else { return [] }
        return (try? JSONDecoder().decode([PendingDriveSnapshotItem].self, from: data)) ?? []
    }

    private func savePendingSnapshots(_ list: [PendingDriveSnapshotItem], account: String?) {
        guard let key = storageKey(Self.pendingSnapshotsBaseKey, account: account) else { return }
        if list.isEmpty {
            push.defaults.removeObject(forKey: key)
        } else if let data = try? JSONEncoder().encode(Array(list.suffix(64))) {
            push.defaults.set(data, forKey: key)
        }
    }

    private func enqueuePendingSnapshot(_ item: PendingDriveSnapshotItem, account: String?) {
        let canonicalID = item.pointer.id.uuidString.lowercased()
        var list = loadPendingSnapshots(account: account).filter {
            !($0.scopeKey == item.scopeKey && $0.pointer.kind == item.pointer.kind &&
              $0.pointer.id.uuidString.lowercased() == canonicalID)
        }
        list.append(item)
        savePendingSnapshots(list, account: account)
    }

    private func removePendingSnapshot(scopeKey: String, kind: UInt8, id: UUID, account: String?) {
        let canonicalID = id.uuidString.lowercased()
        let list = loadPendingSnapshots(account: account).filter {
            !($0.scopeKey == scopeKey && $0.pointer.kind == kind &&
              $0.pointer.id.uuidString.lowercased() == canonicalID)
        }
        savePendingSnapshots(list, account: account)
    }

    private func loadOutboundPointers(account: String?) -> [PendingOutboundPointer] {
        guard let key = storageKey(Self.outboundPointersBaseKey, account: account),
              let data = push.defaults.data(forKey: key) else { return [] }
        return (try? JSONDecoder().decode([PendingOutboundPointer].self, from: data)) ?? []
    }

    private func saveOutboundPointers(_ list: [PendingOutboundPointer], account: String?) {
        guard let key = storageKey(Self.outboundPointersBaseKey, account: account) else { return }
        if list.isEmpty {
            push.defaults.removeObject(forKey: key)
        } else if let data = try? JSONEncoder().encode(Array(list.suffix(Self.maxOutboundPointers))) {
            push.defaults.set(data, forKey: key)
        }
    }

    private func enqueueOutboundPointers(_ items: [PendingOutboundPointer], account: String?) {
        guard !items.isEmpty else { return }
        var list = loadOutboundPointers(account: account)
        for item in items {
            list.removeAll { $0.fileID == item.fileID && $0.peer == item.peer }
            list.append(item)
        }
        saveOutboundPointers(list, account: account)
    }

    private func removeOutboundPointer(fileID: String, peer: Data, account: String?) {
        let list = loadOutboundPointers(account: account).filter { !($0.fileID == fileID && $0.peer == peer) }
        saveOutboundPointers(list, account: account)
    }

    private func removeOutboundPointers(forFileID fileID: String, account: String?) {
        let list = loadOutboundPointers(account: account).filter { $0.fileID != fileID }
        saveOutboundPointers(list, account: account)
    }

    private func loadTrackedUploads(account: String?) -> [TrackedDriveUpload] {
        guard let key = storageKey(Self.trackedUploadsBaseKey, account: account),
              let data = push.defaults.data(forKey: key) else { return [] }
        return (try? JSONDecoder().decode([TrackedDriveUpload].self, from: data)) ?? []
    }

    private func saveTrackedUploads(_ uploads: [TrackedDriveUpload], account: String?) {
        guard let key = storageKey(Self.trackedUploadsBaseKey, account: account) else { return }
        if uploads.isEmpty {
            push.defaults.removeObject(forKey: key)
        } else if let data = try? JSONEncoder().encode(Array(uploads.suffix(Self.maxTrackedUploads))) {
            push.defaults.set(data, forKey: key)
        }
    }

    private func recordTrackedUpload(_ upload: TrackedDriveUpload, account: String?) {
        // Key by fileID so a colliding transferID never overwrites and orphans an unrelated CloudKit share (F161).
        var list = loadTrackedUploads(account: account).filter { $0.fileID != upload.fileID }
        list.append(upload)
        saveTrackedUploads(list, account: account)
    }

    private func removePendingPeers(_ peers: Set<String>, fromFileID fileID: String, account: String) {
        guard !peers.isEmpty else { return }
        var uploads = loadTrackedUploads(account: account)
        guard let index = uploads.firstIndex(where: { $0.fileID == fileID }) else { return }
        uploads[index].pendingPeers.subtract(peers)
        let isEmpty = uploads[index].pendingPeers.isEmpty
        saveTrackedUploads(uploads, account: account)
        if isEmpty {
            Task { await self.deleteDelivery(fileID, account: account) }
        }
    }

    // Keep a failed deletion durable so the next refresh retries it, verifying active account before
    // both CloudKit deletion and local removal, and deduplicating concurrent in-flight tasks (F016, F138, F163).
    private func deleteDelivery(_ fileID: String, account: String) async {
        guard resolvedAccount() == account, let scope = AccountScope(recordName: account) else { return }
        guard inFlightDeletions.insert(fileID).inserted else { return }
        defer { inFlightDeletions.remove(fileID) }

        // Durably clear pendingPeers before calling storage.delete so even a mid-delete crash retries on next refresh (F163).
        var preUploads = loadTrackedUploads(account: account)
        if let index = preUploads.firstIndex(where: { $0.fileID == fileID }), !preUploads[index].pendingPeers.isEmpty {
            preUploads[index].pendingPeers.removeAll()
            saveTrackedUploads(preUploads, account: account)
        }
        removeOutboundPointers(forFileID: fileID, account: account)

        do {
            try await transport.delete(fileID, scope)
            guard resolvedAccount() == account else { return }
            saveTrackedUploads(loadTrackedUploads(account: account).filter { $0.fileID != fileID }, account: account)
        } catch PeerStorage.Failure.invalid {
            // Terminal error: malformed fileID can never succeed on retry (F138).
            guard resolvedAccount() == account else { return }
            saveTrackedUploads(loadTrackedUploads(account: account).filter { $0.fileID != fileID }, account: account)
        } catch {
            guard resolvedAccount() == account else { return }
            let now = nowMS()
            var uploads = loadTrackedUploads(account: account)
            if let index = uploads.firstIndex(where: { $0.fileID == fileID }) {
                let effectiveCreated = min(uploads[index].createdAtMS, now)
                if now - effectiveCreated >= Self.maxDeleteRetryAgeMS {
                    // Evict past max retry age; periodic zone-wide sweep reaps orphaned CloudKit records (F138).
                    uploads.remove(at: index)
                } else {
                    uploads[index].createdAtMS = effectiveCreated
                    uploads[index].pendingPeers.removeAll()
                }
                saveTrackedUploads(uploads, account: account)
            }
        }
    }

    private func sweepExpiredDeliveriesIfDue(account: String, generation: UInt64) async {
        guard resolvedAccount() == account,
              let scope = AccountScope(recordName: account),
              let sweepKey = storageKey(Self.lastZoneSweepBaseKey, account: account) else { return }
        let nowSec = TimeInterval(nowMS()) / 1000
        let lastSweep = push.defaults.double(forKey: sweepKey)
        guard WallClock.isDue(lastSweep, now: nowSec, interval: Self.zoneSweepIntervalSeconds) else { return }
        do {
            _ = try await transport.sweepExpired(TimeInterval(PeerDriveMedia.dayMS) / 1000, Date(timeIntervalSince1970: nowSec), scope)
            guard !Task.isCancelled, syncGeneration == generation, resolvedAccount() == account else { return }
            push.defaults.set(nowSec, forKey: sweepKey)
        } catch {
            log.notice("Zone-wide PhoneDeliveries sweep deferred")
        }
    }

    private func pruneExpiredLocalState(account: String) {
        let now = nowMS()
        let cutoff = now - PeerDriveMedia.dayMS

        // Clamp future firstSeen/sent stamps and discard expired pending media through the notification reconciler (F166).
        let pendingMedia = loadPendingMedia(account: account)
        var clampedMedia = [PendingDriveMediaItem]()
        var changedMedia = false
        for var item in pendingMedia {
            let clamped = min(item.firstSeenMS, now)
            if clamped != item.firstSeenMS {
                item.firstSeenMS = clamped
                changedMedia = true
            }
            clampedMedia.append(item)
        }
        if changedMedia {
            savePendingMedia(clampedMedia, account: account)
        }
        discardPendingMedia(matching: { min($0.firstSeenMS, $0.pointer.sent) < cutoff }, account: account)

        let validSnapshots = loadPendingSnapshots(account: account).compactMap { item -> PendingDriveSnapshotItem? in
            var next = item
            next.firstSeenMS = min(item.firstSeenMS, now)
            guard min(next.firstSeenMS, next.pointer.sent) >= cutoff else { return nil }
            return next
        }
        savePendingSnapshots(validSnapshots, account: account)

        let validOutbound = loadOutboundPointers(account: account).compactMap { item -> PendingOutboundPointer? in
            var next = item
            next.createdAtMS = min(item.createdAtMS, now)
            guard next.createdAtMS >= cutoff else { return nil }
            return next
        }
        saveOutboundPointers(validOutbound, account: account)

        var uploads = loadTrackedUploads(account: account)
        var uploadsChanged = false
        for idx in uploads.indices {
            let clamped = min(uploads[idx].createdAtMS, now)
            if clamped != uploads[idx].createdAtMS {
                uploads[idx].createdAtMS = clamped
                uploadsChanged = true
            }
        }
        if uploadsChanged {
            saveTrackedUploads(uploads, account: account)
        }
    }

    private func retryPendingDeletions(account: String, generation: UInt64) async {
        let now = nowMS()
        let cutoff = now - PeerDriveMedia.dayMS
        let uploads = loadTrackedUploads(account: account)
        for item in uploads where item.createdAtMS < cutoff || item.pendingPeers.isEmpty {
            guard !Task.isCancelled, syncGeneration == generation, resolvedAccount() == account else { return }
            guard !inFlightDeletions.contains(item.fileID) else { continue }
            await deleteDelivery(item.fileID, account: account)
        }
    }

    // MARK: - Testing Inspection Helpers

    func waitForSyncForTesting() async {
        await syncTask?.value
    }

    var pendingMediaCountForTesting: Int {
        loadPendingMedia(account: resolvedAccount()).count
    }

    var pendingSnapshotCountForTesting: Int {
        loadPendingSnapshots(account: resolvedAccount()).count
    }

    var trackedUploadFileIDsForTesting: [String] {
        loadTrackedUploads(account: resolvedAccount()).map(\.fileID)
    }

    var outboundPointerCountForTesting: Int {
        loadOutboundPointers(account: resolvedAccount()).count
    }

    func trackedUploadPendingPeersForTesting(fileID: String) -> Set<String>? {
        loadTrackedUploads(account: resolvedAccount()).first(where: { $0.fileID == fileID })?.pendingPeers
    }
}
