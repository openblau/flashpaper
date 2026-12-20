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

nonisolated struct OutgoingMessageBatch: Sendable {
    let records: [CKRecord]
    let databaseScope: CKDatabase.Scope
    let groupName: String
    var phonePayload: PhonePayload? = nil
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

    static func current(defaults: UserDefaults = .standard) -> AutoFlushPolicy {
        guard let raw = defaults.string(forKey: Constant.autoFlushServerMessages),
              let policy = AutoFlushPolicy(rawValue: raw) else {
            return .off
        }
        return policy
    }

    static func setCurrent(_ policy: AutoFlushPolicy, defaults: UserDefaults = .standard) {
        defaults.set(policy.rawValue, forKey: Constant.autoFlushServerMessages)
    }
}

nonisolated struct MessageFlushReport: Equatable, Sendable {
    let scannedCount: Int
    let matchedCount: Int
    let deletedCount: Int
    let failedCount: Int
}

/// Tracks already-downloaded CloudKit message record names locally so messages are never duplicated
/// even if deleting a received record from the public database fails due to permissions or network loss.
nonisolated struct ProcessedMessageStore: Sendable {
    private let key: String

    init(key: String) {
        self.key = key
    }

    init(account: String?) {
        key = AccountScope.key(Constant.processedMessageRecordNames, account: account)
    }

    func recordNames(defaults: UserDefaults = .standard) -> Set<String> {
        Set(defaults.stringArray(forKey: key) ?? [])
    }

    func contains(_ recordName: String, defaults: UserDefaults = .standard) -> Bool {
        let existing = defaults.stringArray(forKey: key) ?? []
        return existing.contains(recordName)
    }

    func markProcessed(_ recordNames: [String], defaults: UserDefaults = .standard) {
        guard !recordNames.isEmpty else { return }
        var existing = defaults.stringArray(forKey: key) ?? []
        var seen = Set(existing)
        for name in recordNames where seen.insert(name).inserted {
            existing.append(name)
        }
        defaults.set(existing, forKey: key)
    }

    func markCleanedUp(_ recordNames: [String], defaults: UserDefaults = .standard) {
        let removed = Set(recordNames)
        guard !removed.isEmpty else { return }
        let existing = defaults.stringArray(forKey: key) ?? []
        defaults.set(existing.filter { !removed.contains($0) }, forKey: key)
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

    /// Keeps only IDs whose record a complete inbox scan still saw. Call this only after every
    /// source was read without failures; a partial scan is not evidence of deletion.
    func retainOnly(presentRecordNames: Set<String>, recipient: String, defaults: UserDefaults = .standard) {
        let existing = defaults.stringArray(forKey: key) ?? []
        let prefix = recipient + "/"
        let retained = existing.filter { name in
            if presentRecordNames.contains(name) { return true }
            return name.hasPrefix(prefix) && presentRecordNames.contains(String(name.dropFirst(prefix.count)))
        }
        guard retained.count != existing.count else { return }
        defaults.set(retained, forKey: key)
    }

    func clear(defaults: UserDefaults = .standard) {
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

    /// Determines whether an undownloaded server `Message` record should be flushed for `window`.
    /// - In `privateCloudDatabase` (groups owned by the current user), every expired undownloaded message
    ///   uses the owner's iCloud storage and is eligible for cleanup.
    /// - In `sharedCloudDatabase` / `publicCloudDatabase`, only messages sent by or addressed to the
    ///   current user are eligible so other members' messages are never deleted.
    static func shouldFlush(record: CKRecord,
                            scope: CKDatabase.Scope,
                            currentUserRecordName: String,
                            window: MessageFlushWindow,
                            now: Date = Date(),
                            calendar: Calendar = Calendar(identifier: .gregorian)) -> Bool {
        guard record.recordType == .message, !record.recordID.recordName.hasPrefix(legacyMoviePrefix) else { return false }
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

    nonisolated static func subscriptionIsRequired(_ id: String, existing: Set<String>) -> Bool {
        !existing.contains(id)
    }

    /// Resolve fresh membership and keys for this capture while the movie is being finalized.
    func resolveRecipients(for group: CKRecord) async -> Result<MessageRecipients, Error> {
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

            let participantRecordIDs = try MessageRoutingHelper.recipientRecordIDs(
                from: share.participants,
                currentUserParticipant: share.currentUserParticipant,
                currentUserRecordID: currentUserID
            )

            // Prefer writing directly into the group's shared CloudKit zone (zero indexes required on receiver).
            let canWriteToGroupZone = group.isOwnedByCurrentUser
                || share.currentUserParticipant?.permission == .readWrite
                || share.publicPermission == .readWrite

            let targetScope: CKDatabase.Scope
            if canWriteToGroupZone {
                targetScope = group.isOwnedByCurrentUser ? .private : .shared
            } else {
                targetScope = .public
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
            let targets = await PeerPush.shared.memberships().filter { row in
                guard row.state == .member else { return false }
                if group.recordType == "PhoneGroup" { return !row.owned && row.cameraID == group.recordID.recordName }
                return group.isOwnedByCurrentUser && row.owned && row.group == UUID(uuidString: group.recordID.recordName)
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
    /// recorded and the remaining chunks are still attempted.
    nonisolated static func uploadInChunks(_ records: [CKRecord], chunkSize: Int = 50,
                                           modify: ([CKRecord]) async throws -> [CKRecord.ID: Result<CKRecord, Error>])
        async -> (savedCount: Int, firstError: Error?) {
        var savedCount = 0
        var firstError: Error?
        for chunk in records.chunked(into: chunkSize) {
            do {
                for (recordID, saveResult) in try await modify(chunk) {
                    switch saveResult {
                    case .success:
                        savedCount += 1
                    case let .failure(error):
                        AppLogger.cloudKit.error("Failed saving message \(recordID.recordName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                        if firstError == nil { firstError = error }
                    }
                }
            } catch {
                AppLogger.cloudKit.error("Failed uploading outbox chunk: \(error.localizedDescription, privacy: .public)")
                if firstError == nil { firstError = error }
            }
        }
        return (savedCount, firstError)
    }

    typealias ModifyRecords = ([CKRecord]) async throws -> [CKRecord.ID: Result<CKRecord, Error>]

    @discardableResult
    func sendMessages(_ batch: OutgoingMessageBatch, modifyRecords: ModifyRecords? = nil) async -> SendUploadResult {
        let phoneCount = batch.phonePayload?.targets.count ?? 0
        let expectedCount = batch.records.count + phoneCount
        var deliveredCount = 0
        var savedCloudCount = 0
        var firstError: Error?
        defer {
            Current.outboxRecordsSubject.send(nil)
            cleanUpAssetFiles(for: batch.records)
        }

        if let payload = batch.phonePayload {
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

        let start = ContinuousClock.now
        defer { AppLogger.cloudKit.info("Upload of \(batch.records.count) encrypted messages took \(String(describing: start.duration(to: .now)), privacy: .public)") }
        let targetDatabase = database(with: batch.databaseScope)
        let upload = await Self.uploadInChunks(batch.records) { chunk in
            if let modifyRecords { return try await modifyRecords(chunk) }
            return try await targetDatabase.modifyRecords(
                saving: chunk,
                deleting: [],
                savePolicy: .ifServerRecordUnchanged,
                atomically: batch.databaseScope != .public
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

    @discardableResult
    func fetchUnreadMessages(silent: Bool = false, triggeredByPush: Bool = false) async -> UIBackgroundFetchResult {
        let showFetching = !silent || triggeredByPush
        if showFetching {
            Self.inboxLoadState.beginRemoteRefresh()
            Current.inboxURLsSubject.send(.fetching)
        }
        let result = await Self.inboxRefresh.request(triggeredByPush: triggeredByPush) {
            await self.syncInbox()
        }.value
        if showFetching { Self.inboxLoadState.endRemoteRefresh() }
        await loadInbox().value
        return result
    }

    nonisolated private struct InboxScan: Sendable {
        var messages = [CKRecord]()
        var completedVideos = [CKRecord.ID]()
        /// Every record name the scan saw. Meaningful only when `isComplete` is true.
        var recordNames = Set<String>()
        var isComplete = true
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
    private func loadAuthorizedGroupMembers(currentUserID: CKRecord.ID) async -> (byGroup: [ScopedCloudKitRecordID: Set<String>], allMembers: Set<String>) {
        var byGroup = [ScopedCloudKitRecordID: Set<String>]()
        var allMembers = Set<String>()
        var groups = await MainActor.run { Current.cloudKitGroupsSubject.value }
        if groups == nil || groups?.isEmpty == true {
            await fetchAllGroups(afterChange: true)
            groups = await MainActor.run { Current.cloudKitGroupsSubject.value }
        }
        for group in (groups ?? []) where group.recordType == .group {
            var members = Set<String>()
            // For joined groups in sharedCloudDatabase, the zone owner is always the group owner.
            if !group.isOwnedByCurrentUser {
                let ownerName = group.recordID.zoneID.ownerName
                if !ownerName.isEmpty && ownerName != CKCurrentUserDefaultName && ownerName != currentUserID.recordName {
                    members.insert(ownerName)
                    allMembers.insert(ownerName)
                }
            }
            if let shareID = group.share?.recordID,
               let share = try? await database(for: group).record(for: shareID) as? CKShare {
                for participant in share.participants {
                    guard participant.role == .owner || participant.acceptanceStatus == .accepted,
                          let userID = participant.userIdentity.userRecordID,
                          userID.recordName != currentUserID.recordName,
                          userID.recordName != CKCurrentUserDefaultName else { continue }
                    members.insert(userID.recordName)
                    allMembers.insert(userID.recordName)
                }
            }
            if !members.isEmpty {
                byGroup[ScopedCloudKitRecordID(record: group)] = members
            }
        }
        return (byGroup, allMembers)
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
        let destination = URL.randomInboxSaveURL(
            fileExtension: .mov,
            date: record.creationDate ?? Date(),
            account: recipient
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
            let status = try await accountStatus()
            guard status == .available else { return .noData }

            let currentUserID = try await resolveUserRecordID()
            let myRecordName = currentUserID.recordName

            let processedStore = ProcessedMessageStore(account: myRecordName)
            let processed = processedStore.recordNames()
            async let owned = inboxMessages(in: privateCloudDatabase, zoneID: sharedZoneID, for: myRecordName, processed: processed)
            async let joined = sharedInboxMessages(for: myRecordName, processed: processed)
            async let legacy = legacyInboxScan(for: currentUserID)

            var candidates: [(record: CKRecord, scope: CKDatabase.Scope)] = []
            var seen = Set<ScopedCloudKitRecordID>()
            var idsToDeleteByScope: [CKDatabase.Scope: [CKRecord.ID]] = [:]
            var receipts: [CKDatabase.Scope: [CKRecord]] = [:]
            let sources: [(CKDatabase.Scope, InboxScan)] = await [
                (.private, owned), (.shared, joined), (.public, legacy)
            ]
            // Remote records this device never deletes (another member removed a completed envelope,
            // or the sender removed a Message we could not delete) leave the inbox through zone
            // deletions. Forget their processed IDs once every source was read completely.
            if sources.allSatisfy(\.1.isComplete) {
                processedStore.retainOnly(
                    presentRecordNames: sources.reduce(into: Set<String>()) { $0.formUnion($1.1.recordNames) },
                    recipient: myRecordName
                )
            }
            for (scope, scan) in sources {
                idsToDeleteByScope[scope] = scan.completedVideos
                for record in scan.messages where seen.insert(ScopedCloudKitRecordID(scope: scope, recordID: record.recordID)).inserted {
                    candidates.append((record, scope))
                }
            }
            guard myRecordName == AccountScope.current()?.recordName else { return .noData }
            var newlyProcessedRecordNames = [String]()
            var deliveredTaps = [DeliveredTapNotification]()

            let authorized = await loadAuthorizedGroupMembers(currentUserID: currentUserID)
            let groups = Current.cloudKitGroupsSubject.value ?? []
            var groupsByID = [ScopedCloudKitRecordID: CKRecord]()
            var groupNamesByID = [ScopedCloudKitRecordID: String]()
            for group in groups {
                let id = ScopedCloudKitRecordID(record: group)
                groupsByID[id] = group
                if let name = group[GroupKey.name] as? String, !name.isEmpty {
                    groupNamesByID[id] = name
                }
            }
            let candidateSenders = Set(candidates.compactMap { $0.record.creatorUserRecordID?.recordName })
            let verifiedSenders = await fetchAuthoritativeSenders(for: candidateSenders, currentUserID: currentUserID)

            for (message, scope) in candidates {
                guard let senderName = message.creatorUserRecordID?.recordName,
                      let verifiedSender = verifiedSenders[senderName] else {
                    AppLogger.cloudKit.error("Ignoring incoming record with unverified sender signing key")
                    continue
                }
                let deliveryGroupID = ScopedCloudKitRecordID(
                    scope: scope,
                    recordID: message.parent?.recordID ?? message.recordID
                )
                let isAuthorizedSender: Bool
                if scope == .public {
                    isAuthorizedSender = authorized.allMembers.contains(senderName)
                } else {
                    let parentID = deliveryGroupID
                    guard let group = groupsByID[parentID],
                          MessageCryptoPolicy.hasValidParent(message, group: group, scope: scope),
                          let members = authorized.byGroup[parentID] else {
                        AppLogger.cloudKit.error("Ignoring nonpublic record without a verified group parent")
                        continue
                    }
                    isAuthorizedSender = members.contains(senderName)
                }
                guard isAuthorizedSender else {
                    AppLogger.cloudKit.error("Ignoring incoming record from non-member sender")
                    continue
                }

                if message.recordType == .videoEnvelope {
                    do {
                        let delivery = try await receiveVideo(message, for: myRecordName,
                                                              sender: verifiedSender, processed: processed)
                        if let title = delivery.notification {
                            processedStore.markProcessed([delivery.processedID])
                            let groupID = message.parent?.recordID.recordName
                            let tapID = delivery.outputURL?.lastPathComponent ?? delivery.processedID
                            deliveredTaps.append(
                                DeliveredTapNotification(
                                    tapID: tapID,
                                    title: title,
                                    groupID: groupID,
                                    groupName: groupID == nil ? nil : groupNamesByID[deliveryGroupID]
                                )
                            )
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
                            groupName: groupID == nil ? nil : groupNamesByID[deliveryGroupID]
                        )
                    )
                    idsToDeleteByScope[scope, default: []].append(message.recordID)
                    newlyProcessedRecordNames.append(recordName)
                }
            }

            processedStore.markProcessed(newlyProcessedRecordNames)
            guard myRecordName == AccountScope.current()?.recordName else { return .noData }

            // Make newly decrypted taps available to an open viewer and reconcile badges/notifications
            // BEFORE server ack/delete round trips and before iOS can suspend the background wakeup.
            if !deliveredTaps.isEmpty {
                await loadInbox().value
                let unreadURLs: [URL] = if case let .completedFetching(urls) = Current.inboxURLsSubject.value {
                    urls ?? []
                } else {
                    await Self.readInbox()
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
                               for recipient: String, processed: Set<String>) async -> InboxScan {
        do {
            let zone = try await scanZone(
                zoneID: zoneID, in: database, recordType: .message, including: [.videoEnvelope, .videoReceipt],
                desiredKeys: MessageRoutingHelper.routingKeys + VideoEnvelope.routingKeys
            )
            let headers = zone.records
            let videos = VideoEnvelope.plan(headers: headers, recipient: recipient, processed: processed)
            var scan = InboxScan(messages: videos.receiptRetries, completedVideos: videos.completed,
                                 recordNames: Set(headers.map(\.recordID.recordName)), isComplete: zone.isComplete)
            let legacy = headers.filter { $0.recordType == .message }
            let messages = try await MessageRoutingHelper.inboxMessages(from: legacy, for: recipient, processed: processed) { ids in
                try await self.fetchRecordsIfPresent(for: ids, in: database)
            }
            scan.messages.append(contentsOf: messages)
            let movies = try await fetchRecordsIfPresent(for: videos.downloads, in: database)
            scan.messages.append(contentsOf: movies.values.filter { $0.recordType == .videoEnvelope })
            return scan
        } catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
            return InboxScan()
        } catch {
            AppLogger.cloudKit.error("Failed fetching inbox zone: \(error.localizedDescription, privacy: .public)")
            return InboxScan(isComplete: false)
        }
    }

    private func sharedInboxMessages(for recipient: String, processed: Set<String>) async -> InboxScan {
        var result = InboxScan()
        do {
            for zone in try await sharedCloudDatabase.allRecordZones() {
                let scan = await inboxMessages(in: sharedCloudDatabase, zoneID: zone.zoneID, for: recipient, processed: processed)
                result.messages.append(contentsOf: scan.messages)
                result.completedVideos.append(contentsOf: scan.completedVideos)
                result.recordNames.formUnion(scan.recordNames)
                result.isComplete = result.isComplete && scan.isComplete
            }
        } catch {
            result.isComplete = false
            AppLogger.cloudKit.error("Failed listing shared zones for inbox: \(error.localizedDescription, privacy: .public)")
        }
        return result
    }

    private func legacyInboxScan(for userID: CKRecord.ID) async -> InboxScan {
        let reference = CKRecord.Reference(recordID: userID, action: .none)
        let query = CKQuery(recordType: .message, predicate: NSPredicate(format: "recipient == %@", reference))
        do {
            let scan = try await scanQuery(matching: query, in: publicCloudDatabase)
            return InboxScan(messages: scan.records, recordNames: Set(scan.records.map(\.recordID.recordName)),
                             isComplete: scan.isComplete)
        } catch where Self.isMissingSchemaOrIndexError(error) {
            return InboxScan(isComplete: false)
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
        let status = try await accountStatus()
        guard status == .available else {
            throw CloudKitSyncError.accountUnavailable(status)
        }

        let currentUserID = try await resolveUserRecordID()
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
        do {
            let privateMessages = try await fetchAllRecordsInZone(
                zoneID: sharedZoneID,
                in: privateCloudDatabase,
                recordType: .message,
                desiredKeys: MessageRoutingHelper.routingKeys
            )
            collect(privateMessages, scope: .private)
        } catch let ckError as CKError where ckError.code == .zoneNotFound || ckError.code == .userDeletedZone {
            // No owned SharedZone yet.
        }

        // 2. Joined groups' zones in sharedCloudDatabase (only messages created by or addressed to this user).
        do {
            let zones = try await sharedCloudDatabase.allRecordZones()
            for zone in zones {
                do {
                    let sharedMessages = try await fetchAllRecordsInZone(
                        zoneID: zone.zoneID,
                        in: sharedCloudDatabase,
                        recordType: .message,
                        desiredKeys: MessageRoutingHelper.routingKeys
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

        guard myRecordName == AccountScope.current()?.recordName else { throw CloudKitSyncError.remoteIdentityChanged }
        let matchedCount = idsToDeleteByScope.values.reduce(0) { $0 + $1.count }
        guard matchedCount > 0 else {
            return MessageFlushReport(scannedCount: scannedCount, matchedCount: 0, deletedCount: 0, failedCount: 0)
        }

        var deletedCount = 0
        var failedCount = 0

        for (scope, recordIDs) in idsToDeleteByScope where !recordIDs.isEmpty {
            let db = database(with: scope)
            for chunk in recordIDs.chunked(into: 50) {
                do {
                    let result = try await db.modifyRecords(saving: [], deleting: chunk, atomically: false)
                    for (recordID, deleteResult) in result.deleteResults {
                        switch deleteResult {
                        case .success:
                            deletedCount += 1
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
        guard let window = AutoFlushPolicy.current(defaults: defaults).flushWindow else { return }
        let lastRun = (defaults.object(forKey: Constant.lastAutoFlushDate) as? Date)?.timeIntervalSince1970
        guard WallClock.isDue(lastRun, now: now.timeIntervalSince1970, interval: 6 * 3600) else { return }
        do {
            _ = try await flushUndownloadedMessages(olderThan: window, now: now)
            defaults.set(now, forKey: Constant.lastAutoFlushDate)
        } catch {
            AppLogger.cloudKit.notice("Auto-flush skipped: \(error.localizedDescription, privacy: .public)")
        }
    }

    private static let localInboxRefresh = RefreshCoordinator()

    @discardableResult
    func loadInbox() -> Task<Void, Never> {
        // A tap may have been viewed and removed while the directory was being read.
        Self.localInboxRefresh.request(afterChange: true) {
            let urls = await Self.readInbox()
            guard !Self.localInboxRefresh.hasPendingRefresh, Self.inboxLoadState.canPublishLocalSnapshot else { return }
            Current.inboxURLsSubject.send(.completedFetching(urls))
        }
    }

    @concurrent
    private static func readInbox() async -> [URL] {
        do {
            URL.ensureDirectoryExists(URL.inboxURL)
            let messageURLs = try FileManager.default
                .contentsOfDirectory(at: URL.inboxURL,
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
        var cacheKey = AccountScope.key(Constant.databaseSubscriptionsCached, account: AccountScope.current()?.recordName)
        do {
            let status = try await accountStatus()
            guard status == .available else { return }
            let account = try await resolveUserRecordID().recordName
            cacheKey = AccountScope.key(Constant.databaseSubscriptionsCached, account: account)
        } catch {
            UserDefaults.standard.removeObject(forKey: cacheKey)
            AppLogger.cloudKit.error("Failed subscribing to database changes: \(error.localizedDescription, privacy: .public)")
            return
        }
        await Self.reconcileInboxSubscriptions(
            client: .live(self),
            forceRefresh: forceRefresh,
            defaults: .standard,
            cacheKey: cacheKey
        )
    }

    /// Reads both database subscriptions from the server, saves any that are missing (or all of them when
    /// forced), and sets the account flag only after a second server read shows both registered.
    @discardableResult
    nonisolated static func reconcileInboxSubscriptions(client: SubscriptionClient, forceRefresh: Bool,
                                                        defaults: UserDefaults, cacheKey: String) async -> Bool {
        let required: [(CKDatabase.Scope, CKSubscription.ID)] = [
            (.private, privateDBSubscriptionID),
            (.shared, sharedDBSubscriptionID),
        ]
        do {
            for (scope, id) in required {
                let existing = try await client.existing(scope)
                guard forceRefresh || subscriptionIsRequired(id, existing: existing) else { continue }
                let subscription = CKDatabaseSubscription(subscriptionID: id)
                let silentInfo = CKSubscription.NotificationInfo()
                silentInfo.shouldSendContentAvailable = true
                subscription.notificationInfo = silentInfo
                try await client.save(subscription, scope)
            }
            for (scope, id) in required where subscriptionIsRequired(id, existing: try await client.existing(scope)) {
                throw CKError(.unknownItem)
            }
            defaults.set(true, forKey: cacheKey)
            return true
        } catch {
            defaults.removeObject(forKey: cacheKey)
            AppLogger.cloudKit.error("Failed subscribing to database changes: \(error.localizedDescription, privacy: .public)")
            return false
        }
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
                let id = targetScope == .public ? CKRecord.ID(recordName: recordName)
                    : CKRecord.ID(recordName: recordName, zoneID: group.recordID.zoneID)
                let record = CKRecord(recordType: .message, recordID: id)
                if targetScope == .public {
                    record[MessageKey.recipient] = CKRecord.Reference(recordID: CKRecord.ID(recordName: name), action: .none)
                } else {
                    record.setParent(group)
                }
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
