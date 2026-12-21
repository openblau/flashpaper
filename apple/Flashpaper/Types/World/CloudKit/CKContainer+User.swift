// CKContainer+User.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import os
import UIKit

nonisolated extension CKRecord {
    func isValidUserAlias(for userID: CKRecord.ID, currentUserID: CKRecord.ID?) -> Bool {
        Self.validUserAliasMetadata(
            creatorRecordName: creatorUserRecordID?.recordName,
            referenceRecordName: (self[UserAliasKey.creator] as? CKRecord.Reference)?.recordID.recordName,
            expectedUserID: userID,
            currentUserID: currentUserID
        )
    }

    static func validUserAliasMetadata(creatorRecordName: String?, referenceRecordName: String?,
                                       expectedUserID: CKRecord.ID, currentUserID: CKRecord.ID?) -> Bool {
        referenceRecordName == expectedUserID.recordName &&
            matchesCreatorRecordName(creatorRecordName, expectedUserID: expectedUserID, currentUserID: currentUserID)
    }
}

extension CKContainer {
    @MainActor private static let accountChangeRefresh = RefreshCoordinator()
    @MainActor private static var liveSessionVerification: Task<AccountScope?, Never>?

    nonisolated private static func migrateLegacyAccountData(_ recordName: String?) {
        AccountPreferences.migrateLegacy(for: recordName)
        PhoneMedia.migrateLegacyStorage(for: recordName)
        let scope = AccountScope(recordName: recordName)
        Task { @MainActor in
            SpotifyClient.shared.migrateLegacyToken(for: scope)
        }
        guard let store = IdentityKeyStore(recordName: recordName) else { return }
        do {
            let hasLegacy: Bool
            do {
                hasLegacy = try store.hasUnscopedLegacyStorage()
            } catch {
                // Keychain may be locked; pin the established owner now so a subsequent account
                // can never claim pending unscoped keys on unlock.
                if store.defaults.string(forKey: Constant.legacyPKIOwnerRecordName) == nil {
                    store.defaults.set(store.scope.recordName, forKey: Constant.legacyPKIOwnerRecordName)
                }
                throw error
            }
            if hasLegacy {
                if store.defaults.string(forKey: Constant.legacyPKIOwnerRecordName) == nil {
                    store.defaults.set(store.scope.recordName, forKey: Constant.legacyPKIOwnerRecordName)
                }
                if store.defaults.string(forKey: Constant.legacyPKIOwnerRecordName) == store.scope.recordName {
                    try store.migrateLegacyStorage()
                }
            }
            let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
                ?? FileManager.default.temporaryDirectory
            try URL.migrateLegacyInbox(base: base, account: store.scope.recordName)
        } catch {
            AppLogger.cryptoKit.error("Legacy account migration is pending: \(error.localizedDescription, privacy: .private)")
        }
    }

    nonisolated private static func clearCachedProfile(defaults: UserDefaults) {
        for key in [Constant.userAccount, Constant.currentUserName, Constant.currentUserAvatar] {
            defaults.removeObject(forKey: key)
        }
    }

    /// Drops every in-memory service that belongs to the previous iCloud account.
    @MainActor
    static func resetAccountServices(account: String?, notifications: InboxNotificationReconciler = .shared) async {
        cancelActiveCloudScansForAccountTransition()
        let outgoingAccount: String?
        let shouldRetireRoutes: Bool
        if let account {
            let prev = UserDefaults.standard.string(forKey: Constant.previousUserRecordName)
            outgoingAccount = prev != account ? prev : nil
            shouldRetireRoutes = false
        } else {
            outgoingAccount = UserDefaults.standard.string(forKey: Constant.currentUserRecordName)
                ?? UserDefaults.standard.string(forKey: Constant.previousUserRecordName)
            shouldRetireRoutes = true
        }
        PeerPush.shared.resetForAccountChange(previousAccount: outgoingAccount, retireRoutes: shouldRetireRoutes)
        MovieSender.resetAccount()
        Current.cloudKitUserSubject.send(nil)
        Current.cloudKitGroupsSubject.send(nil)
        Current.cloudKitFriendsSubject.send(nil)
        Current.cloudKitSelectedGroupSubject.send(nil)
        Current.inboxURLsSubject.send(.idle)
        Current.isFetchingRemoteInboxSubject.send(false)
        Current.outboxRecordsSubject.send(nil)
        Current.loadingInitialGroups.send(true)
        Current.identityConflictSubject.send(false)
        await scopeAccountServices(account: account, notifications: notifications)
    }

    /// Points the account-keyed stores (pending invitations, notification state, PhoneMedia, Spotify, visualizer) at `account`.
    @MainActor
    static func scopeAccountServices(account: String?, notifications: InboxNotificationReconciler = .shared) async {
        SpotifyClient.shared.switchAccount(to: account)
        PhoneMedia.shared.switchAccount(to: account)
        Current.showTouchVisuzlierSubject.send(AccountPreferences.showVisualizer(account: AccountScope(recordName: account)))
        await GroupInvitationInbox.shared.switchAccount(to: account)
        await notifications.switchAccount(to: account)
    }

    /// The account the cached profile and keys were last established for, if any.
    nonisolated static func establishedAccount(defaults: UserDefaults = .standard) -> String? {
        var cachedOwner: String?
        if let data = defaults.data(forKey: Constant.userAccount),
           let cached = try? CKRecord.unarchive(data: data),
           let owner = cached[UserAliasKey.creator] as? CKRecord.Reference {
            cachedOwner = owner.recordID.recordName
        }
        return defaults.string(forKey: Constant.currentUserRecordName)
            ?? defaults.string(forKey: Constant.previousUserRecordName)
            ?? cachedOwner
    }

    @MainActor
    static func prepareAccountScope(
        for recordID: CKRecord.ID,
        establishedAccount: String?,
        defaults: UserDefaults = .standard,
        migrate: (String?) -> Void = migrateLegacyAccountData,
        resetServices: (String?) async -> Void = { await resetAccountServices(account: $0) },
        scopeServices: (String?) async -> Void = { await scopeAccountServices(account: $0) }
    ) async {
        let previous = establishedAccount
            ?? defaults.string(forKey: Constant.currentUserRecordName)
            ?? defaults.string(forKey: Constant.previousUserRecordName)
        guard previous != recordID.recordName else {
            // `clearAccountSession` scoped the services to no account. When the same account comes back
            // (an iCloud status change, not a switch), point them at it again instead of leaving them unscoped.
            let sessionCleared = defaults.string(forKey: Constant.currentUserRecordName) == nil
            AccountPreferences.migrateLegacy(for: previous, defaults: defaults)
            migrate(previous)
            defaults.set(recordID.recordName, forKey: Constant.previousUserRecordName)
            defaults.set(recordID.recordName, forKey: Constant.currentUserRecordName)
            if sessionCleared { await scopeServices(recordID.recordName) }
            return
        }

        AccountPreferences.migrateLegacy(for: previous, defaults: defaults)
        migrate(previous)
        if let previous { defaults.set(previous, forKey: Constant.previousUserRecordName) }
        await resetServices(nil)
        clearCachedProfile(defaults: defaults)
        if let previous { defaults.set(previous, forKey: Constant.previousUserRecordName) }
        defaults.set(recordID.recordName, forKey: Constant.currentUserRecordName)
        await resetServices(recordID.recordName)
    }

    /// Forgets the signed-in account so nothing cached for it is served after an iCloud change.
    @MainActor
    static func clearAccountSession(
        defaults: UserDefaults = .standard,
        migrate: (String?) -> Void = migrateLegacyAccountData,
        resetServices: (String?) async -> Void = { await resetAccountServices(account: $0) }
    ) async {
        let previous = defaults.string(forKey: Constant.currentUserRecordName)
            ?? defaults.string(forKey: Constant.previousUserRecordName)
        AccountPreferences.migrateLegacy(for: previous, defaults: defaults)
        migrate(previous)
        if let previous { defaults.set(previous, forKey: Constant.previousUserRecordName) }
        await resetServices(nil)
        clearCachedProfile(defaults: defaults)
        if let previous { defaults.set(previous, forKey: Constant.previousUserRecordName) }
        defaults.removeObject(forKey: Constant.currentUserRecordName)
    }

    /// Serialized live-account check executed before CloudKit sync on cold launch, foreground return, and pushes.
    /// Clears the cached session when iCloud is signed out or restricted, and switches account scope on mismatch.
    @MainActor
    func verifyLiveAccountSession() async -> AccountScope? {
        if let active = Self.liveSessionVerification {
            return await active.value
        }
        let task = Task<AccountScope?, Never> { @MainActor in
            defer { Self.liveSessionVerification = nil }
            do {
                let status = try await self.accountStatus()
                guard status == .available else {
                    if status == .noAccount || status == .restricted {
                        await Self.clearAccountSession()
                    }
                    return nil
                }
                let liveID = try await self.userRecordID()
                let cachedMatchesLive = AccountScope.current()?.recordName == liveID.recordName
                    && Current.cloudKitUserSubject.value?.stableAccountIdentifier == liveID.recordName
                do {
                    _ = try await self.ensureCurrentUser(refresh: true)
                    guard AccountScope.current()?.recordName == liveID.recordName else { return nil }
                    return AccountScope(recordName: liveID.recordName)
                } catch let error as CloudKitSyncError {
                    if case let .accountUnavailable(unavailable) = error,
                       unavailable == .noAccount || unavailable == .restricted {
                        await Self.clearAccountSession()
                    }
                    return nil
                } catch let error as CKError where error.code == .notAuthenticated {
                    await Self.clearAccountSession()
                    return nil
                } catch {
                    // Transient profile lookup failure while live userRecordID() already matched our verified scope.
                    if cachedMatchesLive, AccountScope.current()?.recordName == liveID.recordName {
                        return AccountScope(recordName: liveID.recordName)
                    }
                    return nil
                }
            } catch let error as CKError where error.code == .notAuthenticated {
                await Self.clearAccountSession()
                return nil
            } catch {
                AppLogger.cloudKit.notice("Live iCloud verification deferred: \(error.localizedDescription, privacy: .private)")
                return nil
            }
        }
        Self.liveSessionVerification = task
        return await task.value
    }

    func handleAccountChange() async {
        await Self.accountChangeRefresh.request(afterChange: true) {
            await self.refreshAccountAfterChange()
        }.value
    }

    private func refreshAccountAfterChange() async {
        await Self.clearAccountSession()
        do {
            let status = try await accountStatus()
            guard status == .available else { return }
            _ = try await ensureCurrentUser(refresh: true)
            await bootstrapKeys(afterChange: true)
            async let groups: Void = fetchAllGroups(afterChange: true)
            async let subscriptions: Void = subscribeToInbox(forceRefresh: true)
            _ = await (groups, subscriptions)
            await fetchUnreadMessages(silent: true, triggeredByPush: true)
        } catch {
            AppLogger.cloudKit.error("Failed refreshing iCloud account: \(error.localizedDescription, privacy: .private)")
        }
    }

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
        guard let delay, delay.isFinite, (0 ... 5).contains(delay) else { return nil }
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

        let establishedAccount = Self.establishedAccount()
        let recordID: CKRecord.ID = if refresh {
            try await userRecordID()
        } else {
            try await resolveUserRecordID()
        }
        await Self.prepareAccountScope(for: recordID, establishedAccount: establishedAccount)
        let creatorReference = CKRecord.Reference(recordID: recordID, action: .none)

        // If we already have a cached record matching this iCloud user, emit it immediately.
        if !refresh, let data = UserDefaults.standard.data(forKey: Constant.userAccount),
           let cached = try? CKRecord.unarchive(data: data),
           (cached[UserAliasKey.creator] as? CKRecord.Reference)?.recordID == recordID
        {
            guard AccountScope.current()?.recordName == recordID.recordName else {
                throw CloudKitSyncError.remoteIdentityChanged
            }
            Current.cloudKitUserSubject.send(cached)
            let cachedName = ProfileName.usable(cached[UserAliasKey.name] as? String) ?? ProfileName.placeholder
            UserDefaults.standard.set(cachedName, forKey: Constant.currentUserName)
            return cached
        }

        // 1. Direct lookup by deterministic record ID (must be owned by this iCloud user to prevent pre-squatting).
        let aliasRecordID = Self.userAliasRecordID(for: recordID)
        if let existing = try await fetchRecordIfExists(for: aliasRecordID, in: publicCloudDatabase),
           existing.isValidUserAlias(for: recordID, currentUserID: recordID) {
            try cacheUserRecordIfCurrent(existing, expectedAccount: recordID.recordName)
            return existing
        }

        // 2. Fallback lookup for any legacy UserAlias created with a random record ID by this user.
        do {
            let predicate = NSPredicate(format: "creator == %@", creatorReference)
            let query = CKQuery(recordType: .userAlias, predicate: predicate)
            let existingRecords = try await fetchAllRecords(matching: query, in: publicCloudDatabase)
                .filter { $0.isValidUserAlias(for: recordID, currentUserID: recordID) }
            if let existing = existingRecords
                .sorted(by: { ($0.modificationDate ?? .distantPast) > ($1.modificationDate ?? .distantPast) })
                .first
            {
                try cacheUserRecordIfCurrent(existing, expectedAccount: recordID.recordName)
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
            try cacheUserRecordIfCurrent(saved, expectedAccount: recordID.recordName)
            return saved
        } catch let ckError as CKError where ckError.code == .serverRecordChanged {
            if let serverRecord = ckError.userInfo[CKRecordChangedErrorServerRecordKey] as? CKRecord,
               serverRecord.isValidUserAlias(for: recordID, currentUserID: recordID) {
                try cacheUserRecordIfCurrent(serverRecord, expectedAccount: recordID.recordName)
                return serverRecord
            }
            if let fetched = try await fetchRecordIfExists(for: aliasRecordID, in: publicCloudDatabase),
               fetched.isValidUserAlias(for: recordID, currentUserID: recordID) {
                try cacheUserRecordIfCurrent(fetched, expectedAccount: recordID.recordName)
                return fetched
            }
            // Deterministic ID is owned by another user; fall back to a creator-owned random record ID.
            let fallback = CKRecord(recordType: .userAlias)
            fallback[UserAliasKey.name] = name
            fallback[UserAliasKey.creator] = creatorReference
            let saved = try await publicCloudDatabase.save(fallback)
            try cacheUserRecordIfCurrent(saved, expectedAccount: recordID.recordName)
            return saved
        } catch let ckError as CKError where ckError.code == .permissionFailure {
            let fallback = CKRecord(recordType: .userAlias)
            fallback[UserAliasKey.name] = name
            fallback[UserAliasKey.creator] = creatorReference
            let saved = try await publicCloudDatabase.save(fallback)
            try cacheUserRecordIfCurrent(saved, expectedAccount: recordID.recordName)
            return saved
        }
    }

    /// Checks iCloud account status and ensures a `UserAlias` record exists for the signed-in user.
    @discardableResult
    func currentUser(preferredName: String? = nil, refresh: Bool = true) async -> CKRecord? {
        do {
            return try await ensureCurrentUser(preferredName: preferredName, refresh: refresh)
        } catch let error as CloudKitSyncError {
            if case let .accountUnavailable(status) = error, status == .noAccount || status == .restricted {
                await Self.clearAccountSession()
            }
            AppLogger.cloudKit.error("Failed loading current CloudKit user: \(error.localizedDescription, privacy: .public)")
            return nil
        } catch let error as CKError where error.code == .notAuthenticated {
            await Self.clearAccountSession()
            AppLogger.cloudKit.error("Failed loading current CloudKit user: \(error.localizedDescription, privacy: .public)")
            return nil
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
            let preSaveAvatarData: Data? = if avatarData == nil,
                                              let asset = record[UserAliasKey.avatar] as? CKAsset,
                                              let url = asset.fileURL {
                try? Data(contentsOf: url)
            } else {
                nil
            }
            if let displayName { record[UserAliasKey.name] = displayName }
            if let avatarData {
                try avatarData.write(to: file, options: .atomic)
                record[UserAliasKey.avatar] = CKAsset(fileURL: file)
            }
            let saved = try await publicCloudDatabase.save(record)
            guard Current.cloudKitUserSubject.value?.recordID == profile.recordID else { return false }
            let resolvedAvatar = avatarData ?? (saved[UserAliasKey.avatar] is CKAsset ? preSaveAvatarData : nil)
            cacheUserRecord(saved, uploadedAvatar: resolvedAvatar)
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
                          userID.recordName != CKCurrentUserDefaultName
                    else {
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
                guard currentUserID.recordName == AccountScope.current()?.recordName else { return }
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
            guard let userID = ids[id], record.isValidUserAlias(for: userID, currentUserID: currentUserID) else { continue }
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
                      record.isValidUserAlias(for: creator.recordID, currentUserID: currentUserID) else { continue }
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
            let currentUserID = try await userRecordID()
            guard let owner = userRecord[UserAliasKey.creator] as? CKRecord.Reference,
                  userRecord.isValidUserAlias(for: owner.recordID, currentUserID: currentUserID) else { return nil }
            let username = ProfileName.usable(userRecord[UserAliasKey.name] as? String) ?? ProfileName.placeholder

            var image: UIImage?
            if let avatarAsset = userRecord[UserAliasKey.avatar] as? CKAsset,
               let avatarURL = avatarAsset.fileURL,
               let imageData = try? Data(contentsOf: avatarURL)
            {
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
           let cached = try? CKRecord.unarchive(data: cachedData)
        {
            return cached.recordID == record.recordID
        }
        return false
    }

    private func cacheUserRecordIfCurrent(_ record: CKRecord, expectedAccount: String, uploadedAvatar: Data? = nil) throws {
        guard AccountScope.current()?.recordName == expectedAccount else {
            throw CloudKitSyncError.remoteIdentityChanged
        }
        cacheUserRecord(record, uploadedAvatar: uploadedAvatar)
    }

    private func cacheUserRecord(_ record: CKRecord, uploadedAvatar: Data? = nil) {
        if let owner = (record[UserAliasKey.creator] as? CKRecord.Reference)?.recordID.recordName {
            guard AccountScope.current()?.recordName == owner else { return }
        }
        let name = ProfileName.usable(record[UserAliasKey.name] as? String) ?? ProfileName.placeholder
        UserDefaults.standard.set(name, forKey: Constant.currentUserName)
        ProfileName.syncCachedAvatar(for: record, uploadedAvatar: uploadedAvatar)
        if let data = try? CKRecord.archive(record: record) {
            UserDefaults.standard.set(data, forKey: Constant.userAccount)
        }
        Current.cloudKitUserSubject.send(record)
    }
}

nonisolated extension CKRecord {
    var stableAccountIdentifier: String {
        (self[UserAliasKey.creator] as? CKRecord.Reference)?.recordID.recordName ?? recordID.recordName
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
           let record = try? CKRecord.unarchive(data: data)
        {
            guard let owner = record[UserAliasKey.creator] as? CKRecord.Reference,
                  owner.recordID.recordName == defaults.string(forKey: Constant.currentUserRecordName) else { return nil }
            if let name = sender(record[UserAliasKey.name] as? String) { return name }
        }
        return sender(defaults.string(forKey: Constant.currentUserName))
    }

    private static func avatarKey(for profile: CKRecord) -> String {
        "\(Constant.currentUserAvatar).\(profile.recordID.recordName)"
    }

    static func cacheAvatar(_ data: Data?, for profile: CKRecord, defaults: UserDefaults = .standard) {
        let scoped = avatarKey(for: profile)
        if let data {
            defaults.set(data, forKey: scoped)
            defaults.set(data, forKey: Constant.currentUserAvatar)
        } else {
            defaults.removeObject(forKey: scoped)
            defaults.removeObject(forKey: Constant.currentUserAvatar)
        }
    }

    /// Synchronizes cached avatar bytes with `record` without wiping an existing avatar when a
    /// rename-only save or conflict record returns an unmodified `CKAsset` with a `nil` or purged `fileURL` (F146).
    static func syncCachedAvatar(
        for record: CKRecord,
        uploadedAvatar: Data? = nil,
        defaults: UserDefaults = .standard
    ) {
        if let uploadedAvatar {
            cacheAvatar(uploadedAvatar, for: record, defaults: defaults)
            return
        }
        guard let asset = record[UserAliasKey.avatar] as? CKAsset else {
            cacheAvatar(nil, for: record, defaults: defaults)
            return
        }
        if let url = asset.fileURL, let data = try? Data(contentsOf: url), !data.isEmpty {
            cacheAvatar(data, for: record, defaults: defaults)
            return
        }
        let scoped = avatarKey(for: record)
        if let existing = defaults.data(forKey: scoped), !existing.isEmpty {
            defaults.set(existing, forKey: Constant.currentUserAvatar)
        }
    }

    static func cachedAvatar(defaults: UserDefaults = .standard) -> Data? {
        guard let data = defaults.data(forKey: Constant.userAccount),
              let record = try? CKRecord.unarchive(data: data),
              let owner = record[UserAliasKey.creator] as? CKRecord.Reference,
              owner.recordID.recordName == defaults.string(forKey: Constant.currentUserRecordName),
              record[UserAliasKey.avatar] != nil else { return nil }
        return defaults.data(forKey: avatarKey(for: record))
    }

    static func usable(_ name: String?) -> String? {
        guard let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty,
              trimmed.utf16.count <= 120,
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
