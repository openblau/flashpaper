// CKContainer+Groups.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Combine
import CryptoKit
import os
import UIKit

/// Account-scoped durable local cache for `Group` record avatar bytes so avatars and `GroupIcon`
/// metadata survive CloudKit cache purges and app sandbox UUID rotations across `ZoneChangeStore`
/// lifetimes (F048).
nonisolated enum GroupAvatarCache {
    static func directory(base: URL? = nil, account: AccountScope) -> URL {
        let root = base
            ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return root
            .appendingPathComponent("accounts/\(account.identifier)/group-avatars", isDirectory: true)
    }

    private static func recordPrefix(for recordID: CKRecord.ID, scope: CKDatabase.Scope) -> String {
        let identity = "\(scope.rawValue)|\(recordID.zoneID.ownerName)|\(recordID.zoneID.zoneName)|\(recordID.recordName)"
        return SHA256.hash(data: Data(identity.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    private static func tagHash(for changeTag: String?) -> String {
        guard let changeTag, !changeTag.isEmpty else { return "notag" }
        return SHA256.hash(data: Data(changeTag.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    static func fileURL(
        for record: CKRecord,
        scope: CKDatabase.Scope,
        account: AccountScope,
        base: URL? = nil
    ) -> URL {
        let prefix = recordPrefix(for: record.recordID, scope: scope)
        let tag = tagHash(for: record.recordChangeTag)
        return directory(base: base, account: account).appendingPathComponent("\(prefix)-\(tag).bin")
    }

    static func store(
        _ data: Data,
        for record: CKRecord,
        scope: CKDatabase.Scope,
        account: AccountScope,
        base: URL? = nil
    ) {
        guard !data.isEmpty else { return }
        let dir = directory(base: base, account: account)
        URL.ensureDirectoryExists(dir)
        let target = fileURL(for: record, scope: scope, account: account, base: base)
        do {
            try data.write(to: target, options: [.atomic, PeerDataProtection.writingOption])
            let prefix = recordPrefix(for: record.recordID, scope: scope) + "-"
            let existing = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
            for item in existing where item.lastPathComponent.hasPrefix(prefix) && item.lastPathComponent != target.lastPathComponent {
                try? FileManager.default.removeItem(at: item)
            }
        } catch {
            AppLogger.fileManager.error("Failed caching group avatar: \(error.localizedDescription, privacy: .private)")
        }
    }

    static func read(
        for record: CKRecord,
        scope: CKDatabase.Scope,
        account: AccountScope,
        base: URL? = nil
    ) -> Data? {
        let url = fileURL(for: record, scope: scope, account: account, base: base)
        guard FileManager.default.isReadableFile(atPath: url.path) else { return nil }
        return try? Data(contentsOf: url)
    }

    static func avatarData(
        for record: CKRecord,
        scope: CKDatabase.Scope? = nil,
        account: AccountScope? = nil,
        base: URL? = nil
    ) -> Data? {
        guard let asset = record[GroupKey.avatar] as? CKAsset else { return nil }
        let resolvedScope = scope ?? ScopedCloudKitRecordID(record: record).scope
        let resolvedAccount = account ?? AccountScope.current()
        if let url = asset.fileURL,
           FileManager.default.isReadableFile(atPath: url.path),
           let data = try? Data(contentsOf: url), !data.isEmpty {
            if let resolvedAccount {
                let target = fileURL(for: record, scope: resolvedScope, account: resolvedAccount, base: base)
                if !FileManager.default.isReadableFile(atPath: target.path) {
                    store(data, for: record, scope: resolvedScope, account: resolvedAccount, base: base)
                }
            }
            return data
        }
        guard let resolvedAccount else { return nil }
        return read(for: record, scope: resolvedScope, account: resolvedAccount, base: base)
    }

    static func hasReadableAvatar(
        for record: CKRecord,
        scope: CKDatabase.Scope,
        account: AccountScope,
        base: URL? = nil
    ) -> Bool {
        guard let asset = record[GroupKey.avatar] as? CKAsset else { return true }
        if let url = asset.fileURL, FileManager.default.isReadableFile(atPath: url.path) {
            return true
        }
        let target = fileURL(for: record, scope: scope, account: account, base: base)
        return FileManager.default.isReadableFile(atPath: target.path)
    }

    static func cacheReadableAvatars(
        for records: [CKRecord],
        scope: CKDatabase.Scope,
        account: AccountScope,
        base: URL? = nil
    ) {
        for record in records {
            guard let asset = record[GroupKey.avatar] as? CKAsset,
                  let url = asset.fileURL,
                  FileManager.default.isReadableFile(atPath: url.path) else { continue }
            let target = fileURL(for: record, scope: scope, account: account, base: base)
            if FileManager.default.isReadableFile(atPath: target.path) { continue }
            if let data = try? Data(contentsOf: url), !data.isEmpty {
                store(data, for: record, scope: scope, account: account, base: base)
            }
        }
    }

    static func recordsNeedingAvatarRefetch(
        in records: [CKRecord],
        scope: CKDatabase.Scope,
        account: AccountScope,
        base: URL? = nil
    ) -> [CKRecord.ID] {
        records
            .filter { $0[GroupKey.avatar] is CKAsset && !hasReadableAvatar(for: $0, scope: scope, account: account, base: base) }
            .map(\.recordID)
    }

    static func prune(
        retaining records: [CKRecord],
        scopes: [CKDatabase.Scope],
        account: AccountScope,
        base: URL? = nil
    ) {
        let dir = directory(base: base, account: account)
        guard let files = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) else { return }
        var keep = Set<String>()
        for (index, record) in records.enumerated() where record[GroupKey.avatar] is CKAsset {
            let scope = scopes.indices.contains(index) ? scopes[index] : ScopedCloudKitRecordID(record: record).scope
            keep.insert(fileURL(for: record, scope: scope, account: account, base: base).lastPathComponent)
        }
        for file in files where !keep.contains(file.lastPathComponent) {
            try? FileManager.default.removeItem(at: file)
        }
    }
}

nonisolated enum GroupJoinOutcome: Equatable, Sendable {
    case joined(groupName: String?)
    case alreadyMember(groupName: String?)
}

nonisolated enum GroupName {
    static func usable(_ name: String?) -> String? {
        guard let trimmed = name.map(trimTitleEdges),
              !trimmed.isEmpty, trimmed.utf16.count <= 120 else { return nil }
        return trimmed
    }
}

extension CKContainer {
    private static let groupRefresh = RefreshCoordinator()
    private static var groupRefreshAccount: CKRecord.ID?
    private static var groupSnapshotAccount: CKRecord.ID?

    @MainActor
    static func cancelActiveGroupRefreshForAccountTransition() {
        groupRefresh.cancelAndReset()
        groupRefreshAccount = nil
        groupSnapshotAccount = nil
    }

    private func verifyGroupOwnership(_ group: CKRecord) async throws -> Bool {
        try await group.hasVerifiedOwnership(currentUserID: userRecordID())
    }

    /// New groups stay private. Keep existing iCloud memberships when editing older groups.
    func saveGroup(recordID: CKRecord.ID?, name: String, avatar: Data?) async throws -> CKRecord {
        guard let title = GroupName.usable(name) else { throw CocoaError(.validationMissingMandatoryProperty) }
        let (currentUserID, accountScope) = try await verifiedLiveAccountScope()

        let group: CKRecord
        let share: CKShare?
        if let recordID {
            group = try await privateCloudDatabase.record(for: recordID)
            guard group.hasVerifiedOwnership(currentUserID: currentUserID) else { throw CKError(.permissionFailure) }
            if let shareID = group.share?.recordID {
                share = try await privateCloudDatabase.record(for: shareID) as? CKShare
            } else {
                share = nil
            }
        } else {
            try await ensureSharedZoneExists()
            let creator = CKRecord.Reference(recordID: currentUserID, action: .none)
            let id = CKRecord.ID(recordName: UUID().uuidString, zoneID: sharedZoneID)
            group = CKRecord(recordType: .group, recordID: id)
            group[GroupKey.userCount] = 1
            group[GroupKey.creator] = creator
            share = nil
        }

        group[GroupKey.name] = title
        if let share { await Self.applyMetadata(to: share, group: group) }
        let url = URL.randomURL
        defer { if avatar != nil { try? FileManager.default.removeItem(at: url) } }
        if let avatar {
            try avatar.write(to: url, options: .atomic)
            group[GroupKey.avatar] = CKAsset(fileURL: url)
        }

        guard AccountScope.current() == accountScope else { throw CloudKitSyncError.remoteIdentityChanged }
        let records: [CKRecord] = [group, share].compactMap { $0 }
        let result = try await privateCloudDatabase.modifyRecords(saving: records, deleting: [], atomically: true)
        for saved in result.saveResults.values { _ = try saved.get() }
        guard let saved = try result.saveResults[group.recordID]?.get() else {
            throw CloudKitSyncError.missingShareReference
        }
        if let avatar {
            GroupAvatarCache.store(avatar, for: saved, scope: .private, account: accountScope)
        }
        await fetchAllGroups(afterChange: true)
        if let published = Current.cloudKitGroupsSubject.value?.first(where: { $0.recordID == saved.recordID }),
           (published.modificationDate ?? .distantPast) >= (saved.modificationDate ?? .distantPast),
           (published[GroupKey.name] as? String) == (saved[GroupKey.name] as? String) {
            return published
        }
        if AccountScope.current() == accountScope {
            Self.mergeSavedGroupIntoSnapshot(saved, account: Current.cloudKitUserSubject.value?.recordID)
            PhoneMedia.shared.groupsDidChange()
        }
        return Current.cloudKitGroupsSubject.value?.first { $0.recordID == saved.recordID } ?? saved
    }

    /// iCloud members read this encrypted field to reach the group's phones without its owner.
    private nonisolated static let roomField = "room"

    func saveRoomInvite(_ invite: Data, for group: UUID) async throws {
        guard let record = Current.cloudKitGroupsSubject.value?.first(where: {
            $0.isOwnedByCurrentUser && $0.share != nil && UUID(uuidString: $0.recordID.recordName) == group
        }) else { throw CloudKitSyncError.missingShareReference }
        let saved = try await privateCloudDatabase.record(for: record.recordID)
        guard saved.encryptedValues[Self.roomField] as? Data != invite else { return }
        saved.encryptedValues[Self.roomField] = invite
        let result = try await privateCloudDatabase.modifyRecords(saving: [saved], deleting: [])
        for save in result.saveResults.values { _ = try save.get() }
    }

    func roomInvite(for group: CKRecord) async throws -> Data? {
        try await sharedCloudDatabase.record(for: group.recordID).encryptedValues[Self.roomField] as? Data
    }

    /// Merges a freshly saved owned group into the in-memory group snapshot whenever a post-save
    /// CloudKit refresh fails or lags, so downstream consumers immediately observe it (F107).
    @MainActor
    static func mergeSavedGroupIntoSnapshot(
        _ saved: CKRecord,
        account: CKRecord.ID?,
        subject: CurrentValueSubject<[CKRecord]?, Never> = Current.cloudKitGroupsSubject
    ) {
        let existing = Self.previousGroups(subject.value, for: account, loadedAccount: Self.groupSnapshotAccount)
        let merged = Self.deduplicatedSortedGroups(existing + [saved])
        Self.groupSnapshotAccount = account
        subject.send(merged)
    }

    nonisolated static func requiresPublicLinkUpgrade(for share: CKShare) -> Bool {
        share.publicPermission != .readWrite
    }

    /// Only an explicit owner action can create or expose a publicly joinable iCloud invite link.
    /// Existing private or read-only shares throw `shareLinkNotPublic` unless the owner explicitly confirms upgrading.
    func createOrReuseInvitationURL(for group: CKRecord, allowPublicUpgrade: Bool = false) async throws -> URL {
        let share = try await ownedGroupShare(for: group, mode: .publicLink(allowUpgrade: allowPublicUpgrade))
        guard share.publicPermission == .readWrite, let url = share.url else {
            throw CloudKitSyncError.missingShareURL
        }
        return url
    }

    private enum SharingMode {
        case manage
        case publicLink(allowUpgrade: Bool)
    }

    private func ownedGroupShare(for group: CKRecord, mode: SharingMode) async throws -> CKShare {
        guard group.recordType == .group, group.isOwnedByCurrentUser else {
            throw CloudKitSyncError.missingShareReference
        }
        let (currentUserID, accountScope) = try await verifiedLiveAccountScope()
        // The editor can outlive a revoked link. Use the saved record, never unsaved edits.
        let saved = try await privateCloudDatabase.record(for: group.recordID)
        guard saved.hasVerifiedOwnership(currentUserID: currentUserID) else {
            throw CKError(.permissionFailure)
        }
        if let shareID = saved.share?.recordID {
            guard let share = try await privateCloudDatabase.record(for: shareID) as? CKShare else {
                throw CloudKitSyncError.missingShareReference
            }
            var upgraded = false
            if case let .publicLink(allowUpgrade) = mode, Self.requiresPublicLinkUpgrade(for: share) {
                guard allowUpgrade else { throw CloudKitSyncError.shareLinkNotPublic }
                share.publicPermission = .readWrite
                upgraded = true
            }
            let changed = await Self.applyMetadata(to: share, group: saved)
            guard AccountScope.current() == accountScope else { throw CloudKitSyncError.remoteIdentityChanged }
            guard changed || upgraded else { return share }
            guard let updated = try await privateCloudDatabase.save(share) as? CKShare else {
                throw CloudKitSyncError.missingShareReference
            }
            return updated
        }

        let share = CKShare(rootRecord: saved)
        if case .publicLink = mode { share.publicPermission = .readWrite }
        await Self.applyMetadata(to: share, group: saved)
        guard AccountScope.current() == accountScope else { throw CloudKitSyncError.remoteIdentityChanged }
        let result = try await privateCloudDatabase.modifyRecords(saving: [saved, share], deleting: [], atomically: true)
        for value in result.saveResults.values { _ = try value.get() }
        guard let created = try result.saveResults[share.recordID]?.get() as? CKShare else {
            throw CloudKitSyncError.missingShareReference
        }
        Task { await fetchAllGroups(afterChange: true) }
        return created
    }

    /// Resolves the CloudKit share URL for Tap to Pair.
    func ensureShareURL(for group: CKRecord) async throws -> URL {
        guard let shareRecordID = group.share?.recordID else {
            throw CloudKitSyncError.missingShareReference
        }

        let db = database(for: group)
        guard let share = try await db.record(for: shareRecordID) as? CKShare else {
            throw CloudKitSyncError.missingShareReference
        }

        var activeShare = share
        if group.isOwnedByCurrentUser {
            activeShare = try await updateShareMetadataIfNeeded(activeShare, group: group, refreshThumbnail: true)
        }

        guard let url = activeShare.url else {
            throw CloudKitSyncError.missingShareURL
        }
        return url
    }

    /// Background refresh and recipient lookup only need new artwork when a title changes.
    @discardableResult
    func updateShareMetadataIfNeeded(_ share: CKShare, group: CKRecord, refreshThumbnail: Bool = false) async throws -> CKShare {
        guard group.isOwnedByCurrentUser else { return share }
        guard try await verifyGroupOwnership(group) else { throw CKError(.permissionFailure) }
        guard await Self.applyMetadata(to: share, group: group, refreshThumbnail: refreshThumbnail) else { return share }
        if let saved = try await privateCloudDatabase.save(share) as? CKShare {
            return saved
        }
        return share
    }

    /// Refresh legacy avatar thumbnails even when the title already matches. Never change permissions.
    @discardableResult
    static func applyMetadata(to share: CKShare, group: CKRecord, refreshThumbnail: Bool = true) async -> Bool {
        let previousTitle = share[CKShare.SystemFieldKey.title] as? String
        // A partial group fetch must not replace a saved title with a placeholder.
        let title = GroupName.usable(group[GroupKey.name] as? String) ?? previousTitle ?? "Group"
        let renamed = previousTitle != title
        guard renamed || refreshThumbnail else { return false }
        let thumbnail = await GroupInvitation.thumbnail(for: title)
        if renamed { share[CKShare.SystemFieldKey.title] = title }
        guard (share[CKShare.SystemFieldKey.thumbnailImageData] as? Data) != thumbnail else { return renamed }
        share[CKShare.SystemFieldKey.thumbnailImageData] = thumbnail
        return true
    }

    nonisolated static let sharedZoneName = "SharedZone"

    /// Restricts accepted CloudKit shares strictly to `Group` records in `SharedZone` inside Flashpaper's
    /// container, rejecting ephemeral `PhoneDelivery` shares in `PhoneDeliveries` (F036).
    nonisolated static func isAllowedGroupShare(
        containerIdentifier: String,
        zoneName: String,
        rootRecordType: CKRecord.RecordType?
    ) -> Bool {
        guard containerIdentifier == flashpaperContainerIdentifier,
              zoneName == sharedZoneName else {
            return false
        }
        if let rootRecordType {
            return rootRecordType == .group
        }
        return true
    }

    nonisolated static func isAllowedGroupShareMetadata(_ metadata: CKShare.Metadata) -> Bool {
        isAllowedGroupShare(
            containerIdentifier: metadata.containerIdentifier,
            zoneName: metadata.share.recordID.zoneID.zoneName,
            rootRecordType: metadata.rootRecord?.recordType
        )
    }

    private func fetchGroupShareMetadata(for shareURL: URL) async throws -> CKShare.Metadata {
        let operation = CKFetchShareMetadataOperation(shareURLs: [shareURL])
        operation.shouldFetchRootRecord = true
        operation.rootRecordDesiredKeys = [GroupKey.name.rawValue]
        let (stream, continuation) = AsyncThrowingStream<CKShare.Metadata, Error>.makeStream()
        operation.perShareMetadataResultBlock = { _, result in
            switch result {
            case let .success(metadata):
                continuation.yield(metadata)
            case let .failure(error):
                continuation.finish(throwing: error)
            }
        }
        operation.fetchShareMetadataResultBlock = { result in
            if case let .failure(error) = result {
                continuation.finish(throwing: error)
            } else {
                continuation.finish()
            }
        }
        add(operation)
        var iterator = stream.makeAsyncIterator()
        guard let metadata = try await iterator.next() else {
            throw CloudKitSyncError.missingShareReference
        }
        return metadata
    }

    /// Accepts a CloudKit group share strictly within Flashpaper's pinned CloudKit container,
    /// `SharedZone`, and `Group` root record type (F036).
    func acceptGroupShare(from shareURL: URL,
                          expectedContainerIdentifier: String? = nil) async throws -> GroupJoinOutcome {
        if let expectedContainerIdentifier, expectedContainerIdentifier != Self.flashpaperContainerIdentifier {
            throw CloudKitSyncError.missingShareReference
        }
        let metadata = try await fetchGroupShareMetadata(for: shareURL)
        guard Self.isAllowedGroupShareMetadata(metadata),
              metadata.rootRecord?.recordType == .group else {
            throw CloudKitSyncError.missingShareReference
        }
        return try await acceptGroupShare(metadata)
    }

    func acceptGroupShare(_ metadata: CKShare.Metadata) async throws -> GroupJoinOutcome {
        guard Self.isAllowedGroupShareMetadata(metadata) else {
            throw CloudKitSyncError.missingShareReference
        }
        if let rootRecord = metadata.rootRecord {
            guard rootRecord.recordType == .group else {
                throw CloudKitSyncError.missingShareReference
            }
        } else if let shareURL = metadata.share.url {
            let verified = try await fetchGroupShareMetadata(for: shareURL)
            guard Self.isAllowedGroupShareMetadata(verified),
                  verified.rootRecord?.recordType == .group else {
                throw CloudKitSyncError.missingShareReference
            }
        }
        let metadataTitle = metadata.share[CKShare.SystemFieldKey.title] as? String

        if metadata.participantRole == .owner || metadata.participantStatus == .accepted {
            await CKContainer.flashpaper.fetchAllGroups(afterChange: true)
            return .alreadyMember(groupName: metadataTitle)
        }

        let acceptedShare = try await accept(metadata)
        let finalTitle = (acceptedShare[CKShare.SystemFieldKey.title] as? String) ?? metadataTitle

        // A foreground scan may have started before accept() made this zone visible.
        // Don't hold the invitation queue open for an inbox download.
        Task {
            await CKContainer.flashpaper.bootstrapKeys()
            await CKContainer.flashpaper.subscribeToInbox()
            await CKContainer.flashpaper.fetchUnreadMessages(silent: true, triggeredByPush: true)
        }
        await CKContainer.flashpaper.fetchAllGroups(afterChange: true)

        return .joined(groupName: finalTitle)
    }

    nonisolated static func groupChildDeletionPlan(records: [CKRecord], groupID: CKRecord.ID) -> [CKRecord.ID] {
        let envelopes = records.filter {
            $0.recordType == .videoEnvelope && $0.parent?.recordID == groupID
        }
        let envelopeIDs = Set(envelopes.map(\.recordID))
        let receipts = records.filter { record in
            guard record.recordType == .videoReceipt else { return false }
            if let parent = record.parent?.recordID, parent == groupID || envelopeIDs.contains(parent) { return true }
            guard let reference = record[MessageKey.videoReference] as? CKRecord.Reference else { return false }
            return envelopeIDs.contains(reference.recordID)
        }
        let messages = records.filter {
            $0.recordType == .message && $0.parent?.recordID == groupID
        }
        return receipts.map(\.recordID) + envelopes.map(\.recordID) + messages.map(\.recordID)
    }

    @discardableResult
    func removeGroup(recordID: CKRecord.ID) async -> Bool {
        do {
            let (currentUserID, accountScope) = try await verifiedLiveAccountScope()
            let group = try await privateCloudDatabase.record(for: recordID)
            guard group.hasVerifiedOwnership(currentUserID: currentUserID) else { return false }
            try await Self.deleteGroupAfterChildren(fetchChildIDs: {
                let zoneRecords = try await self.fetchAllRecordsInZone(
                    zoneID: recordID.zoneID,
                    in: self.privateCloudDatabase,
                    recordType: .message,
                    including: [.videoEnvelope, .videoReceipt],
                    desiredKeys: [MessageKey.videoReference.rawValue],
                    account: accountScope,
                    allowsPartialRecordFailures: false
                )
                return Self.groupChildDeletionPlan(records: zoneRecords, groupID: recordID)
            }, deleteChildren: { ids in
                let result = try await self.privateCloudDatabase.modifyRecords(saving: [], deleting: ids, atomically: false)
                for (_, deletion) in result.deleteResults {
                    if case let .failure(error) = deletion, (error as? CKError)?.code != .unknownItem {
                        throw error
                    }
                }
            }, deleteGroup: {
                try await Self.deleteShareAndGroup(
                    shareID: group.share?.recordID,
                    deleteRecord: { _ = try await self.privateCloudDatabase.deleteRecord(withID: $0) },
                    groupID: recordID
                )
            })
            await PeerPush.shared.deletedGroupAndNotify(recordID.recordName)
            await fetchAllGroups(afterChange: true)
            return true
        } catch {
            AppLogger.cloudKit.error("Failed removing group: \(error.localizedDescription, privacy: .private)")
            return false
        }
    }

    static func deleteGroupAfterChildren(fetchChildIDs: () async throws -> [CKRecord.ID],
                                         deleteChildren: ([CKRecord.ID]) async throws -> Void,
                                         deleteGroup: () async throws -> Void) async throws {
        let childIDs = try await fetchChildIDs()
        for chunk in childIDs.chunked(into: 50) {
            try await deleteChildren(chunk)
        }
        try await deleteGroup()
    }

    /// Explicitly deletes the group's `CKShare` first so CloudKit immediately revokes every iCloud
    /// participant's access, then removes the root `Group` record.
    static func deleteShareAndGroup(shareID: CKRecord.ID?,
                                    deleteRecord: (CKRecord.ID) async throws -> Void,
                                    groupID: CKRecord.ID) async throws {
        if let shareID {
            do {
                try await deleteRecord(shareID)
            } catch let error as CKError where error.code == .unknownItem {
                // Share already removed.
            }
        }
        do {
            try await deleteRecord(groupID)
        } catch let error as CKError where error.code == .unknownItem {
            // Group record already removed.
        }
    }

    @discardableResult
    func leaveGroup(record: CKRecord) async -> Bool {
        guard !record.isOwnedByCurrentUser,
              let shareRecordID = record.share?.recordID else {
            return false
        }

        do {
            _ = try await sharedCloudDatabase.deleteRecord(withID: shareRecordID)
            await fetchAllGroups(afterChange: true)
            return true
        } catch {
            AppLogger.cloudKit.error("Failed leaving shared group: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    func manage(group record: CKRecord, sender: UIViewController) async {
        do {
            let share: CKShare
            if record.isOwnedByCurrentUser {
                share = try await ownedGroupShare(for: record, mode: .manage)
            } else {
                guard let shareID = record.share?.recordID,
                      let existing = try await sharedCloudDatabase.record(for: shareID) as? CKShare else { return }
                share = existing
            }

            guard !Task.isCancelled, sender.canPresentGroupShare else { return }
            let coordinator = CloudSharingCoordinator.shared
            coordinator.currentTitle = share[CKShare.SystemFieldKey.title] as? String ?? GroupInvitation.name(of: record)
            coordinator.currentThumbnailData = share[CKShare.SystemFieldKey.thumbnailImageData] as? Data

            let controller = UICloudSharingController(share: share, container: self)
            controller.availablePermissions = [.allowPublic, .allowPrivate, .allowReadWrite]
            controller.delegate = coordinator
            configurePopover(for: controller, sourceView: sender.view)

            sender.present(controller, animated: true)
        } catch {
            guard !Task.isCancelled, sender.canPresentGroupShare else { return }
            AppLogger.cloudKit.error("Failed opening share controller for group: \(error.localizedDescription, privacy: .public)")
            presentErrorAlert(on: sender, message: error.localizedDescription)
        }
    }

    func fetchAllGroups(afterChange: Bool = false) async {
        let account = Current.cloudKitUserSubject.value?.recordID
        let expectedScope = AccountScope.current()
        let accountChanged = Self.groupRefreshAccount != account
        Self.groupRefreshAccount = account
        if accountChanged { Current.cloudKitGroupsSubject.send(nil) }
        await Self.groupRefresh.request(afterChange: afterChange || accountChanged) {
            // A queued follow-up read is part of the same initial load.
            if Current.cloudKitGroupsSubject.value == nil, !Current.loadingInitialGroups.value {
                Current.loadingInitialGroups.send(true)
            }
            defer {
                if !Self.groupRefresh.hasPendingRefresh, Current.loadingInitialGroups.value {
                    Current.loadingInitialGroups.send(false)
                }
            }
            let previous = Self.previousGroups(
                Current.cloudKitGroupsSubject.value, for: account, loadedAccount: Self.groupSnapshotAccount
            )
            guard let (groups, ownedZoneLoaded, verifiedScope) = await self.loadGroups(
                previous: previous,
                expectedScope: expectedScope
            ),
                  !Self.groupRefresh.hasPendingRefresh,
                  AccountScope.current() == verifiedScope,
                  account == Current.cloudKitUserSubject.value?.recordID else { return }
            for removed in Self.removedOwnedGroups(previous: previous, current: groups) {
                PeerPush.shared.deletedGroup(removed.recordID.recordName)
            }
            // The in-memory snapshot is empty on launch and after an account switch. A complete read
            // of the owned zone is authoritative, so close paired memberships of groups it lacks.
            if ownedZoneLoaded {
                PeerPush.shared.reconcileOwnedGroups(present: Self.ownedGroupIDs(groups))
            }
            Self.groupSnapshotAccount = account
            Current.cloudKitGroupsSubject.send(groups)
            // Phones that joined without iCloud get the roster and picture from this snapshot.
            PhoneMedia.shared.groupsDidChange()
            let rooms = PeerPush.shared.rooms
            rooms.refresh()
            Task {
                await rooms.groupsLoaded(groups, userRecordName: verifiedScope.recordName) { try await self.roomInvite(for: $0) }
            }
        }.value
    }

    @concurrent
    private func loadGroups(previous: [CKRecord],
                            expectedScope: AccountScope?) async -> (groups: [CKRecord], ownedZoneLoaded: Bool, scope: AccountScope)? {
        do {
            let (currentUserID, accountScope) = try await verifiedLiveAccountScope()
            if let expectedScope, expectedScope != accountScope { return nil }

            // Group records share a zone with messages. Exclude all message assets.
            let groupKeys = GroupKey.allCases.map(\.rawValue)
            var groups = [CKRecord]()
            var groupScopes = [CKDatabase.Scope]()
            var failedZones = Set<CKRecordZone.ID>()
            var loadedAnyZone = false

            // Fetch groups owned by the current user from privateCloudDatabase using zone changes (no query index needed).
            do {
                try await ensureSharedZoneExists()
                var ownedGroups = try await fetchAllRecordsInZone(
                    zoneID: sharedZoneID,
                    in: privateCloudDatabase,
                    recordType: .group,
                    desiredKeys: groupKeys,
                    account: accountScope
                ).filter { $0.hasVerifiedOwnership(currentUserID: currentUserID) }
                GroupAvatarCache.cacheReadableAvatars(for: ownedGroups, scope: .private, account: accountScope)
                let missingOwnedAvatars = GroupAvatarCache.recordsNeedingAvatarRefetch(
                    in: ownedGroups,
                    scope: .private,
                    account: accountScope
                )
                if !missingOwnedAvatars.isEmpty,
                   let refetched = try? await fetchRecordsIfPresent(for: missingOwnedAvatars, in: privateCloudDatabase) {
                    let validRefetched = refetched.values.filter { $0.hasVerifiedOwnership(currentUserID: currentUserID) }
                    GroupAvatarCache.cacheReadableAvatars(for: Array(validRefetched), scope: .private, account: accountScope)
                    ownedGroups = ownedGroups.map { refetched[$0.recordID] ?? $0 }
                }
                groups += ownedGroups
                groupScopes.append(contentsOf: repeatElement(.private, count: ownedGroups.count))
                loadedAnyZone = true
                // One request per batch instead of a network round trip per tile.
                let shareIDs = ownedGroups.compactMap { $0.share?.recordID }
                let shares = try? await fetchRecordsIfPresent(for: shareIDs, in: privateCloudDatabase)
                for record in ownedGroups {
                    if let shareID = record.share?.recordID,
                       let share = shares?[shareID] as? CKShare {
                        _ = try? await updateShareMetadataIfNeeded(share, group: record)
                        if let id = UUID(uuidString: record.recordID.recordName),
                           let members = try? MessageRoutingHelper.recipientRecordIDs(
                               from: share.participants, currentUserParticipant: share.currentUserParticipant,
                               currentUserRecordID: currentUserID
                           ) {
                            await PeerPush.shared.rooms.cloudParticipantsChanged(id, userRecordNames: Set(members.map(\.recordName)))
                        }
                    }
                }
            } catch {
                failedZones.insert(sharedZoneID)
                AppLogger.cloudKit.error("Failed fetching owned groups: \(error.localizedDescription, privacy: .public)")
            }

            // Fetch groups shared with the current user from sharedCloudDatabase strictly across SharedZone zones (F036).
            do {
                let zones = try await sharedCloudDatabase.allRecordZones()
                    .filter { $0.zoneID.zoneName == sharedZoneID.zoneName }
                for zone in zones {
                    do {
                        var sharedGroups = try await fetchAllRecordsInZone(
                            zoneID: zone.zoneID,
                            in: sharedCloudDatabase,
                            recordType: .group,
                            desiredKeys: groupKeys,
                            account: accountScope
                        )
                        GroupAvatarCache.cacheReadableAvatars(for: sharedGroups, scope: .shared, account: accountScope)
                        let missingSharedAvatars = GroupAvatarCache.recordsNeedingAvatarRefetch(
                            in: sharedGroups,
                            scope: .shared,
                            account: accountScope
                        )
                        if !missingSharedAvatars.isEmpty,
                           let refetched = try? await fetchRecordsIfPresent(for: missingSharedAvatars, in: sharedCloudDatabase) {
                            GroupAvatarCache.cacheReadableAvatars(for: Array(refetched.values), scope: .shared, account: accountScope)
                            sharedGroups = sharedGroups.map { refetched[$0.recordID] ?? $0 }
                        }
                        groups += sharedGroups
                        groupScopes.append(contentsOf: repeatElement(.shared, count: sharedGroups.count))
                        loadedAnyZone = true
                    } catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
                        continue
                    } catch {
                        failedZones.insert(zone.zoneID)
                        AppLogger.cloudKit.error("Failed fetching shared groups in zone \(zone.zoneID.zoneName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                    }
                }
            } catch {
                failedZones.formUnion(previous.filter { !$0.isOwnedByCurrentUser }.map { $0.recordID.zoneID })
                AppLogger.cloudKit.error("Failed listing shared zones: \(error.localizedDescription, privacy: .public)")
            }

            guard AccountScope.current() == accountScope else { return nil }
            guard loadedAnyZone || !previous.isEmpty else { return nil }
            let merged = Self.mergedGroups(groups, scopes: groupScopes, previous: previous, failedZones: failedZones)
            if failedZones.isEmpty {
                GroupAvatarCache.prune(
                    retaining: merged,
                    scopes: merged.map { ScopedCloudKitRecordID(record: $0).scope },
                    account: accountScope
                )
            }
            return (merged, !failedZones.contains(sharedZoneID), accountScope)
        } catch {
            AppLogger.cloudKit.error("Failed fetching groups: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    nonisolated static func previousGroups(_ groups: [CKRecord]?, for account: CKRecord.ID?,
                                           loadedAccount: CKRecord.ID?) -> [CKRecord] {
        account == loadedAccount ? groups ?? [] : []
    }

    nonisolated static func ownedGroupIDs(_ groups: [CKRecord]) -> Set<UUID> {
        Set(groups.filter { $0.recordType == .group && $0.isOwnedByCurrentUser }
            .compactMap { UUID(uuidString: $0.recordID.recordName) })
    }

    nonisolated static func removedOwnedGroups(previous: [CKRecord], current: [CKRecord]) -> [CKRecord] {
        let currentIDs = Set(current.map(\.recordID))
        return previous.filter { $0.isOwnedByCurrentUser && !currentIDs.contains($0.recordID) }
    }

    // A successfully scanned empty zone is authoritative. A failed read is not a deletion.
    nonisolated static func mergedGroups(_ groups: [CKRecord], scopes: [CKDatabase.Scope]? = nil,
                                        previous: [CKRecord], failedZones: Set<CKRecordZone.ID>) -> [CKRecord] {
        let retained = previous.filter { failedZones.contains($0.recordID.zoneID) }
        let combinedScopes = (scopes ?? groups.map { ScopedCloudKitRecordID(record: $0).scope })
            + retained.map { ScopedCloudKitRecordID(record: $0).scope }
        return deduplicatedSortedGroups(groups + retained, scopes: combinedScopes)
    }

    nonisolated static func deduplicatedSortedGroups(_ records: [CKRecord],
                                                      scopes: [CKDatabase.Scope]? = nil) -> [CKRecord] {
        var unique = [ScopedCloudKitRecordID: CKRecord]()
        for (index, record) in records.enumerated() {
            let inferredScope = ScopedCloudKitRecordID(record: record).scope
            let scope = scopes?.indices.contains(index) == true ? scopes?[index] ?? inferredScope : inferredScope
            let identity = ScopedCloudKitRecordID(scope: scope, recordID: record.recordID)
            if let existing = unique[identity] {
                if (record.modificationDate ?? .distantPast) >= (existing.modificationDate ?? .distantPast) {
                    unique[identity] = record
                }
            } else {
                unique[identity] = record
            }
        }
        return unique.values.sorted { lhs, rhs in
            let lhsDate = lhs.creationDate ?? .distantPast
            let rhsDate = rhs.creationDate ?? .distantPast
            if lhsDate != rhsDate { return lhsDate < rhsDate }
            if lhs.recordID.recordName != rhs.recordID.recordName {
                return lhs.recordID.recordName < rhs.recordID.recordName
            }
            if lhs.recordID.zoneID.ownerName != rhs.recordID.zoneID.ownerName {
                return lhs.recordID.zoneID.ownerName < rhs.recordID.zoneID.ownerName
            }
            return lhs.recordID.zoneID.zoneName < rhs.recordID.zoneID.zoneName
        }
    }

    // MARK: - Private

    private func configurePopover(for controller: UIViewController, sourceView: UIView?) {
        guard let popover = controller.popoverPresentationController, let sourceView else { return }
        popover.sourceView = sourceView
        popover.sourceRect = CGRect(x: sourceView.bounds.midX, y: sourceView.bounds.midY, width: 1, height: 1)
        popover.permittedArrowDirections = []
    }

    private func presentErrorAlert(on viewController: UIViewController, message: String) {
        Haptics.play(.error)
        let alert = UIAlertController(title: L10n.titleIcloud, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default) { _ in Haptics.play(.tap) })
        viewController.present(alert, animated: true)
    }
}
