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
            return try await ensureCurrentUser(refresh: true)
        } catch let error as CKError {
            guard let delay = Self.signInRetryDelay(for: error) else { throw error }
            try await Task.sleep(for: .seconds(delay))
            return try await ensureCurrentUser(refresh: true)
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
    func ensureCurrentUser(preferredName: String? = nil, refresh: Bool = false) async throws -> CKRecord {
        let status = try await accountStatus()
        guard status == .available else {
            AppLogger.cloudKit.notice("iCloud account unavailable: \(String(describing: status), privacy: .public)")
            throw CloudKitSyncError.accountUnavailable(status)
        }

        let recordID: CKRecord.ID
        if refresh {
            recordID = try await userRecordID()
            UserDefaults.standard.set(recordID.recordName, forKey: Constant.currentUserRecordName)
        } else {
            recordID = try await resolveUserRecordID()
        }
        let creatorReference = CKRecord.Reference(recordID: recordID, action: .none)

        // If we already have a cached record matching this iCloud user, emit it immediately.
        if !refresh, let data = UserDefaults.standard.data(forKey: Constant.userAccount),
           let cached = try? CKRecord.unarchive(data: data),
           (cached[UserAliasKey.creator] as? CKRecord.Reference)?.recordID == recordID {
            Current.cloudKitUserSubject.send(cached)
            let cachedName = ProfileName.usable(cached[UserAliasKey.name] as? String) ?? ProfileName.placeholder
            UserDefaults.standard.set(cachedName, forKey: Constant.currentUserName)
            return cached
        }

        // 1. Direct lookup by deterministic record ID (must be owned by this iCloud user to prevent pre-squatting).
        let aliasRecordID = Self.userAliasRecordID(for: recordID)
        if let existing = try await fetchRecordIfExists(for: aliasRecordID, in: publicCloudDatabase),
           existing.isCreatedBy(recordID, currentUserID: recordID),
           (existing[UserAliasKey.creator] as? CKRecord.Reference)?.recordID.recordName == recordID.recordName {
            cacheUserRecord(existing)
            return existing
        }

        // 2. Fallback lookup for any legacy UserAlias created with a random record ID by this user.
        do {
            let predicate = NSPredicate(format: "creator == %@", creatorReference)
            let query = CKQuery(recordType: .userAlias, predicate: predicate)
            let existingRecords = try await fetchAllRecords(matching: query, in: publicCloudDatabase)
                .filter {
                    $0.isCreatedBy(recordID, currentUserID: recordID) &&
                    ($0[UserAliasKey.creator] as? CKRecord.Reference)?.recordID.recordName == recordID.recordName
                }
            if let existing = existingRecords
                .sorted(by: { ($0.modificationDate ?? .distantPast) > ($1.modificationDate ?? .distantPast) })
                .first {
                cacheUserRecord(existing)
                return existing
            }
        } catch where Self.isMissingSchemaOrIndexError(error) {
            AppLogger.cloudKit.notice("Skipping legacy UserAlias query on fresh/unindexed schema")
        }

        // 3. No creator-owned UserAlias exists yet; create one with deterministic ID (or random ID if squatted).
        let name = ProfileName.usable(preferredName) ?? ProfileName.placeholder
        let user = CKRecord(recordType: .userAlias, recordID: aliasRecordID)
        user[UserAliasKey.name] = name
        user[UserAliasKey.creator] = creatorReference

        do {
            let saved = try await publicCloudDatabase.save(user)
            cacheUserRecord(saved)
            return saved
        } catch let ckError as CKError where ckError.code == .serverRecordChanged {
            if let serverRecord = ckError.userInfo[CKRecordChangedErrorServerRecordKey] as? CKRecord,
               serverRecord.isCreatedBy(recordID, currentUserID: recordID) {
                cacheUserRecord(serverRecord)
                return serverRecord
            }
            if let fetched = try await fetchRecordIfExists(for: aliasRecordID, in: publicCloudDatabase),
               fetched.isCreatedBy(recordID, currentUserID: recordID) {
                cacheUserRecord(fetched)
                return fetched
            }
            // Deterministic ID is owned by another user; fall back to a creator-owned random record ID.
            let fallback = CKRecord(recordType: .userAlias)
            fallback[UserAliasKey.name] = name
            fallback[UserAliasKey.creator] = creatorReference
            let saved = try await publicCloudDatabase.save(fallback)
            cacheUserRecord(saved)
            return saved
        } catch let ckError as CKError where ckError.code == .permissionFailure {
            let fallback = CKRecord(recordType: .userAlias)
            fallback[UserAliasKey.name] = name
            fallback[UserAliasKey.creator] = creatorReference
            let saved = try await publicCloudDatabase.save(fallback)
            cacheUserRecord(saved)
            return saved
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

    /// A suggestion for the signed-in person only. Never publish this without confirmation.
    func suggestedProfileName(for alias: CKRecord) async -> String? {
        guard let creator = alias[UserAliasKey.creator] as? CKRecord.Reference,
              let account = try? await userRecordID(), account == creator.recordID,
              let participant = try? await shareParticipant(forUserRecordID: account),
              participant.userIdentity.userRecordID == account,
              let parts = participant.userIdentity.nameComponents else { return nil }
        return ProfileName.usable(parts.nickname) ?? ProfileName.usable(Current.formatter.personName.string(from: parts))
    }

    /// Commit both fields together and change the outgoing tap metadata only after the save succeeds.
    func updateUser(name: String? = nil, avatarData: Data? = nil, for profileID: CKRecord.ID? = nil) async -> Bool {
        let displayName = ProfileName.usable(name)
        guard name == nil || displayName != nil, displayName != nil || avatarData != nil,
              let profile = Current.cloudKitUserSubject.value,
              profileID == nil || profileID == profile.recordID,
              let owner = profile[UserAliasKey.creator] as? CKRecord.Reference else { return false }

        let file = URL.randomURL
        defer { if avatarData != nil { try? FileManager.default.removeItem(at: file) } }
        do {
            guard try await userRecordID() == owner.recordID else { return false }
            let record = try await publicCloudDatabase.record(for: profile.recordID)
            if let displayName { record[UserAliasKey.name] = displayName }
            if let avatarData {
                try avatarData.write(to: file, options: .atomic)
                record[UserAliasKey.avatar] = CKAsset(fileURL: file)
            }
            let saved = try await publicCloudDatabase.save(record)
            guard Current.cloudKitUserSubject.value?.recordID == profile.recordID else { return false }
            cacheUserRecord(saved, uploadedAvatar: avatarData)
            return true
        } catch {
            AppLogger.cloudKit.error("Failed saving profile: \(error.localizedDescription, privacy: .private)")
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

            let aliases = await userAliases(for: participantIDs)
            let friends = participantIDs.map { id in
                let name = ProfileName.usable(aliases[id]?[UserAliasKey.name] as? String)
                    ?? fallbackNames[id] ?? "Flashpaper Member"
                return FriendContact(recordName: id.recordName, displayName: name)
            }.sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }

            guard currentUserID.recordName == UserDefaults.standard.string(forKey: Constant.currentUserRecordName) else { return }
            MovieSender.remember(friends, viewer: currentUserID.recordName)
            Current.cloudKitFriendsSubject.send(friends)
        } catch {
            AppLogger.cloudKit.error("Failed fetching friends from groups: \(error.localizedDescription, privacy: .public)")
            Current.cloudKitFriendsSubject.send([])
        }
    }

    /// Batch lookup shared by the group portrait grid and contact list, including legacy aliases.
    /// Enforces `creatorUserRecordID` ownership (accounting for `CKCurrentUserDefaultName`) to prevent spoofing/pre-squatting.
    func userAliases(for userIDs: Set<CKRecord.ID>) async -> [CKRecord.ID: CKRecord] {
        guard !userIDs.isEmpty, !Task.isCancelled else { return [:] }
        let currentUserID = try? await resolveUserRecordID()
        let ids = Dictionary(uniqueKeysWithValues: userIDs.map { (Self.userAliasRecordID(for: $0), $0) })
        let direct = (try? await fetchRecordsIfPresent(for: Array(ids.keys), in: publicCloudDatabase)) ?? [:]
        var aliases = [CKRecord.ID: CKRecord]()
        for (id, record) in direct {
            guard let userID = ids[id],
                  record.isCreatedBy(userID, currentUserID: currentUserID),
                  (record[UserAliasKey.creator] as? CKRecord.Reference)?.recordID.recordName == userID.recordName else { continue }
            aliases[userID] = record
        }

        // A deterministic alias can be an empty setup record, or its temporary
        // asset may already be gone. Ask CloudKit for the creator's public aliases
        // again in those cases, retaining the first result if the query fails.
        let missing = userIDs.filter { id in
            guard let record = aliases[id] else { return true }
            if record[UserAliasKey.avatar] != nil { return !Self.hasAvatarFile(record) }
            return ProfileName.sender(record[UserAliasKey.name] as? String) == nil
        }
        for chunk in Array(missing).chunked(into: 100) {
            guard !Task.isCancelled else { break }
            let refs = chunk.map { CKRecord.Reference(recordID: $0, action: .none) }
            let query = CKQuery(recordType: .userAlias, predicate: NSPredicate(format: "creator IN %@", refs))
            let records = (try? await fetchAllRecords(matching: query, in: publicCloudDatabase)) ?? []
            for record in records {
                guard let creator = record[UserAliasKey.creator] as? CKRecord.Reference,
                      missing.contains(creator.recordID),
                      record.isCreatedBy(creator.recordID, currentUserID: currentUserID) else { continue }
                aliases[creator.recordID] = Self.preferredAlias(record, over: aliases[creator.recordID])
            }
        }
        return aliases
    }

    nonisolated private static func hasAvatarFile(_ record: CKRecord) -> Bool {
        guard let url = (record[UserAliasKey.avatar] as? CKAsset)?.fileURL else { return false }
        return FileManager.default.isReadableFile(atPath: url.path)
    }

    // Both candidates must already have passed the creator and reference checks.
    // Query results have no defined order. Never let a blank duplicate replace
    // a public profile, and prefer the latest published edit otherwise.
    nonisolated static func preferredAlias(_ candidate: CKRecord, over current: CKRecord?) -> CKRecord {
        guard let current else { return candidate }
        let newPhoto = hasAvatarFile(candidate)
        let oldPhoto = hasAvatarFile(current)
        let newProfile = newPhoto || ProfileName.sender(candidate[UserAliasKey.name] as? String) != nil
        let oldProfile = oldPhoto || ProfileName.sender(current[UserAliasKey.name] as? String) != nil
        if newProfile != oldProfile { return newProfile ? candidate : current }
        let newDate = candidate.modificationDate ?? .distantPast
        let oldDate = current.modificationDate ?? .distantPast
        if newDate != oldDate { return newDate > oldDate ? candidate : current }
        if newPhoto != oldPhoto { return newPhoto ? candidate : current }
        return candidate.recordID.recordName < current.recordID.recordName ? candidate : current
    }

    func fetchUser(with recordID: CKRecord.ID) async -> (username: String, avatar: UIImage?)? {
        do {
            let userRecord = try await publicCloudDatabase.record(for: recordID)
            let username = ProfileName.usable(userRecord[UserAliasKey.name] as? String) ?? ProfileName.placeholder

            var image: UIImage?
            if let avatarAsset = userRecord[UserAliasKey.avatar] as? CKAsset,
               let avatarURL = avatarAsset.fileURL,
               let imageData = try? Data(contentsOf: avatarURL) {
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

    private func cacheUserRecord(_ record: CKRecord, uploadedAvatar: Data? = nil) {
        let name = ProfileName.usable(record[UserAliasKey.name] as? String) ?? ProfileName.placeholder
        UserDefaults.standard.set(name, forKey: Constant.currentUserName)
        if let uploadedAvatar {
            UserDefaults.standard.set(uploadedAvatar, forKey: Constant.currentUserAvatar)
        } else if let avatarAsset = record[UserAliasKey.avatar] as? CKAsset,
           let avatarURL = avatarAsset.fileURL,
           let imageData = try? Data(contentsOf: avatarURL) {
            UserDefaults.standard.set(imageData, forKey: Constant.currentUserAvatar)
        } else if record[UserAliasKey.avatar] == nil || !isCurrentUserAlias(record) {
            UserDefaults.standard.removeObject(forKey: Constant.currentUserAvatar)
        }
        if let data = try? CKRecord.archive(record: record) {
            UserDefaults.standard.set(data, forKey: Constant.userAccount)
        }
        Current.cloudKitUserSubject.send(record)
    }
}

nonisolated enum ProfileName {
    static let placeholder = "Flashpaper User"

    static func sender(_ name: String?) -> String? {
        guard let name = usable(name),
              !["-", "flashpaper", "flashpaper member", "android"].contains(name.lowercased()) else { return nil }
        return name
    }

    // Only the public profile is eligible for capture, never a private sign-in suggestion.
    static func cachedSender(defaults: UserDefaults = .standard) -> String? {
        if let data = defaults.data(forKey: Constant.userAccount),
           let record = try? CKRecord.unarchive(data: data) {
            guard let owner = record[UserAliasKey.creator] as? CKRecord.Reference,
                  owner.recordID.recordName == defaults.string(forKey: Constant.currentUserRecordName) else { return nil }
            if let name = sender(record[UserAliasKey.name] as? String) { return name }
        }
        return sender(defaults.string(forKey: Constant.currentUserName))
    }

    static func usable(_ name: String?) -> String? {
        guard let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty,
              ![placeholder, "iPhone", "iPad"].contains(where: { $0.caseInsensitiveCompare(trimmed) == .orderedSame })
        else { return nil }
        return trimmed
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
