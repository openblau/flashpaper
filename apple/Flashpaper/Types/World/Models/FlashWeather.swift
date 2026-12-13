// FlashWeather.swift
// Copyright (c) 2026 Flashpaper, LLC

import CoreLocation
import Foundation
import WeatherKit

/// A grid cell for a capture-hour lookup. Only the two cell indices go into
/// the file. Never use its center as the sender's map pin or for distance.
nonisolated struct WeatherArea: Equatable, Sendable {
    private let row: Int
    private let column: Int

    // One tenth of a degree north/south. Reduce the number of columns toward
    // the poles so cells stay roughly 11 km wide at higher latitudes too.
    private static func latitude(_ row: Int) -> Double {
        (Double(row) + 0.5) / 10 - 90
    }

    private static func columns(_ row: Int) -> Int {
        max(1, Int(3600 * cos(latitude(row) * .pi / 180)))
    }

    init?(location: CLLocation, now: Date = Date()) {
        let point = location.coordinate
        guard CLLocationCoordinate2DIsValid(point), location.horizontalAccuracy >= 0,
              abs(location.timestamp.timeIntervalSince(now)) <= 900 else { return nil }
        row = min(1799, Int((point.latitude + 90) * 10))
        let count = Self.columns(row)
        column = min(count - 1, Int((point.longitude + 180) * Double(count) / 360))
    }

    var encoded: String { "v1/\(row)/\(column)" }

    init?(encoded: String) {
        guard encoded.utf8.count <= 12 else { return nil }
        let parts = encoded.split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 3, parts[0] == "v1",
              let row = Int(parts[1]), (0 ..< 1800).contains(row),
              let column = Int(parts[2]), (0 ..< Self.columns(row)).contains(column) else { return nil }
        self.row = row
        self.column = column
    }

    var center: CLLocation {
        let longitude = (Double(column) + 0.5) * 360 / Double(Self.columns(row)) - 180
        return CLLocation(latitude: Self.latitude(row), longitude: longitude)
    }
}

/// Display-only data. Saved flashes can outlive WeatherKit's permitted cache lifetime.
struct FlashWeather {
    let temperature: Measurement<UnitTemperature>
    let condition: String
    let symbol: String

    static func load(area: WeatherArea, at capture: Date) async throws -> FlashWeather? {
        let service = WeatherService.shared
        guard capture.timeIntervalSinceNow <= 300 else { return nil }
        // WeatherKit hours can start on the half-hour or quarter-hour in UTC.
        // Select the interval that contains the shutter time, even across midnight.
        let query = WeatherQuery.hourly(startDate: capture.addingTimeInterval(-3600),
                                        endDate: capture.addingTimeInterval(3600))
        let hours = try await service.weather(for: area.center, including: query)
        try Task.checkCancellation()
        guard let hour = hours.first(where: { (0 ..< 3600).contains(capture.timeIntervalSince($0.date)) }) else {
            return nil
        }
        return FlashWeather(temperature: hour.temperature, condition: hour.condition.description,
                            symbol: hour.symbolName)
    }
}
