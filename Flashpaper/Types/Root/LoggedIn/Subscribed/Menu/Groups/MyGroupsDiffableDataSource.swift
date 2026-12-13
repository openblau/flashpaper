// MyGroupsDiffableDataSource.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

final class MyGroupsDiffableDataSource: UICollectionViewDiffableDataSource<GroupSection, GroupValue> {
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

            let section = self?.sectionIdentifier(for: indexPath.section)
            switch section {
            case .ownedGroups:
                header.configure(text: L10n.ownedGroups)
            case .memberGroups:
                header.configure(text: L10n.memberGroups)
            case .none:
                header.configure(text: "")
            }
            return header
        }
    }
}
