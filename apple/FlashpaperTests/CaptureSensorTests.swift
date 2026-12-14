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
                      (1, .notDetermined), (1, .denied)])
    func sharingSwitchesMatchCameraOrderAndAskForConsent(row: Int, status: CLAuthorizationStatus) throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults)
        prefs[sharing: .weather] = false
        prefs[sharing: .location] = false
        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { status },
                                                    requestLocation: { Issue.record("Unexpected system prompt") })
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = settings
        window.isHidden = false
        defer { window.isHidden = true }
        let switches = try (0..<3).map { index in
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
        let prefs = GroupCapturePreferences(defaults: defaults)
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

    @Test func onboardingDefaultsApplyToExistingAndNewGroupsAndRespectOptOuts() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults, account: "A")
        let existing = GroupCapturePreferences.key(account: "A", group: CKRecord.ID(recordName: "Friends"))
        prefs[.lock, existing] = true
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
        #expect(shared.location == point && shared.address == "San Francisco" && shared.keepsEdits)
        #expect(shared.weatherArea != nil && shared.activity == .walking)
        let privateGroup = capture(joined)
        #expect(privateGroup.location == nil && privateGroup.address == nil && !privateGroup.keepsEdits)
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
        #expect(controls.weather.isSelected && !controls.location.isSelected)
        controls.weather.sendActions(for: .touchUpInside)
        // Rebuild the camera with freshly fetched groups in a different order.
        let reloaded = try #require(UserDefaults(suiteName: suite))
        let reopened = GroupSensorControls(preferences: GroupCapturePreferences(defaults: reloaded),
                                           locationStatus: { .authorizedWhenInUse })
        let fetchedA = CKRecord(recordType: "Group", recordID: a.recordID)
        reopened.configure(groups: [b, fetchedA], account: "A")
        let choices = try #require(reopened.weather.menu?.children as? [UIAction])
        #expect(choices.map(\.state) == [.on, .off])
        reopened.configure(groups: [fetchedA], account: "A")
        #expect(!reopened.weather.isSelected)
        reopened.weather.sendActions(for: .touchUpInside)
        #expect(prefs[.weather, key])
        controls.configure(groups: [b], account: "B")
        #expect(!controls.weather.isSelected)
        controls.configure(groups: [b], account: "A")
        #expect(controls.weather.isSelected)
    }

    @Test func weatherTogglesImmediatelyForEachGroupAfterApproval() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults)
        let a = CKRecord(recordType: "Group"), b = CKRecord(recordType: "Group")
        let first = GroupCapturePreferences.key(account: "test", group: a.recordID)
        let second = GroupCapturePreferences.key(account: "test", group: b.recordID)
        let controls = GroupSensorControls(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        controls.configure(groups: [a], account: "test")
        let button = controls.weather
        #expect(!button.isEnabled && !prefs.hasWeatherDecision)
        prefs[sharing: .weather] = true
        #expect(button.isEnabled && !button.isSelected)
        #expect(!prefs[.weather, first] && !prefs[.weather, second])
        for expected in [true, false, true] {
            button.sendActions(for: .touchUpInside)
            #expect(button.isSelected == expected)
            #expect(button.tintColor == (expected ? UIColor.systemGreen : .label))
            #expect(prefs[.weather, first] == expected)
            #expect(!prefs[.weather, second] && !prefs[.location, first])
        }
        controls.configure(groups: [b], account: "test")
        #expect(!button.isSelected)
        button.sendActions(for: .touchUpInside)
        #expect(prefs[.weather, first] && prefs[.weather, second])
        controls.configure(groups: [a, b], account: "test")
        let choices = try #require(button.menu?.children as? [UIAction])
        #expect(choices.map(\.state) == [.on, .on])
        let settings = SensorSettingsViewController(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        settings.loadViewIfNeeded()
        let cell = settings.tableView(settings.tableView, cellForRowAt: IndexPath(row: 1, section: 0))
        let toggle = try #require(cell.accessoryView as? UISwitch)
        toggle.isOn = false
        toggle.sendActions(for: .valueChanged)
        #expect(!button.isEnabled && !button.isSelected)
        controls.configure(groups: [a], account: "test")
        #expect(!button.isEnabled && !prefs[sharing: .weather])
        prefs[sharing: .weather] = true
        #expect(button.isSelected && prefs[.weather, first])
        let revoked = GroupSensorControls(preferences: prefs, locationStatus: { .denied })
        revoked.configure(groups: [a], account: "test")
        #expect(!revoked.weather.isEnabled)
        #expect(revoked.snapshot(for: a).sensors.weatherArea == nil)
    }

    @Test func previousWeatherApprovalAndGlobalSensorSwitches() throws {
        let suite = "Flashpaper.SensorTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults)
        let group = CKRecord(recordType: "Group")
        let key = GroupCapturePreferences.key(account: "test", group: group.recordID)
        for setting in GroupCapturePreferences.Setting.allCases { prefs[setting, key] = true }
        let controls = GroupSensorControls(preferences: prefs, locationStatus: { .authorizedWhenInUse })
        controls.configure(groups: [group], account: "test")
        #expect(controls.location.isSelected && controls.location.tintColor == .systemMint)
        let restored = GroupCapturePreferences(defaults: defaults)
        #expect(restored.hasWeatherDecision && restored[sharing: .weather])
        let point = CLLocation(latitude: 37.8, longitude: -122.45)
        func snapshot() -> CaptureSensors {
            restored.snapshot(for: key, location: point, address: "San Francisco", activity: .running)
        }
        prefs[sharing: .location] = false
        #expect(!controls.location.isSelected && controls.location.tintColor == .label)
        prefs[sharing: .motion] = false
        let weatherOnly = snapshot()
        #expect(weatherOnly.location == nil && weatherOnly.address == nil && weatherOnly.activity == nil)
        #expect(weatherOnly.weatherArea != nil && weatherOnly.keepsEdits)
        prefs[sharing: .weather] = false
        controls.configure(groups: [group], account: "test")
        #expect(snapshot().weatherArea == nil && restored.hasWeatherDecision)
        prefs[sharing: .location] = true
        prefs[sharing: .motion] = true
        #expect(snapshot().location == point && snapshot().activity == .running)
        #expect(snapshot().weatherArea == nil)
    }

    @Test func weatherOnlyAtCapture() async throws {
        let suite = "Flashpaper.WeatherTests.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = GroupCapturePreferences(defaults: defaults)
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
                    if motion && map { #expect(first == "Stationary in San Francisco") }
                    if motion && !map { #expect(first == "Stationary") }
                    if !motion && map { #expect(first == "San Francisco") }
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
        let prefs = GroupCapturePreferences(defaults: defaults)
        let zone = CKRecordZone.ID(zoneName: "Friends", ownerName: "Alex")
        let id = CKRecord.ID(recordName: "Team", zoneID: zone)
        let first = GroupCapturePreferences.key(account: "A", group: id)
        let second = GroupCapturePreferences.key(account: "A", group: CKRecord.ID(recordName: "Team"))
        let third = GroupCapturePreferences.key(account: "B", group: id)
        defaults.set(true, forKey: "location_tagging_enabled")
        for key in [first, second, third] {
            for option in GroupCapturePreferences.Setting.allCases { #expect(!prefs[option, key]) }
        }
        prefs[.motion, first] = true
        prefs[.lock, first] = true
        prefs[.location, second] = true
        let restored = GroupCapturePreferences(defaults: defaults)
        let point = CLLocation(latitude: 37.8, longitude: -122.45)
        func capture(_ key: String) -> CaptureSensors {
            restored.snapshot(for: key, location: point, address: "San Francisco", activity: .cycling)
        }
        let a = capture(first)
        let b = capture(second)
        let c = capture(third)
        prefs[.motion, first] = false
        prefs[.location, first] = true
        #expect(a.activity == .cycling && a.keepsEdits)
        #expect(a.location == nil && a.address == nil)
        #expect(b.activity == nil && !b.keepsEdits)
        #expect(b.location == point && b.address == "San Francisco")
        #expect(c.activity == nil && c.location == nil && !c.keepsEdits)
        #expect(capture(first).activity == nil && capture(first).keepsEdits)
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

    @Test func footer() {
        let view = PlaybackLocationView()
        var data = PlaybackMetadata(group: "Friends", author: "Sam", thumbnail: UIImage(), date: Date(),
                                    location: CLLocation(latitude: 37.8, longitude: -122.45),
                                    address: "San Francisco, CA", activity: .running)
        view.configure(playbackMetadata: data)
        #expect(view.accessibilityLabel?.hasPrefix("Running in San Francisco, CA, ") == true)
        #expect(view.accessibilityLabel?.hasSuffix("Just now") == true)
        data.location = nil
        view.configure(playbackMetadata: data)
        #expect(view.accessibilityLabel == "Running, Just now")
        data.activity = nil
        view.configure(playbackMetadata: data)
        #expect(view.accessibilityLabel == "Just now")
    }

    @Test func cameraControlColors() {
        typealias Setting = GroupCapturePreferences.Setting
        #expect(Setting.motion.activeColor == .systemYellow)
        #expect(Setting.weather.activeColor == .systemGreen)
        #expect(Setting.location.activeColor == .systemMint)
        #expect(Setting.lock.activeColor == .systemPurple)
    }

    @Test func weatherSelectionOnlyTintsTheOutline() throws {
        let controls = GroupSensorControls()
        controls.configure(groups: [CKRecord(recordType: "Group")], account: UUID().uuidString)
        let weather = controls.weather
        let glass = try #require(weather.configuration?.background.customView as? UIVisualEffectView)
        let outline = try #require(UIImage(systemName: "cloud.sun"))
        for active in [false, true, false] {
            CameraOverlayView.setActive(active, on: weather, color: GroupCapturePreferences.Setting.weather.activeColor)
            #expect(weather.currentImage == outline)
            #expect(weather.tintColor == (active ? UIColor.systemGreen : .label))
            let effect = try #require(glass.effect as? UIGlassEffect)
            #expect(effect.tintColor == nil)
        }
    }

    @Test func menusAndRetainedEdits() throws {
        let overlay = CameraOverlayView()
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 393, height: 590))
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor)
        ])
        host.layoutIfNeeded()
        let a = CKRecord(recordType: "Group"), b = CKRecord(recordType: "Group")
        a[GroupKey.name] = "Runners"
        b[GroupKey.name] = "Book Club"
        let account = UUID().uuidString
        overlay.sensors.configure(groups: [a], account: account)
        let lock = try #require(overlay.descendant(UIButton.self, label: "Keep edits between sends"))
        lock.sendActions(for: .touchUpInside)
        defer { UserDefaults.standard.removeObject(forKey: GroupCapturePreferences.key(account: account, group: a.recordID)) }
        overlay.sensors.configure(groups: [a, b], account: account)
        let controls = overlay.sensors
        let buttons: [(GroupCapturePreferences.Setting, UIButton)] = [
            (.motion, controls.activity), (.weather, controls.weather), (.location, controls.location), (.lock, lock)
        ]
        for (setting, button) in buttons {
            #expect(button.menu?.title == setting.menuTitle)
            let choices = try #require(button.menu?.children as? [UIAction])
            #expect(choices.map(\.title) == ["Runners", "Book Club"])
            #expect(choices[0].state == (button === lock ? .on : .off))
            #expect(choices[1].state == .off)
        }
        let text = try #require(overlay.descendant(TextOverlayView.self))
        text.text = "Only for runners"
        let first = overlay.prepareCapture(for: a)
        #expect(first.sensors.keepsEdits)
        #expect(first.watermark != nil)
        let second = overlay.prepareCapture(for: b)
        #expect(!second.sensors.keepsEdits && second.watermark == nil)
        #expect(text.text.isEmpty)
        overlay.clearEdits()
        #expect(overlay.prepareCapture(for: a).watermark != nil)
        #expect(text.text == "Only for runners")
        overlay.sensors.configure(groups: [b], account: account)
        #expect(text.text.isEmpty)
    }
}
