// CKContainer+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import CryptoKit
import os

/// Foregrounding, a push and accepting a share can coincide. Join the current
/// read and batch changes that arrived during it into one more pass.
@MainActor
final class RefreshCoordinator {
    private var active: Task<Void, Never>?
    private var pending: (@MainActor () async -> Void)?
    var hasPendingRefresh: Bool { pending != nil }

    func request(afterChange: Bool = false,
                 work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        if let active {
            if afterChange { pending = work }
            return active
        }
        let task = Task {
            defer { active = nil }
            await work()
            while let next = pending {
                pending = nil
                await next()
            }
        }
        active = task
        return task
    }

    func cancelAndReset() {
        pending = nil
        active?.cancel()
        active = nil
    }
}

nonisolated struct ZoneChangeSnapshot: Sendable {
    let records: [CKRecord]
    let tokenData: Data
}

actor ZoneChangeSerializer {
    private var runningKeys = Set<String>()
    private var waiters = [String: [CheckedContinuation<Void, Never>]]()

    func acquire(_ key: String) async {
        if runningKeys.contains(key) {
            await withCheckedContinuation { continuation in
                waiters[key, default: []].append(continuation)
            }
        } else {
            runningKeys.insert(key)
        }
    }

    func release(_ key: String) {
        if var queue = waiters[key], !queue.isEmpty {
            let next = queue.removeFirst()
            if queue.isEmpty {
                waiters.removeValue(forKey: key)
            } else {
                waiters[key] = queue
            }
            next.resume()
        } else {
            runningKeys.remove(key)
        }
    }
}

nonisolated struct ZoneChangeStore: Sendable {
    let root: URL
    let key: String

    init(root: URL, key: String) {
        self.root = root
        self.key = key
    }

    static func make(zoneID: CKRecordZone.ID, in database: CKDatabase,
                     recordType: CKRecord.RecordType, including additionalTypes: Set<CKRecord.RecordType>,
                     desiredKeys: [CKRecord.FieldKey], account: AccountScope) -> Self {
        let configuration = [
            account.recordName, String(database.databaseScope.rawValue), zoneID.ownerName, zoneID.zoneName,
            recordType, additionalTypes.sorted().joined(separator: ","), desiredKeys.sorted().joined(separator: ","),
        ].joined(separator: "|")
        let key = SHA256.hash(data: Data(configuration.utf8)).map { String(format: "%02x", $0) }.joined()
        let root = URL.applicationSupportDirectory.appendingPathComponent("CloudKitZoneChanges", isDirectory: true)
        return Self(root: root, key: key)
    }

    private var directory: URL { root.appendingPathComponent(key, isDirectory: true) }
    private var snapshotURL: URL { directory.appendingPathComponent("snapshot") }
    private var recordsURL: URL { directory.appendingPathComponent("records") }
    private var tokenURL: URL { directory.appendingPathComponent("token") }
    var serializationKey: String { directory.path }

    func load() -> ZoneChangeSnapshot? {
        if let data = try? Data(contentsOf: snapshotURL) {
            guard let archive = try? NSKeyedUnarchiver.unarchivedObject(
                ofClasses: [NSDictionary.self, NSString.self, NSArray.self, CKRecord.self, NSData.self],
                from: data
            ) as? [String: Any],
                let records = archive["records"] as? [CKRecord],
                let tokenData = archive["token"] as? Data,
                !tokenData.isEmpty else { return nil }
            return ZoneChangeSnapshot(records: records, tokenData: tokenData)
        }
        // Legacy two-file format: only valid when BOTH records and a non-empty token are readable.
        guard let data = try? Data(contentsOf: recordsURL),
              let tokenData = try? Data(contentsOf: tokenURL),
              !tokenData.isEmpty,
              let records = try? NSKeyedUnarchiver.unarchivedObject(
                ofClasses: [NSArray.self, CKRecord.self], from: data
              ) as? [CKRecord] else { return nil }
        return ZoneChangeSnapshot(records: records, tokenData: tokenData)
    }

    func save(records: [CKRecord], tokenData: Data) throws {
        guard !tokenData.isEmpty else { throw CocoaError(.fileWriteUnknown) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var localDirectory = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? localDirectory.setResourceValues(values)
        let payload: NSDictionary = ["records": records, "token": tokenData]
        let archived = try NSKeyedArchiver.archivedData(withRootObject: payload, requiringSecureCoding: true)
        try archived.write(to: snapshotURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        try? FileManager.default.removeItem(at: recordsURL)
        try? FileManager.default.removeItem(at: tokenURL)
    }

    func clear() {
        try? FileManager.default.removeItem(at: directory)
    }
}

/// One page of `recordZoneChanges`, with the change token archived so the paging logic can be tested.
nonisolated struct ZoneChangePage {
    var modifications: [(CKRecord.ID, Result<CKRecord, Error>)]
    var deletions: [CKRecord.ID]
    var tokenData: Data?
    var moreComing: Bool
}

nonisolated struct QueryPage<Cursor> {
    var results: [Result<CKRecord, Error>]
    var cursor: Cursor?
}

/// Records read by a zone or query scan. `isComplete` is false when any record or page failed.
nonisolated struct RecordScan {
    let records: [CKRecord]
    let isComplete: Bool
}

nonisolated enum WallClock {
    static func isDue(_ timestamp: TimeInterval?, now: TimeInterval, interval: TimeInterval) -> Bool {
        guard let timestamp, timestamp > 0, timestamp <= now else { return true }
        return now - timestamp >= interval
    }

    static func elapsed(since timestamp: TimeInterval, now: TimeInterval) -> TimeInterval {
        max(0, now - timestamp)
    }
}

nonisolated enum CloudKitSyncError: Error, Equatable, LocalizedError, Sendable {
    case accountUnavailable(CKAccountStatus)
    case missingUserRecordID
    case missingShareReference
    case missingShareURL
    case shareLinkNotPublic
    case readOnlyGroup
    case missingSigningKeys
    case missingEncryptionKey
    case noRecipientsInGroup
    case incompleteLocalIdentity
    case identityPublicationMismatch
    case invalidRecordOwnership
    case remoteIdentityChanged
    case identityActiveOnAnotherDevice

    var errorDescription: String? {
        switch self {
        case let .accountUnavailable(status):
            switch status {
            case .noAccount:
                return "No iCloud account is signed in on this device. Sign in to iCloud in Settings, then try again."
            case .restricted:
                return "iCloud access is restricted on this device."
            case .couldNotDetermine, .temporarilyUnavailable:
                return "iCloud is temporarily unavailable. Please try again."
            case .available:
                return nil
            @unknown default:
                return "Unable to verify iCloud account status."
            }
        case .missingUserRecordID:
            return "Unable to determine the current iCloud user record ID."
        case .missingShareReference:
            return "This group does not have an associated CloudKit share."
        case .missingShareURL:
            return "Could not generate an iCloud share link for this group."
        case .shareLinkNotPublic:
            return "This group’s iCloud share is private. Enable public link sharing to share an open invite link."
        case .readOnlyGroup:
            return "This group is read-only. Ask the group owner to allow sending flashes."
        case .missingSigningKeys:
            return "Local signing keys are unavailable."
        case .missingEncryptionKey:
            return "Local encryption key is unavailable."
        case .noRecipientsInGroup:
            return "There are no other participants in this group yet."
        case .incompleteLocalIdentity:
            return "The saved identity is incomplete. Keep the current keys and retry after unlocking this device."
        case .identityPublicationMismatch:
            return "iCloud did not preserve the identity update. The previous local keys are still active."
        case .invalidRecordOwnership:
            return "The CloudKit identity record belongs to a different account."
        case .remoteIdentityChanged:
            return "This account’s identity changed on another device. Review the change before rotating keys again."
        case .identityActiveOnAnotherDevice:
            return "Flashpaper is now set up on another device with this iCloud account. Use this device to send from it again."
        }
    }
}

nonisolated extension CKContainer {
    static let flashpaperContainerIdentifier = "iCloud.com.joeblau.flashpaper"

    static var flashpaper: CKContainer {
        CKContainer(identifier: flashpaperContainerIdentifier)
    }

    static var privateKeyRecordID: CKRecord.ID {
        CKRecord.ID(recordName: "flashpaper-private-key")
    }

    static func userAliasRecordID(for userRecordID: CKRecord.ID) -> CKRecord.ID {
        CKRecord.ID(recordName: "flashpaper-user-\(userRecordID.recordName)")
    }

    static func publicKeyRecordID(for userRecordID: CKRecord.ID) -> CKRecord.ID {
        CKRecord.ID(recordName: "flashpaper-public-key-\(userRecordID.recordName)")
    }

    /// Returns `true` when CloudKit Production rejects a save because a newly introduced optional
    /// field (e.g. `cryptoVersion` or `previousSigning`) has not yet been deployed from Development
    /// to Production in CloudKit Dashboard.
    static func isProductionSchemaFieldError(_ error: Error) -> Bool {
        guard let ckError = error as? CKError else { return false }
        switch ckError.code {
        case .serverRejectedRequest, .invalidArguments:
            return true
        case .partialFailure:
            if let partials = ckError.userInfo[CKPartialErrorsByItemIDKey] as? [AnyHashable: Error] {
                return partials.values.contains { isProductionSchemaFieldError($0) }
            }
            return false
        default:
            return false
        }
    }
}

nonisolated extension CKRecord {
    /// Verifies record creator ownership in CloudKit public databases.
    /// For records created by the currently signed-in iCloud user, CloudKit populates
    /// `creatorUserRecordID` with `CKCurrentUserDefaultName` (`"__defaultOwner__"`),
    /// while records created by other users carry their concrete `"_..."` user record name.
    func isCreatedBy(_ expectedUserID: CKRecord.ID, currentUserID: CKRecord.ID? = nil) -> Bool {
        Self.matchesCreatorRecordName(
            creatorUserRecordID?.recordName,
            expectedUserID: expectedUserID,
            currentUserID: currentUserID
        )
    }

    static func matchesCreatorRecordName(_ creatorRecordName: String?,
                                         expectedUserID: CKRecord.ID,
                                         currentUserID: CKRecord.ID? = nil) -> Bool {
        guard let creatorRecordName else { return false }
        if creatorRecordName == expectedUserID.recordName {
            return true
        }
        if creatorRecordName == CKCurrentUserDefaultName,
           let currentUserID,
           expectedUserID.recordName == currentUserID.recordName {
            return true
        }
        return false
    }
}

nonisolated extension CKContainer {

    /// Returns `true` when CloudKit reports a record type or queryable index has not been created yet
    /// (common on a brand-new CloudKit Development container before records/indexes exist).
    static func isMissingSchemaOrIndexError(_ error: Error) -> Bool {
        guard let ckError = error as? CKError else { return false }
        switch ckError.code {
        case .unknownItem, .invalidArguments:
            return true
        default:
            return false
        }
    }

    var sharedZoneID: CKRecordZone.ID {
        CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
    }

    func database(for group: CKRecord) -> CKDatabase {
        group.isOwnedByCurrentUser ? privateCloudDatabase : sharedCloudDatabase
    }

    func no(error: Error?) -> Bool {
        if let error {
            AppLogger.cloudKit.error("\(error.localizedDescription, privacy: .public)")
            return false
        }
        return true
    }

    func ensureSharedZoneExists() async throws {
        do {
            _ = try await privateCloudDatabase.recordZone(for: sharedZoneID)
        } catch let ckError as CKError where ckError.code == .zoneNotFound || ckError.code == .userDeletedZone {
            let sharedZone = CKRecordZone(zoneID: sharedZoneID)
            _ = try await privateCloudDatabase.save(sharedZone)
        }
    }

    static func cachedUserRecordID(defaults: UserDefaults = .standard) -> CKRecord.ID? {
        AccountScope.current(defaults: defaults).map { CKRecord.ID(recordName: $0.recordName) }
    }

    func resolveUserRecordID() async throws -> CKRecord.ID {
        if let cached = Self.cachedUserRecordID() { return cached }

        let recordID = try await userRecordID()
        UserDefaults.standard.set(recordID.recordName, forKey: Constant.currentUserRecordName)
        return recordID
    }

    func currentUserReference() async throws -> CKRecord.Reference {
        let recordID = try await resolveUserRecordID()
        return CKRecord.Reference(recordID: recordID, action: .none)
    }

    /// Verifies that the live iCloud account matches `AccountScope.current()`.
    /// Clears the local session on `.noAccount`/`.restricted`/`.notAuthenticated` and triggers
    /// `handleAccountChange()` on account mismatch so stale cross-account CloudKit I/O never runs.
    func verifiedLiveAccountScope() async throws -> (userID: CKRecord.ID, scope: AccountScope) {
        let status = try await accountStatus()
        guard status == .available else {
            if status == .noAccount || status == .restricted {
                Task { @MainActor in await Self.clearAccountSession() }
            }
            throw CloudKitSyncError.accountUnavailable(status)
        }
        let liveID: CKRecord.ID
        do {
            liveID = try await userRecordID()
        } catch let error as CKError where error.code == .notAuthenticated {
            Task { @MainActor in await Self.clearAccountSession() }
            throw error
        }
        guard let scope = AccountScope.current(), scope.recordName == liveID.recordName else {
            Task { @MainActor in await self.handleAccountChange() }
            throw CloudKitSyncError.remoteIdentityChanged
        }
        return (liveID, scope)
    }

    /// Fetches a single record by deterministic ID without requiring any CloudKit queryable indexes.
    /// Returns `nil` when the record does not exist yet (`.unknownItem`), and rethrows real failures.
    func fetchRecordIfExists(for recordID: CKRecord.ID, in database: CKDatabase) async throws -> CKRecord? {
        do {
            return try await database.record(for: recordID)
        } catch let ckError as CKError where ckError.code == .unknownItem {
            return nil
        }
    }

    static let maximumMediaBytes = 64 * 1024 * 1024

    static func readAssetData(at url: URL, maximumBytes: Int = maximumMediaBytes) throws -> Data {
        if let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size > maximumBytes {
            throw CocoaError(.fileReadTooLarge)
        }
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        guard data.count <= maximumBytes else { throw CocoaError(.fileReadTooLarge) }
        return data
    }

    /// Batch-fetches records by deterministic IDs without requiring any CloudKit queryable indexes.
    func fetchRecordsIfPresent(for recordIDs: [CKRecord.ID], in database: CKDatabase) async throws -> [CKRecord.ID: CKRecord] {
        try await Self.collectRecords(for: recordIDs) { chunk in
            try await database.records(for: chunk)
        }
    }

    /// A failed 100-record chunk is logged and skipped. Records found in other chunks are kept.
    static func collectRecords(for recordIDs: [CKRecord.ID], chunkSize: Int = 100,
                               fetch: ([CKRecord.ID]) async throws -> [CKRecord.ID: Result<CKRecord, Error>])
        async throws -> [CKRecord.ID: CKRecord] {
        guard !recordIDs.isEmpty else { return [:] }
        var found = [CKRecord.ID: CKRecord]()
        for chunk in recordIDs.chunked(into: chunkSize) {
            do {
                let results = try await fetch(chunk)
                for (recordID, result) in results {
                    switch result {
                    case let .success(record):
                        found[recordID] = record
                    case let .failure(error):
                        if !Self.isMissingSchemaOrIndexError(error) {
                            AppLogger.cloudKit.error("Failed fetching record \(recordID.recordName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                        }
                    }
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                AppLogger.cloudKit.error("Failed fetching record batch: \(error.localizedDescription, privacy: .public)")
            }
        }
        return found
    }

    private static let zoneChangeSerializer = ZoneChangeSerializer()

    /// Fetches all records of `recordType` in a custom/shared zone via `recordZoneChanges`,
    /// which requires no CloudKit queryable indexes on `recordName` or custom fields.
    func fetchAllRecordsInZone(zoneID: CKRecordZone.ID,
                               in database: CKDatabase,
                               recordType: CKRecord.RecordType,
                               including additionalTypes: Set<CKRecord.RecordType> = [],
                               desiredKeys: [CKRecord.FieldKey],
                               account: AccountScope,
                               allowsPartialRecordFailures: Bool = true) async throws -> [CKRecord] {
        try await scanZone(zoneID: zoneID, in: database, recordType: recordType, including: additionalTypes,
                           desiredKeys: desiredKeys, account: account,
                           allowsPartialRecordFailures: allowsPartialRecordFailures).records
    }

    /// Like `fetchAllRecordsInZone`, and also reports whether every record in the zone was read.
    func scanZone(zoneID: CKRecordZone.ID,
                  in database: CKDatabase,
                  recordType: CKRecord.RecordType,
                  including additionalTypes: Set<CKRecord.RecordType> = [],
                  desiredKeys: [CKRecord.FieldKey],
                  account: AccountScope,
                  allowsPartialRecordFailures: Bool = true) async throws -> RecordScan {
        let store = ZoneChangeStore.make(
            zoneID: zoneID, in: database, recordType: recordType,
            including: additionalTypes, desiredKeys: desiredKeys, account: account
        )
        return try await Self.collectZoneChanges(
            store: store,
            recordTypes: additionalTypes.union([recordType]),
            failsOnRecordError: recordType == .group || !allowsPartialRecordFailures,
            isValidToken: { data in
                (try? NSKeyedUnarchiver.unarchivedObject(ofClass: CKServerChangeToken.self, from: data)) != nil
            },
            canSave: {
                guard AccountScope.current() == account else { return false }
                return (try? await self.userRecordID().recordName) == account.recordName
            },
            fetchPage: { tokenData in
                let token = try tokenData.flatMap {
                    try NSKeyedUnarchiver.unarchivedObject(ofClass: CKServerChangeToken.self, from: $0)
                }
                let page = try await database.recordZoneChanges(inZoneWith: zoneID, since: token, desiredKeys: desiredKeys)
                return ZoneChangePage(
                    modifications: page.modificationResultsByID.map { ($0.key, $0.value.map(\.record)) },
                    deletions: page.deletions.map(\.recordID),
                    tokenData: try NSKeyedArchiver.archivedData(withRootObject: page.changeToken, requiringSecureCoding: true),
                    moreComing: page.moreComing
                )
            }
        )
    }

    /// Applies zone change pages over the persisted snapshot. A per-record failure keeps the records
    /// that did load but leaves the saved checkpoint unchanged, so the next scan replays the gap.
    static func collectZoneChanges(store: ZoneChangeStore,
                                   recordTypes: Set<CKRecord.RecordType>,
                                   failsOnRecordError: Bool,
                                   isValidToken: (Data) -> Bool,
                                   canSave: () async -> Bool = { true },
                                   fetchPage: (Data?) async throws -> ZoneChangePage) async throws -> RecordScan {
        let serializationKey = store.serializationKey
        await zoneChangeSerializer.acquire(serializationKey)
        do {
            var snapshot = store.load()
            if let current = snapshot, !isValidToken(current.tokenData) { snapshot = nil }
            if snapshot == nil { store.clear() }
            var retriedExpiredToken = false

            while true {
                var recordsByID = Dictionary((snapshot?.records ?? []).map { ($0.recordID, $0) }) { _, latest in latest }
                var activeToken = snapshot?.tokenData
                var hasPartialFailure = false
                do {
                    while true {
                        try Task.checkCancellation()
                        let page = try await fetchPage(activeToken)
                        for (_, modification) in page.modifications {
                            switch modification {
                            case let .success(record):
                                if recordTypes.contains(record.recordType) {
                                    recordsByID[record.recordID] = record
                                }
                            case let .failure(error):
                                if failsOnRecordError { throw error }
                                hasPartialFailure = true
                                AppLogger.cloudKit.error("Zone change fetch failed: \(error.localizedDescription, privacy: .public)")
                            }
                        }
                        for deletion in page.deletions {
                            recordsByID.removeValue(forKey: deletion)
                        }
                        activeToken = page.tokenData
                        if !page.moreComing { break }
                    }

                    if !hasPartialFailure {
                        if let token = activeToken, isValidToken(token), await canSave() {
                            do {
                                try store.save(records: Array(recordsByID.values), tokenData: token)
                            } catch {
                                AppLogger.cloudKit.notice("Zone change checkpoint could not be saved; the next scan will replay")
                            }
                        } else if activeToken == nil {
                            store.clear()
                        }
                    }
                    await zoneChangeSerializer.release(serializationKey)
                    return RecordScan(records: Array(recordsByID.values), isComplete: !hasPartialFailure)
                } catch let error as CKError where error.code == .changeTokenExpired && !retriedExpiredToken {
                    retriedExpiredToken = true
                    snapshot = nil
                    store.clear()
                }
            }
        } catch {
            await zoneChangeSerializer.release(serializationKey)
            throw error
        }
    }

    func fetchAllRecords(matching query: CKQuery,
                         in database: CKDatabase,
                         zoneID: CKRecordZone.ID? = nil,
                         desiredKeys: [CKRecord.FieldKey]? = nil,
                         allowsPartialPageFailure: Bool = false) async throws -> [CKRecord] {
        try await scanQuery(matching: query, in: database, zoneID: zoneID, desiredKeys: desiredKeys,
                            allowsPartialPageFailure: allowsPartialPageFailure).records
    }

    /// Like `fetchAllRecords`, and also reports whether every matching record was read.
    func scanQuery(matching query: CKQuery,
                   in database: CKDatabase,
                   zoneID: CKRecordZone.ID? = nil,
                   desiredKeys: [CKRecord.FieldKey]? = nil,
                   allowsPartialPageFailure: Bool = false) async throws -> RecordScan {
        try await Self.collectQueryPages(allowsPartialPageFailure: allowsPartialPageFailure, first: {
            let page = try await database.records(
                matching: query,
                inZoneWith: zoneID,
                desiredKeys: desiredKeys,
                resultsLimit: CKQueryOperation.maximumResults
            )
            return QueryPage(results: page.matchResults.map(\.1), cursor: page.queryCursor)
        }, next: { cursor in
            let page = try await database.records(
                continuingMatchFrom: cursor,
                desiredKeys: desiredKeys,
                resultsLimit: CKQueryOperation.maximumResults
            )
            return QueryPage(results: page.matchResults.map(\.1), cursor: page.queryCursor)
        })
    }

    /// Collects every query page. A failed continuation rethrows unless `allowsPartialPageFailure`
    /// is set, in which case the earlier pages are returned and the scan is marked incomplete.
    static func collectQueryPages<Cursor>(allowsPartialPageFailure: Bool,
                                          first: () async throws -> QueryPage<Cursor>,
                                          next: (Cursor) async throws -> QueryPage<Cursor>) async throws -> RecordScan {
        var collected = [CKRecord]()
        var isComplete = true
        func append(_ results: [Result<CKRecord, Error>]) {
            for result in results {
                switch result {
                case let .success(record):
                    collected.append(record)
                case let .failure(error):
                    isComplete = false
                    AppLogger.cloudKit.error("Record match failed: \(error.localizedDescription, privacy: .public)")
                }
            }
        }

        let firstPage = try await first()
        append(firstPage.results)
        var cursor = firstPage.cursor
        while let activeCursor = cursor {
            do {
                let page = try await next(activeCursor)
                append(page.results)
                cursor = page.cursor
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                if !allowsPartialPageFailure { throw error }
                AppLogger.cloudKit.error("Record continuation failed; keeping earlier matches: \(error.localizedDescription, privacy: .public)")
                isComplete = false
                break
            }
        }
        return RecordScan(records: collected, isComplete: isComplete)
    }
}
