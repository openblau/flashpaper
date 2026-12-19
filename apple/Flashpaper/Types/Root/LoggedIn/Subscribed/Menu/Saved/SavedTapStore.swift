// SavedTapStore.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CryptoKit
import Foundation

/// The inbox gives each received tap an immutable, timestamp-prefixed UUID.
nonisolated struct SavedTapStore: Sendable {
    enum ResolutionError: LocalizedError {
        case accountUnavailable

        var errorDescription: String? {
            "Flashpaper is still restoring your account. Try again."
        }
    }

    let directory: URL
    private let isResolved: Bool

    init(directory: URL) {
        self.directory = directory
        isResolved = true
    }

    private init(unresolved: Void) {
        directory = URL.applicationSupportDirectory.appending(path: "SavedTaps/unresolved", directoryHint: .isDirectory)
        isResolved = false
    }

    @MainActor static var current: Self {
        guard let account = Current.cloudKitUserSubject.value?.recordID.recordName else {
            return Self(unresolved: ())
        }
        let key = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return Self(directory: URL.applicationSupportDirectory
            .appending(path: "SavedTaps/\(key)", directoryHint: .isDirectory))
    }

    private func destination(for source: URL) -> URL {
        directory.appending(component: source.lastPathComponent)
    }

    func contains(_ source: URL) -> Bool {
        isResolved && FileManager.default.fileExists(atPath: destination(for: source).path)
    }

    func save(_ source: URL) throws {
        guard isResolved else { throw ResolutionError.accountUnavailable }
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
        guard isResolved else { throw ResolutionError.accountUnavailable }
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
        guard isResolved else { throw ResolutionError.accountUnavailable }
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
