// Constants.swift
// Copyright (c) 2020 Flashpaper, LLC

import CryptoKit
import Foundation

nonisolated struct AccountScope: Hashable, Sendable {
    let recordName: String

    init?(recordName: String?) {
        guard let recordName, !recordName.isEmpty else { return nil }
        self.recordName = recordName
    }

    static func current(defaults: UserDefaults = .standard) -> AccountScope? {
        AccountScope(recordName: defaults.string(forKey: Constant.currentUserRecordName))
    }

    var identifier: String {
        SHA256.hash(data: Data(recordName.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    func key(_ base: String) -> String {
        "icloud.\(identifier).\(base)"
    }

    static func key(_ base: String, account: String?) -> String {
        AccountScope(recordName: account)?.key(base) ?? base
    }
}

nonisolated enum AccountPreferences {
    static func autoSave(account: AccountScope? = nil, defaults: UserDefaults = .standard) -> Bool {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return false }
        return defaults.bool(forKey: scope.key(Constant.settingAutoSave))
    }

    static func setAutoSave(_ enabled: Bool, account: AccountScope? = nil, defaults: UserDefaults = .standard) {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return }
        defaults.set(enabled, forKey: scope.key(Constant.settingAutoSave))
    }

    static func showVisualizer(account: AccountScope? = nil, defaults: UserDefaults = .standard) -> Bool {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return false }
        return defaults.bool(forKey: scope.key(Constant.showVisualizer))
    }

    static func setShowVisualizer(_ enabled: Bool, account: AccountScope? = nil, defaults: UserDefaults = .standard) {
        guard let scope = account ?? AccountScope.current(defaults: defaults) else { return }
        defaults.set(enabled, forKey: scope.key(Constant.showVisualizer))
    }

    /// One-time migration binding pre-existing bare global keys strictly to `establishedAccount`
    /// and removing the bare global keys so no subsequent account can inherit them.
    static func migrateLegacy(for account: String?, defaults: UserDefaults = .standard) {
        let legacyKeys = [
            Constant.settingAutoSave,
            Constant.showVisualizer,
            Constant.autoFlushServerMessages,
            Constant.lastAutoFlushDate,
        ]
        if let scope = AccountScope(recordName: account) {
            for base in legacyKeys {
                let scoped = scope.key(base)
                if defaults.object(forKey: scoped) == nil, let value = defaults.object(forKey: base) {
                    defaults.set(value, forKey: scoped)
                }
            }
        }
        for base in legacyKeys {
            defaults.removeObject(forKey: base)
        }
    }
}

nonisolated struct ConstantsKeys: Sendable {
    func profileSetupKey(for recordName: String) -> String { "profile_setup.\(recordName)" }

    let currentUserName = "current_user_name"
    let currentUserAvatar = "current_user_avatar"
    let currentUserRecordName = "current_user_cloudkit_record_name"
    let previousUserRecordName = "previous_user_cloudkit_record_name"

    let identityKeyBundle = "identity_key_bundle_v1"
    let resetRevocationKeys = "reset_revocation_keys_v1"
    let privateEncryptionKey = "private_encryption_key"
    let publicEncryptionKey = "public_encryption_key"
    let privateSigningKey = "private_signing_key"
    let publicSigningKey = "public_signing_key"
    let legacyPrivateEncryptionKey = "legacy_private_encryption_key"
    let legacyPrivateEncryptionKeyVersion = "pki_legacy_encryption_key_crypto_version"
    let legacyPKIOwnerRecordName = "pki_legacy_owner_record_name"
    let pkiKeyGeneration = "pki_key_generation"
    let legacyEncryptionKeyRotatedAt = "pki_legacy_encryption_key_rotated_at"

    let messageSubscriptionID = "message_subscription_cloudKit_identifier"
    let userAccount = "current_user_cloudKit_account"
    let isOnboardingComplete = "onboarding_complete"

    let settingAutoSave = "automatically_save_sent_taps_to_camera_roll"
    let showVisualizer = "show_touch_visuzlier_during_gestures"

    let messagePublicSubscriptionCached = "message_public_subscription_cached"
    let databaseSubscriptionsCached = "database_subscriptions_cached_v2"
    let processedMessageRecordNames = "processed_message_record_names"
    let autoFlushServerMessages = "auto_flush_server_messages_policy"
    let lastAutoFlushDate = "last_auto_flush_server_messages_date"

    let creatorReference = "cloudkit_creator_reference"
    let creatorPredicate = "cloudkit_creator_predicate"
    let recipientPredicate = "cloudkit_recipient_predicate"
}

nonisolated let Constant = ConstantsKeys()
