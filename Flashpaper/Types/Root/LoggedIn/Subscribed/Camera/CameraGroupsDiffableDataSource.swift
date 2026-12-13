// CameraGroupsDiffableDataSource.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

final class CameraGroupsDiffableDataSource: UICollectionViewDiffableDataSource<GroupSection, GroupValue> {
    init(collectionView: UICollectionView) {
        let contact = UICollectionView.CellRegistration<ContactCollectionViewCell, GroupValue> { cell, _, group in
            if let record = group.record { cell.configure(record: record) }
        }
        super.init(collectionView: collectionView) { collectionView, indexPath, group in
            collectionView.dequeueConfiguredReusableCell(using: contact, for: indexPath, item: group)
        }
    }
}
