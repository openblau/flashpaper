// MyGroupsDiffableDataSource.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

final class MyGroupsDiffableDataSource: UICollectionViewDiffableDataSource<Int, GroupValue> {
    init(collectionView: UICollectionView) {
        super.init(collectionView: collectionView) { collectionView, indexPath, groupValue -> UICollectionViewCell? in
            if let record = groupValue.record, record.recordType == "PhoneGroup" {
                let cell = collectionView.dequeueReusableCell(withReuseIdentifier: "PhoneGroup", for: indexPath) as! UICollectionViewListCell
                var content = UIListContentConfiguration.subtitleCell()
                content.text = groupValue.name
                content.image = UIImage(systemName: "person.2.fill")
                cell.accessories = []
                if let row = PeerPush.shared.memberships().first(where: { !$0.owned && $0.cameraID == record.recordID.recordName }) {
                    let status = row.state == .member ? "Joined" : row.state == .joining ? "Connecting…" : "Invitation"
                    let person = PeerPush.shared.profile(for: row)?.portrait
                    let name = PeerPush.shared.customLabel(row.peer) ?? person?.name ?? PeerPush.shared.contacts().names[row.peer] ?? "Paired phone"
                    if let photo = person?.photo {
                        content.image = photo
                        content.imageProperties.maximumSize = CGSize(width: 32, height: 32)
                        content.imageProperties.cornerRadius = 16
                    }
                    content.secondaryText = status + " · " + name
                    if row.state != .member {
                        content.secondaryText = status + " · " + name + "\n" + PeerStorage.disclosure
                        content.secondaryTextProperties.numberOfLines = 0
                        let button = UIButton(configuration: .tinted(), primaryAction: UIAction(title: row.state == .joining ? "Retry" : "Join") { [weak collectionView] _ in
                            (collectionView?.delegate as? MyGroupsViewController)?.openInvitation(row)
                        })
                        button.sizeToFit()
                        cell.accessories = [.customView(configuration: .init(customView: button, placement: .trailing()))]
                    }
                }
                cell.contentConfiguration = content
                return cell
            }
            guard let cell = collectionView.dequeueReusableCell(withReuseIdentifier: MyGroupCollectionViewCell.id,
                                                                for: indexPath) as? MyGroupCollectionViewCell,
                let record = groupValue.record
            else {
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
                  ) as? GroupHeaderCollectionReusableView
            else {
                return nil
            }

            guard let page = self?.sectionIdentifier(for: indexPath.section) else { return nil }
            header.configure(text: page < 0 ? "Invitations" : "Page \(page + 1)")
            return header
        }

        reorderingHandlers.canReorderItem = { [weak self] value in
            value.record?.recordType != "PhoneGroup" && Current.cloudKitUserSubject.value != nil && (self?.snapshot().numberOfItems ?? 0) > 1
        }
        reorderingHandlers.didReorder = { transaction in
            guard let profile = Current.cloudKitUserSubject.value,
                  let records = GroupPages.reordered(from: transaction.initialSnapshot, to: transaction.finalSnapshot) else { return }
            Current.groupPages.save(records.filter { $0.recordType != "PhoneGroup" },
                                    account: profile.stableAccountIdentifier,
                                    legacyAccount: profile.recordID.recordName)
        }
    }
}
