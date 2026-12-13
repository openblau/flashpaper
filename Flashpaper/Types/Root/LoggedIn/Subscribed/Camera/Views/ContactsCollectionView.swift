// ContactsCollectionView.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

final class ContactsCollectionView: UICollectionView {
    private static let columns = 4
    private static let rows = 2
    private lazy var groupsDataSource = CameraGroupsDiffableDataSource(collectionView: self)

    init() {
        super.init(frame: .zero, collectionViewLayout: Self.makeLayout())
        dataSource = groupsDataSource
        translatesAutoresizingMaskIntoConstraints = false
        showsHorizontalScrollIndicator = false
        backgroundColor = .systemBackground
        isPagingEnabled = true
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func showGroups(_ groups: [CKRecord]) -> Int {
        var snapshot = NSDiffableDataSourceSnapshot<GroupSection, GroupValue>()
        snapshot.appendSections([.ownedGroups])
        snapshot.appendItems(groups.map { GroupValue(record: $0) })
        groupsDataSource.apply(snapshot, animatingDifferences: window != nil)
        let pageSize = Self.columns * Self.rows
        return (snapshot.numberOfItems + pageSize - 1) / pageSize
    }

    // Fill each page left to right, then continue on the next row.
    private static func makeLayout() -> UICollectionViewLayout {
        let configuration = UICollectionViewCompositionalLayoutConfiguration()
        configuration.scrollDirection = .horizontal
        configuration.contentInsetsReference = .none
        return UICollectionViewCompositionalLayout(sectionProvider: { _, environment in
            let pageSize = NSCollectionLayoutSize(widthDimension: .fractionalWidth(1), heightDimension: .fractionalHeight(1))
            let rowSize = NSCollectionLayoutSize(widthDimension: .fractionalWidth(1), heightDimension: .fractionalHeight(1 / CGFloat(rows)))
            let itemSize = NSCollectionLayoutSize(widthDimension: .fractionalWidth(1 / CGFloat(columns)), heightDimension: .fractionalHeight(1))
            let item = NSCollectionLayoutItem(layoutSize: itemSize)
            let pixel = 1 / max(1, environment.traitCollection.displayScale)
            item.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 0, bottom: pixel, trailing: pixel)
            let row = NSCollectionLayoutGroup.horizontal(layoutSize: rowSize, repeatingSubitem: item, count: columns)
            let page = NSCollectionLayoutGroup.vertical(layoutSize: pageSize, repeatingSubitem: row, count: rows)
            return NSCollectionLayoutSection(group: page)
        }, configuration: configuration)
    }
}
