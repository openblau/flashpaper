// CKContainer+PKI.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import CryptoKit
import ImageIO
import os
import UIKit

nonisolated struct IdentityKeySet: Equatable, Sendable {
    let encryption: Curve25519.KeyAgreement.PrivateKey
    let signing: Curve25519.Signing.PrivateKey

    init() {
        encryption = Curve25519.KeyAgreement.PrivateKey()
        signing = Curve25519.Signing.PrivateKey()
    }

    init(encryption: Curve25519.KeyAgreement.PrivateKey, signing: Curve25519.Signing.PrivateKey) {
        self.encryption = encryption
        self.signing = signing
    }

    var publicEncryption: Curve25519.KeyAgreement.PublicKey { encryption.publicKey }
    var publicSigning: Curve25519.Signing.PublicKey { signing.publicKey }

    func matches(encryption: Data, signing: Data) -> Bool {
        publicEncryption.rawRepresentation == encryption && publicSigning.rawRepresentation == signing
    }

    static func load(from store: IdentityKeyStore, update: UUID? = nil) throws -> IdentityKeySet? {
        let encryption: Curve25519.KeyAgreement.PrivateKey? = if let update {
            try store.readStagedKey(Constant.privateEncryptionKey, update: update)
        } else {
            try store.readKey(Constant.privateEncryptionKey)
        }
        let signing: Curve25519.Signing.PrivateKey? = if let update {
            try store.readStagedKey(Constant.privateSigningKey, update: update)
        } else {
            try store.readKey(Constant.privateSigningKey)
        }
        if encryption == nil, signing == nil { return nil }
        guard let encryption, let signing else { throw CloudKitSyncError.incompleteLocalIdentity }
        return IdentityKeySet(encryption: encryption, signing: signing)
    }

    func stage(in store: IdentityKeyStore, update: UUID) async throws {
        try store.storeStagedKey(encryption, base: Constant.privateEncryptionKey, update: update)
        try store.storeStagedKey(publicEncryption, base: Constant.publicEncryptionKey, update: update)
        try store.storeStagedKey(signing, base: Constant.privateSigningKey, update: update)
        try store.storeStagedKey(publicSigning, base: Constant.publicSigningKey, update: update)
        guard try IdentityKeySet.load(from: store, update: update) == self else {
            throw CloudKitSyncError.identityPublicationMismatch
        }
    }

    func repairCachedPublicKeys(in store: IdentityKeyStore) throws {
        try store.storeKey(publicEncryption, base: Constant.publicEncryptionKey)
        try store.storeKey(publicSigning, base: Constant.publicSigningKey)
        let encryption: Curve25519.KeyAgreement.PublicKey? = try store.readKey(Constant.publicEncryptionKey)
        let signing: Curve25519.Signing.PublicKey? = try store.readKey(Constant.publicSigningKey)
        guard encryption?.rawRepresentation == publicEncryption.rawRepresentation,
              signing?.rawRepresentation == publicSigning.rawRepresentation else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
    }

    static func == (lhs: IdentityKeySet, rhs: IdentityKeySet) -> Bool {
        lhs.encryption.rawRepresentation == rhs.encryption.rawRepresentation &&
            lhs.signing.rawRepresentation == rhs.signing.rawRepresentation
    }
}

nonisolated struct IdentityUpdateJournal: Codable, Equatable, Sendable {
    let id: UUID
    let encryption: Data
    let signing: Data
    let previousSigning: Data?
    let generation: Int
    let rotatedAt: TimeInterval?
    let reset: Bool

    init(keys: IdentityKeySet, previousSigning: Curve25519.Signing.PublicKey?,
         generation: Int, rotatedAt: TimeInterval?, reset: Bool, id: UUID = UUID()) {
        self.id = id
        encryption = keys.publicEncryption.rawRepresentation
        signing = keys.publicSigning.rawRepresentation
        self.previousSigning = previousSigning?.rawRepresentation
        self.generation = generation
        self.rotatedAt = rotatedAt
        self.reset = reset
    }

    var encryptionKey: Curve25519.KeyAgreement.PublicKey? {
        try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: encryption)
    }

    var signingKey: Curve25519.Signing.PublicKey? {
        try? Curve25519.Signing.PublicKey(rawRepresentation: signing)
    }

    var previousSigningKey: Curve25519.Signing.PublicKey? {
        guard let previousSigning else { return nil }
        return try? Curve25519.Signing.PublicKey(rawRepresentation: previousSigning)
    }
}

nonisolated enum IdentityRemoteReconciliation {
    static func canResume(_ journal: IdentityUpdateJournal, encryption: Data?, signing: Data?) -> Bool {
        guard let encryption, let signing else { return true }
        return encryption == journal.encryption && signing == journal.signing
    }

    static func matches(localEncryption: Data, localSigning: Data, encryption: Data?, signing: Data?) -> Bool {
        guard let encryption, let signing else { return false }
        return localEncryption == encryption && localSigning == signing
    }
}

nonisolated enum LegacyKeyGrace {
    static func shouldRetire(rotatedAt: TimeInterval, hasLegacyPeers: Bool, now: TimeInterval,
                             minimum: TimeInterval, maximum: TimeInterval) -> Bool {
        guard rotatedAt > 0 else { return false }
        let age = WallClock.elapsed(since: rotatedAt, now: now)
        return age >= maximum || (age >= minimum && !hasLegacyPeers)
    }

    static func includesLegacyKey(rotatedAt: TimeInterval, now: TimeInterval, maximum: TimeInterval) -> Bool {
        rotatedAt == 0 || WallClock.elapsed(since: rotatedAt, now: now) < maximum
    }
}

nonisolated extension CKContainer {
    static let currentCryptoProtocolVersion = 2
    static let currentKeyGeneration = 2
    static let legacyKeyMinGraceSeconds: TimeInterval = 14 * 86_400
    static let legacyKeyMaxGraceSeconds: TimeInterval = 30 * 86_400
    private static let identityJournalKey = "identity_update_journal_v1"

    @MainActor private static let keyRefresh = RefreshCoordinator()

    @MainActor
    func bootstrapKeys(reset: Bool = false) async {
        await Self.keyRefresh.request(afterChange: reset) {
            await self.syncKeys(reset: reset)
        }.value
        if reset { await subscribeToInbox(forceRefresh: true) }
    }

    @concurrent
    private func syncKeys(reset: Bool) async {
        do {
            let status = try await accountStatus()
            guard status == .available else { return }

            let userID = try await userRecordID()
            guard userID.recordName == AccountScope.current()?.recordName else {
                throw CloudKitSyncError.remoteIdentityChanged
            }
            let creatorReference = CKRecord.Reference(recordID: userID, action: .none)
            let store = IdentityKeyStore(recordName: userID.recordName)
            guard let store else { throw CloudKitSyncError.missingUserRecordID }
            try store.migrateLegacyStorage()

            if reset {
                try await resetKeys(creatorReference: creatorReference, store: store)
                return
            }
            if try await recoverIdentityUpdate(creatorReference: creatorReference, store: store) {
                await purgeLegacyPrivateKeyRecords()
                await PeerPush.shared.refresh()
                return
            }

            if let local = try IdentityKeySet.load(from: store) {
                try local.repairCachedPublicKeys(in: store)
                if store.keyGeneration < Self.currentKeyGeneration {
                    let keys = IdentityKeySet()
                    let rotatedAt = Date().timeIntervalSince1970
                    let journal = IdentityUpdateJournal(
                        keys: keys,
                        previousSigning: local.publicSigning,
                        generation: Self.currentKeyGeneration,
                        rotatedAt: rotatedAt,
                        reset: false
                    )
                    try store.storeKey(local.encryption, base: Constant.legacyPrivateEncryptionKey)
                    try await performIdentityUpdate(journal, keys: keys, creatorReference: creatorReference, store: store)
                    await purgeLegacyPrivateKeyRecords()
                    await PeerPush.shared.refresh()
                    return
                }

                var rotatedAt = store.rotatedAt
                let legacy: Curve25519.KeyAgreement.PrivateKey? = try store.readKey(Constant.legacyPrivateEncryptionKey)
                if legacy != nil, rotatedAt <= 0 {
                    rotatedAt = Date().timeIntervalSince1970
                    store.setRotatedAt(rotatedAt)
                }
                let hasLegacyPeers = legacy == nil ? false : await PeerPush.shared.hasLegacyPeers
                let retire = LegacyKeyGrace.shouldRetire(
                    rotatedAt: rotatedAt,
                    hasLegacyPeers: hasLegacyPeers,
                    now: Date().timeIntervalSince1970,
                    minimum: Self.legacyKeyMinGraceSeconds,
                    maximum: Self.legacyKeyMaxGraceSeconds
                )
                try await ensurePublicKeyPublished(
                    encryption: local.publicEncryption,
                    signing: local.publicSigning,
                    creatorReference: creatorReference,
                    clearPreviousSigning: retire
                )
                if retire {
                    if legacy != nil { await PeerPush.shared.revokeLegacyRoutes() }
                    try store.deleteKey(Constant.legacyPrivateEncryptionKey)
                    store.setRotatedAt(nil)
                }
                await purgeLegacyPrivateKeyRecords()
                return
            }

            let existing = try await fetchOwnedPublicKeyRecord(for: userID)
            let previous = (existing?[CryptoKey.signing] as? Data).flatMap {
                try? Curve25519.Signing.PublicKey(rawRepresentation: $0)
            }
            let keys = IdentityKeySet()
            let journal = IdentityUpdateJournal(
                keys: keys,
                previousSigning: previous,
                generation: Self.currentKeyGeneration,
                rotatedAt: previous == nil ? nil : Date().timeIntervalSince1970,
                reset: false
            )
            try await performIdentityUpdate(journal, keys: keys, creatorReference: creatorReference, store: store)
            await purgeLegacyPrivateKeyRecords()
        } catch {
            AppLogger.cryptoKit.error("Failed bootstrapping PKI keys: \(error.localizedDescription, privacy: .private)")
        }
    }

    private func resetKeys(creatorReference: CKRecord.Reference, store: IdentityKeyStore) async throws {
        let oldKeys = try IdentityKeySet.load(from: store)
        let legacy: Curve25519.KeyAgreement.PrivateKey? = try store.readKey(Constant.legacyPrivateEncryptionKey)
        if let journal = Self.readIdentityJournal(store: store) {
            Self.clearStagedKeys(journal, store: store)
        }
        Self.saveIdentityJournal(nil, store: store)

        let keys = IdentityKeySet()
        let journal = IdentityUpdateJournal(
            keys: keys,
            previousSigning: nil,
            generation: Self.currentKeyGeneration,
            rotatedAt: nil,
            reset: true
        )
        try await performIdentityUpdate(journal, keys: keys, creatorReference: creatorReference, store: store)
        try store.deleteKey(Constant.legacyPrivateEncryptionKey)
        store.setRotatedAt(nil)
        var oldIdentities = oldKeys.map { [$0.encryption] } ?? []
        if let legacy, legacy.rawRepresentation != oldKeys?.encryption.rawRepresentation {
            oldIdentities.append(legacy)
        }
        await PeerPush.shared.revokeAllForKeyReset(using: oldIdentities)
        await purgeLegacyPrivateKeyRecords()
        await PeerPush.shared.refresh()
    }

    private func performIdentityUpdate(_ journal: IdentityUpdateJournal, keys: IdentityKeySet,
                                       creatorReference: CKRecord.Reference, store: IdentityKeyStore) async throws {
        try await keys.stage(in: store, update: journal.id)
        Self.saveIdentityJournal(journal, store: store)
        try await replacePublicKeyRecords(journal: journal, creatorReference: creatorReference)
        try await commitIdentityUpdate(journal, store: store)
    }

    private func recoverIdentityUpdate(creatorReference: CKRecord.Reference,
                                       store: IdentityKeyStore) async throws -> Bool {
        guard let journal = Self.readIdentityJournal(store: store) else { return false }
        let userID = creatorReference.recordID
        let existing = try await fetchOwnedPublicKeyRecord(for: userID)
        let coreMatches = IdentityRemoteReconciliation.canResume(
            journal,
            encryption: existing?[CryptoKey.encryption] as? Data,
            signing: existing?[CryptoKey.signing] as? Data
        ) && existing != nil

        if existing == nil || coreMatches {
            if let existing, !Self.publicationFieldsMatch(
                existing,
                encryption: journal.encryption,
                signing: journal.signing,
                previousSigning: journal.previousSigning
            ) {
                try await replacePublicKeyRecords(journal: journal, creatorReference: creatorReference, existing: existing)
            } else if existing == nil {
                try await replacePublicKeyRecords(journal: journal, creatorReference: creatorReference)
            }
            if let active = try? IdentityKeySet.load(from: store),
               active.matches(encryption: journal.encryption, signing: journal.signing) {
                store.setKeyGeneration(journal.generation)
                store.setRotatedAt(journal.rotatedAt)
                Self.clearStagedKeys(journal, store: store)
                Self.saveIdentityJournal(nil, store: store)
            } else {
                try await commitIdentityUpdate(journal, store: store)
            }
            return true
        }
        throw CloudKitSyncError.remoteIdentityChanged
    }

    private func commitIdentityUpdate(_ journal: IdentityUpdateJournal, store: IdentityKeyStore) async throws {
        guard let keys = try IdentityKeySet.load(from: store, update: journal.id),
              keys.matches(encryption: journal.encryption, signing: journal.signing) else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
        try store.storeKey(keys.encryption, base: Constant.privateEncryptionKey)
        try store.storeKey(keys.publicEncryption, base: Constant.publicEncryptionKey)
        try store.storeKey(keys.signing, base: Constant.privateSigningKey)
        try store.storeKey(keys.publicSigning, base: Constant.publicSigningKey)
        guard let saved = try IdentityKeySet.load(from: store), saved == keys else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
        store.setKeyGeneration(journal.generation)
        store.setRotatedAt(journal.rotatedAt)
        Self.clearStagedKeys(journal, store: store)
        Self.saveIdentityJournal(nil, store: store)
    }

    private static func readIdentityJournal(store: IdentityKeyStore) -> IdentityUpdateJournal? {
        guard let data = store.defaults.data(forKey: store.account(identityJournalKey)) else { return nil }
        return try? JSONDecoder().decode(IdentityUpdateJournal.self, from: data)
    }

    private static func saveIdentityJournal(_ journal: IdentityUpdateJournal?, store: IdentityKeyStore) {
        let key = store.account(identityJournalKey)
        if let journal, let data = try? JSONEncoder().encode(journal) {
            store.defaults.set(data, forKey: key)
        } else {
            store.defaults.removeObject(forKey: key)
        }
    }

    private static func clearStagedKeys(_ journal: IdentityUpdateJournal, store: IdentityKeyStore) {
        for base in [Constant.privateEncryptionKey, Constant.publicEncryptionKey,
                     Constant.privateSigningKey, Constant.publicSigningKey] {
            try? store.deleteStagedKey(base, update: journal.id)
        }
    }

    func localEncryptionKey() async -> Curve25519.KeyAgreement.PrivateKey? {
        guard let store = IdentityKeyStore.current() else { return nil }
        if store.hasPendingIdentityUpdate {
            await bootstrapKeys(reset: false)
            guard !store.hasPendingIdentityUpdate else { return nil }
        }
        do {
            if let keys = try IdentityKeySet.load(from: store) { return keys.encryption }
        } catch {
            AppLogger.cryptoKit.error("Unable to read local identity without replacing it: \(error.localizedDescription, privacy: .private)")
            return nil
        }
        await bootstrapKeys(reset: false)
        guard !store.hasPendingIdentityUpdate else { return nil }
        return try? IdentityKeySet.load(from: store)?.encryption
    }

    var isWithinRollingUpgradeGrace: Bool {
        guard let store = IdentityKeyStore.current(), store.rotatedAt > 0 else { return false }
        return WallClock.elapsed(since: store.rotatedAt, now: Date().timeIntervalSince1970) < Self.legacyKeyMaxGraceSeconds
    }

    func localDecryptionKeys() async -> [Curve25519.KeyAgreement.PrivateKey] {
        guard let current = await localEncryptionKey(), let store = IdentityKeyStore.current() else { return [] }
        do {
            if let legacy: Curve25519.KeyAgreement.PrivateKey = try store.readKey(Constant.legacyPrivateEncryptionKey),
               LegacyKeyGrace.includesLegacyKey(
                   rotatedAt: store.rotatedAt,
                   now: Date().timeIntervalSince1970,
                   maximum: Self.legacyKeyMaxGraceSeconds
               ) {
                return [current, legacy]
            }
        } catch {
            AppLogger.cryptoKit.error("Unable to read grace decryption key: \(error.localizedDescription, privacy: .private)")
        }
        return [current]
    }

    func decrypt(sealed message: SealedMessage,
                 publicKey signing: Curve25519.Signing.PublicKey,
                 creationDate: Date = Date(),
                 authenticating additionalData: Data = Data(),
                 allowLegacyUnboundFallback: Bool = false,
                 deduplicationID: String? = nil) async -> URL? {
        guard let account = AccountScope.current()?.recordName else { return nil }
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
                        guard account == AccountScope.current()?.recordName else { return nil }
                        let fileExtension: FileExtension = Self.isImageData(decryptedData) ? .heic : .mov
                        let saveURL = if let deduplicationID {
                            URL.inboxSaveURL(
                                in: URL.inboxURL(account: account), deduplicationID: deduplicationID,
                                pathExtension: fileExtension.rawValue, date: creationDate
                            )
                        } else {
                            URL.randomInboxSaveURL(fileExtension: fileExtension, date: creationDate, account: account)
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
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return false }
        return CGImageSourceGetCount(source) > 0
    }

    private func replacePublicKeyRecords(journal: IdentityUpdateJournal,
                                         creatorReference: CKRecord.Reference,
                                         existing: CKRecord? = nil) async throws {
        guard let encryption = journal.encryptionKey, let signing = journal.signingKey else {
            throw CloudKitSyncError.identityPublicationMismatch
        }
        let owned = if let existing {
            existing
        } else {
            try await fetchOwnedPublicKeyRecord(for: creatorReference.recordID)
        }
        _ = try await savePublicKeyRecord(
            encryption: encryption,
            signing: signing,
            previousSigning: journal.previousSigningKey,
            creatorReference: creatorReference,
            existing: owned
        )
    }

    private func savePublicKeyRecord(encryption: Curve25519.KeyAgreement.PublicKey,
                                     signing: Curve25519.Signing.PublicKey,
                                     previousSigning: Curve25519.Signing.PublicKey?,
                                     creatorReference: CKRecord.Reference,
                                     existing: CKRecord?) async throws -> CKRecord {
        let userID = creatorReference.recordID
        var record: CKRecord
        if let existing {
            record = existing
        } else {
            let deterministicID = Self.publicKeyRecordID(for: userID)
            if let direct = try await fetchRecordIfExists(for: deterministicID, in: publicCloudDatabase),
               !direct.isValidPublicKey(for: userID, currentUserID: userID) {
                record = CKRecord(recordType: .publicKey)
            } else {
                record = try await fetchRecordIfExists(for: deterministicID, in: publicCloudDatabase)
                    ?? CKRecord(recordType: .publicKey, recordID: deterministicID)
            }
        }
        guard record.creatorUserRecordID == nil || record.isValidPublicKey(for: userID, currentUserID: userID) else {
            throw CloudKitSyncError.invalidRecordOwnership
        }

        record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        record[CryptoKey.encryption] = encryption.rawRepresentation
        record[CryptoKey.signing] = signing.rawRepresentation
        record[CryptoKey.creator] = creatorReference
        record[CryptoKey.cryptoVersion] = NSNumber(value: Self.currentCryptoProtocolVersion)
        record[CryptoKey.previousSigning] = previousSigning?.rawRepresentation

        let result = try await publicCloudDatabase.modifyRecords(
            saving: [record],
            deleting: [],
            savePolicy: .ifServerRecordUnchanged,
            atomically: true
        )
        _ = try result.saveResults[record.recordID]?.get()
        let persisted = try await publicCloudDatabase.record(for: record.recordID)
        guard persisted.isValidPublicKey(for: userID, currentUserID: userID),
              Self.publicationFieldsMatch(
                  persisted,
                  encryption: encryption.rawRepresentation,
                  signing: signing.rawRepresentation,
                  previousSigning: previousSigning?.rawRepresentation
              ) else {
            throw CloudKitSyncError.identityPublicationMismatch
        }
        return persisted
    }

    nonisolated static func publicationFieldsMatch(_ record: CKRecord, encryption: Data,
                                                    signing: Data, previousSigning: Data?) -> Bool {
        (record[CryptoKey.encryption] as? Data) == encryption &&
            (record[CryptoKey.signing] as? Data) == signing &&
            (record[CryptoKey.previousSigning] as? Data) == previousSigning &&
            (record[CryptoKey.cryptoVersion] as? NSNumber)?.intValue == currentCryptoProtocolVersion &&
            (record[CryptoKey.videoEnvelopeVersion] as? NSNumber)?.intValue == VideoEnvelope.version
    }

    private func fetchOwnedPublicKeyRecord(for userID: CKRecord.ID) async throws -> CKRecord? {
        let directID = Self.publicKeyRecordID(for: userID)
        if let direct = try await fetchRecordIfExists(for: directID, in: publicCloudDatabase),
           direct.isValidPublicKey(for: userID, currentUserID: userID) {
            return direct
        }
        do {
            let reference = CKRecord.Reference(recordID: userID, action: .none)
            let query = CKQuery(recordType: .publicKey, predicate: NSPredicate(format: "creator == %@", reference))
            return try await fetchAllRecords(matching: query, in: publicCloudDatabase)
                .filter { $0.isValidPublicKey(for: userID, currentUserID: userID) }
                .sorted { ($0.modificationDate ?? .distantPast) > ($1.modificationDate ?? .distantPast) }
                .first
        } catch where Self.isMissingSchemaOrIndexError(error) {
            return nil
        }
    }

    private func ensurePublicKeyPublished(encryption: Curve25519.KeyAgreement.PublicKey,
                                          signing: Curve25519.Signing.PublicKey,
                                          creatorReference: CKRecord.Reference,
                                          clearPreviousSigning: Bool = false) async throws {
        let userID = creatorReference.recordID
        guard let existing = try await fetchOwnedPublicKeyRecord(for: userID) else {
            _ = try await savePublicKeyRecord(
                encryption: encryption,
                signing: signing,
                previousSigning: nil,
                creatorReference: creatorReference,
                existing: nil
            )
            return
        }
        guard IdentityRemoteReconciliation.matches(
            localEncryption: encryption.rawRepresentation,
            localSigning: signing.rawRepresentation,
            encryption: existing[CryptoKey.encryption] as? Data,
            signing: existing[CryptoKey.signing] as? Data
        ) else {
            throw CloudKitSyncError.remoteIdentityChanged
        }
        let previous = clearPreviousSigning ? nil : (existing[CryptoKey.previousSigning] as? Data).flatMap {
            try? Curve25519.Signing.PublicKey(rawRepresentation: $0)
        }
        guard !Self.publicationFieldsMatch(
            existing,
            encryption: encryption.rawRepresentation,
            signing: signing.rawRepresentation,
            previousSigning: previous?.rawRepresentation
        ) else { return }
        _ = try await savePublicKeyRecord(
            encryption: encryption,
            signing: signing,
            previousSigning: previous,
            creatorReference: creatorReference,
            existing: existing
        )
    }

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
        } catch {
            AppLogger.cloudKit.notice("Legacy PrivateKey cleanup query skipped")
        }
        let unique = Array(Set(idsToDelete))
        guard !unique.isEmpty else { return }
        _ = try? await privateCloudDatabase.modifyRecords(saving: [], deleting: unique, atomically: false)
    }
}

nonisolated extension CKRecord {
    func isValidPublicKey(for userID: CKRecord.ID, currentUserID: CKRecord.ID?) -> Bool {
        Self.validPublicKeyMetadata(
            creatorRecordName: creatorUserRecordID?.recordName,
            referenceRecordName: (self[CryptoKey.creator] as? CKRecord.Reference)?.recordID.recordName,
            expectedUserID: userID,
            currentUserID: currentUserID
        )
    }

    static func validPublicKeyMetadata(creatorRecordName: String?, referenceRecordName: String?,
                                       expectedUserID: CKRecord.ID, currentUserID: CKRecord.ID?) -> Bool {
        referenceRecordName == expectedUserID.recordName &&
            matchesCreatorRecordName(creatorRecordName, expectedUserID: expectedUserID, currentUserID: currentUserID)
    }
}
