// AppDelegate+UNUserNotificationCenterDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import UIKit
import UserNotifications

extension AppDelegate: UNUserNotificationCenterDelegate {
    nonisolated func userNotificationCenter(_: UNUserNotificationCenter,
                                            willPresent _: UNNotification) async -> UNNotificationPresentationOptions {
        Task {
            await CKContainer.tapsnap.fetchUnreadMessages(silent: true)
        }
        return [.banner, .list, .sound]
    }
}
