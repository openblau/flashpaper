// GroupSensorControls.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import CoreLocation
import CoreMotion
import UIKit

extension GroupCapturePreferences.Setting {
    var activeColor: UIColor {
        switch self {
        case .motion: .systemYellow
        case .weather: .systemGreen
        case .location: .systemMint
        case .lock: .systemPurple
        }
    }
}

/// A contact tile is itself the shutter. Choose recipients for each setting
/// before the tap, without making a group selection cause a send.
final class GroupSensorControls {
    typealias Setting = GroupCapturePreferences.Setting

    struct Target {
        let id: CKRecord.ID
        let key: String
        let name: String
    }

    private var preferences: GroupCapturePreferences
    private let motion = MotionSensor()
    private var targets: [Target] = []
    private var cancellables = Set<AnyCancellable>()
    private var active = false
    private var pendingLocation: Target?
    private let locationStatus: () -> CLAuthorizationStatus
    var onTargetsChanged: ((Set<String>) -> Void)?
    var onUnlock: ((String) -> Void)?

    let location = button("Include location", off: "location.slash.fill", on: "location.fill")
    let activity = button("Include motion activity", off: "figure.walk", on: "figure.walk.motion")
    let weather = button("Include local weather", off: "cloud.sun")
    let lock = button("Keep edits between sends", off: "lock.slash.fill", on: "lock.fill")

    private var controls: [(setting: Setting, button: UIButton)] {
        [(.lock, lock), (.motion, activity), (.location, location), (.weather, weather)]
    }

    private static func button(_ label: String, off: String, on: String? = nil) -> UIButton {
        let button = UIButton(type: .custom)
        button.accessibilityLabel = label
        button.setImage(UIImage(systemName: off), for: .normal)
        if let on { button.setImage(UIImage(systemName: on), for: .selected) }
        button.floatButton()
        return button
    }

    init(preferences: GroupCapturePreferences = GroupCapturePreferences(),
         locationStatus: @escaping () -> CLAuthorizationStatus = { Current.locationManager.authorizationStatus }) {
        self.preferences = preferences
        self.locationStatus = locationStatus
        for (setting, button) in controls {
            button.addAction(UIAction { [weak self] _ in
                guard let self, targets.count <= 1 else { return }
                toggle(setting, target: targets.first)
            }, for: .touchUpInside)
        }
        Current.cameraGroupsByPage
            .sink { [weak self] groups, account in
                self?.configure(groups: groups ?? [], account: account)
            }.store(in: &cancellables)
        Current.currentLocationAuthorizationSubject
            .sink { [weak self] status in
                guard let self else { return }
                if status != .notDetermined, let pendingLocation {
                    self.pendingLocation = nil
                    if allowed(.location) { enable(.location, for: pendingLocation) }
                }
                refresh()
            }
            .store(in: &cancellables)
        NotificationCenter.default.publisher(for: GroupCapturePreferences.sharingDidChange, object: preferences.defaults)
            .sink { [weak self] _ in
                self?.refresh()
                self?.refreshWeatherLocation()
            }.store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)
            .sink { [weak self] _ in
                self?.refresh()
                self?.refreshWeatherLocation()
            }
            .store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
            .sink { [weak self] _ in self?.motion.monitor(false) }
            .store(in: &cancellables)
    }

    func configure(groups: [CKRecord], account: String?) {
        preferences.account = account
        targets = groups.compactMap { group in
            guard let account else { return nil }
            return Target(id: group.recordID,
                          key: GroupCapturePreferences.key(account: account, group: group.recordID),
                          name: group[GroupKey.name] as? String ?? "Group")
        }
        // Before app-wide consent, each enabled weather group had its own confirmation.
        if !preferences.hasWeatherDecision, targets.contains(where: { preferences[.weather, $0.key] }) {
            preferences[sharing: .weather] = true
        }
        onTargetsChanged?(Set(targets.map(\.key)))
        refresh()
        refreshWeatherLocation()
    }

    func setActive(_ active: Bool) {
        self.active = active
        refresh()
        refreshWeatherLocation()
    }

    private func refreshWeatherLocation() {
        guard active, allowed(.weather), targets.contains(where: { preferences[.weather, $0.key] }) else { return }
        if let fix = Current.currentLocationSubject.value, abs(fix.timestamp.timeIntervalSinceNow) < 300 { return }
        Current.locationManager.requestLocation()
    }

    private var hasLocationAccess: Bool {
        switch locationStatus() {
        case .authorizedAlways, .authorizedWhenInUse: true
        default: false
        }
    }

    func snapshot(for group: CKRecord?) -> (key: String?, sensors: CaptureSensors) {
        guard let group, let target = targets.first(where: { $0.id == group.recordID }) else {
            return (nil, CaptureSensors())
        }
        if preferences[.weather, target.key] { refreshWeatherLocation() }
        let sensors = preferences.snapshot(for: target.key,
                                           location: hasLocationAccess ? Current.currentLocationSubject.value : nil,
                                           address: Current.currentAddressSubject.value,
                                           activity: motion.current)
        return (target.key, sensors)
    }

    private func toggle(_ setting: Setting, target: Target?) {
        guard preferences[sharing: setting] else { return }
        Haptics.play(.selection)
        if let target, allowed(setting), preferences[setting, target.key] {
            preferences[setting, target.key] = false
            if setting == .lock { onUnlock?(target.key) }
            refresh()
            return
        }

        switch setting {
        case .weather:
            guard allowed(.weather), let target else { return }
            enable(.weather, for: target)
            refreshWeatherLocation()
            return
        case .location:
            switch locationStatus() {
            case .notDetermined:
                pendingLocation = target
                Current.locationManager.requestWhenInUseAuthorization()
                return
            case .denied, .restricted:
                openSettings()
                return
            case .authorizedAlways, .authorizedWhenInUse:
                Current.locationManager.requestLocation()
            @unknown default: return
            }
        case .motion:
            switch MotionSensor.permission {
            case .notDetermined:
                Task { [weak self] in
                    if await MotionSensor.requestAccess() { self?.enable(.motion, for: target) }
                }
                return
            case .denied, .restricted:
                openSettings()
                return
            default: break
            }
        case .lock: break
        }
        enable(setting, for: target)
    }

    private func enable(_ setting: Setting, for target: Target?) {
        guard let target, targets.contains(where: { $0.key == target.key }) else { return }
        preferences[setting, target.key] = true
        refresh()
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
    }

    private func allowed(_ setting: Setting) -> Bool {
        guard preferences[sharing: setting] else { return false }
        return switch setting {
        case .location, .weather: hasLocationAccess
        case .motion: MotionSensor.available && MotionSensor.permission == .authorized
        case .lock: true
        }
    }

    private func refresh() {
        motion.monitor(active && UIApplication.shared.applicationState == .active && allowed(.motion) &&
                       targets.contains { preferences[.motion, $0.key] })
        activity.isEnabled = MotionSensor.available && preferences[sharing: .motion]
        location.isEnabled = preferences[sharing: .location]
        lock.isEnabled = !targets.isEmpty
        weather.isEnabled = !targets.isEmpty && allowed(.weather)
        for (setting, button) in controls {
            let allowed = allowed(setting)
            let enabled = targets.filter { allowed && preferences[setting, $0.key] }
            CameraOverlayView.setActive(!enabled.isEmpty, on: button, color: setting.activeColor)
            button.accessibilityValue = enabled.isEmpty ? "Off" : enabled.map(\.name).joined(separator: ", ")
            button.accessibilityHint = button.isEnabled || targets.isEmpty
                ? (targets.count > 1 ? "Choose groups" : targets.first?.name)
                : "Review access in Menu, Sensors"
            button.showsMenuAsPrimaryAction = targets.count > 1
            button.menu = targets.count > 1 ? UIMenu(title: setting.menuTitle, children: targets.map { target in
                UIAction(title: target.name, state: allowed && preferences[setting, target.key] ? .on : .off) { [weak self] _ in
                    self?.toggle(setting, target: target)
                }
            }) : nil
        }
    }
}
