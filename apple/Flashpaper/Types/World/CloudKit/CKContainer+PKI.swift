// CKContainer+PKI.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import CryptoKit
import ImageIO
import os
import UIKit

nonisolated extension CKContainer {
    @MainActor private static let keyRefresh = RefreshCoordinator()

    /// Ensures the user's Curve25519 encryption and signing keypairs exist in Keychain and are synced with CloudKit.
    /// - Parameter reset: When `true`, generates brand-new keypairs and replaces both private and public CloudKit key records.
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
                try await generateAndPublishNewKeys(creatorReference: creatorReference, store: store)
                await subscribeToInbox(forceRefresh: true)
                return
            }

            // 1. Check local Keychain first.
            let localPvEncryption: Curve25519.KeyAgreement.PrivateKey? = try? store.readKey(account: Constant.privateEncryptionKey)
            let localPvSigning: Curve25519.Signing.PrivateKey? = try? store.readKey(account: Constant.privateSigningKey)

            if let pvEncryption = localPvEncryption, let pvSigning = localPvSigning {
                // Keep derived public keys cached in Keychain and ensure public CloudKit record is published.
                try? store.storeKey(pvEncryption.publicKey, account: Constant.publicEncryptionKey)
                try? store.storeKey(pvSigning.publicKey, account: Constant.publicSigningKey)
                try await ensurePublicKeyPublished(
                    encryption: pvEncryption.publicKey,
                    signing: pvSigning.publicKey,
                    creatorReference: creatorReference
                )
                return
            }

            // 2. Restore existing private keys from the user's private CloudKit database (supports multi-device iCloud sync).
            var existingPrivateRecord = try await fetchRecordIfExists(for: Self.privateKeyRecordID, in: privateCloudDatabase)

            if existingPrivateRecord == nil {
                do {
                    let privateQuery = CKQuery(recordType: .privateKey, predicate: NSPredicate(value: true))
                    existingPrivateRecord = try await fetchAllRecords(matching: privateQuery, in: privateCloudDatabase)
                        .sorted { ($0.modificationDate ?? .distantPast) > ($1.modificationDate ?? .distantPast) }
                        .first
                } catch where Self.isMissingSchemaOrIndexError(error) {
                    AppLogger.cloudKit.notice("Skipping legacy PrivateKey query on fresh/unindexed schema: \(error.localizedDescription, privacy: .public)")
                }
            }

            if let latestPrivate = existingPrivateRecord,
               let encData = latestPrivate[CryptoKey.encryption] as? Data,
               let sigData = latestPrivate[CryptoKey.signing] as? Data,
               let pvEncryption = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: encData),
               let pvSigning = try? Curve25519.Signing.PrivateKey(rawRepresentation: sigData) {
                try store.storeKey(pvEncryption, account: Constant.privateEncryptionKey)
                try store.storeKey(pvEncryption.publicKey, account: Constant.publicEncryptionKey)
                try store.storeKey(pvSigning, account: Constant.privateSigningKey)
                try store.storeKey(pvSigning.publicKey, account: Constant.publicSigningKey)

                try await ensurePublicKeyPublished(
                    encryption: pvEncryption.publicKey,
                    signing: pvSigning.publicKey,
                    creatorReference: creatorReference
                )
                return
            }

            // 3. No keys exist anywhere yet; generate and publish a fresh set.
            try await generateAndPublishNewKeys(creatorReference: creatorReference, store: store)
        } catch {
            AppLogger.cryptoKit.error("Failed bootstrapping PKI keys: \(error.localizedDescription, privacy: .public)")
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

    /// Decrypts a sealed message using the local private encryption key and writes it to the local inbox directory.
    /// - Returns: The local inbox file URL if decryption and saving succeeded, or `nil` otherwise.
    func decrypt(sealed message: SealedMessage,
                 publicKey signing: Curve25519.Signing.PublicKey,
                 creationDate: Date = Date()) async -> URL? {
        guard let privateKey = await localEncryptionKey() else {
            AppLogger.cryptoKit.error("Missing private encryption key; cannot decrypt message")
            return nil
        }

        do {
            let pki = PublicKeyCryptography()
            let decryptedData = try pki.decrypt(message, using: privateKey, from: signing)
            let fileExtension: FileExtension = Self.isImageData(decryptedData) ? .heic : .mov
            let saveURL = URL.randomInboxSaveURL(fileExtension: fileExtension, date: creationDate)
            try decryptedData.write(to: saveURL, options: .atomic)
            return saveURL
        } catch {
            AppLogger.cryptoKit.error("Failed decrypting sealed message: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    static func isImageData(_ data: Data) -> Bool {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            return false
        }
        return CGImageSourceGetCount(source) > 0
    }

    // MARK: - Private

    private func generateAndPublishNewKeys(creatorReference: CKRecord.Reference,
                                           store: GenericPasswordStore) async throws {
        let pvEncryption = Curve25519.KeyAgreement.PrivateKey()
        let pkEncryption = pvEncryption.publicKey

        let pvSigning = Curve25519.Signing.PrivateKey()
        let pkSigning = pvSigning.publicKey

        try await replacePrivateKeyRecords(encryption: pvEncryption, signing: pvSigning, creatorReference: creatorReference)
        try await replacePublicKeyRecords(encryption: pkEncryption, signing: pkSigning, creatorReference: creatorReference)

        try store.storeKey(pvEncryption, account: Constant.privateEncryptionKey)
        try store.storeKey(pkEncryption, account: Constant.publicEncryptionKey)
        try store.storeKey(pvSigning, account: Constant.privateSigningKey)
        try store.storeKey(pkSigning, account: Constant.publicSigningKey)
    }

    private func replacePrivateKeyRecords(encryption: Curve25519.KeyAgreement.PrivateKey,
                                          signing: Curve25519.Signing.PrivateKey,
                                          creatorReference: CKRecord.Reference) async throws {
        let recordID = Self.privateKeyRecordID
        let record = CKRecord(recordType: .privateKey, recordID: recordID)
        record[CryptoKey.encryption] = encryption.rawRepresentation
        record[CryptoKey.signing] = signing.rawRepresentation
        record[CryptoKey.creator] = creatorReference

        let result = try await privateCloudDatabase.modifyRecords(
            saving: [record],
            deleting: [],
            savePolicy: .allKeys,
            atomically: false
        )
        if case let .failure(error) = result.saveResults[recordID] {
            throw error
        }
    }

    private func replacePublicKeyRecords(encryption: Curve25519.KeyAgreement.PublicKey,
                                         signing: Curve25519.Signing.PublicKey,
                                         creatorReference: CKRecord.Reference) async throws {
        let recordID = Self.publicKeyRecordID(for: creatorReference.recordID)
        let record = CKRecord(recordType: .publicKey, recordID: recordID)
        record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        record[CryptoKey.encryption] = encryption.rawRepresentation
        record[CryptoKey.signing] = signing.rawRepresentation
        record[CryptoKey.creator] = creatorReference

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
                                          creatorReference: CKRecord.Reference) async throws {
        let recordID = Self.publicKeyRecordID(for: creatorReference.recordID)
        if let existing = try await fetchRecordIfExists(for: recordID, in: publicCloudDatabase),
           (existing[CryptoKey.encryption] as? Data) == encryption.rawRepresentation,
           (existing[CryptoKey.signing] as? Data) == signing.rawRepresentation {
            if (existing[CryptoKey.videoEnvelopeVersion] as? NSNumber)?.intValue != VideoEnvelope.version {
                // Preserve the change tag so an upgrade cannot overwrite a concurrent key rotation.
                existing[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
                _ = try await publicCloudDatabase.save(existing)
            }
            return
        }

        try await replacePublicKeyRecords(encryption: encryption, signing: signing, creatorReference: creatorReference)
    }
}
