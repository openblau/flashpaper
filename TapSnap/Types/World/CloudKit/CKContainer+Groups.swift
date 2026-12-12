// CKContainer+Groups.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import os
import UIKit

nonisolated enum GroupJoinOutcome: Equatable, Sendable {
    case joined(groupName: String?)
    case alreadyMember(groupName: String?)
}

extension CKContainer {
    /// Creates a new owned group and its public read-only `CKShare` without presenting system share UI,
    /// ready for Tap-to-Pair proximity sharing.
    func createGroupForPairing(named name: String) async throws -> CKRecord {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw CloudKitSyncError.missingShareReference
        }

        try await ensureSharedZoneExists()
        let creatorReference = try await currentUserReference()

        let recordID = CKRecord.ID(recordName: UUID().uuidString, zoneID: sharedZoneID)
        let group = CKRecord(recordType: .group, recordID: recordID)
        group[GroupKey.name] = trimmed
        group[GroupKey.userCount] = 1
        group[GroupKey.creator] = creatorReference

        let share = CKShare(rootRecord: group)
        share.publicPermission = .readWrite
        share[CKShare.SystemFieldKey.title] = trimmed

        let result = try await privateCloudDatabase.modifyRecords(saving: [group, share], deleting: [])
        if case let .failure(error) = result.saveResults[recordID] {
            throw error
        }
        if case let .failure(error) = result.saveResults[share.recordID] {
            throw error
        }

        let savedGroup = (try? result.saveResults[recordID]?.get()) ?? group
        await fetchAllGroups()
        return savedGroup
    }

    /// Resolves (and ensures public read-only access for) the CloudKit share URL of `group` so nearby peers can join.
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
        let metadataTitle = metadata.share[CKShare.SystemFieldKey.title] as? String

        if metadata.participantRole == .owner || metadata.participantStatus == .accepted {
            await CKContainer.tapsnap.fetchAllGroups()
            return .alreadyMember(groupName: metadataTitle)
        }

        let acceptedShare = try await targetContainer.accept(metadata)
        let finalTitle = (acceptedShare[CKShare.SystemFieldKey.title] as? String) ?? metadataTitle

        await CKContainer.tapsnap.bootstrapKeys()
        await CKContainer.tapsnap.fetchAllGroups()
        await CKContainer.tapsnap.subscribeToInbox()
        await CKContainer.tapsnap.fetchUnreadMessages()

        return .joined(groupName: finalTitle)
    }

    func createNewGroup(with name: String, from viewController: UIViewController) async {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }

        do {
            try await ensureSharedZoneExists()
            let creatorReference = try await currentUserReference()

            let recordID = CKRecord.ID(recordName: UUID().uuidString, zoneID: sharedZoneID)
            let group = CKRecord(recordType: .group, recordID: recordID)
            group[GroupKey.name] = trimmed
            group[GroupKey.userCount] = 1
            group[GroupKey.creator] = creatorReference

            let share = CKShare(rootRecord: group)
            share.publicPermission = .readWrite
            share[CKShare.SystemFieldKey.title] = trimmed

            let result = try await privateCloudDatabase.modifyRecords(saving: [group, share], deleting: [])
            for saved in result.saveResults.values { _ = try saved.get() }
            Haptics.play(.success)

            let coordinator = CloudSharingCoordinator.shared
            coordinator.currentTitle = trimmed
            coordinator.currentThumbnailData = UIImage(systemName: "video.fill")?.pngData()

            let sharingController = UICloudSharingController(share: share, container: self)
            sharingController.availablePermissions = [.allowPublic, .allowReadWrite]
            sharingController.delegate = coordinator
            configurePopover(for: sharingController, sourceView: viewController.view)

            viewController.present(sharingController, animated: true)
            await fetchAllGroups()
        } catch {
            AppLogger.cloudKit.error("Failed creating new group: \(error.localizedDescription, privacy: .public)")
            presentErrorAlert(on: viewController, message: error.localizedDescription)
        }
    }

    @discardableResult
    func updateGroup(recordID: CKRecord.ID, image url: URL) async -> Bool {
        defer { try? FileManager.default.removeItem(at: url) }

        do {
            let groupRecord = try await privateCloudDatabase.record(for: recordID)
            groupRecord[GroupKey.avatar] = CKAsset(fileURL: url)
            _ = try await privateCloudDatabase.save(groupRecord)
            await fetchAllGroups()
            return true
        } catch {
            AppLogger.cloudKit.error("Failed updating group avatar: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    @discardableResult
    func updateGroup(recordID: CKRecord.ID, name: String) async -> Bool {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }

        do {
            let groupRecord = try await privateCloudDatabase.record(for: recordID)
            groupRecord[GroupKey.name] = trimmed
            _ = try await privateCloudDatabase.save(groupRecord)
            await fetchAllGroups()
            return true
        } catch {
            AppLogger.cloudKit.error("Failed renaming group: \(error.localizedDescription, privacy: .public)")
            return false
        }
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

            var recordsByID = [CKRecord.ID: CKRecord]()

            // Fetch groups owned by the current user from privateCloudDatabase using zone changes (no query index needed).
            do {
                let ownedGroups = try await fetchAllRecordsInZone(
                    zoneID: sharedZoneID,
                    in: privateCloudDatabase,
                    recordType: .group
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
                            recordType: .group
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

    private func loadGroupThumbnailData(from record: CKRecord) -> Data? {
        if let asset = record[GroupKey.avatar] as? CKAsset,
           let url = asset.fileURL,
           let data = try? Data(contentsOf: url) {
            return data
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
