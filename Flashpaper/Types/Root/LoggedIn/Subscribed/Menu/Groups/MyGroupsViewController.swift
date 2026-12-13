// MyGroupsViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Combine
import os
import UIKit

final class MyGroupsViewController: UIViewController {
    var cancellables = Set<AnyCancellable>()

    private lazy var activityIndicatorView: UIActivityIndicatorView = {
        let v = UIActivityIndicatorView(style: .large)
        v.translatesAutoresizingMaskIntoConstraints = false
        v.hidesWhenStopped = true
        return v
    }()

    private lazy var emptyLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.text = "Tap + to create a group, or tap two iPhones together to join one."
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

    private lazy var myGroupsCollectionView: MyGorupsCollectionView = {
        let v = MyGorupsCollectionView()
        v.delegate = self
        v.refreshControl?.addTarget(self, action: #selector(refreshGroupsAction), for: .valueChanged)
        return v
    }()

    override func viewDidLoad() {
        super.viewDidLoad()
        title = L10n.titleMyGroups
        view.backgroundColor = .systemBackground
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
        Task {
            await CKContainer.flashpaper.fetchAllGroups()
        }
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
        Task {
            await CKContainer.flashpaper.fetchAllGroups()
        }
    }
}

extension MyGroupsViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(myGroupsCollectionView)
        myGroupsCollectionView.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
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
        Current.cloudKitGroupsSubject
            .receive(on: DispatchQueue.main)
            .compactMap { $0 }
            .sink { [weak self] groups in
                guard let self else { return }
                self.activityIndicatorView.stopAnimating()
                self.myGroupsCollectionView.refreshControl?.endRefreshing()

                let ownedItems = groups
                    .filter { $0.isOwnedByCurrentUser }
                    .map { GroupValue(record: $0) }

                let memberItems = groups
                    .filter { !$0.isOwnedByCurrentUser }
                    .map { GroupValue(record: $0) }

                let isEmpty = ownedItems.isEmpty && memberItems.isEmpty
                self.emptyLabel.isHidden = !isEmpty
                self.emptyPairButton.isHidden = !isEmpty

                var snapshot = NSDiffableDataSourceSnapshot<GroupSection, GroupValue>()
                if !ownedItems.isEmpty {
                    snapshot.appendSections([.ownedGroups])
                    snapshot.appendItems(ownedItems, toSection: .ownedGroups)
                }
                if !memberItems.isEmpty {
                    snapshot.appendSections([.memberGroups])
                    snapshot.appendItems(memberItems, toSection: .memberGroups)
                }

                self.myGroupsCollectionView.diffableDataSource?.apply(snapshot, animatingDifferences: true)
            }
            .store(in: &cancellables)
    }
}
