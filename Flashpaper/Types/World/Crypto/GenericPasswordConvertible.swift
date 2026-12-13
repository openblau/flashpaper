// GenericPasswordConvertible.swift
// Copyright (c) 2020 Flashpaper, LLC

import CryptoKit
import Foundation

/// The interface needed for Keychain generic password key conversion.
nonisolated protocol GenericPasswordConvertible {
    /// Creates a key from a raw representation.
    init<D>(rawRepresentation data: D) throws where D: ContiguousBytes

    /// A raw representation of the key.
    var rawRepresentation: Data { get }
}

nonisolated extension GenericPasswordConvertible {
    /// A redacted string version of the key for diagnostics.
    /// IMPORTANT: Never log the actual key data.
    var keyByteDescription: String {
        rawRepresentation.withUnsafeBytes { bytes in
            L10n.keyByteCount(bytes.count)
        }
    }
}

// Declare that Curve25519 keys are generic password convertible.
extension Curve25519.KeyAgreement.PrivateKey: GenericPasswordConvertible {}
extension Curve25519.KeyAgreement.PublicKey: GenericPasswordConvertible {}
extension Curve25519.Signing.PrivateKey: GenericPasswordConvertible {}
extension Curve25519.Signing.PublicKey: GenericPasswordConvertible {}

// Ensure that SymmetricKey is generic password convertible.
extension SymmetricKey: GenericPasswordConvertible {
    nonisolated init<D>(rawRepresentation data: D) throws where D: ContiguousBytes {
        self.init(data: data)
    }

    nonisolated var rawRepresentation: Data {
        dataRepresentation
    }
}

// Ensure that Secure Enclave keys are generic password convertible.
extension SecureEnclave.P256.KeyAgreement.PrivateKey: GenericPasswordConvertible {
    nonisolated init<D>(rawRepresentation data: D) throws where D: ContiguousBytes {
        try self.init(dataRepresentation: data.dataRepresentation)
    }

    nonisolated var rawRepresentation: Data {
        dataRepresentation
    }
}

extension SecureEnclave.P256.Signing.PrivateKey: GenericPasswordConvertible {
    nonisolated init<D>(rawRepresentation data: D) throws where D: ContiguousBytes {
        try self.init(dataRepresentation: data.dataRepresentation)
    }

    nonisolated var rawRepresentation: Data {
        dataRepresentation
    }
}

nonisolated extension ContiguousBytes {
    /// Safely copies contiguous bytes into an owned `Data` value.
    var dataRepresentation: Data {
        withUnsafeBytes { Data($0) }
    }
}
