// ContactsCollectionView.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

final class ContactsCollectionView: UICollectionView {
    var diffableDataSource: CameraGroupsDiffableDataSource?
    private let flowLayout: UICollectionViewFlowLayout
    private var lastLayoutWidth: CGFloat = 0

    init() {
        let layout = UICollectionViewFlowLayout()
        layout.scrollDirection = .horizontal
        layout.minimumLineSpacing = 1
        layout.minimumInteritemSpacing = 1
        flowLayout = layout

        super.init(frame: .zero, collectionViewLayout: layout)
        diffableDataSource = CameraGroupsDiffableDataSource(collectionView: self)
        dataSource = diffableDataSource

        translatesAutoresizingMaskIntoConstraints = false
        showsHorizontalScrollIndicator = false
        backgroundColor = .systemBackground
        isPagingEnabled = true
        register(ContactCollectionViewCell.self,
                 forCellWithReuseIdentifier: ContactCollectionViewCell.id)
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.width > 0, bounds.width != lastLayoutWidth else { return }
        lastLayoutWidth = bounds.width

        let scale = max(1.0, traitCollection.displayScale)
        let hairline = 1.0 / scale
        let side = floor((bounds.width - hairline * 3.0) / 4.0)
        guard side > 0 else { return }

        flowLayout.minimumLineSpacing = hairline
        flowLayout.minimumInteritemSpacing = hairline
        flowLayout.itemSize = CGSize(width: side, height: side)
        flowLayout.invalidateLayout()
    }
}
