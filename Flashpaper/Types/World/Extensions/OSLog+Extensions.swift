// OSLog+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation
import os

nonisolated enum AppLogger {
    private static let subsystem = Bundle.main.bundleIdentifier ?? "com.joeblau.flashpaper"

    static let avFoundation = Logger(subsystem: subsystem, category: "AVFoundation")
    static let cloudKit = Logger(subsystem: subsystem, category: "CloudKit")
    static let coreLocation = Logger(subsystem: subsystem, category: "CoreLocation")
    static let cryptoKit = Logger(subsystem: subsystem, category: "CryptoKit")
    static let fileManager = Logger(subsystem: subsystem, category: "FileManager")
    static let storeKit = Logger(subsystem: subsystem, category: "StoreKit")
    static let userNotification = Logger(subsystem: subsystem, category: "UserNotification")
    static let photoLibrary = Logger(subsystem: subsystem, category: "PhotoLibrary")
    static let pairing = Logger(subsystem: subsystem, category: "ProximityPairing")
}
