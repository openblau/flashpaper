// AppDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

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

    func application(_: UIApplication,
                     didReceiveRemoteNotification _: [AnyHashable: Any]) async -> UIBackgroundFetchResult {
        await CKContainer.tapsnap.fetchAllGroups()
        return await CKContainer.tapsnap.fetchUnreadMessages(silent: true)
    }

    func application(_: UIApplication,
                     userDidAcceptCloudKitShareWith cloudKitShareMetadata: CKShare.Metadata) {
        Task {
            do {
                let container = CKContainer(identifier: cloudKitShareMetadata.containerIdentifier)
                _ = try await container.accept(cloudKitShareMetadata)
                await CKContainer.tapsnap.fetchAllGroups()
                await CKContainer.tapsnap.subscribeToInbox()
                await CKContainer.tapsnap.fetchUnreadMessages()
            } catch {
                AppLogger.cloudKit.error("Failed accepting CloudKit share: \(error.localizedDescription, privacy: .public)")
            }
        }
    }
}

nonisolated extension ProcessInfo {
    var isRunningUnitTests: Bool {
        environment["XCTestConfigurationFilePath"] != nil || environment["XCTestBundlePath"] != nil
    }
}

extension AppDelegate: ViewBootstrappable {
    func configureStreams() {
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
                guard case .offline = status else { return }
                UNUserNotificationCenter.current().add(UNNotificationRequest.noConnectivity)
            }
            .store(in: &cancellables)
    }
}
