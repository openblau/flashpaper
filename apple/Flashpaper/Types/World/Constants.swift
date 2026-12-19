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

nonisolated struct ConstantsKeys: Sendable {
    func profileSetupKey(for recordName: String) -> String { "profile_setup.\(recordName)" }

    let currentUserName = "current_user_name"
    let currentUserAvatar = "current_user_avatar"
    let currentUserRecordName = "current_user_cloudkit_record_name"
    let previousUserRecordName = "previous_user_cloudkit_record_name"

    let privateEncryptionKey = "private_encryption_key"
    let publicEncryptionKey = "public_encryption_key"
    let privateSigningKey = "private_signing_key"
    let publicSigningKey = "public_signing_key"
    let legacyPrivateEncryptionKey = "legacy_private_encryption_key"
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
