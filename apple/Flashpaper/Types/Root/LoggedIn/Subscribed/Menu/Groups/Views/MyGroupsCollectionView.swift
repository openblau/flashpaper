// MyGroupsCollectionView.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

final class MyGroupsCollectionView: UICollectionView {
    private(set) lazy var groupsDataSource = MyGroupsDiffableDataSource(collectionView: self)

    init() {
        var list = UICollectionLayoutListConfiguration(appearance: .insetGrouped)
        list.headerMode = .supplementary
        super.init(frame: .zero, collectionViewLayout: UICollectionViewCompositionalLayout.list(using: list))
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .systemGroupedBackground
        refreshControl = UIRefreshControl()
        alwaysBounceVertical = true
        register(UICollectionViewListCell.self, forCellWithReuseIdentifier: "PhoneGroup")
        register(MyGroupCollectionViewCell.self, forCellWithReuseIdentifier: MyGroupCollectionViewCell.id)
        register(GroupHeaderCollectionReusableView.self,
                 forSupplementaryViewOfKind: UICollectionView.elementKindSectionHeader,
                 withReuseIdentifier: GroupHeaderCollectionReusableView.id)
        dataSource = groupsDataSource
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
}
