// CloudKitKeys.swift
// Copyright (c) 2020 Tapsnap, LLC

import Foundation

nonisolated enum UserAliasKey: String, Sendable {
    case name
    case avatar
    case creator
}

nonisolated enum GroupKey: String, Sendable {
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
}

nonisolated enum CryptoKey: String, Sendable {
    case encryption
    case signing
    case creator
}
