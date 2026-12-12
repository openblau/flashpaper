// NewGroupViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

enum NewGroupAlertFactory {
    static func makeAlert(onCreate: @escaping (String) -> Void) -> UIAlertController {
        let alert = UIAlertController(title: L10n.titleNewGroup,
                                      message: L10n.bodyNewGroup,
                                      preferredStyle: .alert)

        let createAction = UIAlertAction(title: L10n.titleCreate, style: .default) { _ in
            guard let name = alert.textFields?.first?.text?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !name.isEmpty else {
                return
            }
            Haptics.play(.tap)
            onCreate(name)
        }
        createAction.isEnabled = false

        alert.addTextField { textField in
            textField.placeholder = L10n.titleGroupName
            textField.clearButtonMode = .whileEditing
            textField.autocapitalizationType = .words
            textField.addAction(UIAction { _ in
                let text = textField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                createAction.isEnabled = !text.isEmpty
            }, for: .editingChanged)
        }

        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
        alert.addAction(createAction)
        return alert
    }
}
