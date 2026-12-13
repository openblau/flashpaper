// SearchContactsViewController+UISearchResultsUpdating.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension SearchContactsViewController: UISearchResultsUpdating {
    func searchBar(_: UISearchBar, selectedScopeButtonIndexDidChange _: Int) {}

    func updateSearchResults(for searchController: UISearchController) {
        applyFilter(query: searchController.searchBar.text ?? "")
    }
}
