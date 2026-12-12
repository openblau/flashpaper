// MenuViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import os
import PhotosUI
import UIKit

final class MenuViewController: UIViewController {
    let menuSections: [SectionItem] = [
        SectionItem(menuItems: [
            MenuItem(systemName: "person.crop.square", titleText: L10n.titleProfile),
        ]),
        SectionItem(menuItems: [
            MenuItem(systemName: "person.2", titleText: L10n.titleMyGroups),
            MenuItem(systemName: "iphone.gen3.radiowaves.left.and.right",
                     titleText: "Tap to Pair",
                     subtitleText: "Touch two iPhones together to share or join a group"),
        ]),
        SectionItem(menuItems: [
            MenuItem(systemName: "square.and.arrow.down", titleText: L10n.titleAutoSave, subtitleText: L10n.subtitleAutoAve),
            MenuItem(systemName: "hand.draw", titleText: L10n.titleVisualizer, subtitleText: L10n.subtitleVisualizer),
        ]),
        SectionItem(menuItems: [
            MenuItem(systemName: "gear", titleText: L10n.titleSettings, subtitleText: L10n.subtitleSettings),
        ]),
        SectionItem(header: "Security",
                    menuItems: [
                        MenuItem(systemName: "lock.shield", titleText: L10n.titleResetKeys, subtitleText: L10n.subtilteResetKeys),
                    ]),
    ]

    lazy var tableView: UITableView = {
        let t = UITableView(frame: .zero, style: .insetGrouped)
        t.register(MenuCellTableViewCell.self, forCellReuseIdentifier: MenuCellTableViewCell.id)
        t.register(ToggleTableViewCell.self, forCellReuseIdentifier: ToggleTableViewCell.id)
        t.register(AvatarNameTableViewCell.self, forCellReuseIdentifier: AvatarNameTableViewCell.id)
        t.translatesAutoresizingMaskIntoConstraints = false
        t.rowHeight = UITableView.automaticDimension
        t.estimatedRowHeight = 44.0
        t.dataSource = self
        t.delegate = self
        return t
    }()

    lazy var closeButton: UIBarButtonItem = {
        let b = UIBarButtonItem(barButtonSystemItem: .close,
                                target: self,
                                action: #selector(closeMenuAction))
        return b
    }()

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Menu"
        navigationItem.leftBarButtonItem = closeButton
        configureViews()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        tableView.reloadRows(at: [IndexPath(row: 0, section: 0)], with: .none)
    }

    // MARK: - Actions

    @objc func closeMenuAction() {
        Haptics.play(.cancel)
        dismiss(animated: true)
    }

    @objc func updateAvatar() {
        Haptics.play(.tap)
        var configuration = PHPickerConfiguration(photoLibrary: .shared())
        configuration.selectionLimit = 1
        configuration.filter = .images
        let picker = PHPickerViewController(configuration: configuration)
        picker.delegate = self
        present(picker, animated: true)
    }

    func presentEditDisplayNameAlert() {
        let currentName = UserDefaults.standard.string(forKey: Constant.currentUserName) ?? ""
        let alert = UIAlertController(title: L10n.titleProfile,
                                      message: "Update the display name shown on your taps",
                                      preferredStyle: .alert)
        alert.addTextField { textField in
            textField.text = currentName
            textField.placeholder = "Your Name"
            textField.clearButtonMode = .whileEditing
            textField.autocapitalizationType = .words
        }
        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
        alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default) { [weak self] _ in
            guard let name = alert.textFields?.first?.text,
                  !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                Haptics.play(.warning)
                return
            }
            Haptics.play(.tap)
            Task { [weak self] in
                let saved = await CKContainer.tapsnap.updateUser(name: name)
                Haptics.confirm(saved)
                self?.tableView.reloadRows(at: [IndexPath(row: 0, section: 0)], with: .automatic)
            }
        })
        present(alert, animated: true)
    }
}

// MARK: - ViewBootstrappable

extension MenuViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(tableView)
        tableView.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
        tableView.bottomAnchor.constraint(equalTo: view.bottomAnchor).isActive = true
        tableView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        tableView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true
    }
}

extension MenuViewController: PHPickerViewControllerDelegate {
    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let itemProvider = results.first?.itemProvider,
              itemProvider.canLoadObject(ofClass: UIImage.self) else {
            return
        }

        itemProvider.loadObject(ofClass: UIImage.self) { [weak self] object, error in
            if let error {
                AppLogger.photoLibrary.error("Failed loading picked avatar image: \(error.localizedDescription, privacy: .public)")
                return
            }
            guard let image = object as? UIImage else { return }

            Task { @MainActor [weak self] in
                guard let smallImage = image.scale(to: 256.0),
                      let pngData = smallImage.pngData() else {
                    return
                }
                let outputFileURL = URL.randomURL
                do {
                    try pngData.write(to: outputFileURL, options: .atomic)
                } catch {
                    AppLogger.fileManager.error("Failed writing avatar temp file: \(error.localizedDescription, privacy: .public)")
                    return
                }

                UserDefaults.standard.set(pngData, forKey: Constant.currentUserAvatar)
                let saved = await CKContainer.tapsnap.updateUser(image: outputFileURL)
                Haptics.confirm(saved)
                if saved {
                    self?.tableView.reloadRows(at: [IndexPath(row: 0, section: 0)], with: .automatic)
                }
            }
        }
    }
}
