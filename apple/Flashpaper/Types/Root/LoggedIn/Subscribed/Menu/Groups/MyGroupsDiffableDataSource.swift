// MyGroupsDiffableDataSource.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

final class MyGroupsDiffableDataSource: UICollectionViewDiffableDataSource<Int, GroupValue> {
    init(collectionView: UICollectionView) {
        super.init(collectionView: collectionView) { collectionView, indexPath, groupValue -> UICollectionViewCell? in
            guard let cell = collectionView.dequeueReusableCell(withReuseIdentifier: MyGroupCollectionViewCell.id,
                                                                for: indexPath) as? MyGroupCollectionViewCell,
                  let record = groupValue.record else {
                return nil
            }
            cell.configure(record: record)
            return cell
        }

        supplementaryViewProvider = { [weak self] collectionView, kind, indexPath -> UICollectionReusableView? in
            guard kind == UICollectionView.elementKindSectionHeader,
                  let header = collectionView.dequeueReusableSupplementaryView(
                      ofKind: kind,
                      withReuseIdentifier: GroupHeaderCollectionReusableView.id,
                      for: indexPath
                  ) as? GroupHeaderCollectionReusableView else {
                return nil
            }

            guard let page = self?.sectionIdentifier(for: indexPath.section) else { return nil }
            header.configure(text: "Page \(page + 1)")
            return header
        }

        reorderingHandlers.canReorderItem = { [weak self] _ in
            Current.cloudKitUserSubject.value != nil && (self?.snapshot().numberOfItems ?? 0) > 1
        }
        reorderingHandlers.didReorder = { transaction in
            guard let account = Current.cloudKitUserSubject.value?.recordID.recordName else { return }
            let records = GroupPages.reordered(from: transaction.initialSnapshot, to: transaction.finalSnapshot)
            Current.groupPages.save(records, account: account)
        }
    }
}
