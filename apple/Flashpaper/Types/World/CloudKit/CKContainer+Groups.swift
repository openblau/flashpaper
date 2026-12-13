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
    /// Save the group and its invitation together. A nil avatar keeps the existing asset.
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
            share = CKShare(rootRecord: group)
            share?.publicPermission = .readWrite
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
        await fetchAllGroups()
        return Current.cloudKitGroupsSubject.value?.first { $0.recordID == saved.recordID } ?? saved
    }

    // Preparing a share sheet must not change who can access a group.
    func invitationURL(for group: CKRecord) async throws -> URL {
        guard group.isOwnedByCurrentUser, let shareID = group.share?.recordID,
              let share = try await privateCloudDatabase.record(for: shareID) as? CKShare else {
            throw CloudKitSyncError.missingShareReference
        }
        guard share.publicPermission == .readWrite, let url = share.url else {
            throw CloudKitSyncError.missingShareURL
        }
        return url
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
            activeShare = try await upgradeShareToReadWriteIfNeeded(activeShare, group: group)
        }

        guard let url = activeShare.url else {
            throw CloudKitSyncError.missingShareURL
        }
        return url
    }

    /// Ensures owned group shares grant `.readWrite` to both public joiners and already-accepted participants
    /// so every member can post and clean up encrypted messages directly inside the shared group zone.
    @discardableResult
    func upgradeShareToReadWriteIfNeeded(_ share: CKShare, group: CKRecord) async throws -> CKShare {
        guard group.isOwnedByCurrentUser else { return share }
        var needsSave = false

        if share.publicPermission != .readWrite {
            share.publicPermission = .readWrite
            needsSave = true
        }
        if let title = group[GroupKey.name] as? String, !title.isEmpty,
           (share[CKShare.SystemFieldKey.title] as? String) != title {
            share[CKShare.SystemFieldKey.title] = title
            needsSave = true
        }
        for participant in share.participants where participant.role != .owner && participant.permission != .readWrite {
            participant.permission = .readWrite
            needsSave = true
        }

        guard needsSave else { return share }
        if let saved = try await privateCloudDatabase.save(share) as? CKShare {
            return saved
        }
        return share
    }

    /// Accepts a CloudKit group share directly from a `CKShare` URL received via Tap-to-Pair.
    func acceptGroupShare(from shareURL: URL,
                          expectedContainerIdentifier: String? = nil) async throws -> GroupJoinOutcome {
        let targetContainer = expectedContainerIdentifier.map { CKContainer(identifier: $0) } ?? self
        let metadata = try await targetContainer.shareMetadata(for: shareURL)
        return try await targetContainer.acceptGroupShare(metadata)
    }

    func acceptGroupShare(_ metadata: CKShare.Metadata) async throws -> GroupJoinOutcome {
        let metadataTitle = metadata.share[CKShare.SystemFieldKey.title] as? String

        if metadata.participantRole == .owner || metadata.participantStatus == .accepted {
            await CKContainer.flashpaper.fetchAllGroups()
            return .alreadyMember(groupName: metadataTitle)
        }

        let acceptedShare = try await accept(metadata)
        let finalTitle = (acceptedShare[CKShare.SystemFieldKey.title] as? String) ?? metadataTitle

        await CKContainer.flashpaper.bootstrapKeys()
        await CKContainer.flashpaper.fetchAllGroups()
        await CKContainer.flashpaper.subscribeToInbox()
        await CKContainer.flashpaper.fetchUnreadMessages()

        return .joined(groupName: finalTitle)
    }

    @discardableResult
    func removeGroup(recordID: CKRecord.ID) async -> Bool {
        do {
            _ = try await privateCloudDatabase.deleteRecord(withID: recordID)
            await fetchAllGroups()
            return true
        } catch {
            AppLogger.cloudKit.error("Failed removing group: \(error.localizedDescription, privacy: .public)")
            return false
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
            await fetchAllGroups()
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
            let thumbnailData = loadGroupThumbnailData(from: record)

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
            controller.availablePermissions = [.allowPublic, .allowReadWrite]
            controller.delegate = coordinator
            configurePopover(for: controller, sourceView: sender.view)

            sender.present(controller, animated: true)
        } catch {
            AppLogger.cloudKit.error("Failed opening share controller for group: \(error.localizedDescription, privacy: .public)")
            presentErrorAlert(on: sender, message: error.localizedDescription)
        }
    }

    func fetchAllGroups() async {
        do {
            let status = try await accountStatus()
            guard status == .available else { return }

            try await ensureSharedZoneExists()

            // Group records share a zone with messages. Exclude all message assets.
            let groupKeys = GroupKey.allCases.map(\.rawValue)
            var recordsByID = [CKRecord.ID: CKRecord]()

            // Fetch groups owned by the current user from privateCloudDatabase using zone changes (no query index needed).
            do {
                let ownedGroups = try await fetchAllRecordsInZone(
                    zoneID: sharedZoneID,
                    in: privateCloudDatabase,
                    recordType: .group,
                    desiredKeys: groupKeys
                )
                for record in ownedGroups {
                    recordsByID[record.recordID] = record
                    if let shareID = record.share?.recordID,
                       let share = try? await privateCloudDatabase.record(for: shareID) as? CKShare {
                        _ = try? await upgradeShareToReadWriteIfNeeded(share, group: record)
                    }
                }
            } catch {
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
                        for record in sharedGroups {
                            recordsByID[record.recordID] = record
                        }
                    } catch {
                        AppLogger.cloudKit.error("Failed fetching shared groups in zone \(zone.zoneID.zoneName, privacy: .public): \(error.localizedDescription, privacy: .public)")
                    }
                }
            } catch {
                AppLogger.cloudKit.error("Failed listing shared zones: \(error.localizedDescription, privacy: .public)")
            }

            let sortedGroups = Self.deduplicatedSortedGroups(Array(recordsByID.values))
            Current.cloudKitGroupsSubject.send(sortedGroups)
        } catch {
            AppLogger.cloudKit.error("Failed fetching groups: \(error.localizedDescription, privacy: .public)")
        }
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

    private func groupThumbnail(from data: Data) -> Data? {
        UIImage(data: data)?.preparingThumbnail(of: CGSize(width: 180, height: 180))?.jpegData(compressionQuality: 0.9)
    }

    private func loadGroupThumbnailData(from record: CKRecord) -> Data? {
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
