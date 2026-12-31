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
            .sink { [weak self] groups in
                PeerPush.shared.syncGroupTitles(groups)
                self?.showPhoneLink()
                Task { await PeerPush.shared.checkDeliveredGroups() }
            }
            .store(in: &cancellables)
        Current.identityConflictSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] conflict in
                guard let self else { return }
                if conflict {
                    self.showIdentityConflict()
                } else {
                    self.identityConflictAcknowledged = false
                }
            }
            .store(in: &cancellables)
        Current.identityConflictPromptRequested
            .receive(on: DispatchQueue.main)
            .sink { [weak self] in
                guard let self else { return }
                self.identityConflictAcknowledged = false
                self.showIdentityConflict()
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
        showIdentityConflict()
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
    private(set) var presentingIdentityConflict = false
    private var identityConflictAcknowledged = false

    private func receivePhoneLink(_ contexts: Set<UIOpenURLContext>) {
        if Self.queuePhoneLink(contexts.map(\.url)) { showPhoneLink() }
    }

    // Both cold starts and openURLContexts must survive onboarding and key setup.
    static func queuePhoneLink(
        _ urls: [URL],
        defaults: UserDefaults = .standard,
        credentials: PeerCredentialStore = .shared
    ) -> Bool {
        guard let url = urls.first(where: { $0.absoluteString.hasPrefix(PhoneGroupLink.app) }) else { return false }
        do {
            try credentials.write([
                String(url.absoluteString.prefix(321)),
                Current.cloudKitUserSubject.value?.stableAccountIdentifier ?? "",
            ], for: Self.pendingLink)
            defaults.set(true, forKey: Self.pendingLink)
            return true
        } catch {
            return false
        }
    }

    static func scopedPhoneLink(_ stored: [String]?, account: String, legacyAccount: String? = nil) -> [String]? {
        guard let text = stored?.first, !text.isEmpty else { return nil }
        let owner = stored?.count == 1 ? "" : stored?[1] ?? ""
        guard owner.isEmpty || owner == account || owner == legacyAccount else { return nil }
        return [text, account]
    }

    // Links are scoped to the stable creator account so an alias update keeps them.
    static func scopedPhoneLink(_ stored: [String]?, for profile: CKRecord) -> [String]? {
        scopedPhoneLink(stored, account: profile.stableAccountIdentifier, legacyAccount: profile.recordID.recordName)
    }

    func showPhoneLink() {
        guard !presentingLink, window?.windowScene?.activationState == .foregroundActive,
              let profile = Current.cloudKitUserSubject.value,
              Current.cloudKitGroupsSubject.value != nil else { return }
        let stored = PeerCredentialStore.shared.read(Self.pendingLink)
            ?? UserDefaults.standard.string(forKey: Self.pendingLink).map { [$0] }
        guard let scoped = Self.scopedPhoneLink(stored, for: profile),
              let text = scoped.first, var presenter = window?.rootViewController else { return }
        if scoped != stored, (try? PeerCredentialStore.shared.write(scoped, for: Self.pendingLink)) != nil,
           UserDefaults.standard.object(forKey: Self.pendingLink) is String {
            UserDefaults.standard.removeObject(forKey: Self.pendingLink)
        }
        while let next = presenter.presentedViewController {
            presenter = next
        }
        guard !(presenter is UIAlertController), presenter.canPresentGroupShare else { return }
        let link = try? PhoneGroupLink(text, now: Int64(Date().timeIntervalSince1970 * 1000))
        let alert = UIAlertController(title: link.map { "Join “\($0.offer.title)”?" } ?? "Invitation unavailable",
                                      message: link == nil ? "This link is invalid or expired. Ask for a new invitation."
                                          : "Only join if you trust the sender. " + PeerStorage.disclosure,
                                      preferredStyle: .alert)
        presentingLink = true
        let finish = { [weak self] in
            guard let self else { return }
            presentingLink = false
            let current = PeerCredentialStore.shared.read(Self.pendingLink)?.first
                ?? UserDefaults.standard.string(forKey: Self.pendingLink)
            if current == text {
                PeerCredentialStore.shared.remove(Self.pendingLink)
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
                        let hasJoined = PeerPush.shared.memberships().contains {
                            !$0.owned && $0.group == link?.offer.group && $0.state == .member
                        }
                        result = hasJoined ? "You’re in. Open the camera to send a flash to everyone."
                            : "Check My Groups for confirmation from the owner’s phone."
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

    /// Another device published this account's identity. Say why sending stopped and offer to use this device.
    func showIdentityConflict() {
        guard Current.identityConflictSubject.value,
              !presentingIdentityConflict,
              !identityConflictAcknowledged,
              window?.windowScene?.activationState == .foregroundActive,
              var presenter = window?.rootViewController else { return }
        while let next = presenter.presentedViewController {
            presenter = next
        }
        guard !(presenter is UIAlertController), presenter.canPresentGroupShare else { return }
        if let coordinator = presenter.transitionCoordinator {
            coordinator.animate(alongsideTransition: nil) { [weak self] _ in
                self?.showIdentityConflict()
            }
            return
        }
        let alert = UIAlertController(
            title: "Flashpaper Is Active on Another Device",
            message: "Your iCloud account set up Flashpaper on another iPhone or iPad, so this device can’t send taps. "
                + "You can still open taps you already received. Using this device creates new keys and stops the other one from sending.",
            preferredStyle: .alert
        )
        presentingIdentityConflict = true
        alert.addAction(UIAlertAction(title: "Not Now", style: .cancel) { [weak self] _ in
            self?.presentingIdentityConflict = false
            self?.identityConflictAcknowledged = true
        })
        alert.addAction(UIAlertAction(title: "Use This Device", style: .destructive) { [weak self] _ in
            self?.presentingIdentityConflict = false
            self?.identityConflictAcknowledged = true
            Task {
                await CKContainer.flashpaper.removeAllSubscriptions()
                await CKContainer.flashpaper.bootstrapKeys(reset: true)
            }
        })
        presenter.present(alert, animated: true)
        Task { @MainActor [weak self, weak presenter, alert] in
            guard let self, self.presentingIdentityConflict, presenter?.presentedViewController !== alert else { return }
            self.presentingIdentityConflict = false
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
        guard UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete),
              Current.cloudKitUserSubject.value != nil
        else {
            return
        }
        // LoggedInViewController owns the initial sync, including cold starts from an invite,
        // but cold launch still runs serialized live-account verification immediately.
        guard isReturn else {
            Task { _ = await CKContainer.flashpaper.verifyLiveAccountSession() }
            return
        }
        Task {
            guard let verified = await CKContainer.flashpaper.verifyLiveAccountSession(),
                  Current.cloudKitUserSubject.value != nil else { return }
            await PeerPush.shared.refreshAfterKeyBootstrap { await CKContainer.flashpaper.bootstrapKeys() }
            guard AccountScope.current() == verified else { return }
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
