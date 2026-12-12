// EXIFProperties.swift
// Copyright (c) 2020 Tapsnap, LLC

import Foundation

nonisolated struct EXIFProperties: Codable, Equatable, Sendable {
    var address: String?
    var group: String?
    var author: String?
    var timestamp: TimeInterval?
    var avatarData: Data?
    var songTitle: String?
    var songArtist: String?
    var songId: String?
    var songCoverArt: Data?
}
