// MenuViewController+UITableViewDelegate.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

extension MenuViewController: UITableViewDelegate {
    static let selectionActions: Set<MenuAction> = [.autoSave, .visualizer, .music, .sensors, .clearPendingMedia]

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)

        guard menuSections.indices.contains(indexPath.section),
              menuSections[indexPath.section].menuItems.indices.contains(indexPath.row) else { return }
        let action = menuSections[indexPath.section].menuItems[indexPath.row].action
        Haptics.play(Self.selectionActions.contains(action) ? .selection : .tap)
        switch action {
        case .profile:
            presentProfileEditor()
        case .savedTaps:
            navigationController?.pushViewController(SavedTapsViewController(), animated: true)
        case .myGroups:
            navigationController?.pushViewController(MyGroupsViewController(), animated: true)
        case .pairNearby:
            let pairing = ProximityPairingViewController()
            let nav = UINavigationController(rootViewController: pairing)
            nav.modalPresentationStyle = .pageSheet
            present(nav, animated: true)
        case .autoSave:
            var autoSave = UserDefaults.standard.bool(forKey: Constant.settingAutoSave)
            autoSave.toggle()
            UserDefaults.standard.set(autoSave, forKey: Constant.settingAutoSave)
            tableView.reloadRows(at: [indexPath], with: .automatic)
        case .visualizer:
            var visualizer = Current.showTouchVisuzlierSubject.value
            visualizer.toggle()
            UserDefaults.standard.set(visualizer, forKey: Constant.showVisualizer)
            Current.showTouchVisuzlierSubject.send(visualizer)
            tableView.reloadRows(at: [indexPath], with: .automatic)
        case .music:
            navigationController?.pushViewController(MusicSettingsViewController(), animated: true)
        case .sensors:
            navigationController?.pushViewController(SensorSettingsViewController(), animated: true)
        case .clearPendingMedia:
            present(clearPendingMediaAlert(), animated: true)
        case .settings:
            guard let settings = URL(string: UIApplication.openSettingsURLString) else { return }
            UIApplication.shared.open(settings)
        case .weatherSources:
            showWeatherSources()
        case .flushMessages:
            presentFlushMessagesSheet(sourceView: tableView.cellForRow(at: indexPath))
        case .autoFlushPolicy:
            presentAutoFlushPolicySheet(sourceView: tableView.cellForRow(at: indexPath))
        case .googleDrive:
            presentGoogleDriveAction(sourceView: tableView.cellForRow(at: indexPath))
        case .resetKeys:
            present(ResetKeysAlertFactory.makeAlert(), animated: true)
        }
    }
}
