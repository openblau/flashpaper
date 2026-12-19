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
    private let root: URL
    private let fm = FileManager.default

    init(root: URL? = nil) {
        self.root = root ?? URL.inboxURL.deletingLastPathComponent().appendingPathComponent("peer-media")
    }
    private func folder(_ channel: PeerChannel) -> URL { root.appendingPathComponent(channel.incoming) }

    func prune() {
        for route in (try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? [] {
            for item in (try? fm.contentsOfDirectory(at: route, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
                if let date = try? item.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate,
                   date.timeIntervalSinceNow < -86400 { try? fm.removeItem(at: item) }
            }
        }
    }

    func stage(_ payload: PhonePayload, channels: [PeerChannel], id: UUID, sent: Int64) throws {
        var staged = [(URL, URL)]()
        defer { for (tmp, _) in staged { try? fm.removeItem(at: tmp) } }
        for (row, channel) in zip(payload.targets, channels) {
            var dir = folder(channel)
            let tmp = dir.appendingPathComponent("." + UUID().uuidString)
            let final = dir.appendingPathComponent(id.uuidString)
            if fm.fileExists(atPath: final.path) { continue }
            try fm.createDirectory(at: tmp, withIntermediateDirectories: true)
            staged.append((tmp, final))
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try dir.setResourceValues(flags)
            for offset in stride(from: 0, to: payload.bytes.count, by: MediaFrame.chunk) {
                let f = MediaFrame(type: payload.type, group: row.group, generation: row.generation,
                                   toOwner: !row.owned, id: id, sent: sent, size: payload.bytes.count, offset: offset)
                let sealed = try ChaChaPoly.seal(f.encode(payload.bytes[offset..<f.end]), using: channel.mediaSend)
                try sealed.combined.write(to: tmp.appendingPathComponent(String(offset)), options: .completeFileProtection)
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
            let dir = folder(channel)
            let tmp = dir.appendingPathComponent("." + UUID().uuidString)
            let final = dir.appendingPathComponent(id.uuidString)
            if fm.fileExists(atPath: final.path) { continue }
            try fm.createDirectory(at: tmp, withIntermediateDirectories: true)
            staged.append((tmp, final))
            for offset in stride(from: 0, to: size, by: MediaFrame.chunk) {
                let f = MediaFrame(type: type, group: row.group, generation: row.generation,
                                   toOwner: !row.owned, id: id, sent: sent, size: size, offset: offset)
                try input.seek(toOffset: UInt64(offset))
                let bytes = try input.read(upToCount: f.end - offset) ?? Data()
                guard bytes.count == f.end - offset else { throw PushError.invalid }
                let sealed = try ChaChaPoly.seal(f.encode(bytes), using: channel.mediaSend)
                try sealed.combined.write(to: tmp.appendingPathComponent(String(offset)), options: .completeFileProtection)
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
            let temp = target.appendingPathComponent(".migration-" + UUID().uuidString)
            var complete = false
            defer {
                try? fm.removeItem(at: temp)
                if complete { try? fm.removeItem(at: item) }
            }
            try fm.createDirectory(at: temp, withIntermediateDirectories: true)
            for chunk in try fm.contentsOfDirectory(at: item, includingPropertiesForKeys: nil, options: .skipsHiddenFiles) {
                let data = try Data(contentsOf: chunk)
                let plain = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: data), using: old.mediaSend)
                _ = try MediaFrame.decode(plain)
                let sealed = try ChaChaPoly.seal(plain, using: new.mediaSend)
                try sealed.combined.write(to: temp.appendingPathComponent(chunk.lastPathComponent), options: .completeFileProtection)
            }
            try fm.moveItem(at: temp, to: destination)
            complete = true
        }
        try? fm.removeItem(at: source)
    }

    func retire(_ channel: PeerChannel) {
        try? fm.removeItem(at: folder(channel))
    }

    func reset() {
        try? fm.removeItem(at: root)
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
            let data = try Data(contentsOf: item.appendingPathComponent(String(cursor?.offset ?? 0)))
            let plain = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: data), using: channel.mediaSend)
            guard let frame = try? MediaFrame.decode(plain), frame.id.uuidString == item.lastPathComponent,
                  cursor == nil || cursor == frame else {
                try fm.removeItem(at: item)
                continue
            }
            return (frame, data)
        }
        return nil
    }

    func append(_ frame: MediaFrame, payload: Data, at file: URL) throws {
        if frame.offset == 0 {
            try payload.write(to: file, options: [.atomic, .completeFileProtection])
        } else {
            let handle = try FileHandle(forWritingTo: file)
            defer { try? handle.close() }
            guard try handle.seekToEnd() == UInt64(frame.offset) else { throw PushError.invalid }
            try handle.write(contentsOf: payload)
        }
    }

    func commit(_ frame: MediaFrame, file: URL) throws -> URL {
        var dir = URL.inboxURL
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try? dir.setResourceValues(flags)
        let url = dir.appendingPathComponent(URL.sortableTimestampUUID(for: Date()))
            .appendingPathExtension(MediaFrame.extensions[Int(frame.type)])
        try fm.moveItem(at: file, to: url)
        return url
    }
}

@MainActor
final class PhoneMedia {
    static let shared = PhoneMedia()
    private var sessions = [Data: MediaConnection]()
    private var push: PeerPush { .shared }

    func stop() {
        for link in sessions.values { link.stop() }
        sessions.removeAll()
    }

    func refresh() {
        guard UIApplication.shared.applicationState != .background, push.identity() != nil else { return stop() }
        let peers = Set(push.memberships().filter { $0.state == .member }.map(\.peer))
        for (peer, session) in sessions {
            guard peers.contains(peer),
                  let key = push.localKey(for: peer),
                  session.local == key.publicKey.rawRepresentation else {
                sessions.removeValue(forKey: peer)?.stop()
                continue
            }
        }
        for peer in peers where sessions[peer] == nil {
            guard let key = push.localKey(for: peer),
                  let channel = try? PeerChannel(local: key, peer: peer) else { continue }
            let link = MediaConnection(local: key.publicKey.rawRepresentation, peer: peer, channel: channel)
            sessions[peer] = link
            link.start()
        }
        Task { await MediaFiles.shared.prune() }
    }

    /// Opens a bounded one-shot background transfer session for `peer` when woken by a
    /// `peer_sync_v1` media push so photos/videos land in `inbox/` while the sender is still online.
    func backgroundSync(peer: Data, expectedMediaID: UUID?, timeout: TimeInterval = 15) async {
        guard UIApplication.shared.applicationState == .background else {
            refresh()
            return
        }
        guard let key = push.localKey(for: peer),
              let channel = try? PeerChannel(local: key, peer: peer) else { return }
        if let expectedMediaID {
            let history = "media.seen." + channel.incoming
            if push.defaults.stringArray(forKey: history)?.contains(expectedMediaID.uuidString) == true {
                return
            }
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
        sessions[row.peer]?.requestRoster(row)
    }

    func enqueue(file: URL, type: UInt8, targets: [PhoneMembership], id: UUID, sent: Int64, sender: String?) async throws {
        guard push.identity() != nil, (1...4).contains(type) else { throw PushError.unavailable }
        let members = push.memberships()
        let channels = try targets.map { row in
            guard row.state == .member, members.contains(row), let key = push.localKey(for: row.peer) else {
                throw PushError.invalid
            }
            return try PeerChannel(local: key, peer: row.peer)
        }
        try await MediaFiles.shared.stage(file: file, type: type, targets: targets, channels: channels, id: id, sent: sent)
        refresh()
        let preview = FlashPreview(sender: sender, type: type)
        for row in targets {
            sessions[row.peer]?.wake()
            Task { await push.mediaPending(row, id: id, preview: preview) }
        }
    }

    func retireChannel(_ channel: PeerChannel) {
        Task {
            await MediaFiles.shared.retire(channel)
            push.defaults.removeObject(forKey: "media.seen." + channel.incoming)
            push.defaults.removeObject(forKey: "media.seen.updated." + channel.incoming)
            refresh()
        }
    }

    func reset() {
        stop()
        Task {
            await MediaFiles.shared.reset()
            for slot in push.defaults.dictionaryRepresentation().keys where
                slot.hasPrefix("media.seen.") || slot.hasPrefix("media.seen.updated.") {
                push.defaults.removeObject(forKey: slot)
            }
        }
    }

    func migrateChannel(from old: PeerChannel, to new: PeerChannel) {
        Task {
            do { try await MediaFiles.shared.migrate(from: old, to: new) }
            catch { return }
            let oldHistory = push.defaults.stringArray(forKey: "media.seen." + old.incoming) ?? []
            let newHistory = push.defaults.stringArray(forKey: "media.seen." + new.incoming) ?? []
            var seen = Set<String>()
            let merged = (oldHistory + newHistory).filter { seen.insert($0).inserted }.suffix(2048)
            push.defaults.set(Array(merged), forKey: "media.seen." + new.incoming)
            push.defaults.set(MediaFrame.now, forKey: "media.seen.updated." + new.incoming)
            push.defaults.removeObject(forKey: "media.seen." + old.incoming)
            push.defaults.removeObject(forKey: "media.seen.updated." + old.incoming)
            refresh()
        }
    }

    func enqueue(_ payload: PhonePayload, id: UUID = UUID(), sent: Int64 = MediaFrame.now) async throws {
        guard push.identity() != nil, (1...MediaFrame.maximum).contains(payload.bytes.count),
              (1...4).contains(payload.type) else { throw PushError.unavailable }
        let members = push.memberships()
        let channels = try payload.targets.map { row in
            guard row.state == .member, members.contains(row),
                  let key = push.localKey(for: row.peer) else { throw PushError.invalid }
            return try PeerChannel(local: key, peer: row.peer)
        }
        try await MediaFiles.shared.stage(payload, channels: channels, id: id, sent: sent)
        refresh()
        let preview = FlashPreview(sender: payload.sender, type: payload.type)
        for row in payload.targets {
            sessions[row.peer]?.wake()
            Task { await push.mediaPending(row, id: id, preview: preview) }
        }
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
    private var lastRosterRequest: ContinuousClock.Instant?
    private var lastRosterRequestSent = [PhoneMembership.ID: Int64]()
    private var lastRosterReceived = [PhoneMembership.ID: Int64]()
    private var rosterRefreshes = [PhoneMembership.ID: Int64]()
    private var lastRosterRefreshSent = [PhoneMembership.ID: Int64]()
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
        guard !row.owned, row.state == .member else { return }
        rosterRefreshes[row.id] = row.generation
        lastRosterRefreshSent[row.id] = nil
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
            while !Task.isCancelled && local == push.localKey(for: peer)?.publicKey.rawRepresentation {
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
        lastRosterRequest = nil
        lastRosterRequestSent.removeAll()
        lastRosterRefreshSent.removeAll()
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
                let members = push.memberships().filter { $0.peer == peer && $0.state == .member }
                for row in members {
                    try Task.checkCancellation()
                    guard local == push.localKey(for: peer)?.publicKey.rawRepresentation, push.memberships().contains(row) else { return }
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
                    if !row.owned, rosterRefreshes[row.id] == row.generation, lastRosterRefreshSent[row.id] == nil {
                        let request = MediaFrame.rosterRequest(for: row)
                        let box = try ChaChaPoly.seal(request.encode(), using: channel.mediaSend)
                        try await socket.send(.data(box.combined))
                        lastRosterRefreshSent[row.id] = request.sent
                    }
                    guard row.owned, subscribers[row.id] == row.generation,
                          let roster = await PhoneRoster.snapshot(for: row) else { continue }
                    try Task.checkCancellation()
                    guard local == push.localKey(for: peer)?.publicKey.rawRepresentation, push.memberships().contains(row) else { return }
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
            guard !Task.isCancelled, local == push.localKey(for: peer)?.publicKey.rawRepresentation else { return }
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
                          let row = push.memberships().first(where: { $0.peer == peer && !$0.owned && frame.matches($0, inbound: true) }),
                          rosterRefreshes[row.id] == row.generation,
                          frame.sent > (lastRosterReceived[row.id] ?? 0), PhoneRoster.decode(plain.dropFirst(58)) != nil
                    else { continue }
                    lastRosterReceived[row.id] = frame.sent
                    push.storeRoster(plain.dropFirst(58), sent: frame.sent, for: row, local: local)
                    continue
                }
                if plain.first == MediaFrame.profile {
                    guard ready, let frame = try? MediaFrame.decode(plain),
                          let row = push.memberships().first(where: { $0.peer == peer && frame.matches($0, inbound: true) }),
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
                    guard ready, let row = push.memberships().first(where: { $0.peer == peer && frame.matches($0, inbound: true) }),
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
                          frame.sent > (lastRosterRequestSent[id] ?? 0),
                          push.memberships().contains(where: { $0.id == id && frame.matches($0, inbound: true) })
                    else { continue }
                    if let lastRosterRequest, lastRosterRequest.duration(to: .now) < .seconds(5) { continue }
                    lastRosterRequestSent[id] = frame.sent
                    lastRosterRequest = .now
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
                    guard push.memberships().contains(where: { $0.peer == peer && frame.matches($0, inbound: false) }) else {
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
        guard let sender = members.first(where: { $0.peer == peer && frame.matches($0, inbound: true) }) else {
            throw PushError.invalid
        }
        let history = "media.seen." + channel.incoming
        let seen = push.defaults.stringArray(forKey: history) ?? []
        if seen.contains(frame.id.uuidString) { return }
        if frame.offset == 0 { receiving = frame }
        guard receiving == frame else { throw PushError.invalid }
        try await files.append(frame, payload: payload, at: partial)
        receiving = frame.next
        guard receiving == nil else { return }
        let others = frame.forwardingTargets(from: sender, members: members)
        // Owners receive directly. Never trust unauthenticated EXIF author strings when
        // forwarding notifications to other members; use the authenticated peer profile instead.
        if sender.owned && !others.isEmpty {
            let verifiedSenderName = push.profile(for: sender)?.name
            try await PhoneMedia.shared.enqueue(
                file: partial, type: frame.type, targets: others, id: frame.id, sent: frame.sent,
                sender: verifiedSenderName
            )
        }
        guard !Task.isCancelled, push.memberships().contains(sender) else { throw PushError.invalid }
        let committedURL = try await files.commit(frame, file: partial)
        push.defaults.set(Array((seen + [frame.id.uuidString]).suffix(2048)), forKey: history)
        push.defaults.set(MediaFrame.now, forKey: "media.seen.updated." + channel.incoming)
        let wasPending = InboxNotificationReconciler.shared.markPendingPeerMediaResolved(frame.id.uuidString)
        await CKContainer.flashpaper.loadInbox().value
        let unreadURLs: [URL] = if case let .completedFetching(urls) = Current.inboxURLsSubject.value {
            urls ?? []
        } else {
            []
        }
        if !wasPending && UIApplication.shared.applicationState == .background {
            let senderName = push.profile(for: sender)?.name
            let isVideo = frame.type == 3 || frame.type == 4
            let title: String = if let senderName, !senderName.isEmpty {
                isVideo ? L10n.videoFrom(senderName) : L10n.photoFrom(senderName)
            } else {
                isVideo ? "New Video" : "New Photo"
            }
            await InboxNotificationReconciler.shared.postDeliveredTaps(
                [DeliveredTapNotification(
                    tapID: committedURL.lastPathComponent,
                    title: title,
                    groupID: frame.group.uuidString,
                    groupName: sender.title
                )],
                totalUnreadInboxCount: unreadURLs.count
            )
        } else {
            await InboxNotificationReconciler.shared.reconcile(unreadURLs: unreadURLs)
        }
    }
}

