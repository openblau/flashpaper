// Aliases.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation

nonisolated struct SealedMessage: Codable, Sendable, Equatable {
    let ephemeralPublicKeyData: Data
    let ciphertextData: Data
    let signatureData: Data
}

nonisolated struct SealedURL: Sendable, Equatable {
    let ephemeralPublicKeyURL: URL
    let ciphertextURL: URL
    let signatureURL: URL
}
