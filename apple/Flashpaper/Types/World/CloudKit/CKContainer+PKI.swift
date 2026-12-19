// CKContainer+PKI.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import CryptoKit
import ImageIO
import os
import UIKit

nonisolated extension CKContainer {
    static let currentCryptoProtocolVersion = 2
    static let currentKeyGeneration = 2
    static let legacyKeyMinGraceSeconds: TimeInterval = 14 * 86_400
    static let legacyKeyMaxGraceSeconds: TimeInterval = 30 * 86_400

    @MainActor private static let keyRefresh = RefreshCoordinator()

    /// Ensures the user's Curve25519 encryption and signing keypairs exist strictly in the local
    /// device-only Keychain and publishes only the public keys to CloudKit. Never uploads private keys.
    /// Existing pre-hardening keys are gracefully auto-rotated once while retaining the previous
    /// encryption key locally and advertising `previousSigning` during a 14-day transition window.
    @MainActor
    func bootstrapKeys(reset: Bool = false) async {
        await Self.keyRefresh.request(afterChange: reset) {
            await self.syncKeys(reset: reset)
        }.value
    }

    @concurrent
    private func syncKeys(reset: Bool) async {
        let store = GenericPasswordStore()

        do {
            let status = try await accountStatus()
            guard status == .available else { return }

            let creatorReference = try await currentUserReference()

            if reset {
                await PeerPush.shared.revokeAllForKeyReset()
                try? store.deleteKey(account: Constant.legacyPrivateEncryptionKey)
                UserDefaults.standard.removeObject(forKey: Constant.legacyEncryptionKeyRotatedAt)
                try await generateAndPublishNewKeys(creatorReference: creatorReference, store: store, previousSigning: nil)
                UserDefaults.standard.set(Self.currentKeyGeneration, forKey: Constant.pkiKeyGeneration)
                await purgeLegacyPrivateKeyRecords()
                await subscribeToInbox(forceRefresh: true)
                return
            }

            // 1. Private keys live strictly in the local device-only Keychain.
            let localPvEncryption: Curve25519.KeyAgreement.PrivateKey? = try? store.readKey(account: Constant.privateEncryptionKey)
            let localPvSigning: Curve25519.Signing.PrivateKey? = try? store.readKey(account: Constant.privateSigningKey)
            let keyGeneration = UserDefaults.standard.integer(forKey: Constant.pkiKeyGeneration)

            if let pvEncryption = localPvEncryption, let pvSigning = localPvSigning {
                // Graceful one-time auto-rotation off pre-hardening keys that may have been backed up in CloudKit.
                if keyGeneration < Self.currentKeyGeneration {
                    let newEncryption = Curve25519.KeyAgreement.PrivateKey()
                    let newSigning = Curve25519.Signing.PrivateKey()
                    // Publish the new public keys (with previousSigning grace) BEFORE switching local keys
                    // so an offline launch keeps operating seamlessly on existing keys until reachable.
                    try await replacePublicKeyRecords(
                        encryption: newEncryption.publicKey,
                        signing: newSigning.publicKey,
                        previousSigning: pvSigning.publicKey,
                        creatorReference: creatorReference
                    )
                    try store.storeKey(pvEncryption, account: Constant.legacyPrivateEncryptionKey)
                    UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: Constant.legacyEncryptionKeyRotatedAt)
                    try store.storeKey(newEncryption, account: Constant.privateEncryptionKey)
                    try store.storeKey(newEncryption.publicKey, account: Constant.publicEncryptionKey)
                    try store.storeKey(newSigning, account: Constant.privateSigningKey)
                    try store.storeKey(newSigning.publicKey, account: Constant.publicSigningKey)
                    UserDefaults.standard.set(Self.currentKeyGeneration, forKey: Constant.pkiKeyGeneration)
                    await purgeLegacyPrivateKeyRecords()
                    await PeerPush.shared.refresh()
                    return
                }

                // Already on hardened v2 keys: enforce ThisDeviceOnly protection and retire expired grace keys.
                try? store.storeKey(pvEncryption, account: Constant.privateEncryptionKey)
                try? store.storeKey(pvEncryption.publicKey, account: Constant.publicEncryptionKey)
                try? store.storeKey(pvSigning, account: Constant.privateSigningKey)
                try? store.storeKey(pvSigning.publicKey, account: Constant.publicSigningKey)

                var shouldClearPreviousSigning = false
                if (try? store.readKey(account: Constant.legacyPrivateEncryptionKey) as Curve25519.KeyAgreement.PrivateKey?) != nil {
                    let rotatedAt = UserDefaults.standard.double(forKey: Constant.legacyEncryptionKeyRotatedAt)
                    let age = rotatedAt > 0
                        ? WallClock.elapsed(since: rotatedAt, now: Date().timeIntervalSince1970)
                        : Self.legacyKeyMaxGraceSeconds
                    let hasLegacyPeers = await PeerPush.shared.hasLegacyPeers
                    if age >= Self.legacyKeyMaxGraceSeconds || (age >= Self.legacyKeyMinGraceSeconds && !hasLegacyPeers) {
                        await PeerPush.shared.revokeLegacyRoutes()
                        try? store.deleteKey(account: Constant.legacyPrivateEncryptionKey)
                        UserDefaults.standard.removeObject(forKey: Constant.legacyEncryptionKeyRotatedAt)
                        shouldClearPreviousSigning = true
                    }
                }

                try await ensurePublicKeyPublished(
                    encryption: pvEncryption.publicKey,
                    signing: pvSigning.publicKey,
                    creatorReference: creatorReference,
                    clearPreviousSigning: shouldClearPreviousSigning
                )
                await purgeLegacyPrivateKeyRecords()
                return
            }

            // 2. Fresh device install: generate device-local v2 keys and purge any legacy cloud private keys.
            try await generateAndPublishNewKeys(creatorReference: creatorReference, store: store, previousSigning: nil)
            UserDefaults.standard.set(Self.currentKeyGeneration, forKey: Constant.pkiKeyGeneration)
            await purgeLegacyPrivateKeyRecords()
        } catch {
            AppLogger.cryptoKit.error("Failed bootstrapping PKI keys: \(error.localizedDescription, privacy: .private)")
        }
    }

    func localEncryptionKey() async -> Curve25519.KeyAgreement.PrivateKey? {
        let store = GenericPasswordStore()
        if let key: Curve25519.KeyAgreement.PrivateKey = try? store.readKey(account: Constant.privateEncryptionKey) {
            return key
        }
        await bootstrapKeys(reset: false)
        return try? store.readKey(account: Constant.privateEncryptionKey)
    }

    /// Returns `true` while this device is within the rolling v1 -> v2 migration grace window
    /// (allowing decryption of in-flight messages encrypted to our pre-upgrade record before
    /// `cryptoVersion = 2` was visible to senders).
    var isWithinRollingUpgradeGrace: Bool {
        let rotatedAt = UserDefaults.standard.double(forKey: Constant.legacyEncryptionKeyRotatedAt)
        guard rotatedAt > 0 else { return false }
        return WallClock.elapsed(since: rotatedAt, now: Date().timeIntervalSince1970) < Self.legacyKeyMaxGraceSeconds
    }

    /// Returns active decryption keys `[current, legacy?]` so in-flight messages encrypted to a recently
    /// rotated key continue to open seamlessly during the 14-day grace period.
    func localDecryptionKeys() async -> [Curve25519.KeyAgreement.PrivateKey] {
        guard let current = await localEncryptionKey() else { return [] }
        let store = GenericPasswordStore()
        if let legacy: Curve25519.KeyAgreement.PrivateKey = try? store.readKey(account: Constant.legacyPrivateEncryptionKey) {
            let rotatedAt = UserDefaults.standard.double(forKey: Constant.legacyEncryptionKeyRotatedAt)
            if rotatedAt == 0 || WallClock.elapsed(since: rotatedAt, now: Date().timeIntervalSince1970) < Self.legacyKeyMaxGraceSeconds {
                return [current, legacy]
            }
        }
        return [current]
    }

    /// Decrypts a sealed message using the local private encryption key (or grace key) and writes it to the local inbox directory.
    /// - Returns: The local inbox file URL if decryption and saving succeeded, or `nil` otherwise.
    func decrypt(sealed message: SealedMessage,
                 publicKey signing: Curve25519.Signing.PublicKey,
                 creationDate: Date = Date(),
                 authenticating additionalData: Data = Data(),
                 allowLegacyUnboundFallback: Bool = false,
                 deduplicationID: String? = nil) async -> URL? {
        let keys = await localDecryptionKeys()
        guard !keys.isEmpty else {
            AppLogger.cryptoKit.error("Missing private encryption key; cannot decrypt message")
            return nil
        }

        let pki = PublicKeyCryptography()
        let aadCandidates: [Data] = (!additionalData.isEmpty && allowLegacyUnboundFallback)
            ? [additionalData, Data()]
            : [additionalData]

        for aad in aadCandidates {
            for privateKey in keys {
                if let decryptedData = try? pki.decrypt(message, using: privateKey, from: signing, authenticating: aad) {
                    do {
                        let fileExtension: FileExtension = Self.isImageData(decryptedData) ? .heic : .mov
                        let saveURL = if let deduplicationID {
                            URL.inboxSaveURL(deduplicationID: deduplicationID, fileExtension: fileExtension, date: creationDate)
                        } else {
                            URL.randomInboxSaveURL(fileExtension: fileExtension, date: creationDate)
                        }
                        try decryptedData.write(to: saveURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
                        return saveURL
                    } catch {
                        AppLogger.cryptoKit.error("Failed persisting decrypted message: \(error.localizedDescription, privacy: .private)")
                        return nil
                    }
                }
            }
        }
        AppLogger.cryptoKit.error("Failed decrypting sealed message with active or grace keys")
        return nil
    }

    static func isImageData(_ data: Data) -> Bool {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            return false
        }
        return CGImageSourceGetCount(source) > 0
    }

    // MARK: - Private

    private func generateAndPublishNewKeys(creatorReference: CKRecord.Reference,
                                           store: GenericPasswordStore,
                                           previousSigning: Curve25519.Signing.PublicKey?) async throws {
        let pvEncryption = Curve25519.KeyAgreement.PrivateKey()
        let pkEncryption = pvEncryption.publicKey

        let pvSigning = Curve25519.Signing.PrivateKey()
        let pkSigning = pvSigning.publicKey

        // Store private keys locally first; never upload private keys to CloudKit.
        try store.storeKey(pvEncryption, account: Constant.privateEncryptionKey)
        try store.storeKey(pkEncryption, account: Constant.publicEncryptionKey)
        try store.storeKey(pvSigning, account: Constant.privateSigningKey)
        try store.storeKey(pkSigning, account: Constant.publicSigningKey)

        try await replacePublicKeyRecords(
            encryption: pkEncryption,
            signing: pkSigning,
            previousSigning: previousSigning,
            creatorReference: creatorReference
        )
    }

    /// Removes any legacy plaintext PrivateKey records previously uploaded to CloudKit privateCloudDatabase.
    private func purgeLegacyPrivateKeyRecords() async {
        var idsToDelete = [CKRecord.ID]()
        if (try? await fetchRecordIfExists(for: Self.privateKeyRecordID, in: privateCloudDatabase)) != nil {
            idsToDelete.append(Self.privateKeyRecordID)
        }
        do {
            let query = CKQuery(recordType: .privateKey, predicate: NSPredicate(value: true))
            let legacy = try await fetchAllRecords(matching: query, in: privateCloudDatabase)
            idsToDelete.append(contentsOf: legacy.map(\.recordID))
        } catch where Self.isMissingSchemaOrIndexError(error) {
            // Fresh schema has no legacy PrivateKey records.
        } catch {
            AppLogger.cloudKit.notice("Legacy PrivateKey cleanup query skipped")
        }
        let unique = Array(Set(idsToDelete))
        guard !unique.isEmpty else { return }
        _ = try? await privateCloudDatabase.modifyRecords(saving: [], deleting: unique, atomically: false)
    }

    private func replacePublicKeyRecords(encryption: Curve25519.KeyAgreement.PublicKey,
                                         signing: Curve25519.Signing.PublicKey,
                                         previousSigning: Curve25519.Signing.PublicKey? = nil,
                                         creatorReference: CKRecord.Reference) async throws {
        do {
            try await savePublicKeyRecord(
                encryption: encryption,
                signing: signing,
                previousSigning: previousSigning,
                creatorReference: creatorReference,
                includeExtendedFields: true
            )
        } catch where Self.isProductionSchemaFieldError(error) {
            // CloudKit Production disables JIT schema creation. If `cryptoVersion` / `previousSigning`
            // have not yet been deployed to Production in CloudKit Dashboard, fall back cleanly to the
            // core deployed PublicKey fields so key publishing and rotation never fail.
            AppLogger.cloudKit.notice("PublicKey extended fields not deployed in CloudKit schema yet; saving core PublicKey fields")
            try await savePublicKeyRecord(
                encryption: encryption,
                signing: signing,
                previousSigning: nil,
                creatorReference: creatorReference,
                includeExtendedFields: false
            )
        }
    }

    private func savePublicKeyRecord(encryption: Curve25519.KeyAgreement.PublicKey,
                                     signing: Curve25519.Signing.PublicKey,
                                     previousSigning: Curve25519.Signing.PublicKey?,
                                     creatorReference: CKRecord.Reference,
                                     includeExtendedFields: Bool) async throws {
        let recordID = Self.publicKeyRecordID(for: creatorReference.recordID)
        let record = CKRecord(recordType: .publicKey, recordID: recordID)
        record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        record[CryptoKey.encryption] = encryption.rawRepresentation
        record[CryptoKey.signing] = signing.rawRepresentation
        record[CryptoKey.creator] = creatorReference
        if includeExtendedFields {
            record[CryptoKey.cryptoVersion] = NSNumber(value: Self.currentCryptoProtocolVersion)
            if let previousSigning {
                record[CryptoKey.previousSigning] = previousSigning.rawRepresentation
            }
        }

        let result = try await publicCloudDatabase.modifyRecords(
            saving: [record],
            deleting: [],
            savePolicy: .allKeys,
            atomically: false
        )
        if case let .failure(error) = result.saveResults[recordID] {
            throw error
        }
    }

    private func ensurePublicKeyPublished(encryption: Curve25519.KeyAgreement.PublicKey,
                                          signing: Curve25519.Signing.PublicKey,
                                          creatorReference: CKRecord.Reference,
                                          clearPreviousSigning: Bool = false) async throws {
        let recordID = Self.publicKeyRecordID(for: creatorReference.recordID)
        if let existing = try await fetchRecordIfExists(for: recordID, in: publicCloudDatabase),
           (existing[CryptoKey.encryption] as? Data) == encryption.rawRepresentation,
           (existing[CryptoKey.signing] as? Data) == signing.rawRepresentation {
            var needsCoreSave = false
            var needsExtendedSave = false
            if (existing[CryptoKey.videoEnvelopeVersion] as? NSNumber)?.intValue != VideoEnvelope.version {
                existing[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
                needsCoreSave = true
            }
            if (existing[CryptoKey.cryptoVersion] as? NSNumber)?.intValue != Self.currentCryptoProtocolVersion {
                existing[CryptoKey.cryptoVersion] = NSNumber(value: Self.currentCryptoProtocolVersion)
                needsExtendedSave = true
            }
            if clearPreviousSigning && existing[CryptoKey.previousSigning] != nil {
                existing[CryptoKey.previousSigning] = nil
                needsExtendedSave = true
            }
            if needsCoreSave || needsExtendedSave {
                do {
                    // Preserve the change tag so an upgrade cannot overwrite a concurrent key rotation.
                    _ = try await publicCloudDatabase.save(existing)
                } catch where needsExtendedSave && Self.isProductionSchemaFieldError(error) {
                    if needsCoreSave {
                        try await savePublicKeyRecord(
                            encryption: encryption,
                            signing: signing,
                            previousSigning: nil,
                            creatorReference: creatorReference,
                            includeExtendedFields: false
                        )
                    }
                }
            }
            return
        }

        try await replacePublicKeyRecords(
            encryption: encryption,
            signing: signing,
            previousSigning: nil,
            creatorReference: creatorReference
        )
    }
}
