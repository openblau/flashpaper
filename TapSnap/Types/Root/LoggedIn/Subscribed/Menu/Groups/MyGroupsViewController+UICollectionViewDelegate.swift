// MyGroupsViewController+UICollectionViewDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import os
import PhotosUI
import UIKit

extension MyGroupsViewController: UICollectionViewDelegate {
    func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
        guard let cell = collectionView.cellForItem(at: indexPath) as? MyGroupCollectionViewCell,
              let record = cell.record else {
            return
        }
        Haptics.play(.tap)
        Task { [weak self] in
            guard let self else { return }
            await CKContainer.tapsnap.manage(group: record, sender: self)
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
            Current.cloudKitSelectedGroupSubject.send(record)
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
            guard let self else { return }
            Haptics.play(.tap)
            Task {
                await CKContainer.tapsnap.manage(group: selectedGroup, sender: self)
            }
        }

        if selectedGroup.isOwnedByCurrentUser {
            let rename = UIAction(title: L10n.titleRename, image: UIImage(systemName: "square.and.pencil")) { [weak self] _ in
                guard let self else { return }
                Haptics.play(.tap)
                let alert = RenameGroupAlertFactory.makeAlert(
                    record: selectedGroup,
                    currentName: selectedGroup[GroupKey.name] as? String ?? ""
                )
                self.present(alert, animated: true)
            }

            let image = UIAction(title: L10n.titleImage, image: UIImage(systemName: "photo")) { [weak self] _ in
                guard let self else { return }
                Haptics.play(.tap)
                var config = PHPickerConfiguration(photoLibrary: .shared())
                config.selectionLimit = 1
                config.filter = .images
                let picker = PHPickerViewController(configuration: config)
                picker.delegate = self
                self.present(picker, animated: true)
            }

            let delete = UIAction(title: L10n.titleDelete, image: UIImage(systemName: "trash"), attributes: .destructive) { [weak self] _ in
                guard let self else { return }
                Haptics.play(.tap)
                let alert = DeleteGroupAlertFactory.makeAlert(record: selectedGroup)
                self.present(alert, animated: true)
            }

            let destructiveMenu = UIMenu(title: "", options: .displayInline, children: [delete])
            return UIMenu(title: "", children: [pairNearby, share, rename, image, destructiveMenu])
        } else {
            let leave = UIAction(title: "Leave Group", image: UIImage(systemName: "rectangle.portrait.and.arrow.right"), attributes: .destructive) { _ in
                Haptics.play(.tap)
                Task {
                    let left = await CKContainer.tapsnap.leaveGroup(record: selectedGroup)
                    Haptics.confirm(left)
                }
            }
            let destructiveMenu = UIMenu(title: "", options: .displayInline, children: [leave])
            return UIMenu(title: "", children: [pairNearby, share, destructiveMenu])
        }
    }
}

extension MyGroupsViewController: PHPickerViewControllerDelegate {
    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let selectedGroup = Current.cloudKitSelectedGroupSubject.value,
              let itemProvider = results.first?.itemProvider,
              itemProvider.canLoadObject(ofClass: UIImage.self) else {
            return
        }

        let recordID = selectedGroup.recordID
        itemProvider.loadObject(ofClass: UIImage.self) { object, error in
            if let error {
                AppLogger.photoLibrary.error("Failed loading group image: \(error.localizedDescription, privacy: .public)")
                return
            }
            guard let image = object as? UIImage else { return }

            Task { @MainActor in
                guard let smallImage = image.scale(to: 512.0),
                      let pngData = smallImage.pngData() else {
                    return
                }
                let outputFileURL = URL.randomURL
                do {
                    try pngData.write(to: outputFileURL, options: .atomic)
                } catch {
                    AppLogger.fileManager.error("Failed writing group image temp file: \(error.localizedDescription, privacy: .public)")
                    return
                }
                let saved = await CKContainer.tapsnap.updateGroup(recordID: recordID, image: outputFileURL)
                Haptics.confirm(saved)
            }
        }
    }
}
