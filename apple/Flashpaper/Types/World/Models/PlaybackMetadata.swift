// PlaybackMetadata.swift
// Copyright (c) 2020 Flashpaper, LLC

import CoreLocation
import UIKit

nonisolated enum MediaDuration {
    static func valid(_ seconds: TimeInterval) -> TimeInterval? {
        guard seconds.isFinite, seconds > 0, seconds < Double(Int.max) else { return nil }
        return seconds
    }

    static func label(_ seconds: TimeInterval, rounded rule: FloatingPointRoundingRule) -> String? {
        guard valid(seconds) != nil, let rounded = valid(seconds.rounded(rule)) else { return nil }
        return Duration.seconds(rounded).formatted(.time(pattern: .minuteSecond))
    }
}

nonisolated struct PlaybackMetadata: Sendable {
    var group: String
    var author: String
    var thumbnail: UIImage
    var date: Date
    var location: CLLocation?
    var address: String?
    var coverArt: UIImage?
    var title: String?
    var artist: String?
    var songId: String?
    var activity: FlashActivity?
    var weatherArea: WeatherArea?

    var sharedLocation: CLLocation? {
        guard let location, CLLocationCoordinate2DIsValid(location.coordinate) else { return nil }
        return location
    }
}
