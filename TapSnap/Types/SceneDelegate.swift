// SceneDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import Combine
import CoreLocation
import os
import UIKit

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var sensorVisualizerWindow: SensorVisualizerWindow?
    private var cancellables = Set<AnyCancellable>()

    func scene(_ scene: UIScene,
               willConnectTo _: UISceneSession,
               options connectionOptions: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }

        let visualizerWindow = SensorVisualizerWindow(windowScene: windowScene,
                                                      primary: .systemBlue,
                                                      secondary: .systemBlue)
        visualizerWindow.rootViewController = RootViewController()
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

    func sceneDidEnterBackground(_ scene: UIScene) {
        guard scene === window?.windowScene, Current.editingSubject.value != .none else { return }
        // Close the panel before the scene is restored. Keep the caption and ink.
        Current.editingSubject.send(.none)
        window?.endEditing(true)
    }

    func sceneWillEnterForeground(_: UIScene) {
        guard !ProcessInfo.processInfo.isRunningUnitTests else { return }

        GroupInvitationInbox.shared.resumeAfterSignIn()
        let status = Current.locationManager.authorizationStatus
        if status == .authorizedWhenInUse || status == .authorizedAlways {
            Current.locationManager.startMonitoringSignificantLocationChanges()
        }
        guard UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete),
              Current.cloudKitUserSubject.value != nil else {
            return
        }
        Task {
            await CKContainer.tapsnap.bootstrapKeys()
            await CKContainer.tapsnap.fetchAllGroups()
            if !UserDefaults.standard.bool(forKey: Constant.databaseSubscriptionsCached) {
                await CKContainer.tapsnap.subscribeToInbox()
            }
            await CKContainer.tapsnap.fetchUnreadMessages(silent: true)
            await CKContainer.tapsnap.autoFlushExpiredMessagesIfEnabled()
        }
    }

    func windowScene(_: UIWindowScene,
                     userDidAcceptCloudKitShareWith cloudKitShareMetadata: CKShare.Metadata) {
        GroupInvitationInbox.shared.receive(cloudKitShareMetadata)
    }
}
