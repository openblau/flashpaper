// CKContainer+Messages.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import CryptoKit
import os
import UIKit
import UserNotifications

nonisolated struct ScopedCloudKitRecordID: Hashable, Sendable {
    let scope: CKDatabase.Scope
    let recordID: CKRecord.ID

    init(scope: CKDatabase.Scope, recordID: CKRecord.ID) {
        self.scope = scope
        self.recordID = recordID
    }

    init(record: CKRecord) {
        scope = record.isOwnedByCurrentUser ? .private : .shared
        recordID = record.recordID
    }
}

nonisolated enum MessageCryptoPolicy {
    static func aad(recipientCryptoVersion: Int, scope: CKDatabase.Scope,
                    groupRecordName: String, recipientRecordName: String) -> Data {
        guard recipientCryptoVersion >= CKContainer.currentCryptoProtocolVersion else { return Data() }
        return CKContainer.messageContextAAD(
            groupRecordName: scope == .public ? nil : groupRecordName,
            recipientRecordName: recipientRecordName
        )
    }

    static func allowsLegacyUnbound(senderCryptoVersion: Int, usedPreviousSigning: Bool) -> Bool {
        senderCryptoVersion < CKContainer.currentCryptoProtocolVersion || usedPreviousSigning
    }

    /// Selects the AAD candidates allowed for a single local decryption key.
    /// Active v2 keys require bound context AAD unless the sender advertised v1 or signed with its grace key.
    /// An archived pre-v2 legacy encryption key also permits unbound AAD so v2-sender -> v1-recipient
    /// messages remain readable after the recipient upgrades to v2.
    static func aadCandidates(contextAAD: Data,
                              allowLegacyUnboundForSender: Bool,
                              keyAllowsLegacyUnbound: Bool) -> [Data] {
        guard !contextAAD.isEmpty, allowLegacyUnboundForSender || keyAllowsLegacyUnbound else {
            return [contextAAD]
        }
        return [contextAAD, Data()]
    }

    static func hasValidParent(_ message: CKRecord, group: CKRecord, scope: CKDatabase.Scope) -> Bool {
        guard scope == .private || scope == .shared,
              scope == (group.isOwnedByCurrentUser ? CKDatabase.Scope.private : CKDatabase.Scope.shared) else { return false }
        return message.recordID.zoneID == group.recordID.zoneID && message.parent?.recordID == group.recordID
    }
}

nonisolated struct MessageRecipients: Sendable {
    let group: CKRecord
    let groupName: String
    let scope: CKDatabase.Scope
    let expectedCount: Int
    let publicKeys: [CKRecord]
    var zoneReceiptsWritable = true

    /// Never publish a partial recipient snapshot when a key is missing, malformed or duplicated.
    var encryptionKeys: [String: Curve25519.KeyAgreement.PublicKey]? {
        guard expectedCount > 0, publicKeys.count == expectedCount else { return nil }
        var keys = [String: Curve25519.KeyAgreement.PublicKey]()
        for record in publicKeys {
            guard let creator = record[CryptoKey.creator] as? CKRecord.Reference,
                  keys[creator.recordID.recordName] == nil,
                  let data = record[CryptoKey.encryption] as? Data,
                  let key = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: data) else { return nil }
            keys[creator.recordID.recordName] = key
        }
        return keys
    }

    func usesVideoEnvelope(for capture: MediaCapture) -> Bool {
        guard case .movie = capture, zoneReceiptsWritable, scope == .private || scope == .shared else { return false }
        return publicKeys.allSatisfy {
            ($0[CryptoKey.videoEnvelopeVersion] as? NSNumber)?.intValue == VideoEnvelope.version
        }
    }

    var allSupportContextAAD: Bool {
        !publicKeys.isEmpty && publicKeys.allSatisfy {
            (($0[CryptoKey.cryptoVersion] as? NSNumber)?.intValue ?? 1) >= CKContainer.currentCryptoProtocolVersion
        }
    }

    var cryptoVersionsByRecipient: [String: Int] {
        var map = [String: Int]()
        for record in publicKeys {
            guard let creator = record[CryptoKey.creator] as? CKRecord.Reference else { continue }
            map[creator.recordID.recordName] = (record[CryptoKey.cryptoVersion] as? NSNumber)?.intValue ?? 1
        }
        return map
    }
}

nonisolated enum AutoSaveMedia: Sendable {
    case photo(data: Data, uniformTypeIdentifier: String)
    case video(URL)

    var asset: PhotoLibraryAsset {
        switch self {
        case let .photo(data, identifier): .photo(data, uniformTypeIdentifier: identifier)
        case let .video(url): .video(url)
        }
    }

    func cleanUp() {
        if case let .video(url) = self {
            try? FileManager.default.removeItem(at: url)
        }
    }
}

nonisolated struct OutgoingMessageBatch: Sendable {
    let records: [CKRecord]
    let databaseScope: CKDatabase.Scope
    let groupName: String
    var phonePayload: PhonePayload? = nil
    var autoSaveMedia: AutoSaveMedia? = nil
}

nonisolated enum SendPreparationResult: Sendable {
    case ready(OutgoingMessageBatch)
    case noOtherParticipants(groupName: String)
    case missingRecipientKeys(groupName: String, expectedCount: Int)
    case failed(String)
}

nonisolated enum SendUploadResult: Equatable, Sendable {
    case sent(count: Int, groupName: String)
    case partial(deliveredCount: Int, expectedCount: Int, groupName: String, message: String)
    case failed(String)

    static func outcome(deliveredCount: Int, expectedCount: Int, groupName: String, error: Error?) -> Self {
        let message = error?.localizedDescription ?? "Could not upload message to iCloud."
        if deliveredCount == expectedCount { return .sent(count: deliveredCount, groupName: groupName) }
        if deliveredCount > 0 {
            return .partial(deliveredCount: deliveredCount, expectedCount: expectedCount, groupName: groupName, message: message)
        }
        return .failed(message)
    }
}

nonisolated enum MessageFlushWindow: String, CaseIterable, Sendable {
    case oneWeek
    case oneMonth
    case oneYear
    case all

    var title: String {
        switch self {
        case .oneWeek: return "Older than 1 Week"
        case .oneMonth: return "Older than 1 Month"
        case .oneYear: return "Older than 1 Year"
        case .all: return "All Eligible Messages"
        }
    }

    var shortDescription: String {
        switch self {
        case .oneWeek: return "older than 1 week"
        case .oneMonth: return "older than 1 month"
        case .oneYear: return "older than 1 year"
        case .all: return "undownloaded"
        }
    }

    func cutoffDate(relativeTo now: Date = Date(),
                    calendar: Calendar = Calendar(identifier: .gregorian)) -> Date? {
        switch self {
        case .oneWeek:
            return calendar.date(byAdding: .day, value: -7, to: now)
        case .oneMonth:
            return calendar.date(byAdding: .month, value: -1, to: now)
        case .oneYear:
            return calendar.date(byAdding: .year, value: -1, to: now)
        case .all:
            return nil
        }
    }
}

nonisolated enum AutoFlushPolicy: String, CaseIterable, Sendable {
    case off
    case oneWeek
    case oneMonth
    case oneYear

    var title: String {
        switch self {
        case .off: return "Off"
        case .oneWeek: return "1 Week"
        case .oneMonth: return "1 Month"
        case .oneYear: return "1 Year"
        }
    }

    var subtitle: String {
        switch self {
        case .off: return "Off — keep undownloaded messages until opened"
        case .oneWeek: return "Automatically flush messages older than 1 week"
        case .oneMonth: return "Automatically flush messages older than 1 month"
        case .oneYear: return "Automatically flush messages older than 1 year"
        }
    }

    var flushWindow: MessageFlushWindow? {
        switch self {
        case .off: return nil
        case .oneWeek: return .oneWeek
        case .oneMonth: return .oneMonth
        case .oneYear: return .oneYear
        }
    }

    static func current(account: AccountScope? = nil, defaults: UserDefaults = .standard) -> AutoFlushPolicy {
        guard let scope = account ?? AccountScope.current(defaults: defaults),
              let raw = defaults.string(forKey: scope.key(Constant.autoFlushServerMessages)),
              let policy = AutoFlushPolicy(rawValue: raw) else {
            return .off
        }
        return policy
    }

    static func setCurrent(_ policy: AutoFlushPolicy, account: AccountScope? = nil, defaults: UserDefaults = .standard) {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return }
        defaults.set(policy.rawValue, forKey: scope.key(Constant.autoFlushServerMessages))
    }

    static func lastAutoFlushDate(account: AccountScope? = nil, defaults: UserDefaults = .standard) -> Date? {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return nil }
        return defaults.object(forKey: scope.key(Constant.lastAutoFlushDate)) as? Date
    }

    static func setLastAutoFlushDate(_ date: Date?, account: AccountScope? = nil, defaults: UserDefaults = .standard) {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return }
        let key = scope.key(Constant.lastAutoFlushDate)
        if let date {
            defaults.set(date, forKey: key)
        } else {
            defaults.removeObject(forKey: key)
        }
    }
}

nonisolated struct MessageFlushReport: Equatable, Sendable {
    let scannedCount: Int
    let matchedCount: Int
    let deletedCount: Int
    let failedCount: Int
}

nonisolated enum InboxSourcePartition: Hashable, Sendable {
    case privateZone
    case sharedZone(ownerName: String, zoneName: String)
    case publicDatabase
    case legacy

    var key: String {
        switch self {
        case .privateZone: "private"
        case let .sharedZone(ownerName, zoneName): "shared|\(ownerName)|\(zoneName)"
        case .publicDatabase: "public"
        case .legacy: "legacy"
        }
    }
}

/// Tracks already-downloaded CloudKit message record names locally so messages are never duplicated
/// even if deleting a received record from the public database fails due to permissions or network loss.
/// Entries are partitioned by source/zone and stored in an account-scoped file in Application Support
/// so growth cannot impact iOS's UserDefaults quota and one failing zone cannot block pruning others.
nonisolated struct ProcessedMessageStore: Sendable {
    static let maxEntriesPerPartition = 2_000

    private let key: String
    private let accountScope: AccountScope?
    private let explicitBase: URL?

    init(key: String) {
        self.key = key
        accountScope = nil
        explicitBase = nil
    }

    init(account: String?, base: URL? = nil) {
        accountScope = AccountScope(recordName: account)
        key = AccountScope.key(Constant.processedMessageRecordNames, account: account)
        explicitBase = base
    }

    static func storageURL(base: URL? = nil, account: AccountScope) -> URL {
        let root = base
            ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return root
            .appendingPathComponent("accounts/\(account.identifier)", isDirectory: true)
            .appendingPathComponent("processed-messages.json")
    }

    private func fileURL(defaults: UserDefaults) -> URL? {
        guard let accountScope else { return nil }
        guard explicitBase != nil || defaults === UserDefaults.standard else { return nil }
        return Self.storageURL(base: explicitBase, account: accountScope)
    }

    private func loadPartitions(defaults: UserDefaults) -> [String: [String]] {
        if let url = fileURL(defaults: defaults) {
            if let data = try? Data(contentsOf: url),
               let decoded = try? JSONDecoder().decode([String: [String]].self, from: data) {
                return decoded
            }
            // One-time migration from legacy UserDefaults array into the account-scoped file.
            if let legacy = defaults.stringArray(forKey: key), !legacy.isEmpty {
                let migrated = [InboxSourcePartition.legacy.key: legacy]
                savePartitions(migrated, defaults: defaults)
                defaults.removeObject(forKey: key)
                return migrated
            }
            return [:]
        }
        if let data = defaults.data(forKey: key),
           let decoded = try? JSONDecoder().decode([String: [String]].self, from: data) {
            return decoded
        }
        if let legacy = defaults.stringArray(forKey: key), !legacy.isEmpty {
            return [InboxSourcePartition.legacy.key: legacy]
        }
        return [:]
    }

    private func savePartitions(_ partitions: [String: [String]], defaults: UserDefaults) {
        let cleaned = partitions.compactMapValues { values -> [String]? in
            guard !values.isEmpty else { return nil }
            return values.count > Self.maxEntriesPerPartition
                ? Array(values.suffix(Self.maxEntriesPerPartition))
                : values
        }
        if let url = fileURL(defaults: defaults) {
            if cleaned.isEmpty {
                try? FileManager.default.removeItem(at: url)
            } else {
                do {
                    let directory = url.deletingLastPathComponent()
                    URL.ensureDirectoryExists(directory)
                    let data = try JSONEncoder().encode(cleaned)
                    try data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
                    var localURL = url
                    var flags = URLResourceValues()
                    flags.isExcludedFromBackup = true
                    try? localURL.setResourceValues(flags)
                } catch {
                    AppLogger.fileManager.error("Failed persisting processed message store: \(error.localizedDescription, privacy: .private)")
                }
            }
            defaults.removeObject(forKey: key)
            return
        }
        if cleaned.isEmpty {
            defaults.removeObject(forKey: key)
        } else if let data = try? JSONEncoder().encode(cleaned) {
            defaults.set(data, forKey: key)
        }
    }

    func recordNames(defaults: UserDefaults = .standard) -> Set<String> {
        loadPartitions(defaults: defaults).values.reduce(into: Set<String>()) { $0.formUnion($1) }
    }

    func recordNames(in partition: InboxSourcePartition, defaults: UserDefaults = .standard) -> Set<String> {
        Set(loadPartitions(defaults: defaults)[partition.key] ?? [])
    }

    func contains(_ recordName: String, defaults: UserDefaults = .standard) -> Bool {
        recordNames(defaults: defaults).contains(recordName)
    }

    func markProcessed(_ recordNames: [String],
                       in partition: InboxSourcePartition = .legacy,
                       defaults: UserDefaults = .standard) {
        guard !recordNames.isEmpty else { return }
        var partitions = loadPartitions(defaults: defaults)
        var existing = partitions[partition.key] ?? []
        var seen = Set(existing)
        for name in recordNames where seen.insert(name).inserted {
            existing.append(name)
        }
        partitions[partition.key] = existing
        savePartitions(partitions, defaults: defaults)
    }

    func markCleanedUp(_ recordNames: [String], defaults: UserDefaults = .standard) {
        let removed = Set(recordNames)
        guard !removed.isEmpty else { return }
        var partitions = loadPartitions(defaults: defaults)
        var changed = false
        for (bucket, entries) in partitions {
            let filtered = entries.filter { !removed.contains($0) }
            if filtered.count != entries.count {
                partitions[bucket] = filtered
                changed = true
            }
        }
        if changed {
            savePartitions(partitions, defaults: defaults)
        }
    }

    /// Clears IDs whose remote record is gone. A failed delete keeps the ID so the record is not
    /// downloaded again while it still exists.
    func applyCleanup(_ deleteResults: [CKRecord.ID: Result<Void, Error>], recipient: String,
                      defaults: UserDefaults = .standard) {
        var cleaned = [String]()
        for (recordID, result) in deleteResults {
            switch result {
            case .success:
                cleaned += [recordID.recordName, "\(recipient)/\(recordID.recordName)"]
            case let .failure(error) where (error as? CKError)?.code == .unknownItem:
                cleaned += [recordID.recordName, "\(recipient)/\(recordID.recordName)"]
            case let .failure(error):
                AppLogger.cloudKit.notice("Delivered message cleanup pending: \(error.localizedDescription, privacy: .public)")
            }
        }
        markCleanedUp(cleaned, defaults: defaults)
    }

    /// Prunes entries in a single completed source/zone partition without waiting for unrelated zones.
    func retainOnly(presentRecordNames: Set<String>,
                    in partition: InboxSourcePartition,
                    recipient: String,
                    defaults: UserDefaults = .standard) {
        var partitions = loadPartitions(defaults: defaults)
        guard let existing = partitions[partition.key], !existing.isEmpty else { return }
        let prefix = recipient + "/"
        let retained = existing.filter { name in
            if presentRecordNames.contains(name) { return true }
            return name.hasPrefix(prefix) && presentRecordNames.contains(String(name.dropFirst(prefix.count)))
        }
        guard retained.count != existing.count else { return }
        partitions[partition.key] = retained
        savePartitions(partitions, defaults: defaults)
    }

    /// Keeps only IDs across all partitions whose record a complete inbox scan still saw.
    func retainOnly(presentRecordNames: Set<String>, recipient: String, defaults: UserDefaults = .standard) {
        var partitions = loadPartitions(defaults: defaults)
        let prefix = recipient + "/"
        var changed = false
        for (bucket, existing) in partitions {
            let retained = existing.filter { name in
                if presentRecordNames.contains(name) { return true }
                return name.hasPrefix(prefix) && presentRecordNames.contains(String(name.dropFirst(prefix.count)))
            }
            if retained.count != existing.count {
                partitions[bucket] = retained
                changed = true
            }
        }
        if changed {
            savePartitions(partitions, defaults: defaults)
        }
    }

    func clear(defaults: UserDefaults = .standard) {
        if let url = fileURL(defaults: defaults) {
            try? FileManager.default.removeItem(at: url)
        }
        defaults.removeObject(forKey: key)
    }
}

/// Pure, testable helper for recipient filtering and public key deduplication.
nonisolated enum MessageRoutingHelper {
    static func unreadTaps(_ taps: [DeliveredTapNotification], unreadURLs: [URL]) -> [DeliveredTapNotification] {
        let unreadIDs = Set(unreadURLs.map(\.lastPathComponent))
        return taps.filter { unreadIDs.contains($0.tapID) }
    }

    /// Extracts unique recipient `CKRecord.ID`s from a share, excluding the current user.
    static func recipientRecordIDs(from participants: [CKShare.Participant],
                                   currentUserParticipant: CKShare.Participant?,
                                   currentUserRecordID: CKRecord.ID) throws -> [CKRecord.ID] {
        var seen = Set<CKRecord.ID>()
        var result = [CKRecord.ID]()

        for participant in participants where participant.role == .owner || participant.acceptanceStatus == .accepted {
            if let current = currentUserParticipant, participant == current {
                continue
            }
            guard let recordID = participant.userIdentity.userRecordID else {
                throw CloudKitSyncError.missingUserRecordID
            }
            guard recordID != currentUserRecordID,
                  recordID.recordName != CKCurrentUserDefaultName else {
                continue
            }
            if seen.insert(recordID).inserted {
                result.append(recordID)
            }
        }
        return result
    }

    /// Selects the single most recently modified `PublicKey` record per recipient creator.
    static func latestPublicKeyRecordsByCreator(_ records: [CKRecord]) -> [CKRecord] {
        var latestByCreator = [CKRecord.ID: CKRecord]()
        for record in records {
            guard let creatorRef = record[CryptoKey.creator] as? CKRecord.Reference else { continue }
            let creatorID = creatorRef.recordID
            if let existing = latestByCreator[creatorID] {
                if (record.modificationDate ?? .distantPast) >= (existing.modificationDate ?? .distantPast) {
                    latestByCreator[creatorID] = record
                }
            } else {
                latestByCreator[creatorID] = record
            }
        }
        return Array(latestByCreator.values)
    }

    /// Extracts the intended recipient's CloudKit user `recordName` from either the zone-safe string field
    /// or the legacy `CKRecord.Reference` field.
    static func targetRecipientRecordName(for message: CKRecord) -> String? {
        if let recordName = message[MessageKey.recipientRecordName] as? String, !recordName.isEmpty {
            return recordName
        }
        if let reference = message[MessageKey.recipient] as? CKRecord.Reference, !reference.recordID.recordName.isEmpty {
            return reference.recordID.recordName
        }
        return nil
    }

    // Keep individually addressed movies for older clients until their own recipient downloads them.
    static let legacyMoviePrefix = "movie-"
    static let routingKeys = [MessageKey.recipientRecordName.rawValue, MessageKey.recipient.rawValue]

    /// Zone changes include every member's messages. Fetch assets only for unread messages addressed to us.
    /// Keep processed headers so a failed server deletion can be retried without downloading the video again.
    static func inboxMessages(from headers: [CKRecord], for recipient: String, processed: Set<String>,
                              load: ([CKRecord.ID]) async throws -> [CKRecord.ID: CKRecord]) async throws -> [CKRecord] {
        let addressed = headers.filter { targetRecipientRecordName(for: $0) == recipient }
        let pending = addressed.map(\.recordID).filter { !processed.contains($0.recordName) }
        guard !pending.isEmpty else { return addressed }
        let fetched = try await load(pending)
        return addressed.compactMap { header in
            if processed.contains(header.recordID.recordName) { return header }
            guard let message = fetched[header.recordID], targetRecipientRecordName(for: message) == recipient else { return nil }
            return message
        }
    }

    /// Explicit per-participant `.readOnly` permission takes precedence over `share.publicPermission == .readWrite`.
    static func canWriteToGroupZone(isOwnedByCurrentUser: Bool,
                                    participantPermission: CKShare.ParticipantPermission?,
                                    publicPermission: CKShare.ParticipantPermission) -> Bool {
        if isOwnedByCurrentUser { return true }
        let myPermission = participantPermission ?? .none
        return myPermission == .readWrite || (myPermission == .none && publicPermission == .readWrite)
    }

    /// Outgoing native CloudKit flashes must always live in the owner's private/shared iCloud zone,
    /// never falling back to the app container's `publicCloudDatabase`.
    static func targetDatabaseScope(isOwnedByCurrentUser: Bool,
                                    participantPermission: CKShare.ParticipantPermission?,
                                    publicPermission: CKShare.ParticipantPermission) -> CKDatabase.Scope? {
        guard canWriteToGroupZone(
            isOwnedByCurrentUser: isOwnedByCurrentUser,
            participantPermission: participantPermission,
            publicPermission: publicPermission
        ) else {
            return nil
        }
        return isOwnedByCurrentUser ? .private : .shared
    }

    /// Determines whether an undownloaded server `Message` or expired owned `VideoEnvelope` should be flushed for `window`.
    /// - In `privateCloudDatabase` (groups owned by the current user), every expired undownloaded message
    ///   uses the owner's iCloud storage and is eligible for cleanup. Owned `VideoEnvelope` and legacy `movie-*`
    ///   records become reclaimable once they exceed the conservative 30-day retention window.
    /// - In `sharedCloudDatabase` / `publicCloudDatabase`, only non-video messages sent by or addressed to the
    ///   current user are eligible so other members' messages and videos are never deleted.
    static func shouldFlush(record: CKRecord,
                            scope: CKDatabase.Scope,
                            currentUserRecordName: String,
                            window: MessageFlushWindow,
                            now: Date = Date(),
                            calendar: Calendar = Calendar(identifier: .gregorian)) -> Bool {
        if record.recordType == .videoReceipt { return false }
        let isProtectedVideo = record.recordType == .videoEnvelope
            || (record.recordType == .message && record.recordID.recordName.hasPrefix(legacyMoviePrefix))
        if isProtectedVideo {
            guard scope == .private, let createdAt = record.creationDate,
                  WallClock.elapsed(since: createdAt.timeIntervalSince1970, now: now.timeIntervalSince1970)
                      >= VideoEnvelope.retentionTTLSeconds else {
                return false
            }
            if let cutoff = window.cutoffDate(relativeTo: now, calendar: calendar) {
                return createdAt <= cutoff
            }
            return true
        }
        guard record.recordType == .message else { return false }
        return shouldFlush(
            creationDate: record.creationDate,
            recipientRecordName: targetRecipientRecordName(for: record),
            creatorRecordName: record.creatorUserRecordID?.recordName,
            scope: scope,
            currentUserRecordName: currentUserRecordName,
            window: window,
            now: now,
            calendar: calendar
        )
    }

    static func shouldFlush(creationDate: Date?,
                            recipientRecordName: String?,
                            creatorRecordName: String?,
                            scope: CKDatabase.Scope,
                            currentUserRecordName: String,
                            window: MessageFlushWindow,
                            now: Date = Date(),
                            calendar: Calendar = Calendar(identifier: .gregorian)) -> Bool {
        if let cutoff = window.cutoffDate(relativeTo: now, calendar: calendar) {
            guard let createdAt = creationDate, createdAt <= cutoff else {
                return false
            }
        }

        switch scope {
        case .private:
            return true
        case .shared, .public:
            return recipientRecordName == currentUserRecordName
                || creatorRecordName == currentUserRecordName
                || creatorRecordName == CKCurrentUserDefaultName
        @unknown default:
            return false
        }
    }

    /// Evaluates whether an ephemeral cross-platform `PhoneDelivery` record in the sender's private
    /// `PhoneDeliveries` zone matches the requested server-message flush window (F138).
    static func shouldFlushPhoneDelivery(creationDate: Date?,
                                         window: MessageFlushWindow,
                                         now: Date = Date(),
                                         calendar: Calendar = Calendar(identifier: .gregorian)) -> Bool {
        if let cutoff = window.cutoffDate(relativeTo: now, calendar: calendar) {
            guard let createdAt = creationDate, createdAt <= cutoff else {
                return false
            }
        }
        return true
    }

    /// Returns active owned cross-platform peers that should receive a bridged copy of a native
    /// CloudKit member flash in `groupID` (F045).
    static func bridgeTargetMemberships(for groupID: UUID,
                                        createdAtMS: Int64,
                                        in memberships: [PhoneMembership]) -> [PhoneMembership] {
        let cutoff = createdAtMS <= Int64.max - PeerDriveMedia.dayMS ? createdAtMS + PeerDriveMedia.dayMS : Int64.max
        return memberships.filter {
            $0.owned && $0.group == groupID && $0.state == .member && $0.generation <= cutoff
        }
    }

    /// Deterministic transfer UUID for owner-hub CloudKit -> PhoneMedia bridging so retries never
    /// collide across groups or records (F045, F161).
    static func deterministicBridgeTransferID(groupID: UUID, recordName: String) -> UUID {
        let seed = Data("Flashpaper/cloud-to-phone-bridge/v1\0\(groupID.uuidString.lowercased())\0\(recordName)".utf8)
        var digest = Array(SHA256.hash(data: seed).prefix(16))
        digest[6] = (digest[6] & 0x0F) | 0x50
        digest[8] = (digest[8] & 0x3F) | 0x80
        let tuple: uuid_t = (
            digest[0], digest[1], digest[2], digest[3],
            digest[4], digest[5], digest[6], digest[7],
            digest[8], digest[9], digest[10], digest[11],
            digest[12], digest[13], digest[14], digest[15]
        )
        return UUID(uuid: tuple)
    }
}

/// A push can arrive after an active foreground poll has already scanned its zone.
/// Share one task with background callers, coalescing those pushes into one more scan.
@MainActor
final class InboxRefreshCoordinator {
    private var active: Task<UIBackgroundFetchResult, Never>?
    private var needsRefresh = false

    func request(triggeredByPush: Bool, scan: @escaping @MainActor () async -> UIBackgroundFetchResult) -> Task<UIBackgroundFetchResult, Never> {
        if let active {
            if triggeredByPush { needsRefresh = true }
            return active
        }
        let task = Task {
            defer { active = nil }
            var result = UIBackgroundFetchResult.noData
            repeat {
                needsRefresh = false
                let next = await scan()
                if result != .newData { result = next }
            } while needsRefresh
            return result
        }
        active = task
        return task
    }

    func cancelAndReset() {
        needsRefresh = false
        active?.cancel()
        active = nil
    }
}

@MainActor
final class InboxLoadState {
    private var remoteRefreshes = 0
    var canPublishLocalSnapshot: Bool { remoteRefreshes == 0 }

    func beginRemoteRefresh() { remoteRefreshes += 1 }
    func endRemoteRefresh() { remoteRefreshes = max(0, remoteRefreshes - 1) }
}

@MainActor
final class CloudFlushCoordinator {
    private var running = false
    private var current: UUID?
    private var waiters: [(id: UUID, continuation: CheckedContinuation<Void, Never>)] = []

    func run<T>(_ work: @MainActor () async throws -> T) async rethrows -> T {
        let id = UUID()
        if running {
            await withCheckedContinuation { continuation in
                waiters.append((id, continuation))
            }
        } else {
            running = true
            current = id
        }
        defer { release(id) }
        return try await work()
    }

    private func release(_ id: UUID) {
        guard current == id else { return }
        if !waiters.isEmpty {
            let next = waiters.removeFirst()
            current = next.id
            next.continuation.resume()
        } else {
            running = false
            current = nil
        }
    }
}

extension CKContainer {
    private static let inboxRefresh = InboxRefreshCoordinator()
    nonisolated static let privateDBSubscriptionID = "flashpaper-private-db-changes"
    nonisolated static let sharedDBSubscriptionID = "flashpaper-shared-db-changes"
    private static let inboxLoadState = InboxLoadState()
    private static let cloudFlush = CloudFlushCoordinator()

    @MainActor
    static func cancelActiveCloudScansForAccountTransition() {
        cancelActiveGroupRefreshForAccountTransition()
        inboxRefresh.cancelAndReset()
        localInboxRefresh.cancelAndReset()
    }

    nonisolated static func subscriptionIsRequired(_ id: String, existing: Set<String>) -> Bool {
        !existing.contains(id)
    }

    /// Resolve fresh membership and keys for this capture while the movie is being finalized.
    /// `reached` holds the room tags of members that already have the flash.
    func resolveRecipients(for group: CKRecord, skipping reached: Set<Data> = []) async -> Result<MessageRecipients, Error> {
        do { return .success(try await CloudRetry.run { try await self.lookUpRecipients(for: group, skipping: reached).get() }) }
        catch { return .failure(error) }
    }

    private func lookUpRecipients(for group: CKRecord, skipping reached: Set<Data>) async -> Result<MessageRecipients, Error> {
        let start = ContinuousClock.now
        defer { AppLogger.cloudKit.info("Recipient lookup took \(String(describing: start.duration(to: .now)), privacy: .public)") }
        let groupName = (group[GroupKey.name] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Group"
        // A private group can have phone members without a CloudKit share.
        if group.recordType == "PhoneGroup" || (group.isOwnedByCurrentUser && group.share == nil) {
            return .success(MessageRecipients(group: group, groupName: groupName, scope: .private, expectedCount: 0, publicKeys: []))
        }
        guard let shareRecordID = group.share?.recordID else {
            AppLogger.cloudKit.error("Group has no share reference; cannot resolve recipients")
            return .failure(CloudKitSyncError.missingShareReference)
        }

        do {
            let currentUserID = try await resolveUserRecordID()
            let db = database(for: group)
            guard var share = try await db.record(for: shareRecordID) as? CKShare else {
                AppLogger.cloudKit.error("Fetched share record is not a CKShare")
                return .failure(CloudKitSyncError.missingShareReference)
            }

            if group.isOwnedByCurrentUser {
                share = (try? await updateShareMetadataIfNeeded(share, group: group)) ?? share
            }

            var participantRecordIDs = try MessageRoutingHelper.recipientRecordIDs(
                from: share.participants,
                currentUserParticipant: share.currentUserParticipant,
                currentUserRecordID: currentUserID
            )
            if group.isOwnedByCurrentUser, let id = UUID(uuidString: group.recordID.recordName) {
                await PeerPush.shared.rooms.cloudParticipantsChanged(id, userRecordNames: Set(participantRecordIDs.map(\.recordName)))
                if !reached.isEmpty {
                    participantRecordIDs = await MainActor.run { [participantRecordIDs] in
                        participantRecordIDs.filter { !PeerPush.shared.rooms.reachesCloudMember($0.recordName, group: id, among: reached) }
                    }
                }
            }

            // Never fall back to writing outgoing media into publicCloudDatabase; require a writable
            // group zone in the owner's personal iCloud storage (private/shared database).
            guard let targetScope = MessageRoutingHelper.targetDatabaseScope(
                isOwnedByCurrentUser: group.isOwnedByCurrentUser,
                participantPermission: share.currentUserParticipant?.permission,
                publicPermission: share.publicPermission
            ) else {
                AppLogger.cloudKit.notice("Blocked outgoing send to read-only CloudKit share")
                return .failure(CloudKitSyncError.readOnlyGroup)
            }

            let recipientNames = Set(participantRecordIDs.map(\.recordName))
            let zoneReceiptsWritable = share.participants
                .filter { $0.userIdentity.userRecordID.map({ recipientNames.contains($0.recordName) }) == true }
                .allSatisfy {
                    $0.role == .owner || $0.permission == .readWrite
                        || ($0.permission == .none && share.publicPermission == .readWrite)
                }
            let keys = try await fetchRecipientKeys(for: participantRecordIDs, currentUserID: currentUserID)
            return .success(MessageRecipients(group: group, groupName: groupName, scope: targetScope,
                                              expectedCount: participantRecordIDs.count, publicKeys: keys,
                                              zoneReceiptsWritable: zoneReceiptsWritable))
        } catch {
            return .failure(error)
        }
    }

    func prepareMessages(for lookup: Result<MessageRecipients, Error>, with media: MediaCapture) async -> SendPreparationResult {
        do {
            let recipients = try lookup.get()
            let group = recipients.group
            var targets = await PeerPush.shared.sendTargets(for: group)
            if targets.isEmpty, let id = UUID(uuidString: group.recordID.recordName) {
                // The first phone may have joined this iCloud group a moment ago.
                await PeerPush.shared.rooms.freshen(id)
                targets = await PeerPush.shared.sendTargets(for: group)
            }
            guard recipients.expectedCount > 0 || !targets.isEmpty else {
                return .noOtherParticipants(groupName: recipients.groupName)
            }
            return try await Self.preparingRecords({
                try await self.buildEncryptedMessages(for: recipients, with: media)
            }, then: { records in
                guard recipients.expectedCount == 0 || !records.isEmpty else {
                    return .missingRecipientKeys(groupName: recipients.groupName, expectedCount: recipients.expectedCount)
                }
                let payload = targets.isEmpty ? nil : try await PhonePayload.read(media, targets: targets, sender: self.currentSenderDisplayName())
                return .ready(OutgoingMessageBatch(records: records, databaseScope: recipients.scope, groupName: recipients.groupName, phonePayload: payload))
            }, cleanUp: cleanUpAssetFiles)
        } catch {
            if let syncError = error as? CloudKitSyncError, syncError == .identityActiveOnAnotherDevice {
                await MainActor.run {
                    Current.identityConflictSubject.send(true)
                    Current.identityConflictPromptRequested.send()
                }
            }
            AppLogger.cloudKit.error("Failed preparing messages for group: \(error.localizedDescription, privacy: .public)")
            return .failed(error.localizedDescription)
        }
    }

    /// Sealed upload assets live in the encrypted outbox. A step that fails after they were built
    /// removes them, so a failed preparation never leaves ciphertext behind.
    nonisolated static func preparingRecords<T>(_ build: () async throws -> [CKRecord],
                                                then finish: ([CKRecord]) async throws -> T,
                                                cleanUp: ([CKRecord]) -> Void) async throws -> T {
        let records = try await build()
        do {
            return try await finish(records)
        } catch {
            cleanUp(records)
            throw error
        }
    }

    /// Uploads independent records in chunks below CloudKit's per-request limit. A failed chunk is
    /// recorded and the remaining chunks are still attempted. Brief network and server failures are retried.
    nonisolated static func uploadInChunks(_ records: [CKRecord], chunkSize: Int = 50,
                                           pause: @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
                                           modify: ([CKRecord]) async throws -> [CKRecord.ID: Result<CKRecord, Error>])
        async -> (savedCount: Int, firstError: Error?) {
        var savedCount = 0
        var firstError: Error?
        for chunk in records.chunked(into: chunkSize) {
            var pending = chunk
            var attempt = 0
            while !pending.isEmpty {
                var failures = [CKRecord.ID: Error]()
                do {
                    for (recordID, saveResult) in try await modify(pending) {
                        switch saveResult {
                        case .success:
                            savedCount += 1
                        case let .failure(error) where attempt > 0 && (error as? CKError)?.code == .serverRecordChanged:
                            // Record names are random, so only an earlier attempt whose reply was lost can have saved it.
                            savedCount += 1
                        case let .failure(error):
                            failures[recordID] = error
                        }
                    }
                } catch {
                    for record in pending { failures[record.recordID] = error }
                }
                let delay = failures.values.lazy.compactMap { CloudRetry.delay(for: $0, attempt: attempt) }.max()
                let retryable = failures.filter {
                    CloudRetry.isTransient($0.value) || (delay != nil && ($0.value as? CKError)?.code == .batchRequestFailed)
                }
                for (recordID, error) in failures where delay == nil || retryable[recordID] == nil {
                    AppLogger.cloudKit.error("Failed saving message \(recordID.recordName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                    if firstError == nil { firstError = error }
                }
                guard let delay, !retryable.isEmpty else { break }
                pending = pending.filter { retryable[$0.recordID] != nil }
                attempt += 1
                do { try await pause(delay) } catch {
                    if firstError == nil { firstError = error }
                    break
                }
            }
        }
        return (savedCount, firstError)
    }

    typealias ModifyRecords = ([CKRecord]) async throws -> [CKRecord.ID: Result<CKRecord, Error>]

    @discardableResult
    func sendMessages(_ batch: OutgoingMessageBatch, modifyRecords: ModifyRecords? = nil) async -> SendUploadResult {
        // A member can leave or get a new title between capture and upload. Send to everyone who is still there.
        let phonePayload: PhonePayload? = await MainActor.run {
            guard let payload = batch.phonePayload else { return nil }
            let members = PeerPush.shared.mediaRows()
            let current = payload.targets.compactMap { target in
                members.first {
                    $0.state == .member && $0.group == target.group && $0.peer == target.peer && $0.owned == target.owned
                }
            }
            return current.isEmpty ? payload
                : PhonePayload(bytes: payload.bytes, type: payload.type, targets: current, sender: payload.sender,
                               toEveryone: payload.toEveryone)
        }
        let phoneCount = phonePayload?.targets.count ?? 0
        let expectedCount = batch.records.count + phoneCount
        var deliveredCount = 0
        var savedCloudCount = 0
        var firstError: Error?
        defer {
            Current.outboxRecordsSubject.send(nil)
            cleanUpAssetFiles(for: batch.records)
        }

        if let payload = phonePayload {
            do {
                try await PhoneMedia.shared.enqueue(payload)
                deliveredCount += phoneCount
            } catch {
                firstError = error
                AppLogger.cloudKit.error("Failed queueing paired media: \(error.localizedDescription, privacy: .public)")
            }
        }
        guard !batch.records.isEmpty else {
            return .outcome(deliveredCount: deliveredCount, expectedCount: expectedCount,
                            groupName: batch.groupName, error: firstError)
        }
        guard batch.databaseScope == .private || batch.databaseScope == .shared else {
            return .outcome(deliveredCount: deliveredCount, expectedCount: expectedCount,
                            groupName: batch.groupName, error: CloudKitSyncError.readOnlyGroup)
        }

        let start = ContinuousClock.now
        defer { AppLogger.cloudKit.info("Upload of \(batch.records.count) encrypted messages took \(String(describing: start.duration(to: .now)), privacy: .public)") }
        let targetDatabase = database(with: batch.databaseScope)
        let upload = await Self.uploadInChunks(batch.records) { chunk in
            if let modifyRecords { return try await modifyRecords(chunk) }
            return try await targetDatabase.modifyRecords(
                saving: chunk,
                deleting: [],
                savePolicy: .ifServerRecordUnchanged,
                atomically: true
            ).saveResults
        }
        savedCloudCount = upload.savedCount
        deliveredCount += upload.savedCount
        if firstError == nil { firstError = upload.firstError }

        if savedCloudCount == batch.records.count {
            let subscriptionFlag = AccountScope.key(
                Constant.databaseSubscriptionsCached,
                account: AccountScope.current()?.recordName
            )
            if !UserDefaults.standard.bool(forKey: subscriptionFlag) {
                Task(priority: .utility) { await self.subscribeToInbox() }
            }
        }
        return .outcome(deliveredCount: deliveredCount, expectedCount: expectedCount,
                        groupName: batch.groupName, error: firstError)
    }

    /// Bridges a verified non-owner cross-platform (`FPD1`) flash to native CloudKit participants
    /// in an owned mixed-platform group without echoing back to `PhoneMedia` (F045).
    func bridgePeerMediaToCloud(
        groupID: UUID,
        plaintext: Data,
        type: UInt8,
        expectedAccount: String,
        skipping reached: Set<Data> = []
    ) async throws {
        guard (1...4).contains(type), (1...PeerDriveMedia.maximum).contains(plaintext.count) else {
            throw PushError.invalid
        }
        let (_, accountScope) = try await verifiedLiveAccountScope()
        guard accountScope.recordName == expectedAccount else {
            throw CloudKitSyncError.remoteIdentityChanged
        }
        let ownedGroup = await MainActor.run {
            Current.cloudKitGroupsSubject.value?.first {
                $0.recordType == .group && $0.isOwnedByCurrentUser && UUID(uuidString: $0.recordID.recordName) == groupID
            }
        }
        // Only groups with a CloudKit share can have native iCloud participants.
        guard let group = ownedGroup, group.share != nil else { return }

        let recipients = try await resolveRecipients(for: group, skipping: reached).get()
        guard recipients.expectedCount > 0 else { return }
        guard recipients.encryptionKeys != nil else {
            throw PeerDriveError.deliveryFailed
        }

        let ext = PeerDriveMedia.extensions[Int(type)]
        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("bridge-\(UUID().uuidString)")
            .appendingPathExtension(ext)
        defer { try? FileManager.default.removeItem(at: tempURL) }
        try plaintext.write(to: tempURL, options: .atomic)

        let capture: MediaCapture = (type == 3 || type == 4) ? .movie(tempURL) : .photo(tempURL)
        let records = try await buildEncryptedMessages(for: recipients, with: capture)
        guard !records.isEmpty else {
            throw PeerDriveError.deliveryFailed
        }
        // phonePayload: nil guarantees native CloudKit delivery ONLY (zero PhoneMedia echo loop).
        let outcome = await sendMessages(OutgoingMessageBatch(
            records: records,
            databaseScope: recipients.scope,
            groupName: recipients.groupName,
            phonePayload: nil
        ))
        guard case .sent = outcome else {
            throw PeerDriveError.deliveryFailed
        }
    }

    @discardableResult
    func fetchUnreadMessages(silent: Bool = false, triggeredByPush: Bool = false) async -> UIBackgroundFetchResult {
        let showFetching = !silent || triggeredByPush
        if showFetching {
            Self.inboxLoadState.beginRemoteRefresh()
            Current.isFetchingRemoteInboxSubject.send(true)
            if case .idle = Current.inboxURLsSubject.value {
                Current.inboxURLsSubject.send(.fetching)
            }
        }
        let result = await Self.inboxRefresh.request(triggeredByPush: triggeredByPush) {
            await self.syncInbox()
        }.value
        if showFetching {
            Self.inboxLoadState.endRemoteRefresh()
            Current.isFetchingRemoteInboxSubject.send(!Self.inboxLoadState.canPublishLocalSnapshot)
        }
        await loadInbox().value
        return result
    }

    nonisolated private struct InboxScan: Sendable {
        var messages = [CKRecord]()
        var videoHeaders = [CKRecord]()
        /// Every record name the scan saw. Meaningful only when `isComplete` is true.
        var recordNames = Set<String>()
        var isComplete = true
    }

    nonisolated private struct PartitionedInboxScan: Sendable {
        let scope: CKDatabase.Scope
        let partition: InboxSourcePartition
        let scan: InboxScan
    }

    nonisolated static func messageContextAAD(groupRecordName: String?, recipientRecordName: String) -> Data {
        Data("Flashpaper/message/v2\0\(groupRecordName ?? "")\0\(recipientRecordName)".utf8)
    }

    @concurrent
    private func decryptedNotificationTitle(for fileURL: URL) async -> String {
        if fileURL.pathExtension.lowercased() == "mov" {
            let asset = AVURLAsset(url: fileURL)
            if let metadataItems = try? await asset.load(.metadata) {
                let playback = await metadataItems.loadPlaybackMetadata(movieURL: fileURL)
                if let author = ProfileName.sender(playback.author) {
                    return L10n.videoFrom(author)
                }
            }
            return "New Video"
        }
        if let data = try? Data(contentsOf: fileURL, options: .mappedIfSafe),
           let author = ProfileName.sender(data.playbackMetadata?.author) {
            return L10n.photoFrom(author)
        }
        return "New Photo"
    }

    @concurrent
    private func loadAuthorizedGroupMembers(currentUserID: CKRecord.ID,
                                            forceRefreshGroups: Bool = false) async -> (
        byGroup: [ScopedCloudKitRecordID: Set<String>],
        allMembers: Set<String>,
        ownedActiveMembers: [CKRecord.ID: Set<String>],
        groups: [CKRecord],
        refreshedGroups: Bool
    ) {
        var byGroup = [ScopedCloudKitRecordID: Set<String>]()
        var allMembers = Set<String>()
        var ownedActiveMembers = [CKRecord.ID: Set<String>]()
        var groups = await MainActor.run { Current.cloudKitGroupsSubject.value }
        var refreshedGroups = false
        if forceRefreshGroups || groups == nil || groups?.isEmpty == true {
            await fetchAllGroups(afterChange: true)
            groups = await MainActor.run { Current.cloudKitGroupsSubject.value }
            refreshedGroups = true
        }
        let resolvedGroups = groups ?? []
        for group in resolvedGroups where group.recordType == .group {
            var members = Set<String>()
            // For joined groups in sharedCloudDatabase, the zone owner is always the group owner.
            if !group.isOwnedByCurrentUser {
                let ownerName = group.recordID.zoneID.ownerName
                if !ownerName.isEmpty && ownerName != CKCurrentUserDefaultName && ownerName != currentUserID.recordName {
                    members.insert(ownerName)
                    allMembers.insert(ownerName)
                }
            }
            if let shareID = group.share?.recordID {
                if let share = try? await database(for: group).record(for: shareID) as? CKShare {
                    for participant in share.participants {
                        guard participant.role == .owner || participant.acceptanceStatus == .accepted,
                              let userID = participant.userIdentity.userRecordID,
                              userID.recordName != currentUserID.recordName,
                              userID.recordName != CKCurrentUserDefaultName else { continue }
                        members.insert(userID.recordName)
                        allMembers.insert(userID.recordName)
                    }
                    if group.isOwnedByCurrentUser {
                        ownedActiveMembers[group.recordID] = members
                    }
                }
            } else if group.isOwnedByCurrentUser {
                ownedActiveMembers[group.recordID] = []
            }
            if !members.isEmpty {
                byGroup[ScopedCloudKitRecordID(record: group)] = members
            }
        }
        return (byGroup, allMembers, ownedActiveMembers, resolvedGroups, refreshedGroups)
    }

    nonisolated private struct AuthoritativeSender: Sendable {
        let currentSigning: Curve25519.Signing.PublicKey
        let previousSigning: Curve25519.Signing.PublicKey?
        let cryptoVersion: Int

        var validSigners: [Curve25519.Signing.PublicKey] {
            if let previousSigning { return [currentSigning, previousSigning] }
            return [currentSigning]
        }
    }

    @concurrent
    private func fetchAuthoritativeSenders(for senderRecordNames: Set<String>,
                                           currentUserID: CKRecord.ID? = nil) async -> [String: AuthoritativeSender] {
        guard !senderRecordNames.isEmpty else { return [:] }
        let ids = senderRecordNames.map { CKRecord.ID(recordName: $0) }
        guard let records = try? await fetchRecipientKeys(for: ids, currentUserID: currentUserID) else { return [:] }
        var senders = [String: AuthoritativeSender]()
        for record in records {
            guard let creator = record[CryptoKey.creator] as? CKRecord.Reference,
                  let data = record[CryptoKey.signing] as? Data,
                  let key = try? Curve25519.Signing.PublicKey(rawRepresentation: data) else { continue }
            let previous = (record[CryptoKey.previousSigning] as? Data).flatMap {
                try? Curve25519.Signing.PublicKey(rawRepresentation: $0)
            }
            let version = (record[CryptoKey.cryptoVersion] as? NSNumber)?.intValue ?? 1
            senders[creator.recordID.recordName] = AuthoritativeSender(
                currentSigning: key,
                previousSigning: previous,
                cryptoVersion: version
            )
        }
        return senders
    }

    @concurrent
    private func receiveVideo(_ record: CKRecord, for recipient: String,
                              sender: AuthoritativeSender,
                              processed: Set<String>) async throws -> (receipt: CKRecord, processedID: String, notification: String?, outputURL: URL?) {
        let envelope = try VideoEnvelope(record, expectedSigners: sender.validSigners)
        let id = envelope.processedID(for: recipient)
        let saved = processed.contains(id)
        let keys = await localDecryptionKeys()
        guard !keys.isEmpty else { throw CloudKitSyncError.missingEncryptionKey }
        guard recipient == AccountScope.current()?.recordName else { throw CloudKitSyncError.remoteIdentityChanged }
        let destination = URL.inboxSaveURL(
            in: URL.inboxURL(account: recipient),
            deduplicationID: "video/\(record.recordID.zoneID.ownerName)/\(record.recordID.zoneID.zoneName)/\(record.recordID.recordName)",
            pathExtension: FileExtension.mov.rawValue,
            date: record.creationDate ?? Date()
        )
        let (receipt, outputURL) = try envelope.receive(
            for: recipient,
            using: keys,
            processed: processed,
            destination: destination
        )
        let title: String? = if saved {
            nil
        } else if let outputURL {
            await decryptedNotificationTitle(for: outputURL)
        } else {
            "New Video"
        }
        return (receipt, id, title, outputURL)
    }

    /// Legacy messages can contain an entire movie. Keep file reads, signature
    /// verification, decryption and the atomic inbox write off the UI thread.
    @concurrent
    private func receiveMessage(_ message: CKRecord,
                                recipientRecordName: String,
                                sender: AuthoritativeSender) async -> (title: String, outputURL: URL)? {
        guard let ciphertextAsset = message[MessageKey.ciphertext] as? CKAsset,
              let ciphertextURL = ciphertextAsset.fileURL,
              // Legacy ChaChaPoly combined boxes add exactly 28 bytes to the plaintext movie.
              let ciphertextData = try? Self.readAssetData(at: ciphertextURL, maximumBytes: VideoEnvelope.maximumMovieBytes + 28),

              let signatureAsset = message[MessageKey.signature] as? CKAsset,
              let signatureURL = signatureAsset.fileURL,
              let signatureData = try? Self.readAssetData(at: signatureURL, maximumBytes: 1024),

              let ephemeralPublicKeyAsset = message[MessageKey.media] as? CKAsset,
              let ephemeralPublicKeyURL = ephemeralPublicKeyAsset.fileURL,
              let ephemeralPublicKeyData = try? Self.readAssetData(at: ephemeralPublicKeyURL, maximumBytes: 1024),

              let senderSigningKeyData = message[MessageKey.senderSigningKey] as? Data,
              let matchedSigner = sender.validSigners.first(where: { $0.rawRepresentation == senderSigningKeyData }) else {
            AppLogger.cloudKit.error("Rejected message with malformed payload or unverified sender signing key")
            return nil
        }

        let sealedMessage = SealedMessage(
            ephemeralPublicKeyData: ephemeralPublicKeyData,
            ciphertextData: ciphertextData,
            signatureData: signatureData
        )
        let aad = Self.messageContextAAD(
            groupRecordName: message.parent?.recordID.recordName,
            recipientRecordName: recipientRecordName
        )
        // Only an older sender or its advertised grace key can select the unbound wire format.
        let isPreviousKey = sender.previousSigning?.rawRepresentation == matchedSigner.rawRepresentation
        let allowLegacyUnbound = MessageCryptoPolicy.allowsLegacyUnbound(
            senderCryptoVersion: sender.cryptoVersion,
            usedPreviousSigning: isPreviousKey
        )

        guard let output = await decrypt(
            sealed: sealedMessage,
            publicKey: matchedSigner,
            creationDate: message.creationDate ?? Date(),
            authenticating: aad,
            allowLegacyUnboundFallback: allowLegacyUnbound,
            deduplicationID: "\(message.recordID.zoneID.ownerName)/\(message.recordID.zoneID.zoneName)/\(message.recordID.recordName)"
        ) else { return nil }
        if output.pathExtension == "mov" {
            MovieSender.attach(message.creatorUserRecordID?.recordName, to: output)
        }
        return (await decryptedNotificationTitle(for: output), output)
    }

    private func syncInbox() async -> UIBackgroundFetchResult {
        do {
            let (currentUserID, accountScope) = try await verifiedLiveAccountScope()
            let myRecordName = currentUserID.recordName

            let processedStore = ProcessedMessageStore(account: myRecordName)
            let processed = processedStore.recordNames()
            async let owned = inboxMessages(
                in: privateCloudDatabase, zoneID: sharedZoneID,
                for: myRecordName, account: accountScope, processed: processed
            )
            async let joined = sharedInboxMessages(for: myRecordName, account: accountScope, processed: processed)
            async let legacy = legacyInboxScan(for: currentUserID)

            let ownedScan = await owned
            let joinedScans = await joined
            let legacyScan = await legacy

            // Verify account scope AND live iCloud identity BEFORE pruning ProcessedMessageStore or mutating local state.
            guard AccountScope.current() == accountScope,
                  (try? await userRecordID()) == currentUserID else { return .noData }

            let partitionedSources: [PartitionedInboxScan] =
                [PartitionedInboxScan(scope: .private, partition: .privateZone, scan: ownedScan)]
                + joinedScans
                + [PartitionedInboxScan(scope: .public, partition: .publicDatabase, scan: legacyScan)]

            // Prune each completed source/zone partition independently so one failing zone never blocks others.
            for source in partitionedSources where source.scan.isComplete {
                processedStore.retainOnly(
                    presentRecordNames: source.scan.recordNames,
                    in: source.partition,
                    recipient: myRecordName
                )
            }
            if partitionedSources.allSatisfy(\.scan.isComplete) {
                let allPresent = partitionedSources.reduce(into: Set<String>()) { $0.formUnion($1.scan.recordNames) }
                processedStore.retainOnly(presentRecordNames: allPresent, in: .legacy, recipient: myRecordName)
            }

            var authorized = await loadAuthorizedGroupMembers(currentUserID: currentUserID)
            guard AccountScope.current() == accountScope else { return .noData }

            func buildGroupMaps(from groups: [CKRecord]) -> (byID: [ScopedCloudKitRecordID: CKRecord], names: [ScopedCloudKitRecordID: String]) {
                var byID = [ScopedCloudKitRecordID: CKRecord]()
                var names = [ScopedCloudKitRecordID: String]()
                for group in groups {
                    let id = ScopedCloudKitRecordID(record: group)
                    byID[id] = group
                    if let name = group[GroupKey.name] as? String, !name.isEmpty {
                        names[id] = name
                    }
                }
                return (byID, names)
            }

            var groupMaps = buildGroupMaps(from: authorized.groups)

            // Plan VideoEnvelopes using owner's active share participants and bounded retention TTL for private zone.
            let syncNow = Date()
            var idsToDeleteByScope: [CKDatabase.Scope: [CKRecord.ID]] = [:]
            var messageCandidates: [(record: CKRecord, scope: CKDatabase.Scope, partition: InboxSourcePartition)] = []
            var videoRetryCandidates: [(record: CKRecord, scope: CKDatabase.Scope, partition: InboxSourcePartition)] = []
            var videoDownloadHeaders: [(header: CKRecord, scope: CKDatabase.Scope, partition: InboxSourcePartition)] = []
            var seenMessages = Set<ScopedCloudKitRecordID>()
            var seenVideos = Set<ScopedCloudKitRecordID>()

            for source in partitionedSources {
                for record in source.scan.messages where seenMessages.insert(ScopedCloudKitRecordID(scope: source.scope, recordID: record.recordID)).inserted {
                    messageCandidates.append((record, source.scope, source.partition))
                }
                guard !source.scan.videoHeaders.isEmpty else { continue }
                let plan = VideoEnvelope.plan(
                    headers: source.scan.videoHeaders,
                    recipient: myRecordName,
                    processed: processed,
                    activeMembersByGroup: source.scope == .private ? authorized.ownedActiveMembers : nil,
                    now: source.scope == .private ? syncNow : nil
                )
                idsToDeleteByScope[source.scope, default: []].append(contentsOf: plan.completed)
                for retry in plan.receiptRetries where seenVideos.insert(ScopedCloudKitRecordID(scope: source.scope, recordID: retry.recordID)).inserted {
                    videoRetryCandidates.append((retry, source.scope, source.partition))
                }
                for header in plan.downloadHeaders where seenVideos.insert(ScopedCloudKitRecordID(scope: source.scope, recordID: header.recordID)).inserted {
                    videoDownloadHeaders.append((header, source.scope, source.partition))
                }
            }

            func isAuthorized(_ record: CKRecord, scope: CKDatabase.Scope) -> Bool {
                guard let senderName = record.creatorUserRecordID?.recordName else { return false }
                if scope == .public {
                    return authorized.allMembers.contains(senderName)
                }
                let parentID = ScopedCloudKitRecordID(scope: scope, recordID: record.parent?.recordID ?? record.recordID)
                guard let group = groupMaps.byID[parentID],
                      MessageCryptoPolicy.hasValidParent(record, group: group, scope: scope),
                      let members = authorized.byGroup[parentID] else { return false }
                return members.contains(senderName)
            }

            // If any incoming record came from an unrecognized group or sender while we used a cached
            // group list, refresh group access once before rejecting it.
            let allIncoming = messageCandidates.map { ($0.record, $0.scope) }
                + videoRetryCandidates.map { ($0.record, $0.scope) }
                + videoDownloadHeaders.map { ($0.header, $0.scope) }
            if !authorized.refreshedGroups,
               allIncoming.contains(where: { !isAuthorized($0.0, scope: $0.1) }) {
                authorized = await loadAuthorizedGroupMembers(currentUserID: currentUserID, forceRefreshGroups: true)
                guard AccountScope.current() == accountScope else { return .noData }
                groupMaps = buildGroupMaps(from: authorized.groups)
            }

            let candidateSenders = Set(allIncoming.compactMap { $0.0.creatorUserRecordID?.recordName })
            let verifiedSenders = await fetchAuthoritativeSenders(for: candidateSenders, currentUserID: currentUserID)

            // Verify VideoEnvelope headers (group membership, authoritative signing key, and local key unwrap)
            // BEFORE downloading up to 64 MiB of ciphertext CKAssets.
            var downloadedVideos = [(record: CKRecord, scope: CKDatabase.Scope, partition: InboxSourcePartition)]()
            if !videoDownloadHeaders.isEmpty {
                let localKeys = await localDecryptionKeys()
                var eligibleIDsByScope = [CKDatabase.Scope: [CKRecord.ID]]()
                var partitionByScopedID = [ScopedCloudKitRecordID: InboxSourcePartition]()
                for (header, scope, partition) in videoDownloadHeaders {
                    guard let senderName = header.creatorUserRecordID?.recordName,
                          let verifiedSender = verifiedSenders[senderName],
                          isAuthorized(header, scope: scope) else {
                        AppLogger.cloudKit.error("Skipping VideoEnvelope download: unauthorized group or unverified sender")
                        continue
                    }
                    guard let envelope = try? VideoEnvelope(header, expectedSigners: verifiedSender.validSigners),
                          envelope.canUnwrap(for: myRecordName, using: localKeys) else {
                        AppLogger.cloudKit.error("Skipping VideoEnvelope download: manifest signature or recipient key packet failed pre-download verification")
                        continue
                    }
                    eligibleIDsByScope[scope, default: []].append(header.recordID)
                    partitionByScopedID[ScopedCloudKitRecordID(scope: scope, recordID: header.recordID)] = partition
                }
                for (scope, recordIDs) in eligibleIDsByScope where !recordIDs.isEmpty {
                    let fetched = (try? await fetchRecordsIfPresent(for: recordIDs, in: database(with: scope))) ?? [:]
                    for record in fetched.values where record.recordType == .videoEnvelope {
                        let scopedID = ScopedCloudKitRecordID(scope: scope, recordID: record.recordID)
                        let partition = partitionByScopedID[scopedID] ?? .legacy
                        downloadedVideos.append((record, scope, partition))
                    }
                }
            }

            let candidates = videoRetryCandidates + downloadedVideos + messageCandidates
            var receipts: [CKDatabase.Scope: [CKRecord]] = [:]
            var newlyProcessedByPartition = [InboxSourcePartition: [String]]()
            var deliveredTaps = [DeliveredTapNotification]()

            func bridgeNativeCloudMediaToPhonesIfNeeded(
                record: CKRecord,
                scope: CKDatabase.Scope,
                senderName: String,
                outputURL: URL?
            ) async -> Bool {
                guard scope == .private,
                      senderName != myRecordName,
                      senderName != CKCurrentUserDefaultName,
                      let groupIDString = record.parent?.recordID.recordName,
                      let groupUUID = UUID(uuidString: groupIDString) else {
                    return true
                }
                let createdAtMS = Int64((record.creationDate ?? Date()).timeIntervalSince1970 * 1000)
                await PeerPush.shared.rooms.freshen(groupUUID, unlessReadWithin: .seconds(5))
                let phoneTargets = await MainActor.run {
                    let rooms = PeerPush.shared.rooms
                    let isDirectSender = rooms.reachesCloudMember(senderName, group: groupUUID)
                    return MessageRoutingHelper.bridgeTargetMemberships(
                        for: groupUUID,
                        createdAtMS: createdAtMS,
                        in: PeerPush.shared.memberships()
                    ).filter { !isDirectSender || !rooms.reaches($0.peer, group: groupUUID) }
                }
                guard !phoneTargets.isEmpty else { return true }
                guard let outputURL else { return false }
                do {
                    let bytes = try Self.readAssetData(at: outputURL, maximumBytes: PeerDriveMedia.maximum)
                    let ext = outputURL.pathExtension.lowercased()
                    let mediaType: UInt8 = switch ext {
                    case "mov": 4
                    case "mp4": 3
                    case "heic": 2
                    default: 1
                    }
                    let extractedName = await PhonePayload.originalSender(file: outputURL, bytes: bytes, type: mediaType)?.name
                    let senderDisplay: String
                    if let extractedName, !extractedName.isEmpty {
                        senderDisplay = extractedName
                    } else {
                        let aliases = await userAliases(for: [CKRecord.ID(recordName: senderName)])
                        senderDisplay = ProfileName.sender(aliases[CKRecord.ID(recordName: senderName)]?[UserAliasKey.name] as? String) ?? ""
                    }
                    let transferID = MessageRoutingHelper.deterministicBridgeTransferID(
                        groupID: groupUUID,
                        recordName: record.recordID.recordName
                    )
                    try await PhoneMedia.shared.enqueue(
                        PhonePayload(bytes: bytes, type: mediaType, targets: phoneTargets, sender: senderDisplay),
                        id: transferID,
                        expectedAccount: accountScope.recordName,
                        allowActiveSubset: true
                    )
                    return true
                } catch {
                    AppLogger.cloudKit.error("Bridging native group media to cross-platform peers deferred: \(error.localizedDescription, privacy: .private)")
                    return false
                }
            }

            for (message, scope, partition) in candidates {
                guard let senderName = message.creatorUserRecordID?.recordName,
                      let verifiedSender = verifiedSenders[senderName] else {
                    AppLogger.cloudKit.error("Ignoring incoming record with unverified sender signing key")
                    continue
                }
                let deliveryGroupID = ScopedCloudKitRecordID(
                    scope: scope,
                    recordID: message.parent?.recordID ?? message.recordID
                )
                guard isAuthorized(message, scope: scope) else {
                    AppLogger.cloudKit.error("Ignoring incoming record from non-member sender or unverified group parent")
                    continue
                }

                if message.recordType == .videoEnvelope {
                    do {
                        let delivery = try await receiveVideo(message, for: myRecordName,
                                                              sender: verifiedSender, processed: processed)
                        if let title = delivery.notification {
                            let groupID = message.parent?.recordID.recordName
                            let tapID = delivery.outputURL?.lastPathComponent ?? delivery.processedID
                            deliveredTaps.append(
                                DeliveredTapNotification(
                                    tapID: tapID,
                                    title: title,
                                    groupID: groupID,
                                    groupName: groupID == nil ? nil : groupMaps.names[deliveryGroupID]
                                )
                            )
                            // Bridge to cross-platform peers in owned mixed groups BEFORE marking processed/uploading receipt (F045).
                            let bridged = await bridgeNativeCloudMediaToPhonesIfNeeded(
                                record: message,
                                scope: scope,
                                senderName: senderName,
                                outputURL: delivery.outputURL
                            )
                            guard bridged else { continue }
                            processedStore.markProcessed([delivery.processedID], in: partition)
                        }
                        receipts[scope, default: []].append(delivery.receipt)
                    } catch {
                        AppLogger.cloudKit.error("Video delivery failed, keeping it pending: \(error.localizedDescription, privacy: .private)")
                    }
                    continue
                }

                guard message.recordType == .message else { continue }
                let recordName = message.recordID.recordName
                if processed.contains(recordName) {
                    idsToDeleteByScope[scope, default: []].append(message.recordID)
                    continue
                }

                if let received = await receiveMessage(message, recipientRecordName: myRecordName, sender: verifiedSender) {
                    let groupID = message.parent?.recordID.recordName
                    deliveredTaps.append(
                        DeliveredTapNotification(
                            tapID: received.outputURL.lastPathComponent,
                            title: received.title,
                            groupID: groupID,
                            groupName: groupID == nil ? nil : groupMaps.names[deliveryGroupID]
                        )
                    )
                    // Bridge to cross-platform peers in owned mixed groups BEFORE marking processed/deleting Message (F045).
                    let bridged = await bridgeNativeCloudMediaToPhonesIfNeeded(
                        record: message,
                        scope: scope,
                        senderName: senderName,
                        outputURL: received.outputURL
                    )
                    guard bridged else { continue }
                    idsToDeleteByScope[scope, default: []].append(message.recordID)
                    newlyProcessedByPartition[partition, default: []].append(recordName)
                }
            }

            guard AccountScope.current() == accountScope else { return .noData }
            for (partition, names) in newlyProcessedByPartition {
                processedStore.markProcessed(names, in: partition)
            }

            // Make newly decrypted taps available to an open viewer and reconcile badges/notifications
            // BEFORE server ack/delete round trips and before iOS can suspend the background wakeup.
            if !deliveredTaps.isEmpty {
                await loadInbox().value
                let unreadURLs: [URL] = if case let .completedFetching(urls) = Current.inboxURLsSubject.value {
                    urls ?? []
                } else {
                    await Self.readInbox(account: myRecordName) ?? []
                }
                let unreadTaps = MessageRoutingHelper.unreadTaps(deliveredTaps, unreadURLs: unreadURLs)
                if UIApplication.shared.applicationState == .background {
                    await InboxNotificationReconciler.shared.postDeliveredTaps(
                        unreadTaps,
                        totalUnreadInboxCount: unreadURLs.count
                    )
                    if unreadTaps.isEmpty {
                        await InboxNotificationReconciler.shared.reconcile(unreadURLs: unreadURLs)
                    }
                } else {
                    if !unreadTaps.isEmpty { Haptics.play(.tap) }
                    await InboxNotificationReconciler.shared.reconcile(unreadURLs: unreadURLs)
                }
            }

            // Receipts and completed-envelope deletions are retried from the next zone scan.
            // Never delete on local success alone, even if we believe we were the last reader.
            for (scope, records) in receipts {
                for chunk in records.chunked(into: 50) {
                    do {
                        let result = try await database(with: scope).modifyRecords(
                            saving: chunk, deleting: [], savePolicy: .ifServerRecordUnchanged, atomically: false
                        )
                        for case let .failure(error) in result.saveResults.values {
                            AppLogger.cloudKit.notice("Video receipt pending: \(error.localizedDescription, privacy: .public)")
                        }
                    } catch {
                        AppLogger.cloudKit.notice("Unable to save video receipts: \(error.localizedDescription, privacy: .public)")
                    }
                }
            }
            for (scope, recordIDs) in idsToDeleteByScope {
                for chunk in recordIDs.chunked(into: 50) {
                    do {
                        let result = try await database(with: scope).modifyRecords(saving: [], deleting: chunk, atomically: false)
                        processedStore.applyCleanup(result.deleteResults, recipient: myRecordName)
                    } catch {
                        AppLogger.cloudKit.notice("Unable to delete delivered messages: \(error.localizedDescription, privacy: .public)")
                    }
                }
            }

            return deliveredTaps.isEmpty ? .noData : .newData
        } catch {
            AppLogger.cloudKit.error("Failed fetching unread messages: \(error.localizedDescription, privacy: .public)")
            return .failed
        }
    }

    @concurrent
    private func inboxMessages(in database: CKDatabase, zoneID: CKRecordZone.ID,
                               for recipient: String, account: AccountScope, processed: Set<String>) async -> InboxScan {
        do {
            let zone = try await scanZone(
                zoneID: zoneID, in: database, recordType: .message, including: [.videoEnvelope, .videoReceipt],
                desiredKeys: MessageRoutingHelper.routingKeys + VideoEnvelope.routingKeys,
                account: account
            )
            let headers = zone.records
            let videoHeaders = headers.filter { $0.recordType == .videoEnvelope || $0.recordType == .videoReceipt }
            let legacy = headers.filter { $0.recordType == .message }
            let messages = try await MessageRoutingHelper.inboxMessages(from: legacy, for: recipient, processed: processed) { ids in
                try await self.fetchRecordsIfPresent(for: ids, in: database)
            }
            return InboxScan(
                messages: messages,
                videoHeaders: videoHeaders,
                recordNames: Set(headers.map(\.recordID.recordName)),
                isComplete: zone.isComplete
            )
        } catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
            return InboxScan()
        } catch {
            AppLogger.cloudKit.error("Failed fetching inbox zone: \(error.localizedDescription, privacy: .public)")
            return InboxScan(isComplete: false)
        }
    }

    private func sharedInboxMessages(for recipient: String, account: AccountScope, processed: Set<String>) async -> [PartitionedInboxScan] {
        do {
            let zones = try await sharedCloudDatabase.allRecordZones()
                .filter { $0.zoneID.zoneName == sharedZoneID.zoneName }
            var results = [PartitionedInboxScan]()
            results.reserveCapacity(zones.count)
            for zone in zones {
                let scan = await inboxMessages(
                    in: sharedCloudDatabase, zoneID: zone.zoneID,
                    for: recipient, account: account, processed: processed
                )
                let partition = InboxSourcePartition.sharedZone(
                    ownerName: zone.zoneID.ownerName, zoneName: zone.zoneID.zoneName
                )
                results.append(PartitionedInboxScan(scope: .shared, partition: partition, scan: scan))
            }
            return results
        } catch {
            AppLogger.cloudKit.error("Failed listing shared zones for inbox: \(error.localizedDescription, privacy: .public)")
            return [PartitionedInboxScan(
                scope: .shared,
                partition: .sharedZone(ownerName: "*", zoneName: "*"),
                scan: InboxScan(isComplete: false)
            )]
        }
    }

    private func legacyInboxScan(for userID: CKRecord.ID) async -> InboxScan {
        let reference = CKRecord.Reference(recordID: userID, action: .none)
        let query = CKQuery(recordType: .message, predicate: NSPredicate(format: "recipient == %@", reference))
        do {
            let scan = try await scanQuery(matching: query, in: publicCloudDatabase)
            return InboxScan(messages: scan.records, recordNames: Set(scan.records.map(\.recordID.recordName)),
                             isComplete: scan.isComplete)
        } catch where Self.isMissingSchemaOrIndexError(error) {
            // No Public DB Message.recipient index exists on this container schema, so zero legacy records are deliverable.
            return InboxScan(isComplete: true)
        } catch {
            AppLogger.cloudKit.notice("Public DB fallback message fetch skipped: \(error.localizedDescription, privacy: .public)")
            return InboxScan(isComplete: false)
        }
    }

    /// Deletes undownloaded encrypted `Message` records older than `window` from the user's CloudKit server storage.
    func flushUndownloadedMessages(olderThan window: MessageFlushWindow,
                                   now: Date = Date()) async throws -> MessageFlushReport {
        try await Self.cloudFlush.run {
            try Task.checkCancellation()
            return try await self.performFlushUndownloadedMessages(olderThan: window, now: now)
        }
    }

    private func performFlushUndownloadedMessages(olderThan window: MessageFlushWindow,
                                                  now: Date) async throws -> MessageFlushReport {
        let (currentUserID, accountScope) = try await verifiedLiveAccountScope()
        let myRecordName = currentUserID.recordName

        var scannedCount = 0
        var idsToDeleteByScope: [CKDatabase.Scope: [CKRecord.ID]] = [:]
        var seenRecords = Set<ScopedCloudKitRecordID>()

        func collect(_ records: [CKRecord], scope: CKDatabase.Scope) {
            for record in records {
                guard seenRecords.insert(ScopedCloudKitRecordID(scope: scope, recordID: record.recordID)).inserted else { continue }
                scannedCount += 1
                if MessageRoutingHelper.shouldFlush(
                    record: record,
                    scope: scope,
                    currentUserRecordName: myRecordName,
                    window: window,
                    now: now
                ) {
                    idsToDeleteByScope[scope, default: []].append(record.recordID)
                }
            }
        }

        // 1. Owned groups' SharedZone in privateCloudDatabase (counts against the user's iCloud storage).
        // Include VideoEnvelope records so owner-side expired videos (>= 30 days) can be reclaimed;
        // deleting a VideoEnvelope cascades its VideoReceipt children via `.deleteSelf`.
        do {
            let privateMessages = try await fetchAllRecordsInZone(
                zoneID: sharedZoneID,
                in: privateCloudDatabase,
                recordType: .message,
                including: [.videoEnvelope],
                desiredKeys: MessageRoutingHelper.routingKeys,
                account: accountScope
            )
            collect(privateMessages, scope: .private)
        } catch let ckError as CKError where ckError.code == .zoneNotFound || ckError.code == .userDeletedZone {
            // No owned SharedZone yet.
        }

        // 2. Joined groups' zones in sharedCloudDatabase strictly in SharedZone (F036)
        // (only messages created by or addressed to this user).
        do {
            let zones = try await sharedCloudDatabase.allRecordZones()
                .filter { $0.zoneID.zoneName == sharedZoneID.zoneName }
            for zone in zones {
                do {
                    let sharedMessages = try await fetchAllRecordsInZone(
                        zoneID: zone.zoneID,
                        in: sharedCloudDatabase,
                        recordType: .message,
                        desiredKeys: MessageRoutingHelper.routingKeys,
                        account: accountScope
                    )
                    collect(sharedMessages, scope: .shared)
                } catch {
                    AppLogger.cloudKit.notice("Skipping shared zone \(zone.zoneID.zoneName, privacy: .public) during flush: \(error.localizedDescription, privacy: .public)")
                }
            }
        } catch {
            AppLogger.cloudKit.notice("Could not list shared zones during flush: \(error.localizedDescription, privacy: .public)")
        }

        // 3. Backwards-compatible fallback scan of publicCloudDatabase (ignored cleanly if unindexed).
        do {
            let recipientReference = CKRecord.Reference(recordID: currentUserID, action: .none)
            let predicate = NSPredicate(format: "recipient == %@", recipientReference)
            let query = CKQuery(recordType: .message, predicate: predicate)
            let publicMessages = try await fetchAllRecords(matching: query, in: publicCloudDatabase, desiredKeys: MessageRoutingHelper.routingKeys)
            collect(publicMessages, scope: .public)
        } catch where Self.isMissingSchemaOrIndexError(error) {
            // Expected on fresh containers without manual Public DB indexes.
        } catch {
            AppLogger.cloudKit.notice("Skipping public DB fallback during flush: \(error.localizedDescription, privacy: .public)")
        }

        // 4. Cross-platform PhoneDelivery records and read-only CKShares in private PhoneDeliveries zone (F138).
        var phoneDeliveryIDs = Set<CKRecord.ID>()
        do {
            var token: CKServerChangeToken?
            while true {
                try Task.checkCancellation()
                let page = try await privateCloudDatabase.recordZoneChanges(
                    inZoneWith: PeerStorage.deliveryZoneID,
                    since: token,
                    desiredKeys: []
                )
                for (_, modification) in page.modificationResultsByID {
                    guard case let .success(change) = modification else { continue }
                    let record = change.record
                    guard record.recordType == PeerStorage.deliveryRecordType,
                          seenRecords.insert(ScopedCloudKitRecordID(scope: .private, recordID: record.recordID)).inserted else {
                        continue
                    }
                    scannedCount += 1
                    if MessageRoutingHelper.shouldFlushPhoneDelivery(
                        creationDate: record.creationDate,
                        window: window,
                        now: now
                    ) {
                        phoneDeliveryIDs.insert(record.recordID)
                        idsToDeleteByScope[.private, default: []].append(record.recordID)
                    }
                }
                token = page.changeToken
                if !page.moreComing { break }
            }
        } catch let ckError as CKError where ckError.code == .zoneNotFound || ckError.code == .userDeletedZone {
            // No PhoneDeliveries zone yet.
        } catch {
            AppLogger.cloudKit.notice("Skipping PhoneDeliveries zone during flush: \(error.localizedDescription, privacy: .public)")
        }

        guard AccountScope.current() == accountScope,
              (try? await userRecordID()) == currentUserID else {
            throw CloudKitSyncError.remoteIdentityChanged
        }
        let matchedCount = idsToDeleteByScope.values.reduce(0) { $0 + $1.count }
        guard matchedCount > 0 else {
            return MessageFlushReport(scannedCount: scannedCount, matchedCount: 0, deletedCount: 0, failedCount: 0)
        }

        var deletedCount = 0
        var failedCount = 0
        var deletedPhoneDeliveryNames = Set<String>()

        for (scope, recordIDs) in idsToDeleteByScope where !recordIDs.isEmpty {
            let db = database(with: scope)
            for chunk in recordIDs.chunked(into: 50) {
                do {
                    let result = try await db.modifyRecords(saving: [], deleting: chunk, atomically: false)
                    for (recordID, deleteResult) in result.deleteResults {
                        switch deleteResult {
                        case .success:
                            deletedCount += 1
                            if scope == .private && phoneDeliveryIDs.contains(recordID) {
                                deletedPhoneDeliveryNames.insert(recordID.recordName)
                            }
                        case let .failure(error):
                            failedCount += 1
                            AppLogger.cloudKit.error("Failed flushing message \(recordID.recordName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                        }
                    }
                } catch {
                    failedCount += chunk.count
                    AppLogger.cloudKit.error("Failed batch flush in scope \(scope.rawValue): \(error.localizedDescription, privacy: .public)")
                }
            }
        }

        if !deletedPhoneDeliveryNames.isEmpty {
            await MainActor.run {
                PhoneMedia.shared.didFlushDeliveryRecordNames(deletedPhoneDeliveryNames, account: accountScope.recordName)
            }
        }

        AppLogger.cloudKit.notice("Flushed \(deletedCount)/\(matchedCount) undownloaded messages (\(window.shortDescription, privacy: .public))")
        return MessageFlushReport(
            scannedCount: scannedCount,
            matchedCount: matchedCount,
            deletedCount: deletedCount,
            failedCount: failedCount
        )
    }

    /// Runs the user's configured automatic server-message expiration policy at most once every 6 hours.
    func autoFlushExpiredMessagesIfEnabled(now: Date = Date(), defaults: UserDefaults = .standard) async {
        guard let scope = AccountScope.current(defaults: defaults) else { return }
        guard let window = AutoFlushPolicy.current(account: scope, defaults: defaults).flushWindow else { return }
        let lastRun = AutoFlushPolicy.lastAutoFlushDate(account: scope, defaults: defaults)?.timeIntervalSince1970
        guard WallClock.isDue(lastRun, now: now.timeIntervalSince1970, interval: 6 * 3600) else { return }
        do {
            _ = try await flushUndownloadedMessages(olderThan: window, now: now)
            guard AccountScope.current(defaults: defaults) == scope else { return }
            AutoFlushPolicy.setLastAutoFlushDate(now, account: scope, defaults: defaults)
        } catch {
            AppLogger.cloudKit.notice("Auto-flush skipped: \(error.localizedDescription, privacy: .public)")
        }
    }

    private static let localInboxRefresh = RefreshCoordinator()

    @discardableResult
    func loadInbox() -> Task<Void, Never> {
        guard let account = AccountScope.current()?.recordName else {
            return Task {}
        }
        // A tap may have been viewed and removed while the directory was being read.
        // Local inbox snapshots are never suppressed by an active remote refresh because
        // `Current.isFetchingRemoteInboxSubject` tracks the spinner independently (F147).
        return Self.localInboxRefresh.request(afterChange: true) {
            guard AccountScope.current()?.recordName == account else { return }
            guard let urls = await Self.readInbox(account: account) else { return }
            guard AccountScope.current()?.recordName == account,
                  !Self.localInboxRefresh.hasPendingRefresh else { return }
            Current.inboxURLsSubject.send(.completedFetching(urls))
        }
    }

    @concurrent
    private static func readInbox(account: String?) async -> [URL]? {
        guard let account, AccountScope(recordName: account) != nil else { return nil }
        do {
            let directory = URL.inboxURL(account: account)
            URL.ensureDirectoryExists(directory)
            let messageURLs = try FileManager.default
                .contentsOfDirectory(at: directory,
                                     includingPropertiesForKeys: [.isRegularFileKey],
                                     options: [.skipsHiddenFiles])
                .filter { url in
                    (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) ?? true
                }
                .sorted { $0.lastPathComponent > $1.lastPathComponent }
            return messageURLs
        } catch {
            AppLogger.fileManager.error("Failed reading inbox directory: \(error.localizedDescription, privacy: .public)")
            return []
        }
    }

    /// Reconciles both required subscriptions with CloudKit. Local flags are only diagnostics;
    /// a restored device, deleted subscription or stale flag cannot suppress the server check.
    func subscribeToInbox(forceRefresh: Bool = false) async {
        let accountScope: AccountScope
        do {
            (_, accountScope) = try await verifiedLiveAccountScope()
        } catch {
            if let currentScope = AccountScope.current() {
                UserDefaults.standard.removeObject(forKey: currentScope.key(Constant.databaseSubscriptionsCached))
            }
            AppLogger.cloudKit.error("Failed subscribing to database changes: \(error.localizedDescription, privacy: .public)")
            return
        }
        let cacheKey = accountScope.key(Constant.databaseSubscriptionsCached)
        await Self.reconcileInboxSubscriptions(
            client: .live(self),
            forceRefresh: forceRefresh,
            defaults: .standard,
            cacheKey: cacheKey
        )
        if AccountScope.current() != accountScope {
            UserDefaults.standard.removeObject(forKey: cacheKey)
        }
    }

    /// Repair each database independently so an unavailable scope cannot block the other.
    /// Only cache success after reading both registrations back from the server.
    @discardableResult
    nonisolated static func reconcileInboxSubscriptions(client: SubscriptionClient, forceRefresh: Bool,
                                                        defaults: UserDefaults, cacheKey: String) async -> Bool {
        let required: [(CKDatabase.Scope, CKSubscription.ID)] = [
            (.private, privateDBSubscriptionID),
            (.shared, sharedDBSubscriptionID),
        ]
        var failed = Set<CKDatabase.Scope>()
        for (scope, id) in required {
            do {
                let existing = try await client.existing(scope)
                guard forceRefresh || subscriptionIsRequired(id, existing: existing) else { continue }
                let subscription = CKDatabaseSubscription(subscriptionID: id)
                let silentInfo = CKSubscription.NotificationInfo()
                silentInfo.shouldSendContentAvailable = true
                subscription.notificationInfo = silentInfo
                try await client.save(subscription, scope)
            } catch {
                failed.insert(scope)
                AppLogger.cloudKit.error("Failed subscribing in scope \(scope.rawValue): \(error.localizedDescription, privacy: .public)")
            }
        }
        for (scope, id) in required where !failed.contains(scope) {
            do {
                if subscriptionIsRequired(id, existing: try await client.existing(scope)) {
                    throw CKError(.unknownItem)
                }
            } catch {
                failed.insert(scope)
                AppLogger.cloudKit.error("Failed verifying subscription in scope \(scope.rawValue): \(error.localizedDescription, privacy: .public)")
            }
        }
        guard failed.isEmpty else {
            defaults.removeObject(forKey: cacheKey)
            return false
        }
        defaults.set(true, forKey: cacheKey)
        return true
    }

    func removeAllSubscriptions() async {
        await Self.removeAllSubscriptions(client: .live(self), defaults: .standard, account: AccountScope.current()?.recordName)
    }

    nonisolated static func removeAllSubscriptions(client: SubscriptionClient, defaults: UserDefaults, account: String?) async {
        for scope in [CKDatabase.Scope.private, .shared, .public] {
            do {
                for id in try await client.existing(scope) {
                    try await client.delete(id, scope)
                }
            } catch {
                AppLogger.cloudKit.error("Failed removing subscriptions: \(error.localizedDescription, privacy: .public)")
            }
        }
        defaults.removeObject(forKey: AccountScope.key(Constant.databaseSubscriptionsCached, account: account))
        defaults.removeObject(forKey: Constant.databaseSubscriptionsCached)
        defaults.removeObject(forKey: AccountScope.key(Constant.messagePublicSubscriptionCached, account: account))
        defaults.removeObject(forKey: Constant.messagePublicSubscriptionCached)
    }

    func cleanUpEncryptedOutbox() {
        do {
            guard FileManager.default.fileExists(atPath: URL.encryptedOutboxURL.path) else { return }
            let files = try FileManager.default.contentsOfDirectory(
                at: URL.encryptedOutboxURL,
                includingPropertiesForKeys: nil,
                options: []
            )
            for url in files {
                try? FileManager.default.removeItem(at: url)
            }
        } catch {
            AppLogger.fileManager.error("Failed cleaning encrypted outbox: \(error.localizedDescription, privacy: .public)")
        }
    }

    nonisolated func cleanUpAssetFiles(for records: [CKRecord]) {
        let assetKeys: [MessageKey] = [.media, .ciphertext, .signature]
        for record in records {
            for key in assetKeys {
                if let asset = record[key] as? CKAsset, let fileURL = asset.fileURL {
                    try? FileManager.default.removeItem(at: fileURL)
                }
            }
        }
    }

    // MARK: - Private

    private func fetchRecipientKeys(for participantRecordIDs: [CKRecord.ID],
                                    currentUserID: CKRecord.ID? = nil) async throws -> [CKRecord] {
        try await Self.resolveRecipientKeys(for: participantRecordIDs, currentUserID: currentUserID, fetchDirect: { ids in
            try await self.fetchRecordsIfPresent(for: ids, in: self.publicCloudDatabase)
        }, queryLegacy: { chunk in
            // Legacy records have no deterministic ID and arrive unsorted. A missing page could hide a
            // creator's newest key, so a chunk counts only when every page loaded.
            let query = CKQuery(recordType: .publicKey, predicate: NSPredicate(format: "creator IN %@", chunk))
            return try await self.fetchAllRecords(matching: query, in: self.publicCloudDatabase)
        })
    }

    /// Direct lookups and each legacy chunk fail independently. One failure never discards keys
    /// that another lookup already resolved.
    nonisolated static func resolveRecipientKeys(
        for participantRecordIDs: [CKRecord.ID],
        currentUserID: CKRecord.ID? = nil,
        fetchDirect: ([CKRecord.ID]) async throws -> [CKRecord.ID: CKRecord],
        queryLegacy: ([CKRecord.Reference]) async throws -> [CKRecord],
        isCreatedBy: (CKRecord, CKRecord.ID, CKRecord.ID?) -> Bool = { $0.isCreatedBy($1, currentUserID: $2) }
    ) async throws -> [CKRecord] {
        guard !participantRecordIDs.isEmpty else { return [] }
        // 1. Direct batch lookup by deterministic PublicKey record IDs (no CloudKit queryable indexes needed).
        let deterministicIDMap = Dictionary(participantRecordIDs.map {
            (Self.publicKeyRecordID(for: $0), $0)
        }) { first, _ in first }
        let directRecords: [CKRecord.ID: CKRecord]
        do {
            directRecords = try await fetchDirect(Array(deterministicIDMap.keys))
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            directRecords = [:]
            AppLogger.cloudKit.notice("Direct PublicKey lookup failed; trying legacy records: \(error.localizedDescription, privacy: .public)")
        }

        var fetchedPublicKeys = [CKRecord]()
        var resolvedParticipantIDs = Set<CKRecord.ID>()
        for (publicKeyID, record) in directRecords {
            guard let userID = deterministicIDMap[publicKeyID],
                  isCreatedBy(record, userID, currentUserID),
                  (record[CryptoKey.creator] as? CKRecord.Reference)?.recordID.recordName == userID.recordName else { continue }
            resolvedParticipantIDs.insert(userID)
            fetchedPublicKeys.append(record)
        }

        // 2. Fallback query only for participants without a deterministic PublicKey record.
        let missingRefs = participantRecordIDs
            .filter { !resolvedParticipantIDs.contains($0) }
            .map { CKRecord.Reference(recordID: $0, action: .none) }
        for chunk in missingRefs.chunked(into: 100) {
            do {
                let records = try await queryLegacy(chunk)
                let expected = Set(chunk.map(\.recordID.recordName))
                fetchedPublicKeys.append(contentsOf: records.filter { record in
                    guard let creator = record[CryptoKey.creator] as? CKRecord.Reference else { return false }
                    return expected.contains(creator.recordID.recordName)
                        && isCreatedBy(record, creator.recordID, currentUserID)
                })
            } catch is CancellationError {
                throw CancellationError()
            } catch where Self.isMissingSchemaOrIndexError(error) {
                AppLogger.cloudKit.notice("Skipping legacy PublicKey query on unindexed schema: \(error.localizedDescription, privacy: .public)")
            } catch {
                AppLogger.cloudKit.notice("Skipping failed legacy PublicKey lookup: \(error.localizedDescription, privacy: .public)")
            }
        }

        return MessageRoutingHelper.latestPublicKeyRecordsByCreator(fetchedPublicKeys)
    }

    // Keep file IO and all bulk cryptography off the main actor.
    @concurrent
    private func buildEncryptedMessages(for recipients: MessageRecipients, with mediaCapture: MediaCapture) async throws -> [CKRecord] {
        guard let keys = recipients.encryptionKeys else { return [] }
        let start = ContinuousClock.now
        let group = recipients.group
        let targetScope = recipients.scope
        guard targetScope == .private || targetScope == .shared else {
            throw CloudKitSyncError.readOnlyGroup
        }
        guard let store = IdentityKeyStore.current() else { throw CloudKitSyncError.missingSigningKeys }
        if store.hasPendingIdentityUpdate || store.hasIdentityConflict { await bootstrapKeys(reset: false) }
        var pvSigning = try store.activeSigningKeyForSending()

        if pvSigning == nil {
            await bootstrapKeys(reset: false)
            pvSigning = try store.activeSigningKeyForSending()
        }

        guard let signingPrivateKey = pvSigning else {
            throw CloudKitSyncError.missingSigningKeys
        }

        let mediaURL: URL
        switch mediaCapture {
        case let .movie(url), let .photo(url):
            mediaURL = url
        }
        let mediaData = try Self.readAssetData(at: mediaURL)

        defer { AppLogger.cryptoKit.info("Sealing \(mediaData.count) bytes for \(keys.count) recipients took \(String(describing: start.duration(to: .now)), privacy: .public)") }

        if recipients.usesVideoEnvelope(for: mediaCapture) {
            // Never place plaintext sender names or media titles in CloudKit's videoManifest.
            // Bind context AAD automatically once every recipient in the group advertises cryptoVersion >= 2.
            return [try VideoEnvelope.seal(mediaData, in: group, recipients: keys, signedBy: signingPrivateKey,
                                           notification: "", bindContext: recipients.allSupportContextAAD)]
        }

        // Photos, read-only shares and older clients still use individually addressed Messages.
        let pki = PublicKeyCryptography()
        let recipientVersions = recipients.cryptoVersionsByRecipient
        var outgoingRecords = [CKRecord]()
        for (name, pkEncryption) in keys {
            let sealed = URL.sealedURL
            do {
                let aad = MessageCryptoPolicy.aad(
                    recipientCryptoVersion: recipientVersions[name] ?? 1,
                    scope: targetScope,
                    groupRecordName: group.recordID.recordName,
                    recipientRecordName: name
                )
                let sealedMessage = try pki.encrypt(mediaData, to: pkEncryption, signedBy: signingPrivateKey,
                                                    authenticating: aad)

                try sealedMessage.ephemeralPublicKeyData.write(to: sealed.ephemeralPublicKeyURL, options: .atomic)
                try sealedMessage.ciphertextData.write(to: sealed.ciphertextURL, options: .atomic)
                try sealedMessage.signatureData.write(to: sealed.signatureURL, options: .atomic)

                var recordName = UUID().uuidString
                if case .movie = mediaCapture { recordName = MessageRoutingHelper.legacyMoviePrefix + recordName }
                let id = CKRecord.ID(recordName: recordName, zoneID: group.recordID.zoneID)
                let record = CKRecord(recordType: .message, recordID: id)
                record.setParent(group)
                // Never publish plaintext "Photo/Video from <Name>" in CloudKit; derive locally after decrypting.
                record[MessageKey.senderSigningKey] = signingPrivateKey.publicKey.rawRepresentation
                record[MessageKey.media] = CKAsset(fileURL: sealed.ephemeralPublicKeyURL)
                record[MessageKey.ciphertext] = CKAsset(fileURL: sealed.ciphertextURL)
                record[MessageKey.signature] = CKAsset(fileURL: sealed.signatureURL)
                record[MessageKey.recipientRecordName] = name

                outgoingRecords.append(record)
            } catch {
                for url in [sealed.ephemeralPublicKeyURL, sealed.ciphertextURL, sealed.signatureURL] {
                    try? FileManager.default.removeItem(at: url)
                }
                cleanUpAssetFiles(for: outgoingRecords)
                throw error
            }
        }

        return outgoingRecords
    }

    nonisolated private func currentSenderDisplayName() -> String {
        ProfileName.cachedSender() ?? "Flashpaper"
    }
}

/// Server-side subscription registry for one CloudKit database scope. A seam so reconciliation runs without CloudKit.
nonisolated struct SubscriptionClient: Sendable {
    var existing: @Sendable (CKDatabase.Scope) async throws -> Set<CKSubscription.ID>
    var save: @Sendable (CKSubscription, CKDatabase.Scope) async throws -> Void
    var delete: @Sendable (CKSubscription.ID, CKDatabase.Scope) async throws -> Void

    static func live(_ container: CKContainer) -> SubscriptionClient {
        SubscriptionClient(
            existing: { scope in
                Set(try await container.database(with: scope).allSubscriptions().map(\.subscriptionID))
            },
            save: { subscription, scope in
                let result = try await container.database(with: scope).modifySubscriptions(saving: [subscription], deleting: [])
                guard let saved = result.saveResults[subscription.subscriptionID] else { throw CKError(.unknownItem) }
                _ = try saved.get()
            },
            delete: { id, scope in
                _ = try await container.database(with: scope).deleteSubscription(withID: id)
            }
        )
    }
}
