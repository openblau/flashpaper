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
        nc.modalPresentationStyle = .fullScreen
        nc.isToolbarHidden = false
        return nc
    }()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        bootstrap()

        Task {
            // Ensure keys are synced/created first so incoming messages can be decrypted immediately.
            await PeerPush.shared.refreshAfterKeyBootstrap { await CKContainer.flashpaper.bootstrapKeys() }
            async let groups: Void = CKContainer.flashpaper.fetchAllGroups()
            async let subscription: Void = CKContainer.flashpaper.subscribeToInbox()
            _ = await (groups, subscription)
            await CKContainer.flashpaper.fetchUnreadMessages()
            await CKContainer.flashpaper.autoFlushExpiredMessagesIfEnabled()
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        showCameraIfNeeded()
    }

    func showCameraIfNeeded() {
        guard viewIfLoaded?.window != nil, !isBeingDismissed, presentedViewController == nil else { return }
        present(camera, animated: false) { [weak self] in
            guard let self, !ProcessInfo.processInfo.isRunningUnitTests,
                  let profile = Current.cloudKitUserSubject.value,
                  ProfileSetupViewController.shouldPresent(for: profile, duringOnboarding: false),
                  self.camera.presentedViewController == nil else { return }
            self.camera.present(ProfileSetupViewController(profile: profile), animated: true)
        }
    }
}

extension LoggedInViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(tag)
        tag.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        tag.centerYAnchor.constraint(equalTo: view.centerYAnchor).isActive = true
    }
}
