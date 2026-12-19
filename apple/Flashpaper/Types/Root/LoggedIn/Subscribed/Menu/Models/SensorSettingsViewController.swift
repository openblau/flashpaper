// SensorSettingsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import CoreLocation
import CoreMotion
import UIKit

struct SensorSharingPrompt {
    let title: String
    let detail: String
    let action: String

    static let weather = Self(title: L10n.weatherPromptTitle, detail: L10n.weatherSharingDetail, action: L10n.weatherShare)
    static let location = Self(title: L10n.locationPromptTitle, detail: L10n.locationSharingDetail, action: L10n.locationShare)
    static let motion = Self(title: L10n.motionPromptTitle, detail: L10n.motionSharingDetail, action: L10n.motionShare)

    func alert(settingsHint: String? = nil, onDecision: @escaping (Bool) -> Void) -> UIAlertController {
        let message = [detail, settingsHint].compactMap { $0 }.joined(separator: "\n\n")
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in onDecision(false) })
        alert.addAction(UIAlertAction(title: action, style: .default) { _ in onDecision(true) })
        return alert
    }
}

final class SensorSettingsViewController: UITableViewController {
    typealias Setting = GroupCapturePreferences.Setting
    private enum Access { case authorized, notDetermined, denied, unavailable }

    let preferences: GroupCapturePreferences
    private let locationStatus: () -> CLAuthorizationStatus
    private let requestLocation: () -> Void
    static let rows: [(setting: Setting, title: String, symbol: String, prompt: SensorSharingPrompt)] = [
        (.motion, "Motion Activity", "figure.walk.motion", .motion),
        (.weather, "Local Weather", "cloud.sun", .weather),
        (.location, "Map Location", "location.fill", .location),
    ]
    private var pendingAccess: Setting?
    private var cancellables = Set<AnyCancellable>()

    // The camera reads choices for the stable creator account, which survives alias updates.
    static func preferences(for profile: CKRecord?, groups: [CKRecord] = [],
                            defaults: UserDefaults = .standard) -> GroupCapturePreferences
    {
        let preferences = GroupCapturePreferences(defaults: defaults, account: profile?.stableAccountIdentifier)
        if let profile {
            preferences.migrateAccount(profile.stableAccountIdentifier, from: profile.recordID.recordName, groups: groups)
        }
        return preferences
    }

    init(preferences: GroupCapturePreferences = SensorSettingsViewController.preferences(
        for: Current.cloudKitUserSubject.value, groups: Current.cloudKitGroupsSubject.value ?? []
    ),
         locationStatus: @escaping () -> CLAuthorizationStatus = { Current.locationManager.authorizationStatus },
         requestLocation: @escaping () -> Void = { Current.locationManager.requestWhenInUseAuthorization() })
    {
        self.preferences = preferences
        self.locationStatus = locationStatus
        self.requestLocation = requestLocation
        super.init(style: .insetGrouped)
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Sensors"
        Current.currentLocationAuthorizationSubject.dropFirst()
            .sink { [weak self] _ in self?.refreshPermissions() }
            .store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)
            .sink { [weak self] _ in self?.refreshPermissions() }
            .store(in: &cancellables)
    }

    override func numberOfSections(in _: UITableView) -> Int { 2 }

    override func tableView(_: UITableView, numberOfRowsInSection section: Int) -> Int {
        section == 0 ? Self.rows.count : 1
    }

    override func tableView(_: UITableView, titleForHeaderInSection section: Int) -> String? {
        section == 0 ? "Share with groups" : "Permissions"
    }

    override func tableView(_: UITableView, titleForFooterInSection section: Int) -> String? {
        if section == 0 {
            return "Choose groups in the camera. Turning a sensor off here pauses sharing with all groups and keeps your choices.\n\n" + L10n.weatherSharingDetail
        }
        return "Map location and local weather both use Location Services. You can share weather without sharing a map pin."
    }

    override func tableView(_: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = UITableViewCell(style: .subtitle, reuseIdentifier: nil)
        var content = cell.defaultContentConfiguration()
        if indexPath.section == 1 {
            content.text = "Open iOS Settings"
            content.image = UIImage(systemName: "gear")
            cell.accessoryType = .disclosureIndicator
        } else {
            let row = Self.rows[indexPath.row]
            content.text = row.title
            content.image = UIImage(systemName: row.symbol)
            content.imageProperties.tintColor = row.setting.activeColor
            let toggle = UISwitch()
            toggle.accessibilityLabel = row.title
            let motion = row.setting == .motion
            let status = access(for: row.setting)
            toggle.isEnabled = status != .unavailable
            toggle.isOn = status == .authorized && preferences[sharing: row.setting]
            if !toggle.isEnabled {
                content.secondaryText = "Unavailable on this device"
            } else if status != .authorized {
                content.secondaryText = motion ? "Requires Motion & Fitness access" : "Requires location access"
            }
            toggle.addAction(UIAction { [weak self, weak toggle] _ in
                guard let self, let toggle else { return }
                if toggle.isOn {
                    toggle.isOn = false
                    self.confirmSharing(row.setting, prompt: row.prompt)
                } else {
                    self.preferences[sharing: row.setting] = false
                }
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

    private func access(for setting: Setting) -> Access {
        if setting == .motion {
            guard MotionSensor.available else { return .unavailable }
            switch MotionSensor.permission {
            case .authorized: return .authorized
            case .notDetermined: return .notDetermined
            case .denied: return .denied
            default: return .unavailable
            }
        }
        switch locationStatus() {
        case .authorizedAlways, .authorizedWhenInUse: return .authorized
        case .notDetermined: return .notDetermined
        case .denied: return .denied
        default: return .unavailable
        }
    }

    private func confirmSharing(_ setting: Setting, prompt: SensorSharingPrompt) {
        guard presentedViewController == nil else { return }
        // Returning from Settings with “Ask Next Time” can leave access undecided.
        // A new tap supersedes that request, even for a different sensor.
        pendingAccess = nil
        let status = access(for: setting)
        // The first system prompt covers map or motion. Weather always needs
        // separate consent because it can share an area with map sharing off.
        if status == .notDetermined && setting != .weather {
            requestAccess(for: setting)
            return
        }
        let hint = setting == .motion ? L10n.sensorMotionSettings : L10n.sensorLocationSettings
        let alert = prompt.alert(settingsHint: status == .denied ? hint : nil) { [weak self] approved in
            if approved { self?.requestAccess(for: setting) }
        }
        present(alert, animated: true)
    }

    func requestAccess(for setting: Setting) {
        switch access(for: setting) {
        case .authorized:
            preferences[sharing: setting] = true
            tableView.reloadData()
        case .notDetermined:
            pendingAccess = setting
            if setting == .motion {
                Task { [weak self] in
                    _ = await MotionSensor.requestAccess()
                    self?.refreshPermissions()
                }
            } else {
                requestLocation()
            }
        case .denied:
            pendingAccess = setting
            openSettings()
        case .unavailable:
            tableView.reloadData()
        }
    }

    func refreshPermissions() {
        preferences.reconcileLocationAuthorization(locationStatus())
        if let setting = pendingAccess {
            let status = access(for: setting)
            if status != .notDetermined {
                pendingAccess = nil
                if status == .authorized { preferences[sharing: setting] = true }
            }
        }
        tableView.reloadData()
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
    }
}
