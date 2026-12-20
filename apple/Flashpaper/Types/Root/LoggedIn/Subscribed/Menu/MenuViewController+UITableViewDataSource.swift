// MenuViewController+UITableViewDataSource.swift
// Copyright (c) 2026 Flashpaper, LLC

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
        let menuItem = menuSections[indexPath.section].menuItems[indexPath.row]
        switch menuItem.action {
        case .profile:
            guard let cell = tableView.dequeueReusableCell(withIdentifier: AvatarNameTableViewCell.id,
                                                           for: indexPath) as? AvatarNameTableViewCell
            else {
                fatalError("Could not create AvatarNameTableViewCell")
            }
            cell.avatarView.removeTarget(self, action: #selector(updateAvatar), for: .touchUpInside)
            cell.avatarView.addTarget(self, action: #selector(updateAvatar), for: .touchUpInside)
            cell.configure()
            return cell
        case .autoSave:
            let cell = tableView.dequeueReusableCell(withIdentifier: ToggleTableViewCell.id, for: indexPath)
            (cell as? ToggleTableViewCell)?.configure(
                menuItem: menuItem,
                enabled: UserDefaults.standard.bool(forKey: Constant.settingAutoSave)
            )
            return cell
        case .visualizer:
            let cell = tableView.dequeueReusableCell(withIdentifier: ToggleTableViewCell.id, for: indexPath)
            (cell as? ToggleTableViewCell)?.configure(
                menuItem: menuItem,
                enabled: UserDefaults.standard.bool(forKey: Constant.showVisualizer)
            )
            return cell
        case .music:
            let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
            let provider = MusicProvider.current
            var content = UIListContentConfiguration.subtitleCell()
            content.image = provider.icon
            content.imageProperties.maximumSize = CGSize(width: 30, height: 30)
            content.imageProperties.cornerRadius = provider == .appleMusic ? 7 : 0
            content.text = menuItem.titleText
            content.secondaryText = MusicProvider.preference == .automatic ? "Automatic · " + provider.title : provider.title
            cell.contentConfiguration = content
            cell.accessoryType = .disclosureIndicator
            return cell
        case .clearPendingMedia:
            let cell = MenuCellTableViewCell(style: .subtitle, reuseIdentifier: nil)
            let item = menuItem
            let count = inboxNotifications.pendingMediaCount
            cell.configure(menuItem: MenuItem(
                action: item.action,
                systemName: item.systemName,
                titleText: count == 0 ? "Reset App Badge" : item.titleText,
                subtitleText: count == 0 ? "Clear a stuck notification count" : "Dismiss download alerts on this iPhone"
            ))
            cell.accessibilityTraits = .button
            return cell
        case .weatherSources:
            let cell = MenuCellTableViewCell(style: .subtitle, reuseIdentifier: nil)
            cell.configure(menuItem: menuItem)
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
        case .flushMessages:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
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
        case .autoFlushPolicy:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let baseItem = menuItem
            let dynamicItem = MenuItem(
                action: baseItem.action,
                systemName: baseItem.systemName,
                titleText: baseItem.titleText,
                subtitleText: AutoFlushPolicy.current().subtitle
            )
            (cell as? MenuCellTableViewCell)?.configure(menuItem: dynamicItem)
            cell.accessoryView = nil
            cell.accessoryType = .disclosureIndicator
            return cell
        case .googleDrive:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            let subtitle: String
            if let email = GoogleDriveClient.shared.connectedEmail {
                subtitle = "Connected · \(email)"
            } else {
                subtitle = "Not connected · For Android groups"
            }
            (cell as? MenuCellTableViewCell)?.configure(menuItem: MenuItem(
                action: menuItem.action,
                systemName: menuItem.systemName,
                titleText: menuItem.titleText,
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
        case .savedTaps, .myGroups, .pairNearby, .sensors, .settings, .resetKeys:
            let cell = tableView.dequeueReusableCell(withIdentifier: MenuCellTableViewCell.id, for: indexPath)
            (cell as? MenuCellTableViewCell)?.configure(menuItem: menuItem)
            cell.accessoryView = nil
            cell.accessoryType = [.savedTaps, .sensors].contains(menuItem.action) ? .disclosureIndicator : .none
            return cell
        }
    }

    func tableView(_: UITableView, titleForHeaderInSection section: Int) -> String? {
        menuSections[section].header
    }
}
