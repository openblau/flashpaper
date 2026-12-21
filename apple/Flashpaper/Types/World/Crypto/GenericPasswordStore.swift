// GenericPasswordStore.swift
// Copyright (c) 2020 Flashpaper, LLC

import CryptoKit
import Foundation
import Security

nonisolated struct KeychainClient: Sendable {
    let add: @Sendable (CFDictionary) -> OSStatus
    let copy: @Sendable (CFDictionary, UnsafeMutablePointer<CFTypeRef?>?) -> OSStatus
    let update: @Sendable (CFDictionary, CFDictionary) -> OSStatus
    let delete: @Sendable (CFDictionary) -> OSStatus

    static let live = KeychainClient(
        add: { SecItemAdd($0, nil) },
        copy: { SecItemCopyMatching($0, $1) },
        update: { SecItemUpdate($0, $1) },
        delete: { SecItemDelete($0) }
    )
}

nonisolated struct GenericPasswordStore: Sendable {
    let client: KeychainClient

    init(client: KeychainClient = .live) {
        self.client = client
    }

    /// Updates an existing item in place. A failed update never deletes the old key.
    func storeKey<T: GenericPasswordConvertible>(_ key: T, account: String) throws {
        try storeData(key.rawRepresentation, account: account)
    }

    func storeData(_ data: Data, account: String) throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: account,
            kSecUseDataProtectionKeychain as String: true,
        ]
        let attributes: [String: Any] = [
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueData as String: data,
        ]
        let updateStatus = client.update(query as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess { return }
        guard updateStatus == errSecItemNotFound else {
            throw KeyStoreError(L10n.errorKeystoreUnableToStore(updateStatus.message))
        }

        var addition = query
        addition.merge(attributes) { _, new in new }
        let addStatus = client.add(addition as CFDictionary)
        guard addStatus == errSecSuccess else {
            throw KeyStoreError(L10n.errorKeystoreUnableToStore(addStatus.message))
        }
    }

    /// Reads a CryptoKit key from the keychain as a generic password.
    func readKey<T: GenericPasswordConvertible>(account: String) throws -> T? {
        guard let data = try readData(account: account) else { return nil }
        return try T(rawRepresentation: data)
    }

    func readData(account: String) throws -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: account,
            kSecUseDataProtectionKeychain as String: true,
            kSecReturnData as String: true,
        ]

        var item: CFTypeRef?
        switch client.copy(query as CFDictionary, &item) {
        case errSecSuccess:
            guard let data = item as? Data else {
                throw KeyStoreError("Keychain returned an invalid value.")
            }
            return data
        case errSecItemNotFound:
            return nil
        case let status:
            throw KeyStoreError(L10n.errorKeystoreKeychainReadFailed(status.message))
        }
    }

    /// Stores a key in the keychain and then reads it back.
    func roundTrip<T: GenericPasswordConvertible>(_ key: T, account: String = "app.flashpaper.genericpassword.test") throws -> T {
        try deleteKey(account: account)
        try storeKey(key, account: account)
        guard let storedKey: T = try readKey(account: account) else {
            throw KeyStoreError(L10n.errorKeystoreFailedToLocateStoredKey)
        }
        return storedKey
    }

    /// Removes any existing key with the given account.
    func deleteKey(account: String) throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecUseDataProtectionKeychain as String: true,
            kSecAttrAccount as String: account,
        ]
        switch client.delete(query as CFDictionary) {
        case errSecItemNotFound, errSecSuccess:
            break
        case let status:
            throw KeyStoreError(L10n.errorKeystoreUnexpectedDeletion(status.message))
        }
    }
}

nonisolated struct IdentityKeyStore {
    static let storageBases = [
        Constant.privateEncryptionKey,
        Constant.publicEncryptionKey,
        Constant.privateSigningKey,
        Constant.publicSigningKey,
        Constant.legacyPrivateEncryptionKey,
    ]
    private static let identityBundleVersion: UInt8 = 1
    private static let identityBundleByteCount = 65

    let scope: AccountScope
    let defaults: UserDefaults
    let passwords: GenericPasswordStore

    init(scope: AccountScope, defaults: UserDefaults = .standard, passwords: GenericPasswordStore = GenericPasswordStore()) {
        self.scope = scope
        self.defaults = defaults
        self.passwords = passwords
    }

    init?(recordName: String?, defaults: UserDefaults = .standard, passwords: GenericPasswordStore = GenericPasswordStore()) {
        guard let scope = AccountScope(recordName: recordName) else { return nil }
        self.init(scope: scope, defaults: defaults, passwords: passwords)
    }

    static func current(defaults: UserDefaults = .standard) -> IdentityKeyStore? {
        IdentityKeyStore(recordName: AccountScope.current(defaults: defaults)?.recordName, defaults: defaults)
    }

    func account(_ base: String) -> String { scope.key(base) }
    func stagedAccount(_ base: String, update: UUID) -> String { account("update.\(update.uuidString).\(base)") }

    func readKey<T: GenericPasswordConvertible>(_ base: String) throws -> T? {
        try passwords.readKey(account: account(base))
    }

    func readStagedKey<T: GenericPasswordConvertible>(_ base: String, update: UUID) throws -> T? {
        try passwords.readKey(account: stagedAccount(base, update: update))
    }

    func storeKey<T: GenericPasswordConvertible>(_ key: T, base: String) throws {
        try passwords.storeKey(key, account: account(base))
    }

    func storeStagedKey<T: GenericPasswordConvertible>(_ key: T, base: String, update: UUID) throws {
        try passwords.storeKey(key, account: stagedAccount(base, update: update))
    }

    func deleteKey(_ base: String) throws {
        try passwords.deleteKey(account: account(base))
    }

    func deleteStagedKey(_ base: String, update: UUID) throws {
        try passwords.deleteKey(account: stagedAccount(base, update: update))
    }

    /// Stores both private identity keys together in a single atomic Keychain item so an
    /// interrupted commit can never leave an encryption key without its signing key.
    func storeIdentityBundle(encryption: Curve25519.KeyAgreement.PrivateKey,
                             signing: Curve25519.Signing.PrivateKey,
                             update: UUID? = nil) throws {
        var payload = Data(capacity: Self.identityBundleByteCount)
        payload.append(Self.identityBundleVersion)
        payload.append(encryption.rawRepresentation)
        payload.append(signing.rawRepresentation)
        guard payload.count == Self.identityBundleByteCount else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
        let slot = update.map { stagedAccount(Constant.identityKeyBundle, update: $0) } ?? account(Constant.identityKeyBundle)
        try passwords.storeData(payload, account: slot)
    }

    /// Reads the atomic single-item Keychain identity bundle.
    /// Propagates `KeyStoreError` (e.g. locked Keychain) and throws `incompleteLocalIdentity` for corrupt bytes.
    func readIdentityBundle(update: UUID? = nil) throws -> (encryption: Curve25519.KeyAgreement.PrivateKey, signing: Curve25519.Signing.PrivateKey)? {
        let slot = update.map { stagedAccount(Constant.identityKeyBundle, update: $0) } ?? account(Constant.identityKeyBundle)
        guard let payload = try passwords.readData(account: slot) else { return nil }
        guard payload.count == Self.identityBundleByteCount, payload[0] == Self.identityBundleVersion else {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
        do {
            let encryption = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: payload[1 ..< 33])
            let signing = try Curve25519.Signing.PrivateKey(rawRepresentation: payload[33 ..< 65])
            return (encryption, signing)
        } catch {
            throw CloudKitSyncError.incompleteLocalIdentity
        }
    }

    func deleteIdentityBundle(update: UUID? = nil) throws {
        let slot = update.map { stagedAccount(Constant.identityKeyBundle, update: $0) } ?? account(Constant.identityKeyBundle)
        try passwords.deleteKey(account: slot)
    }

    /// Stages pre-reset private encryption keys under a journal-scoped Keychain slot so that
    /// committing the replacement identity never loses credentials needed to revoke old peerPush routes.
    func storeResetRevocationKeys(_ keys: [Curve25519.KeyAgreement.PrivateKey], update: UUID) throws {
        var unique = [Curve25519.KeyAgreement.PrivateKey]()
        var seen = Set<Data>()
        for key in keys where seen.insert(key.publicKey.rawRepresentation).inserted {
            unique.append(key)
        }
        let slot = stagedAccount(Constant.resetRevocationKeys, update: update)
        guard !unique.isEmpty else {
            try passwords.deleteKey(account: slot)
            return
        }
        var payload = Data(capacity: 1 + unique.count * 32)
        payload.append(Self.identityBundleVersion)
        for key in unique {
            payload.append(key.rawRepresentation)
        }
        try passwords.storeData(payload, account: slot)
    }

    /// Reads any journal-scoped pre-reset private encryption keys staged for revocation cleanup.
    func readResetRevocationKeys(update: UUID) throws -> [Curve25519.KeyAgreement.PrivateKey] {
        let slot = stagedAccount(Constant.resetRevocationKeys, update: update)
        guard let payload = try passwords.readData(account: slot),
              payload.count >= 33,
              payload[0] == Self.identityBundleVersion,
              (payload.count - 1) % 32 == 0 else { return [] }
        var keys = [Curve25519.KeyAgreement.PrivateKey]()
        var offset = 1
        while offset + 32 <= payload.count {
            if let key = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: payload[offset ..< offset + 32]) {
                keys.append(key)
            }
            offset += 32
        }
        return keys
    }

    func deleteResetRevocationKeys(update: UUID) throws {
        try passwords.deleteKey(account: stagedAccount(Constant.resetRevocationKeys, update: update))
    }

    /// Reads the active private encryption key while tolerating a missing/corrupt signing key.
    /// Still propagates `KeyStoreError` (locked Keychain).
    func readEncryptionKeyBestEffort() throws -> Curve25519.KeyAgreement.PrivateKey? {
        let bundleSlot = account(Constant.identityKeyBundle)
        if let payload = try passwords.readData(account: bundleSlot) {
            if payload.count == Self.identityBundleByteCount, payload[0] == Self.identityBundleVersion,
               let key = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: payload[1 ..< 33]) {
                return key
            }
        }
        guard let raw = try passwords.readData(account: account(Constant.privateEncryptionKey)) else { return nil }
        return try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: raw)
    }

    /// Reads the archived legacy encryption key while tolerating corrupt bytes.
    /// Still propagates `KeyStoreError` (locked Keychain).
    func readLegacyEncryptionKeyBestEffort() throws -> Curve25519.KeyAgreement.PrivateKey? {
        guard let raw = try passwords.readData(account: account(Constant.legacyPrivateEncryptionKey)) else { return nil }
        return try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: raw)
    }

    var keyGeneration: Int { defaults.integer(forKey: account(Constant.pkiKeyGeneration)) }
    var rotatedAt: TimeInterval { defaults.double(forKey: account(Constant.legacyEncryptionKeyRotatedAt)) }
    /// The crypto protocol version that was advertised when `legacyPrivateEncryptionKey` was active.
    /// Returns `0` when unset (legacy rotations before version tracking were always v1 -> v2).
    var legacyEncryptionKeyCryptoVersion: Int {
        defaults.integer(forKey: account(Constant.legacyPrivateEncryptionKeyVersion))
    }

    var hasPendingIdentityUpdate: Bool {
        defaults.data(forKey: account("identity_update_journal_v1")) != nil
    }

    /// Another device published a newer identity for this account. These keys still open received taps,
    /// but must not sign new ones until the person chooses to use this device again (a key reset).
    var hasIdentityConflict: Bool {
        defaults.bool(forKey: account("identity_conflict_v1"))
    }

    func setIdentityConflict(_ conflict: Bool) {
        if conflict {
            defaults.set(true, forKey: account("identity_conflict_v1"))
        } else {
            defaults.removeObject(forKey: account("identity_conflict_v1"))
        }
    }

    /// The signing key for an outgoing tap, refused while it is not the account's published identity.
    func activeSigningKeyForSending() throws -> Curve25519.Signing.PrivateKey? {
        guard !hasPendingIdentityUpdate else { throw CloudKitSyncError.incompleteLocalIdentity }
        guard !hasIdentityConflict else { throw CloudKitSyncError.identityActiveOnAnotherDevice }
        return try IdentityKeySet.load(from: self)?.signing
    }

    func setKeyGeneration(_ generation: Int) {
        defaults.set(generation, forKey: account(Constant.pkiKeyGeneration))
    }

    func setRotatedAt(_ date: TimeInterval?) {
        if let date {
            defaults.set(date, forKey: account(Constant.legacyEncryptionKeyRotatedAt))
        } else {
            defaults.removeObject(forKey: account(Constant.legacyEncryptionKeyRotatedAt))
        }
    }

    func setLegacyEncryptionKeyCryptoVersion(_ version: Int?) {
        if let version {
            defaults.set(version, forKey: account(Constant.legacyPrivateEncryptionKeyVersion))
        } else {
            defaults.removeObject(forKey: account(Constant.legacyPrivateEncryptionKeyVersion))
        }
    }

    func hasUnscopedLegacyStorage() throws -> Bool {
        for base in Self.storageBases {
            if try passwords.readData(account: base) != nil { return true }
        }
        for base in [Constant.pkiKeyGeneration, Constant.legacyEncryptionKeyRotatedAt] {
            if defaults.object(forKey: base) != nil { return true }
        }
        return false
    }

    /// Reads any unscoped legacy Keychain private keypair so callers can verify ownership
    /// against CloudKit before adopting it. Propagates `KeyStoreError` on locked Keychain.
    func readUnscopedLegacyIdentity() throws -> IdentityKeySet? {
        let encData = try passwords.readData(account: Constant.privateEncryptionKey)
        let sigData = try passwords.readData(account: Constant.privateSigningKey)
        guard let encData, let sigData else { return nil }
        guard let enc = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: encData),
              let sig = try? Curve25519.Signing.PrivateKey(rawRepresentation: sigData) else { return nil }
        return IdentityKeySet(encryption: enc, signing: sig)
    }

    /// Copies the old unscoped identity only to its verified owner. All copies complete before any
    /// unscoped item is removed, and retries delete all present unscoped keys once every item is
    /// verified in the owner's scoped slot.
    func migrateLegacyStorage() throws {
        var presentKeychainBases = [String]()
        for base in Self.storageBases {
            let scopedAccount = account(base)
            if let data = try passwords.readData(account: base) {
                presentKeychainBases.append(base)
                if try passwords.readData(account: scopedAccount) == nil {
                    try passwords.storeData(data, account: scopedAccount)
                }
            }
        }
        // Consolidate migrated individual keys into the atomic identity bundle when both are valid.
        if try passwords.readData(account: account(Constant.identityKeyBundle)) == nil,
           let encData = try passwords.readData(account: account(Constant.privateEncryptionKey)),
           let sigData = try passwords.readData(account: account(Constant.privateSigningKey)),
           let enc = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: encData),
           let sig = try? Curve25519.Signing.PrivateKey(rawRepresentation: sigData) {
            try storeIdentityBundle(encryption: enc, signing: sig)
        }
        for base in [Constant.pkiKeyGeneration, Constant.legacyEncryptionKeyRotatedAt] {
            let scopedKey = account(base)
            if defaults.object(forKey: scopedKey) == nil, let value = defaults.object(forKey: base) {
                defaults.set(value, forKey: scopedKey)
            }
            defaults.removeObject(forKey: base)
        }
        for base in presentKeychainBases {
            try passwords.deleteKey(account: base)
        }
        if defaults.string(forKey: Constant.legacyPKIOwnerRecordName) == scope.recordName {
            defaults.removeObject(forKey: Constant.legacyPKIOwnerRecordName)
        }
    }
}
