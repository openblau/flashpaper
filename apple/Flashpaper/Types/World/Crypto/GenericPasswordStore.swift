// GenericPasswordStore.swift
// Copyright (c) 2020 Flashpaper, LLC

import CryptoKit
import Foundation
import Security

nonisolated struct GenericPasswordStore: Sendable {
    /// Stores or updates a CryptoKit key in the keychain as a generic password.
    func storeKey<T: GenericPasswordConvertible>(_ key: T, account: String) throws {
        // Delete any existing entry first so storeKey is a clean upsert.
        try deleteKey(account: account)

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: account,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecUseDataProtectionKeychain as String: true,
            kSecValueData as String: key.rawRepresentation,
        ]

        let status = SecItemAdd(query as CFDictionary, nil)
        guard status == errSecSuccess else {
            throw KeyStoreError(L10n.errorKeystoreUnableToStore(status.message))
        }
    }

    /// Reads a CryptoKit key from the keychain as a generic password.
    func readKey<T: GenericPasswordConvertible>(account: String) throws -> T? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccount as String: account,
            kSecUseDataProtectionKeychain as String: true,
            kSecReturnData as String: true,
        ]

        var item: CFTypeRef?
        switch SecItemCopyMatching(query as CFDictionary, &item) {
        case errSecSuccess:
            guard let data = item as? Data else { return nil }
            return try T(rawRepresentation: data)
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
        switch SecItemDelete(query as CFDictionary) {
        case errSecItemNotFound, errSecSuccess:
            break
        case let status:
            throw KeyStoreError(L10n.errorKeystoreUnexpectedDeletion(status.message))
        }
    }
}
