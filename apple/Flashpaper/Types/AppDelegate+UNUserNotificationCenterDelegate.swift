// AppDelegate+UNUserNotificationCenterDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit
import UserNotifications

extension AppDelegate: UNUserNotificationCenterDelegate {
    nonisolated func userNotificationCenter(_: UNUserNotificationCenter,
                                            willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let payload = notification.request.content.userInfo
        if payload["type"] as? String == "peer_sync_v1",
           let route = payload["route"] as? String, let box = payload["box"] as? String {
            _ = await PeerPush.shared.receiveAlert(route: route, box: box)
        } else if notification.request.trigger is UNPushNotificationTrigger {
            Task { await CKContainer.flashpaper.fetchUnreadMessages(silent: true) }
        } else if notification.request.trigger is UNTimeIntervalNotificationTrigger {
            // Keep the existing delayed offline warning.
            return [.banner, .list, .sound]
        }
        return []
    }

    nonisolated func userNotificationCenter(_: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let payload = response.notification.request.content.userInfo
        guard payload["type"] as? String == "peer_sync_v1",
              let route = payload["route"] as? String, let box = payload["box"] as? String else { return }
        _ = await PeerPush.shared.receiveAlert(route: route, box: box)
    }
}
