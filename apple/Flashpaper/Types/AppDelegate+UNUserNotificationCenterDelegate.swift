// AppDelegate+UNUserNotificationCenterDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit
import UserNotifications

nonisolated enum NotificationCallbackBudget {
    @MainActor
    static func run(seconds: TimeInterval = 10, work: @escaping @MainActor () async -> Void) async {
        await withTaskGroup(of: Void.self) { group in
            group.addTask { await work() }
            group.addTask {
                try? await Task.sleep(for: .seconds(seconds))
            }
            await group.next()
            group.cancelAll()
        }
    }
}

extension AppDelegate: UNUserNotificationCenterDelegate {
    // UIKit may update the scene snapshot inside the completion handler. Swift's
    // nonisolated async delegate bridge can invoke it on a worker thread.
    nonisolated func userNotificationCenter(
        _: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping @Sendable (UNNotificationPresentationOptions) -> Void
    ) {
        let request = notification.request
        let peer = Self.peerAlert(in: request.content.userInfo)
        let isPush = request.trigger is UNPushNotificationTrigger
        let isOfflineWarning = request.trigger is UNTimeIntervalNotificationTrigger

        Task { @MainActor in
            var options: UNNotificationPresentationOptions = []
            if let peer {
                await NotificationCallbackBudget.run {
                    _ = await PeerPush.shared.receiveAlert(route: peer.route, box: peer.box)
                }
            } else if isPush {
                await NotificationCallbackBudget.run {
                    _ = await CKContainer.flashpaper.fetchUnreadMessages(silent: true, triggeredByPush: true)
                }
            } else if isOfflineWarning {
                options = [.banner, .list, .sound]
            }
            completionHandler(options)
        }
    }

    nonisolated func userNotificationCenter(
        _: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping @Sendable () -> Void
    ) {
        let payload = response.notification.request.content.userInfo
        let peer = Self.peerAlert(in: payload)
        let refreshMedia = peer != nil || payload["isPeerMedia"] as? Bool == true
        let isInboxTap = payload["tapID"] != nil

        Task { @MainActor in
            defer { completionHandler() }
            if let peer {
                _ = await PeerPush.shared.receiveAlert(route: peer.route, box: peer.box)
            }
            if refreshMedia {
                PhoneMedia.shared.refresh()
            } else if isInboxTap {
                await CKContainer.flashpaper.loadInbox().value
            }
        }
    }

    private nonisolated static func peerAlert(in payload: [AnyHashable: Any]) -> (route: String, box: String)? {
        guard payload["type"] as? String == "peer_sync_v1",
              let route = payload["route"] as? String, let box = payload["box"] as? String else { return nil }
        return (route, box)
    }
}
