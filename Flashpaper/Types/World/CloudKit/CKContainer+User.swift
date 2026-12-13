// CKContainer+User.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import os
import UIKit

extension CKContainer {
    /// Keep a single sign-in in flight while honoring short backoffs from CloudKit.
    @discardableResult
    func signIn() async throws -> CKRecord {
        do {
            return try await ensureCurrentUser()
        } catch let error as CKError {
            guard let delay = Self.signInRetryDelay(for: error) else { throw error }
            try await Task.sleep(for: .seconds(delay))
            return try await ensureCurrentUser()
        }
    }

    nonisolated static func signInRetryDelay(for error: CKError) -> TimeInterval? {
        let delay = error.retryAfterSeconds ?? (error.userInfo[CKErrorRetryAfterKey] as? NSNumber)?.doubleValue
        guard let delay, delay.isFinite, (0...5).contains(delay) else { return nil }
        return delay
    }

    // Server descriptions can contain record IDs, account details, and internal diagnostics.
    nonisolated static func signInMessage(for error: Error) -> String {
        if let account = error as? CloudKitSyncError { return account.localizedDescription }
        switch (error as? CKError)?.code {
        case .notAuthenticated:
            return "Sign in to iCloud in Settings, then try again."
        case .networkFailure, .networkUnavailable:
            return "Check your internet connection and try again."
        case .badContainer, .missingEntitlement, .permissionFailure:
            return "Flashpaper can’t access iCloud right now. Please try again in a few minutes."
        default:
            return "Couldn’t connect to iCloud. Please try again."
        }
    }

    /// Checks iCloud account status and ensures a `UserAlias` record exists for the signed-in user,
    /// throwing the underlying CloudKit error if initialization fails.
    @discardableResult
    func ensureCurrentUser(preferredName: String? = nil) async throws -> CKRecord {
        let status = try await accountStatus()
        guard status == .available else {
            AppLogger.cloudKit.notice("iCloud account unavailable: \(String(describing: status), privacy: .public)")
            throw CloudKitSyncError.accountUnavailable(status)
        }

        let recordID = try await resolveUserRecordID()
        let creatorReference = CKRecord.Reference(recordID: recordID, action: .none)

        // If we already have a cached record matching this iCloud user, emit it immediately.
        if let data = UserDefaults.standard.data(forKey: Constant.userAccount),
           let cached = try? CKRecord.unarchive(data: data),
           (cached[UserAliasKey.creator] as? CKRecord.Reference)?.recordID == recordID {
            Current.cloudKitUserSubject.send(cached)
            if let cachedName = cached[UserAliasKey.name] as? String, !cachedName.isEmpty {
                UserDefaults.standard.set(cachedName, forKey: Constant.currentUserName)
            }
            return cached
        }

        // 1. Direct lookup by deterministic record ID (requires no CloudKit queryable indexes).
        let aliasRecordID = Self.userAliasRecordID(for: recordID)
        if let existing = try await fetchRecordIfExists(for: aliasRecordID, in: publicCloudDatabase) {
            cacheUserRecord(existing)
            return existing
        }

        // 2. Fallback lookup for any legacy UserAlias created with a random record ID.
        do {
            let predicate = NSPredicate(format: "creator == %@", creatorReference)
            let query = CKQuery(recordType: .userAlias, predicate: predicate)
            let existingRecords = try await fetchAllRecords(matching: query, in: publicCloudDatabase)
            if let existing = existingRecords
                .sorted(by: { ($0.modificationDate ?? .distantPast) > ($1.modificationDate ?? .distantPast) })
                .first {
                cacheUserRecord(existing)
                return existing
            }
        } catch where Self.isMissingSchemaOrIndexError(error) {
            AppLogger.cloudKit.notice("Skipping legacy UserAlias query on fresh/unindexed schema: \(error.localizedDescription, privacy: .public)")
        }

        // 3. No UserAlias exists yet; create one with the deterministic record ID.
        // In CloudKit Development, this also auto-creates the UserAlias record type on first launch.
        let name = resolveInitialDisplayName(preferredName: preferredName)
        let user = CKRecord(recordType: .userAlias, recordID: aliasRecordID)
        user[UserAliasKey.name] = name
        user[UserAliasKey.creator] = creatorReference

        do {
            let saved = try await publicCloudDatabase.save(user)
            cacheUserRecord(saved)
            return saved
        } catch let ckError as CKError where ckError.code == .serverRecordChanged {
            if let serverRecord = ckError.userInfo[CKRecordChangedErrorServerRecordKey] as? CKRecord {
                cacheUserRecord(serverRecord)
                return serverRecord
            }
            if let fetched = try await fetchRecordIfExists(for: aliasRecordID, in: publicCloudDatabase) {
                cacheUserRecord(fetched)
                return fetched
            }
            throw ckError
        }
    }

    /// Checks iCloud account status and ensures a `UserAlias` record exists for the signed-in user.
    @discardableResult
    func currentUser(preferredName: String? = nil) async -> CKRecord? {
        do {
            return try await ensureCurrentUser(preferredName: preferredName)
        } catch {
            AppLogger.cloudKit.error("Failed loading current CloudKit user: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    func updateUser(name: String) async -> Bool {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }

        UserDefaults.standard.set(trimmed, forKey: Constant.currentUserName)

        guard let data = UserDefaults.standard.data(forKey: Constant.userAccount),
              let cachedRecord = try? CKRecord.unarchive(data: data) else {
            return false
        }

        do {
            let userRecord = try await publicCloudDatabase.record(for: cachedRecord.recordID)
            userRecord[UserAliasKey.name] = trimmed
            let saved = try await publicCloudDatabase.save(userRecord)
            cacheUserRecord(saved)
            return true
        } catch {
            AppLogger.cloudKit.error("Failed updating user name: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    func updateUser(image url: URL) async -> Bool {
        defer { try? FileManager.default.removeItem(at: url) }

        guard let data = UserDefaults.standard.data(forKey: Constant.userAccount),
              let cachedRecord = try? CKRecord.unarchive(data: data) else {
            return false
        }

        do {
            let userRecord = try await publicCloudDatabase.record(for: cachedRecord.recordID)
            userRecord[UserAliasKey.avatar] = CKAsset(fileURL: url)
            let saved = try await publicCloudDatabase.save(userRecord)
            cacheUserRecord(saved)
            return true
        } catch {
            AppLogger.cloudKit.error("Failed updating user avatar: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    /// Populates friend contacts from participants across the user's joined groups (replacing deprecated `discoverAllIdentities`).
    func fetchAllFriendsWithApp() async {
        do {
            let currentUserID = try await resolveUserRecordID()
            let groups = Current.cloudKitGroupsSubject.value ?? []

            var participantIDs = Set<CKRecord.ID>()
            var fallbackNames = [CKRecord.ID: String]()

            for group in groups {
                guard let shareID = group.share?.recordID else { continue }
                let db = database(for: group)
                guard let share = try? await db.record(for: shareID) as? CKShare else { continue }

                for participant in share.participants {
                    guard participant != share.currentUserParticipant,
                          let userID = participant.userIdentity.userRecordID,
                          userID != currentUserID,
                          userID.recordName != CKCurrentUserDefaultName else {
                        continue
                    }
                    participantIDs.insert(userID)
                    if let components = participant.userIdentity.nameComponents {
                        let formatted = Current.formatter.personName.string(from: components)
                        if !formatted.isEmpty {
                            fallbackNames[userID] = formatted
                        }
                    }
                }
            }

            guard !participantIDs.isEmpty else {
                Current.cloudKitFriendsSubject.send([])
                return
            }

            var aliasNames = [CKRecord.ID: String]()

            // 1. Direct batch lookup by deterministic UserAlias record IDs (no queryable index needed).
            let aliasIDMap = Dictionary(uniqueKeysWithValues: participantIDs.map {
                (Self.userAliasRecordID(for: $0), $0)
            })
            let directAliases = (try? await fetchRecordsIfPresent(
                for: Array(aliasIDMap.keys),
                in: publicCloudDatabase
            )) ?? [:]
            for (aliasID, record) in directAliases {
                if let userID = aliasIDMap[aliasID],
                   let name = record[UserAliasKey.name] as? String, !name.isEmpty {
                    aliasNames[userID] = name
                }
            }

            // 2. Fallback query only for participants without a deterministic alias record.
            let missingRefs = participantIDs
                .filter { aliasNames[$0] == nil }
                .map { CKRecord.Reference(recordID: $0, action: .none) }
            if !missingRefs.isEmpty {
                for chunk in missingRefs.chunked(into: 100) {
                    let predicate = NSPredicate(format: "creator IN %@", chunk)
                    let query = CKQuery(recordType: .userAlias, predicate: predicate)
                    if let records = try? await fetchAllRecords(matching: query, in: publicCloudDatabase) {
                        for record in records {
                            if let creatorRef = record[UserAliasKey.creator] as? CKRecord.Reference,
                               let name = record[UserAliasKey.name] as? String, !name.isEmpty {
                                aliasNames[creatorRef.recordID] = name
                            }
                        }
                    }
                }
            }

            let friends = participantIDs.map { id in
                let name = aliasNames[id] ?? fallbackNames[id] ?? "Flashpaper Member"
                return FriendContact(recordName: id.recordName, displayName: name)
            }.sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }

            Current.cloudKitFriendsSubject.send(friends)
        } catch {
            AppLogger.cloudKit.error("Failed fetching friends from groups: \(error.localizedDescription, privacy: .public)")
            Current.cloudKitFriendsSubject.send([])
        }
    }

    func fetchUser(with recordID: CKRecord.ID) async -> (username: String, avatar: UIImage?)? {
        do {
            let userRecord = try await publicCloudDatabase.record(for: recordID)
            let username = (userRecord[UserAliasKey.name] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Flashpaper User"

            var image: UIImage?
            if let avatarAsset = userRecord[UserAliasKey.avatar] as? CKAsset,
               let avatarURL = avatarAsset.fileURL,
               let imageData = try? Data(contentsOf: avatarURL) {
                if isCurrentUserAlias(userRecord) {
                    UserDefaults.standard.set(imageData, forKey: Constant.currentUserAvatar)
                }
                image = UIImage(data: imageData)
            }

            if isCurrentUserAlias(userRecord) {
                cacheUserRecord(userRecord)
            }

            return (username, image)
        } catch {
            AppLogger.cloudKit.error("Failed fetching user record: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    // MARK: - Private

    private func isCurrentUserAlias(_ record: CKRecord) -> Bool {
        if let cachedData = UserDefaults.standard.data(forKey: Constant.userAccount),
           let cached = try? CKRecord.unarchive(data: cachedData) {
            return cached.recordID == record.recordID
        }
        return false
    }

    private func cacheUserRecord(_ record: CKRecord) {
        if let name = record[UserAliasKey.name] as? String, !name.isEmpty {
            UserDefaults.standard.set(name, forKey: Constant.currentUserName)
        }
        if let avatarAsset = record[UserAliasKey.avatar] as? CKAsset,
           let avatarURL = avatarAsset.fileURL,
           let imageData = try? Data(contentsOf: avatarURL) {
            UserDefaults.standard.set(imageData, forKey: Constant.currentUserAvatar)
        }
        if let data = try? CKRecord.archive(record: record) {
            UserDefaults.standard.set(data, forKey: Constant.userAccount)
        }
        Current.cloudKitUserSubject.send(record)
    }

    private func resolveInitialDisplayName(preferredName: String?) -> String {
        if let preferredName = preferredName?.trimmingCharacters(in: .whitespacesAndNewlines), !preferredName.isEmpty {
            return preferredName
        }
        if let stored = UserDefaults.standard.string(forKey: Constant.currentUserName), !stored.isEmpty {
            return stored
        }
        let deviceName = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !deviceName.isEmpty, deviceName != "iPhone", deviceName != "iPad" {
            return deviceName
        }
        return "Flashpaper User"
    }
}

nonisolated extension Array {
    func chunked(into size: Int) -> [[Element]] {
        guard size > 0 else { return [self] }
        return stride(from: 0, to: count, by: size).map {
            Array(self[$0 ..< Swift.min($0 + size, count)])
        }
    }
}
