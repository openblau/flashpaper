// CKContainer+Groups.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import os
import UIKit

nonisolated enum GroupJoinOutcome: Equatable, Sendable {
    case joined(groupName: String?)
    case alreadyMember(groupName: String?)
}

extension CKContainer {
    private static let groupRefresh = RefreshCoordinator()
    private static var groupRefreshAccount: CKRecord.ID?
    private static var groupSnapshotAccount: CKRecord.ID?

    /// New groups stay private. Keep existing iCloud memberships when editing older groups.
    func saveGroup(recordID: CKRecord.ID?, name: String, avatar: Data?) async throws -> CKRecord {
        let title = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { throw CocoaError(.validationMissingMandatoryProperty) }

        let group: CKRecord
        let share: CKShare?
        if let recordID {
            group = try await privateCloudDatabase.record(for: recordID)
            if let shareID = group.share?.recordID {
                share = try await privateCloudDatabase.record(for: shareID) as? CKShare
            } else {
                share = nil
            }
        } else {
            try await ensureSharedZoneExists()
            let creator = try await currentUserReference()
            let id = CKRecord.ID(recordName: UUID().uuidString, zoneID: sharedZoneID)
            group = CKRecord(recordType: .group, recordID: id)
            group[GroupKey.userCount] = 1
            group[GroupKey.creator] = creator
            share = nil
        }

        group[GroupKey.name] = title
        share?[CKShare.SystemFieldKey.title] = title
        let url = URL.randomURL
        defer { if avatar != nil { try? FileManager.default.removeItem(at: url) } }
        if let avatar {
            try avatar.write(to: url, options: .atomic)
            group[GroupKey.avatar] = CKAsset(fileURL: url)
            share?[CKShare.SystemFieldKey.thumbnailImageData] = groupThumbnail(from: avatar)
        }

        let records: [CKRecord] = [group, share].compactMap { $0 }
        let result = try await privateCloudDatabase.modifyRecords(saving: records, deleting: [], atomically: true)
        for saved in result.saveResults.values { _ = try saved.get() }
        guard let saved = try result.saveResults[group.recordID]?.get() else {
            throw CloudKitSyncError.missingShareReference
        }
        await fetchAllGroups(afterChange: true)
        return Current.cloudKitGroupsSubject.value?.first { $0.recordID == saved.recordID } ?? saved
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
            activeShare = try await updateShareMetadataIfNeeded(activeShare, group: group)
        }

        guard let url = activeShare.url else {
            throw CloudKitSyncError.missingShareURL
        }
        return url
    }

    /// Keeps the share title in sync without changing participant or public permissions.
    @discardableResult
    func updateShareMetadataIfNeeded(_ share: CKShare, group: CKRecord) async throws -> CKShare {
        guard group.isOwnedByCurrentUser else { return share }
        var needsSave = false

        if let title = group[GroupKey.name] as? String, !title.isEmpty,
           (share[CKShare.SystemFieldKey.title] as? String) != title {
            share[CKShare.SystemFieldKey.title] = title
            needsSave = true
        }

        guard needsSave else { return share }
        if let saved = try await privateCloudDatabase.save(share) as? CKShare {
            return saved
        }
        return share
    }

    /// Accepts a CloudKit group share strictly within Flashpaper's pinned CloudKit container.
    func acceptGroupShare(from shareURL: URL,
                          expectedContainerIdentifier: String? = nil) async throws -> GroupJoinOutcome {
        if let expectedContainerIdentifier, expectedContainerIdentifier != Self.flashpaperContainerIdentifier {
            throw CloudKitSyncError.missingShareReference
        }
        let metadata = try await shareMetadata(for: shareURL)
        guard metadata.containerIdentifier == Self.flashpaperContainerIdentifier else {
            throw CloudKitSyncError.missingShareReference
        }
        return try await acceptGroupShare(metadata)
    }

    func acceptGroupShare(_ metadata: CKShare.Metadata) async throws -> GroupJoinOutcome {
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

    @discardableResult
    func removeGroup(recordID: CKRecord.ID) async -> Bool {
        do {
            try await Self.deleteGroupAfterChildren(fetchChildIDs: {
                let zoneRecords = try await self.fetchAllRecordsInZone(
                    zoneID: recordID.zoneID,
                    in: self.privateCloudDatabase,
                    recordType: .message,
                    including: [.videoEnvelope, .videoReceipt],
                    desiredKeys: [],
                    allowsPartialRecordFailures: false
                )
                return zoneRecords.filter { $0.parent?.recordID == recordID }.map(\.recordID)
            }, deleteChildren: { ids in
                let result = try await self.privateCloudDatabase.modifyRecords(saving: [], deleting: ids, atomically: false)
                for (_, deletion) in result.deleteResults {
                    if case let .failure(error) = deletion, (error as? CKError)?.code != .unknownItem {
                        throw error
                    }
                }
            }, deleteGroup: {
                _ = try await self.privateCloudDatabase.deleteRecord(withID: recordID)
            })
            PeerPush.shared.deletedGroup(recordID.recordName)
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
        guard let shareRecordID = record.share?.recordID else { return }

        do {
            let db = database(for: record)
            guard let share = try await db.record(for: shareRecordID) as? CKShare else { return }

            let groupTitle = record[GroupKey.name] as? String ?? L10n.titleJoinGroup
            let thumbnailData = await loadGroupThumbnailData(from: record)
            guard !Task.isCancelled, sender.canPresentGroupShare else { return }

            if record.isOwnedByCurrentUser {
                share[CKShare.SystemFieldKey.title] = groupTitle
                if let thumbnailData {
                    share[CKShare.SystemFieldKey.thumbnailImageData] = thumbnailData
                }
            }

            let coordinator = CloudSharingCoordinator.shared
            coordinator.currentTitle = groupTitle
            coordinator.currentThumbnailData = thumbnailData

            let controller = UICloudSharingController(share: share, container: self)
            controller.availablePermissions = [.allowPrivate, .allowReadWrite]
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
            guard let groups = await self.loadGroups(previous: previous),
                  !Self.groupRefresh.hasPendingRefresh,
                  account == Current.cloudKitUserSubject.value?.recordID else { return }
            for removed in Self.removedOwnedGroups(previous: previous, current: groups) {
                PeerPush.shared.deletedGroup(removed.recordID.recordName)
            }
            Self.groupSnapshotAccount = account
            Current.cloudKitGroupsSubject.send(groups)
        }.value
    }

    @concurrent
    private func loadGroups(previous: [CKRecord]) async -> [CKRecord]? {
        do {
            let status = try await accountStatus()
            guard status == .available else { return nil }

            // Group records share a zone with messages. Exclude all message assets.
            let groupKeys = GroupKey.allCases.map(\.rawValue)
            var groups = [CKRecord]()
            var failedZones = Set<CKRecordZone.ID>()
            var loadedAnyZone = false

            // Fetch groups owned by the current user from privateCloudDatabase using zone changes (no query index needed).
            do {
                try await ensureSharedZoneExists()
                let ownedGroups = try await fetchAllRecordsInZone(
                    zoneID: sharedZoneID,
                    in: privateCloudDatabase,
                    recordType: .group,
                    desiredKeys: groupKeys
                )
                groups += ownedGroups
                loadedAnyZone = true
                // One request per batch instead of a network round trip per tile.
                let shareIDs = ownedGroups.compactMap { $0.share?.recordID }
                let shares = try? await fetchRecordsIfPresent(for: shareIDs, in: privateCloudDatabase)
                for record in ownedGroups {
                    if let shareID = record.share?.recordID,
                       let share = shares?[shareID] as? CKShare {
                        _ = try? await updateShareMetadataIfNeeded(share, group: record)
                    }
                }
            } catch {
                failedZones.insert(sharedZoneID)
                AppLogger.cloudKit.error("Failed fetching owned groups: \(error.localizedDescription, privacy: .public)")
            }

            // Fetch groups shared with the current user from sharedCloudDatabase across all shared zones.
            do {
                let zones = try await sharedCloudDatabase.allRecordZones()
                for zone in zones {
                    do {
                        let sharedGroups = try await fetchAllRecordsInZone(
                            zoneID: zone.zoneID,
                            in: sharedCloudDatabase,
                            recordType: .group,
                            desiredKeys: groupKeys
                        )
                        groups += sharedGroups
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

            guard loadedAnyZone || !previous.isEmpty else { return nil }
            return Self.mergedGroups(groups, previous: previous, failedZones: failedZones)
        } catch {
            AppLogger.cloudKit.error("Failed fetching groups: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    nonisolated static func previousGroups(_ groups: [CKRecord]?, for account: CKRecord.ID?,
                                           loadedAccount: CKRecord.ID?) -> [CKRecord] {
        account == loadedAccount ? groups ?? [] : []
    }

    nonisolated static func removedOwnedGroups(previous: [CKRecord], current: [CKRecord]) -> [CKRecord] {
        let currentIDs = Set(current.map(\.recordID))
        return previous.filter { $0.isOwnedByCurrentUser && !currentIDs.contains($0.recordID) }
    }

    // A successfully scanned empty zone is authoritative. A failed read is not a deletion.
    nonisolated static func mergedGroups(_ groups: [CKRecord], previous: [CKRecord],
                                        failedZones: Set<CKRecordZone.ID>) -> [CKRecord] {
        deduplicatedSortedGroups(groups + previous.filter { failedZones.contains($0.recordID.zoneID) })
    }

    nonisolated static func deduplicatedSortedGroups(_ records: [CKRecord]) -> [CKRecord] {
        var unique = [CKRecord.ID: CKRecord]()
        for record in records {
            if let existing = unique[record.recordID] {
                if (record.modificationDate ?? .distantPast) >= (existing.modificationDate ?? .distantPast) {
                    unique[record.recordID] = record
                }
            } else {
                unique[record.recordID] = record
            }
        }
        return unique.values.sorted { lhs, rhs in
            let lhsDate = lhs.creationDate ?? .distantPast
            let rhsDate = rhs.creationDate ?? .distantPast
            if lhsDate != rhsDate {
                return lhsDate < rhsDate
            }
            return lhs.recordID.recordName < rhs.recordID.recordName
        }
    }

    // MARK: - Private

    nonisolated private func groupThumbnail(from data: Data) -> Data? {
        UIImage(data: data)?.preparingThumbnail(of: CGSize(width: 180, height: 180))?.jpegData(compressionQuality: 0.9)
    }

    @concurrent
    private func loadGroupThumbnailData(from record: CKRecord) async -> Data? {
        if let asset = record[GroupKey.avatar] as? CKAsset,
           let url = asset.fileURL,
           let data = try? Data(contentsOf: url) {
            return groupThumbnail(from: data)
        }
        return UIImage(systemName: "person.2.fill",
                       withConfiguration: UIImage.SymbolConfiguration(scale: .large))?
            .withTintColor(.systemOrange, renderingMode: .alwaysOriginal)
            .pngData()
    }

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
