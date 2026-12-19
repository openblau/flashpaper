// PhoneMedia.swift

import AVFoundation
import CloudKit
import Combine
import CryptoKit
import FirebaseAppCheck
import Foundation
import UIKit

/// Shared with PhoneMedia.kt. The encrypted header authenticates every field,
/// including the invitation generation, direction, file length and offset.
nonisolated struct MediaFrame: Equatable, Sendable {
    static let chunk = 131_072
    static let maximum = 64 * 1024 * 1024
    static let day: Int64 = 86_400_000
    static let extensions = ["", "jpg", "heic", "mp4", "mov"]
    static var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    var type: UInt8
    let group: UUID
    let generation: Int64
    let toOwner: Bool
    let id: UUID
    let sent: Int64
    let size: Int
    var offset = 0
    var end: Int { min(size, offset + Self.chunk) }
    var ack: Self { var value = self; value.type = 5; return value }
    var next: Self? {
        guard end < size else { return nil }
        var value = self
        value.offset = end
        return value
    }

    func matches(_ row: PhoneMembership, inbound: Bool) -> Bool {
        row.group == group && row.generation == generation && row.state == .member && (row.owned == toOwner) == inbound
    }

    func forwardingTargets(from sender: PhoneMembership, members: [PhoneMembership]) -> [PhoneMembership] {
        guard sender.owned, matches(sender, inbound: true) else { return [] }
        return members.filter {
            $0.owned && $0.group == group && $0.peer != sender.peer &&
                $0.state == .member && $0.generation <= sent + Self.day
        }
    }

    func encode(_ payload: Data = Data()) -> Data {
        var data = Data([type])
        withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
        data.append(toOwner ? 1 : 0)
        withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: sent.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(size).bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(offset).bigEndian) { data.append(contentsOf: $0) }
        data.append(payload)
        return data
    }

    static func decode(_ data: Data, now: Int64 = now) throws -> Self {
        guard (58...58 + chunk).contains(data.count) else { throw PushError.invalid }
        return try data.withUnsafeBytes { bytes in
            let f = Self(type: bytes[0], group: UUID(uuid: bytes.loadUnaligned(fromByteOffset: 1, as: uuid_t.self)),
                generation: Int64(bigEndian: bytes.loadUnaligned(fromByteOffset: 17, as: Int64.self)),
                toOwner: bytes[25] == 1, id: UUID(uuid: bytes.loadUnaligned(fromByteOffset: 26, as: uuid_t.self)),
                sent: Int64(bigEndian: bytes.loadUnaligned(fromByteOffset: 42, as: Int64.self)),
                size: Int(UInt32(bigEndian: bytes.loadUnaligned(fromByteOffset: 50, as: UInt32.self))),
                offset: Int(UInt32(bigEndian: bytes.loadUnaligned(fromByteOffset: 54, as: UInt32.self))))
            guard (1...5).contains(f.type) || (f.type == profile && f.id == profileID && f.offset == 0 && f.size <= 32_878) ||
                  (f.type == roster && f.id == profileID && f.offset == 0 && f.size <= chunk && !f.toOwner),
                  bytes[25] <= 1, (now - day...now + day).contains(f.sent),
                  (1...maximum).contains(f.size), f.offset < f.size, f.offset % chunk == 0,
                  data.count == 58 + (f.type == 5 ? 0 : f.end - f.offset) else { throw PushError.invalid }
            return f
        }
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
        guard (1...MediaFrame.maximum).contains(bytes.count) else { throw PushError.invalid }
        let detected = type == 2 && bytes.starts(with: [0xff, 0xd8]) ? UInt8(1) : type
        return Self(bytes: bytes, type: detected, targets: targets, sender: sender)
    }
}

// Only complete, sealed directories are visible to a sender. A disconnect restarts
// at zero, and the final authenticated ACK is what retires the sender's copy.
actor MediaFiles {
    static let shared = MediaFiles()
    private let inbox: URL?
    private let rootOverride: URL?
    var root: URL { rootOverride ?? (inbox ?? URL.inboxURL).deletingLastPathComponent().appendingPathComponent("peer-media") }
    private let fm = FileManager.default
    private let audit: PeerDataProtection.Audit?
    private let protectionClass: @Sendable (URL) -> FileProtectionType?

    /// `protectionClass` reads a file's current class. The simulator never reports one, so
    /// tests inject the classes a device would report for files staged by older builds.
    init(inbox: URL? = nil, root: URL? = nil, audit: PeerDataProtection.Audit? = nil,
         protectionClass: (@Sendable (URL) -> FileProtectionType?)? = nil) {
        self.inbox = inbox
        rootOverride = root
        self.audit = audit
        self.protectionClass = protectionClass ?? {
            (try? FileManager.default.attributesOfItem(atPath: $0.path))?[.protectionKey] as? FileProtectionType
        }
    }

    private func folder(_ channel: PeerChannel) -> URL { root.appendingPathComponent(channel.incoming) }

    /// A read can fail only because data protection or permissions hide the bytes, for example
    /// before first unlock or for class A chunks staged by older builds while locked. Those
    /// copies are intact and still undelivered, so callers skip them instead of deleting them.
    nonisolated static func isTemporarilyUnreadable(_ error: Error) -> Bool {
        let error = error as NSError
        if error.domain == NSCocoaErrorDomain,
           [NSFileReadNoPermissionError, NSFileWriteNoPermissionError].contains(error.code) { return true }
        if error.domain == NSPOSIXErrorDomain, [Int(EPERM), Int(EACCES)].contains(error.code) { return true }
        if let underlying = error.userInfo[NSUnderlyingErrorKey] as? Error { return isTemporarilyUnreadable(underlying) }
        return false
    }

    private func write(_ data: Data, to url: URL, atomic: Bool = false) throws {
        let options: Data.WritingOptions = atomic ? [.atomic, PeerDataProtection.writingOption] : PeerDataProtection.writingOption
        try data.write(to: url, options: options)
        audit?(.write(url, options))
    }

    private func protect(_ url: URL) throws {
        try fm.setAttributes([.protectionKey: PeerDataProtection.fileProtection], ofItemAtPath: url.path)
        audit?(.protect(url, PeerDataProtection.fileProtection))
    }

    /// Moves directories and chunks staged under an older protection class to the class
    /// that stays readable in the background after first unlock. Each file is checked on its
    /// own: older builds wrote class A chunks into directories that kept the app's default
    /// class, which already matches, so the directory says nothing about its chunks.
    private func upgradeProtection(_ item: URL) {
        let chunks = (try? fm.contentsOfDirectory(at: item, includingPropertiesForKeys: nil)) ?? []
        for url in [item] + chunks where protectionClass(url) != PeerDataProtection.fileProtection {
            try? protect(url)
        }
    }

    func prune(now: Date = Date()) {
        for route in (try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? [] {
            for item in (try? fm.contentsOfDirectory(at: route, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
                let date = try? item.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
                if let date, date > now {
                    // Written while the clock ran ahead. Restart the day from now instead of keeping
                    // the item until real time reaches the future stamp.
                    try? fm.setAttributes([.modificationDate: now], ofItemAtPath: item.path)
                    upgradeProtection(item)
                } else if let date, now.timeIntervalSince(date) > 86400 {
                    try? fm.removeItem(at: item)
                } else {
                    upgradeProtection(item)
                }
            }
        }
    }

    private func read(_ channel: PeerChannel, item: URL, offset: Int) throws -> (MediaFrame, Data) {
        let data = try Data(contentsOf: item.appendingPathComponent(String(offset)))
        let plain = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: data), using: channel.mediaSend)
        let frame = try MediaFrame.decode(plain)
        guard frame.offset == offset, frame.id.uuidString == item.lastPathComponent else { throw PushError.invalid }
        return (frame, data)
    }

    private func isComplete(_ item: URL, frame: MediaFrame) -> Bool {
        stride(from: 0, to: frame.size, by: MediaFrame.chunk).allSatisfy {
            fm.fileExists(atPath: item.appendingPathComponent(String($0)).path)
        }
    }

    private func removeIfIncomplete(_ channel: PeerChannel, item: URL) {
        do {
            let (frame, _) = try read(channel, item: item, offset: 0)
            guard isComplete(item, frame: frame) else { throw PushError.invalid }
        } catch {
            if !Self.isTemporarilyUnreadable(error) { try? fm.removeItem(at: item) }
        }
    }

    func stage(_ payload: PhonePayload, channels: [PeerChannel], id: UUID, sent: Int64) throws {
        var staged = [(URL, URL)]()
        defer { for (tmp, _) in staged { try? fm.removeItem(at: tmp) } }
        for (row, channel) in zip(payload.targets, channels) {
            var dir = folder(channel)
            var tmp = dir.appendingPathComponent("." + UUID().uuidString)
            let final = dir.appendingPathComponent(id.uuidString)
            if fm.fileExists(atPath: final.path) {
                removeIfIncomplete(channel, item: final)
                if fm.fileExists(atPath: final.path) { continue }
            }
            try fm.createDirectory(at: tmp, withIntermediateDirectories: true)
            staged.append((tmp, final))
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try dir.setResourceValues(flags)
            try tmp.setResourceValues(flags)
            try protect(dir)
            try protect(tmp)
            for offset in stride(from: 0, to: payload.bytes.count, by: MediaFrame.chunk) {
                let f = MediaFrame(type: payload.type, group: row.group, generation: row.generation,
                                   toOwner: !row.owned, id: id, sent: sent, size: payload.bytes.count, offset: offset)
                let sealed = try ChaChaPoly.seal(f.encode(payload.bytes[offset..<f.end]), using: channel.mediaSend)
                try write(sealed.combined, to: tmp.appendingPathComponent(String(offset)))
            }
        }
        for (tmp, final) in staged { try fm.moveItem(at: tmp, to: final) }
    }

    func stage(file: URL, type: UInt8, targets: [PhoneMembership], channels: [PeerChannel], id: UUID, sent: Int64) throws {
        let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (1...MediaFrame.maximum).contains(size), (1...4).contains(type), targets.count == channels.count else {
            throw PushError.invalid
        }
        let input = try FileHandle(forReadingFrom: file)
        defer { try? input.close() }
        var staged = [(URL, URL)]()
        defer { for (tmp, _) in staged { try? fm.removeItem(at: tmp) } }
        for (row, channel) in zip(targets, channels) {
            var dir = folder(channel)
            var tmp = dir.appendingPathComponent("." + UUID().uuidString)
            let final = dir.appendingPathComponent(id.uuidString)
            if fm.fileExists(atPath: final.path) {
                removeIfIncomplete(channel, item: final)
                if fm.fileExists(atPath: final.path) { continue }
            }
            try fm.createDirectory(at: tmp, withIntermediateDirectories: true)
            staged.append((tmp, final))
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try dir.setResourceValues(flags)
            try tmp.setResourceValues(flags)
            try protect(dir)
            try protect(tmp)
            for offset in stride(from: 0, to: size, by: MediaFrame.chunk) {
                let f = MediaFrame(type: type, group: row.group, generation: row.generation,
                                   toOwner: !row.owned, id: id, sent: sent, size: size, offset: offset)
                // Drain each chunk's autoreleased buffers so a 64 MiB file never accumulates (#85 C0138).
                try autoreleasepool {
                    try input.seek(toOffset: UInt64(offset))
                    let bytes = try input.read(upToCount: f.end - offset) ?? Data()
                    guard bytes.count == f.end - offset else { throw PushError.invalid }
                    let sealed = try ChaChaPoly.seal(f.encode(bytes), using: channel.mediaSend)
                    try write(sealed.combined, to: tmp.appendingPathComponent(String(offset)))
                }
            }
        }
        for (tmp, final) in staged { try fm.moveItem(at: tmp, to: final) }
    }

    func migrate(from old: PeerChannel, to new: PeerChannel) throws {
        let source = folder(old), target = folder(new)
        guard source != target, fm.fileExists(atPath: source.path) else { return }
        for item in try fm.contentsOfDirectory(at: source, includingPropertiesForKeys: nil, options: .skipsHiddenFiles) {
            let destination = target.appendingPathComponent(item.lastPathComponent)
            if fm.fileExists(atPath: destination.path) {
                try fm.removeItem(at: item)
                continue
            }
            var temp = target.appendingPathComponent(".migration-" + UUID().uuidString)
            var complete = false
            defer {
                try? fm.removeItem(at: temp)
                if complete { try? fm.removeItem(at: item) }
            }
            try fm.createDirectory(at: temp, withIntermediateDirectories: true)
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            var targetDirectory = target
            try targetDirectory.setResourceValues(flags)
            try temp.setResourceValues(flags)
            try protect(target)
            try protect(temp)
            for chunk in try fm.contentsOfDirectory(at: item, includingPropertiesForKeys: nil, options: .skipsHiddenFiles) {
                let data = try Data(contentsOf: chunk)
                let plain = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: data), using: old.mediaSend)
                _ = try MediaFrame.decode(plain)
                let sealed = try ChaChaPoly.seal(plain, using: new.mediaSend)
                try write(sealed.combined, to: temp.appendingPathComponent(chunk.lastPathComponent))
            }
            try fm.moveItem(at: temp, to: destination)
            complete = true
        }
        try? fm.removeItem(at: source)
    }

    func retire(_ channel: PeerChannel) {
        try? fm.removeItem(at: folder(channel))
    }

    func remove(_ channel: PeerChannel, id: UUID) throws {
        try fm.removeItem(at: folder(channel).appendingPathComponent(id.uuidString))
    }

    func next(_ channel: PeerChannel, cursor: MediaFrame?) throws -> (MediaFrame, Data)? {
        let dir = folder(channel)
        guard fm.fileExists(atPath: dir.path) else { return nil }
        let files = try fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.creationDateKey], options: .skipsHiddenFiles)
        for item in files.sorted(by: { a, b in
            ((try? a.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast) <
                ((try? b.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast)
        }) {
            guard cursor == nil || item.lastPathComponent == cursor?.id.uuidString else { continue }
            do {
                let (frame, data) = try read(channel, item: item, offset: cursor?.offset ?? 0)
                guard cursor == nil || cursor == frame, isComplete(item, frame: frame) else { throw PushError.invalid }
                return (frame, data)
            } catch where Self.isTemporarilyUnreadable(error) {
                continue
            } catch {
                try? fm.removeItem(at: item)
            }
        }
        return nil
    }

    func append(_ frame: MediaFrame, payload: Data, at file: URL) throws {
        if frame.offset == 0 {
            try write(payload, to: file, atomic: true)
        } else {
            let handle = try FileHandle(forWritingTo: file)
            defer { try? handle.close() }
            guard try handle.seekToEnd() == UInt64(frame.offset) else { throw PushError.invalid }
            try handle.write(contentsOf: payload)
        }
    }

    func commit(_ frame: MediaFrame, file: URL, account: String? = nil) throws -> URL {
        let directory = inbox ?? URL.inboxURL(account: account)
        URL.ensureDirectoryExists(directory)
        let date = Date(timeIntervalSince1970: TimeInterval(frame.sent) / 1000)
        let url = URL.inboxSaveURL(
            in: directory, deduplicationID: "peer/\(frame.id.uuidString)",
            pathExtension: MediaFrame.extensions[Int(frame.type)], date: date
        )
        if fm.fileExists(atPath: url.path) {
            try fm.removeItem(at: file)
            return url
        }
        try fm.moveItem(at: file, to: url)
        return url
    }
}

/// A received item is committed to the inbox first, then forwarded, and only then marked seen.
/// If forwarding fails the sender retries the same frame: the commit reuses its deterministic
/// inbox name and staging skips folders that already exist, so neither side duplicates.
enum PeerMediaDelivery {
    static func commitThenForward(commit: () async throws -> URL,
                                  forward: (URL) async throws -> Void,
                                  markSeen: () throws -> Void) async throws -> URL {
        let committedURL = try await commit()
        try await forward(committedURL)
        try markSeen()
        return committedURL
    }
}

@MainActor
final class PhoneMedia {
    struct SessionID: Hashable {
        let local: Data
        let peer: Data
    }

    static let shared = PhoneMedia()
    private var sessions = [SessionID: MediaConnection]()
    private let pushOverride: PeerPush?
    private let filesOverride: MediaFiles?
    private var push: PeerPush { pushOverride ?? .shared }
    private var files: MediaFiles { filesOverride ?? .shared }

    init(push: PeerPush? = nil, files: MediaFiles? = nil) {
        pushOverride = push
        filesOverride = files
    }

    func stop() {
        for link in sessions.values { link.stop() }
        sessions.removeAll()
    }

    func refresh() {
        guard UIApplication.shared.applicationState != .background, push.identity() != nil else { return stop() }
        let peers = Set(push.memberships().filter { $0.state == .member }.compactMap { row -> SessionID? in
            guard let key = push.localKey(for: row) else { return nil }
            return SessionID(local: key.publicKey.rawRepresentation, peer: row.peer)
        })
        for (id, _) in sessions where !peers.contains(id) {
            sessions.removeValue(forKey: id)?.stop()
        }
        for id in peers where sessions[id] == nil {
            guard let key = push.activeIdentities().first(where: { $0.publicKey.rawRepresentation == id.local }),
                  let channel = try? PeerChannel(local: key, peer: id.peer) else { continue }
            let link = MediaConnection(local: id.local, peer: id.peer, channel: channel)
            sessions[id] = link
            link.start()
        }
        let files = files
        Task { await files.prune() }
    }

    /// Opens a bounded one-shot background transfer session for `peer` when woken by a
    /// `peer_sync_v1` media push so photos/videos land in `inbox/` while the sender is still online.
    func backgroundSync(peer: Data, local: Data? = nil, expectedMediaID: UUID?, timeout: TimeInterval = 15) async {
        guard UIApplication.shared.applicationState == .background else {
            refresh()
            return
        }
        guard let key = push.activeIdentities().first(where: { $0.publicKey.rawRepresentation == local })
              ?? push.localKey(for: peer),
              let channel = try? PeerChannel(local: key, peer: peer) else { return }
        if let expectedMediaID, push.hasSeenMedia(expectedMediaID.uuidString, route: channel.incoming) {
            InboxNotificationReconciler.shared.markPendingPeerMediaResolved(expectedMediaID.uuidString)
            await CKContainer.flashpaper.loadInbox().value
            await InboxNotificationReconciler.shared.reconcile(unreadURLs: push.currentUnreadInboxURLs())
            return
        }

        let app = UIApplication.shared
        var bgTaskID: UIBackgroundTaskIdentifier = .invalid
        let link = MediaConnection(
            local: key.publicKey.rawRepresentation,
            peer: peer,
            channel: channel,
            expectedMediaID: expectedMediaID,
            idleShutdownSeconds: 4.0
        )
        bgTaskID = app.beginBackgroundTask(withName: "FlashpaperPeerMediaSync") {
            Task { @MainActor in
                link.stop()
                if bgTaskID != .invalid {
                    app.endBackgroundTask(bgTaskID)
                    bgTaskID = .invalid
                }
            }
        }
        defer {
            link.stop()
            if bgTaskID != .invalid {
                app.endBackgroundTask(bgTaskID)
                bgTaskID = .invalid
            }
        }

        await link.runBounded(timeout: timeout)
    }

    func requestRoster(_ row: PhoneMembership) {
        refresh()
        guard let key = push.localKey(for: row) else { return }
        sessions[SessionID(local: key.publicKey.rawRepresentation, peer: row.peer)]?.requestRoster(row)
    }

    func enqueue(file: URL, type: UInt8, targets: [PhoneMembership], id: UUID, sent: Int64, sender: String?) async throws {
        guard push.identity() != nil, (1...4).contains(type) else { throw PushError.unavailable }
        let members = push.memberships()
        let channels = try targets.map { row in
            guard row.state == .member, members.contains(row),
                  let key = push.localKey(for: row) else { throw PushError.invalid }
            return try PeerChannel(local: key, peer: row.peer)
        }
        try await files.stage(file: file, type: type, targets: targets, channels: channels, id: id, sent: sent)
        refresh()
        await announce(targets, id: id, preview: FlashPreview(sender: sender, type: type))
    }

    /// Wakes live sessions and sends every media hint before returning. A background wake ends
    /// its task as soon as the transfer returns, so unawaited hints could be suspended or dropped.
    private func announce(_ targets: [PhoneMembership], id: UUID, preview: FlashPreview) async {
        for row in targets {
            if let key = push.localKey(for: row) {
                sessions[SessionID(local: key.publicKey.rawRepresentation, peer: row.peer)]?.wake()
            }
        }
        let push = push
        let hints = targets.map { row in Task { await push.mediaPending(row, id: id, preview: preview) } }
        for hint in hints { await hint.value }
    }

    /// Commits received media, then forwards it to the group's members as they are after the
    /// commit. The commit suspends, so membership read before it can already be out of date.
    func commitAndForward(_ frame: MediaFrame, from peer: Data, local: Data,
                          commit: () async throws -> URL,
                          markSeen: (PhoneMembership) throws -> Void = { _ in }) async throws -> (URL, PhoneMembership) {
        func sender() -> PhoneMembership? {
            push.memberships().first {
                $0.peer == peer && frame.matches($0, inbound: true) && push.localKey(for: $0)?.publicKey.rawRepresentation == local
            }
        }
        guard !Task.isCancelled, sender() != nil else { throw PushError.invalid }
        var verified: PhoneMembership?
        let committed = try await PeerMediaDelivery.commitThenForward(commit: commit, forward: { committed in
            guard !Task.isCancelled, let current = sender() else { throw PushError.invalid }
            verified = current
            // Owners receive directly. Never trust unauthenticated EXIF author strings when
            // forwarding notifications to other members; use the authenticated peer profile instead.
            // Forwarding stages from the committed file in bounded chunks instead of loading it whole.
            let others = frame.forwardingTargets(from: current, members: push.memberships())
            if current.owned && !others.isEmpty {
                try await enqueue(file: committed, type: frame.type, targets: others, id: frame.id, sent: frame.sent,
                                  sender: push.profile(for: current)?.name)
            }
        }, markSeen: {
            guard let verified else { throw PushError.invalid }
            try markSeen(verified)
        })
        guard let verified else { throw PushError.invalid }
        return (committed, verified)
    }

    func enqueue(_ payload: PhonePayload, id: UUID = UUID(), sent: Int64 = MediaFrame.now) async throws {
        guard push.identity() != nil, (1...MediaFrame.maximum).contains(payload.bytes.count),
              (1...4).contains(payload.type) else { throw PushError.unavailable }
        let members = push.memberships()
        let channels = try payload.targets.map { row in
            guard row.state == .member, members.contains(row),
                  let key = push.localKey(for: row) else { throw PushError.invalid }
            return try PeerChannel(local: key, peer: row.peer)
        }
        try await files.stage(payload, channels: channels, id: id, sent: sent)
        refresh()
        await announce(payload.targets, id: id, preview: FlashPreview(sender: payload.sender, type: payload.type))
    }
}

/// One media session's roster bookkeeping (#85 C0124). A member asks for a refresh once per UI
/// request and keeps only newer responses for the generation it asked about. An owner answers each
/// member's request time once and sends at most one snapshot per session every 5 s.
nonisolated struct PhoneRosterExchange {
    static let interval: Duration = .seconds(5)
    /// Member rows whose roster the UI asked to refresh, at the generation it asked about.
    private var refreshes = [PhoneMembership.ID: Int64]()
    private var refreshesSent = [PhoneMembership.ID: Int64]()
    private var received = [PhoneMembership.ID: Int64]()
    private var requestsReceived = [PhoneMembership.ID: Int64]()
    private var lastAnswered: ContinuousClock.Instant?

    /// The UI wants a fresh roster for a member row. Returns false for rows that never get one.
    mutating func requestRefresh(_ row: PhoneMembership) -> Bool {
        guard !row.owned, row.state == .member else { return false }
        refreshes[row.id] = row.generation
        refreshesSent[row.id] = nil
        return true
    }

    /// The roster request still owed to the owner for `row`, if any.
    func refreshRequest(for row: PhoneMembership, now: Int64 = MediaFrame.now) -> MediaFrame? {
        guard !row.owned, refreshes[row.id] == row.generation, refreshesSent[row.id] == nil else { return nil }
        return MediaFrame.rosterRequest(for: row, now: now)
    }

    mutating func refreshSent(_ request: MediaFrame, for row: PhoneMembership) {
        refreshesSent[row.id] = request.sent
    }

    /// Member side: keeps a roster only for a requested generation and never an older one.
    mutating func admitRoster(_ frame: MediaFrame, for row: PhoneMembership) -> Bool {
        guard frame.isRoster, !row.owned, frame.matches(row, inbound: true), refreshes[row.id] == row.generation,
              frame.sent > (received[row.id] ?? 0) else { return false }
        received[row.id] = frame.sent
        return true
    }

    /// Owner side: a request time must advance, and the session answers once per `interval`.
    mutating func admitRequest(_ frame: MediaFrame, id: PhoneMembership.ID,
                               now: ContinuousClock.Instant = .now) -> Bool {
        guard frame.isRosterRequest, frame.sent > (requestsReceived[id] ?? 0) else { return false }
        if let lastAnswered, lastAnswered.duration(to: now) < Self.interval { return false }
        requestsReceived[id] = frame.sent
        lastAnswered = now
        return true
    }

    /// A reconnect starts a new exchange. The UI's refresh requests and the newest roster seen survive it.
    mutating func reset() {
        refreshesSent.removeAll()
        requestsReceived.removeAll()
        lastAnswered = nil
    }
}

@MainActor
private final class MediaConnection {
    let local: Data
    let peer: Data
    let channel: PeerChannel
    private let expectedMediaID: UUID?
    private let idleShutdownSeconds: TimeInterval?
    private let push = PeerPush.shared
    private let files = MediaFiles.shared
    private let partial = URL.randomURL
    private var socket: URLSessionWebSocketTask?
    private var listener: Task<Void, Never>?
    private var sending: Task<Void, Never>?
    private var timeout: Task<Void, Never>?
    private var idleTimer: Task<Void, Never>?
    private var onExpectedMediaAcked: (() -> Void)?
    private var wakeAgain = false
    private var ready = false
    private var pending: MediaFrame?
    private var cursor: MediaFrame?
    private var receiving: MediaFrame?
    private var changes: AnyCancellable?
    private var publishing: Task<Void, Never>?
    private var requested = [PhoneMembership.ID: Int64]()
    private var subscribers = [PhoneMembership.ID: Int64]()
    private var profileSubscriptions = [PhoneMembership.ID: MediaFrame]()
    private var lastProfileRequestReceived = [PhoneMembership.ID: Int64]()
    private var rosters = PhoneRosterExchange()
    private var lastProfileSent = [PhoneMembership.ID: Int64]()

    init(
        local: Data,
        peer: Data,
        channel: PeerChannel,
        expectedMediaID: UUID? = nil,
        idleShutdownSeconds: TimeInterval? = nil
    ) {
        self.local = local
        self.peer = peer
        self.channel = channel
        self.expectedMediaID = expectedMediaID
        self.idleShutdownSeconds = idleShutdownSeconds
    }

    func requestRoster(_ row: PhoneMembership) {
        guard rosters.requestRefresh(row) else { return }
        syncMembers()
    }

    func runBounded(timeout duration: TimeInterval) async {
        onExpectedMediaAcked = { [weak self] in
            self?.socket?.cancel(with: .normalClosure, reason: nil)
        }
        let deadline = Task { [weak self] in
            try? await Task.sleep(for: .seconds(duration))
            guard !Task.isCancelled else { return }
            self?.socket?.cancel(with: .normalClosure, reason: nil)
        }
        defer {
            deadline.cancel()
            onExpectedMediaAcked = nil
            reset()
            socket?.cancel()
            socket = nil
        }
        do { try await connect() }
        catch is CancellationError { }
        catch { AppLogger.cloudKit.error("Background peer media sync deferred") }
    }

    func start() {
        listener = Task {
            while !Task.isCancelled && push.supportsMediaSession(peer: peer, local: local) {
                do { try await connect() }
                catch is CancellationError { return }
                catch { AppLogger.cloudKit.error("Paired media transfer deferred") }
                reset()
                socket?.cancel()
                socket = nil
                if Task.isCancelled { return }
                try? await Task.sleep(for: .seconds(15))
            }
        }
    }

    func stop() {
        listener?.cancel()
        reset()
        socket?.cancel()
    }

    private func reset() {
        changes = nil
        publishing?.cancel()
        requested.removeAll()
        subscribers.removeAll()
        profileSubscriptions.removeAll()
        lastProfileRequestReceived.removeAll()
        rosters.reset()
        lastProfileSent.removeAll()
        timeout?.cancel()
        idleTimer?.cancel()
        idleTimer = nil
        sending?.cancel()
        sending = nil
        ready = false
        wakeAgain = false
        pending = nil
        cursor = nil
        receiving = nil
        try? FileManager.default.removeItem(at: partial)
    }

    private func observeMembers() {
        changes = push.groupChanges.prepend(())
            .combineLatest(Current.cloudKitGroupsSubject, Current.cloudKitUserSubject)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.syncMembers() }
    }

    private func syncMembers() {
        guard ready, let socket else { return }
        publishing?.cancel()
        publishing = Task {
            do {
                try await Task.sleep(for: .milliseconds(150))
                let members = push.memberships().filter {
                    $0.peer == peer && $0.state == .member && push.localKey(for: $0)?.publicKey.rawRepresentation == local
                }
                for row in members {
                    try Task.checkCancellation()
                    guard local == push.localKey(for: row)?.publicKey.rawRepresentation, push.memberships().contains(row) else { return }
                    if requested[row.id] != row.generation {
                        let request = MediaFrame.profileRequest(for: row)
                        let box = try ChaChaPoly.seal(request.encode(), using: channel.mediaSend)
                        requested[row.id] = row.generation
                        try await socket.send(.data(box.combined))
                    }
                    if let subscription = profileSubscriptions[row.id] {
                        let alias = Current.cloudKitUserSubject.value
                        let jpeg = (alias?[UserAliasKey.avatar] as? CKAsset)?.fileURL.flatMap { try? Data(contentsOf: $0) }
                        let response = subscription.profileResponse(name: alias?[UserAliasKey.name] as? String,
                            jpeg: jpeg, now: MediaFrame.now)
                        let box = try ChaChaPoly.seal(response, using: channel.mediaSend)
                        try await socket.send(.data(box.combined))
                    }
                    if let request = rosters.refreshRequest(for: row) {
                        let box = try ChaChaPoly.seal(request.encode(), using: channel.mediaSend)
                        try await socket.send(.data(box.combined))
                        rosters.refreshSent(request, for: row)
                    }
                    guard row.owned, subscribers[row.id] == row.generation,
                          let roster = await PhoneRoster.snapshot(for: row) else { continue }
                    try Task.checkCancellation()
                    guard local == push.localKey(for: row)?.publicKey.rawRepresentation, push.memberships().contains(row) else { return }
                    let header = MediaFrame(type: MediaFrame.roster, group: row.group, generation: row.generation,
                                            toOwner: false, id: MediaFrame.profileID, sent: MediaFrame.now, size: roster.count)
                    let box = try ChaChaPoly.seal(header.encode(roster), using: channel.mediaSend)
                    try await socket.send(.data(box.combined))
                }
            } catch is CancellationError {
                return
            } catch { AppLogger.cloudKit.error("Phone profile update deferred") }
        }
    }

    private func connect() async throws {
        // Exchange route ownership directly with Firebase peerPush for a single-use ticket.
        // The Cloudflare relay never receives App Check tokens, route IDs, or owner secrets.
        let ticket = try await push.requestStreamTicket(for: channel)
        try Task.checkCancellation()
        var request = URLRequest(url: URL(string: "wss://flashpaper-live.smelt-cash.workers.dev/v1")!)
        request.setValue(ticket, forHTTPHeaderField: "X-Stream-Ticket")
        let task = URLSession.shared.webSocketTask(with: request)
        task.maximumMessageSize = 1024 * 1024
        socket = task
        task.resume()
        while !Task.isCancelled {
            let message = try await task.receive()
            guard !Task.isCancelled, push.supportsMediaSession(peer: peer, local: local) else { return }
            switch message {
            case let .string(value):
                reset()
                ready = value == "ready"
                if ready {
                    observeMembers()
                    armIdleShutdownIfNeeded()
                }
            case let .data(box):
                armIdleShutdownIfNeeded()
                let plain = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: box), using: channel.mediaReceive)
                if plain.first == MediaFrame.roster {
                    guard ready, let frame = try? MediaFrame.decode(plain), frame.isRoster,
                          let row = push.memberships().first(where: {
                              $0.peer == peer && !$0.owned && frame.matches($0, inbound: true) && ownsSession($0)
                          }),
                          PhoneRoster.decode(plain.dropFirst(58)) != nil, rosters.admitRoster(frame, for: row)
                    else { continue }
                    push.storeRoster(plain.dropFirst(58), sent: frame.sent, for: row, local: local)
                    continue
                }
                if plain.first == MediaFrame.profile {
                    guard ready, let frame = try? MediaFrame.decode(plain),
                          let row = push.memberships().first(where: { $0.peer == peer && frame.matches($0, inbound: true) && ownsSession($0) }),
                          requested[row.id] == row.generation,
                          frame.sent > (lastProfileSent[row.id] ?? 0),
                          let profile = PhoneProfile(payload: plain.dropFirst(58), sent: frame.sent) else { continue }
                    lastProfileSent[row.id] = frame.sent
                    push.remember(profile, for: row, local: local)
                    if row.owned && subscribers[row.id] != row.generation {
                        subscribers[row.id] = row.generation
                        syncMembers()
                    }
                    continue
                }
                let frame = try MediaFrame.decode(plain)
                if frame.isProfileRequest {
                    guard ready, let row = push.memberships().first(where: { $0.peer == peer && frame.matches($0, inbound: true) && ownsSession($0) }),
                          frame.sent > (lastProfileRequestReceived[row.id] ?? 0)
                    else { continue }
                    lastProfileRequestReceived[row.id] = frame.sent
                    profileSubscriptions[row.id] = frame
                    syncMembers()
                    continue
                }
                if frame.isRosterRequest {
                    let id = PhoneMembership.ID(group: frame.group, peer: peer, owned: true)
                    guard ready, subscribers[id] == frame.generation,
                          push.memberships().contains(where: { $0.id == id && frame.matches($0, inbound: true) && ownsSession($0) }),
                          rosters.admitRequest(frame, id: id)
                    else { continue }
                    syncMembers()
                    continue
                }
                if frame.type == 5 {
                    guard let sent = pending, frame == sent.ack else { continue }
                    timeout?.cancel()
                    if sent.next == nil { try await files.remove(channel, id: sent.id) }
                    cursor = sent.next
                    pending = nil
                } else {
                    try await receive(frame, payload: plain.dropFirst(58))
                    let ack = try ChaChaPoly.seal(frame.ack.encode(), using: channel.mediaSend)
                    try await task.send(.data(ack.combined))
                    if frame.next == nil, let expectedMediaID, frame.id == expectedMediaID {
                        onExpectedMediaAcked?()
                        return
                    }
                }
            @unknown default: return
            }
            wake()
        }
    }

    /// A peer can be paired under both the current and the legacy identity. Only rows that
    /// resolve to this connection's local key belong to it.
    private func ownsSession(_ row: PhoneMembership) -> Bool {
        push.localKey(for: row)?.publicKey.rawRepresentation == local
    }

    func wake() {
        guard ready, pending == nil, let socket else { return }
        if sending != nil { wakeAgain = true; return }
        wakeAgain = false
        sending = Task {
            defer {
                if !Task.isCancelled {
                    sending = nil
                    if wakeAgain { wake() }
                }
            }
            do {
                while let (frame, data) = try await files.next(channel, cursor: cursor) {
                    try Task.checkCancellation()
                    guard push.memberships().contains(where: {
                        $0.peer == peer && frame.matches($0, inbound: false) && push.localKey(for: $0)?.publicKey.rawRepresentation == local
                    }) else {
                        try await files.remove(channel, id: frame.id)
                        cursor = nil
                        continue
                    }
                    pending = frame
                    timeout = Task {
                        try? await Task.sleep(for: .seconds(30))
                        if !Task.isCancelled { socket.cancel() }
                    }
                    try await socket.send(.data(data))
                    return
                }
                if cursor != nil {
                    cursor = nil
                    wakeAgain = true
                }
            } catch { if !Task.isCancelled { socket.cancel() } }
        }
    }

    private func armIdleShutdownIfNeeded() {
        guard let idleShutdownSeconds else { return }
        idleTimer?.cancel()
        idleTimer = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(idleShutdownSeconds))
            guard !Task.isCancelled, let self, self.receiving == nil, self.pending == nil else { return }
            self.socket?.cancel(with: .normalClosure, reason: nil)
        }
    }

    private func receive(_ frame: MediaFrame, payload: Data) async throws {
        let members = push.memberships()
        guard members.contains(where: {
            $0.peer == peer && frame.matches($0, inbound: true) && push.localKey(for: $0)?.publicKey.rawRepresentation == local
        }) else {
            throw PushError.invalid
        }
        if push.hasSeenMedia(frame.id.uuidString, route: channel.incoming) { return }
        if frame.offset == 0 { receiving = frame }
        guard receiving == frame else { throw PushError.invalid }
        try await files.append(frame, payload: payload, at: partial)
        receiving = frame.next
        guard receiving == nil else { return }
        guard !Task.isCancelled, let account = AccountScope.current()?.recordName else { throw PushError.invalid }
        // Commit first, then forward to the membership read after the commit, and only then mark the
        // frame seen. A retry reuses both filenames and media IDs.
        let (committedURL, currentSender) = try await PhoneMedia.shared.commitAndForward(frame, from: peer, local: local, commit: {
            try await files.commit(frame, file: partial, account: account)
        }, markSeen: { currentSender in
            guard !Task.isCancelled, push.memberships().contains(currentSender),
                  push.localKey(for: currentSender)?.publicKey.rawRepresentation == local,
                  AccountScope.current()?.recordName == account else { throw PushError.invalid }
            push.markMediaSeen(frame.id.uuidString, route: channel.incoming)
        })
        await CKContainer.flashpaper.loadInbox().value
        let unreadURLs: [URL] = if case let .completedFetching(urls) = Current.inboxURLsSubject.value {
            urls ?? []
        } else {
            []
        }
        let senderName = push.profile(for: currentSender)?.name
        let isVideo = frame.type == 3 || frame.type == 4
        let title: String = if let senderName, !senderName.isEmpty {
            isVideo ? L10n.videoFrom(senderName) : L10n.photoFrom(senderName)
        } else {
            isVideo ? "New Video" : "New Photo"
        }
        await InboxNotificationReconciler.shared.resolvePendingPeerMedia(
            frame.id.uuidString,
            deliveredTap: DeliveredTapNotification(
                tapID: committedURL.lastPathComponent,
                title: title,
                groupID: frame.group.uuidString,
                groupName: currentSender.title
            ),
            unreadURLs: unreadURLs,
            postDeliveryAlert: UIApplication.shared.applicationState == .background
        )
    }
}

