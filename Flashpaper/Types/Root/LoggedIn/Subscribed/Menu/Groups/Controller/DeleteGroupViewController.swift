// DeleteGroupViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

enum DeleteGroupAlertFactory {
    private static let confirmationText = "CONFIRM"

    static func makeAlert(record: CKRecord) -> UIAlertController {
        let alert = UIAlertController(title: L10n.titleDeleteGroup,
                                      message: L10n.bodyDeleteGroup,
                                      preferredStyle: .alert)

        let deleteAction = UIAlertAction(title: L10n.titleDelete, style: .destructive) { _ in
            Haptics.play(.tap)
            let recordID = record.recordID
            Task {
                let saved = await CKContainer.flashpaper.removeGroup(recordID: recordID)
                Haptics.confirm(saved)
            }
        }
        deleteAction.isEnabled = false

        alert.addTextField { textField in
            textField.placeholder = confirmationText
            textField.clearButtonMode = .whileEditing
            textField.autocapitalizationType = .allCharacters
            textField.addAction(UIAction { _ in
                deleteAction.isEnabled = (textField.text == confirmationText)
            }, for: .editingChanged)
        }

        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
        alert.addAction(deleteAction)
        return alert
    }
}
