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

    private static func directory(for account: String, in root: URL) -> URL {
        let key = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return root.appending(path: key, directoryHint: .isDirectory)
    }

    static func resolvedDirectory(root: URL, account: String, legacyAccount: String? = nil) -> URL {
        let current = directory(for: account, in: root)
        guard let legacyAccount, legacyAccount != account else { return current }
        let legacy = directory(for: legacyAccount, in: root)
        let files = FileManager.default
        guard !files.fileExists(atPath: current.path), files.fileExists(atPath: legacy.path) else { return current }
        do {
            try files.createDirectory(at: root, withIntermediateDirectories: true)
            try files.moveItem(at: legacy, to: current)
            return current
        } catch {
            return legacy
        }
    }

    @MainActor static var current: Self {
        let root = URL.applicationSupportDirectory.appending(path: "SavedTaps", directoryHint: .isDirectory)
        guard let profile = Current.cloudKitUserSubject.value else {
            return Self(unresolved: ())
        }
        return Self(directory: resolvedDirectory(root: root,
                                                 account: profile.stableAccountIdentifier,
                                                 legacyAccount: profile.recordID.recordName))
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
        // Both paths are normally in Application Support. Linking gives the archive its
        // own lifetime before a swipe can unlink the inbox file, even for large videos;
        // fall back to an atomic copy if linking across volumes fails (F030).
        guard !contains(source) else { return }
        let target = destination(for: source)
        do {
            try FileManager.default.linkItem(at: source, to: target)
        } catch {
            let staging = directory.appending(component: ".staging-\(UUID().uuidString)-\(source.lastPathComponent)")
            defer { try? FileManager.default.removeItem(at: staging) }
            try FileManager.default.copyItem(at: source, to: staging)
            try FileManager.default.moveItem(at: staging, to: target)
        }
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
