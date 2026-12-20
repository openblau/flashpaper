// MenuViewController+UITableViewDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension MenuViewController: UITableViewDelegate {
    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)

        Haptics.play(indexPath.section == 2 ? .selection : .tap)
        switch indexPath {
        case IndexPath(row: 0, section: 0):
            presentProfileEditor()
        case IndexPath(row: 1, section: 0):
            navigationController?.pushViewController(SavedTapsViewController(), animated: true)
        case IndexPath(row: 0, section: 1):
            let myGroups = MyGroupsViewController()
            navigationController?.pushViewController(myGroups, animated: true)
        case IndexPath(row: 1, section: 1):
            let pairing = ProximityPairingViewController()
            let nav = UINavigationController(rootViewController: pairing)
            nav.modalPresentationStyle = .pageSheet
            present(nav, animated: true)
        case IndexPath(row: 0, section: 2):
            var autoSave = UserDefaults.standard.bool(forKey: Constant.settingAutoSave)
            autoSave.toggle()
            UserDefaults.standard.set(autoSave, forKey: Constant.settingAutoSave)
            tableView.reloadRows(at: [indexPath], with: .automatic)
        case IndexPath(row: 1, section: 2):
            var visualizer = Current.showTouchVisuzlierSubject.value
            visualizer.toggle()
            UserDefaults.standard.set(visualizer, forKey: Constant.showVisualizer)
            Current.showTouchVisuzlierSubject.send(visualizer)
            tableView.reloadRows(at: [indexPath], with: .automatic)
        case IndexPath(row: 2, section: 2):
            navigationController?.pushViewController(MusicSettingsViewController(), animated: true)
        case IndexPath(row: 3, section: 2):
            navigationController?.pushViewController(SensorSettingsViewController(), animated: true)
        case Self.clearPendingMediaPath:
            present(clearPendingMediaAlert(), animated: true)
        case IndexPath(row: 0, section: 3):
            guard let settings = URL(string: UIApplication.openSettingsURLString) else { return }
            UIApplication.shared.open(settings)
        case IndexPath(row: 1, section: 3):
            showWeatherSources()
        case IndexPath(row: 0, section: 4):
            presentFlushMessagesSheet(sourceView: tableView.cellForRow(at: indexPath))
        case IndexPath(row: 1, section: 4):
            presentAutoFlushPolicySheet(sourceView: tableView.cellForRow(at: indexPath))
        case Self.googleDrivePath:
            presentGoogleDriveAction(sourceView: tableView.cellForRow(at: indexPath))
        case IndexPath(row: 0, section: 5):
            let alert = ResetKeysAlertFactory.makeAlert()
            present(alert, animated: true)
        default:
            break
        }
    }
}
