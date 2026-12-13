// AppDelegate+UNUserNotificationCenterDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit
import UserNotifications

extension AppDelegate: UNUserNotificationCenterDelegate {
    nonisolated func userNotificationCenter(_: UNUserNotificationCenter,
                                            willPresent _: UNNotification) async -> UNNotificationPresentationOptions {
        Task {
            await CKContainer.flashpaper.fetchUnreadMessages(silent: true)
        }
        return [.banner, .list, .sound]
    }
}
