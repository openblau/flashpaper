// MyGroupsDiffableDataSource.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import UIKit

nonisolated enum MyGroupsSection: Hashable, Sendable {
    case invitations
    case page(Int)
}

final class MyGroupsDiffableDataSource: UICollectionViewDiffableDataSource<MyGroupsSection, GroupValue> {
    static func snapshot(groups: [CKRecord],
                         pending: [PhoneMembership] = []) -> NSDiffableDataSourceSnapshot<MyGroupsSection, GroupValue> {
        var result = NSDiffableDataSourceSnapshot<MyGroupsSection, GroupValue>()
        if !pending.isEmpty {
            result.appendSections([.invitations])
            result.appendItems(pending.map { GroupValue(record: $0.displayRecord) }, toSection: .invitations)
        }
        let pageSnapshot = GroupPages.snapshot(groups)
        for page in pageSnapshot.sectionIdentifiers where page >= 0 {
            let section = MyGroupsSection.page(page)
            result.appendSections([section])
            result.appendItems(pageSnapshot.itemIdentifiers(inSection: page), toSection: section)
        }
        result.reconfigureItems(result.itemIdentifiers.filter { $0.record?.recordType == "PhoneGroup" })
        return result
    }

    static func pageOnlySnapshot(
        from snapshot: NSDiffableDataSourceSnapshot<MyGroupsSection, GroupValue>
    ) -> NSDiffableDataSourceSnapshot<Int, GroupValue> {
        var pages = NSDiffableDataSourceSnapshot<Int, GroupValue>()
        for section in snapshot.sectionIdentifiers {
            guard case let .page(page) = section, page >= 0 else { continue }
            pages.appendSections([page])
            let items = snapshot.itemIdentifiers(inSection: section).filter {
                $0.record?.recordType != "PhoneGroup"
            }
            pages.appendItems(items, toSection: page)
        }
        return pages
    }

    static func reordered(
        from initial: NSDiffableDataSourceSnapshot<MyGroupsSection, GroupValue>,
        to final: NSDiffableDataSourceSnapshot<MyGroupsSection, GroupValue>
    ) -> [CKRecord]? {
        GroupPages.reordered(from: pageOnlySnapshot(from: initial), to: pageOnlySnapshot(from: final))
    }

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
                    if let photo = PeerPush.shared.groupPicture(for: row) ?? person?.photo {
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

            guard let section = self?.sectionIdentifier(for: indexPath.section) else { return nil }
            switch section {
            case .invitations:
                header.configure(text: "Invitations")
            case let .page(page):
                header.configure(text: "Page \(page + 1)")
            }
            return header
        }

        reorderingHandlers.canReorderItem = { [weak self] value in
            guard let self, value.record?.recordType != "PhoneGroup",
                  Current.cloudKitUserSubject.value != nil else { return false }
            let current = self.snapshot()
            guard case .page = current.sectionIdentifier(containingItem: value) else { return false }
            return Self.pageOnlySnapshot(from: current).numberOfItems > 1
        }
        reorderingHandlers.didReorder = { transaction in
            guard let profile = Current.cloudKitUserSubject.value,
                  let records = Self.reordered(from: transaction.initialSnapshot, to: transaction.finalSnapshot) else { return }
            Current.groupPages.save(records,
                                    account: profile.stableAccountIdentifier,
                                    legacyAccount: profile.recordID.recordName)
        }
    }
}
