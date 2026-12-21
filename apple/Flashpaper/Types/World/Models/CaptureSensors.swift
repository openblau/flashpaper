// CaptureSensors.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CoreLocation
import CoreMotion
import CryptoKit
import Foundation

/// Stable wire values. An unrecognized value must not invalidate the rest of a flash.
nonisolated enum FlashActivity: String, CaseIterable, Sendable {
    case stationary, walking, running, cycling, automotive

    var description: String {
        switch self {
        case .stationary: "Stationary"
        case .walking: "Walking"
        case .running: "Running"
        case .cycling: "Cycling"
        case .automotive: "In a vehicle"
        }
    }
}

/// Core Motion assigns one confidence to an entire update. A car at a light can
/// also be stationary. A moving mode is more informative than that second flag.
struct MotionEstimate {
    private struct Reading {
        let activity: FlashActivity
        let confidence: CMMotionActivityConfidence
    }

    private var latest: Reading?
    private var lastHigh: FlashActivity?
    private var transition: ContinuousClock.Instant?

    mutating func update(_ flags: Set<FlashActivity>, confidence: CMMotionActivityConfidence,
                         at time: ContinuousClock.Instant = .now)
    {
        let activity = [FlashActivity.automotive, .cycling, .running, .walking, .stationary]
            .first { flags.contains($0) }
        guard let activity else {
            self = MotionEstimate()
            return
        }
        latest = Reading(activity: activity, confidence: confidence)
        if confidence == .high {
            lastHigh = activity
            transition = nil
        } else if transition == nil {
            transition = time
        }
    }

    func best(at time: ContinuousClock.Instant = .now) -> FlashActivity? {
        guard let latest else { return nil }
        // Updates only arrive on changes. Keep a steady reading until it changes,
        // and smooth brief confidence dips without reviving an old activity.
        if let lastHigh, let transition, time - transition < .seconds(3) { return lastHigh }
        return latest.confidence == .low ? nil : latest.activity
    }
}

final class MotionSensor {
    private let manager = CMMotionActivityManager()
    private var generation: UUID?
    private var estimate = MotionEstimate()

    static var available: Bool { CMMotionActivityManager.isActivityAvailable() }
    static var permission: CMAuthorizationStatus { CMMotionActivityManager.authorizationStatus() }

    /// A bounded query gets a completion for either answer, even if the phone
    /// never moves. No history is retained or used to tag photos.
    static func requestAccess() async -> Bool {
        guard available else { return false }
        if permission == .notDetermined {
            let manager = CMMotionActivityManager()
            let now = Date()
            await withCheckedContinuation { continuation in
                manager.queryActivityStarting(from: now.addingTimeInterval(-1), to: now, to: .main) { [manager] _, _ in
                    withExtendedLifetime(manager) { continuation.resume() }
                }
            }
        }
        return permission == .authorized
    }

    var current: FlashActivity? {
        guard generation != nil, Self.permission == .authorized else { return nil }
        return estimate.best()
    }

    func monitor(_ enabled: Bool) {
        guard enabled, Self.available, Self.permission == .authorized else {
            if generation != nil { manager.stopActivityUpdates() }
            generation = nil
            estimate = MotionEstimate()
            return
        }
        guard generation == nil else { return }
        let id = UUID()
        generation = id
        manager.startActivityUpdates(to: .main) { [weak self] event in
            guard let self, self.generation == id else { return }
            var flags = Set<FlashActivity>()
            if let event {
                if event.walking { flags.insert(.walking) }
                if event.running { flags.insert(.running) }
                if event.cycling { flags.insert(.cycling) }
                if event.automotive { flags.insert(.automotive) }
                if event.stationary { flags.insert(.stationary) }
            }
            self.estimate.update(flags, confidence: event?.confidence ?? .low)
        }
    }
}

nonisolated struct LocationSnapshot: Sendable {
    static let maximumAge: TimeInterval = 300

    let location: CLLocation
    let address: String?

    func matches(_ other: CLLocation) -> Bool {
        location.timestamp == other.timestamp && location.coordinate.latitude == other.coordinate.latitude &&
            location.coordinate.longitude == other.coordinate.longitude
    }

    func fresh(at now: Date = Date()) -> Self? {
        guard CLLocationCoordinate2DIsValid(location.coordinate),
              location.horizontalAccuracy >= 0,
              abs(location.timestamp.timeIntervalSince(now)) <= Self.maximumAge else {
            return nil
        }
        return self
    }
}

struct LocationSnapshotTracker {
    private(set) var current: LocationSnapshot?

    /// Immediately commits a valid, fresh GPS fix without blocking on reverse geocoding,
    /// rejecting invalid coordinates, negative horizontal accuracy, stale fixes, or
    /// out-of-order older fixes (F129, F231).
    mutating func accept(_ location: CLLocation, now: Date = Date()) -> LocationSnapshot? {
        guard CLLocationCoordinate2DIsValid(location.coordinate),
              location.horizontalAccuracy >= 0,
              abs(location.timestamp.timeIntervalSince(now)) <= LocationSnapshot.maximumAge else {
            return nil
        }
        if let existing = current, existing.location.timestamp > location.timestamp {
            return nil
        }
        return update(location)
    }

    mutating func update(_ location: CLLocation) -> LocationSnapshot {
        let snapshot = LocationSnapshot(location: location, address: nil)
        current = snapshot
        return snapshot
    }

    mutating func complete(_ location: CLLocation, address: String?) -> LocationSnapshot? {
        guard current?.matches(location) == true else { return nil }
        let snapshot = LocationSnapshot(location: location, address: address)
        current = snapshot
        return snapshot
    }

    mutating func clear() {
        current = nil
    }
}

/// These are local choices of the sender. Neither the permission state nor the
/// list of enabled groups is written to a shared CloudKit record.
struct GroupCapturePreferences {
    enum Setting: Int, CaseIterable {
        // Bit 4 was the edit lock. Leave it unused in existing preferences.
        case location = 1, motion = 2, weather = 8

        // Existing group records use the low byte for explicit enables. Keep
        // opt-outs in the next byte so an untouched sensor can inherit consent.
        var optOutBit: Int { rawValue << 8 }
    }

    let defaults: UserDefaults
    var account: String?

    init(defaults: UserDefaults = .standard, account: String? = nil) {
        self.defaults = defaults
        self.account = account
        migrateLegacySharing()
    }

    static let sharingDidChange = Notification.Name("Flashpaper.sensorSharingDidChange")

    private func legacySharingKey(_ setting: Setting) -> String {
        "camera.sharing.\(setting.rawValue)"
    }

    private func sharingKey(_ setting: Setting) -> String? {
        guard let account, !account.isEmpty else { return nil }
        return "camera.sharing.\(account).\(setting.rawValue)"
    }

    func migrateLegacySharing() {
        guard account != nil else { return }
        for setting in Setting.allCases {
            guard let scoped = sharingKey(setting) else { continue }
            let legacy = legacySharingKey(setting)
            guard let value = defaults.object(forKey: legacy) else { continue }
            if defaults.object(forKey: scoped) == nil {
                defaults.set(value, forKey: scoped)
            }
            defaults.removeObject(forKey: legacy)
        }
    }

    var hasWeatherDecision: Bool {
        guard let key = sharingKey(.weather) else { return false }
        return defaults.object(forKey: key) != nil
    }

    // A system location grant can be for weather alone. Only an explicit
    // onboarding choice sets the default for this account's groups.
    private func onboardingKey(_ setting: Setting) -> String? {
        guard let account else { return nil }
        return "camera.onboarding.\(account).\(setting.rawValue)"
    }

    func onboardingDecision(for setting: Setting) -> Bool? {
        guard let key = onboardingKey(setting) else { return nil }
        return defaults.object(forKey: key) as? Bool
    }

    func recordOnboardingDecision(for setting: Setting, approved: Bool) {
        guard let key = onboardingKey(setting) else { return }
        defaults.set(approved, forKey: key)
        if approved || setting == .weather {
            self[sharing: setting] = approved
        }
    }

    /// Every screen must scope app-wide sensor consent to the same account the
    /// camera reads: the profile creator, not the alias record name.
    static func forProfile(_ profile: CKRecord?, defaults: UserDefaults = .standard) -> GroupCapturePreferences {
        guard let profile else { return GroupCapturePreferences(defaults: defaults) }
        let account = profile.stableAccountIdentifier
        let preferences = GroupCapturePreferences(defaults: defaults, account: account)
        preferences.migrateAccount(account, from: profile.recordID.recordName, groups: [])
        return preferences
    }

    func migrateAccount(_ account: String, from legacyAccount: String?, groups: [CKRecord]) {
        guard let legacyAccount, legacyAccount != account else { return }
        for setting in Setting.allCases {
            let currentKey = "camera.onboarding.\(account).\(setting.rawValue)"
            let legacyKey = "camera.onboarding.\(legacyAccount).\(setting.rawValue)"
            if defaults.object(forKey: currentKey) == nil, let value = defaults.object(forKey: legacyKey) {
                defaults.set(value, forKey: currentKey)
            }
            defaults.removeObject(forKey: legacyKey)
            // Sensor settings briefly saved app-wide choices under the alias record name.
            // A pause chosen under either name keeps the sensor off.
            let currentSharing = "camera.sharing.\(account).\(setting.rawValue)"
            let legacySharing = "camera.sharing.\(legacyAccount).\(setting.rawValue)"
            if let value = defaults.object(forKey: legacySharing) as? Bool {
                let current = defaults.object(forKey: currentSharing) as? Bool
                defaults.set((current ?? value) && value, forKey: currentSharing)
            }
            defaults.removeObject(forKey: legacySharing)
        }
        for group in groups {
            let currentKey = Self.key(account: account, group: group.recordID)
            let legacyKey = Self.key(account: legacyAccount, group: group.recordID)
            if defaults.object(forKey: currentKey) == nil, let value = defaults.object(forKey: legacyKey) {
                defaults.set(value, forKey: currentKey)
            }
            defaults.removeObject(forKey: legacyKey)
        }
    }

    // Map and motion already require iOS authorization. Weather also needs
    // explicit consent to send the approximate area independently of the map.
    subscript(sharing setting: Setting) -> Bool {
        get {
            guard let key = sharingKey(setting) else { return false }
            return defaults.object(forKey: key) as? Bool ?? (setting != .weather)
        }
        nonmutating set {
            guard let key = sharingKey(setting) else { return }
            defaults.set(newValue, forKey: key)
            NotificationCenter.default.post(name: Self.sharingDidChange, object: defaults)
        }
    }

    func reconcileLocationAuthorization(_ status: CLAuthorizationStatus) {
        guard account != nil, status == .denied || status == .restricted else { return }
        if self[sharing: .location] { self[sharing: .location] = false }
        if self[sharing: .weather] { self[sharing: .weather] = false }
    }

    static func key(account: String, group: CKRecord.ID) -> String {
        let parts = [account, group.zoneID.ownerName, group.zoneID.zoneName, group.recordName]
        let identity = parts.map { "\($0.utf8.count):\($0)" }.joined()
        let prefix = group.recordName.hasPrefix("phone.") ? "camera.phoneGroup." : "camera.group."
        return prefix + Data(SHA256.hash(data: Data(identity.utf8))).base64EncodedString()
    }

    /// The key a phone tile's choices use: its `displayRecord` id is `cameraID` in the default zone.
    static func phoneTileKey(account: String, cameraID: String) -> String {
        key(account: account, group: CKRecord.ID(recordName: cameraID))
    }

    /// Moves `account`'s phone tile choices from old camera ids to new ones (#85 C0123), e.g. after a
    /// remote peer's key rotation. A choice already saved under the new id wins; the old key is
    /// always removed, so running it again changes nothing.
    func renamePhoneTiles(_ renames: [String: String], account: String) {
        for (old, new) in renames where old != new {
            let oldKey = Self.phoneTileKey(account: account, cameraID: old)
            guard let value = defaults.object(forKey: oldKey) else { continue }
            let newKey = Self.phoneTileKey(account: account, cameraID: new)
            if defaults.object(forKey: newKey) == nil { defaults.set(value, forKey: newKey) }
            defaults.removeObject(forKey: oldKey)
        }
    }

    subscript(_ setting: Setting, _ key: String) -> Bool {
        get {
            let choices = defaults.integer(forKey: key)
            if choices & setting.optOutBit != 0 { return false }
            if choices & setting.rawValue != 0 { return true }
            // Newly joined cross-platform PhoneGroups default to all sensors OFF until explicitly opted in.
            if key.hasPrefix("camera.phoneGroup.") { return false }
            return onboardingDecision(for: setting) == true
        }
        nonmutating set {
            let old = defaults.integer(forKey: key)
            let otherChoices = old & ~(setting.rawValue | setting.optOutBit)
            let next = otherChoices | (newValue ? setting.rawValue : setting.optOutBit)
            if next == 0 { defaults.removeObject(forKey: key) }
            else { defaults.set(next, forKey: key) }
        }
    }

    func snapshot(for key: String, location: CLLocation?, address: String?, activity: FlashActivity?,
                  now: Date = Date()) -> CaptureSensors {
        let current = location.map { LocationSnapshot(location: $0, address: address) }?.fresh(at: now)
        let pin = self[sharing: .location] && self[.location, key] ? current?.location : nil
        let includeWeather = self[sharing: .weather] && self[.weather, key]
        let area = includeWeather ? current.flatMap { WeatherArea(location: $0.location, now: now) } : nil
        return CaptureSensors(location: pin, address: pin == nil ? nil : current?.address,
                              activity: self[sharing: .motion] && self[.motion, key] ? activity : nil,
                              weatherArea: area)
    }
}

/// Frozen at shutter time, before photo processing or a later group's send.
nonisolated struct CaptureSensors: Sendable {
    var location: CLLocation?
    var address: String?
    var activity: FlashActivity?
    var weatherArea: WeatherArea?
}
