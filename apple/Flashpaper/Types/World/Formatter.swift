// Formatter.swift
// Copyright (c) 2020 Flashpaper, LLC

import Contacts
import Foundation
import MapKit

struct Formatter {
    let distance: MKDistanceFormatter = {
        let f = MKDistanceFormatter()
        f.unitStyle = .abbreviated
        return f
    }()

    let timeAgo: RelativeDateTimeFormatter = {
        RelativeDateTimeFormatter()
    }()

    let progress: DateComponentsFormatter = {
        let f = DateComponentsFormatter()
        f.allowedUnits = [.hour, .minute, .second]
        f.unitsStyle = .full
        return f
    }()

    let personName: PersonNameComponentsFormatter = {
        PersonNameComponentsFormatter()
    }()

    nonisolated static func exifDateString(from date: Date) -> String {
        let f = makeEXIFDateFormatter()
        return f.string(from: date)
    }

    nonisolated static func dateFromEXIFString(_ string: String) -> Date? {
        let f = makeEXIFDateFormatter()
        return f.date(from: string)
    }

    nonisolated static func iso8601String(from date: Date) -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        f.timeZone = TimeZone(secondsFromGMT: 0)
        return f.string(from: date)
    }

    nonisolated static func dateFromISO8601OrTimestamp(_ string: String) -> Date? {
        let trimmed = string.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        let fractional = ISO8601DateFormatter()
        fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = fractional.date(from: trimmed) {
            return date
        }

        let standard = ISO8601DateFormatter()
        standard.formatOptions = [.withInternetDateTime]
        if let date = standard.date(from: trimmed) {
            return date
        }

        if let exifDate = dateFromEXIFString(trimmed) {
            return exifDate
        }

        if let interval = TimeInterval(trimmed), interval.isFinite, interval > 0 {
            return Date(timeIntervalSince1970: interval)
        }

        return nil
    }

    nonisolated private static func makeEXIFDateFormatter() -> DateFormatter {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.calendar = Calendar(identifier: .gregorian)
        f.timeZone = TimeZone(secondsFromGMT: 0)
        f.dateFormat = "yyyy:MM:dd HH:mm:ss"
        return f
    }
}

extension CNPostalAddress {
    var streetCity: String {
        "\(street.trimmingCharacters(in: CharacterSet.letters.inverted)), \(city)"
    }
}
