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

    var keyGeneration: Int { defaults.integer(forKey: account(Constant.pkiKeyGeneration)) }
    var rotatedAt: TimeInterval { defaults.double(forKey: account(Constant.legacyEncryptionKeyRotatedAt)) }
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
        return try readKey(Constant.privateSigningKey)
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

    /// Copies the old unscoped identity only to its already established owner. All copies
    /// complete before any unscoped item is removed, so an interrupted migration is retryable.
    func migrateLegacyStorage() throws {
        var copiedAccounts = [String]()
        for base in Self.storageBases {
            let scopedAccount = account(base)
            if try passwords.readData(account: scopedAccount) == nil,
               let data = try passwords.readData(account: base) {
                try passwords.storeData(data, account: scopedAccount)
                copiedAccounts.append(base)
            }
        }
        for base in [Constant.pkiKeyGeneration, Constant.legacyEncryptionKeyRotatedAt] {
            let scopedKey = account(base)
            if defaults.object(forKey: scopedKey) == nil, let value = defaults.object(forKey: base) {
                defaults.set(value, forKey: scopedKey)
            }
        }
        for base in copiedAccounts {
            try passwords.deleteKey(account: base)
        }
    }
}
