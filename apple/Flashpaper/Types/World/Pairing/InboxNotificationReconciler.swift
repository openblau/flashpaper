// InboxNotificationReconciler.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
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
    let peerTapID: String?
}

struct NotificationCenterBridge {
    var add: @MainActor (UNNotificationRequest) async throws -> Void
    var setBadgeCount: @MainActor (Int) async throws -> Void
    var deliveredRequests: @MainActor () async -> [DeliveredNotificationSnapshot]
    var removeDelivered: @MainActor ([String]) -> Void

    static func snapshot(_ request: UNNotificationRequest) -> DeliveredNotificationSnapshot {
        let info = request.content.userInfo
        return DeliveredNotificationSnapshot(
            identifier: request.identifier,
            route: info["route"] as? String,
            box: info["box"] as? String,
            isPushTrigger: request.trigger is UNPushNotificationTrigger,
            peerTapID: info["isPeerMedia"] as? Bool == false ? info["peerNotificationID"] as? String : nil
        )
    }

    static let live = NotificationCenterBridge(
        add: { request in
            try await UNUserNotificationCenter.current().add(request)
        },
        setBadgeCount: { count in
            try await UNUserNotificationCenter.current().setBadgeCount(count)
        },
        deliveredRequests: {
            let delivered = await UNUserNotificationCenter.current().deliveredNotifications()
            return delivered.map { snapshot($0.request) }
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
    static let shared = InboxNotificationReconciler(account: AccountScope.current()?.recordName)

    static let tapIdentifierPrefix = "flashpaper-tap-"
    static let peerMediaIdentifierPrefix = "flashpaper-peer-media-"
    static let defaultThreadIdentifier = "flashpaper-inbox"
    static let maxBatchNotifications = 15
    static let maxPendingPeerMedia = 128
    static let pendingTTL: TimeInterval = 86_400

    private static let pendingMediaKey = "inbox.pending.peer.media.v1"

    private static let acknowledgedMediaKey = "inbox.acknowledged.peer.media.v1"
    @Published private(set) var pendingMediaCount = 0

    private let defaults: UserDefaults
    private let bridge: NotificationCenterBridge
    private let now: () -> TimeInterval
    private var account: String?
    private var pendingMediaStorageKey: String { AccountScope.key(Self.pendingMediaKey, account: account) }
    private var acknowledgedMediaStorageKey: String { AccountScope.key(Self.acknowledgedMediaKey, account: account) }
    private var ephemeralPeerTapIDs = Set<String>()
    private var latestUnreadInboxCount = 0
    private var latestUnreadFileNames = Set<String>()
    private var snapshotRevision = 0

    init(
        defaults: UserDefaults = .standard,
        bridge: NotificationCenterBridge = .live,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 },
        account: String? = nil
    ) {
        self.defaults = defaults
        self.bridge = bridge
        self.now = now
        self.account = account
        pendingMediaCount = prunedPendingPeerMedia().count
    }

    func switchAccount(to account: String?) async {
        self.account = account
        ephemeralPeerTapIDs.removeAll()
        latestUnreadInboxCount = 0
        pendingMediaCount = prunedPendingPeerMedia().count
        await reconcile(unreadURLs: [])
    }

    static func tapNotificationIdentifier(for tapID: String) -> String {
        tapIdentifierPrefix + tapID
    }

    static func peerMediaNotificationIdentifier(for mediaID: String) -> String {
        peerMediaIdentifierPrefix + mediaID
    }

    func recordPendingPeerMedia(_ mediaID: String, foreground: Bool = false) {
        var active = prunedPendingPeerMedia()
        active[mediaID] = now()
        let bounded = Dictionary(uniqueKeysWithValues: active.sorted { $0.value > $1.value }
            .prefix(Self.maxPendingPeerMedia).map { ($0.key, $0.value) })
        savePendingPeerMedia(bounded)
        if foreground { acknowledgePeerAlerts() }
    }

    @discardableResult
    func markPendingPeerMediaResolved(_ mediaID: String) -> Bool {
        var active = prunedPendingPeerMedia()
        guard active.removeValue(forKey: mediaID) != nil else { return false }
        savePendingPeerMedia(active)
        return true
    }

    func resolvePendingPeerMedia(
        _ mediaID: String,
        deliveredTap: DeliveredTapNotification,
        unreadURLs: [URL],
        postDeliveryAlert: Bool
    ) async {
        markPendingPeerMediaResolved(mediaID)
        if postDeliveryAlert, unreadURLs.contains(where: { $0.lastPathComponent == deliveredTap.tapID }) {
            await postDeliveredTaps([deliveredTap], totalUnreadInboxCount: unreadURLs.count)
        }
        await reconcile(unreadURLs: unreadURLs)
    }

    func pendingPeerMediaIDs() -> Set<String> {
        Set(prunedPendingPeerMedia().keys)
    }

    /// Clear only the alerts shown at confirmation time. A late file must still be accepted.
    func clearPendingPeerMedia(_ ids: Set<String>, unreadURLs: [URL]) async {
        let pending = prunedPendingPeerMedia()
        if !ids.isDisjoint(with: pending.keys) {
            savePendingPeerMedia(pending.filter { !ids.contains($0.key) })
        }
        // The system badge and old notification cards can outlive the last pending alert.
        await reconcile(unreadURLs: unreadURLs)
    }

    func recordEphemeralPeerTap(_ tapID: String) {
        ephemeralPeerTapIDs.insert(tapID)
    }

    /// Opening the app acknowledges alerts while keeping the pending list visible.
    func acknowledgePeerAlerts() {
        ephemeralPeerTapIDs.removeAll()
        let active = pendingPeerMediaIDs()
        if !active.isEmpty {
            defaults.set(Array(active), forKey: acknowledgedMediaStorageKey)
        }
    }

    private func unacknowledgedMediaIDs() -> Set<String> {
        pendingPeerMediaIDs().subtracting(defaults.stringArray(forKey: acknowledgedMediaStorageKey) ?? [])
    }

    func totalBadgeCount(unreadInboxCount: Int) -> Int {
        let pendingMedia = unacknowledgedMediaIDs().count
        return max(0, unreadInboxCount) + pendingMedia + ephemeralPeerTapIDs.count
    }

    private var currentBadgeCount: Int {
        totalBadgeCount(unreadInboxCount: latestUnreadInboxCount)
    }

    /// Posts stacked per-tap notifications with deterministic identifiers, per-group `threadIdentifier`,
    /// single-chime batch alerting, and an explicit cumulative `badge` count.
    func postDeliveredTaps(_ taps: [DeliveredTapNotification], totalUnreadInboxCount: Int) async {
        guard !taps.isEmpty else { return }
        snapshotRevision += 1
        latestUnreadInboxCount = max(totalUnreadInboxCount, taps.count)
        let batch = Array(taps.suffix(Self.maxBatchNotifications))
        latestUnreadFileNames.formUnion(batch.map(\.tapID))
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
            content.badge = NSNumber(value: currentBadgeCount)
            content.sound = index == lastIndex ? .default : nil
            content.userInfo = [
                "tapID": tap.tapID,
                "groupID": tap.groupID ?? "",
            ]
            let identifier = Self.tapNotificationIdentifier(for: tap.tapID)
            let request = UNNotificationRequest(identifier: identifier, content: content, trigger: nil)
            do {
                try await bridge.add(request)
                if !latestUnreadFileNames.contains(tap.tapID) {
                    bridge.removeDelivered([identifier])
                }
            } catch {
                AppLogger.userNotification.error("Failed posting tap notification: \(error.localizedDescription, privacy: .public)")
            }
        }

        await updateBadgeCount()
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
        snapshotRevision += 1
        latestUnreadInboxCount = unreadInboxCount
        if let route = replacingRemoteRoute, let box = replacingRemoteBox {
            let delivered = await bridge.deliveredRequests()
            let matchingRemote = delivered
                .filter { $0.isPushTrigger && $0.route == route && $0.box == box }
                .map(\.identifier)
            if !matchingRemote.isEmpty {
                bridge.removeDelivered(matchingRemote)
            }
        }

        let content = UNMutableNotificationContent()
        content.title = title.isEmpty ? "Flashpaper" : title
        content.body = body
        content.threadIdentifier = (threadIdentifier?.isEmpty == false)
            ? threadIdentifier!
            : Self.defaultThreadIdentifier
        content.badge = NSNumber(value: currentBadgeCount)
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

        // The scene can become active while Notification Center is adding the card.
        let pending = isMedia ? unacknowledgedMediaIDs().contains(id) : ephemeralPeerTapIDs.contains(id)
        if !pending {
            bridge.removeDelivered([identifier])
        }
        // Adding the notification can apply its old badge after a clear has finished.
        await updateBadgeCount()
    }

    /// Removes the delivered notification for a single consumed tap file immediately.
    func removeDeliveredTap(fileName: String) {
        snapshotRevision += 1
        latestUnreadFileNames.remove(fileName)
        bridge.removeDelivered([Self.tapNotificationIdentifier(for: fileName)])
    }

    /// Reconciles Notification Center delivered cards and the app icon badge from the authoritative
    /// unread inbox file list on disk plus any unresolved cross-platform peer media hints.
    func reconcile(unreadURLs: [URL]) async {
        snapshotRevision += 1
        let revision = snapshotRevision
        let unreadFileNames = Set(unreadURLs.map(\.lastPathComponent))
        latestUnreadFileNames = unreadFileNames
        latestUnreadInboxCount = unreadURLs.count
        await updateBadgeCount()
        guard revision == snapshotRevision else { return }

        let delivered = await bridge.deliveredRequests()
        guard revision == snapshotRevision else { return }
        let activePendingMedia = unacknowledgedMediaIDs()
        var staleIdentifiers = [String]()
        for item in delivered {
            // A deferred push may be the only copy of the event until PeerPush reads it.
            guard !item.isPushTrigger else { continue }
            if item.identifier.hasPrefix(Self.tapIdentifierPrefix) {
                let fileName = String(item.identifier.dropFirst(Self.tapIdentifierPrefix.count))
                if !unreadFileNames.contains(fileName) {
                    staleIdentifiers.append(item.identifier)
                }
            } else if item.identifier.hasPrefix(Self.peerMediaIdentifierPrefix) {
                let mediaID = String(item.identifier.dropFirst(Self.peerMediaIdentifierPrefix.count))
                if !activePendingMedia.contains(mediaID) {
                    staleIdentifiers.append(item.identifier)
                }
            } else if let id = item.peerTapID {
                if !ephemeralPeerTapIDs.contains(id) {
                    staleIdentifiers.append(item.identifier)
                }
            } else if item.identifier.hasPrefix("flashpaper-inbox-") && unreadFileNames.isEmpty {
                // Build 29 posted one summary per batch with a random identifier.
                staleIdentifiers.append(item.identifier)
            }
        }
        if !staleIdentifiers.isEmpty {
            bridge.removeDelivered(staleIdentifiers)
        }
    }

    private func updateBadgeCount() async {
        do {
            // Notification Center can finish overlapping writes out of order.
            var count: Int
            repeat {
                count = currentBadgeCount
                try await bridge.setBadgeCount(count)
            } while count != currentBadgeCount
        } catch {
            AppLogger.userNotification.error("Failed updating badge count: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func prunedPendingPeerMedia() -> [String: TimeInterval] {
        let stored = defaults.dictionary(forKey: pendingMediaStorageKey) as? [String: TimeInterval] ?? [:]
        let current = now()
        var active = [String: TimeInterval]()
        var normalized = false
        for (id, timestamp) in stored {
            let clamped = min(timestamp, current)
            normalized = normalized || clamped != timestamp
            if current - clamped < Self.pendingTTL { active[id] = clamped }
        }
        let bounded = Dictionary(uniqueKeysWithValues: active.sorted { $0.value > $1.value }
            .prefix(Self.maxPendingPeerMedia).map { ($0.key, $0.value) })
        if normalized || bounded.count != stored.count || bounded != active {
            savePendingPeerMedia(bounded)
        }
        return bounded
    }

    private func savePendingPeerMedia(_ map: [String: TimeInterval]) {
        if map.isEmpty {
            defaults.removeObject(forKey: pendingMediaStorageKey)
            defaults.removeObject(forKey: acknowledgedMediaStorageKey)
        } else {
            defaults.set(map, forKey: pendingMediaStorageKey)
            let acknowledged = defaults.stringArray(forKey: acknowledgedMediaStorageKey) ?? []
            let remaining = Array(Set(acknowledged).filter { map[$0] != nil }.prefix(Self.maxPendingPeerMedia))
            if remaining != acknowledged {
                defaults.set(remaining, forKey: acknowledgedMediaStorageKey)
            }
        }
        if pendingMediaCount != map.count { pendingMediaCount = map.count }
    }
}
