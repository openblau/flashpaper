// CloudKitKeys.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation

nonisolated enum UserAliasKey: String, Sendable {
    case name
    case avatar
    case creator
}

nonisolated enum GroupKey: String, CaseIterable, Sendable {
    case name
    case avatar
    case userCount
    case creator
}

nonisolated enum MessageKey: String, Sendable {
    case media
    case ciphertext
    case signature
    case senderSigningKey
    case recipient
    case recipientRecordName
    case notification
    case videoManifest
    case manifestSignature
    case videoReference
}

nonisolated enum CryptoKey: String, Sendable {
    case videoEnvelopeVersion
    case cryptoVersion
    case encryption
    case signing
    case previousSigning
    case creator
}
