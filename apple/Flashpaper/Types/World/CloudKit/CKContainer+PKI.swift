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
        if let bundle = try store.readIdentityBundle(update: update) {
            return IdentityKeySet(encryption: bundle.encryption, signing: bundle.signing)
        }
        let encryptionSlot = update.map { store.stagedAccount(Constant.privateEncryptionKey, update: $0) }
            ?? store.account(Constant.privateEncryptionKey)
        let signingSlot = update.map { store.stagedAccount(Constant.privateSigningKey, update: $0) }
            ?? store.account(Constant.privateSigningKey)
        let encryptionData = try store.passwords.readData(account: encryptionSlot)
        let signingData = try store.passwords.readData(account: signingSlot)
        if encryptionData == nil, signingData == nil { return nil }
        guard let encryptionData, let signingData else { throw CloudKitSyncError.incompleteLocalIdentity }
        do {
            let encryption = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: encryptionData)
            let signing = try Curve25519.Signing.PrivateKey(rawRepresentation: signingData)
            return IdentityKeySet(encryption: encryption, signing: signing)
        } catch {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
    }

    func stage(in store: IdentityKeyStore, update: UUID) async throws {
        try store.storeIdentityBundle(encryption: encryption, signing: signing, update: update)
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

    enum Recovery: Equatable {
        /// The journal's identity is already published; finish the local commit.
        case commit
        /// The published record is still the one the update replaces (or is missing); publish again.
        case publish
        /// Another writer published a different identity; drop the journal and its staged keys.
        case discard
    }

    static func recovery(for journal: IdentityUpdateJournal, remoteEncryption: Data?, remoteSigning: Data?,
                         activeEncryption: Data?, activeSigning: Data?) -> Recovery {
        guard let remoteEncryption, let remoteSigning else { return .publish }
        if remoteEncryption == journal.encryption, remoteSigning == journal.signing { return .commit }
        if let activeEncryption, let activeSigning,
           remoteEncryption == activeEncryption, remoteSigning == activeSigning { return .publish }
        if let previous = journal.previousSigning, remoteSigning == previous { return .publish }
        return .discard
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

nonisolated struct LocalDecryptionKey: Sendable {
    let privateKey: Curve25519.KeyAgreement.PrivateKey
    let allowsLegacyUnboundAAD: Bool
}

nonisolated extension CKContainer {
    static let currentCryptoProtocolVersion = 2
    static let currentKeyGeneration = 2
    static let legacyKeyMinGraceSeconds: TimeInterval = 14 * 86_400
    static let legacyKeyMaxGraceSeconds: TimeInterval = 30 * 86_400

    @MainActor private static let keyRefresh = RefreshCoordinator()
    @MainActor private static var keyRefreshAccount: String?
    @MainActor private static var pendingKeyReset = false

    @MainActor
    func bootstrapKeys(reset: Bool = false, afterChange: Bool = false) async {
        let account = AccountScope.current()?.recordName
        let accountChanged = Self.keyRefreshAccount != account
        Self.keyRefreshAccount = account
        if accountChanged { Self.pendingKeyReset = false }
        if reset { Self.pendingKeyReset = true }
        await Self.keyRefresh.request(afterChange: reset || afterChange || accountChanged) {
            let shouldReset = Self.pendingKeyReset
            Self.pendingKeyReset = false
            await self.syncKeys(reset: shouldReset)
        }.value
        Current.identityConflictSubject.send(IdentityKeyStore.current()?.hasIdentityConflict ?? false)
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
            guard let store = IdentityKeyStore(recordName: userID.recordName) else {
                throw CloudKitSyncError.missingUserRecordID
            }
            let synchronizer = IdentitySynchronizer(
                store: store,
                directory: CloudKitPublicKeyDirectory(container: self),
                creatorReference: CKRecord.Reference(recordID: userID, action: .none),
                hooks: IdentitySynchronizer.Hooks(
                    hasLegacyPeers: { await PeerPush.shared.hasLegacyPeers },
                    revokeLegacyRoutes: { await PeerPush.shared.revokeLegacyRoutes() },
                    revokeAllForKeyReset: { await PeerPush.shared.revokeAllForKeyReset(using: $0) },
                    identityChanged: { await PeerPush.shared.refresh() },
                    purgeLegacyPrivateKeys: { await self.purgeLegacyPrivateKeyRecords() }
                )
            )
            try await synchronizer.sync(reset: reset)
        } catch {
            AppLogger.cryptoKit.error("Failed bootstrapping PKI keys: \(error.localizedDescription, privacy: .private)")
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
        await localDecryptionKeyEntries().map(\.privateKey)
    }

    func localDecryptionKeyEntries() async -> [LocalDecryptionKey] {
        guard let current = await localEncryptionKey(), let store = IdentityKeyStore.current() else { return [] }
        var entries = [LocalDecryptionKey(privateKey: current, allowsLegacyUnboundAAD: false)]
        do {
            if let legacy: Curve25519.KeyAgreement.PrivateKey = try store.readKey(Constant.legacyPrivateEncryptionKey),
               LegacyKeyGrace.includesLegacyKey(
                   rotatedAt: store.rotatedAt,
                   now: Date().timeIntervalSince1970,
                   maximum: Self.legacyKeyMaxGraceSeconds
               ) {
                let version = store.legacyEncryptionKeyCryptoVersion
                // Versions 0 (untracked v1->v2 upgrade) and 1 were advertised without context AAD support.
                let allowsLegacyUnbound = version < Self.currentCryptoProtocolVersion
                entries.append(LocalDecryptionKey(privateKey: legacy, allowsLegacyUnboundAAD: allowsLegacyUnbound))
            }
        } catch {
            AppLogger.cryptoKit.error("Unable to read grace decryption key: \(error.localizedDescription, privacy: .private)")
        }
        return entries
    }

    func decrypt(sealed message: SealedMessage,
                 publicKey signing: Curve25519.Signing.PublicKey,
                 creationDate: Date = Date(),
                 authenticating additionalData: Data = Data(),
                 allowLegacyUnboundFallback: Bool = false,
                 deduplicationID: String? = nil) async -> URL? {
        guard let account = AccountScope.current()?.recordName else { return nil }
        let keys = await localDecryptionKeyEntries()
        guard !keys.isEmpty else {
            AppLogger.cryptoKit.error("Missing private encryption key; cannot decrypt message")
            return nil
        }

        let pki = PublicKeyCryptography()
        for entry in keys {
            let aadCandidates = MessageCryptoPolicy.aadCandidates(
                contextAAD: additionalData,
                allowLegacyUnboundForSender: allowLegacyUnboundFallback,
                keyAllowsLegacyUnbound: entry.allowsLegacyUnboundAAD
            )
            for aad in aadCandidates {
                if let decryptedData = try? pki.decrypt(message, using: entry.privateKey, from: signing, authenticating: aad) {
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

    nonisolated static func publicationFieldsMatch(_ record: CKRecord, encryption: Data,
                                                    signing: Data, previousSigning: Data?) -> Bool {
        (record[CryptoKey.encryption] as? Data) == encryption &&
            (record[CryptoKey.signing] as? Data) == signing &&
            (record[CryptoKey.previousSigning] as? Data) == previousSigning &&
            (record[CryptoKey.cryptoVersion] as? NSNumber)?.intValue == currentCryptoProtocolVersion &&
            (record[CryptoKey.videoEnvelopeVersion] as? NSNumber)?.intValue == VideoEnvelope.version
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

/// The account's single published PublicKey record. A seam so identity reconciliation can run without CloudKit.
nonisolated protocol PublicKeyDirectory: Sendable {
    /// The newest PublicKey record owned by `userID`, or nil when the account has none.
    func ownedRecord(for userID: CKRecord.ID) async throws -> CKRecord?
    /// A new, unsaved record for an account that has none yet.
    func newRecord(for userID: CKRecord.ID) async throws -> CKRecord
    /// Saves only if the server copy is unchanged since `record` was fetched (a new record must not exist yet),
    /// then returns the server's copy so the caller can verify what was persisted.
    func saveIfUnchanged(_ record: CKRecord, owner userID: CKRecord.ID) async throws -> CKRecord
}

nonisolated struct CloudKitPublicKeyDirectory: PublicKeyDirectory {
    let container: CKContainer

    private var database: CKDatabase { container.publicCloudDatabase }

    func ownedRecord(for userID: CKRecord.ID) async throws -> CKRecord? {
        let directID = CKContainer.publicKeyRecordID(for: userID)
        if let direct = try await container.fetchRecordIfExists(for: directID, in: database),
           direct.isValidPublicKey(for: userID, currentUserID: userID) {
            return direct
        }
        do {
            let reference = CKRecord.Reference(recordID: userID, action: .none)
            let query = CKQuery(recordType: .publicKey, predicate: NSPredicate(format: "creator == %@", reference))
            return try await container.fetchAllRecords(matching: query, in: database)
                .filter { $0.isValidPublicKey(for: userID, currentUserID: userID) }
                .sorted { ($0.modificationDate ?? .distantPast) > ($1.modificationDate ?? .distantPast) }
                .first
        } catch where CKContainer.isMissingSchemaOrIndexError(error) {
            return nil
        }
    }

    func newRecord(for userID: CKRecord.ID) async throws -> CKRecord {
        let deterministicID = CKContainer.publicKeyRecordID(for: userID)
        // A deterministic ID squatted by another account falls back to a random, creator-owned record.
        if try await container.fetchRecordIfExists(for: deterministicID, in: database) != nil {
            return CKRecord(recordType: .publicKey)
        }
        return CKRecord(recordType: .publicKey, recordID: deterministicID)
    }

    func saveIfUnchanged(_ record: CKRecord, owner userID: CKRecord.ID) async throws -> CKRecord {
        guard record.creatorUserRecordID == nil || record.isValidPublicKey(for: userID, currentUserID: userID) else {
            throw CloudKitSyncError.invalidRecordOwnership
        }
        let result = try await database.modifyRecords(
            saving: [record],
            deleting: [],
            savePolicy: .ifServerRecordUnchanged,
            atomically: true
        )
        _ = try result.saveResults[record.recordID]?.get()
        let persisted = try await database.record(for: record.recordID)
        guard persisted.isValidPublicKey(for: userID, currentUserID: userID) else {
            throw CloudKitSyncError.invalidRecordOwnership
        }
        return persisted
    }
}

/// Keeps one device's local identity, its interrupted updates and the account's published key in step.
///
/// Keys are stored per device, but an account publishes one PublicKey record. A device whose keys are no
/// longer the published ones is in an explicit conflict state: it keeps its keys so received taps still open,
/// never overwrites the newer identity, and refuses to sign outgoing taps until the person chooses to use
/// this device (a key reset). An interrupted update is either finished or discarded; it never stays pending
/// once the published record has been read.
nonisolated struct IdentitySynchronizer {
    struct Hooks {
        var hasLegacyPeers: () async -> Bool = { false }
        var revokeLegacyRoutes: () async -> Void = {}
        var revokeAllForKeyReset: ([Curve25519.KeyAgreement.PrivateKey]) async -> Void = { _ in }
        var identityChanged: () async -> Void = {}
        var purgeLegacyPrivateKeys: () async -> Void = {}
    }

    enum Recovery: Equatable {
        case none
        case completed
        case discarded
    }

    static let journalKey = "identity_update_journal_v1"

    let store: IdentityKeyStore
    let directory: any PublicKeyDirectory
    let creatorReference: CKRecord.Reference
    var hooks = Hooks()
    var now: () -> TimeInterval = { Date().timeIntervalSince1970 }

    private var userID: CKRecord.ID { creatorReference.recordID }

    func sync(reset: Bool) async throws {
        try await migrateLegacyStorageIfOwned()
        if reset {
            try await resetIdentity()
            return
        }
        if try await recoverInterruptedUpdate() == .completed {
            await hooks.purgeLegacyPrivateKeys()
            await hooks.identityChanged()
            return
        }

        guard let local = try IdentityKeySet.load(from: store) else {
            try await adoptAccountIdentity()
            return
        }
        try local.repairCachedPublicKeys(in: store)
        let existing = try await directory.ownedRecord(for: userID)
        if let existing, !IdentityRemoteReconciliation.matches(
            localEncryption: local.publicEncryption.rawRepresentation,
            localSigning: local.publicSigning.rawRepresentation,
            encryption: existing[CryptoKey.encryption] as? Data,
            signing: existing[CryptoKey.signing] as? Data
        ) {
            // Another device published a newer identity for this account. Never overwrite it or rotate over it.
            store.setIdentityConflict(true)
            throw CloudKitSyncError.identityActiveOnAnotherDevice
        }
        store.setIdentityConflict(false)

        if store.keyGeneration < CKContainer.currentKeyGeneration {
            let keys = IdentityKeySet()
            let journal = IdentityUpdateJournal(
                keys: keys,
                previousSigning: local.publicSigning,
                generation: CKContainer.currentKeyGeneration,
                rotatedAt: now(),
                reset: false
            )
            let archivedVersion = (existing?[CryptoKey.cryptoVersion] as? NSNumber)?.intValue
                ?? (store.keyGeneration < 2 ? 1 : CKContainer.currentCryptoProtocolVersion)
            try store.storeKey(local.encryption, base: Constant.legacyPrivateEncryptionKey)
            store.setLegacyEncryptionKeyCryptoVersion(archivedVersion)
            try await performUpdate(journal, keys: keys, over: existing)
            await hooks.purgeLegacyPrivateKeys()
            await hooks.identityChanged()
            return
        }

        var rotatedAt = store.rotatedAt
        let legacy: Curve25519.KeyAgreement.PrivateKey? = try store.readKey(Constant.legacyPrivateEncryptionKey)
        if legacy != nil, rotatedAt <= 0 {
            rotatedAt = now()
            store.setRotatedAt(rotatedAt)
        }
        let hasLegacyPeers = legacy == nil ? false : await hooks.hasLegacyPeers()
        let retire = LegacyKeyGrace.shouldRetire(
            rotatedAt: rotatedAt,
            hasLegacyPeers: hasLegacyPeers,
            now: now(),
            minimum: CKContainer.legacyKeyMinGraceSeconds,
            maximum: CKContainer.legacyKeyMaxGraceSeconds
        )
        try await ensurePublished(local, over: existing, clearPreviousSigning: retire)
        if retire {
            if legacy != nil { await hooks.revokeLegacyRoutes() }
            try store.deleteKey(Constant.legacyPrivateEncryptionKey)
            store.setRotatedAt(nil)
            store.setLegacyEncryptionKeyCryptoVersion(nil)
        }
        await hooks.purgeLegacyPrivateKeys()
    }

    /// Migrates unscoped legacy Keychain keys and PKI metadata only when ownership is proven
    /// either by a persisted legacy owner tag or by matching this account's published CloudKit PublicKey.
    private func migrateLegacyStorageIfOwned() async throws {
        guard try store.hasUnscopedLegacyStorage() else { return }
        if let pinnedOwner = store.defaults.string(forKey: Constant.legacyPKIOwnerRecordName) {
            guard pinnedOwner == userID.recordName else { return }
            try store.migrateLegacyStorage()
            return
        }
        if let unscopedKeys = try store.readUnscopedLegacyIdentity() {
            let existing = try await directory.ownedRecord(for: userID)
            guard let existing, unscopedKeys.matches(
                encryption: existing[CryptoKey.encryption] as? Data ?? Data(),
                signing: existing[CryptoKey.signing] as? Data ?? Data()
            ) else {
                return
            }
            try store.migrateLegacyStorage()
            return
        }
        // Only stray unscoped UserDefaults metadata (no unscoped keypair): adopt strictly for established owner.
        if CKContainer.establishedAccount(defaults: store.defaults) == userID.recordName {
            try store.migrateLegacyStorage()
        }
    }

    /// A device with no keys (a new or restored phone) publishes a fresh identity. The replaced signer stays
    /// valid as `previousSigning` for the grace period, and the replaced device enters the conflict state.
    private func adoptAccountIdentity() async throws {
        let existing = try await directory.ownedRecord(for: userID)
        let previous = (existing?[CryptoKey.signing] as? Data).flatMap {
            try? Curve25519.Signing.PublicKey(rawRepresentation: $0)
        }
        let keys = IdentityKeySet()
        let journal = IdentityUpdateJournal(
            keys: keys,
            previousSigning: previous,
            generation: CKContainer.currentKeyGeneration,
            rotatedAt: previous == nil ? nil : now(),
            reset: false
        )
        try await performUpdate(journal, keys: keys, over: existing)
        store.setIdentityConflict(false)
        await hooks.purgeLegacyPrivateKeys()
    }

    private func resetIdentity() async throws {
        // Tolerate missing/corrupt signing keys so Reset Keys can recover partial Keychain state,
        // while still propagating KeyStoreError (locked Keychain).
        let oldEncryption = try store.readEncryptionKeyBestEffort()
        let legacy = try store.readLegacyEncryptionKeyBestEffort()

        // Fetch remote state BEFORE touching any prior journal or its staged private keys.
        let existing = try await directory.ownedRecord(for: userID)
        let previousJournal = readJournal()
        var oldIdentities = [Curve25519.KeyAgreement.PrivateKey]()
        var seenOldPublicKeys = Set<Data>()
        func appendOldIdentity(_ key: Curve25519.KeyAgreement.PrivateKey?) {
            guard let key, seenOldPublicKeys.insert(key.publicKey.rawRepresentation).inserted else { return }
            oldIdentities.append(key)
        }
        appendOldIdentity(oldEncryption)
        appendOldIdentity(legacy)

        var unmergedPreviousJournal: IdentityUpdateJournal?
        if let previousJournal {
            let stagedPrevious: IdentityKeySet?
            do {
                stagedPrevious = try IdentityKeySet.load(from: store, update: previousJournal.id)
            } catch CloudKitSyncError.incompleteLocalIdentity {
                stagedPrevious = nil
            }
            appendOldIdentity(stagedPrevious?.encryption)
            for stagedOld in try store.readResetRevocationKeys(update: previousJournal.id) {
                appendOldIdentity(stagedOld)
            }
            if let existing, stagedPrevious != nil,
               IdentityRemoteReconciliation.matches(
                   localEncryption: previousJournal.encryption,
                   localSigning: previousJournal.signing,
                   encryption: existing[CryptoKey.encryption] as? Data,
                   signing: existing[CryptoKey.signing] as? Data
               ) {
                // The prior journal already published to CloudKit; durably commit it locally first so
                // an offline or failing reset publish never strands those published keys.
                try commitKeys(previousJournal)
                unmergedPreviousJournal = previousJournal
            } else {
                unmergedPreviousJournal = previousJournal
            }
        }

        let keys = IdentityKeySet()
        let journal = IdentityUpdateJournal(
            keys: keys,
            previousSigning: nil,
            generation: CKContainer.currentKeyGeneration,
            rotatedAt: nil,
            reset: true
        )
        // Stage pre-reset revocation keys under this journal BEFORE saving/publishing so an
        // interruption or crash after commitKeys() never loses revocation credentials.
        try store.storeResetRevocationKeys(oldIdentities, update: journal.id)
        try await performUpdate(journal, keys: keys, over: existing, additionalOldIdentities: oldIdentities)
        if let unmergedPreviousJournal {
            clearStagedKeys(unmergedPreviousJournal)
        }
        await hooks.purgeLegacyPrivateKeys()
        await hooks.identityChanged()
    }

    /// Stage, journal, publish conditionally against the record that was checked, commit locally,
    /// and finalize (including idempotent reset cleanup) before removing the journal.
    private func performUpdate(
        _ journal: IdentityUpdateJournal,
        keys: IdentityKeySet,
        over existing: CKRecord?,
        additionalOldIdentities: [Curve25519.KeyAgreement.PrivateKey] = []
    ) async throws {
        try await keys.stage(in: store, update: journal.id)
        saveJournal(journal)
        _ = try await publish(journal, over: existing)
        try commitKeys(journal)
        try await finalizeUpdate(journal, additionalOldIdentities: additionalOldIdentities)
    }

    func recoverInterruptedUpdate() async throws -> Recovery {
        guard let journal = readJournal() else { return .none }
        let existing = try await directory.ownedRecord(for: userID)
        // A locked keychain throws KeyStoreError here; it must never look like a missing identity and discard the update.
        // Partial or corrupt active Keychain bytes (incompleteLocalIdentity) are treated as nil so recovery can commit staged keys.
        let active: IdentityKeySet?
        do {
            active = try IdentityKeySet.load(from: store)
        } catch CloudKitSyncError.incompleteLocalIdentity {
            active = nil
        }
        let preRecoveryOldEncryption = if let existingEncryption = active?.encryption {
            existingEncryption
        } else {
            try store.readEncryptionKeyBestEffort()
        }
        let preRecoveryLegacy = try store.readLegacyEncryptionKeyBestEffort()
        let decision = IdentityRemoteReconciliation.recovery(
            for: journal,
            remoteEncryption: existing?[CryptoKey.encryption] as? Data,
            remoteSigning: existing?[CryptoKey.signing] as? Data,
            activeEncryption: active?.publicEncryption.rawRepresentation,
            activeSigning: active?.publicSigning.rawRepresentation
        )
        switch decision {
        case .commit:
            if let existing, !CKContainer.publicationFieldsMatch(
                existing,
                encryption: journal.encryption,
                signing: journal.signing,
                previousSigning: journal.previousSigning
            ) {
                _ = try await publish(journal, over: existing)
            }
        case .publish:
            _ = try await publish(journal, over: existing)
        case .discard:
            if let active, active.matches(encryption: journal.encryption, signing: journal.signing) {
                // The local commit landed before the interruption; only the journal was left behind.
                store.setKeyGeneration(journal.generation)
                store.setRotatedAt(journal.rotatedAt)
                if journal.reset {
                    try await performResetCleanup(for: journal, additionalOldIdentities: [preRecoveryLegacy].compactMap { $0 })
                }
            } else if let active,
                      let legacy = try store.readLegacyEncryptionKeyBestEffort(),
                      legacy.rawRepresentation == active.encryption.rawRepresentation {
                // An abandoned upgrade copied the still-active key; it must not later retire current routes.
                try store.deleteKey(Constant.legacyPrivateEncryptionKey)
                store.setLegacyEncryptionKeyCryptoVersion(nil)
            }
            clearStagedKeys(journal)
            saveJournal(nil)
            return .discarded
        }
        if let active, active.matches(encryption: journal.encryption, signing: journal.signing) {
            store.setKeyGeneration(journal.generation)
            store.setRotatedAt(journal.rotatedAt)
        } else {
            try commitKeys(journal)
        }
        let fallbackOldIdentities = [preRecoveryOldEncryption, preRecoveryLegacy].compactMap { $0 }
        try await finalizeUpdate(journal, additionalOldIdentities: fallbackOldIdentities)
        return .completed
    }

    /// Commits both private identity keys atomically in one Keychain item and updates metadata,
    /// leaving the journal alive until `finalizeUpdate(_:)` finishes reset/post-commit cleanup.
    private func commitKeys(_ journal: IdentityUpdateJournal) throws {
        guard let keys = try IdentityKeySet.load(from: store, update: journal.id),
              keys.matches(encryption: journal.encryption, signing: journal.signing) else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
        try store.storeIdentityBundle(encryption: keys.encryption, signing: keys.signing)
        guard let saved = try IdentityKeySet.load(from: store), saved == keys else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
        // Clean up any pre-atomic individual private key slots so partial legacy state cannot linger.
        try? store.deleteKey(Constant.privateEncryptionKey)
        try? store.deleteKey(Constant.privateSigningKey)
        try? keys.repairCachedPublicKeys(in: store)
        store.setKeyGeneration(journal.generation)
        store.setRotatedAt(journal.rotatedAt)
    }

    private func performResetCleanup(
        for journal: IdentityUpdateJournal,
        additionalOldIdentities: [Curve25519.KeyAgreement.PrivateKey]
    ) async throws {
        var oldIdentities = [Curve25519.KeyAgreement.PrivateKey]()
        var seen = Set<Data>()
        func append(_ key: Curve25519.KeyAgreement.PrivateKey?) {
            guard let key,
                  key.publicKey.rawRepresentation != journal.encryption,
                  seen.insert(key.publicKey.rawRepresentation).inserted else { return }
            oldIdentities.append(key)
        }
        for staged in try store.readResetRevocationKeys(update: journal.id) {
            append(staged)
        }
        for extra in additionalOldIdentities {
            append(extra)
        }
        append(try store.readLegacyEncryptionKeyBestEffort())

        try store.deleteKey(Constant.legacyPrivateEncryptionKey)
        store.setRotatedAt(nil)
        store.setLegacyEncryptionKeyCryptoVersion(nil)
        if !oldIdentities.isEmpty {
            await hooks.revokeAllForKeyReset(oldIdentities)
        }
    }

    /// Idempotent post-commit finalizer shared by `performUpdate` and `recoverInterruptedUpdate`.
    /// Keeps the journal on disk until reset cleanup finishes, then deletes staged keys and journal.
    private func finalizeUpdate(
        _ journal: IdentityUpdateJournal,
        additionalOldIdentities: [Curve25519.KeyAgreement.PrivateKey] = []
    ) async throws {
        store.setIdentityConflict(false)
        if journal.reset {
            try await performResetCleanup(for: journal, additionalOldIdentities: additionalOldIdentities)
        }
        clearStagedKeys(journal)
        saveJournal(nil)
    }

    private func publish(_ journal: IdentityUpdateJournal, over existing: CKRecord?) async throws -> CKRecord {
        guard journal.encryptionKey != nil, journal.signingKey != nil,
              journal.previousSigning == nil || journal.previousSigningKey != nil else {
            throw CloudKitSyncError.identityPublicationMismatch
        }
        return try await save(
            encryption: journal.encryption,
            signing: journal.signing,
            previousSigning: journal.previousSigning,
            over: existing
        )
    }

    private func ensurePublished(_ local: IdentityKeySet, over existing: CKRecord?, clearPreviousSigning: Bool) async throws {
        let encryption = local.publicEncryption.rawRepresentation
        let signing = local.publicSigning.rawRepresentation
        guard let existing else {
            _ = try await save(encryption: encryption, signing: signing, previousSigning: nil, over: nil)
            return
        }
        let previous = clearPreviousSigning ? nil : (existing[CryptoKey.previousSigning] as? Data).flatMap {
            try? Curve25519.Signing.PublicKey(rawRepresentation: $0)
        }?.rawRepresentation
        guard !CKContainer.publicationFieldsMatch(
            existing,
            encryption: encryption,
            signing: signing,
            previousSigning: previous
        ) else { return }
        _ = try await save(encryption: encryption, signing: signing, previousSigning: previous, over: existing)
    }

    private func save(encryption: Data, signing: Data, previousSigning: Data?, over existing: CKRecord?) async throws -> CKRecord {
        let record = if let existing { existing } else { try await directory.newRecord(for: userID) }
        record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        record[CryptoKey.encryption] = encryption
        record[CryptoKey.signing] = signing
        record[CryptoKey.creator] = creatorReference
        record[CryptoKey.cryptoVersion] = NSNumber(value: CKContainer.currentCryptoProtocolVersion)
        record[CryptoKey.previousSigning] = previousSigning
        let persisted = try await directory.saveIfUnchanged(record, owner: userID)
        guard CKContainer.publicationFieldsMatch(
            persisted,
            encryption: encryption,
            signing: signing,
            previousSigning: previousSigning
        ) else {
            throw CloudKitSyncError.identityPublicationMismatch
        }
        return persisted
    }

    func readJournal() -> IdentityUpdateJournal? {
        guard let data = store.defaults.data(forKey: store.account(Self.journalKey)) else { return nil }
        return try? JSONDecoder().decode(IdentityUpdateJournal.self, from: data)
    }

    private func saveJournal(_ journal: IdentityUpdateJournal?) {
        let key = store.account(Self.journalKey)
        if let journal, let data = try? JSONEncoder().encode(journal) {
            store.defaults.set(data, forKey: key)
        } else {
            store.defaults.removeObject(forKey: key)
        }
    }

    private func clearStagedKeys(_ journal: IdentityUpdateJournal) {
        try? store.deleteIdentityBundle(update: journal.id)
        try? store.deleteResetRevocationKeys(update: journal.id)
        for base in [Constant.privateEncryptionKey, Constant.publicEncryptionKey,
                     Constant.privateSigningKey, Constant.publicSigningKey] {
            try? store.deleteStagedKey(base, update: journal.id)
        }
    }
}
