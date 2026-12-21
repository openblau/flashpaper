// CaptureSensorTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CloudKit
import CoreLocation
import CoreMotion
import Testing
import UIKit
import WeatherKit
@testable import Flashpaper

@MainActor
@Suite("Group camera controls", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct CaptureSensorTests {
    #if DEBUG && FLASHPAPER_WEATHER_TESTS
        @Test("The signed app can fetch the weather for an earlier capture hour")
        func liveWeather() async throws {
            let point = CLLocation(latitude: 37.7749, longitude: -122.4194)
            let area = try #require(WeatherArea(location: point))
            let result = try await FlashWeather.load(area: area, at: Date().addingTimeInterval(-3900))
            let weather = try #require(result)
            #expect(!weather.condition.isEmpty && weather.temperature.value.isFinite)
            let source = try await WeatherService.shared.attribution
            #expect(source.legalPageURL.scheme == "https")
        }
    #endif

    @Test func weatherDisclosureAppearsDuringOnboarding() throws {
        let root = RootViewController()
        let page = root.onboardingWeather
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = page
        window.isHidden = false
        defer { window.isHidden = true }
        UIView.performWithoutAnimation { page.valueButton.sendActions(for: .touchUpInside) }
        let alert = try #require(page.presentedViewController as? UIAlertController)
        #expect(alert.title == L10n.weatherPromptTitle)
        #expect(alert.message?.contains("11 km") == true)
        #expect(alert.actions.map(\.title) == [L10n.titleCancel, L10n.weatherShare])
        alert.dismiss(animated: false)
    }

    @Test(arguments: [(1, CLAuthorizationStatus.authorizedWhenInUse), (2, .authorizedAlways),
                      (1, .denied)])
    func sharingSwitchesMatchCameraOrderAndAskForConsent(row: Int, status: CLAuthorizationStatus) throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        prefs[sharing: .weather] = false
        prefs[sharing: .location] = false
        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { status },
                                                    requestLocation: { Issue.record("Unexpected system prompt") })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = settings
        window.isHidden = false
        defer { window.isHidden = true }
        let switches = try (0 ..< 3).map { index in
            let cell = settings.tableView(settings.tableView, cellForRowAt: IndexPath(row: index, section: 0))
            return try #require(cell.accessoryView as? UISwitch)
        }
        #expect(switches.map(\.accessibilityLabel) == ["Motion Activity", "Local Weather", "Map Location"])
        let toggle = switches[row]
        toggle.isOn = true
        UIView.performWithoutAnimation { toggle.sendActions(for: .valueChanged) }
        let alert = try #require(settings.presentedViewController as? UIAlertController)
        let prompt = row == 1 ? SensorSharingPrompt.weather : .location
        #expect(alert.title == prompt.title)
        #expect(alert.message == prompt.detail + (status == .denied ? "\n\n" + L10n.sensorLocationSettings : ""))
        #expect(alert.actions.map(\.title) == [L10n.titleCancel, prompt.action])
        #expect(!toggle.isOn && !prefs[sharing: .weather] && !prefs[sharing: .location])
        alert.dismiss(animated: false)
        if status == .authorizedWhenInUse || status == .authorizedAlways {
            settings.requestAccess(for: row == 1 ? .weather : .location)
            #expect(prefs[sharing: .weather] == (row == 1))
            #expect(prefs[sharing: .location] == (row == 2))
        }
    }

    @Test func weatherRequiresConsentAndLocationPermission() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        prefs[sharing: .weather] = false
        var status = CLAuthorizationStatus.notDetermined
        var requests = 0
        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { status },
                                                    requestLocation: { requests += 1 })
        settings.loadViewIfNeeded()
        settings.requestAccess(for: .weather)
        #expect(requests == 1 && !prefs[sharing: .weather])
        status = .denied
        settings.refreshPermissions()
        #expect(!prefs[sharing: .weather])
        status = .authorizedAlways
        settings.refreshPermissions()
        #expect(!prefs[sharing: .weather])
        status = .notDetermined
        settings.requestAccess(for: .weather)
        status = .authorizedWhenInUse
        settings.refreshPermissions()
        #expect(requests == 2 && prefs[sharing: .weather])
    }

    @Test("Revoking location permission pauses sharing until the person opts in again")
    func revokedLocationDoesNotResumeSharing() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        prefs[sharing: .location] = true
        prefs[sharing: .weather] = true
        prefs.reconcileLocationAuthorization(.denied)
        #expect(!prefs[sharing: .location] && !prefs[sharing: .weather])
        prefs.reconcileLocationAuthorization(.authorizedWhenInUse)
        #expect(!prefs[sharing: .location] && !prefs[sharing: .weather])

        prefs[sharing: .location] = true
        prefs[sharing: .weather] = true
        var status = CLAuthorizationStatus.authorizedAlways
        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { status })
        status = .restricted
        settings.refreshPermissions()
        #expect(!prefs[sharing: .location] && !prefs[sharing: .weather])
        status = .authorizedAlways
        settings.refreshPermissions()
        #expect(!prefs[sharing: .location] && !prefs[sharing: .weather])
    }

    @Test("Alias replacement preserves onboarding and per-group sensor choices")
    func migrateSensorAccountIdentity() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "stable-account")
        let group = CKRecord(recordType: .group)
        let legacyGroup = GroupCapturePreferences.key(account: "legacy-alias", group: group.recordID)
        let currentGroup = GroupCapturePreferences.key(account: "stable-account", group: group.recordID)
        prefs[.location, legacyGroup] = true
        prefs[.weather, legacyGroup] = false
        defaults.set(true, forKey: "camera.onboarding.legacy-alias.\(GroupCapturePreferences.Setting.motion.rawValue)")
        prefs.migrateAccount("stable-account", from: "legacy-alias", groups: [group])
        #expect(prefs[.location, currentGroup])
        #expect(!prefs[.weather, currentGroup])
        #expect(prefs.onboardingDecision(for: .motion) == true)
        #expect(defaults.object(forKey: legacyGroup) == nil)
        #expect(defaults.object(forKey: "camera.onboarding.legacy-alias.\(GroupCapturePreferences.Setting.motion.rawValue)") == nil)
    }

    @Test("Sensor settings and the camera read the stable account's choices across alias updates")
    func sensorSettingsUseStableAccount() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let creator = CKRecord.ID(recordName: "_stable-\(UUID().uuidString)")
        let profile = CKRecord(recordType: .userAlias, recordID: .init(recordName: "flashpaper-user-\(UUID().uuidString)"))
        profile[UserAliasKey.creator] = CKRecord.Reference(recordID: creator, action: .none)
        let aliasWeather = "camera.sharing.\(profile.recordID.recordName).\(GroupCapturePreferences.Setting.weather.rawValue)"
        defaults.set(false, forKey: aliasWeather)
        let camera = GroupCapturePreferences(defaults: defaults, account: profile.stableAccountIdentifier)
        camera[sharing: .weather] = true

        let prefs = SensorSettingsViewController.preferences(for: profile, defaults: defaults)
        #expect(prefs.account == creator.recordName)
        // A pause saved under the alias name keeps the sensor off for the camera.
        #expect(!camera[sharing: .weather])
        #expect(defaults.object(forKey: aliasWeather) == nil)

        camera[sharing: .location] = true
        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { .authorizedWhenInUse },
                                                    requestLocation: { Issue.record("Unexpected system prompt") })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = settings
        window.isHidden = false
        defer { window.isHidden = true }
        let cell = settings.tableView(settings.tableView, cellForRowAt: IndexPath(row: 2, section: 0))
        let location = try #require(cell.accessoryView as? UISwitch)
        #expect(location.accessibilityLabel == "Map Location" && location.isOn)
        location.isOn = false
        UIView.performWithoutAnimation { location.sendActions(for: .valueChanged) }
        #expect(!camera[sharing: .location])

        // Opting in again after a revoke reaches the camera.
        settings.requestAccess(for: .location)
        #expect(camera[sharing: .location])

        let previousProfile = Current.cloudKitUserSubject.value
        defer { Current.cloudKitUserSubject.send(previousProfile) }
        Current.cloudKitUserSubject.send(profile)
        #expect(SensorSettingsViewController().preferences.account == creator.recordName)
    }

    @Test func onboardingDefaultsApplyToExistingAndNewGroupsAndRespectOptOuts() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "A")
        let existing = GroupCapturePreferences.key(account: "A", group: CKRecord.ID(recordName: "Friends"))
        let sensors: [GroupCapturePreferences.Setting] = [.location, .motion, .weather]
        for sensor in sensors {
            prefs.recordOnboardingDecision(for: sensor, approved: true)
        }
        let joined = GroupCapturePreferences.key(account: "A", group: CKRecord.ID(recordName: "Family"))
        for sensor in sensors {
            #expect(prefs[sensor, existing] && prefs[sensor, joined])
            prefs[sensor, joined] = false
        }
        let reloaded = try #require(UserDefaults(suiteName: suite))
        let restored = GroupCapturePreferences(defaults: reloaded, account: "A")
        let point = CLLocation(latitude: 37.8, longitude: -122.45)
        func capture(_ key: String) -> CaptureSensors {
            restored.snapshot(for: key, location: point, address: "San Francisco", activity: .walking)
        }
        for sensor in sensors {
            restored[sharing: sensor] = false
        }
        let paused = capture(existing)
        #expect(paused.location == nil && paused.weatherArea == nil && paused.activity == nil)
        for sensor in sensors {
            restored[sharing: sensor] = true
        }
        let shared = capture(existing)
        #expect(shared.location == point && shared.address == "San Francisco")
        #expect(shared.weatherArea != nil && shared.activity == .walking)
        let privateGroup = capture(joined)
        #expect(privateGroup.location == nil && privateGroup.address == nil)
        #expect(privateGroup.weatherArea == nil && privateGroup.activity == nil)
        restored[.motion, joined] = true
        let motionOnly = capture(joined)
        #expect(motionOnly.activity == .walking && motionOnly.weatherArea == nil && motionOnly.location == nil)
    }

    @Test func weatherOnboardingDoesNotGrantMapSharingOrCarryOverToAnotherAccount() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "A")
        prefs.recordOnboardingDecision(for: .location, approved: false)
        prefs.recordOnboardingDecision(for: .motion, approved: false)
        prefs.recordOnboardingDecision(for: .weather, approved: true)
        let a = CKRecord(recordType: "Group"), b = CKRecord(recordType: "Group")
        let key = GroupCapturePreferences.key(account: "A", group: a.recordID)
        let snapshot = prefs.snapshot(for: key, location: CLLocation(latitude: 37.8, longitude: -122.45),
                                      address: "San Francisco", activity: .cycling)
        #expect(snapshot.weatherArea != nil && snapshot.activity == nil)
        #expect(snapshot.location == nil && snapshot.address == nil)

        let controls = GroupSensorControls(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        controls.configure(groups: [a], account: "A")
        let target = try #require(controls.targets.first)
        #expect(controls.isOn(.weather, for: target) && !controls.isOn(.location, for: target))
        controls.toggle(.weather, for: target)
        // Rebuild the camera with freshly fetched groups in a different order.
        let reloaded = try #require(UserDefaults(suiteName: suite))
        let reopened = GroupSensorControls(preferences: GroupCapturePreferences(defaults: reloaded),
                                           locationStatus: { .authorizedWhenInUse })
        let fetchedA = CKRecord(recordType: "Group", recordID: a.recordID)
        reopened.configure(groups: [b, fetchedA], account: "A")
        #expect(reopened.targets.map { reopened.isOn(.weather, for: $0) } == [true, false])
        reopened.configure(groups: [fetchedA], account: "A")
        let fetched = try #require(reopened.targets.first)
        #expect(!reopened.isOn(.weather, for: fetched))
        reopened.toggle(.weather, for: fetched)
        #expect(prefs[.weather, key])
        controls.configure(groups: [b], account: "B")
        let otherAccount = try #require(controls.targets.first)
        #expect(!controls.isOn(.weather, for: otherAccount))
        controls.configure(groups: [b], account: "A")
        let originalAccount = try #require(controls.targets.first)
        #expect(controls.isOn(.weather, for: originalAccount))
    }

    @Test func cameraSensorsButtonPresentsGroupListEvenWithOneGroup() throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = CameraViewController()
        window.rootViewController = camera
        window.isHidden = false
        defer { window.isHidden = true }
        let controls = camera.previewView.sensorControls
        let group = CKRecord(recordType: "Group")
        controls.configure(groups: [group], account: UUID().uuidString)
        UIView.performWithoutAnimation { controls.sensorsButton.sendActions(for: .touchUpInside) }
        let sheet = try #require(camera.presentedViewController as? UINavigationController)
        let list = try #require(sheet.topViewController as? GroupSensorsViewController)
        #expect(sheet.modalPresentationStyle == .pageSheet)
        #expect(list.tableView.numberOfRows(inSection: 0) == 1)
        sheet.dismiss(animated: false)
    }

    @Test func sensorSheetShowsGroupsAndUpdatesOnlyTheSelectedGroup() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        let a = CKRecord(recordType: "Group"), b = CKRecord(recordType: "Group")
        a[GroupKey.name] = "Runners"
        b[GroupKey.name] = "Book Club"
        let first = GroupCapturePreferences.key(account: "test", group: a.recordID)
        let second = GroupCapturePreferences.key(account: "test", group: b.recordID)
        let controls = GroupSensorControls(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        let list = GroupSensorsViewController(controls: controls)
        let nav = UINavigationController(rootViewController: list)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = nav
        window.isHidden = false
        defer { window.isHidden = true }
        list.loadViewIfNeeded()
        #expect(list.contentUnavailableConfiguration != nil)
        controls.configure(groups: [a], account: "test")
        #expect(list.contentUnavailableConfiguration == nil)
        #expect(list.tableView.numberOfRows(inSection: 0) == 1)

        func group(_ index: Int) -> UITableViewCell {
            list.tableView(list.tableView, cellForRowAt: IndexPath(row: index, section: 0))
        }
        func switches(_ index: Int) throws -> [UISwitch] {
            UIView.performWithoutAnimation {
                list.tableView(list.tableView, didSelectRowAt: IndexPath(row: index, section: 0))
            }
            let detail = try #require(nav.topViewController as? UITableViewController)
            detail.loadViewIfNeeded()
            #expect(detail.title == group(index).accessibilityLabel)
            #expect(detail.tableView.numberOfRows(inSection: 0) == 3)
            return try (0 ..< 3).map { row in
                let cell = detail.tableView(detail.tableView, cellForRowAt: IndexPath(row: row, section: 0))
                return try #require(cell.accessoryView as? UISwitch)
            }
        }
        #expect(group(0).accessibilityValue == "All off")
        let rows = try switches(0)
        #expect(rows.map(\.accessibilityLabel) == ["Motion Activity", "Local Weather", "Map Location"])
        let weather = rows[1]
        #expect(!weather.isEnabled && !prefs.hasWeatherDecision)
        prefs[sharing: .weather] = true
        #expect(weather.isEnabled && !weather.isOn)
        #expect(weather.onTintColor == .systemGreen)
        for expected in [true, false, true] {
            weather.isOn = expected
            weather.sendActions(for: .valueChanged)
            #expect(weather.isOn == expected)
            #expect(prefs[.weather, first] == expected)
            #expect(!prefs[.weather, second] && !prefs[.location, first])
        }
        nav.popViewController(animated: false)
        controls.configure(groups: [a, b], account: "test")
        #expect(group(0).accessibilityValue == "Local Weather")
        #expect(group(1).accessibilityValue == "All off")
        let icons = try #require(group(0).contentView.subviews.compactMap { $0 as? UIStackView }.first)
            .arrangedSubviews.compactMap { $0 as? UIImageView }
        #expect(icons.map(\.tintColor) == [.tertiaryLabel, .systemGreen, .tertiaryLabel])
        let secondWeather = try switches(1)[1]
        #expect(!secondWeather.isOn)
        secondWeather.isOn = true
        secondWeather.sendActions(for: .valueChanged)
        #expect(prefs[.weather, first] && prefs[.weather, second])

        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        settings.loadViewIfNeeded()
        let cell = settings.tableView(settings.tableView, cellForRowAt: IndexPath(row: 1, section: 0))
        let toggle = try #require(cell.accessoryView as? UISwitch)
        toggle.isOn = false
        toggle.sendActions(for: .valueChanged)
        #expect(!secondWeather.isEnabled && !secondWeather.isOn)
        #expect(group(0).accessibilityValue == "All off")
        prefs[sharing: .weather] = true
        #expect(secondWeather.isOn && prefs[.weather, first])
        controls.configure(groups: [a], account: "test")
        #expect(nav.topViewController === list)
        secondWeather.sendActions(for: .valueChanged)
        #expect(prefs[.weather, first] && prefs[.weather, second])
        let revoked = GroupSensorControls(preferences: prefs, locationStatus: { .denied })
        revoked.configure(groups: [a], account: "test")
        #expect(revoked.disabledReason(for: .weather) != nil)
        #expect(revoked.snapshot(for: a).weatherArea == nil)
    }

    @Test("Unscoped sensor preferences do not write legacy keys and configure reconciles revoked location")
    func unscopedPreferencesAndDeferredLocationReconciliation() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        // Account A previously enabled location and weather sharing.
        let scopedA = GroupCapturePreferences(defaults: defaults, account: "_A")
        scopedA[sharing: .location] = true
        scopedA[sharing: .weather] = true

        // Cold launch with unscoped preferences (account == nil) and revoked location must not pollute legacy keys.
        let unscoped = GroupCapturePreferences(defaults: defaults, account: nil)
        #expect(!unscoped[sharing: .location])
        #expect(!unscoped[sharing: .weather])
        unscoped[sharing: .location] = true
        unscoped.reconcileLocationAuthorization(.denied)
        #expect(defaults.object(forKey: "camera.sharing.1") == nil)
        #expect(defaults.object(forKey: "camera.sharing.8") == nil)

        // When GroupSensorControls binds Account A with locationStatus == .denied, Account A's sharing flags are cleared.
        var currentStatus = CLAuthorizationStatus.denied
        let controls = GroupSensorControls(
            preferences: GroupCapturePreferences(defaults: defaults, account: nil),
            locationStatus: { currentStatus }
        )
        let group = CKRecord(recordType: "Group")
        controls.configure(groups: [group], account: "_A")
        #expect(!scopedA[sharing: .location])
        #expect(!scopedA[sharing: .weather])

        // Re-enabling Location Services later does NOT silently resume location/weather sharing.
        currentStatus = .authorizedWhenInUse
        controls.configure(groups: [group], account: "_A")
        #expect(!scopedA[sharing: .location])
        #expect(!scopedA[sharing: .weather])
    }

    @Test func previousWeatherApprovalAndGlobalSensorSwitches() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        let group = CKRecord(recordType: "Group")
        let key = GroupCapturePreferences.key(account: "test", group: group.recordID)
        for setting in GroupCapturePreferences.Setting.allCases {
            prefs[setting, key] = true
        }
        let controls = GroupSensorControls(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        controls.configure(groups: [group], account: "test")
        let target = try #require(controls.targets.first)
        #expect(controls.isOn(.location, for: target))
        let restored = GroupCapturePreferences(defaults: defaults, account: "test")
        #expect(restored.hasWeatherDecision && restored[sharing: .weather])
        let point = CLLocation(latitude: 37.8, longitude: -122.45)
        func snapshot() -> CaptureSensors {
            restored.snapshot(for: key, location: point, address: "San Francisco", activity: .running)
        }
        prefs[sharing: .location] = false
        #expect(!controls.isOn(.location, for: target))
        prefs[sharing: .motion] = false
        let weatherOnly = snapshot()
        #expect(weatherOnly.location == nil && weatherOnly.address == nil && weatherOnly.activity == nil)
        #expect(weatherOnly.weatherArea != nil)
        prefs[sharing: .weather] = false
        controls.configure(groups: [group], account: "test")
        #expect(snapshot().weatherArea == nil && restored.hasWeatherDecision)
        prefs[sharing: .location] = true
        prefs[sharing: .motion] = true
        #expect(snapshot().location == point && snapshot().activity == .running)
        #expect(snapshot().weatherArea == nil)
    }

    @Test func locationSnapshotsRejectLateAddressesAndStaleCaptures() throws {
        let now = Date()
        let first = CLLocation(coordinate: .init(latitude: 37.7, longitude: -122.4), altitude: 0,
                               horizontalAccuracy: 10, verticalAccuracy: 10, timestamp: now.addingTimeInterval(-2))
        let second = CLLocation(coordinate: .init(latitude: 40.7, longitude: -74), altitude: 0,
                                horizontalAccuracy: 10, verticalAccuracy: 10, timestamp: now.addingTimeInterval(-1))
        var tracker = LocationSnapshotTracker()
        let firstUpdate = tracker.update(first)
        #expect(firstUpdate.address == nil)
        let secondUpdate = tracker.update(second)
        #expect(secondUpdate.address == nil)
        let obsolete = tracker.complete(first, address: "Old City")
        #expect(obsolete == nil)
        let completed = tracker.complete(second, address: "New City")
        let current = try #require(completed)
        #expect(current.matches(second) && current.address == "New City")

        let suite = "Flashpaper.LocationTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        prefs[sharing: .location] = true
        prefs[sharing: .weather] = true
        prefs[.location, "friends"] = true
        prefs[.weather, "friends"] = true
        let fresh = prefs.snapshot(for: "friends", location: current.location, address: current.address,
                                   activity: nil, now: now)
        #expect(fresh.location == second && fresh.address == "New City" && fresh.weatherArea != nil)
        let stale = prefs.snapshot(for: "friends", location: first,
                                   address: "Old City", activity: nil,
                                   now: now.addingTimeInterval(LocationSnapshot.maximumAge + 10))
        #expect(stale.location == nil && stale.address == nil && stale.weatherArea == nil)
    }

    @Test func globalSensorConsentIsScopedAndMigratesOnlyToTheFirstActiveProfile() throws {
        let suite = "Flashpaper.ProfileSensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: "camera.sharing.8")
        defaults.set(false, forKey: "camera.sharing.1")
        let first = GroupCapturePreferences(defaults: defaults, account: "A")
        #expect(first[sharing: .weather] && !first[sharing: .location])
        first[sharing: .weather] = false
        first[sharing: .motion] = false
        let second = GroupCapturePreferences(defaults: defaults, account: "B")
        #expect(!second.hasWeatherDecision && !second[sharing: .weather])
        #expect(second[sharing: .location] && second[sharing: .motion])
        second[sharing: .weather] = true
        #expect(!first[sharing: .weather] && !first[sharing: .motion])
        #expect(second[sharing: .weather] && second[sharing: .location])
        let restored = GroupCapturePreferences(defaults: defaults, account: "A")
        #expect(restored.hasWeatherDecision && !restored[sharing: .weather])
        #expect(!restored[sharing: .location] && !restored[sharing: .motion])
    }

    @Test func menuSensorSettingsShareTheCameraAccountScope() throws {
        let suite = "Flashpaper.ProfileSensorScopeTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let profile = CKRecord(recordType: .userAlias, recordID: .init(recordName: "flashpaper-user-X"))
        profile[UserAliasKey.creator] = CKRecord.Reference(recordID: .init(recordName: "X"), action: .none)
        #expect(profile.stableAccountIdentifier != profile.recordID.recordName)
        // A consent stored under the alias record name before the stable account migrates.
        defaults.set(false, forKey: "camera.sharing.flashpaper-user-X.\(GroupCapturePreferences.Setting.motion.rawValue)")

        let menu = GroupCapturePreferences.forProfile(profile, defaults: defaults)
        #expect(menu.account == "X")
        #expect(!menu[sharing: .motion])
        #expect(defaults.object(forKey: "camera.sharing.flashpaper-user-X.2") == nil)

        // Menu -> Sensors turns map sharing off; the camera builds its
        // preferences from the same profile's stable account and must see it.
        let controller = SensorSettingsViewController(preferences: menu, locationStatus: { .authorizedWhenInUse },
                                                      requestLocation: {})
        controller.loadViewIfNeeded()
        let row = try #require(SensorSettingsViewController.rows.firstIndex { $0.setting == .location })
        let cell = controller.tableView(controller.tableView, cellForRowAt: IndexPath(row: row, section: 0))
        let toggle = try #require(cell.accessoryView as? UISwitch)
        #expect(toggle.isOn)
        toggle.isOn = false
        toggle.sendActions(for: .valueChanged)

        let camera = GroupCapturePreferences(defaults: defaults, account: profile.stableAccountIdentifier)
        #expect(!camera[sharing: .location] && !camera[sharing: .motion])
        let point = CLLocation(latitude: 37.7749, longitude: -122.4194)
        camera[.location, "friends"] = true
        camera[.motion, "friends"] = true
        let shot = camera.snapshot(for: "friends", location: point, address: "San Francisco", activity: .running)
        #expect(shot.location == nil && shot.activity == nil)

        // The camera's own migration also moves alias-scoped consent.
        defaults.set(false, forKey: "camera.sharing.flashpaper-user-Y.8")
        defaults.set(true, forKey: "camera.onboarding.flashpaper-user-Y.8")
        let migrated = GroupCapturePreferences(defaults: defaults, account: "Y")
        migrated.migrateAccount("Y", from: "flashpaper-user-Y", groups: [])
        #expect(migrated.hasWeatherDecision && !migrated[sharing: .weather])
        #expect(defaults.object(forKey: "camera.sharing.flashpaper-user-Y.8") == nil)
    }

    @Test func weatherOnlyAtCapture() async throws {
        let suite = "Flashpaper.WeatherTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "test")
        let point = CLLocation(latitude: 37.7749, longitude: -122.4194)
        let area = try #require(WeatherArea(location: point))
        #expect(area.center.distance(from: point) > 100)
        #expect(area.center.distance(from: point) < 9000)
        #expect(WeatherArea(encoded: area.encoded) == area)
        #expect(WeatherArea(encoded: "v2/0/0") == nil)
        #expect(WeatherArea(encoded: "v1/1800/1") == nil)
        #expect(WeatherArea(encoded: "v1/0/1000") == nil)
        #expect(WeatherArea(location: point, now: point.timestamp.addingTimeInterval(901)) == nil)

        prefs[.weather, "friends"] = true
        prefs[.location, "family"] = true
        func capture(_ group: String, location: CLLocation? = point) -> CaptureSensors {
            prefs.snapshot(for: group, location: location, address: "San Francisco", activity: .running)
        }
        #expect(capture("friends").weatherArea == nil)
        prefs[sharing: .weather] = true
        let shot = capture("friends")
        #expect(shot.weatherArea == area)
        #expect(shot.location == nil && shot.address == nil)
        #expect(capture("friends", location: nil).weatherArea == nil)
        #expect(capture("family").weatherArea == nil)
        prefs[.weather, "friends"] = false
        #expect(capture("friends").weatherArea == nil)

        let image = makeSolidImage(size: CGSize(width: 320, height: 200), color: .green)
        let raw = try #require(image.jpegData(compressionQuality: 0.8))
        let tagged = try #require(raw.updateMetadata(group: "family", sensors: capture("family")))
        let encoded = try #require(tagged.updateMetadata(group: "friends", sensors: shot))
        let photo = try #require(encoded.playbackMetadata)
        #expect(photo.weatherArea == area)
        #expect(photo.sharedLocation == nil && photo.address == nil)
        let clean = try #require(encoded.updateMetadata(group: "friends", sensors: capture("friends")))
        #expect(clean.playbackMetadata?.weatherArea == nil)

        let movie = MovieMetadataSnapshot.capture(group: "friends", sensors: shot)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID()).mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: movie.items)
        let video = try await AVURLAsset(url: url).load(.metadata).loadPlaybackMetadata()
        #expect(video.weatherArea == area)
        #expect(video.sharedLocation == nil && video.address == nil)
    }

    @Test func weatherFooter() async throws {
        let point = CLLocation(latitude: 37.7749, longitude: -122.4194)
        let area = try #require(WeatherArea(location: point))
        let capture = Date().addingTimeInterval(-4000)
        var data = PlaybackMetadata(group: "Friends", author: "Sam", thumbnail: UIImage(), date: capture,
                                    activity: .cycling, weatherArea: area)
        var lookups = 0
        let view = PlaybackLocationView { region, date in
            #expect(region == area)
            #expect(date == capture)
            lookups += 1
            return FlashWeather(temperature: .init(value: 12, unit: .celsius), condition: "Rain", symbol: "cloud.rain.fill")
        }
        view.frame = CGRect(x: 0, y: 0, width: 280, height: 48)
        view.configure(playbackMetadata: data)
        await view.weatherTask?.value
        view.layoutIfNeeded()
        #expect(view.descendant(UIButton.self) == nil)
        #expect(view.isAccessibilityElement && !view.isUserInteractionEnabled)
        #expect(view.accessibilityLabel?.hasPrefix("Cycling, ") == true)
        #expect(view.accessibilityLabel?.contains("and rain") == true)
        view.configure(playbackMetadata: data)
        let obsolete = view.weatherTask
        data.weatherArea = nil
        view.configure(playbackMetadata: data)
        await obsolete?.value
        #expect(view.accessibilityLabel?.contains("rain") == false)
        #expect(view.weatherTask == nil)
        #expect(lookups == 1)
        let offline = PlaybackLocationView { _, _ in throw URLError(.notConnectedToInternet) }
        data.weatherArea = area
        offline.configure(playbackMetadata: data)
        await offline.weatherTask?.value
        #expect(!offline.isHidden && offline.isAccessibilityElement)
        #expect(offline.accessibilityLabel?.hasPrefix("Cycling, ") == true)
    }

    @Test func footerCombinations() async throws {
        let sender = CLLocation(latitude: 37.7749, longitude: -122.4194)
        let viewer = CLLocation(latitude: 37.75, longitude: -122.43)
        let area = try #require(WeatherArea(location: sender))
        let panel = PlaybackLocationView { _, _ in
            FlashWeather(temperature: .init(value: 22, unit: .celsius), condition: "Clear", symbol: "sun.max.fill")
        }
        NSLayoutConstraint.activate([
            panel.widthAnchor.constraint(equalToConstant: 280),
            panel.heightAnchor.constraint(equalToConstant: 48),
        ])
        let labels = try #require(panel.descendant(UIStackView.self)?.arrangedSubviews as? [UILabel])
        try #require(labels.count == 2)

        for motion in [false, true] {
            for map in [false, true] {
                for weather in [false, true] {
                    let data = PlaybackMetadata(group: "Friends", author: "Alex", thumbnail: UIImage(), date: .now,
                                                location: map ? sender : nil, address: "San Francisco",
                                                activity: motion ? .stationary : nil, weatherArea: weather ? area : nil)
                    panel.configure(playbackMetadata: data, viewer: viewer)
                    await panel.weatherTask?.value
                    panel.layoutIfNeeded()
                    let first = try #require(labels[0].text)
                    let last = try #require(labels[1].text)
                    #expect(panel.bounds.width == 280)
                    let spoken = try #require(panel.accessibilityLabel)
                    if motion, map { #expect(first == "Stationary in San Francisco") }
                    if motion, !map { #expect(first == "Stationary") }
                    if !motion, map { #expect(first == "San Francisco") }
                    #expect(spoken.contains("Stationary") == motion)
                    #expect(spoken.contains("San Francisco") == map)
                    #expect(spoken.contains("away") == map)
                    #expect(spoken.contains("and clear") == weather)
                    #expect(spoken.hasSuffix("Just now"))
                    #expect(labels[1].isHidden == !(motion || map || weather))
                    if weather {
                        let line = motion || map ? last : first
                        #expect(line.contains("and clear"))
                        #expect(line.contains("\u{fffc}"))
                    }
                    let separators = (map ? 1 : 0) + (weather && (map || motion) ? 1 : 0)
                    #expect(last.filter { $0 == "·" }.count == separators)
                }
            }
        }
    }

    @Test func activitySurvivesWeatherOnPhotosAndVideos() async throws {
        let location = CLLocation(latitude: 37.7749, longitude: -122.4194)
        let area = try #require(WeatherArea(location: location))
        let shot = CaptureSensors(location: location, address: "San Francisco", activity: .walking, weatherArea: area)
        let image = makeSolidImage(size: CGSize(width: 160, height: 120), color: .blue)
        let raw = try #require(image.jpegData(compressionQuality: 0.8))
        let photo = try #require(raw.updateMetadata(group: "Friends", sensors: shot)?.playbackMetadata)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID()).mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let movie = MovieMetadataSnapshot.capture(group: "Friends", sensors: shot)
        try await writeSyntheticPortraitMovie(to: url, metadata: movie.items)
        let video = try await AVURLAsset(url: url).load(.metadata).loadPlaybackMetadata()
        let panel = PlaybackLocationView { _, _ in
            FlashWeather(temperature: .init(value: 22, unit: .celsius), condition: "Clear", symbol: "sun.max.fill")
        }
        for var data in [photo, video] {
            #expect(data.activity == .walking)
            #expect(data.weatherArea == area)
            // Encoding a movie on a busy simulator can outlast the 10-second "Just now" window.
            data.date = Date(timeIntervalSince1970: 1_577_836_800)
            panel.configure(playbackMetadata: data, viewer: nil)
            let labels = try #require(panel.descendant(UIStackView.self)?.arrangedSubviews as? [UILabel])
            #expect(labels.first?.text == "Walking in San Francisco")
            await panel.weatherTask?.value
            #expect(labels.first?.text == "Walking in San Francisco")
            #expect(labels.last?.text?.contains("and clear · ") == true)
            #expect(panel.accessibilityLabel?.contains("and clear") == true)
            #expect(panel.accessibilityLabel?.contains("away") == false)
        }
    }

    @Test func onboardingImages() {
        let images = OnboardingStep.allCases.compactMap { $0.photo.cgImage }
        #expect(images.count == 7)
        #expect(Set(images.map { ObjectIdentifier($0) }).count == images.count)
        for step in OnboardingStep.allCases {
            let stack = OnboardingPhotoStack(step: step, symbol: nil)
            stack.frame = CGRect(x: 0, y: 0, width: 340, height: 310)
            stack.layoutIfNeeded()
            let visible = stack.subviews.filter { $0.alpha == 1 && !($0 is UIVisualEffectView) }
            #expect(visible.count == 5)
            #expect(stack.subviews[step.rawValue].alpha == 1)
        }
    }

    @Test func motionConfidence() {
        var estimate = MotionEstimate()
        let start = ContinuousClock.now
        #expect(estimate.best(at: start) == nil)
        estimate.update([.stationary], confidence: .low, at: start)
        #expect(estimate.best(at: start) == nil)
        estimate.update([.stationary, .automotive], confidence: .high, at: start)
        #expect(estimate.best(at: start + .seconds(60)) == .automotive)
        estimate.update([.walking], confidence: .medium, at: start + .seconds(61))
        #expect(estimate.best(at: start + .seconds(62)) == .automotive)
        #expect(estimate.best(at: start + .seconds(65)) == .walking)
        estimate.update([.walking, .running], confidence: .high, at: start + .seconds(66))
        #expect(estimate.best(at: start + .seconds(66)) == .running)
        estimate.update([], confidence: .high, at: start + .seconds(67))
        #expect(estimate.best(at: start + .seconds(67)) == nil)
    }

    @Test func independentRecipients() throws {
        let suite = "Flashpaper.GroupTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "A")
        let zone = CKRecordZone.ID(zoneName: "Friends", ownerName: "Alex")
        let id = CKRecord.ID(recordName: "Team", zoneID: zone)
        let first = GroupCapturePreferences.key(account: "A", group: id)
        let second = GroupCapturePreferences.key(account: "A", group: CKRecord.ID(recordName: "Team"))
        let third = GroupCapturePreferences.key(account: "B", group: id)
        defaults.set(true, forKey: "location_tagging_enabled")
        for key in [first, second, third] {
            for option in GroupCapturePreferences.Setting.allCases {
                #expect(!prefs[option, key])
            }
        }
        prefs[.motion, first] = true
        prefs[.location, second] = true
        let restored = GroupCapturePreferences(defaults: defaults, account: "A")
        let point = CLLocation(latitude: 37.8, longitude: -122.45)
        func capture(_ key: String) -> CaptureSensors {
            restored.snapshot(for: key, location: point, address: "San Francisco", activity: .cycling)
        }
        let a = capture(first)
        let b = capture(second)
        let c = capture(third)
        prefs[.motion, first] = false
        prefs[.location, first] = true
        #expect(a.activity == .cycling)
        #expect(a.location == nil && a.address == nil)
        #expect(b.activity == nil)
        #expect(b.location == point && b.address == "San Francisco")
        #expect(c.activity == nil && c.location == nil)
        #expect(capture(first).activity == nil)
    }

    @Test func privateMetadata() async throws {
        let point = CLLocation(latitude: 37.8, longitude: -122.45)
        let original = makeSolidImage(size: CGSize(width: 320, height: 200), color: .red)
        let data = try #require(original.jpegData(compressionQuality: 0.8))
        let tagged = try #require(data.updateMetadata(group: "A", sensors: .init(location: point, address: "San Francisco")))
        let motionOnly = CaptureSensors(activity: .walking)
        let redacted = try #require(tagged.updateMetadata(group: "B", sensors: motionOnly))
        let photo = try #require(redacted.playbackMetadata)
        #expect(photo.activity == .walking && photo.sharedLocation == nil && photo.address == nil)
        let clean = try #require(tagged.updateMetadata(group: "C", sensors: .init()))
        let hidden = try #require(clean.playbackMetadata)
        #expect(hidden.sharedLocation == nil && hidden.address == nil && hidden.activity == nil)
        let movie = MovieMetadataSnapshot.capture(group: "B", sensors: motionOnly)
        let metadata = await movie.items.loadPlaybackMetadata()
        #expect(metadata.activity == .walking && metadata.sharedLocation == nil && metadata.address == nil)
        #expect(await MovieMetadataSnapshot.capture(group: "C").items.loadPlaybackMetadata().activity == nil)
    }

    @Test func locationTrackerCommitsValidFreshFixImmediatelyAndRejectsInvalidStaleOrOlderFixes() throws {
        let now = Date()
        var tracker = LocationSnapshotTracker()

        // Invalid negative horizontalAccuracy fix is rejected at acceptance and freshness checks (F231).
        let invalidAccuracy = CLLocation(
            coordinate: .init(latitude: 37.7749, longitude: -122.4194),
            altitude: 0,
            horizontalAccuracy: -1,
            verticalAccuracy: 10,
            timestamp: now
        )
        #expect(tracker.accept(invalidAccuracy, now: now) == nil)
        #expect(LocationSnapshot(location: invalidAccuracy, address: "SF").fresh(at: now) == nil)

        // Stale fix older than maximumAge is rejected at acceptance (F231).
        let staleFix = CLLocation(
            coordinate: .init(latitude: 37.7749, longitude: -122.4194),
            altitude: 0,
            horizontalAccuracy: 15,
            verticalAccuracy: 10,
            timestamp: now.addingTimeInterval(-(LocationSnapshot.maximumAge + 5))
        )
        #expect(tracker.accept(staleFix, now: now) == nil)

        // Valid fresh fix commits immediately before any async reverse geocoding completes (F129).
        let freshFix = CLLocation(
            coordinate: .init(latitude: 37.7749, longitude: -122.4194),
            altitude: 0,
            horizontalAccuracy: 12,
            verticalAccuracy: 10,
            timestamp: now.addingTimeInterval(-5)
        )
        let accepted = tracker.accept(freshFix, now: now)
        let committed = try #require(accepted)
        #expect(committed.location == freshFix && committed.address == nil)
        #expect(tracker.current?.matches(freshFix) == true)

        // Out-of-order older fix cannot overwrite a newer committed fix.
        let olderFix = CLLocation(
            coordinate: .init(latitude: 40.7128, longitude: -74.0060),
            altitude: 0,
            horizontalAccuracy: 10,
            verticalAccuracy: 10,
            timestamp: now.addingTimeInterval(-20)
        )
        #expect(tracker.accept(olderFix, now: now) == nil)
        #expect(tracker.current?.matches(freshFix) == true)

        tracker.clear()
        #expect(tracker.current == nil)
    }
}
