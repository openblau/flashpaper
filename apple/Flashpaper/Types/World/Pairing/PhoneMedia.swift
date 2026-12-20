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
    case missingOwnDrive
    case missingPeerDrive(count: Int)
    case deliveryFailed

    var errorDescription: String? {
        switch self {
        case .missingOwnDrive:
            "Connect Google Drive in Menu or Group Members to send flashes to Android members."
        case .missingPeerDrive(let count):
            count == 1
                ? "Waiting for a cross-platform member to connect Google Drive. Ask them to open Flashpaper and try again."
                : "Waiting for \(count) cross-platform members to connect Google Drive. Ask them to open Flashpaper and try again."
        case .deliveryFailed:
            "Couldn’t upload this flash to your Google Drive. Check your connection and try again."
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
        guard let normalized = GoogleDriveAuthorization.normalizedEmail(email) else { throw PushError.invalid }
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
        guard data.count >= 30, data.prefix(4) == magic else { throw PushError.invalid }
        let sentAt = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 4, as: Int64.self)) }
        guard (now - 86_400...now + 300).contains(sentAt) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 12, as: uuid_t.self)) }
        let emailLen = Int(data[28])
        guard (3...128).contains(emailLen), data.count >= 30 + emailLen else { throw PushError.invalid }
        guard let rawEmail = String(data: data[29..<(29 + emailLen)], encoding: .utf8),
              let email = GoogleDriveAuthorization.normalizedEmail(rawEmail),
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
/// Carries the Google Drive file ID and fresh 32-byte ChaCha20-Poly1305 content key for an
/// encrypted photo/video stored in the sender's own Google Drive. Zero media transits Flashpaper servers.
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
        row.group == group && row.generation == generation && row.state == .member && (row.owned == toOwner) == inbound
    }

    func forwardingTargets(from sender: PhoneMembership, members: [PhoneMembership]) -> [PhoneMembership] {
        guard sender.owned, matches(sender, inbound: true) else { return [] }
        return members.filter {
            $0.owned && $0.group == group && $0.peer != sender.peer &&
                $0.state == .member && $0.generation <= sent + Self.dayMS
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

    func encode() throws -> Data {
        let fileBytes = Data(fileID.utf8)
        let cleanSender = PeerDriveInfo.clampUTF8(FlashPreview(sender: senderName, type: type).sender, limit: 64)
        let senderBytes = Data(cleanSender.utf8)
        guard (1...4).contains(type), (1...Self.maximum).contains(size),
              contentKey.count == 32,
              (1...128).contains(fileBytes.count), GoogleDriveAuthorization.isValidFileID(fileID),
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
        guard data.count >= 92, data.prefix(4) == magic else { throw PushError.invalid }
        let type = data[4]
        guard (1...4).contains(type) else { throw PushError.invalid }
        let group = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 5, as: uuid_t.self)) }
        let generation = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 21, as: Int64.self)) }
        let flags = data[29]
        guard flags <= 1 else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 30, as: uuid_t.self)) }
        let sent = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 46, as: Int64.self)) }
        guard generation > 0, (now - dayMS...now + 300_000).contains(sent) else { throw PushError.invalid }
        let size = Int(data.withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(fromByteOffset: 54, as: UInt32.self)) })
        guard (1...maximum).contains(size) else { throw PushError.invalid }
        let key = Data(data[58..<90])
        let fileIDLen = Int(data[90])
        guard (1...128).contains(fileIDLen), data.count >= 92 + fileIDLen else { throw PushError.invalid }
        guard let fileID = String(data: data[91..<(91 + fileIDLen)], encoding: .utf8),
              GoogleDriveAuthorization.isValidFileID(fileID) else { throw PushError.invalid }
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
        row.group == group && row.generation == generation && row.state == .member && (row.owned == toOwner) == inbound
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
        guard data.count == 54, data.prefix(4) == magic,
              let kind = Kind(rawValue: data[4]) else { throw PushError.invalid }
        let group = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 5, as: uuid_t.self)) }
        let generation = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 21, as: Int64.self)) }
        let toOwnerByte = data[29]
        guard toOwnerByte <= 1 else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 30, as: uuid_t.self)) }
        let sent = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 46, as: Int64.self)) }
        guard generation > 0, (now - PeerDriveMedia.dayMS...now + 300_000).contains(sent) else {
            throw PushError.invalid
        }
        return Self(kind: kind, group: group, generation: generation, toOwner: toOwnerByte == 1, id: id, sent: sent)
    }
}

/// Shared wire format with Android `PhoneMedia.kt` (`FPD3`).
/// Encrypted Google Drive pointer for member profile photo (`kind = 6`) or owner group roster (`kind = 7`).
nonisolated struct PeerDriveSnapshot: Codable, Equatable, Sendable {
    static let magic = Data("FPD3".utf8)
    static let profileKind: UInt8 = 6
    static let rosterKind: UInt8 = 7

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
        row.group == group && row.generation == generation && row.state == .member && (row.owned == toOwner) == inbound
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
        guard kind == Self.profileKind || (kind == Self.rosterKind && !toOwner),
              (1...PhoneRoster.maxPayloadBytes).contains(size),
              contentKey.count == 32,
              (1...128).contains(fileBytes.count), GoogleDriveAuthorization.isValidFileID(fileID) else {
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
        guard data.count >= 92, data.prefix(4) == magic else { throw PushError.invalid }
        let kind = data[4]
        let group = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 5, as: uuid_t.self)) }
        let generation = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 21, as: Int64.self)) }
        let flags = data[29]
        guard flags <= 1, kind == profileKind || (kind == rosterKind && flags == 0) else { throw PushError.invalid }
        let id = data.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(fromByteOffset: 30, as: uuid_t.self)) }
        let sent = data.withUnsafeBytes { Int64(bigEndian: $0.loadUnaligned(fromByteOffset: 46, as: Int64.self)) }
        guard generation > 0, (now - PeerDriveMedia.dayMS...now + 300_000).contains(sent) else {
            throw PushError.invalid
        }
        let size = Int(data.withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(fromByteOffset: 54, as: UInt32.self)) })
        guard (1...PhoneRoster.maxPayloadBytes).contains(size) else { throw PushError.invalid }
        let key = Data(data[58..<90])
        let fileIDLen = Int(data[90])
        guard (1...128).contains(fileIDLen), data.count == 91 + fileIDLen else { throw PushError.invalid }
        guard let fileID = String(data: data[91..<(91 + fileIDLen)], encoding: .utf8),
              GoogleDriveAuthorization.isValidFileID(fileID) else { throw PushError.invalid }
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
        return Self(bytes: bytes, type: detected, targets: targets, sender: sender)
    }
}

private nonisolated struct PendingDriveMediaItem: Codable, Equatable, Sendable {
    let peer: Data
    let route: String
    let pointer: PeerDriveMedia
}

private nonisolated struct PendingDriveSnapshotItem: Codable, Equatable, Sendable {
    let peer: Data
    let pointer: PeerDriveSnapshot
}

private nonisolated struct TrackedDriveUpload: Codable, Equatable, Sendable {
    let transferID: UUID
    let fileID: String
    var pendingPeers: Set<String>
    let createdAtMS: Int64
}

/// User-owned Google Drive delivery engine for cross-platform (iPhone ↔ Android) paired groups.
/// Senders upload encrypted blobs ONCE to their own Google Drive with named reader permissions,
/// notify peers via encrypted `peerPush` pointers (`FPD1`/`FPD3`), and delete blobs once all
/// recipients send back silent `FPD2` delivery receipts (or after 24 hours).
@MainActor
final class PhoneMedia {
    struct SessionID: Hashable {
        let local: Data
        let peer: Data
    }

    static let shared = PhoneMedia()

    private let pushOverride: PeerPush?
    private var push: PeerPush { pushOverride ?? .shared }
    private let drive = GoogleDriveClient.shared
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "PhoneMedia")
    private var syncTask: Task<Void, Never>?
    private var lastPrune: Date = .distantPast
    private var activeDownloads = Set<UUID>()
    private var lastProfileDigest = [PhoneMembership.ID: Data]()
    private var lastRosterDigest = [PhoneMembership.ID: Data]()
    private var lastRosterRequest = [PhoneMembership.ID: Date]()

    private let pendingMediaKey = "drive.pending.media.v1"
    private let pendingSnapshotsKey = "drive.pending.snapshots.v1"
    private let trackedUploadsKey = "drive.tracked.uploads.v1"

    init(push: PeerPush? = nil) {
        pushOverride = push
    }

    func stop() {
        syncTask?.cancel()
        syncTask = nil
    }

    func migrateRoute(from oldRoute: String, to newRoute: String) {
        guard oldRoute != newRoute else { return }
        let updated = loadPendingMedia().map { item in
            item.route == oldRoute
                ? PendingDriveMediaItem(peer: item.peer, route: newRoute, pointer: item.pointer)
                : item
        }
        if updated.isEmpty {
            push.defaults.removeObject(forKey: pendingMediaKey)
        } else if let data = try? JSONEncoder().encode(updated) {
            push.defaults.set(data, forKey: pendingMediaKey)
        }
    }

    func retireRoute(_ route: String) {
        let remaining = loadPendingMedia().filter { $0.route != route }
        if remaining.isEmpty {
            push.defaults.removeObject(forKey: pendingMediaKey)
        } else if let data = try? JSONEncoder().encode(remaining) {
            push.defaults.set(data, forKey: pendingMediaKey)
        }
    }

    func refresh() {
        guard push.identity() != nil else { return stop() }
        pruneExpiredLocalState()
        guard syncTask == nil else { return }
        syncTask = Task { [weak self] in
            guard let self else { return }
            defer { self.syncTask = nil }
            await self.syncPendingDownloads()
            await self.publishPendingProfilesAndRosters()
            if Date().timeIntervalSince(self.lastPrune) >= 6 * 3600 {
                self.lastPrune = Date()
                await self.drive.pruneExpiredDeliveries()
            }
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
            sent: PeerDriveMedia.nowMS
        )
        try? await push.sendSilentControl(to: row.peer, payload: ack.encode())
    }

    /// Uploads one encrypted blob to the sender's own Google Drive, grants reader access to every
    /// target peer's verified Drive email, and delivers encrypted `FPD1` pointers over `peerPush`.
    func enqueue(_ payload: PhonePayload, id: UUID = UUID(), sent: Int64 = PeerDriveMedia.nowMS) async throws {
        guard push.identity() != nil, (1...PeerDriveMedia.maximum).contains(payload.bytes.count),
              (1...4).contains(payload.type), !payload.targets.isEmpty else { throw PushError.unavailable }
        guard drive.isConnected else { throw PeerDriveError.missingOwnDrive }

        let members = push.memberships()
        for row in payload.targets {
            guard row.state == .member, members.contains(row) else { throw PushError.invalid }
        }

        // Group targets by group UUID so each group send uploads one shared encrypted Drive blob.
        let byGroup = Dictionary(grouping: payload.targets, by: \.group)
        for (groupID, groupTargets) in byGroup {
            var recipientEmails = Set<String>()
            var missingDriveCount = 0
            for row in groupTargets {
                if let email = push.driveEmail(for: row.peer) {
                    recipientEmails.insert(email)
                } else {
                    missingDriveCount += 1
                }
            }
            if missingDriveCount > 0 {
                // Proactively nudge our own Drive info so peers exchange emails promptly.
                Task { await self.push.announceDriveInfoToPeers() }
                throw PeerDriveError.missingPeerDrive(count: missingDriveCount)
            }

            let sealed = try PeerDriveMedia.seal(
                plaintext: payload.bytes,
                group: groupID,
                type: payload.type,
                id: id
            )
            let fileID: String
            do {
                fileID = try await drive.uploadEncryptedDelivery(
                    ciphertext: sealed.ciphertext,
                    recipients: recipientEmails,
                    transferID: id.uuidString,
                    kind: payload.type >= 3 ? "video" : "photo"
                )
            } catch let driveError as GoogleDriveError {
                throw driveError
            } catch {
                throw PeerDriveError.deliveryFailed
            }

            let peerKeys = Set(groupTargets.map { $0.peer.pushBase64 })
            recordTrackedUpload(TrackedDriveUpload(
                transferID: id,
                fileID: fileID,
                pendingPeers: peerKeys,
                createdAtMS: sent
            ))

            var sentCount = 0
            for row in groupTargets {
                let pointer = PeerDriveMedia(
                    type: payload.type,
                    group: row.group,
                    generation: row.generation,
                    toOwner: !row.owned,
                    id: id,
                    sent: sent,
                    size: payload.bytes.count,
                    contentKey: sealed.key,
                    fileID: fileID,
                    senderName: payload.sender ?? ""
                )
                do {
                    try await push.sendMediaPointer(to: row.peer, pointer: pointer)
                    sentCount += 1
                } catch {
                    log.error("Peer media pointer delivery deferred for one recipient")
                }
            }

            if sentCount == 0 {
                removeTrackedUpload(transferID: id)
                try? await drive.delete(fileID: fileID)
                throw PeerDriveError.deliveryFailed
            }
        }
    }

    /// Called by `PeerPush` when an authenticated `FPD1` Drive media pointer arrives.
    func handleIncomingMediaPointer(
        _ pointer: PeerDriveMedia,
        peer: Data,
        route: String,
        systemAlert: Bool,
        replacingRemoteBox box: String
    ) async -> UIBackgroundFetchResult {
        let members = push.memberships()
        guard let sender = members.first(where: { $0.peer == peer && pointer.matches($0, inbound: true) }) else {
            return .noData
        }
        if push.hasSeenMedia(pointer.id.uuidString, route: route) {
            await sendAck(kind: .media, group: pointer.group, generation: pointer.generation, toOwner: !pointer.toOwner, id: pointer.id, peer: peer)
            return .noData
        }

        enqueuePendingMedia(PendingDriveMediaItem(peer: peer, route: route, pointer: pointer))

        let isBackground = UIApplication.shared.applicationState == .background
        let label = push.contacts().names[peer] ?? "A paired phone"
        let senderDisplay = pointer.senderName.isEmpty ? label : pointer.senderName
        let title = sender.title.isEmpty ? "Flashpaper" : sender.title
        let body = "\(senderDisplay) sent a \(pointer.isVideo ? "video" : "photo")."

        InboxNotificationReconciler.shared.recordPendingPeerMedia(pointer.id.uuidString, foreground: !isBackground)
        if isBackground {
            await InboxNotificationReconciler.shared.postPeerNotification(
                id: pointer.id.uuidString,
                title: title,
                body: body,
                threadIdentifier: sender.group.uuidString,
                isMedia: true,
                replacingRemoteRoute: systemAlert ? route : nil,
                replacingRemoteBox: systemAlert ? box : nil,
                unreadInboxCount: push.currentUnreadInboxURLs().count,
                silent: systemAlert
            )
            await pullMediaInBackground(expectedID: pointer.id)
            if UIApplication.shared.applicationState == .background {
                InboxNotificationReconciler.shared.dismissPeerMediaAlerts([pointer.id.uuidString])
            }
        } else {
            await downloadMediaItem(PendingDriveMediaItem(peer: peer, route: route, pointer: pointer))
            await InboxNotificationReconciler.shared.reconcile(unreadURLs: push.currentUnreadInboxURLs())
        }
        return .newData
    }

    /// Called by `PeerPush` when an authenticated silent `FPD3` profile/roster Drive pointer arrives.
    func handleIncomingSnapshot(_ pointer: PeerDriveSnapshot, peer: Data) async -> UIBackgroundFetchResult {
        guard push.memberships().contains(where: { $0.peer == peer && pointer.matches($0, inbound: true) }) else {
            return .noData
        }
        let item = PendingDriveSnapshotItem(peer: peer, pointer: pointer)
        enqueuePendingSnapshot(item)
        if drive.isConnected {
            await downloadSnapshotItem(item)
        }
        return .newData
    }

    /// Called by `PeerPush` when an authenticated silent `FPD2` ACK or roster request arrives.
    func handleAck(_ ack: PeerDriveAck, peer: Data) async -> UIBackgroundFetchResult {
        guard let row = push.memberships().first(where: { $0.peer == peer && ack.matches($0, inbound: true) }) else {
            return .noData
        }
        if ack.kind == .rosterRequest {
            guard row.owned else { return .noData }
            let now = Date()
            if let prev = lastRosterRequest[row.id], now.timeIntervalSince(prev) < 5 {
                return .noData
            }
            lastRosterRequest[row.id] = now
            await publishRoster(for: row, force: true)
            return .newData
        }

        let peerKey = peer.pushBase64
        var uploads = loadTrackedUploads()
        guard let index = uploads.firstIndex(where: { $0.transferID == ack.id }) else { return .noData }
        uploads[index].pendingPeers.remove(peerKey)
        if uploads[index].pendingPeers.isEmpty {
            let fileID = uploads[index].fileID
            uploads.remove(at: index)
            saveTrackedUploads(uploads)
            try? await drive.delete(fileID: fileID)
        } else {
            saveTrackedUploads(uploads)
        }
        return .newData
    }

    func syncPendingDownloads() async {
        guard drive.isConnected else { return }
        for item in loadPendingMedia() {
            guard !Task.isCancelled else { return }
            await downloadMediaItem(item)
        }
        for item in loadPendingSnapshots() {
            guard !Task.isCancelled else { return }
            await downloadSnapshotItem(item)
        }
    }

    // MARK: - Private Download & Forwarding

    private func pullMediaInBackground(expectedID: UUID) async {
        guard drive.isConnected else { return }
        let app = UIApplication.shared
        var bgTaskID: UIBackgroundTaskIdentifier = .invalid
        let task = Task { [weak self] in
            guard let self else { return }
            if let item = self.loadPendingMedia().first(where: { $0.pointer.id == expectedID }) {
                await self.downloadMediaItem(item)
            }
            await self.syncPendingDownloads()
        }
        bgTaskID = app.beginBackgroundTask(withName: "FlashpaperDriveMediaSync") {
            task.cancel()
            if bgTaskID != .invalid {
                app.endBackgroundTask(bgTaskID)
                bgTaskID = .invalid
            }
        }
        defer {
            if bgTaskID != .invalid {
                app.endBackgroundTask(bgTaskID)
                bgTaskID = .invalid
            }
        }
        await task.value
    }

    private func downloadMediaItem(_ item: PendingDriveMediaItem) async {
        let pointer = item.pointer
        guard !activeDownloads.contains(pointer.id) else { return }
        let members = push.memberships()
        guard let sender = members.first(where: { $0.peer == item.peer && pointer.matches($0, inbound: true) }) else {
            removePendingMedia(id: pointer.id)
            return
        }
        if push.hasSeenMedia(pointer.id.uuidString, route: item.route) {
            removePendingMedia(id: pointer.id)
            await sendAck(kind: .media, group: pointer.group, generation: pointer.generation, toOwner: !pointer.toOwner, id: pointer.id, peer: item.peer)
            return
        }
        guard drive.isConnected else { return }

        activeDownloads.insert(pointer.id)
        defer { activeDownloads.remove(pointer.id) }
        InboxNotificationReconciler.shared.recordPeerMediaProgress(pointer.id.uuidString)

        do {
            let ciphertext = try await drive.download(fileID: pointer.fileID, limit: pointer.size + 28)
            let plaintext = try pointer.open(ciphertext: ciphertext)

            guard !Task.isCancelled, let account = AccountScope.current()?.recordName,
                  push.memberships().contains(sender) else { return }
            let committedURL = try commitToInbox(
                plaintext: plaintext,
                type: pointer.type,
                id: pointer.id,
                sent: pointer.sent,
                account: account
            )

            let currentMembers = push.memberships()
            if let currentSender = currentMembers.first(where: { $0 == sender }), currentSender.owned {
                let others = pointer.forwardingTargets(from: currentSender, members: currentMembers)
                if !others.isEmpty {
                    let verifiedSenderName = push.profile(for: currentSender)?.name ?? pointer.senderName
                    do {
                        try await enqueue(
                            PhonePayload(bytes: plaintext, type: pointer.type, targets: others, sender: verifiedSenderName),
                            id: pointer.id,
                            sent: pointer.sent
                        )
                    } catch {
                        log.error("Forwarding member flash to other paired peers deferred")
                    }
                }
            }

            push.markMediaSeen(pointer.id.uuidString, route: item.route)
            removePendingMedia(id: pointer.id)

            await CKContainer.flashpaper.loadInbox().value
            let unreadURLs = push.currentUnreadInboxURLs()
            let senderName = push.profile(for: sender)?.name ?? (pointer.senderName.isEmpty ? nil : pointer.senderName)
            let title: String = if let senderName, !senderName.isEmpty {
                pointer.isVideo ? L10n.videoFrom(senderName) : L10n.photoFrom(senderName)
            } else {
                pointer.isVideo ? "New Video" : "New Photo"
            }
            await InboxNotificationReconciler.shared.resolvePendingPeerMedia(
                pointer.id.uuidString,
                deliveredTap: DeliveredTapNotification(
                    tapID: committedURL.lastPathComponent,
                    title: title,
                    groupID: pointer.group.uuidString,
                    groupName: sender.title
                ),
                unreadURLs: unreadURLs,
                postDeliveryAlert: UIApplication.shared.applicationState == .background
            )

            await sendAck(
                kind: .media,
                group: pointer.group,
                generation: pointer.generation,
                toOwner: !pointer.toOwner,
                id: pointer.id,
                peer: item.peer
            )
        } catch GoogleDriveError.notFound {
            // File already expired or removed from sender's Drive.
            removePendingMedia(id: pointer.id)
        } catch {
            log.error("Drive media download deferred: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func downloadSnapshotItem(_ item: PendingDriveSnapshotItem) async {
        let pointer = item.pointer
        guard !activeDownloads.contains(pointer.id) else { return }
        guard let row = push.memberships().first(where: { $0.peer == item.peer && pointer.matches($0, inbound: true) }),
              let local = push.localKey(for: row)?.publicKey.rawRepresentation else {
            removePendingSnapshot(id: pointer.id)
            return
        }
        guard drive.isConnected else { return }

        activeDownloads.insert(pointer.id)
        defer { activeDownloads.remove(pointer.id) }

        do {
            let ciphertext = try await drive.download(fileID: pointer.fileID, limit: pointer.size + 28)
            let plaintext = try pointer.open(ciphertext: ciphertext)
            if pointer.kind == PeerDriveSnapshot.rosterKind {
                if !row.owned, let roster = await PhoneRoster.decode(plaintext, sent: pointer.sent) {
                    push.remember(roster, for: row, local: local)
                }
            } else if pointer.kind == PeerDriveSnapshot.profileKind {
                if let profile = PhoneProfile(payload: plaintext, sent: pointer.sent) {
                    push.remember(profile, for: row, local: local)
                    if row.owned { await publishRoster(for: row, force: false) }
                }
            }
            removePendingSnapshot(id: pointer.id)
            await sendAck(
                kind: pointer.kind == PeerDriveSnapshot.rosterKind ? .roster : .profile,
                group: pointer.group,
                generation: pointer.generation,
                toOwner: !pointer.toOwner,
                id: pointer.id,
                peer: item.peer
            )
        } catch GoogleDriveError.notFound {
            removePendingSnapshot(id: pointer.id)
        } catch {
            log.error("Drive snapshot download deferred")
        }
    }

    private func publishPendingProfilesAndRosters() async {
        guard drive.isConnected, let alias = Current.cloudKitUserSubject.value else { return }
        let payload = await PhoneRoster.profilePayload(alias)
        let profileDigest = Data(SHA256.hash(data: payload))
        for row in push.memberships() where row.state == .member {
            guard !Task.isCancelled, let email = push.driveEmail(for: row.peer) else { continue }
            if lastProfileDigest[row.id] != profileDigest {
                if await uploadAndSendSnapshot(
                    plaintext: payload,
                    kind: PeerDriveSnapshot.profileKind,
                    row: row,
                    toOwner: !row.owned,
                    recipientEmail: email
                ) {
                    lastProfileDigest[row.id] = profileDigest
                }
            }
            if row.owned {
                await publishRoster(for: row, force: false)
            }
        }
    }

    private func publishRoster(for row: PhoneMembership, force: Bool) async {
        guard row.owned, row.state == .member, drive.isConnected,
              let email = push.driveEmail(for: row.peer),
              let snapshot = await PhoneRoster.snapshot(for: row) else { return }
        let digest = Data(SHA256.hash(data: snapshot))
        guard force || lastRosterDigest[row.id] != digest else { return }
        if await uploadAndSendSnapshot(
            plaintext: snapshot,
            kind: PeerDriveSnapshot.rosterKind,
            row: row,
            toOwner: false,
            recipientEmail: email
        ) {
            lastRosterDigest[row.id] = digest
        }
    }

    private func uploadAndSendSnapshot(
        plaintext: Data,
        kind: UInt8,
        row: PhoneMembership,
        toOwner: Bool,
        recipientEmail: String
    ) async -> Bool {
        let id = UUID()
        let now = PeerDriveMedia.nowMS
        var uploadedFileID: String?
        do {
            let sealed = try PeerDriveSnapshot.seal(plaintext: plaintext, group: row.group, kind: kind, id: id)
            let fileID = try await drive.uploadEncryptedDelivery(
                ciphertext: sealed.ciphertext,
                recipients: [recipientEmail],
                transferID: id.uuidString,
                kind: kind == PeerDriveSnapshot.rosterKind ? "roster" : "profile"
            )
            uploadedFileID = fileID
            recordTrackedUpload(TrackedDriveUpload(
                transferID: id,
                fileID: fileID,
                pendingPeers: [row.peer.pushBase64],
                createdAtMS: now
            ))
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
            try await push.sendSilentControl(to: row.peer, payload: pointer.encode())
            return true
        } catch {
            if let uploadedFileID {
                removeTrackedUpload(transferID: id)
                try? await drive.delete(fileID: uploadedFileID)
            }
            return false
        }
    }

    private func sendAck(kind: PeerDriveAck.Kind, group: UUID, generation: Int64, toOwner: Bool, id: UUID, peer: Data) async {
        let ack = PeerDriveAck(
            kind: kind,
            group: group,
            generation: generation,
            toOwner: toOwner,
            id: id,
            sent: PeerDriveMedia.nowMS
        )
        try? await push.sendSilentControl(to: peer, payload: ack.encode())
    }

    nonisolated static func commitToInbox(
        plaintext: Data,
        type: UInt8,
        id: UUID,
        sent: Int64,
        inbox: URL? = nil,
        account: String? = nil
    ) throws -> URL {
        let dir = inbox ?? URL.inboxURL(account: account)
        URL.ensureDirectoryExists(dir)
        let ext = PeerDriveMedia.extensions[Int(type)]
        let date = Date(timeIntervalSince1970: TimeInterval(sent) / 1000)
        let destination = URL.inboxSaveURL(
            in: dir,
            deduplicationID: "peer/\(id.uuidString)",
            pathExtension: ext,
            date: date
        )
        if FileManager.default.fileExists(atPath: destination.path) {
            return destination
        }
        try plaintext.write(to: destination, options: [.atomic, PeerDataProtection.writingOption])
        return destination
    }

    private func commitToInbox(plaintext: Data, type: UInt8, id: UUID, sent: Int64, account: String?) throws -> URL {
        try Self.commitToInbox(plaintext: plaintext, type: type, id: id, sent: sent, account: account)
    }

    // MARK: - Persistent Local Queues

    private func loadPendingMedia() -> [PendingDriveMediaItem] {
        guard let data = push.defaults.data(forKey: pendingMediaKey) else { return [] }
        return (try? JSONDecoder().decode([PendingDriveMediaItem].self, from: data)) ?? []
    }

    private func enqueuePendingMedia(_ item: PendingDriveMediaItem) {
        var list = loadPendingMedia().filter { $0.pointer.id != item.pointer.id }
        list.append(item)
        if let data = try? JSONEncoder().encode(Array(list.suffix(128))) {
            push.defaults.set(data, forKey: pendingMediaKey)
        }
    }

    private func removePendingMedia(id: UUID) {
        let list = loadPendingMedia().filter { $0.pointer.id != id }
        if list.isEmpty {
            push.defaults.removeObject(forKey: pendingMediaKey)
        } else if let data = try? JSONEncoder().encode(list) {
            push.defaults.set(data, forKey: pendingMediaKey)
        }
    }

    private func loadPendingSnapshots() -> [PendingDriveSnapshotItem] {
        guard let data = push.defaults.data(forKey: pendingSnapshotsKey) else { return [] }
        return (try? JSONDecoder().decode([PendingDriveSnapshotItem].self, from: data)) ?? []
    }

    private func enqueuePendingSnapshot(_ item: PendingDriveSnapshotItem) {
        var list = loadPendingSnapshots().filter { $0.pointer.id != item.pointer.id }
        list.append(item)
        if let data = try? JSONEncoder().encode(Array(list.suffix(64))) {
            push.defaults.set(data, forKey: pendingSnapshotsKey)
        }
    }

    private func removePendingSnapshot(id: UUID) {
        let list = loadPendingSnapshots().filter { $0.pointer.id != id }
        if list.isEmpty {
            push.defaults.removeObject(forKey: pendingSnapshotsKey)
        } else if let data = try? JSONEncoder().encode(list) {
            push.defaults.set(data, forKey: pendingSnapshotsKey)
        }
    }

    private func loadTrackedUploads() -> [TrackedDriveUpload] {
        guard let data = push.defaults.data(forKey: trackedUploadsKey) else { return [] }
        return (try? JSONDecoder().decode([TrackedDriveUpload].self, from: data)) ?? []
    }

    private func saveTrackedUploads(_ uploads: [TrackedDriveUpload]) {
        if uploads.isEmpty {
            push.defaults.removeObject(forKey: trackedUploadsKey)
        } else if let data = try? JSONEncoder().encode(Array(uploads.suffix(256))) {
            push.defaults.set(data, forKey: trackedUploadsKey)
        }
    }

    private func recordTrackedUpload(_ upload: TrackedDriveUpload) {
        var list = loadTrackedUploads().filter { $0.transferID != upload.transferID }
        list.append(upload)
        saveTrackedUploads(list)
    }

    private func removeTrackedUpload(transferID: UUID) {
        saveTrackedUploads(loadTrackedUploads().filter { $0.transferID != transferID })
    }

    private func pruneExpiredLocalState() {
        let cutoff = PeerDriveMedia.nowMS - PeerDriveMedia.dayMS
        let validMedia = loadPendingMedia().filter { $0.pointer.sent >= cutoff }
        if let data = try? JSONEncoder().encode(validMedia) {
            if validMedia.isEmpty { push.defaults.removeObject(forKey: pendingMediaKey) }
            else { push.defaults.set(data, forKey: pendingMediaKey) }
        }
        let validSnapshots = loadPendingSnapshots().filter { $0.pointer.sent >= cutoff }
        if let data = try? JSONEncoder().encode(validSnapshots) {
            if validSnapshots.isEmpty { push.defaults.removeObject(forKey: pendingSnapshotsKey) }
            else { push.defaults.set(data, forKey: pendingSnapshotsKey) }
        }
        let uploads = loadTrackedUploads()
        let (expired, active) = uploads.reduce(into: ([TrackedDriveUpload](), [TrackedDriveUpload]())) { acc, item in
            if item.createdAtMS < cutoff { acc.0.append(item) } else { acc.1.append(item) }
        }
        if !expired.isEmpty {
            saveTrackedUploads(active)
            for item in expired {
                Task { try? await self.drive.delete(fileID: item.fileID) }
            }
        }
    }
}
