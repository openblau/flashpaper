// SensorSettingsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import Combine
import CoreLocation
import CoreMotion
import UIKit

final class SensorSettingsViewController: UITableViewController {
    private typealias Setting = GroupCapturePreferences.Setting
    private let preferences: GroupCapturePreferences
    private let rows: [(setting: Setting, title: String, symbol: String)] = [
        (.location, "Map Location", "location.fill"),
        (.motion, "Motion Activity", "figure.walk.motion"),
        (.weather, "Local Weather", "cloud.sun")
    ]
    private var cancellables = Set<AnyCancellable>()

    init(preferences: GroupCapturePreferences = GroupCapturePreferences()) {
        self.preferences = preferences
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Sensors"
        Current.currentLocationAuthorizationSubject.dropFirst()
            .sink { [weak self] _ in self?.tableView.reloadData() }
            .store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)
            .sink { [weak self] _ in self?.tableView.reloadData() }
            .store(in: &cancellables)
    }

    override func numberOfSections(in tableView: UITableView) -> Int { 2 }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        section == 0 ? rows.count : 1
    }

    override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        section == 0 ? "Share with groups" : "Permissions"
    }

    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        if section == 0 {
            return "Choose groups in the camera. Turning a sensor off here pauses sharing with all groups and keeps your choices.\n\n" + L10n.weatherSharingDetail
        }
        return "Map location and local weather both use Location Services. You can share weather without sharing a map pin."
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        var content = cell.defaultContentConfiguration()
        if indexPath.section == 1 {
            content.text = "Open iOS Settings"
            content.image = UIImage(systemName: "gear")
            cell.accessoryType = .disclosureIndicator
        } else {
            let row = rows[indexPath.row]
            content.text = row.title
            content.image = UIImage(systemName: row.symbol)
            content.imageProperties.tintColor = row.setting.activeColor
            let toggle = UISwitch()
            toggle.accessibilityLabel = row.title
            let motion = row.setting == .motion
            let status = Current.locationManager.authorizationStatus
            let authorized = motion ? MotionSensor.permission == .authorized
                : status == .authorizedWhenInUse || status == .authorizedAlways
            toggle.isEnabled = !motion || MotionSensor.available
            toggle.isOn = toggle.isEnabled && authorized && preferences[sharing: row.setting]
            if !toggle.isEnabled {
                content.secondaryText = "Unavailable on this device"
            } else if !authorized {
                content.secondaryText = motion ? "Requires Motion & Fitness access" : "Requires location access"
            }
            toggle.addAction(UIAction { [weak self, weak toggle] _ in
                guard let toggle else { return }
                self?.setSharing(toggle.isOn, for: row.setting)
            }, for: .valueChanged)
            cell.accessoryView = toggle
            cell.selectionStyle = .none
        }
        cell.contentConfiguration = content
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        guard indexPath.section == 1 else { return }
        openSettings()
    }

    private func setSharing(_ enabled: Bool, for setting: Setting) {
        preferences[sharing: setting] = enabled
        guard enabled else { return }
        if setting == .motion {
            switch MotionSensor.permission {
            case .notDetermined:
                Task { [weak self] in
                    _ = await MotionSensor.requestAccess()
                    self?.tableView.reloadData()
                }
            case .denied, .restricted: openSettings()
            default: break
            }
        } else {
            switch Current.locationManager.authorizationStatus {
            case .notDetermined: Current.locationManager.requestWhenInUseAuthorization()
            case .denied, .restricted: openSettings()
            default: break
            }
        }
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
    }
}
