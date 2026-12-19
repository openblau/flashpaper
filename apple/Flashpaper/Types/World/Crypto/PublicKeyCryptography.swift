// PublicKeyCryptography.swift
// Copyright (c) 2020 Flashpaper, LLC

import CryptoKit
import Foundation

nonisolated struct PublicKeyCryptography: Sendable {
    private let protocolSalt: Data

    init(protocolSalt: Data = Data("Working on the weekend as usual, way off in the deepend as usual".utf8)) {
        self.protocolSalt = protocolSalt
    }

    enum DecryptionErrors: Error, Equatable, Sendable {
        case authenticationError
        case invalidCiphertext
    }

    private static let aadSignatureDomain = Data("Flashpaper/aad/v2".utf8)

    /// Generates an ephemeral key agreement key, derives a shared symmetric key via HKDF-SHA256,
    /// seals the payload with ChaCha20-Poly1305 (binding optional AAD), and signs the ciphertext + context.
    func encrypt(_ data: Data,
                 to theirEncryptionKey: Curve25519.KeyAgreement.PublicKey,
                 signedBy ourSigningKey: Curve25519.Signing.PrivateKey,
                 authenticating additionalData: Data = Data()) throws -> SealedMessage {
        let ephemeralKey = Curve25519.KeyAgreement.PrivateKey()
        let ephemeralPublicKey = ephemeralKey.publicKey.rawRepresentation

        let sharedSecret = try ephemeralKey.sharedSecretFromKeyAgreement(with: theirEncryptionKey)

        let symmetricKey = sharedSecret.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: protocolSalt,
            sharedInfo: ephemeralPublicKey +
                theirEncryptionKey.rawRepresentation +
                ourSigningKey.publicKey.rawRepresentation,
            outputByteCount: 32
        )

        let ciphertext = try (additionalData.isEmpty
            ? ChaChaPoly.seal(data, using: symmetricKey)
            : ChaChaPoly.seal(data, using: symmetricKey, authenticating: additionalData)).combined
        let signedPayload: Data = if additionalData.isEmpty {
            ciphertext + ephemeralPublicKey + theirEncryptionKey.rawRepresentation
        } else {
            Self.aadSignatureDomain + protocolSalt + additionalData +
                ciphertext + ephemeralPublicKey + theirEncryptionKey.rawRepresentation
        }
        let signature = try ourSigningKey.signature(for: signedPayload)

        return SealedMessage(
            ephemeralPublicKeyData: ephemeralPublicKey,
            ciphertextData: ciphertext,
            signatureData: signature
        )
    }

    /// Verifies the sender's Ed25519 signature, derives the shared symmetric key using the ephemeral
    /// public key and our private key agreement key, and opens the ChaCha20-Poly1305 sealed box.
    func decrypt(_ sealedMessage: SealedMessage,
                 using ourKeyEncryptionKey: Curve25519.KeyAgreement.PrivateKey,
                 from theirSigningKey: Curve25519.Signing.PublicKey,
                 authenticating additionalData: Data = Data()) throws -> Data {
        let authenticatedData: Data = if additionalData.isEmpty {
            sealedMessage.ciphertextData +
                sealedMessage.ephemeralPublicKeyData +
                ourKeyEncryptionKey.publicKey.rawRepresentation
        } else {
            Self.aadSignatureDomain + protocolSalt + additionalData +
                sealedMessage.ciphertextData +
                sealedMessage.ephemeralPublicKeyData +
                ourKeyEncryptionKey.publicKey.rawRepresentation
        }

        guard theirSigningKey.isValidSignature(sealedMessage.signatureData, for: authenticatedData) else {
            throw DecryptionErrors.authenticationError
        }

        let ephemeralKey = try Curve25519.KeyAgreement.PublicKey(
            rawRepresentation: sealedMessage.ephemeralPublicKeyData
        )
        let sharedSecret = try ourKeyEncryptionKey.sharedSecretFromKeyAgreement(with: ephemeralKey)

        let symmetricKey = sharedSecret.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: protocolSalt,
            sharedInfo: ephemeralKey.rawRepresentation +
                ourKeyEncryptionKey.publicKey.rawRepresentation +
                theirSigningKey.rawRepresentation,
            outputByteCount: 32
        )

        let sealedBox: ChaChaPoly.SealedBox
        do {
            sealedBox = try ChaChaPoly.SealedBox(combined: sealedMessage.ciphertextData)
        } catch {
            throw DecryptionErrors.invalidCiphertext
        }

        return try additionalData.isEmpty
            ? ChaChaPoly.open(sealedBox, using: symmetricKey)
            : ChaChaPoly.open(sealedBox, using: symmetricKey, authenticating: additionalData)
    }
}
