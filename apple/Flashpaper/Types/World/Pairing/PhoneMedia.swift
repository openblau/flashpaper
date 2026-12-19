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
                $0.state == .member && $0.generation <= sent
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
            guard (1...5).contains(f.type) || (f.type == profile && f.id == profileID && f.offset == 0 && f.size <= 32_878),
                  bytes[25] <= 1, (now - day...now + 300_000).contains(f.sent),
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
private actor MediaFiles {
    static let shared = MediaFiles()
    private let root = URL.inboxURL.deletingLastPathComponent().appendingPathComponent("peer-media")
    private let fm = FileManager.default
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

    func commit(_ frame: MediaFrame, file: URL) throws {
        try fm.createDirectory(at: URL.inboxURL, withIntermediateDirectories: true)
        let url = URL.inboxURL.appendingPathComponent(URL.sortableTimestampUUID(for: Date()))
            .appendingPathExtension(MediaFrame.extensions[Int(frame.type)])
        try fm.moveItem(at: file, to: url)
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
        guard UIApplication.shared.applicationState != .background, let key = push.identity() else { return stop() }
        let peers = Set(push.memberships().filter { $0.state == .member }.map(\.peer))
        for (peer, session) in sessions where !peers.contains(peer) || session.local != key.publicKey.rawRepresentation {
            sessions.removeValue(forKey: peer)?.stop()
        }
        for peer in peers where sessions[peer] == nil {
            guard let channel = try? PeerChannel(local: key, peer: peer) else { continue }
            let link = MediaConnection(local: key.publicKey.rawRepresentation, peer: peer, channel: channel)
            sessions[peer] = link
            link.start()
        }
        Task { await MediaFiles.shared.prune() }
    }

    func enqueue(_ payload: PhonePayload, id: UUID = UUID(), sent: Int64 = MediaFrame.now) async throws {
        guard let key = push.identity(), (1...MediaFrame.maximum).contains(payload.bytes.count),
              (1...4).contains(payload.type) else { throw PushError.unavailable }
        let members = push.memberships()
        let channels = try payload.targets.map { row in
            guard row.state == .member, members.contains(row) else { throw PushError.invalid }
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
    private let push = PeerPush.shared
    private let files = MediaFiles.shared
    private let partial = URL.randomURL
    private var socket: URLSessionWebSocketTask?
    private var listener: Task<Void, Never>?
    private var sending: Task<Void, Never>?
    private var timeout: Task<Void, Never>?
    private var wakeAgain = false
    private var ready = false
    private var pending: MediaFrame?
    private var cursor: MediaFrame?
    private var receiving: MediaFrame?
    private var changes: AnyCancellable?
    private var publishing: Task<Void, Never>?
    private var requested = [PhoneMembership.ID: Int64]()
    private var subscribers = [PhoneMembership.ID: Int64]()
    private var lastRosterRequest: ContinuousClock.Instant?

    init(local: Data, peer: Data, channel: PeerChannel) {
        self.local = local
        self.peer = peer
        self.channel = channel
    }

    func start() {
        listener = Task {
            while !Task.isCancelled && local == push.identity()?.publicKey.rawRepresentation {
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
        lastRosterRequest = nil
        timeout?.cancel()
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
                    guard local == push.identity()?.publicKey.rawRepresentation, push.memberships().contains(row) else { return }
                    if requested[row.id] != row.generation {
                        let request = MediaFrame.profileRequest(for: row)
                        let box = try ChaChaPoly.seal(request.encode(), using: channel.mediaSend)
                        requested[row.id] = row.generation
                        try await socket.send(.data(box.combined))
                    }
                    guard row.owned, subscribers[row.id] == row.generation,
                          let roster = await PhoneRoster.snapshot(for: row) else { continue }
                    try Task.checkCancellation()
                    guard local == push.identity()?.publicKey.rawRepresentation, push.memberships().contains(row) else { return }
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
        let token = try await AppCheck.appCheck().token(forcingRefresh: false)
        try Task.checkCancellation()
        var request = URLRequest(url: URL(string: "wss://flashpaper-live.smelt-cash.workers.dev/v1")!)
        request.setValue(token.token, forHTTPHeaderField: "X-Firebase-AppCheck")
        request.setValue(channel.incoming, forHTTPHeaderField: "X-Route")
        request.setValue(channel.owner, forHTTPHeaderField: "X-Owner")
        request.setValue(channel.destination, forHTTPHeaderField: "X-Peer")
        let task = URLSession.shared.webSocketTask(with: request)
        task.maximumMessageSize = 1024 * 1024
        socket = task
        task.resume()
        while !Task.isCancelled {
            let message = try await task.receive()
            guard !Task.isCancelled, local == push.identity()?.publicKey.rawRepresentation else { return }
            switch message {
            case let .string(value):
                reset()
                ready = value == "ready"
                if ready { observeMembers() }
            case let .data(box):
                let plain = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: box), using: channel.mediaReceive)
                if plain.first == MediaFrame.profile {
                    guard ready, let frame = try? MediaFrame.decode(plain),
                          let row = push.memberships().first(where: { $0.peer == peer && frame.matches($0, inbound: true) }),
                          requested[row.id] == row.generation,
                          let profile = PhoneProfile(payload: plain.dropFirst(58), sent: frame.sent) else { continue }
                    push.remember(profile, for: row, local: local)
                    if row.owned && subscribers[row.id] != row.generation {
                        subscribers[row.id] = row.generation
                        syncMembers()
                    }
                    continue
                }
                let frame = try MediaFrame.decode(plain)
                if frame.isRosterRequest {
                    let id = PhoneMembership.ID(group: frame.group, peer: peer, owned: true)
                    guard ready, subscribers[id] == frame.generation,
                          push.memberships().contains(where: { $0.id == id && frame.matches($0, inbound: true) })
                    else { continue }
                    if let lastRosterRequest, lastRosterRequest.duration(to: .now) < .seconds(5) { continue }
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
        // Owners receive directly. A member can receive someone else's forwarded flash.
        if sender.owned && (!others.isEmpty || push.profile(for: sender)?.jpeg == nil) {
            let bytes = try Data(contentsOf: partial, options: .mappedIfSafe)
            let author = await PhonePayload.originalSender(file: partial, bytes: bytes, type: frame.type)
            if let author { push.remember(author, for: sender, local: local) }
            if !others.isEmpty {
                try await PhoneMedia.shared.enqueue(PhonePayload(bytes: bytes, type: frame.type, targets: others, sender: author?.name),
                                                    id: frame.id, sent: frame.sent)
            }
        }
        guard !Task.isCancelled, push.memberships().contains(sender) else { throw PushError.invalid }
        try await files.commit(frame, file: partial)
        push.defaults.set(Array((seen + [frame.id.uuidString]).suffix(2048)), forKey: history)
        await CKContainer.flashpaper.loadInbox().value
    }
}

