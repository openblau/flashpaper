// CameraGroupsDiffableDataSource.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

final class CameraGroupsDiffableDataSource: UICollectionViewDiffableDataSource<Int, GroupValue> {
    private final class Latest {
        var records = [CKRecord.ID: CKRecord]()
    }

    // Equal identifiers can carry a newer record object. Cells use the newest one without a snapshot.
    private let latest: Latest

    init(collectionView: UICollectionView) {
        let latest = Latest()
        let contact = UICollectionView.CellRegistration<ContactCollectionViewCell, GroupValue> { cell, _, group in
            guard let record = group.record else { return }
            cell.configure(record: latest.records[record.recordID] ?? record)
        }
        self.latest = latest
        super.init(collectionView: collectionView) { collectionView, indexPath, group in
            collectionView.dequeueConfiguredReusableCell(using: contact, for: indexPath, item: group)
        }
    }

    func latestRecord(for id: CKRecord.ID) -> CKRecord? { latest.records[id] }

    func remember(_ records: [CKRecord]) {
        latest.records = Dictionary(records.map { ($0.recordID, $0) }, uniquingKeysWith: { _, newest in newest })
    }
}
