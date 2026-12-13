// EXIFProperties.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation

nonisolated struct EXIFProperties: Codable, Equatable, Sendable {
    var address: String?
    var group: String?
    var author: String?
    var timestamp: TimeInterval?
    var avatarData: Data?
    var activity: String?
    var weatherArea: String?
}
