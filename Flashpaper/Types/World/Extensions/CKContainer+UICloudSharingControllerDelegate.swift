// CKContainer+UICloudSharingControllerDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import os
import UIKit

/// Retained delegate coordinator for `UICloudSharingController`, avoiding retroactive protocol conformance on `CKContainer`.
final class CloudSharingCoordinator: NSObject, UICloudSharingControllerDelegate {
    static let shared = CloudSharingCoordinator()

    var currentTitle: String?
    var currentThumbnailData: Data?
    var onShareDidChange: (() -> Void)?

    func cloudSharingController(_: UICloudSharingController, failedToSaveShareWithError error: Error) {
        Haptics.play(.error)
        AppLogger.cloudKit.error("Failed to save CloudKit share: \(error.localizedDescription, privacy: .public)")
    }

    func cloudSharingControllerDidSaveShare(_: UICloudSharingController) {
        Haptics.play(.success)
        onShareDidChange?()
        Task {
            await CKContainer.flashpaper.fetchAllGroups()
        }
    }

    func cloudSharingControllerDidStopSharing(_: UICloudSharingController) {
        Haptics.play(.success)
        onShareDidChange?()
        Task {
            await CKContainer.flashpaper.fetchAllGroups()
        }
    }

    func itemTitle(for _: UICloudSharingController) -> String? {
        currentTitle ?? L10n.titleJoinGroup
    }

    func itemThumbnailData(for _: UICloudSharingController) -> Data? {
        currentThumbnailData ?? UIImage(systemName: "video.fill")?.pngData()
    }
}
