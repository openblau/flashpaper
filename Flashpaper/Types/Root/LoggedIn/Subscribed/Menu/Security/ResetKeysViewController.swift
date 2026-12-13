// ResetKeysViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

enum ResetKeysAlertFactory {
    private static let confirmationText = "RESET KEYS"

    static func makeAlert() -> UIAlertController {
        let alert = UIAlertController(title: L10n.titleResetKeys,
                                      message: L10n.bodyResetKeys,
                                      preferredStyle: .alert)

        let resetAction = UIAlertAction(title: L10n.titleReset, style: .destructive) { _ in
            Haptics.play(.warning)
            Task {
                await CKContainer.flashpaper.removeAllSubscriptions()
                await CKContainer.flashpaper.bootstrapKeys(reset: true)
            }
        }
        resetAction.isEnabled = false

        alert.addTextField { textField in
            textField.placeholder = confirmationText
            textField.clearButtonMode = .whileEditing
            textField.autocapitalizationType = .allCharacters
            textField.addAction(UIAction { _ in
                resetAction.isEnabled = (textField.text == confirmationText)
            }, for: .editingChanged)
        }

        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
        alert.addAction(resetAction)
        return alert
    }
}
