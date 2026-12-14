// SceneDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Combine
import CoreLocation
import os
import UIKit

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private weak var launchView: FlashpaperLaunchView?
    private var sensorVisualizerWindow: SensorVisualizerWindow?
    private var hasEnteredForeground = false
    private var cancellables = Set<AnyCancellable>()

    func scene(_ scene: UIScene,
               willConnectTo _: UISceneSession,
               options connectionOptions: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }
        if !ProcessInfo.processInfo.isRunningUnitTests, Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }

        let visualizerWindow = SensorVisualizerWindow(windowScene: windowScene,
                                                      primary: .systemBlue,
                                                      secondary: .systemBlue)
        visualizerWindow.rootViewController = RootViewController()
        if !ProcessInfo.processInfo.isRunningUnitTests {
            let launch = FlashpaperLaunchView(frame: visualizerWindow.bounds,
                                              appearance: windowScene.traitCollection.userInterfaceStyle)
            visualizerWindow.addSubview(launch)
            launchView = launch
        }
        visualizerWindow.makeKeyAndVisible()
        Haptics.install(in: visualizerWindow)

        sensorVisualizerWindow = visualizerWindow
        window = visualizerWindow

        Current.showTouchVisuzlierSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak visualizerWindow] showVisualizer in
                visualizerWindow?.visualizationWindow.isHidden = !showVisualizer
            }
            .store(in: &cancellables)

        if let metadata = connectionOptions.cloudKitShareMetadata {
            GroupInvitationInbox.shared.receive(metadata)
        }
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        guard scene === window?.windowScene else { return }
        launchView?.start()
        PeerPush.shared.refresh()
        Task { await PeerPush.shared.checkDeliveredGroups() }
        (window?.rootViewController as? RootViewController)?.restoreSessionIfNeeded()
    }

    func sceneDidEnterBackground(_ scene: UIScene) {
        PhoneMedia.shared.stop()
        launchView?.finish()
        guard scene === window?.windowScene, Current.editingSubject.value != .none else { return }
        // Close the panel immediately before UIKit snapshots the scene for app switching or relaunch.
        UIView.performWithoutAnimation {
            Current.editingSubject.send(.none)
            window?.endEditing(true)
            window?.layoutIfNeeded()
        }
        CATransaction.flush()
    }

    func scene(_ scene: UIScene, openURLContexts contexts: Set<UIOpenURLContext>) {
        for context in contexts where SpotifyPhoneLogin.isCallback(context.url) {
            SpotifyClient.shared.phoneLogin.handle(context.url)
        }
    }

    func sceneWillEnterForeground(_: UIScene) {
        guard !ProcessInfo.processInfo.isRunningUnitTests else { return }

        let isReturn = hasEnteredForeground
        hasEnteredForeground = true
        GroupInvitationInbox.shared.resumeAfterSignIn()
        let status = Current.locationManager.authorizationStatus
        if status == .authorizedWhenInUse || status == .authorizedAlways {
            Current.locationManager.startMonitoringSignificantLocationChanges()
        }
        // LoggedInViewController owns the initial sync, including cold starts from an invite.
        guard isReturn, UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete),
              Current.cloudKitUserSubject.value != nil else {
            return
        }
        Task {
            await CKContainer.flashpaper.bootstrapKeys()
            await CKContainer.flashpaper.fetchAllGroups()
            if !UserDefaults.standard.bool(forKey: Constant.databaseSubscriptionsCached) {
                await CKContainer.flashpaper.subscribeToInbox()
            }
            await CKContainer.flashpaper.fetchUnreadMessages(silent: true)
            await CKContainer.flashpaper.autoFlushExpiredMessagesIfEnabled()
        }
    }

    func windowScene(_: UIWindowScene,
                     userDidAcceptCloudKitShareWith cloudKitShareMetadata: CKShare.Metadata) {
        GroupInvitationInbox.shared.receive(cloudKitShareMetadata)
    }
}
