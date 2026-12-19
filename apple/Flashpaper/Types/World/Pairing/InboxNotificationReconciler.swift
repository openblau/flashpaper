// InboxNotificationReconciler.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation
import os
import UserNotifications

nonisolated struct DeliveredTapNotification: Equatable, Sendable {
    let tapID: String
    let title: String
    let groupID: String?
    let groupName: String?
}

nonisolated struct DeliveredNotificationSnapshot: Equatable, Sendable {
    let identifier: String
    let route: String?
    let box: String?
    let isPushTrigger: Bool
    let isTapOrPeerMedia: Bool
}

struct NotificationCenterBridge {
    var add: @MainActor (UNNotificationRequest) async throws -> Void
    var setBadgeCount: @MainActor (Int) async throws -> Void
    var deliveredRequests: @MainActor () async -> [DeliveredNotificationSnapshot]
    var removeDelivered: @MainActor ([String]) -> Void

    static let live = NotificationCenterBridge(
        add: { request in
            try await UNUserNotificationCenter.current().add(request)
        },
        setBadgeCount: { count in
            try await UNUserNotificationCenter.current().setBadgeCount(count)
        },
        deliveredRequests: {
            let delivered = await UNUserNotificationCenter.current().deliveredNotifications()
            return delivered.map { notification in
                let id = notification.request.identifier
                let info = notification.request.content.userInfo
                let type = info["type"] as? String
                let thread = notification.request.content.threadIdentifier
                let isTapOrPeerMedia = id.hasPrefix(InboxNotificationReconciler.tapIdentifierPrefix) ||
                    id.hasPrefix(InboxNotificationReconciler.peerMediaIdentifierPrefix) ||
                    (type == "peer_sync_v1" && thread != "phone-groups")
                return DeliveredNotificationSnapshot(
                    identifier: id,
                    route: info["route"] as? String,
                    box: info["box"] as? String,
                    isPushTrigger: notification.request.trigger is UNPushNotificationTrigger,
                    isTapOrPeerMedia: isTapOrPeerMedia
                )
            }
        },
        removeDelivered: { ids in
            guard !ids.isEmpty else { return }
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ids)
        }
    )
}

/// Centralized, state-derived Notification Center stacking and badge reconciler for iOS.
///
/// Combines unread decrypted inbox files on disk with undownloaded cross-platform `peer_sync_v1`
/// media hints and ephemeral peer taps so:
/// - 10 rapid incoming messages always stack cleanly per group (`threadIdentifier`) with a `10` badge.
/// - Consuming taps immediately removes their delivered Notification Center cards and decrements the badge.
/// - Downloading a pending cross-platform media item deduplicates it against the newly committed inbox file.
final class InboxNotificationReconciler {
    static let shared = InboxNotificationReconciler()

    static let tapIdentifierPrefix = "flashpaper-tap-"
    static let peerMediaIdentifierPrefix = "flashpaper-peer-media-"
    static let defaultThreadIdentifier = "flashpaper-inbox"
    static let maxBatchNotifications = 15
    static let pendingTTL: TimeInterval = 86_400

    private static let pendingMediaKey = "inbox.pending.peer.media.v1"

    private let defaults: UserDefaults
    private let bridge: NotificationCenterBridge
    private let now: () -> TimeInterval
    private var ephemeralPeerTapIDs = Set<String>()

    init(
        defaults: UserDefaults = .standard,
        bridge: NotificationCenterBridge = .live,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 }
    ) {
        self.defaults = defaults
        self.bridge = bridge
        self.now = now
    }

    static func tapNotificationIdentifier(for tapID: String) -> String {
        tapIdentifierPrefix + tapID
    }

    static func peerMediaNotificationIdentifier(for mediaID: String) -> String {
        peerMediaIdentifierPrefix + mediaID
    }

    func recordPendingPeerMedia(_ mediaID: String) {
        var active = prunedPendingPeerMedia()
        active[mediaID] = now()
        savePendingPeerMedia(active)
    }

    @discardableResult
    func markPendingPeerMediaResolved(_ mediaID: String) -> Bool {
        var active = prunedPendingPeerMedia()
        guard active.removeValue(forKey: mediaID) != nil else { return false }
        savePendingPeerMedia(active)
        return true
    }

    func pendingPeerMediaIDs() -> Set<String> {
        Set(prunedPendingPeerMedia().keys)
    }

    func recordEphemeralPeerTap(_ tapID: String) {
        ephemeralPeerTapIDs.insert(tapID)
    }

    func clearEphemeralPeerTaps() {
        ephemeralPeerTapIDs.removeAll()
    }

    func totalBadgeCount(unreadInboxCount: Int) -> Int {
        let pendingMedia = prunedPendingPeerMedia().count
        return max(0, unreadInboxCount) + pendingMedia + ephemeralPeerTapIDs.count
    }

    /// Posts stacked per-tap notifications with deterministic identifiers, per-group `threadIdentifier`,
    /// single-chime batch alerting, and an explicit cumulative `badge` count.
    func postDeliveredTaps(_ taps: [DeliveredTapNotification], totalUnreadInboxCount: Int) async {
        guard !taps.isEmpty else { return }
        let badge = totalBadgeCount(unreadInboxCount: max(totalUnreadInboxCount, taps.count))
        let batch = Array(taps.suffix(Self.maxBatchNotifications))
        let lastIndex = batch.count - 1

        for (index, tap) in batch.enumerated() {
            let content = UNMutableNotificationContent()
            content.title = tap.title
            if let groupName = tap.groupName, !groupName.isEmpty {
                content.body = groupName
            } else {
                content.body = "Tap to view in Flashpaper."
            }
            if let groupID = tap.groupID, !groupID.isEmpty {
                content.threadIdentifier = groupID
            } else {
                content.threadIdentifier = Self.defaultThreadIdentifier
            }
            content.badge = NSNumber(value: badge)
            content.sound = index == lastIndex ? .default : nil
            content.userInfo = [
                "tapID": tap.tapID,
                "groupID": tap.groupID ?? "",
            ]
            let request = UNNotificationRequest(
                identifier: Self.tapNotificationIdentifier(for: tap.tapID),
                content: content,
                trigger: nil
            )
            do {
                try await bridge.add(request)
            } catch {
                AppLogger.userNotification.error("Failed posting tap notification: \(error.localizedDescription, privacy: .public)")
            }
        }

        await updateBadgeCount(badge)
    }

    /// Posts or silently upgrades a cross-platform `peer_sync_v1` tap/media alert in Notification Center,
    /// replacing any generic system placeholder (`"New Flash"`) in place when woken by an alert-priority APNs push.
    func postPeerNotification(
        id: String,
        title: String,
        body: String,
        threadIdentifier: String?,
        isMedia: Bool,
        replacingRemoteRoute: String?,
        replacingRemoteBox: String?,
        unreadInboxCount: Int,
        silent: Bool
    ) async {
        if let route = replacingRemoteRoute, let box = replacingRemoteBox {
            let delivered = await bridge.deliveredRequests()
            let matchingRemote = delivered
                .filter { $0.isPushTrigger && $0.route == route && $0.box == box }
                .map(\.identifier)
            if !matchingRemote.isEmpty {
                bridge.removeDelivered(matchingRemote)
            }
        }

        let badge = totalBadgeCount(unreadInboxCount: unreadInboxCount)
        let content = UNMutableNotificationContent()
        content.title = title.isEmpty ? "Flashpaper" : title
        content.body = body
        content.threadIdentifier = (threadIdentifier?.isEmpty == false)
            ? threadIdentifier!
            : Self.defaultThreadIdentifier
        content.badge = NSNumber(value: badge)
        content.sound = silent ? nil : .default
        if silent {
            content.interruptionLevel = .passive
        }
        content.userInfo = [
            "peerNotificationID": id,
            "isPeerMedia": isMedia,
        ]

        let identifier = isMedia
            ? Self.peerMediaNotificationIdentifier(for: id)
            : id
        do {
            try await bridge.add(UNNotificationRequest(identifier: identifier, content: content, trigger: nil))
        } catch {
            AppLogger.userNotification.error("Failed posting peer notification: \(error.localizedDescription, privacy: .public)")
        }

        await updateBadgeCount(badge)
    }

    /// Removes the delivered notification for a single consumed tap file immediately.
    func removeDeliveredTap(fileName: String) {
        bridge.removeDelivered([Self.tapNotificationIdentifier(for: fileName)])
    }

    /// Reconciles Notification Center delivered cards and the app icon badge from the authoritative
    /// unread inbox file list on disk plus any unresolved cross-platform peer media hints.
    func reconcile(unreadURLs: [URL]) async {
        let unreadFileNames = Set(unreadURLs.map(\.lastPathComponent))
        let activePendingMedia = prunedPendingPeerMedia()
        let badge = unreadURLs.count + activePendingMedia.count + ephemeralPeerTapIDs.count

        await updateBadgeCount(badge)

        let delivered = await bridge.deliveredRequests()
        var staleIdentifiers = [String]()
        for item in delivered {
            if item.identifier.hasPrefix(Self.tapIdentifierPrefix) {
                let fileName = String(item.identifier.dropFirst(Self.tapIdentifierPrefix.count))
                if !unreadFileNames.contains(fileName) {
                    staleIdentifiers.append(item.identifier)
                }
            } else if item.identifier.hasPrefix(Self.peerMediaIdentifierPrefix) {
                let mediaID = String(item.identifier.dropFirst(Self.peerMediaIdentifierPrefix.count))
                if activePendingMedia[mediaID] == nil {
                    staleIdentifiers.append(item.identifier)
                }
            } else if badge == 0 && item.isTapOrPeerMedia {
                staleIdentifiers.append(item.identifier)
            }
        }
        if !staleIdentifiers.isEmpty {
            bridge.removeDelivered(staleIdentifiers)
        }
    }

    private func updateBadgeCount(_ count: Int) async {
        do {
            try await bridge.setBadgeCount(count)
        } catch {
            AppLogger.userNotification.error("Failed updating badge count: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func prunedPendingPeerMedia() -> [String: TimeInterval] {
        let stored = defaults.dictionary(forKey: Self.pendingMediaKey) as? [String: TimeInterval] ?? [:]
        let cutoff = now() - Self.pendingTTL
        let active = stored.filter { $0.value >= cutoff }
        if active.count != stored.count {
            savePendingPeerMedia(active)
        }
        return active
    }

    private func savePendingPeerMedia(_ map: [String: TimeInterval]) {
        if map.isEmpty {
            defaults.removeObject(forKey: Self.pendingMediaKey)
        } else {
            defaults.set(map, forKey: Self.pendingMediaKey)
        }
    }
}
