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
/// Only delivered media and taps count toward the badge. Peer media alerts have a
/// short download window, extended while authenticated video chunks are arriving.
final class InboxNotificationReconciler {
    static let shared = InboxNotificationReconciler(account: AccountScope.current()?.recordName)

    static let tapIdentifierPrefix = "flashpaper-tap-"
    static let peerMediaIdentifierPrefix = "flashpaper-peer-media-"
    static let defaultThreadIdentifier = "flashpaper-inbox"
    static let maxBatchNotifications = 15
    static let maxPendingPeerMedia = 128
    static let pendingTTL: TimeInterval = 15

    private static let pendingMediaKey = "inbox.pending.peer.media.v1"

    private static let acknowledgedMediaKey = "inbox.acknowledged.peer.media.v1"
    @Published private(set) var pendingMediaCount = 0
    @Published private(set) var isDownloadingMedia = false

    private let inactivityLimit: TimeInterval
    private var lastActivity = [String: TimeInterval]()
    private var expiryTask: Task<Void, Never>?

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
        inactivityLimit: TimeInterval = InboxNotificationReconciler.pendingTTL,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 },
        account: String? = nil
    ) {
        self.defaults = defaults
        self.bridge = bridge
        self.now = now
        self.account = account
        self.inactivityLimit = inactivityLimit
        lastActivity = storedAlerts()
        pendingMediaCount = lastActivity.count
        expireStalledTransfers()
    }

    deinit { expiryTask?.cancel() }

    /// A transfer can start without a push. Never turn a data chunk into a second notification.
    func recordPeerMediaProgress(_ id: String) {
        lastActivity[id] = now()
        scheduleExpiry()
    }

    private func scheduleExpiry() {
        let active = !lastActivity.isEmpty
        if isDownloadingMedia != active { isDownloadingMedia = active }
        guard active else {
            expiryTask?.cancel()
            expiryTask = nil
            return
        }
        guard expiryTask == nil, let oldest = lastActivity.values.min() else { return }
        let delay = max(0, oldest + inactivityLimit - now())
        expiryTask = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(delay)) } catch { return }
            guard let self else { return }
            self.expiryTask = nil
            self.expireStalledTransfers()
        }
    }

    private func expireStalledTransfers() {
        let timestamp = now()
        var clamped = false
        for (id, value) in lastActivity where value > timestamp {
            lastActivity[id] = timestamp
            clamped = true
        }
        if clamped {
            var alerts = storedAlerts()
            var alertsChanged = false
            for (id, value) in alerts where value > timestamp {
                alerts[id] = timestamp
                alertsChanged = true
            }
            if alertsChanged { savePendingPeerMedia(alerts) }
        }
        let expired = lastActivity.filter { timestamp - $0.value >= inactivityLimit }
        if expired.isEmpty {
            scheduleExpiry()
        } else {
            dismissPeerMediaAlerts(Set(expired.keys))
        }
    }

    func switchAccount(to account: String?) async {
        self.account = account
        expiryTask?.cancel()
        expiryTask = nil
        ephemeralPeerTapIDs.removeAll()
        latestUnreadInboxCount = 0
        lastActivity = storedAlerts()
        pendingMediaCount = lastActivity.count
        expireStalledTransfers()
        await reconcile(unreadURLs: [])
    }

    static func tapNotificationIdentifier(for tapID: String) -> String {
        tapIdentifierPrefix + tapID
    }

    static func peerMediaNotificationIdentifier(for mediaID: String) -> String {
        peerMediaIdentifierPrefix + mediaID
    }

    func recordPendingPeerMedia(_ mediaID: String, foreground: Bool = false) {
        recordPeerMediaProgress(mediaID)
        var alerts = storedAlerts()
        alerts[mediaID] = now()
        let bounded = Dictionary(uniqueKeysWithValues: alerts.sorted { $0.value > $1.value }
            .prefix(Self.maxPendingPeerMedia).map { ($0.key, $0.value) })
        if bounded.count < alerts.count {
            let evicted = Set(alerts.keys).subtracting(bounded.keys)
            for id in evicted { lastActivity.removeValue(forKey: id) }
            bridge.removeDelivered(evicted.map { Self.peerMediaNotificationIdentifier(for: $0) })
        }
        savePendingPeerMedia(bounded)
        if foreground { acknowledgePeerAlerts() }
    }

    @discardableResult
    func markPendingPeerMediaResolved(_ mediaID: String) -> Bool {
        let wasAnnounced = storedAlerts()[mediaID] != nil
        dismissPeerMediaAlerts([mediaID])
        return wasAnnounced
    }

    /// Finishing a failed attempt dismisses only the alert. A late file can still be committed.
    func dismissPeerMediaAlerts(_ ids: Set<String>) {
        guard !ids.isEmpty else { return }
        for id in ids { lastActivity.removeValue(forKey: id) }
        let alerts = storedAlerts()
        if !ids.isDisjoint(with: alerts.keys) {
            savePendingPeerMedia(alerts.filter { !ids.contains($0.key) })
            bridge.removeDelivered(ids.map { Self.peerMediaNotificationIdentifier(for: $0) })
        }
        scheduleExpiry()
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
        expireStalledTransfers()
        return Set(storedAlerts().keys)
    }

    func clearPendingPeerMedia(_ ids: Set<String>, unreadURLs: [URL]) async {
        dismissPeerMediaAlerts(ids)
        await reconcile(unreadURLs: unreadURLs)
    }

    func recordEphemeralPeerTap(_ tapID: String) {
        ephemeralPeerTapIDs.insert(tapID)
    }

    /// Opening the app acknowledges alerts without interrupting a download.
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
        max(0, unreadInboxCount) + ephemeralPeerTapIDs.count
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
            // Keep the system alert as a fallback until Notification Center accepts the upgrade.
            if let route = replacingRemoteRoute, let box = replacingRemoteBox {
                let delivered = await bridge.deliveredRequests()
                let matchingRemote = delivered
                    .filter { $0.isPushTrigger && $0.route == route && $0.box == box && $0.identifier != identifier }
                    .map(\.identifier)
                if !matchingRemote.isEmpty {
                    bridge.removeDelivered(matchingRemote)
                }
            }

            // The scene can become active while adding the card or looking up the system alert.
            let pending = isMedia ? unacknowledgedMediaIDs().contains(id) : ephemeralPeerTapIDs.contains(id)
            if !pending {
                bridge.removeDelivered([identifier])
            }
        } catch {
            AppLogger.userNotification.error("Failed posting peer notification: \(error.localizedDescription, privacy: .public)")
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
    /// unread inbox file list on disk and active alerts.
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

    private func storedAlerts() -> [String: TimeInterval] {
        defaults.dictionary(forKey: pendingMediaStorageKey) as? [String: TimeInterval] ?? [:]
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
