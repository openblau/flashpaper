// URL+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation

nonisolated extension URL {
    static var sealedURL: SealedURL {
        SealedURL(
            ephemeralPublicKeyURL: randomEncryptedOutboxSaveURL(with: .dat),
            ciphertextURL: randomEncryptedOutboxSaveURL(with: .dat),
            signatureURL: randomEncryptedOutboxSaveURL(with: .dat)
        )
    }

    static var randomURL: URL {
        FileManager.default
            .temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
            .appendingPathExtension("dat")
    }

    // MARK: - Inbox

    static func randomInboxSaveURL(fileExtension: FileExtension, date: Date = Date(),
                                   account: String? = AccountScope.current()?.recordName) -> URL {
        let destination = inboxURL(account: account)
        ensureDirectoryExists(destination)
        return destination
            .appendingPathComponent(sortableTimestampUUID(for: date))
            .appendingPathExtension(fileExtension.rawValue)
    }

    static var inboxURL: URL {
        inboxURL(account: AccountScope.current()?.recordName)
    }

    static func inboxURL(account: String?) -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return inboxURL(base: base, account: account)
    }

    static func inboxURL(base: URL, account: String?) -> URL {
        guard let scope = AccountScope(recordName: account) else {
            return base.appendingPathComponent("unauthenticated/inbox", isDirectory: true)
        }
        return base
            .appendingPathComponent("accounts/\(scope.identifier)/inbox", isDirectory: true)
    }

    static func migrateLegacyInbox(base: URL, account: String, fileManager: FileManager = .default) throws {
        guard AccountScope(recordName: account) != nil else { return }
        let legacy = base.appendingPathComponent("inbox", isDirectory: true)
        let destination = inboxURL(base: base, account: account)
        guard fileManager.fileExists(atPath: legacy.path),
              !fileManager.fileExists(atPath: destination.path) else { return }
        try fileManager.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true)
        try fileManager.moveItem(at: legacy, to: destination)
    }

    // MARK: - Encrypted Outbox

    static func randomEncryptedOutboxSaveURL(with fileExtension: FileExtension) -> URL {
        ensureDirectoryExists(encryptedOutboxURL)
        return encryptedOutboxURL
            .appendingPathComponent(sortableTimestampUUID(for: Date()))
            .appendingPathExtension(fileExtension.rawValue)
    }

    static var encryptedOutboxURL: URL {
        FileManager.default
            .temporaryDirectory
            .appendingPathComponent("encrypted-outbox", isDirectory: true)
    }

    // MARK: - Outbox

    static func randomOutboxSaveURL(with fileExtension: FileExtension) -> URL {
        ensureDirectoryExists(outboxURL)
        return outboxURL
            .appendingPathComponent(sortableTimestampUUID(for: Date()))
            .appendingPathExtension(fileExtension.rawValue)
    }

    static var outboxURL: URL {
        FileManager.default
            .temporaryDirectory
            .appendingPathComponent("outbox", isDirectory: true)
    }

    // MARK: - Private

    static func sortableTimestampUUID(for date: Date) -> String {
        let timestamp = max(0, date.timeIntervalSince1970)
        return String(format: "%017.6f-%@", timestamp, UUID().uuidString)
    }

    private static func ensureDirectoryExists(_ directory: URL) {
        var dir = directory
        if !FileManager.default.fileExists(atPath: dir.path) {
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        // Unread ephemeral inbox taps and outbox ciphertexts must never enter iCloud or Finder backups.
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
    }
}
