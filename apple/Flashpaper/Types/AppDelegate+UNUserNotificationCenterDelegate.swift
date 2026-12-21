// AppDelegate+UNUserNotificationCenterDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit
import UserNotifications

nonisolated enum NotificationCallbackBudget {
    @MainActor private final class Once {
        var continuation: CheckedContinuation<Void, Never>?
        var deadline: Task<Void, Never>?
        func resume() {
            continuation?.resume()
            continuation = nil
        }
    }

    /// Returns when `work` finishes or the budget runs out, whichever is first. The work keeps
    /// running past the deadline: much of it awaits unstructured tasks that cancellation never
    /// reaches, so waiting for it to honour cancellation would not bound the callback.
    @MainActor
    static func run(seconds: TimeInterval = 10, work: @escaping @MainActor () async -> Void) async {
        let once = Once()
        await withCheckedContinuation { continuation in
            once.continuation = continuation
            let job = Task { @MainActor in
                await work()
                once.deadline?.cancel()
                once.resume()
            }
            once.deadline = Task { @MainActor in
                try? await Task.sleep(for: .seconds(seconds))
                guard !Task.isCancelled else { return }
                job.cancel()
                once.resume()
            }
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
            let container = CKContainer.flashpaper
            var sessionVerified = false
            let options = await Self.foregroundPresentation(
                peer: peer, isPush: isPush, isOfflineWarning: isOfflineWarning,
                receivePeer: { peer in
                    _ = await PeerPush.shared.receiveAlert(route: peer.route, box: peer.box)
                },
                refreshGroups: {
                    sessionVerified = await container.verifyLiveAccountSession() != nil
                    guard sessionVerified else { return }
                    await container.fetchAllGroups(afterChange: true)
                },
                fetchInbox: { triggeredByPush in
                    guard sessionVerified else { return }
                    _ = await container.fetchUnreadMessages(silent: true, triggeredByPush: triggeredByPush)
                }
            )
            completionHandler(options)
        }
    }

    /// A CloudKit push in the foreground refreshes group access to completion before reading the inbox
    /// as push-triggered, so one that lands during an active poll schedules a follow-up scan.
    /// The presentation decision returns only after the refresh finishes (or its budget runs out).
    @MainActor
    static func foregroundPresentation(peer: (route: String, box: String)?, isPush: Bool, isOfflineWarning: Bool,
                                       budget: TimeInterval = 10,
                                       receivePeer: @escaping @MainActor ((route: String, box: String)) async -> Void,
                                       refreshGroups: @escaping @MainActor () async -> Void = {},
                                       fetchInbox: @escaping @MainActor (_ triggeredByPush: Bool) async -> Void)
        async -> UNNotificationPresentationOptions {
        if let peer {
            await NotificationCallbackBudget.run(seconds: budget) { await receivePeer(peer) }
        } else if isPush {
            await NotificationCallbackBudget.run(seconds: budget) {
                _ = await AppDelegate.handleCloudKitPush(refreshGroups: refreshGroups) {
                    await fetchInbox(true)
                    return .noData
                }
            }
        } else if isOfflineWarning {
            return [.banner, .list, .sound]
        }
        return []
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
            await NotificationCallbackBudget.run {
                if let peer {
                    _ = await PeerPush.shared.receiveAlert(route: peer.route, box: peer.box)
                }
                if refreshMedia {
                    PhoneMedia.shared.refresh()
                } else if isInboxTap {
                    await CKContainer.flashpaper.loadInbox().value
                }
            }
            completionHandler()
        }
    }

    private nonisolated static func peerAlert(in payload: [AnyHashable: Any]) -> (route: String, box: String)? {
        guard payload["type"] as? String == "peer_sync_v1",
              let route = payload["route"] as? String, let box = payload["box"] as? String else { return nil }
        return (route, box)
    }
}
