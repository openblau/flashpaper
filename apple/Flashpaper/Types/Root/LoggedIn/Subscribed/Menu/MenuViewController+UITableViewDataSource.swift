// MenuViewController+UITableViewDataSource.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit
import WeatherKit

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
        case Self.clearPendingMediaPath:
            let cell = MenuCellTableViewCell(style: .subtitle, reuseIdentifier: nil)
            let item = menuSections[indexPath.section].menuItems[indexPath.row]
            let count = inboxNotifications.pendingMediaCount
            cell.configure(menuItem: MenuItem(
                systemName: item.systemName,
                titleText: count == 0 ? "Reset App Badge" : item.titleText,
                subtitleText: count == 0 ? "Clear a stuck notification count" : "Dismiss download alerts on this iPhone"
            ))
            cell.accessibilityTraits = .button
            return cell
        case IndexPath(row: 1, section: 3):
            let cell = MenuCellTableViewCell(style: .subtitle, reuseIdentifier: nil)
            let item = menuSections[indexPath.section].menuItems[indexPath.row]
            cell.configure(menuItem: item)
            cell.accessoryType = .disclosureIndicator
            cell.accessibilityLabel = "Apple Weather data sources"
            Task { [weak cell] in
                guard let source = try? await WeatherService.shared.attribution, cell != nil,
                      let (data, _) = try? await URLSession.shared.data(from: source.combinedMarkLightURL),
                      let mark = UIImage(data: data), mark.size.height > 0 else { return }
                let attachment = NSTextAttachment(image: mark.withRenderingMode(.alwaysTemplate))
                attachment.bounds = CGRect(x: 0, y: -2, width: 17 * mark.size.width / mark.size.height, height: 17)
                cell?.textLabel?.attributedText = NSAttributedString(attachment: attachment)
            }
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
        case Self.googleDrivePath:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let baseItem = menuSections[indexPath.section].menuItems[indexPath.row]
            let subtitle: String
            if let email = GoogleDriveClient.shared.connectedEmail {
                subtitle = "Connected · \(email)"
            } else {
                subtitle = "Not connected · For Android groups"
            }
            (cell as? MenuCellTableViewCell)?.configure(menuItem: MenuItem(
                systemName: baseItem.systemName,
                titleText: baseItem.titleText,
                subtitleText: subtitle
            ))
            if isConnectingDrive {
                let spinner = UIActivityIndicatorView(style: .medium)
                spinner.startAnimating()
                cell.accessoryView = spinner
                cell.accessoryType = .none
            } else {
                cell.accessoryView = nil
                cell.accessoryType = .disclosureIndicator
            }
            return cell
        default:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let menuItem = menuSections[indexPath.section].menuItems[indexPath.row]
            (cell as? MenuCellTableViewCell)?.configure(menuItem: menuItem)
            cell.accessoryView = nil
            cell.accessoryType = indexPath.section == 0 || indexPath == IndexPath(row: 3, section: 2)
                ? .disclosureIndicator : .none
            return cell
        }
    }

    func tableView(_: UITableView, titleForHeaderInSection section: Int) -> String? {
        menuSections[section].header
    }
}
