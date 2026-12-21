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
    private(set) var targets: [Target] = []
    let changes = PassthroughSubject<Void, Never>()
    private var cancellables = Set<AnyCancellable>()
    private var active = false
    private var pendingLocation: Target?
    private let locationStatus: () -> CLAuthorizationStatus

    let sensorsButton: UIButton = {
        let button = UIButton(type: .custom)
        button.accessibilityLabel = "Sensors"
        button.accessibilityHint = "Choose which sensors to share with each group"
        button.setImage(UIImage(systemName: "dot.radiowaves.left.and.right"), for: .normal)
        button.floatButton()
        return button
    }()

    init(preferences: GroupCapturePreferences = GroupCapturePreferences(),
         locationStatus: @escaping () -> CLAuthorizationStatus = { Current.locationManager.authorizationStatus })
    {
        self.preferences = preferences
        self.locationStatus = locationStatus
        Current.cameraGroupsByPage
            .sink { [weak self] groups, account in
                self?.configure(groups: groups ?? [], account: account)
            }.store(in: &cancellables)
        Current.currentLocationAuthorizationSubject
            .sink { [weak self] status in
                guard let self else { return }
                self.preferences.reconcileLocationAuthorization(status)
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
                self?.refreshCaptureLocation()
            }.store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)
            .sink { [weak self] _ in
                guard let self else { return }
                self.preferences.reconcileLocationAuthorization(self.locationStatus())
                self.refresh()
                self.refreshCaptureLocation()
            }
            .store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
            .sink { [weak self] _ in self?.motion.monitor(false) }
            .store(in: &cancellables)
    }

    func configure(groups: [CKRecord], account: String?) {
        if let account, let profile = Current.cloudKitUserSubject.value,
           profile.stableAccountIdentifier == account {
            preferences.migrateAccount(account, from: profile.recordID.recordName, groups: groups)
        }
        preferences.account = account
        preferences.migrateLegacySharing()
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
        preferences.reconcileLocationAuthorization(locationStatus())
        refresh()
        refreshCaptureLocation()
    }

    func setActive(_ active: Bool) {
        self.active = active
        refresh()
        refreshCaptureLocation()
    }

    private func refreshCaptureLocation() {
        let needsLocation = (allowed(.weather) && targets.contains(where: { preferences[.weather, $0.key] }))
            || (allowed(.location) && targets.contains(where: { preferences[.location, $0.key] }))
        guard active, needsLocation else { return }
        if Current.currentLocationSnapshotSubject.value?.fresh() != nil { return }
        Current.locationManager.requestLocation()
    }

    private var hasLocationAccess: Bool {
        switch locationStatus() {
        case .authorizedAlways, .authorizedWhenInUse: true
        default: false
        }
    }

    func snapshot(for group: CKRecord?) -> CaptureSensors {
        guard let group, let target = targets.first(where: { $0.id == group.recordID }) else {
            return CaptureSensors()
        }
        if preferences[.weather, target.key] || preferences[.location, target.key] {
            refreshCaptureLocation()
        }
        let current = Current.currentLocationSnapshotSubject.value
        return preferences.snapshot(for: target.key,
                                    location: hasLocationAccess ? current?.location : nil,
                                    address: current?.address,
                                    activity: motion.current)
    }

    func isOn(_ setting: Setting, for target: Target) -> Bool {
        allowed(setting) && preferences[setting, target.key]
    }

    func disabledReason(for setting: Setting) -> String? {
        if setting == .motion, !MotionSensor.available { return "Unavailable on this device" }
        guard preferences[sharing: setting] else { return "Turn on in Menu → Sensors" }
        if setting == .weather, !hasLocationAccess { return "Requires location access in Menu → Sensors" }
        return nil
    }

    func toggle(_ setting: Setting, for target: Target) {
        guard targets.contains(where: { $0.key == target.key }), disabledReason(for: setting) == nil else { return }
        Haptics.play(.selection)
        if isOn(setting, for: target) {
            preferences[setting, target.key] = false
            refresh()
            return
        }

        switch setting {
        case .weather:
            enable(.weather, for: target)
            refreshCaptureLocation()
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
        }
        enable(setting, for: target)
    }

    private func enable(_ setting: Setting, for target: Target) {
        guard allowed(setting), targets.contains(where: { $0.key == target.key }) else { return }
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
        }
    }

    private func refresh() {
        motion.monitor(active && UIApplication.shared.applicationState == .active && allowed(.motion) &&
            targets.contains { preferences[.motion, $0.key] })
        changes.send()
    }
}
