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

    static func randomInboxSaveURL(fileExtension: FileExtension, date: Date = Date()) -> URL {
        ensureDirectoryExists(inboxURL)
        return inboxURL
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
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("inbox", isDirectory: true)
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

    static func ensureDirectoryExists(_ directory: URL) {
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
