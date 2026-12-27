// AppDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Combine
import CoreLocation
import MapKit
import os
import PencilKit
import UIKit
import UserNotifications

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    private var cancellables = Set<AnyCancellable>()
    var locationSnapshots = LocationSnapshotTracker()
    var reverseGeocodeTask: Task<Void, Never>?
    var activeGeocodeRequest: MKReverseGeocodingRequest?

    func application(_: UIApplication, didFinishLaunchingWithOptions _: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        // Migrate legacy account-unscoped preferences, Spotify tokens, and inbox files BEFORE
        // creating any account-scoped inbox directory on disk.
        if !ProcessInfo.processInfo.isRunningUnitTests {
            let established = CKContainer.establishedAccount()
            AccountPreferences.migrateLegacy(for: established)
            if let establishedScope = AccountScope(recordName: established) {
                SpotifyClient.shared.migrateLegacyToken(for: establishedScope)
            }
            if let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first,
               let account = AccountScope.current()?.recordName ?? established {
                try? URL.migrateLegacyInbox(base: base, account: account)
            }
        }
        // Local media directories
        if AccountScope.current() != nil {
            URL.ensureDirectoryExists(URL.inboxURL)
        }
        do {
            try FileManager.default.createDirectory(at: URL.outboxURL, withIntermediateDirectories: true)
            try FileManager.default.createDirectory(at: URL.encryptedOutboxURL, withIntermediateDirectories: true)
        } catch {
            AppLogger.fileManager.error("Failed creating media directories: \(error.localizedDescription, privacy: .public)")
        }
        // No upload survives a relaunch. Sealed assets left by a crash or kill mid-upload are orphans.
        CKContainer.flashpaper.cleanUpEncryptedOutbox()
        // Files from this launch are newer than the cutoff, so the sweep can run concurrently.
        let launch = Date()
        DispatchQueue.global(qos: .utility).async { URL.removeCaptureLeftovers(createdBefore: launch) }

        // Global appearance
        UIView.appearance().overrideUserInterfaceStyle = .dark
        // First-run screens follow the device while the camera stays dark.
        let onboarding = UIView.appearance(whenContainedInInstancesOf: [OnboardingViewController.self])
        onboarding.overrideUserInterfaceStyle = .unspecified
        UIView.appearance(whenContainedInInstancesOf: [ProfileSetupViewController.self]).overrideUserInterfaceStyle = .unspecified
        UIView.appearance(whenContainedInInstancesOf: [PKCanvasView.self]).overrideUserInterfaceStyle = .light
        UIBarButtonItem.appearance().tintColor = .label

        if ProcessInfo.processInfo.isRunningUnitTests {
            return true
        }

        bootstrap()

        // Restore cached user account
        if let data = UserDefaults.standard.data(forKey: Constant.userAccount),
           let record = try? CKRecord.unarchive(data: data),
           let owner = record[UserAliasKey.creator] as? CKRecord.Reference,
           owner.recordID.recordName == UserDefaults.standard.string(forKey: Constant.currentUserRecordName) {
            Current.showTouchVisuzlierSubject.send(AccountPreferences.showVisualizer())
            Current.cloudKitUserSubject.send(record)
        }

        // Notifications
        PeerPush.shared.configure()
        UIApplication.shared.registerForRemoteNotifications()
        UNUserNotificationCenter.current().delegate = self

        // Location
        Current.locationManager.delegate = self
        let locationStatus = Current.locationManager.authorizationStatus
        Current.currentLocationAuthorizationSubject.send(locationStatus)
        if locationStatus == .authorizedWhenInUse || locationStatus == .authorizedAlways {
            Current.locationManager.startMonitoringSignificantLocationChanges()
            Current.locationManager.requestLocation()
        }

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
        guard await container.verifyLiveAccountSession() != nil else { return .noData }
        return await Self.handleCloudKitPush(refreshGroups: {
            await container.fetchAllGroups(afterChange: true)
        }, fetchInbox: {
            await container.fetchUnreadMessages(silent: true, triggeredByPush: true)
        })
    }

    /// Membership and write access can change without changing the group IDs, so group access is
    /// always refreshed to completion before the inbox is read.
    static func handleCloudKitPush(refreshGroups: () async -> Void,
                                   fetchInbox: () async -> UIBackgroundFetchResult) async -> UIBackgroundFetchResult {
        await refreshGroups()
        return await fetchInbox()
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
    func observeAccountChanges(in center: NotificationCenter, onChange: @escaping @MainActor () -> Void) {
        // CloudKit posts on a worker queue. The sink itself is main-actor isolated,
        // so scheduling only the refresh task inside it is too late.
        center.publisher(for: .CKAccountChanged)
            .receive(on: DispatchQueue.main)
            .sink { _ in onChange() }
            .store(in: &cancellables)
    }

    func configureStreams() {
        observeAccountChanges(in: .default) {
            Task { await CKContainer.flashpaper.handleAccountChange() }
        }

        Current.cloudKitUserSubject
            .compactMap { $0 }
            .receive(on: DispatchQueue.main)
            .sink { _ in GroupInvitationInbox.shared.resumeAfterSignIn() }
            .store(in: &cancellables)
        PeerPush.shared.refreshOnSignIn(Current.cloudKitUserSubject)
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)
            .sink { _ in GroupInvitationInbox.shared.resumeAfterSignIn() }
            .store(in: &cancellables)

        Current.inboxURLsSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { inboxState in
                guard case let .completedFetching(urls) = inboxState else { return }
                Task {
                    await InboxNotificationReconciler.shared.reconcile(unreadURLs: urls ?? [])
                }
            }
            .store(in: &cancellables)

        Current.reachability
            .reachabilitySubject
            .receive(on: DispatchQueue.main)
            .sink { status in
                guard case .offline = status else {
                    GroupInvitationInbox.shared.resumeAfterSignIn()
                    PeerPush.shared.refresh()
                    return
                }
                UNUserNotificationCenter.current().add(UNNotificationRequest.noConnectivity)
            }
            .store(in: &cancellables)
    }
}
