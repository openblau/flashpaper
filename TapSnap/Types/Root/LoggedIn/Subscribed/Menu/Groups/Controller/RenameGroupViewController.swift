// RenameGroupViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import UIKit

enum RenameGroupAlertFactory {
    static func makeAlert(record: CKRecord, currentName: String) -> UIAlertController {
        let alert = UIAlertController(title: L10n.titleRenameGroup,
                                      message: nil,
                                      preferredStyle: .alert)

        let renameAction = UIAlertAction(title: L10n.titleRename, style: .default) { _ in
            guard let newName = alert.textFields?.first?.text?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !newName.isEmpty else {
                return
            }
            Haptics.play(.tap)
            let recordID = record.recordID
            Task {
                let saved = await CKContainer.tapsnap.updateGroup(recordID: recordID, name: newName)
                Haptics.confirm(saved)
            }
        }
        renameAction.isEnabled = false

        alert.addTextField { textField in
            textField.placeholder = currentName
            textField.text = currentName
            textField.clearButtonMode = .whileEditing
            textField.autocapitalizationType = .words
            textField.addAction(UIAction { _ in
                let trimmed = textField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                renameAction.isEnabled = !trimmed.isEmpty && trimmed != currentName
            }, for: .editingChanged)
        }

        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
        alert.addAction(renameAction)
        return alert
    }
}
