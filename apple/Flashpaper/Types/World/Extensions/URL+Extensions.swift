// URL+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import CryptoKit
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

    static func inboxSaveURL(in directory: URL = inboxURL, deduplicationID: String,
                             pathExtension: String, date: Date = Date()) -> URL {
        ensureDirectoryExists(directory)
        let digest = SHA256.hash(data: Data(deduplicationID.utf8)).map { String(format: "%02x", $0) }.joined()
        let timestamp = String(format: "%017.6f", max(0, date.timeIntervalSince1970))
        return directory.appendingPathComponent("\(timestamp)-\(digest)").appendingPathExtension(pathExtension)
    }

    static func inboxSaveURL(deduplicationID: String, fileExtension: FileExtension, date: Date = Date()) -> URL {
        inboxSaveURL(deduplicationID: deduplicationID, pathExtension: fileExtension.rawValue, date: date)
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
        guard fileManager.fileExists(atPath: legacy.path) else { return }
        if !fileManager.fileExists(atPath: destination.path) {
            try fileManager.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true)
            try fileManager.moveItem(at: legacy, to: destination)
            ensureDirectoryExists(destination, fileManager: fileManager)
            return
        }
        ensureDirectoryExists(destination, fileManager: fileManager)
        let items = try fileManager.contentsOfDirectory(at: legacy, includingPropertiesForKeys: nil)
        for item in items {
            let target = destination.appendingPathComponent(item.lastPathComponent)
            if fileManager.fileExists(atPath: target.path) {
                try fileManager.removeItem(at: item)
            } else {
                try fileManager.moveItem(at: item, to: target)
            }
        }
        let remaining = (try? fileManager.contentsOfDirectory(at: legacy, includingPropertiesForKeys: nil)) ?? []
        if remaining.isEmpty {
            try fileManager.removeItem(at: legacy)
        }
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

    // MARK: - Leftovers

    /// A process killed mid-capture or mid-send leaves its temporary media behind.
    /// Nothing in these folders outlives the process that wrote it.
    static func removeCaptureLeftovers(createdBefore cutoff: Date,
                                       in directories: [URL] = [outboxURL, encryptedOutboxURL]) {
        let fileManager = FileManager.default
        for directory in directories {
            let files = (try? fileManager.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.creationDateKey])) ?? []
            for file in files {
                guard let created = try? file.resourceValues(forKeys: [.creationDateKey]).creationDate,
                      created < cutoff else { continue }
                try? fileManager.removeItem(at: file)
            }
        }
    }

    // MARK: - Private

    static func sortableTimestampUUID(for date: Date) -> String {
        let timestamp = max(0, date.timeIntervalSince1970)
        return String(format: "%017.6f-%@", timestamp, UUID().uuidString)
    }

    static func ensureDirectoryExists(_ directory: URL, fileManager: FileManager = .default) {
        var dir = directory
        if !fileManager.fileExists(atPath: dir.path) {
            try? fileManager.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        // Unread ephemeral inbox taps and outbox ciphertexts must never enter iCloud or Finder backups.
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
    }
}
