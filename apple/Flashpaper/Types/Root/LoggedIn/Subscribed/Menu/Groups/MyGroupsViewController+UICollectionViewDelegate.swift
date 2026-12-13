// MyGroupsViewController+UICollectionViewDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

extension MyGroupsViewController: UICollectionViewDelegate {
    func collectionView(_ collectionView: UICollectionView, willDisplay cell: UICollectionViewCell, forItemAt indexPath: IndexPath) {
        (cell as? MyGroupCollectionViewCell)?.onDetails = { [weak self] record in
            if record.isOwnedByCurrentUser { self?.editGroup(record) }
            else { self?.manageGroup(record) }
        }
    }

    func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
        guard let cell = collectionView.cellForItem(at: indexPath) as? MyGroupCollectionViewCell,
              let record = cell.record else {
            return
        }
        collectionView.deselectItem(at: indexPath, animated: true)
        manageGroup(record)
    }

    private func manageGroup(_ record: CKRecord) {
        Haptics.play(.tap)
        Task { [weak self] in
            guard let self else { return }
            await CKContainer.flashpaper.manage(group: record, sender: self)
        }
    }

    func collectionView(_ collectionView: UICollectionView,
                        contextMenuConfigurationForItemAt indexPath: IndexPath,
                        point _: CGPoint) -> UIContextMenuConfiguration? {
        guard let cell = collectionView.cellForItem(at: indexPath) as? MyGroupCollectionViewCell,
              let record = cell.record else {
            return nil
        }

        return UIContextMenuConfiguration(identifier: nil, previewProvider: nil) { [weak self] _ -> UIMenu? in
            guard let self else { return nil }
            return self.buildContextMenu(for: record)
        }
    }

    private func buildContextMenu(for selectedGroup: CKRecord) -> UIMenu {
        let pairNearby = UIAction(
            title: "Tap to Pair",
            image: UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
        ) { [weak self] _ in
            self?.presentPairing(for: selectedGroup)
        }

        let share = UIAction(title: L10n.titleShare, image: UIImage(systemName: "square.and.arrow.up")) { [weak self] _ in
            self?.manageGroup(selectedGroup)
        }

        if selectedGroup.isOwnedByCurrentUser {
            let edit = UIAction(title: "Edit Group", image: UIImage(systemName: "pencil")) { [weak self] _ in
                self?.editGroup(selectedGroup)
            }

            let delete = UIAction(title: L10n.titleDelete, image: UIImage(systemName: "trash"), attributes: .destructive) { [weak self] _ in
                guard let self else { return }
                Haptics.play(.tap)
                let alert = DeleteGroupAlertFactory.makeAlert(record: selectedGroup)
                self.present(alert, animated: true)
            }

            let destructiveMenu = UIMenu(title: "", options: .displayInline, children: [delete])
            return UIMenu(title: "", children: [pairNearby, share, edit, destructiveMenu])
        } else {
            let leave = UIAction(title: "Leave Group", image: UIImage(systemName: "rectangle.portrait.and.arrow.right"), attributes: .destructive) { _ in
                Haptics.play(.tap)
                Task {
                    let left = await CKContainer.flashpaper.leaveGroup(record: selectedGroup)
                    Haptics.confirm(left)
                }
            }
            let destructiveMenu = UIMenu(title: "", options: .displayInline, children: [leave])
            return UIMenu(title: "", children: [pairNearby, share, destructiveMenu])
        }
    }
}
