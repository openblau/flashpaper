// MyGroupsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import os
import SwiftUI
import UIKit

final class MyGroupsViewController: UIViewController {
    var cancellables = Set<AnyCancellable>()
    var sharingTask: Task<Void, Never>?
    var refreshGroups: () async -> Void = { await CKContainer.flashpaper.fetchAllGroups() }
    var memberships: () -> [PhoneMembership] = { PeerPush.shared.memberships() }

    private lazy var activityIndicatorView: UIActivityIndicatorView = {
        let v = UIActivityIndicatorView(style: .large)
        v.translatesAutoresizingMaskIntoConstraints = false
        v.hidesWhenStopped = true
        return v
    }()

    private(set) lazy var emptyLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.textColor = .secondaryLabel
        l.font = UIFont.preferredFont(forTextStyle: .body)
        l.textAlignment = .center
        l.numberOfLines = 0
        l.isHidden = true
        return l
    }()

    private lazy var emptyPairButton: UIButton = {
        var config = UIButton.Configuration.filled()
        config.title = "Tap to Pair Nearby"
        config.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
        config.imagePadding = 8
        config.cornerStyle = .capsule
        config.baseBackgroundColor = .systemBlue
        config.baseForegroundColor = .white
        let b = UIButton(configuration: config)
        b.translatesAutoresizingMaskIntoConstraints = false
        b.isHidden = true
        b.addTarget(self, action: #selector(pairNearbyAction), for: .touchUpInside)
        return b
    }()

    func showMembers(_ selection: GroupMemberSelection) {
        let members = PhoneGroupsView(selection: selection) { [weak self] group in
            guard let sheet = self?.presentedViewController as? UIHostingController<PhoneGroupsView>,
                  sheet.canPresentGroupShare else { return }
            await CKContainer.flashpaper.manage(group: group, sender: sheet)
        }
        present(UIHostingController(rootView: members), animated: true)
    }

    func openInvitation(_ row: PhoneMembership) {
        guard !row.owned, row.state == .invited || row.state == .joining else { return }
        Task { [weak self] in
            do { try await PeerPush.shared.joinGroup(row) }
            catch {
                let alert = UIAlertController(title: "Couldn’t join group", message: "Check your connection and retry in My Groups.", preferredStyle: .alert)
                alert.addAction(UIAlertAction(title: "OK", style: .default))
                self?.present(alert, animated: true)
            }
        }
    }

    private(set) lazy var myGroupsCollectionView: MyGroupsCollectionView = {
        let v = MyGroupsCollectionView()
        v.delegate = self
        v.refreshControl?.addTarget(self, action: #selector(refreshGroupsAction), for: .valueChanged)
        return v
    }()

    override func viewDidLoad() {
        super.viewDidLoad()
        title = L10n.titleMyGroups
        view.backgroundColor = .systemGroupedBackground
        activityIndicatorView.startAnimating()
        let addButton = UIBarButtonItem(barButtonSystemItem: .add, target: self, action: #selector(newGroupAction))
        let pairButton = UIBarButtonItem(
            image: UIImage(systemName: "iphone.gen3.radiowaves.left.and.right"),
            style: .plain,
            target: self,
            action: #selector(pairNearbyAction)
        )
        pairButton.accessibilityLabel = "Tap to Pair"
        navigationItem.rightBarButtonItems = [addButton, pairButton]
        bootstrap()
        refreshGroupsAction()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        sharingTask?.cancel()
        sharingTask = nil
    }

    // MARK: - Actions

    @objc func newGroupAction() {
        GroupEditorViewController.presentNewGroup(from: self)
    }

    func editGroup(_ record: CKRecord) {
        guard record.isOwnedByCurrentUser else { return }
        Haptics.play(.tap)
        let editor = GroupEditorViewController(group: record)
        present(UINavigationController(rootViewController: editor), animated: true)
    }

    @objc func pairNearbyAction() {
        presentPairing(for: nil)
    }

    func presentPairing(for group: CKRecord?) {
        Haptics.play(.tap)
        let pairing = ProximityPairingViewController(initialGroup: group)
        let nav = UINavigationController(rootViewController: pairing)
        nav.modalPresentationStyle = .pageSheet
        present(nav, animated: true)
    }

    @objc func refreshGroupsAction() {
        let refresh = refreshGroups
        Task { [weak self] in
            await refresh()
            // Account and network errors can finish without publishing a snapshot.
            guard let self else { return }
            activityIndicatorView.stopAnimating()
            myGroupsCollectionView.refreshControl?.endRefreshing()
            if Current.cloudKitGroupsSubject.value == nil && myGroupsCollectionView.groupsDataSource.snapshot().numberOfItems == 0 {
                emptyLabel.text = "Couldn’t load your groups. Pull down to retry."
                emptyLabel.isHidden = false
            }
        }
    }
}

extension MyGroupsViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(myGroupsCollectionView)
        myGroupsCollectionView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor).isActive = true
        myGroupsCollectionView.bottomAnchor.constraint(equalTo: view.bottomAnchor).isActive = true
        myGroupsCollectionView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        myGroupsCollectionView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true

        view.addSubview(activityIndicatorView)
        activityIndicatorView.centerXAnchor.constraint(equalTo: myGroupsCollectionView.centerXAnchor).isActive = true
        activityIndicatorView.centerYAnchor.constraint(equalTo: myGroupsCollectionView.centerYAnchor).isActive = true

        view.addSubview(emptyLabel)
        emptyLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        emptyLabel.centerYAnchor.constraint(equalTo: view.centerYAnchor, constant: -24).isActive = true
        emptyLabel.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 32).isActive = true
        emptyLabel.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -32).isActive = true

        view.addSubview(emptyPairButton)
        emptyPairButton.topAnchor.constraint(equalTo: emptyLabel.bottomAnchor, constant: 18).isActive = true
        emptyPairButton.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        emptyPairButton.heightAnchor.constraint(equalToConstant: 46).isActive = true
    }

    func configureStreams() {
        Current.cameraGroupsByPage(memberships: { [weak self] in self?.memberships() ?? [] })
            .sink { [weak self] snapshot in
                guard let self else { return }
                let pending = memberships().filter { !$0.owned && $0.state != .member }
                // Show phone invitations once a load finishes without an iCloud snapshot.
                guard let groups = snapshot.groups ?? (Current.loadingInitialGroups.value || pending.isEmpty ? nil : [])
                else { return }
                self.activityIndicatorView.stopAnimating()
                let list = self.myGroupsCollectionView
                list.refreshControl?.endRefreshing()
                self.emptyLabel.text = "Tap + to create a group or use Tap to Pair to join one."
                self.emptyLabel.isHidden = !groups.isEmpty || !pending.isEmpty
                self.emptyPairButton.isHidden = self.emptyLabel.isHidden
                var pages = GroupPages.snapshot(groups)
                if !pending.isEmpty {
                    if let first = pages.sectionIdentifiers.first { pages.insertSections([-1], beforeSection: first) }
                    else { pages.appendSections([-1]) }
                    pages.appendItems(pending.map { GroupValue(record: $0.displayRecord) }, toSection: -1)
                }
                pages.reconfigureItems(pages.itemIdentifiers.filter { $0.record?.recordType == "PhoneGroup" })
                list.groupsDataSource.apply(pages, animatingDifferences: list.window != nil)
            }
            .store(in: &cancellables)
    }
}
