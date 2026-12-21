// FlashMedia.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import ImageIO
import Synchronization
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

/// Tracks committed video drafts independently of `MessagesViewController` lifetime so
/// Messages can upload across view controller teardown and screen lock, while bounded
/// cleanup releases sent or abandoned temp directories (F109).
nonisolated final class FlashDraftRegistry: Sendable {
    static let defaultRoot = FileManager.default.temporaryDirectory
        .appending(path: "FlashpaperDrafts", directoryHint: .isDirectory)
    static let shared = FlashDraftRegistry()
    static let defaultSendingGrace: TimeInterval = 600
    static let defaultStaleGrace: TimeInterval = 86_400

    private struct Entry: Codable, Sendable {
        let directoryName: String
        let directoryPath: String
        let insertedAt: Date
        var sendingStartedAt: Date?
    }

    private struct State: Sendable {
        var entries: [String: Entry] = [:]
        var cleanupTasks: [String: Task<Void, Never>] = [:]
        var loaded = false
    }

    let root: URL
    let sendingGrace: TimeInterval
    let staleGrace: TimeInterval
    private let state = Mutex<State>(State())

    private var indexURL: URL { root.appending(path: "draft-registry.json") }

    init(root: URL = FlashDraftRegistry.defaultRoot,
         sendingGrace: TimeInterval = FlashDraftRegistry.defaultSendingGrace,
         staleGrace: TimeInterval = FlashDraftRegistry.defaultStaleGrace) {
        self.root = root
        self.sendingGrace = max(0, sendingGrace)
        self.staleGrace = max(0, staleGrace)
    }

    func register(messageID: UUID, directory: URL, now: Date = Date()) {
        let key = messageID.uuidString
        let entry = Entry(
            directoryName: directory.lastPathComponent,
            directoryPath: directory.path,
            insertedAt: now,
            sendingStartedAt: nil
        )
        let expired = state.withLock { s -> [URL] in
            ensureLoadedLocked(&s)
            s.entries[key] = entry
            let removed = pruneExpiredLocked(&s, now: now, excludingKey: key)
            persistLocked(s)
            return removed
        }
        for url in expired { try? FileManager.default.removeItem(at: url) }
    }

    func markSending(messageID: UUID, now: Date = Date()) {
        let key = messageID.uuidString
        let grace = sendingGrace
        let expired = state.withLock { s -> [URL] in
            ensureLoadedLocked(&s)
            guard var entry = s.entries[key] else {
                return pruneExpiredLocked(&s, now: now, excludingKey: nil)
            }
            entry.sendingStartedAt = now
            s.entries[key] = entry
            s.cleanupTasks[key]?.cancel()
            if grace > 0 {
                s.cleanupTasks[key] = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(grace))
                    guard !Task.isCancelled else { return }
                    self?.sweep()
                }
            } else {
                s.cleanupTasks[key] = nil
            }
            let removed = pruneExpiredLocked(&s, now: now, excludingKey: nil)
            persistLocked(s)
            return removed
        }
        for url in expired { try? FileManager.default.removeItem(at: url) }
    }

    func cancel(messageID: UUID) {
        let key = messageID.uuidString
        let removedURL = state.withLock { s -> URL? in
            ensureLoadedLocked(&s)
            s.cleanupTasks.removeValue(forKey: key)?.cancel()
            guard let entry = s.entries.removeValue(forKey: key) else { return nil }
            persistLocked(s)
            return directoryURL(for: entry)
        }
        if let removedURL {
            try? FileManager.default.removeItem(at: removedURL)
        }
    }

    func contains(messageID: UUID) -> Bool {
        state.withLock { s in
            ensureLoadedLocked(&s)
            return s.entries[messageID.uuidString] != nil
        }
    }

    func sweep(now: Date = Date(), excluding excludedDirectoryName: String? = nil) {
        let (expired, protectedNames) = state.withLock { s -> ([URL], Set<String>) in
            ensureLoadedLocked(&s)
            let removed = pruneExpiredLocked(&s, now: now, excludingKey: nil)
            if !removed.isEmpty { persistLocked(s) }
            let active = Set(s.entries.values.map(\.directoryName))
            return (removed, active)
        }
        for url in expired { try? FileManager.default.removeItem(at: url) }

        let indexName = indexURL.lastPathComponent
        let items = try? FileManager.default.contentsOfDirectory(
            at: root,
            includingPropertiesForKeys: [.creationDateKey]
        )
        for draft in items ?? [] {
            let name = draft.lastPathComponent
            if name == indexName || name == excludedDirectoryName || protectedNames.contains(name) {
                continue
            }
            if let date = try? draft.resourceValues(forKeys: [.creationDateKey]).creationDate,
               now.timeIntervalSince(date) >= staleGrace {
                try? FileManager.default.removeItem(at: draft)
            }
        }
    }

    private func directoryURL(for entry: Entry) -> URL {
        let candidate = root.appending(path: entry.directoryName, directoryHint: .isDirectory)
        if FileManager.default.fileExists(atPath: candidate.path) {
            return candidate
        }
        return URL(fileURLWithPath: entry.directoryPath, isDirectory: true)
    }

    private func ensureLoadedLocked(_ s: inout State) {
        guard !s.loaded else { return }
        s.loaded = true
        guard let data = try? Data(contentsOf: indexURL),
              let decoded = try? JSONDecoder().decode([String: Entry].self, from: data) else { return }
        s.entries = decoded
    }

    private func pruneExpiredLocked(_ s: inout State, now: Date, excludingKey: String?) -> [URL] {
        var expiredKeys: [String] = []
        var removedURLs: [URL] = []
        for (key, entry) in s.entries where key != excludingKey {
            let sendingExpired = entry.sendingStartedAt.map { now.timeIntervalSince($0) >= sendingGrace } ?? false
            let staleExpired = now.timeIntervalSince(entry.insertedAt) >= staleGrace
            if sendingExpired || staleExpired {
                expiredKeys.append(key)
                removedURLs.append(directoryURL(for: entry))
            }
        }
        for key in expiredKeys {
            s.entries.removeValue(forKey: key)
            s.cleanupTasks.removeValue(forKey: key)?.cancel()
        }
        return removedURLs
    }

    private func persistLocked(_ s: State) {
        try? FileManager.default.createDirectory(
            at: root,
            withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
        )
        guard let data = try? JSONEncoder().encode(s.entries) else { return }
        try? data.write(to: indexURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}

/// Keep a captured movie alive until Messages sends or discards its draft.
nonisolated final class FlashFiles: Sendable {
    let directory: URL
    private let committed = Mutex<Bool>(false)

    init(root: URL = FlashDraftRegistry.defaultRoot) throws {
        directory = root.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(
            at: directory,
            withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
        )
        // An extension process may be killed without a final lifecycle callback.
        if root.standardizedFileURL == FlashDraftRegistry.shared.root.standardizedFileURL {
            FlashDraftRegistry.shared.sweep(excluding: directory.lastPathComponent)
        } else {
            FlashDraftRegistry(root: root).sweep(excluding: directory.lastPathComponent)
        }
    }

    /// Each capture or edited movie has its own protected directory.
    var recording: URL { directory.appending(path: "capture.mov") }

    /// Transfers directory ownership to the persistent draft registry once inserted into Messages,
    /// disarming `deinit` deletion so dismissal or concurrent draft resets never unlink an active draft (F109).
    func commit(for messageID: UUID, registry: FlashDraftRegistry = .shared) {
        let alreadyCommitted = committed.withLock { flag -> Bool in
            let previous = flag
            flag = true
            return previous
        }
        guard !alreadyCommitted else { return }
        registry.register(messageID: messageID, directory: directory)
    }

    deinit {
        guard !committed.withLock({ $0 }) else { return }
        try? FileManager.default.removeItem(at: directory)
    }
}

nonisolated enum FlashMedia: Sendable {
    case photo(UIImage)
    case video(FlashFiles)

    enum Failure: Error { case unreadable }

    /// Keep the same center crop as the aspect-fill preview. The keyboard and capture card
    /// are outside the frame, so an edge of the canvas must also be an edge of the export.
    private static func editedSize(_ canvas: CGSize, in source: CGSize) -> CGSize {
        let fit = AVMakeRect(aspectRatio: canvas, insideRect: CGRect(origin: .zero, size: source))
        // Video codecs require even pixel dimensions.
        return CGSize(width: max(2, floor(fit.width / 2) * 2), height: max(2, floor(fit.height / 2) * 2))
    }

    /// Flatten only the user-selected edits. Preserve the original for an insertion retry.
    @concurrent func applying(_ watermark: UIImage?,
                              draftRoot: URL = FlashDraftRegistry.defaultRoot) async throws -> FlashMedia {
        guard let watermark, let pixels = watermark.cgImage else { return self }
        switch self {
        case let .photo(image):
            let source = CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
            let size = Self.editedSize(watermark.size, in: source)
            let bounds = CGRect(origin: .zero, size: size)
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            format.opaque = true
            let result = UIGraphicsImageRenderer(size: size, format: format).image { _ in
                let origin = CGPoint(x: (size.width - source.width) / 2, y: (size.height - source.height) / 2)
                image.draw(in: CGRect(origin: origin, size: source))
                watermark.draw(in: bounds)
            }
            return .photo(result)
        case let .video(source):
            let movie = AVURLAsset(url: source.recording)
            let output = try FlashFiles(root: draftRoot)
            guard let session = AVAssetExportSession(asset: movie, presetName: AVAssetExportPresetHighestQuality) else {
                throw Failure.unreadable
            }
            guard let track = try await movie.loadTracks(withMediaType: .video).first else { throw Failure.unreadable }
            let sourceSize = try await track.orientedRenderLayout().renderSize
            let size = Self.editedSize(watermark.size, in: sourceSize)
            session.videoComposition = try await AVVideoComposition.overlay(pixels, on: movie, cropSize: size)
            session.metadata = []
            try Task.checkCancellation()
            try await session.export(to: output.recording, as: .mov)
            return .video(output)
        }
    }

    /// Bake in orientation and pass pixels only, without camera or location metadata.
    @concurrent static func photoData(_ data: Data) async throws -> FlashMedia {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: 1920
        ]
        guard !data.isEmpty, let source = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetCount(source) > 0,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw Failure.unreadable
        }
        return .photo(UIImage(cgImage: image))
    }
}
