// SearchContactsViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Combine
import UIKit

final class SearchContactsViewController: UIViewController {
    private var cancellables = Set<AnyCancellable>()
    var allFriends: [FriendContact] = []

    lazy var contactsTableView: SearchContactsTableView = {
        SearchContactsTableView()
    }()

    private lazy var emptyView: EmptyDataView = {
        let v = EmptyDataView()
        v.alpha = 0.0
        v.isHidden = true
        return v
    }()

    private lazy var searchController: UISearchController = {
        let s = UISearchController(searchResultsController: nil)
        s.searchBar.autocapitalizationType = .none
        s.obscuresBackgroundDuringPresentation = false
        s.delegate = self
        s.searchBar.delegate = self
        s.searchResultsUpdater = self
        return s
    }()

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        title = L10n.titleSearch
        view.backgroundColor = .systemBackground
        navigationItem.searchController = searchController
        navigationItem.hidesSearchBarWhenScrolling = true
        bootstrap()
        Task {
            await CKContainer.flashpaper.fetchAllFriendsWithApp()
        }
    }

    func applyFilter(query: String) {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let filtered = trimmed.isEmpty
            ? allFriends
            : allFriends.filter { $0.displayName.localizedCaseInsensitiveContains(trimmed) }

        isEmptyVisible = filtered.isEmpty

        let items = filtered.map { SearchContactsValue(name: $0.displayName) }
        var snapshot = NSDiffableDataSourceSnapshot<SearchContactsSection, SearchContactsValue>()
        snapshot.appendSections([.friends])
        snapshot.appendItems(items, toSection: .friends)
        contactsTableView.diffableDataSource?.apply(snapshot, animatingDifferences: true)
    }

    private var isEmptyVisible: Bool = false {
        didSet {
            guard oldValue != isEmptyVisible else { return }
            if isEmptyVisible {
                emptyView.isHidden = false
                emptyView.startAnimation()
                UIView.animate(withDuration: 0.3) {
                    self.emptyView.alpha = 1.0
                }
            } else {
                emptyView.stopAnimation()
                UIView.animate(withDuration: 0.3, animations: {
                    self.emptyView.alpha = 0.0
                }) { [weak self] completed in
                    guard completed else { return }
                    self?.emptyView.isHidden = true
                }
            }
        }
    }
}

extension SearchContactsViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(contactsTableView)
        contactsTableView.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
        contactsTableView.bottomAnchor.constraint(equalTo: view.bottomAnchor).isActive = true
        contactsTableView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        contactsTableView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true

        view.addSubview(emptyView)
        emptyView.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        emptyView.centerYAnchor.constraint(equalTo: view.centerYAnchor).isActive = true
    }

    func configureStreams() {
        Current.cloudKitFriendsSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] friends in
                guard let self, let friends else { return }
                self.allFriends = friends
                self.applyFilter(query: self.searchController.searchBar.text ?? "")
            }
            .store(in: &cancellables)
    }
}
