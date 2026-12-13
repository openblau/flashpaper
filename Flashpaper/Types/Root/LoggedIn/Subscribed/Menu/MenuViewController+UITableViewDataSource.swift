// MenuViewController+UITableViewDataSource.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension MenuViewController: UITableViewDataSource {
    func numberOfSections(in _: UITableView) -> Int {
        menuSections.count
    }

    func tableView(_: UITableView, numberOfRowsInSection section: Int) -> Int {
        guard menuSections.indices.contains(section) else { return 0 }
        return menuSections[section].menuItems.count
    }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        switch indexPath {
        case IndexPath(row: 0, section: 0):
            guard let cell = tableView.dequeueReusableCell(withIdentifier: AvatarNameTableViewCell.id,
                                                           for: indexPath) as? AvatarNameTableViewCell else {
                fatalError("Could not create AvatarNameTableViewCell")
            }
            cell.avatarView.removeTarget(self, action: #selector(updateAvatar), for: .touchUpInside)
            cell.avatarView.addTarget(self, action: #selector(updateAvatar), for: .touchUpInside)
            cell.configure()
            return cell
        case IndexPath(row: 0, section: 2):
            let cell = tableView.dequeueReusableCell(withIdentifier: ToggleTableViewCell.id, for: indexPath)
            let menuItem = menuSections[indexPath.section].menuItems[indexPath.row]
            (cell as? ToggleTableViewCell)?.configure(
                menuItem: menuItem,
                enabled: UserDefaults.standard.bool(forKey: Constant.settingAutoSave)
            )
            return cell
        case IndexPath(row: 1, section: 2):
            let cell = tableView.dequeueReusableCell(withIdentifier: ToggleTableViewCell.id, for: indexPath)
            let menuItem = menuSections[indexPath.section].menuItems[indexPath.row]
            (cell as? ToggleTableViewCell)?.configure(
                menuItem: menuItem,
                enabled: UserDefaults.standard.bool(forKey: Constant.showVisualizer)
            )
            return cell
        case IndexPath(row: 2, section: 2):
            let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
            let provider = MusicProvider.current
            var content = UIListContentConfiguration.subtitleCell()
            content.image = provider.icon
            content.imageProperties.maximumSize = CGSize(width: 30, height: 30)
            content.imageProperties.cornerRadius = provider == .appleMusic ? 7 : 0
            content.text = "Music"
            content.secondaryText = MusicProvider.preference == .automatic ? "Automatic · " + provider.title : provider.title
            cell.contentConfiguration = content
            cell.accessoryType = .disclosureIndicator
            return cell
        case IndexPath(row: 0, section: 4):
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let menuItem = menuSections[indexPath.section].menuItems[indexPath.row]
            (cell as? MenuCellTableViewCell)?.configure(menuItem: menuItem)
            if isFlushingMessages {
                let spinner = UIActivityIndicatorView(style: .medium)
                spinner.startAnimating()
                cell.accessoryView = spinner
                cell.accessoryType = .none
            } else {
                cell.accessoryView = nil
                cell.accessoryType = .none
            }
            return cell
        case IndexPath(row: 1, section: 4):
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let baseItem = menuSections[indexPath.section].menuItems[indexPath.row]
            let dynamicItem = MenuItem(
                systemName: baseItem.systemName,
                titleText: baseItem.titleText,
                subtitleText: AutoFlushPolicy.current().subtitle
            )
            (cell as? MenuCellTableViewCell)?.configure(menuItem: dynamicItem)
            cell.accessoryView = nil
            cell.accessoryType = .disclosureIndicator
            return cell
        default:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let menuItem = menuSections[indexPath.section].menuItems[indexPath.row]
            (cell as? MenuCellTableViewCell)?.configure(menuItem: menuItem)
            cell.accessoryView = nil
            cell.accessoryType = indexPath.section == 0 ? .disclosureIndicator : .none
            return cell
        }
    }

    func tableView(_: UITableView, titleForHeaderInSection section: Int) -> String? {
        menuSections[section].header
    }
}
