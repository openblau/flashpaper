// MenuViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import AuthenticationServices
import CloudKit
import Combine
import os
import PhotosUI
import SafariServices
import UIKit
import WeatherKit

final class MenuViewController: UIViewController {
    var isFlushingMessages = false
    var isConnectingDrive = false
    var inboxNotifications = InboxNotificationReconciler.shared
    private var pendingMediaObservation: AnyCancellable?
    private var driveObservation: AnyCancellable?

    static let sections: [SectionItem] = [
        SectionItem(header: L10n.titleProfile, menuItems: [
            MenuItem(action: .profile, systemName: "person.crop.square", titleText: L10n.titleProfile),
            MenuItem(action: .savedTaps, systemName: "heart.fill", titleText: L10n.titleSavedTaps, subtitleText: "On this iPhone"),
        ]),
        SectionItem(menuItems: [
            MenuItem(action: .myGroups, systemName: "person.2", titleText: L10n.titleMyGroups),
            MenuItem(action: .pairNearby, systemName: "iphone.gen3.radiowaves.left.and.right",
                     titleText: "Tap to Pair",
                     subtitleText: "Touch two iPhones together to share or join a group"),
        ]),
        SectionItem(menuItems: [
            MenuItem(action: .autoSave, systemName: "square.and.arrow.down", titleText: L10n.titleAutoSave, subtitleText: L10n.subtitleAutoAve),
            MenuItem(action: .visualizer, systemName: "hand.draw", titleText: L10n.titleVisualizer, subtitleText: L10n.subtitleVisualizer),
            MenuItem(action: .music, systemName: "music.note", titleText: "Music"),
            MenuItem(action: .sensors, systemName: "slider.horizontal.3", titleText: "Sensors", subtitleText: "Location, motion and weather"),
            MenuItem(action: .clearPendingMedia, systemName: "xmark.circle", titleText: "Clear Pending Media"),
        ]),
        SectionItem(menuItems: [
            MenuItem(action: .settings, systemName: "gear", titleText: L10n.titleSettings, subtitleText: L10n.subtitleSettings),
            MenuItem(action: .weatherSources, systemName: "cloud.sun.fill", titleText: "Apple Weather", subtitleText: "Data Sources"),
        ]),
        SectionItem(header: "Cloud Storage",
                    menuItems: [
                        MenuItem(action: .flushMessages, systemName: "icloud.slash",
                                 titleText: "Flush Undownloaded Messages",
                                 subtitleText: "Delete unopened messages from iCloud"),
                        MenuItem(action: .autoFlushPolicy, systemName: "clock.arrow.circlepath",
                                 titleText: "Auto-Flush Server Messages",
                                 subtitleText: AutoFlushPolicy.current().subtitle),
                        MenuItem(action: .googleDrive, systemName: "externaldrive.connected.to.line.below",
                                 titleText: "Google Drive",
                                 subtitleText: "Connect for Android groups"),
                    ]),
        SectionItem(header: "Security",
                    menuItems: [
                        MenuItem(action: .resetKeys, systemName: "lock.shield", titleText: L10n.titleResetKeys, subtitleText: L10n.subtilteResetKeys),
                    ]),
    ]

    var menuSections = MenuViewController.sections
    // Tests replace the remote calls behind deferred presentations.
    var weatherSourcesURL: () async -> URL? = { try? await WeatherService.shared.attribution.legalPageURL }
    var flushServerMessages: (MessageFlushWindow) async throws -> MessageFlushReport = {
        try await CKContainer.flashpaper.flushUndownloadedMessages(olderThan: $0)
    }

    static func indexPath(for action: MenuAction, in sections: [SectionItem] = sections) -> IndexPath? {
        for (section, item) in sections.enumerated() {
            if let row = item.menuItems.firstIndex(where: { $0.action == action }) {
                return IndexPath(row: row, section: section)
            }
        }
        return nil
    }

    static let clearPendingMediaPath: IndexPath = {
        guard let path = indexPath(for: .clearPendingMedia) else { preconditionFailure("Missing clear-pending-media row") }
        return path
    }()

    func menuIndexPath(for action: MenuAction) -> IndexPath? {
        Self.indexPath(for: action, in: menuSections)
    }

    func reloadRows(for actions: [MenuAction], with animation: UITableView.RowAnimation = .none) {
        tableView.reloadRows(at: actions.compactMap { menuIndexPath(for: $0) }, with: animation)
    }

    lazy var tableView: UITableView = {
        let t = UITableView(frame: .zero, style: .insetGrouped)
        t.register(MenuCellTableViewCell.self, forCellReuseIdentifier: MenuCellTableViewCell.id)
        t.register(ToggleTableViewCell.self, forCellReuseIdentifier: ToggleTableViewCell.id)
        t.register(AvatarNameTableViewCell.self, forCellReuseIdentifier: AvatarNameTableViewCell.id)
        t.translatesAutoresizingMaskIntoConstraints = false
        t.rowHeight = UITableView.automaticDimension
        t.estimatedRowHeight = 44.0
        t.dataSource = self
        t.delegate = self
        return t
    }()

    lazy var closeButton: UIBarButtonItem = {
        let b = UIBarButtonItem(barButtonSystemItem: .close,
                                target: self,
                                action: #selector(closeMenuAction))
        return b
    }()

    private lazy var inviteButton = UIBarButtonItem(title: "Invite", style: .plain, target: self, action: #selector(invite))
    private var inviteTask: Task<Void, Never>?

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Menu"
        navigationItem.leftBarButtonItem = closeButton
        navigationItem.rightBarButtonItem = inviteButton
        configureViews()
        pendingMediaObservation = inboxNotifications.$pendingMediaCount
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.reloadRows(for: [.clearPendingMedia])
            }
        driveObservation = GoogleDriveClient.shared.connectionChanged
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.reloadRows(for: [.googleDrive])
            }
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        reloadRows(for: [.profile, .music, .autoFlushPolicy, .googleDrive])
    }

    // MARK: - Actions

    func showWeatherSources() {
        let sourceURL = weatherSourcesURL
        Task { [weak self] in
            let source = await sourceURL()
            guard let self, canPresentGroupShare else { return }
            if let source {
                present(SFSafariViewController(url: source), animated: true)
            } else {
                let alert = UIAlertController(title: "Apple Weather", message: "Data sources are unavailable. Try again later.",
                                              preferredStyle: .alert)
                alert.addAction(UIAlertAction(title: "OK", style: .default))
                present(alert, animated: true)
            }
        }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        inviteTask?.cancel()
        finishInvite()
    }

    private func finishInvite() {
        inviteTask = nil
        inviteButton.isEnabled = true
        inviteButton.title = "Invite"
    }

    @objc func closeMenuAction() {
        Haptics.play(.cancel)
        dismiss(animated: true)
    }

    @objc private func invite() {
        guard presentedViewController == nil else { return }
        startInvite()
    }

    private func startInvite(to selected: CKRecord? = nil, crossPlatform: Bool? = nil) {
        guard inviteTask == nil else { return }
        Haptics.play(.tap)
        inviteTask = Task { [weak self] in
            guard let self, !Task.isCancelled else { return }
            self.inviteButton.isEnabled = false
            defer { if !Task.isCancelled { self.finishInvite() } }
            if let selected {
                if let crossPlatform {
                    await self.prepareInvitation(to: selected, crossPlatform: crossPlatform)
                } else {
                    self.chooseInviteChannel(for: selected)
                }
                return
            }
            if Current.cloudKitGroupsSubject.value == nil {
                await CKContainer.flashpaper.fetchAllGroups()
            }
            guard !Task.isCancelled, self.canPresentGroupShare else { return }
            let groups = GroupInvitation.ownedGroups(Current.cloudKitGroupsSubject.value ?? [])
            if groups.count > 1 {
                self.chooseInviteGroup(groups)
            } else if let group = groups.first {
                self.chooseInviteChannel(for: group)
            } else {
                self.shareInvitation(GroupInvitation())
            }
        }
    }

    private func chooseInviteGroup(_ groups: [CKRecord]) {
        let picker = UIAlertController(title: "Invite to a group", message: "Choose a group to share.", preferredStyle: .actionSheet)
        for group in groups {
            picker.addAction(UIAlertAction(title: GroupInvitation.name(of: group), style: .default) { [weak self] _ in
                self?.startInvite(to: group)
            })
        }
        picker.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel))
        picker.popoverPresentationController?.sourceItem = inviteButton
        present(picker, animated: true)
    }

    private func chooseInviteChannel(for group: CKRecord) {
        let sheet = UIAlertController(
            title: "Invite to \(GroupInvitation.name(of: group))",
            message: "iPhone members use iCloud directly. Android members pull encrypted flashes from your Google Drive.",
            preferredStyle: .actionSheet
        )
        sheet.addAction(UIAlertAction(title: "iPhone (iCloud)", style: .default) { [weak self] _ in
            self?.startInvite(to: group, crossPlatform: false)
        })
        sheet.addAction(UIAlertAction(title: "Android / Cross-Platform", style: .default) { [weak self] _ in
            self?.startInvite(to: group, crossPlatform: true)
        })
        sheet.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel))
        sheet.popoverPresentationController?.sourceItem = inviteButton
        present(sheet, animated: true)
    }

    private func prepareInvitation(to group: CKRecord, crossPlatform: Bool) async {
        inviteButton.title = "Preparing…"
        do {
            let url = crossPlatform
                ? try await PeerPush.shared.createLink(for: group)
                : try await CKContainer.flashpaper.createOrReuseInvitationURL(for: group)
            guard !Task.isCancelled, canPresentGroupShare else { return }
            shareInvitation(GroupInvitation(group: (GroupInvitation.name(of: group), url)))
        } catch {
            guard !Task.isCancelled, canPresentGroupShare else { return }
            Haptics.play(.error)
            let message = crossPlatform
                ? "Check your connection and notification settings, then try again."
                : error.localizedDescription
            let alert = UIAlertController(title: "Couldn’t create invite", message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default))
            present(alert, animated: true)
        }
    }

    private func shareInvitation(_ invitation: GroupInvitation) {
        let sheet = UIActivityViewController(activityItems: [invitation.message], applicationActivities: nil)
        sheet.popoverPresentationController?.sourceItem = inviteButton
        present(sheet, animated: true)
    }

    @objc func updateAvatar() {
        Haptics.play(.tap)
        var configuration = PHPickerConfiguration(photoLibrary: .shared())
        configuration.selectionLimit = 1
        configuration.filter = .images
        let picker = PHPickerViewController(configuration: configuration)
        picker.delegate = self
        present(picker, animated: true)
    }

    func presentProfileEditor() {
        guard let profile = Current.cloudKitUserSubject.value else { return }
        let editor = ProfileSetupViewController(profile: profile, mode: .edit) { [weak self] in
            self?.reloadRows(for: [.profile], with: .automatic)
        }
        present(editor, animated: true)
    }

    func clearPendingMediaAlert() -> UIAlertController {
        let inbox = inboxNotifications
        let ids = inbox.pendingPeerMediaIDs()
        let alert = UIAlertController(
            title: ids.isEmpty ? "Reset App Badge?" : "Clear Pending Media?",
            message: ids.isEmpty
                ? "Clear any stale count on the Flashpaper icon. Unread messages will still count."
                : "Dismiss download alerts and update the app badge. Unread messages will still count, and delayed media can still arrive.",
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel))
        alert.addAction(UIAlertAction(title: ids.isEmpty ? "Reset" : "Clear", style: ids.isEmpty ? .default : .destructive) { _ in
            Haptics.play(.warning)
            Task {
                await inbox.clearPendingPeerMedia(ids, unreadURLs: PeerPush.shared.currentUnreadInboxURLs())
            }
        })
        return alert
    }

    func presentFlushMessagesSheet(sourceView: UIView?) {
        guard !isFlushingMessages else { return }

        let sheet = UIAlertController(
            title: "Flush Undownloaded Messages",
            message: "Clear unopened photos and older messages from iCloud. New videos stay available until everyone downloads them. Local copies are safe.",
            preferredStyle: .actionSheet
        )

        for window in [MessageFlushWindow.oneWeek, .oneMonth, .oneYear] {
            sheet.addAction(UIAlertAction(title: window.title, style: .default) { [weak self] _ in
                Haptics.play(.tap)
                self?.performServerMessageFlush(olderThan: window)
            })
        }

        sheet.addAction(UIAlertAction(title: MessageFlushWindow.all.title, style: .destructive) { [weak self] _ in
            Haptics.play(.warning)
            self?.performServerMessageFlush(olderThan: .all)
        })

        sheet.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in
            Haptics.play(.cancel)
        })

        if let popover = sheet.popoverPresentationController {
            popover.sourceView = sourceView ?? view
            popover.sourceRect = (sourceView ?? view).bounds
        }
        present(sheet, animated: true)
    }

    func presentAutoFlushPolicySheet(sourceView: UIView?) {
        let currentPolicy = AutoFlushPolicy.current()
        let sheet = UIAlertController(
            title: "Auto-Flush Server Messages",
            message: "Automatically clear unopened photos and older messages from iCloud. New videos stay available until everyone downloads them.",
            preferredStyle: .actionSheet
        )

        for policy in AutoFlushPolicy.allCases {
            let title = (policy == currentPolicy) ? "✓ \(policy.title)" : policy.title
            sheet.addAction(UIAlertAction(title: title, style: .default) { [weak self] _ in
                Haptics.play(.selection)
                AutoFlushPolicy.setCurrent(policy)
                UserDefaults.standard.removeObject(forKey: Constant.lastAutoFlushDate)
                self?.reloadRows(for: [.autoFlushPolicy], with: .automatic)
                if policy != .off {
                    Task {
                        await CKContainer.flashpaper.autoFlushExpiredMessagesIfEnabled()
                    }
                }
            })
        }

        sheet.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in
            Haptics.play(.cancel)
        })

        if let popover = sheet.popoverPresentationController {
            popover.sourceView = sourceView ?? view
            popover.sourceRect = (sourceView ?? view).bounds
        }
        present(sheet, animated: true)
    }

    func presentGoogleDriveAction(sourceView: UIView?) {
        guard !isConnectingDrive else { return }
        if let email = GoogleDriveClient.shared.connectedEmail {
            let sheet = UIAlertController(
                title: "Google Drive",
                message: "Connected as \(email). Used only to store and pull encrypted flashes shared with Android members. iPhone-to-iPhone groups stay on iCloud.",
                preferredStyle: .actionSheet
            )
            sheet.addAction(UIAlertAction(title: "Disconnect Google Drive", style: .destructive) { [weak self] _ in
                Haptics.play(.warning)
                try? GoogleDriveClient.shared.disconnect()
                self?.reloadRows(for: [.googleDrive], with: .automatic)
            })
            sheet.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in
                Haptics.play(.cancel)
            })
            if let popover = sheet.popoverPresentationController {
                popover.sourceView = sourceView ?? view
                popover.sourceRect = (sourceView ?? view).bounds
            }
            present(sheet, animated: true)
            return
        }

        guard let window = view.window else { return }
        isConnectingDrive = true
        reloadRows(for: [.googleDrive])
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.isConnectingDrive = false
                self.reloadRows(for: [.googleDrive])
            }
            do {
                try await GoogleDriveClient.shared.connect(from: window)
                Haptics.play(.success)
            } catch let error as ASWebAuthenticationSessionError where error.code == .canceledLogin {
                Haptics.play(.cancel)
            } catch {
                Haptics.play(.error)
                let alert = UIAlertController(
                    title: "Google Drive",
                    message: error.localizedDescription,
                    preferredStyle: .alert
                )
                alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default))
                self.present(alert, animated: true)
            }
        }
    }

    func performServerMessageFlush(olderThan window: MessageFlushWindow) {
        isFlushingMessages = true
        reloadRows(for: [.flushMessages])

        let flush = flushServerMessages
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.isFlushingMessages = false
                self.reloadRows(for: [.flushMessages])
            }

            do {
                let report = try await flush(window)
                Haptics.confirm(report.failedCount == 0)

                let message: String
                if report.matchedCount == 0 {
                    message = "No undownloaded messages \(window.shortDescription) were found on iCloud."
                } else if report.failedCount == 0 {
                    let noun = report.deletedCount == 1 ? "message" : "messages"
                    message = "Deleted \(report.deletedCount) \(window.shortDescription) \(noun) from iCloud."
                } else {
                    message = "Deleted \(report.deletedCount) of \(report.matchedCount) messages (\(report.failedCount) could not be removed)."
                }

                guard self.canPresentGroupShare else { return }
                let alert = UIAlertController(title: "iCloud Storage", message: message, preferredStyle: .alert)
                alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default) { _ in Haptics.play(.tap) })
                self.present(alert, animated: true)
            } catch {
                Haptics.play(.error)
                guard self.canPresentGroupShare else { return }
                let alert = UIAlertController(
                    title: "Flush Failed",
                    message: error.localizedDescription,
                    preferredStyle: .alert
                )
                alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default) { _ in Haptics.play(.tap) })
                self.present(alert, animated: true)
            }
        }
    }
}

// MARK: - ViewBootstrappable

extension MenuViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(tableView)
        tableView.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
        tableView.bottomAnchor.constraint(equalTo: view.bottomAnchor).isActive = true
        tableView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        tableView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true
    }
}

extension MenuViewController: PHPickerViewControllerDelegate {
    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let itemProvider = results.first?.itemProvider,
              itemProvider.canLoadObject(ofClass: UIImage.self)
        else {
            return
        }

        itemProvider.loadObject(ofClass: UIImage.self) { [weak self] object, error in
            if let error {
                AppLogger.photoLibrary.error("Failed loading picked avatar image: \(error.localizedDescription, privacy: .public)")
                return
            }
            guard let image = object as? UIImage else { return }

            Task { @MainActor [weak self] in
                guard let data = image.profilePhotoData() else { return }
                let saved = await CKContainer.flashpaper.updateUser(avatarData: data)
                Haptics.confirm(saved)
                if saved {
                    self?.reloadRows(for: [.profile], with: .automatic)
                }
            }
        }
    }
}
