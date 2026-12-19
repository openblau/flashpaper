// CKContainer+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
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
}

nonisolated enum CloudKitSyncError: Error, LocalizedError, Sendable {
    case accountUnavailable(CKAccountStatus)
    case missingUserRecordID
    case missingShareReference
    case missingShareURL
    case missingSigningKeys
    case missingEncryptionKey
    case noRecipientsInGroup
    case incompleteLocalIdentity
    case identityPublicationMismatch
    case invalidRecordOwnership
    case remoteIdentityChanged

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

    func resolveUserRecordID() async throws -> CKRecord.ID {
        if let cachedName = UserDefaults.standard.string(forKey: Constant.currentUserRecordName),
           !cachedName.isEmpty {
            return CKRecord.ID(recordName: cachedName)
        }

        let recordID = try await userRecordID()
        UserDefaults.standard.set(recordID.recordName, forKey: Constant.currentUserRecordName)
        return recordID
    }

    func currentUserReference() async throws -> CKRecord.Reference {
        let recordID = try await resolveUserRecordID()
        return CKRecord.Reference(recordID: recordID, action: .none)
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

    /// Batch-fetches records by deterministic IDs without requiring any CloudKit queryable indexes.
    func fetchRecordsIfPresent(for recordIDs: [CKRecord.ID], in database: CKDatabase) async throws -> [CKRecord.ID: CKRecord] {
        guard !recordIDs.isEmpty else { return [:] }
        var found = [CKRecord.ID: CKRecord]()
        for chunk in recordIDs.chunked(into: 100) {
            let results = try await database.records(for: chunk)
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
        }
        return found
    }

    /// Fetches all records of `recordType` in a custom/shared zone via `recordZoneChanges`,
    /// which requires no CloudKit queryable indexes on `recordName` or custom fields.
    func fetchAllRecordsInZone(zoneID: CKRecordZone.ID,
                               in database: CKDatabase,
                               recordType: CKRecord.RecordType,
                               including additionalTypes: Set<CKRecord.RecordType> = [],
                               desiredKeys: [CKRecord.FieldKey]) async throws -> [CKRecord] {
        var recordsByID = [CKRecord.ID: CKRecord]()
        var token: CKServerChangeToken?

        while true {
            try Task.checkCancellation()
            let page = try await database.recordZoneChanges(inZoneWith: zoneID, since: token, desiredKeys: desiredKeys)
            for (_, modification) in page.modificationResultsByID {
                switch modification {
                case let .success(change):
                    if change.record.recordType == recordType || additionalTypes.contains(change.record.recordType) {
                        recordsByID[change.record.recordID] = change.record
                    }
                case let .failure(error):
                    // A partial group list must not evict working camera tiles.
                    if recordType == .group { throw error }
                    AppLogger.cloudKit.error("Zone change fetch failed: \(error.localizedDescription, privacy: .public)")
                }
            }
            for deletion in page.deletions {
                recordsByID.removeValue(forKey: deletion.recordID)
            }
            token = page.changeToken
            if !page.moreComing {
                break
            }
        }

        return Array(recordsByID.values)
    }

    func fetchAllRecords(matching query: CKQuery,
                         in database: CKDatabase,
                         zoneID: CKRecordZone.ID? = nil,
                         desiredKeys: [CKRecord.FieldKey]? = nil) async throws -> [CKRecord] {
        var collected = [CKRecord]()
        let firstPage = try await database.records(
            matching: query,
            inZoneWith: zoneID,
            desiredKeys: desiredKeys,
            resultsLimit: CKQueryOperation.maximumResults
        )

        for (_, result) in firstPage.matchResults {
            switch result {
            case let .success(record):
                collected.append(record)
            case let .failure(error):
                AppLogger.cloudKit.error("Record match failed: \(error.localizedDescription, privacy: .public)")
            }
        }

        var cursor = firstPage.queryCursor
        while let activeCursor = cursor {
            let page = try await database.records(
                continuingMatchFrom: activeCursor,
                desiredKeys: desiredKeys,
                resultsLimit: CKQueryOperation.maximumResults
            )
            for (_, result) in page.matchResults {
                switch result {
                case let .success(record):
                    collected.append(record)
                case let .failure(error):
                    AppLogger.cloudKit.error("Record continuation match failed: \(error.localizedDescription, privacy: .public)")
                }
            }
            cursor = page.queryCursor
        }

        return collected
    }
}
