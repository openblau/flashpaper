// LoggedInViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import CoreLocation
import os
import UIKit

final class LoggedInViewController: UIViewController {
    lazy var tag: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.textColor = .tertiarySystemBackground
        l.text = self.title
        return l
    }()

    private lazy var camera: UINavigationController = {
        let nc = UINavigationController(navigationBarClass: PassthroughNavigationBar.self, toolbarClass: nil)
        nc.setViewControllers([CameraViewController()], animated: false)
        nc.isToolbarHidden = false
        return nc
    }()

    private var isInvalidated = false
    private var syncTask: Task<Void, Never>?

    override var childForStatusBarStyle: UIViewController? { camera }
    override var childForStatusBarHidden: UIViewController? { camera }
    override var childForHomeIndicatorAutoHidden: UIViewController? { camera }

    isolated deinit {
        syncTask?.cancel()
    }

    func invalidateForRootDismissal() {
        isInvalidated = true
        syncTask?.cancel()
        syncTask = nil
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        bootstrap()

        let initialAccount = AccountScope.current()?.recordName
        syncTask = Task { [weak self] in
            // Verify live iCloud account matches cached session before starting any CloudKit sync.
            guard let verified = await CKContainer.flashpaper.verifyLiveAccountSession(),
                  !Task.isCancelled, self?.isInvalidated != true,
                  initialAccount == nil || verified.recordName == initialAccount else { return }
            // Ensure keys are synced/created first so incoming messages can be decrypted immediately.
            await PeerPush.shared.refreshAfterKeyBootstrap { await CKContainer.flashpaper.bootstrapKeys() }
            guard !Task.isCancelled, self?.isInvalidated != true, AccountScope.current() == verified else { return }
            async let groups: Void = CKContainer.flashpaper.fetchAllGroups()
            async let subscription: Void = CKContainer.flashpaper.subscribeToInbox()
            _ = await (groups, subscription)
            guard !Task.isCancelled, self?.isInvalidated != true, AccountScope.current() == verified else { return }
            await CKContainer.flashpaper.fetchUnreadMessages()
            guard !Task.isCancelled, self?.isInvalidated != true, AccountScope.current() == verified else { return }
            await CKContainer.flashpaper.autoFlushExpiredMessagesIfEnabled()
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        showCameraIfNeeded()
    }

    func showCameraIfNeeded() {
        guard !isInvalidated,
              viewIfLoaded?.window != nil,
              !isBeingDismissed,
              (presentingViewController as? RootViewController)?.isSettlingRoot != true,
              !ProcessInfo.processInfo.isRunningUnitTests,
              let profile = Current.cloudKitUserSubject.value,
              ProfileSetupViewController.shouldPresent(for: profile, duringOnboarding: false),
              presentedViewController == nil,
              camera.presentedViewController == nil else { return }
        camera.present(ProfileSetupViewController(profile: profile), animated: true)
    }
}

extension LoggedInViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(tag)
        tag.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        tag.centerYAnchor.constraint(equalTo: view.centerYAnchor).isActive = true

        // Embed camera as a child view controller rather than presenting a full-screen
        // modal so root dismissal never re-triggers viewDidAppear on an intermediate stack (F102).
        addChild(camera)
        camera.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(camera.view)
        NSLayoutConstraint.activate([
            camera.view.topAnchor.constraint(equalTo: view.topAnchor),
            camera.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            camera.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            camera.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])
        camera.didMove(toParent: self)
    }
}
