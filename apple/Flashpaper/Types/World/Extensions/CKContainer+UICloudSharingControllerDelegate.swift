// CKContainer+UICloudSharingControllerDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import os
import UIKit

extension UIViewController {
    /// CloudKit may finish after the user has closed the menu, opened another
    /// sheet, or followed a link into another app.
    var canPresentGroupShare: Bool {
        // A sheet transition can temporarily leave a visible scene inactive.
        guard let window = viewIfLoaded?.window, !window.isHidden,
              let state = window.windowScene?.activationState,
              state == .foregroundActive || state == .foregroundInactive,
              presentedViewController == nil, !isBeingDismissed, !isMovingFromParent else { return false }
        guard let navigationController else { return true }
        return navigationController.visibleViewController === self && !navigationController.isBeingDismissed
    }
}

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
            await CKContainer.flashpaper.fetchAllGroups(afterChange: true)
        }
    }

    func cloudSharingControllerDidStopSharing(_: UICloudSharingController) {
        Haptics.play(.success)
        onShareDidChange?()
        Task {
            await CKContainer.flashpaper.fetchAllGroups(afterChange: true)
        }
    }

    func itemTitle(for _: UICloudSharingController) -> String? {
        currentTitle ?? L10n.titleJoinGroup
    }

    func itemThumbnailData(for _: UICloudSharingController) -> Data? {
        currentThumbnailData ?? UIImage(systemName: "video.fill")?.pngData()
    }
}
