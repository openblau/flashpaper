// GroupSensorsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import Combine
import UIKit

final class GroupSensorsViewController: UITableViewController {
    private let controls: GroupSensorControls
    private var changes: AnyCancellable?

    init(controls: GroupSensorControls) {
        self.controls = controls
        super.init(style: .insetGrouped)
        title = "Sensors"
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        navigationItem.rightBarButtonItem = UIBarButtonItem(systemItem: .close, primaryAction: UIAction { [weak self] _ in
            self?.dismiss(animated: true)
        })
        changes = controls.changes.sink { [weak self] in self?.refresh() }
        refresh()
    }

    private func refresh() {
        if controls.targets.isEmpty {
            var empty = UIContentUnavailableConfiguration.empty()
            empty.image = UIImage(systemName: "person.2")
            empty.text = "No Groups"
            empty.secondaryText = "Create or join a group to choose which sensors to share."
            contentUnavailableConfiguration = empty
        } else {
            contentUnavailableConfiguration = nil
        }
        tableView.reloadData()
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        controls.targets.count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let target = controls.targets[indexPath.row]
        let cell = UITableViewCell()
        cell.accessoryType = .disclosureIndicator
        let name = UILabel()
        name.font = .preferredFont(forTextStyle: .body)
        name.adjustsFontForContentSizeCategory = true
        name.numberOfLines = 0
        name.text = target.name
        let stack = UIStackView(arrangedSubviews: [name])
        stack.alignment = .center
        stack.spacing = 8
        var active: [String] = []
        for row in SensorSettingsViewController.rows {
            let enabled = controls.isOn(row.setting, for: target)
            if enabled { active.append(row.title) }
            let icon = UIImageView(image: UIImage(systemName: row.symbol))
            icon.tintColor = enabled ? row.setting.activeColor : .tertiaryLabel
            icon.contentMode = .center
            icon.widthAnchor.constraint(equalToConstant: 24).isActive = true
            stack.addArrangedSubview(icon)
        }
        stack.translatesAutoresizingMaskIntoConstraints = false
        cell.contentView.addSubview(stack)
        let margins = cell.contentView.layoutMarginsGuide
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: margins.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: margins.trailingAnchor),
            stack.topAnchor.constraint(equalTo: margins.topAnchor),
            stack.bottomAnchor.constraint(equalTo: margins.bottomAnchor),
            cell.contentView.heightAnchor.constraint(greaterThanOrEqualToConstant: 52)
        ])
        cell.isAccessibilityElement = true
        cell.accessibilityLabel = target.name
        cell.accessibilityValue = active.isEmpty ? "All off" : active.joined(separator: ", ")
        cell.accessibilityTraits = .button
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        let target = controls.targets[indexPath.row]
        let detail = SensorSwitchesViewController(controls: controls, target: target)
        navigationController?.pushViewController(detail, animated: true)
    }
}

private final class SensorSwitchesViewController: UITableViewController {
    private let controls: GroupSensorControls
    private let target: GroupSensorControls.Target
    private var changes: AnyCancellable?
    private var cells: [UITableViewCell] = []

    init(controls: GroupSensorControls, target: GroupSensorControls.Target) {
        self.controls = controls
        self.target = target
        super.init(style: .insetGrouped)
        title = target.name
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        cells = SensorSettingsViewController.rows.map { row in
            let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
            cell.selectionStyle = .none
            let toggle = UISwitch()
            toggle.accessibilityLabel = row.title
            toggle.onTintColor = row.setting.activeColor
            toggle.addAction(UIAction { [weak self, weak toggle] _ in
                guard let self, let toggle else { return }
                controls.toggle(row.setting, for: target)
                // A permission request may still be pending.
                toggle.setOn(controls.isOn(row.setting, for: target), animated: true)
            }, for: .valueChanged)
            cell.accessoryView = toggle
            return cell
        }
        changes = controls.changes.sink { [weak self] in self?.refresh() }
        refresh()
    }

    private func refresh() {
        guard let group = controls.targets.first(where: { $0.key == target.key }) else {
            navigationController?.popToRootViewController(animated: false)
            return
        }
        title = group.name
        for (row, cell) in zip(SensorSettingsViewController.rows, cells) {
            let reason = controls.disabledReason(for: row.setting)
            let toggle = cell.accessoryView as? UISwitch
            toggle?.isEnabled = reason == nil
            toggle?.isOn = controls.isOn(row.setting, for: group)
            toggle?.accessibilityHint = reason
            var content = cell.defaultContentConfiguration()
            content.text = row.title
            content.secondaryText = reason
            content.image = UIImage(systemName: row.symbol)
            content.imageProperties.tintColor = row.setting.activeColor
            cell.contentConfiguration = content
        }
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        cells.count
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        cells[indexPath.row]
    }
}
