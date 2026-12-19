// SceneDelegate.swift
// Copyright (c) 2026 Flashpaper, LLC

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
               options connectionOptions: UIScene.ConnectionOptions)
    {
        guard let windowScene = scene as? UIWindowScene else { return }
        if ProcessInfo.processInfo.isRunningUnitTests {
            let hostWindow = UIWindow(windowScene: windowScene)
            hostWindow.rootViewController = UIViewController()
            hostWindow.makeKeyAndVisible()
            window = hostWindow
            return
        }
        if Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }

        let visualizerWindow = SensorVisualizerWindow(windowScene: windowScene,
                                                      primary: .systemBlue,
                                                      secondary: .systemBlue)
        visualizerWindow.rootViewController = RootViewController()
        let launch = FlashpaperLaunchView(frame: visualizerWindow.bounds,
                                          appearance: windowScene.traitCollection.userInterfaceStyle)
        visualizerWindow.addSubview(launch)
        launchView = launch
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

        Current.cloudKitGroupsSubject
            .compactMap { $0 }
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.showPhoneLink()
                Task { await PeerPush.shared.checkDeliveredGroups() }
            }
            .store(in: &cancellables)
        receivePhoneLink(connectionOptions.urlContexts)
        if let metadata = connectionOptions.cloudKitShareMetadata {
            GroupInvitationInbox.shared.receive(metadata)
        }
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        guard !ProcessInfo.processInfo.isRunningUnitTests else { return }
        guard scene === window?.windowScene else { return }
        launchView?.start()
        showPhoneLink()
        InboxNotificationReconciler.shared.acknowledgePeerAlerts()
        Task {
            await CKContainer.flashpaper.loadInbox().value
            if case let .completedFetching(urls) = Current.inboxURLsSubject.value {
                await InboxNotificationReconciler.shared.reconcile(unreadURLs: urls ?? [])
            }
        }
        PeerPush.shared.refresh()
        Task { await PeerPush.shared.checkDeliveredGroups() }
        (window?.rootViewController as? RootViewController)?.restoreSessionIfNeeded()
    }

    func sceneWillResignActive(_: UIScene) {
        launchView?.finish()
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

    func scene(_: UIScene, openURLContexts contexts: Set<UIOpenURLContext>) {
        receivePhoneLink(contexts)
        for context in contexts where SpotifyPhoneLogin.isCallback(context.url) {
            SpotifyClient.shared.phoneLogin.handle(context.url)
        }
    }

    static let pendingLink = "pending.phone.group.url"
    private(set) var presentingLink = false

    private func receivePhoneLink(_ contexts: Set<UIOpenURLContext>) {
        if Self.queuePhoneLink(contexts.map(\.url)) { showPhoneLink() }
    }

    // Both cold starts and openURLContexts must survive onboarding and key setup.
    static func queuePhoneLink(_ urls: [URL], defaults: UserDefaults = .standard) -> Bool {
        guard let url = urls.first(where: { $0.absoluteString.hasPrefix(PhoneGroupLink.app) }) else { return false }
        defaults.set(String(url.absoluteString.prefix(321)), forKey: Self.pendingLink)
        return true
    }

    func showPhoneLink() {
        guard !presentingLink, window?.windowScene?.activationState == .foregroundActive,
              Current.cloudKitUserSubject.value != nil, Current.cloudKitGroupsSubject.value != nil,
              let text = UserDefaults.standard.string(forKey: Self.pendingLink),
              var presenter = window?.rootViewController else { return }
        while let next = presenter.presentedViewController {
            presenter = next
        }
        guard !(presenter is UIAlertController), presenter.canPresentGroupShare else { return }
        let link = try? PhoneGroupLink(text, now: Int64(Date().timeIntervalSince1970 * 1000))
        let alert = UIAlertController(title: link.map { "Join “\($0.offer.title)”?" } ?? "Invitation unavailable",
                                      message: link == nil ? "This link is invalid or expired. Ask for a new invitation."
                                          : "Only join if you trust the sender. Keep both phones online to finish connecting.",
                                      preferredStyle: .alert)
        presentingLink = true
        let finish = { [weak self] in
            guard let self else { return }
            presentingLink = false
            if UserDefaults.standard.string(forKey: Self.pendingLink) == text {
                UserDefaults.standard.removeObject(forKey: Self.pendingLink)
            }
        }
        alert.addAction(UIAlertAction(title: link == nil ? "OK" : L10n.titleCancel, style: .cancel) { _ in finish() })
        if link != nil {
            alert.addAction(UIAlertAction(title: "Join Group", style: .default) { [weak presenter] _ in
                finish()
                Task {
                    let result: String
                    do {
                        try await PeerPush.shared.joinLink(text)
                        result = "Check My Groups for confirmation from the owner’s phone."
                    } catch {
                        result = "Couldn’t join. Check your connection or ask for a fresh link."
                    }
                    let notice = UIAlertController(title: "Group Invitation", message: result, preferredStyle: .alert)
                    notice.addAction(UIAlertAction(title: "OK", style: .default))
                    presenter?.present(notice, animated: true)
                }
            })
        }
        presenter.present(alert, animated: true)
        Task { @MainActor [weak self, weak presenter, alert] in
            guard let self, self.presentingLink, presenter?.presentedViewController !== alert else { return }
            self.presentingLink = false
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
              Current.cloudKitUserSubject.value != nil
        else {
            return
        }
        Task {
            _ = try? await CKContainer.flashpaper.ensureCurrentUser(refresh: true)
            guard Current.cloudKitUserSubject.value != nil else { return }
            await CKContainer.flashpaper.bootstrapKeys()
            await CKContainer.flashpaper.fetchAllGroups()
            await CKContainer.flashpaper.subscribeToInbox()
            await CKContainer.flashpaper.fetchUnreadMessages(silent: true)
            await CKContainer.flashpaper.autoFlushExpiredMessagesIfEnabled()
        }
    }

    func windowScene(_: UIWindowScene,
                     userDidAcceptCloudKitShareWith cloudKitShareMetadata: CKShare.Metadata)
    {
        GroupInvitationInbox.shared.receive(cloudKitShareMetadata)
    }
}
