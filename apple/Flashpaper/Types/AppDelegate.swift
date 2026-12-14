// AppDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Combine
import CoreLocation
import os
import PencilKit
import UIKit
import UserNotifications

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    private var cancellables = Set<AnyCancellable>()
    private var storeKitListenerTask: Task<Void, Never>?

    func application(_: UIApplication, didFinishLaunchingWithOptions _: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        bootstrap()

        // Restore cached user account
        if let data = UserDefaults.standard.data(forKey: Constant.userAccount),
           let record = try? CKRecord.unarchive(data: data) {
            Current.cloudKitUserSubject.send(record)
        }

        // StoreKit 2 transaction observer
        if !ProcessInfo.processInfo.isRunningUnitTests {
            storeKitListenerTask = startStoreKitTransactionListener()

            // Notifications
            PeerPush.shared.configure()
            UIApplication.shared.registerForRemoteNotifications()
            UNUserNotificationCenter.current().delegate = self
        }

        // Local media directories
        do {
            try FileManager.default.createDirectory(at: URL.inboxURL, withIntermediateDirectories: true)
            try FileManager.default.createDirectory(at: URL.outboxURL, withIntermediateDirectories: true)
            try FileManager.default.createDirectory(at: URL.encryptedOutboxURL, withIntermediateDirectories: true)
        } catch {
            AppLogger.fileManager.error("Failed creating media directories: \(error.localizedDescription, privacy: .public)")
        }

        // Location
        Current.locationManager.delegate = self
        let locationStatus = Current.locationManager.authorizationStatus
        Current.currentLocationAuthorizationSubject.send(locationStatus)
        if locationStatus == .authorizedWhenInUse || locationStatus == .authorizedAlways {
            Current.locationManager.startMonitoringSignificantLocationChanges()
            Current.locationManager.requestLocation()
        }

        // Global appearance
        UIView.appearance().overrideUserInterfaceStyle = .dark
        // First-run screens follow the device while the camera stays dark.
        let onboarding = UIView.appearance(whenContainedInInstancesOf: [OnboardingViewController.self])
        onboarding.overrideUserInterfaceStyle = .unspecified
        UIView.appearance(whenContainedInInstancesOf: [ProfileSetupViewController.self]).overrideUserInterfaceStyle = .unspecified
        UIView.appearance(whenContainedInInstancesOf: [PKCanvasView.self]).overrideUserInterfaceStyle = .light
        UIBarButtonItem.appearance().tintColor = .label

        return true
    }

    func application(_: UIApplication,
                     configurationForConnecting connectingSceneSession: UISceneSession,
                     options _: UIScene.ConnectionOptions) -> UISceneConfiguration {
        let config = UISceneConfiguration(name: "Default Configuration", sessionRole: connectingSceneSession.role)
        config.delegateClass = SceneDelegate.self
        return config
    }

    func application(_: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        PeerPush.shared.registerAPNS(deviceToken)
    }

    func application(_: UIApplication,
                     didReceiveRemoteNotification userInfo: [AnyHashable: Any]) async -> UIBackgroundFetchResult {
        if userInfo["type"] as? String == "peer_sync_v1" {
            let hasAlert = (userInfo["aps"] as? [String: Any])?["alert"] != nil
            return await PeerPush.shared.receive(userInfo, systemAlert: hasAlert)
        }
        let container = CKContainer.flashpaper
        async let groups: Void = container.fetchAllGroups(afterChange: true)
        let result = await container.fetchUnreadMessages(silent: true, triggeredByPush: true)
        await groups
        return result
    }

    func application(_: UIApplication,
                     userDidAcceptCloudKitShareWith cloudKitShareMetadata: CKShare.Metadata) {
        GroupInvitationInbox.shared.receive(cloudKitShareMetadata)
    }
}

nonisolated extension ProcessInfo {
    var isRunningUnitTests: Bool {
        environment["XCTestConfigurationFilePath"] != nil || environment["XCTestBundlePath"] != nil
    }
}

extension AppDelegate: ViewBootstrappable {
    func configureStreams() {
        Current.cloudKitUserSubject
            .compactMap { $0 }
            .receive(on: DispatchQueue.main)
            .sink { _ in
                GroupInvitationInbox.shared.resumeAfterSignIn()
                PeerPush.shared.refresh()
            }
            .store(in: &cancellables)

        Current.inboxURLsSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { inboxState in
                guard case let .completedFetching(urls) = inboxState else { return }
                let count = urls?.count ?? 0
                Task {
                    do {
                        try await UNUserNotificationCenter.current().setBadgeCount(count)
                    } catch {
                        AppLogger.userNotification.error("Failed updating badge count: \(error.localizedDescription, privacy: .public)")
                    }
                }
            }
            .store(in: &cancellables)

        Current.reachability
            .reachabilitySubject
            .receive(on: DispatchQueue.main)
            .sink { status in
                guard case .offline = status else {
                    GroupInvitationInbox.shared.resumeAfterSignIn()
                    return
                }
                UNUserNotificationCenter.current().add(UNNotificationRequest.noConnectivity)
            }
            .store(in: &cancellables)
    }
}
