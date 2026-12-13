// SavedTapStore.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CryptoKit
import Foundation

/// The inbox gives each received tap an immutable, timestamp-prefixed UUID.
nonisolated struct SavedTapStore: Sendable {
    let directory: URL

    @MainActor static var current: Self {
        let account = Current.cloudKitUserSubject.value?.recordID.recordName ?? "local"
        let key = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return Self(directory: URL.applicationSupportDirectory
            .appending(path: "SavedTaps/\(key)", directoryHint: .isDirectory))
    }

    private func destination(for source: URL) -> URL {
        directory.appending(component: source.lastPathComponent)
    }

    func contains(_ source: URL) -> Bool {
        FileManager.default.fileExists(atPath: destination(for: source).path)
    }

    func save(_ source: URL) throws {
        var folder = directory
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try folder.setResourceValues(values)
        // Both paths are in Application Support. Linking gives the archive its
        // own lifetime before a swipe can unlink the inbox file, even for large videos.
        guard !contains(source) else { return }
        try FileManager.default.linkItem(at: source, to: destination(for: source))
    }

    func remove(_ source: URL) throws {
        try FileManager.default.removeItem(at: destination(for: source))
    }

    /// Unlink only gallery copies. A missing item is already gone, and one
    /// failed removal shouldn't prevent the rest of a selection from being deleted.
    @concurrent
    func remove(_ sources: [URL]) async throws {
        var failure: Error?
        for source in sources {
            do {
                try remove(source)
            } catch CocoaError.fileNoSuchFile {
                continue
            } catch {
                failure = failure ?? error
            }
        }
        if let failure { throw failure }
    }

    func items() throws -> [URL] {
        do {
            return try FileManager.default.contentsOfDirectory(at: directory,
                includingPropertiesForKeys: [.isRegularFileKey], options: [.skipsHiddenFiles])
                .filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
                .sorted { $0.lastPathComponent > $1.lastPathComponent }
        } catch CocoaError.fileReadNoSuchFile {
            return []
        }
    }
}
