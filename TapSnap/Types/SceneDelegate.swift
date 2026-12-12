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
            acceptCloudKitShare(metadata: metadata)
        }
    }

    func sceneWillEnterForeground(_: UIScene) {
        guard !ProcessInfo.processInfo.isRunningUnitTests else { return }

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
        }
    }

    func windowScene(_: UIWindowScene,
                     userDidAcceptCloudKitShareWith cloudKitShareMetadata: CKShare.Metadata) {
        acceptCloudKitShare(metadata: cloudKitShareMetadata)
    }

    private func acceptCloudKitShare(metadata: CKShare.Metadata) {
        Task {
            do {
                let container = CKContainer(identifier: metadata.containerIdentifier)
                _ = try await container.accept(metadata)
                await CKContainer.tapsnap.fetchAllGroups()
                await CKContainer.tapsnap.subscribeToInbox()
                await CKContainer.tapsnap.fetchUnreadMessages()
            } catch {
                AppLogger.cloudKit.error("Failed to accept CloudKit share: \(error.localizedDescription, privacy: .public)")
            }
        }
    }
}
