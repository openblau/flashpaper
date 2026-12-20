// DeleteGroupViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

enum DeleteGroupAlertFactory {
    static let confirmationText = "CONFIRM"

    static func confirmationMessage(for groupName: String?) -> String {
        let trimmed = groupName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if trimmed.isEmpty {
            return L10n.bodyDeleteGroup
        }
        return "Deleting “\(trimmed)” will permanently remove everybody from the group. Type \"\(confirmationText)\" in caps to confirm."
    }

    static func makeAlert(
        record: CKRecord,
        presenter: UIViewController? = nil,
        onStart: (() -> Void)? = nil,
        onComplete: ((Bool) -> Void)? = nil,
        deleteHandler: ((CKRecord.ID) async -> Bool)? = nil
    ) -> UIAlertController {
        let groupName = record[GroupKey.name] as? String
        let alert = UIAlertController(
            title: L10n.titleDeleteGroup,
            message: confirmationMessage(for: groupName),
            preferredStyle: .alert
        )

        let deleteAction = UIAlertAction(title: L10n.titleDelete, style: .destructive) { _ in
            Haptics.play(.tap)
            onStart?()
            let recordID = record.recordID
            let performDelete = deleteHandler ?? { await CKContainer.flashpaper.removeGroup(recordID: $0) }
            Task { @MainActor in
                let deleted = await performDelete(recordID)
                Haptics.confirm(deleted)
                if let onComplete {
                    onComplete(deleted)
                } else if !deleted, let presenter, presenter.viewIfLoaded?.window != nil,
                          presenter.presentedViewController == nil {
                    let failure = UIAlertController(
                        title: L10n.titleDeleteGroup,
                        message: "Couldn’t delete this group. Check your connection and try again.",
                        preferredStyle: .alert
                    )
                    failure.addAction(UIAlertAction(title: L10n.titleDone, style: .default))
                    presenter.present(failure, animated: true)
                }
            }
        }
        deleteAction.isEnabled = false

        alert.addTextField { textField in
            textField.placeholder = confirmationText
            textField.clearButtonMode = .whileEditing
            textField.autocapitalizationType = .allCharacters
            textField.autocorrectionType = .no
            textField.addAction(UIAction { _ in
                deleteAction.isEnabled = (textField.text == confirmationText)
            }, for: .editingChanged)
        }

        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
        alert.addAction(deleteAction)
        return alert
    }
}
