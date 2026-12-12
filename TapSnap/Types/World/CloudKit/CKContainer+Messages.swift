// CKContainer+Messages.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import CryptoKit
import os
import UIKit
import UserNotifications

nonisolated struct OutgoingMessageBatch {
    let records: [CKRecord]
    let databaseScope: CKDatabase.Scope
    let groupName: String
}

nonisolated enum SendPreparationResult {
    case ready(OutgoingMessageBatch)
    case noOtherParticipants(groupName: String)
    case missingRecipientKeys(groupName: String, expectedCount: Int)
    case failed(String)
}

nonisolated enum SendUploadResult: Equatable, Sendable {
    case sent(count: Int, groupName: String)
    case failed(String)
}

/// Tracks already-downloaded CloudKit message record names locally so messages are never duplicated
/// even if deleting a received record from the public database fails due to permissions or network loss.
nonisolated struct ProcessedMessageStore: Sendable {
    private static let maxStoredIDs = 500
    private let key: String

    init(key: String = Constant.processedMessageRecordNames) {
        self.key = key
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
        if existing.count > Self.maxStoredIDs {
            existing = Array(existing.suffix(Self.maxStoredIDs))
        }
        defaults.set(existing, forKey: key)
    }

    func clear(defaults: UserDefaults = .standard) {
        defaults.removeObject(forKey: key)
    }
}

/// Pure, testable helper for recipient filtering and public key deduplication.
nonisolated enum MessageRoutingHelper {
    /// Extracts unique recipient `CKRecord.ID`s from a share, excluding the current user.
    static func recipientRecordIDs(from participants: [CKShare.Participant],
                                   currentUserParticipant: CKShare.Participant?,
                                   currentUserRecordID: CKRecord.ID) -> [CKRecord.ID] {
        var seen = Set<CKRecord.ID>()
        var result = [CKRecord.ID]()

        for participant in participants {
            if let current = currentUserParticipant, participant == current {
                continue
            }
            guard let recordID = participant.userIdentity.userRecordID,
                  recordID != currentUserRecordID,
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
}

extension CKContainer {
    private static var isFetchingUnreadMessages = false
    private static let privateDBSubscriptionID = "tapsnap-private-db-changes"
    private static let sharedDBSubscriptionID = "tapsnap-shared-db-changes"

    /// Encrypts the captured media individually for every other participant in `group` and targets the group's
    /// shared CloudKit zone so delivery works with zero manual CloudKit Console indexes.
    func prepareMessages(for group: CKRecord, with mediaCapture: MediaCapture) async -> SendPreparationResult {
        let groupName = (group[GroupKey.name] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Group"
        guard let shareRecordID = group.share?.recordID else {
            AppLogger.cloudKit.error("Group has no share reference; cannot resolve recipients")
            return .failed("Group is missing its iCloud share.")
        }

        do {
            let currentUserID = try await resolveUserRecordID()
            let db = database(for: group)
            guard var share = try await db.record(for: shareRecordID) as? CKShare else {
                AppLogger.cloudKit.error("Fetched share record is not a CKShare")
                return .failed("Unable to load group share.")
            }

            if group.isOwnedByCurrentUser {
                share = (try? await upgradeShareToReadWriteIfNeeded(share, group: group)) ?? share
            }

            let participantRecordIDs = MessageRoutingHelper.recipientRecordIDs(
                from: share.participants,
                currentUserParticipant: share.currentUserParticipant,
                currentUserRecordID: currentUserID
            )

            guard !participantRecordIDs.isEmpty else {
                AppLogger.cloudKit.notice("No other accepted participants in group '\(groupName, privacy: .public)' yet; skipping upload")
                return .noOtherParticipants(groupName: groupName)
            }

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

            let records = try await buildEncryptedMessages(
                to: participantRecordIDs,
                in: group,
                targetScope: targetScope,
                with: mediaCapture
            )

            guard !records.isEmpty else {
                AppLogger.cloudKit.notice("No published encryption keys found for \(participantRecordIDs.count) recipient(s) in '\(groupName, privacy: .public)'")
                return .missingRecipientKeys(groupName: groupName, expectedCount: participantRecordIDs.count)
            }

            return .ready(OutgoingMessageBatch(records: records, databaseScope: targetScope, groupName: groupName))
        } catch {
            AppLogger.cloudKit.error("Failed preparing messages for group: \(error.localizedDescription, privacy: .public)")
            return .failed(error.localizedDescription)
        }
    }

    @discardableResult
    func sendMessages(_ batch: OutgoingMessageBatch) async -> SendUploadResult {
        guard !batch.records.isEmpty else {
            Current.outboxRecordsSubject.send(nil)
            return .sent(count: 0, groupName: batch.groupName)
        }

        defer {
            Current.outboxRecordsSubject.send(nil)
            cleanUpAssetFiles(for: batch.records)
        }

        let targetDatabase = database(with: batch.databaseScope)
        var savedCount = 0
        var firstError: Error?

        do {
            for chunk in batch.records.chunked(into: 50) {
                let result = try await targetDatabase.modifyRecords(
                    saving: chunk,
                    deleting: [],
                    savePolicy: .ifServerRecordUnchanged,
                    atomically: false
                )
                for (recordID, saveResult) in result.saveResults {
                    switch saveResult {
                    case .success:
                        savedCount += 1
                    case let .failure(error):
                        AppLogger.cloudKit.error("Failed saving message \(recordID.recordName, privacy: .public) to scope \(batch.databaseScope.rawValue): \(error.localizedDescription, privacy: .public)")
                        if firstError == nil {
                            firstError = error
                        }
                    }
                }
            }

            if savedCount > 0 {
                if !UserDefaults.standard.bool(forKey: Constant.databaseSubscriptionsCached) {
                    await subscribeToInbox()
                }
                return .sent(count: savedCount, groupName: batch.groupName)
            }

            return .failed(firstError?.localizedDescription ?? "Could not upload message to iCloud.")
        } catch {
            AppLogger.cloudKit.error("Failed uploading outbox messages: \(error.localizedDescription, privacy: .public)")
            return .failed(error.localizedDescription)
        }
    }

    @discardableResult
    func fetchUnreadMessages(silent: Bool = false) async -> UIBackgroundFetchResult {
        guard !Self.isFetchingUnreadMessages else { return .noData }
        Self.isFetchingUnreadMessages = true
        if !silent {
            Current.inboxURLsSubject.send(.fetching)
        }

        defer {
            Self.isFetchingUnreadMessages = false
            loadInbox()
        }

        do {
            let status = try await accountStatus()
            guard status == .available else { return .noData }

            let currentUserID = try await resolveUserRecordID()
            let myRecordName = currentUserID.recordName

            var candidates: [(record: CKRecord, scope: CKDatabase.Scope)] = []
            var seenRecordNames = Set<String>()

            // 1. Owned groups' SharedZone in privateCloudDatabase (messages from members → owner).
            do {
                let privateMessages = try await fetchAllRecordsInZone(
                    zoneID: sharedZoneID,
                    in: privateCloudDatabase,
                    recordType: .message
                )
                for record in privateMessages where MessageRoutingHelper.targetRecipientRecordName(for: record) == myRecordName {
                    if seenRecordNames.insert(record.recordID.recordName).inserted {
                        candidates.append((record, .private))
                    }
                }
            } catch let ckError as CKError where ckError.code == .zoneNotFound || ckError.code == .userDeletedZone {
                // No owned SharedZone yet; zero private-zone messages.
            } catch {
                AppLogger.cloudKit.error("Failed fetching private zone messages: \(error.localizedDescription, privacy: .public)")
            }

            // 2. All joined groups' zones in sharedCloudDatabase (messages from owner/members → member).
            do {
                let zones = try await sharedCloudDatabase.allRecordZones()
                for zone in zones {
                    do {
                        let sharedMessages = try await fetchAllRecordsInZone(
                            zoneID: zone.zoneID,
                            in: sharedCloudDatabase,
                            recordType: .message
                        )
                        for record in sharedMessages where MessageRoutingHelper.targetRecipientRecordName(for: record) == myRecordName {
                            if seenRecordNames.insert(record.recordID.recordName).inserted {
                                candidates.append((record, .shared))
                            }
                        }
                    } catch {
                        AppLogger.cloudKit.error("Failed fetching shared zone messages in \(zone.zoneID.zoneName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                    }
                }
            } catch {
                AppLogger.cloudKit.error("Failed listing shared zones for inbox: \(error.localizedDescription, privacy: .public)")
            }

            // 3. Backwards-compatible fallback check of publicCloudDatabase (ignored cleanly if unindexed).
            do {
                let recipientReference = CKRecord.Reference(recordID: currentUserID, action: .none)
                let predicate = NSPredicate(format: "recipient == %@", recipientReference)
                let query = CKQuery(recordType: .message, predicate: predicate)
                let publicMessages = try await fetchAllRecords(matching: query, in: publicCloudDatabase)
                for record in publicMessages {
                    if seenRecordNames.insert(record.recordID.recordName).inserted {
                        candidates.append((record, .public))
                    }
                }
            } catch where Self.isMissingSchemaOrIndexError(error) {
                // Expected on fresh containers without manual Public DB indexes; zone sync above handles all messages.
            } catch {
                AppLogger.cloudKit.notice("Public DB fallback message fetch skipped: \(error.localizedDescription, privacy: .public)")
            }

            guard !candidates.isEmpty else { return .noData }

            let processedStore = ProcessedMessageStore()
            var idsToDeleteByScope: [CKDatabase.Scope: [CKRecord.ID]] = [:]
            var newlyProcessedRecordNames = [String]()
            var decryptedNotifications = [String]()

            for (message, scope) in candidates {
                let recordName = message.recordID.recordName
                if processedStore.contains(recordName) {
                    idsToDeleteByScope[scope, default: []].append(message.recordID)
                    continue
                }

                guard let ciphertextAsset = message[MessageKey.ciphertext] as? CKAsset,
                      let ciphertextURL = ciphertextAsset.fileURL,
                      let ciphertextData = try? Data(contentsOf: ciphertextURL),

                      let signatureAsset = message[MessageKey.signature] as? CKAsset,
                      let signatureURL = signatureAsset.fileURL,
                      let signatureData = try? Data(contentsOf: signatureURL),

                      let ephemeralPublicKeyAsset = message[MessageKey.media] as? CKAsset,
                      let ephemeralPublicKeyURL = ephemeralPublicKeyAsset.fileURL,
                      let ephemeralPublicKeyData = try? Data(contentsOf: ephemeralPublicKeyURL),

                      let senderSigningKeyData = message[MessageKey.senderSigningKey] as? Data,
                      let senderSigningKey = try? Curve25519.Signing.PublicKey(rawRepresentation: senderSigningKeyData) else {
                    AppLogger.cloudKit.error("Malformed encrypted message record \(recordName, privacy: .public)")
                    continue
                }

                let sealedMessage = SealedMessage(
                    ephemeralPublicKeyData: ephemeralPublicKeyData,
                    ciphertextData: ciphertextData,
                    signatureData: signatureData
                )

                let savedURL = await decrypt(
                    sealed: sealedMessage,
                    publicKey: senderSigningKey,
                    creationDate: message.creationDate ?? Date()
                )

                if savedURL != nil {
                    let bannerTitle = (message[MessageKey.notification] as? String) ?? "New Tap"
                    decryptedNotifications.append(bannerTitle)
                    idsToDeleteByScope[scope, default: []].append(message.recordID)
                    newlyProcessedRecordNames.append(recordName)
                }
            }

            processedStore.markProcessed(newlyProcessedRecordNames)

            for (scope, recordIDs) in idsToDeleteByScope where !recordIDs.isEmpty {
                do {
                    _ = try await database(with: scope).modifyRecords(
                        saving: [],
                        deleting: recordIDs,
                        atomically: false
                    )
                } catch {
                    AppLogger.cloudKit.notice("Unable to delete delivered messages from scope \(scope.rawValue) (deduped locally): \(error.localizedDescription, privacy: .public)")
                }
            }

            if !decryptedNotifications.isEmpty, UIApplication.shared.applicationState != .active {
                postLocalNotification(for: decryptedNotifications)
            }

            return decryptedNotifications.isEmpty ? .noData : .newData
        } catch {
            AppLogger.cloudKit.error("Failed fetching unread messages: \(error.localizedDescription, privacy: .public)")
            return .failed
        }
    }

    func loadInbox() {
        do {
            if !FileManager.default.fileExists(atPath: URL.inboxURL.path) {
                try FileManager.default.createDirectory(at: URL.inboxURL, withIntermediateDirectories: true)
            }
            let messageURLs = try FileManager.default
                .contentsOfDirectory(at: URL.inboxURL,
                                     includingPropertiesForKeys: [.isRegularFileKey],
                                     options: [.skipsHiddenFiles])
                .filter { url in
                    (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) ?? true
                }
                .sorted { $0.lastPathComponent > $1.lastPathComponent }
            Current.inboxURLsSubject.send(.completedFetching(messageURLs))
        } catch {
            AppLogger.fileManager.error("Failed reading inbox directory: \(error.localizedDescription, privacy: .public)")
            Current.inboxURLsSubject.send(.completedFetching([]))
        }
    }

    /// Subscribes to both Private and Shared CloudKit database changes via `CKDatabaseSubscription`
    /// (requires zero CloudKit Console queryable indexes and delivers instant push wakeups).
    func subscribeToInbox(forceRefresh: Bool = false) async {
        do {
            let status = try await accountStatus()
            guard status == .available else { return }

            if !forceRefresh && UserDefaults.standard.bool(forKey: Constant.databaseSubscriptionsCached) {
                return
            }

            let silentInfo = CKSubscription.NotificationInfo()
            silentInfo.shouldSendContentAvailable = true

            let privateSub = CKDatabaseSubscription(subscriptionID: Self.privateDBSubscriptionID)
            privateSub.notificationInfo = silentInfo

            let sharedSub = CKDatabaseSubscription(subscriptionID: Self.sharedDBSubscriptionID)
            sharedSub.notificationInfo = silentInfo

            _ = try await privateCloudDatabase.modifySubscriptions(saving: [privateSub], deleting: [])
            _ = try await sharedCloudDatabase.modifySubscriptions(saving: [sharedSub], deleting: [])

            UserDefaults.standard.set(true, forKey: Constant.databaseSubscriptionsCached)
        } catch {
            AppLogger.cloudKit.error("Failed subscribing to database changes: \(error.localizedDescription, privacy: .public)")
        }
    }

    func removeAllSubscriptions() async {
        for db in [privateCloudDatabase, sharedCloudDatabase, publicCloudDatabase] {
            do {
                let subscriptions = try await db.allSubscriptions()
                for subscription in subscriptions {
                    _ = try await db.deleteSubscription(withID: subscription.subscriptionID)
                }
            } catch {
                AppLogger.cloudKit.error("Failed removing subscriptions: \(error.localizedDescription, privacy: .public)")
            }
        }
        UserDefaults.standard.removeObject(forKey: Constant.databaseSubscriptionsCached)
        UserDefaults.standard.removeObject(forKey: Constant.messagePublicSubscriptionCached)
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

    func cleanUpAssetFiles(for records: [CKRecord]) {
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

    private func postLocalNotification(for titles: [String]) {
        let content = UNMutableNotificationContent()
        content.title = titles.count == 1 ? titles[0] : "\(titles.count) New Taps"
        content.body = "Tap to view in TapSnap."
        content.sound = .default
        let request = UNNotificationRequest(
            identifier: "tapsnap-inbox-\(UUID().uuidString)",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request)
    }

    private func buildEncryptedMessages(to participantRecordIDs: [CKRecord.ID],
                                        in group: CKRecord,
                                        targetScope: CKDatabase.Scope,
                                        with mediaCapture: MediaCapture) async throws -> [CKRecord] {
        let store = GenericPasswordStore()
        var pvSigning: Curve25519.Signing.PrivateKey? = try? store.readKey(account: Constant.privateSigningKey)
        var pkSigning: Curve25519.Signing.PublicKey? = try? store.readKey(account: Constant.publicSigningKey)

        if pvSigning == nil || pkSigning == nil {
            await bootstrapKeys(reset: false)
            pvSigning = try? store.readKey(account: Constant.privateSigningKey)
            pkSigning = pvSigning?.publicKey
        }

        guard let signingPrivateKey = pvSigning, let signingPublicKey = pkSigning else {
            throw CloudKitSyncError.missingSigningKeys
        }

        let mediaURL: URL
        switch mediaCapture {
        case let .movie(url), let .photo(url):
            mediaURL = url
        }
        let mediaData = try Data(contentsOf: mediaURL)

        // 1. Direct batch lookup by deterministic PublicKey record IDs (no CloudKit queryable indexes needed).
        let deterministicIDMap = Dictionary(uniqueKeysWithValues: participantRecordIDs.map {
            (Self.publicKeyRecordID(for: $0), $0)
        })
        let directRecords = try await fetchRecordsIfPresent(
            for: Array(deterministicIDMap.keys),
            in: publicCloudDatabase
        )

        var fetchedPublicKeys = Array(directRecords.values)
        var resolvedParticipantIDs = Set<CKRecord.ID>()
        for (publicKeyID, _) in directRecords {
            if let userID = deterministicIDMap[publicKeyID] {
                resolvedParticipantIDs.insert(userID)
            }
        }

        // 2. Fallback query only for participants without a deterministic PublicKey record.
        let missingRefs = participantRecordIDs
            .filter { !resolvedParticipantIDs.contains($0) }
            .map { CKRecord.Reference(recordID: $0, action: .none) }
        if !missingRefs.isEmpty {
            do {
                for chunk in missingRefs.chunked(into: 100) {
                    let predicate = NSPredicate(format: "creator IN %@", chunk)
                    let query = CKQuery(recordType: .publicKey, predicate: predicate)
                    let records = try await fetchAllRecords(matching: query, in: publicCloudDatabase)
                    fetchedPublicKeys.append(contentsOf: records)
                }
            } catch where Self.isMissingSchemaOrIndexError(error) {
                AppLogger.cloudKit.notice("Skipping legacy PublicKey query on unindexed schema: \(error.localizedDescription, privacy: .public)")
            }
        }

        let publicKeys = MessageRoutingHelper.latestPublicKeyRecordsByCreator(fetchedPublicKeys)
        let senderUsername = currentSenderDisplayName()
        let pki = PublicKeyCryptography()

        var outgoingRecords = [CKRecord]()
        for publicKeyRecord in publicKeys {
            guard let bytes = publicKeyRecord[CryptoKey.encryption] as? Data,
                  let pkEncryption = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: bytes),
                  let recipientReference = publicKeyRecord[CryptoKey.creator] as? CKRecord.Reference else {
                continue
            }

            do {
                let sealed = URL.sealedURL
                let sealedMessage = try pki.encrypt(mediaData, to: pkEncryption, signedBy: signingPrivateKey)

                try sealedMessage.ephemeralPublicKeyData.write(to: sealed.ephemeralPublicKeyURL, options: .atomic)
                try sealedMessage.ciphertextData.write(to: sealed.ciphertextURL, options: .atomic)
                try sealedMessage.signatureData.write(to: sealed.signatureURL, options: .atomic)

                let record: CKRecord
                if targetScope == .private || targetScope == .shared {
                    let messageID = CKRecord.ID(recordName: UUID().uuidString, zoneID: group.recordID.zoneID)
                    record = CKRecord(recordType: .message, recordID: messageID)
                    // Attach to the group share hierarchy so all group participants can sync & clean up in-zone.
                    record.setParent(group)
                } else {
                    record = CKRecord(recordType: .message)
                    record[MessageKey.recipient] = recipientReference
                }

                switch mediaCapture {
                case .movie:
                    record[MessageKey.notification] = L10n.videoFrom(senderUsername)
                case .photo:
                    record[MessageKey.notification] = L10n.photoFrom(senderUsername)
                }

                record[MessageKey.senderSigningKey] = signingPublicKey.rawRepresentation
                record[MessageKey.media] = CKAsset(fileURL: sealed.ephemeralPublicKeyURL)
                record[MessageKey.ciphertext] = CKAsset(fileURL: sealed.ciphertextURL)
                record[MessageKey.signature] = CKAsset(fileURL: sealed.signatureURL)
                record[MessageKey.recipientRecordName] = recipientReference.recordID.recordName

                outgoingRecords.append(record)
            } catch {
                AppLogger.cryptoKit.error("Failed encrypting message for recipient: \(error.localizedDescription, privacy: .public)")
            }
        }

        return outgoingRecords
    }

    private func currentSenderDisplayName() -> String {
        if let data = UserDefaults.standard.data(forKey: Constant.userAccount),
           let userRecord = try? CKRecord.unarchive(data: data),
           let username = userRecord[UserAliasKey.name] as? String, !username.isEmpty {
            return username
        }
        if let stored = UserDefaults.standard.string(forKey: Constant.currentUserName), !stored.isEmpty {
            return stored
        }
        return "TapSnap"
    }
}
