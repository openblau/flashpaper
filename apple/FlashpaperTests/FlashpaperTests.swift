// FlashpaperTests.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import Contacts
import ContactsUI
import CoreHaptics
import CoreImage
import CoreLocation
import CryptoKit
import Foundation
import ImageIO
import MapKit
import MediaPlayer
import Metal
import PencilKit
import Synchronization
import Testing

private actor SimulatorSuiteGate {
    static let shared = SimulatorSuiteGate()
    private var locked = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func acquire() async {
        if !locked {
            locked = true
            return
        }
        await withCheckedContinuation { continuation in
            waiters.append(continuation)
        }
    }

    func release() {
        if let next = waiters.first {
            waiters.removeFirst()
            next.resume()
        } else {
            locked = false
        }
    }
}

/// Serializes UIKit, CoreAnimation, Metal, Audio, and AVAssetWriter test suites across the
/// single iOS Simulator scene so concurrent suites cannot starve the main actor or collide on
/// shared windows/singletons on busy CI runners.
nonisolated struct SimulatorExclusiveTrait: SuiteTrait, TestScoping {
    var isRecursive: Bool { false }

    @concurrent func provideScope(
        for test: Test,
        testCase: Test.Case?,
        performing function: @concurrent @Sendable () async throws -> Void
    ) async throws {
        guard test.isSuite else {
            try await function()
            return
        }
        await SimulatorSuiteGate.shared.acquire()
        do {
            try await function()
            await SimulatorSuiteGate.shared.release()
        } catch {
            await SimulatorSuiteGate.shared.release()
            throw error
        }
    }
}

nonisolated extension Trait where Self == SimulatorExclusiveTrait {
    static var simulatorExclusive: Self { Self() }
}
import UIKit
import UserNotifications
@testable import Flashpaper

// MARK: - Cryptography & Multi-Recipient Encryption

@Suite("Public Key Cryptography", .timeLimit(.minutes(2)))
struct PublicKeyCryptographyTests {
    private let pki = PublicKeyCryptography()

    @Test func `encrypt and decrypt round-trip preserves exact bytes`() throws {
        let aliceSigning = Curve25519.Signing.PrivateKey()
        let bobEncryption = Curve25519.KeyAgreement.PrivateKey()
        let payload = Data("Hello Flashpaper iOS 26!".utf8) + Data(repeating: 0xAB, count: 4096)

        let sealed = try pki.encrypt(payload, to: bobEncryption.publicKey, signedBy: aliceSigning)
        let decrypted = try pki.decrypt(sealed, using: bobEncryption, from: aliceSigning.publicKey)

        #expect(decrypted == payload)
    }

    @Test func `multi-recipient broadcast isolates each recipient's sealed message`() throws {
        let senderSigning = Curve25519.Signing.PrivateKey()
        let recipients = (0 ..< 4).map { _ in Curve25519.KeyAgreement.PrivateKey() }
        let payload = Data("Shared group media payload".utf8)

        let sealedMessages = try recipients.map { recipient in
            try pki.encrypt(payload, to: recipient.publicKey, signedBy: senderSigning)
        }

        // Ephemeral keys and ciphertexts must be unique per recipient.
        let uniqueEphemeralKeys = Set(sealedMessages.map(\.ephemeralPublicKeyData))
        #expect(uniqueEphemeralKeys.count == recipients.count)

        for (index, recipient) in recipients.enumerated() {
            let decrypted = try pki.decrypt(
                sealedMessages[index],
                using: recipient,
                from: senderSigning.publicKey
            )
            #expect(decrypted == payload)

            // Another recipient cannot decrypt this recipient's sealed message.
            let otherRecipient = recipients[(index + 1) % recipients.count]
            #expect(throws: PublicKeyCryptography.DecryptionErrors.authenticationError) {
                _ = try pki.decrypt(
                    sealedMessages[index],
                    using: otherRecipient,
                    from: senderSigning.publicKey
                )
            }
        }
    }

    @Test func `tampered ciphertext fails authentication without crashing`() throws {
        let aliceSigning = Curve25519.Signing.PrivateKey()
        let bobEncryption = Curve25519.KeyAgreement.PrivateKey()
        let sealed = try pki.encrypt(Data("secret".utf8), to: bobEncryption.publicKey, signedBy: aliceSigning)

        var badCiphertext = sealed.ciphertextData
        badCiphertext[0] ^= 0xFF
        let tampered = SealedMessage(
            ephemeralPublicKeyData: sealed.ephemeralPublicKeyData,
            ciphertextData: badCiphertext,
            signatureData: sealed.signatureData
        )

        #expect(throws: PublicKeyCryptography.DecryptionErrors.authenticationError) {
            _ = try pki.decrypt(tampered, using: bobEncryption, from: aliceSigning.publicKey)
        }
    }

    @Test func `malformed ciphertext with valid signature throws invalidCiphertext`() throws {
        let aliceSigning = Curve25519.Signing.PrivateKey()
        let bobEncryption = Curve25519.KeyAgreement.PrivateKey()
        let ephemeral = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let truncatedCiphertext = Data([0x01, 0x02, 0x03]) // Too short for ChaChaPoly combined box
        let signature = try aliceSigning.signature(
            for: truncatedCiphertext + ephemeral + bobEncryption.publicKey.rawRepresentation
        )
        let malformed = SealedMessage(
            ephemeralPublicKeyData: ephemeral,
            ciphertextData: truncatedCiphertext,
            signatureData: signature
        )

        #expect(throws: PublicKeyCryptography.DecryptionErrors.invalidCiphertext) {
            _ = try pki.decrypt(malformed, using: bobEncryption, from: aliceSigning.publicKey)
        }
    }

    @Test func `wrong sender signing key fails authentication`() throws {
        let aliceSigning = Curve25519.Signing.PrivateKey()
        let mallorySigning = Curve25519.Signing.PrivateKey()
        let bobEncryption = Curve25519.KeyAgreement.PrivateKey()
        let sealed = try pki.encrypt(Data("authentic".utf8), to: bobEncryption.publicKey, signedBy: aliceSigning)

        #expect(throws: PublicKeyCryptography.DecryptionErrors.authenticationError) {
            _ = try pki.decrypt(sealed, using: bobEncryption, from: mallorySigning.publicKey)
        }
    }

    @Test func `ContiguousBytes dataRepresentation safely copies bytes`() {
        let key = Curve25519.KeyAgreement.PrivateKey()
        let copied = key.rawRepresentation.dataRepresentation
        #expect(copied == key.rawRepresentation)
        #expect(copied.count == 32)
    }

    @Test func `GenericPasswordStore upserts and reads Curve25519 keys`() throws {
        let store = GenericPasswordStore()
        let account = "app.flashpaper.tests.key.\(UUID().uuidString)"
        defer { try? store.deleteKey(account: account) }

        let key1 = Curve25519.KeyAgreement.PrivateKey()
        let key2 = Curve25519.KeyAgreement.PrivateKey()

        try store.storeKey(key1, account: account)
        let read1: Curve25519.KeyAgreement.PrivateKey? = try store.readKey(account: account)
        #expect(read1?.rawRepresentation == key1.rawRepresentation)

        // Calling storeKey again must upsert instead of failing with errSecDuplicateItem.
        try store.storeKey(key2, account: account)
        let read2: Curve25519.KeyAgreement.PrivateKey? = try store.readKey(account: account)
        #expect(read2?.rawRepresentation == key2.rawRepresentation)
    }
}

// MARK: - Identity and Subscription Fakes

/// A device-local keychain. Writes to `failingAccounts` fail the way a locked or full keychain does.
nonisolated private final class InMemoryKeychain: @unchecked Sendable {
    private let lock = NSLock()
    private var items = [String: Data]()
    private var failing = Set<String>()

    func failWrites(to accounts: Set<String>) {
        lock.withLock { failing = accounts }
    }

    private static func account(_ query: CFDictionary) -> String {
        ((query as NSDictionary)[kSecAttrAccount as String] as? String) ?? ""
    }

    var client: KeychainClient {
        KeychainClient(
            add: { query in
                self.lock.withLock {
                    let account = Self.account(query)
                    guard !self.failing.contains(account) else { return errSecAuthFailed }
                    guard self.items[account] == nil else { return errSecDuplicateItem }
                    self.items[account] = (query as NSDictionary)[kSecValueData as String] as? Data
                    return errSecSuccess
                }
            },
            copy: { query, result in
                self.lock.withLock {
                    guard let data = self.items[Self.account(query)] else { return errSecItemNotFound }
                    result?.pointee = data as CFData
                    return errSecSuccess
                }
            },
            update: { query, attributes in
                self.lock.withLock {
                    let account = Self.account(query)
                    guard !self.failing.contains(account) else { return errSecAuthFailed }
                    guard self.items[account] != nil else { return errSecItemNotFound }
                    self.items[account] = (attributes as NSDictionary)[kSecValueData as String] as? Data
                    return errSecSuccess
                }
            },
            delete: { query in
                self.lock.withLock {
                    self.items[Self.account(query)] = nil
                    return errSecSuccess
                }
            }
        )
    }
}

/// One account's PublicKey record with CloudKit's `.ifServerRecordUnchanged` save semantics.
nonisolated private final class FakePublicKeyDirectory: PublicKeyDirectory, @unchecked Sendable {
    private static let versionKey = "fakeServerVersion"
    private let lock = NSLock()
    private var stored: CKRecord?
    private var version = 0
    private var failures = [Error]()
    private var beforeNextSave: (@Sendable () async -> Void)?
    private(set) var saveCount = 0

    var published: CKRecord? { lock.withLock { stored?.copy() as? CKRecord } }

    func failNextSave(with error: Error) {
        lock.withLock { failures.append(error) }
    }

    /// Lets another device's write land between this device's read and its save.
    func beforeNextSave(_ work: @escaping @Sendable () async -> Void) {
        lock.withLock { beforeNextSave = work }
    }

    func ownedRecord(for _: CKRecord.ID) async throws -> CKRecord? {
        lock.withLock {
            guard let copy = stored?.copy() as? CKRecord else { return nil }
            copy[Self.versionKey] = NSNumber(value: version)
            return copy
        }
    }

    func newRecord(for userID: CKRecord.ID) async throws -> CKRecord {
        CKRecord(recordType: .publicKey, recordID: CKContainer.publicKeyRecordID(for: userID))
    }

    func saveIfUnchanged(_ record: CKRecord, owner _: CKRecord.ID) async throws -> CKRecord {
        let hook = lock.withLock {
            defer { beforeNextSave = nil }
            return beforeNextSave
        }
        if let hook { await hook() }
        return try lock.withLock {
            if !failures.isEmpty { throw failures.removeFirst() }
            let base = (record[Self.versionKey] as? NSNumber)?.intValue
            if stored != nil, base != version { throw CKError(.serverRecordChanged) }
            if stored == nil, base != nil { throw CKError(.unknownItem) }
            version += 1
            saveCount += 1
            let saved = record.copy() as! CKRecord
            saved[Self.versionKey] = nil
            stored = saved
            return saved.copy() as! CKRecord
        }
    }
}

/// One phone: its own keychain and defaults, signed in to the shared account.
nonisolated private struct IdentityDevice: @unchecked Sendable {
    let keychain = InMemoryKeychain()
    let suite = UUID().uuidString
    let defaults: UserDefaults
    let store: IdentityKeyStore
    let synchronizer: IdentitySynchronizer

    init(account: String, directory: FakePublicKeyDirectory) throws {
        defaults = try #require(UserDefaults(suiteName: suite))
        store = try #require(IdentityKeyStore(
            recordName: account,
            defaults: defaults,
            passwords: GenericPasswordStore(client: keychain.client)
        ))
        synchronizer = IdentitySynchronizer(
            store: store,
            directory: directory,
            creatorReference: CKRecord.Reference(recordID: CKRecord.ID(recordName: account), action: .none)
        )
    }

    var keys: IdentityKeySet? { try? IdentityKeySet.load(from: store) }

    func sync(reset: Bool = false) async throws {
        try await synchronizer.sync(reset: reset)
    }

    func syncIgnoringError(reset: Bool = false) async -> Error? {
        do {
            try await synchronizer.sync(reset: reset)
            return nil
        } catch {
            return error
        }
    }

    func publishedMatches(_ record: CKRecord?) -> Bool {
        guard let keys else { return false }
        return keys.matches(
            encryption: record?[CryptoKey.encryption] as? Data ?? Data(),
            signing: record?[CryptoKey.signing] as? Data ?? Data()
        )
    }

    func remove() { defaults.removePersistentDomain(forName: suite) }
}

nonisolated private final class FakeSubscriptionServer: @unchecked Sendable {
    private let lock = NSLock()
    private var registered: [CKDatabase.Scope: Set<CKSubscription.ID>]
    private(set) var log = [String]()
    var dropsSaves = false

    init(_ registered: [CKDatabase.Scope: Set<CKSubscription.ID>] = [:]) {
        self.registered = registered
    }

    func ids(_ scope: CKDatabase.Scope) -> Set<CKSubscription.ID> {
        lock.withLock { registered[scope] ?? [] }
    }

    var client: SubscriptionClient {
        SubscriptionClient(
            existing: { scope in
                self.lock.withLock {
                    self.log.append("read \(scope.rawValue)")
                    return self.registered[scope] ?? []
                }
            },
            save: { subscription, scope in
                self.lock.withLock {
                    self.log.append("save \(subscription.subscriptionID)")
                    if !self.dropsSaves { self.registered[scope, default: []].insert(subscription.subscriptionID) }
                }
            },
            delete: { id, scope in
                self.lock.withLock {
                    self.log.append("delete \(id)")
                    self.registered[scope]?.remove(id)
                }
            }
        )
    }
}

// MARK: - CloudKit Identity and Account Transitions

@Suite("CloudKit Identity and Account Transitions", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct CloudKitIdentityTransitionTests {
    @Test func `account namespaces isolate keys inbox invitations and processed deliveries`() throws {
        let a = try #require(AccountScope(recordName: "_accountA"))
        let b = try #require(AccountScope(recordName: "_accountB"))
        #expect(a.identifier != b.identifier)
        #expect(a.key(Constant.privateEncryptionKey) != b.key(Constant.privateEncryptionKey))
        #expect(!a.key(Constant.privateEncryptionKey).contains(a.recordName))

        let base = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: base) }
        let legacy = base.appendingPathComponent("inbox", isDirectory: true)
        try FileManager.default.createDirectory(at: legacy, withIntermediateDirectories: true)
        try Data("account-a".utf8).write(to: legacy.appendingPathComponent("a.heic"))
        try URL.migrateLegacyInbox(base: base, account: a.recordName)
        let inboxA = URL.inboxURL(base: base, account: a.recordName)
        let inboxB = URL.inboxURL(base: base, account: b.recordName)
        #expect(inboxA != inboxB)
        #expect(try Data(contentsOf: inboxA.appendingPathComponent("a.heic")) == Data("account-a".utf8))

        try FileManager.default.createDirectory(at: legacy, withIntermediateDirectories: true)
        try Data("account-b".utf8).write(to: legacy.appendingPathComponent("b.heic"))
        try URL.migrateLegacyInbox(base: base, account: b.recordName)
        #expect(try Data(contentsOf: inboxB.appendingPathComponent("b.heic")) == Data("account-b".utf8))
        #expect(try Data(contentsOf: inboxA.appendingPathComponent("a.heic")) == Data("account-a".utf8))
        #expect(GroupInvitationInbox.storageURL(base: base, account: a.recordName)
            != GroupInvitationInbox.storageURL(base: base, account: b.recordName))

        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        ProcessedMessageStore(account: a.recordName).markProcessed(["same-record"], defaults: defaults)
        #expect(ProcessedMessageStore(account: a.recordName).contains("same-record", defaults: defaults))
        #expect(!ProcessedMessageStore(account: b.recordName).contains("same-record", defaults: defaults))
        #expect(AccountScope.key(Constant.databaseSubscriptionsCached, account: a.recordName)
            != AccountScope.key(Constant.databaseSubscriptionsCached, account: b.recordName))
    }

    @Test func `failed keychain replacement never deletes or replaces the old item`() {
        let operations = Mutex<[String]>([])
        let client = KeychainClient(
            add: { _ in
                operations.withLock { $0.append("add") }
                return errSecSuccess
            },
            copy: { _, _ in errSecItemNotFound },
            update: { _, _ in
                operations.withLock { $0.append("update") }
                return errSecAuthFailed
            },
            delete: { _ in
                operations.withLock { $0.append("delete") }
                return errSecSuccess
            }
        )
        let store = GenericPasswordStore(client: client)
        #expect(throws: KeyStoreError.self) {
            try store.storeKey(Curve25519.KeyAgreement.PrivateKey(), account: "synthetic")
        }
        #expect(operations.withLock { $0 } == ["update"])
    }

    @Test func `temporary keychain read failure is not an absent identity`() throws {
        let client = KeychainClient(
            add: { _ in errSecSuccess },
            copy: { _, _ in errSecInteractionNotAllowed },
            update: { _, _ in errSecSuccess },
            delete: { _ in errSecSuccess }
        )
        let passwords = GenericPasswordStore(client: client)
        let store = try #require(IdentityKeyStore(recordName: "_locked", passwords: passwords))
        #expect(throws: KeyStoreError.self) {
            let _: Curve25519.KeyAgreement.PrivateKey? = try store.readKey(Constant.privateEncryptionKey)
        }
        #expect(throws: KeyStoreError.self) {
            _ = try IdentityKeySet.load(from: store)
        }
    }

    @Test func `staged identity and generation metadata recover without touching active keys`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = try #require(IdentityKeyStore(recordName: "_\(UUID().uuidString)", defaults: defaults))
        let other = try #require(IdentityKeyStore(recordName: "_other", defaults: defaults))
        let active = IdentityKeySet()
        let candidate = IdentityKeySet()
        try store.storeKey(active.encryption, base: Constant.privateEncryptionKey)
        try store.storeKey(active.signing, base: Constant.privateSigningKey)
        try active.repairCachedPublicKeys(in: store)
        let journal = IdentityUpdateJournal(
            keys: candidate,
            previousSigning: active.publicSigning,
            generation: CKContainer.currentKeyGeneration,
            rotatedAt: 123,
            reset: false
        )
        defer {
            for base in IdentityKeyStore.storageBases {
                try? store.deleteKey(base)
                try? store.deleteStagedKey(base, update: journal.id)
            }
        }

        try await candidate.stage(in: store, update: journal.id)
        #expect(try IdentityKeySet.load(from: store) == active)
        #expect(try IdentityKeySet.load(from: store, update: journal.id) == candidate)
        #expect(journal.previousSigning == active.publicSigning.rawRepresentation)
        let encoded = try JSONEncoder().encode(journal)
        #expect(try JSONDecoder().decode(IdentityUpdateJournal.self, from: encoded) == journal)
        defaults.set(encoded, forKey: store.account("identity_update_journal_v1"))
        #expect(store.hasPendingIdentityUpdate)
        defaults.removeObject(forKey: store.account("identity_update_journal_v1"))
        #expect(!store.hasPendingIdentityUpdate)

        store.setKeyGeneration(2)
        store.setRotatedAt(123)
        #expect(store.keyGeneration == 2)
        #expect(store.rotatedAt == 123)
        #expect(other.keyGeneration == 0)
        #expect(other.rotatedAt == 0)
    }

    @Test func `publication readback requires current keys crypto version and previous signer`() {
        let keys = IdentityKeySet()
        let previous = Curve25519.Signing.PrivateKey().publicKey
        let record = CKRecord(recordType: .publicKey)
        record[CryptoKey.encryption] = keys.publicEncryption.rawRepresentation
        record[CryptoKey.signing] = keys.publicSigning.rawRepresentation
        record[CryptoKey.previousSigning] = previous.rawRepresentation
        record[CryptoKey.cryptoVersion] = NSNumber(value: CKContainer.currentCryptoProtocolVersion)
        record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        #expect(CKContainer.publicationFieldsMatch(
            record,
            encryption: keys.publicEncryption.rawRepresentation,
            signing: keys.publicSigning.rawRepresentation,
            previousSigning: previous.rawRepresentation
        ))
        record[CryptoKey.previousSigning] = nil
        #expect(!CKContainer.publicationFieldsMatch(
            record,
            encryption: keys.publicEncryption.rawRepresentation,
            signing: keys.publicSigning.rawRepresentation,
            previousSigning: previous.rawRepresentation
        ))
        record[CryptoKey.cryptoVersion] = nil
        #expect(!CKContainer.publicationFieldsMatch(
            record,
            encryption: keys.publicEncryption.rawRepresentation,
            signing: keys.publicSigning.rawRepresentation,
            previousSigning: nil
        ))
    }

    @Test func `public key and alias records require matching CloudKit ownership`() {
        let me = CKRecord.ID(recordName: "_me")
        let other = CKRecord.ID(recordName: "_other")
        #expect(CKRecord.validPublicKeyMetadata(
            creatorRecordName: CKCurrentUserDefaultName,
            referenceRecordName: me.recordName,
            expectedUserID: me,
            currentUserID: me
        ))
        #expect(!CKRecord.validPublicKeyMetadata(
            creatorRecordName: other.recordName,
            referenceRecordName: me.recordName,
            expectedUserID: me,
            currentUserID: me
        ))
        #expect(!CKRecord.validPublicKeyMetadata(
            creatorRecordName: CKCurrentUserDefaultName,
            referenceRecordName: other.recordName,
            expectedUserID: me,
            currentUserID: me
        ))
        #expect(CKRecord.validUserAliasMetadata(
            creatorRecordName: me.recordName,
            referenceRecordName: me.recordName,
            expectedUserID: me,
            currentUserID: other
        ))
        #expect(!CKRecord.validUserAliasMetadata(
            creatorRecordName: other.recordName,
            referenceRecordName: me.recordName,
            expectedUserID: me,
            currentUserID: me
        ))
    }

    @Test func `legacy grace retirement waits for peers and preserves missing timestamps`() {
        let now: TimeInterval = 1_800_000_000
        let min = CKContainer.legacyKeyMinGraceSeconds
        let max = CKContainer.legacyKeyMaxGraceSeconds
        #expect(!LegacyKeyGrace.shouldRetire(rotatedAt: now - min + 1, hasLegacyPeers: false, now: now, minimum: min, maximum: max))
        #expect(LegacyKeyGrace.shouldRetire(rotatedAt: now - min, hasLegacyPeers: false, now: now, minimum: min, maximum: max))
        #expect(!LegacyKeyGrace.shouldRetire(rotatedAt: now - min, hasLegacyPeers: true, now: now, minimum: min, maximum: max))
        #expect(LegacyKeyGrace.shouldRetire(rotatedAt: now - max, hasLegacyPeers: true, now: now, minimum: min, maximum: max))
        #expect(!LegacyKeyGrace.shouldRetire(rotatedAt: 0, hasLegacyPeers: false, now: now, minimum: min, maximum: max))
        #expect(LegacyKeyGrace.includesLegacyKey(rotatedAt: 0, now: now, maximum: max))
        #expect(!LegacyKeyGrace.includesLegacyKey(rotatedAt: now - max, now: now, maximum: max))
    }

    @Test func `mixed version messages authenticate in both directions with consistent context`() throws {
        let pki = PublicKeyCryptography()
        let sender = Curve25519.Signing.PrivateKey()
        let recipient = Curve25519.KeyAgreement.PrivateKey()
        let payload = Data("mixed-version".utf8)
        let legacyAAD = MessageCryptoPolicy.aad(
            recipientCryptoVersion: 1,
            scope: .private,
            groupRecordName: "group",
            recipientRecordName: "recipient"
        )
        #expect(legacyAAD.isEmpty)
        let legacy = try pki.encrypt(payload, to: recipient.publicKey, signedBy: sender, authenticating: legacyAAD)
        #expect(try pki.decrypt(legacy, using: recipient, from: sender.publicKey, authenticating: legacyAAD) == payload)

        let currentAAD = MessageCryptoPolicy.aad(
            recipientCryptoVersion: CKContainer.currentCryptoProtocolVersion,
            scope: .private,
            groupRecordName: "group",
            recipientRecordName: "recipient"
        )
        #expect(currentAAD == CKContainer.messageContextAAD(groupRecordName: "group", recipientRecordName: "recipient"))
        let current = try pki.encrypt(payload, to: recipient.publicKey, signedBy: sender, authenticating: currentAAD)
        #expect(try pki.decrypt(current, using: recipient, from: sender.publicKey, authenticating: currentAAD) == payload)
        #expect(throws: PublicKeyCryptography.DecryptionErrors.authenticationError) {
            _ = try pki.decrypt(current, using: recipient, from: sender.publicKey, authenticating: Data())
        }
        #expect(MessageCryptoPolicy.allowsLegacyUnbound(senderCryptoVersion: 1, usedPreviousSigning: false))
        #expect(MessageCryptoPolicy.allowsLegacyUnbound(senderCryptoVersion: 2, usedPreviousSigning: true))
        #expect(!MessageCryptoPolicy.allowsLegacyUnbound(senderCryptoVersion: 2, usedPreviousSigning: false))
        #expect(MessageCryptoPolicy.aad(
            recipientCryptoVersion: 2,
            scope: .public,
            groupRecordName: "not-used",
            recipientRecordName: "recipient"
        ) == CKContainer.messageContextAAD(groupRecordName: nil, recipientRecordName: "recipient"))
    }

    @Test func `nonpublic deliveries require exact group parent zone and scope`() {
        let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
        let group = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "group", zoneID: zone))
        let message = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "message", zoneID: zone))
        message.setParent(group)
        #expect(MessageCryptoPolicy.hasValidParent(message, group: group, scope: .private))
        #expect(!MessageCryptoPolicy.hasValidParent(message, group: group, scope: .shared))
        #expect(!MessageCryptoPolicy.hasValidParent(message, group: group, scope: .public))

        let withoutParent = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "other", zoneID: zone))
        #expect(!MessageCryptoPolicy.hasValidParent(withoutParent, group: group, scope: .private))
        let otherZone = CKRecordZone.ID(zoneName: "OtherZone", ownerName: CKCurrentUserDefaultName)
        let otherGroup = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "other-group", zoneID: otherZone))
        let wrongZone = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "wrong", zoneID: otherZone))
        wrongZone.setParent(otherGroup)
        #expect(!MessageCryptoPolicy.hasValidParent(wrongZone, group: group, scope: .private))
    }

    @Test func `group identity includes database scope as well as zone and record name`() {
        let id = CKRecord.ID(recordName: "same", zoneID: CKRecordZone.ID(zoneName: "SharedZone", ownerName: "_owner"))
        let privateRecord = CKRecord(recordType: .group, recordID: id)
        let sharedRecord = CKRecord(recordType: .group, recordID: id)
        let both = CKContainer.deduplicatedSortedGroups([privateRecord, sharedRecord], scopes: [.private, .shared])
        #expect(both.count == 2)
        let one = CKContainer.deduplicatedSortedGroups([privateRecord, sharedRecord], scopes: [.private, .private])
        #expect(one.count == 1)
        #expect(ScopedCloudKitRecordID(scope: .private, recordID: id)
            != ScopedCloudKitRecordID(scope: .shared, recordID: id))
    }

    @Test func `owner actions require verified zone creator and group reference`() {
        let me = CKRecord.ID(recordName: "_me")
        #expect(CKRecord.matchesGroupOwnership(
            zoneOwnerName: CKCurrentUserDefaultName,
            creatorRecordName: CKCurrentUserDefaultName,
            referenceRecordName: me.recordName,
            currentUserID: me
        ))
        #expect(!CKRecord.matchesGroupOwnership(
            zoneOwnerName: CKCurrentUserDefaultName,
            creatorRecordName: CKCurrentUserDefaultName,
            referenceRecordName: "_other",
            currentUserID: me
        ))
        #expect(!CKRecord.matchesGroupOwnership(
            zoneOwnerName: "_other",
            creatorRecordName: me.recordName,
            referenceRecordName: me.recordName,
            currentUserID: me
        ))
        #expect(!CKRecord.matchesGroupOwnership(
            zoneOwnerName: me.recordName,
            creatorRecordName: "_other",
            referenceRecordName: me.recordName,
            currentUserID: me
        ))
    }

    @Test func `reset removes every subscription then saves and verifies both required registrations`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let privateID = CKContainer.privateDBSubscriptionID
        let sharedID = CKContainer.sharedDBSubscriptionID
        let server = FakeSubscriptionServer([.private: [privateID], .shared: [sharedID], .public: ["legacy-public"]])
        let cacheKey = AccountScope.key(Constant.databaseSubscriptionsCached, account: "_A")
        defaults.set(true, forKey: cacheKey)

        await CKContainer.removeAllSubscriptions(client: server.client, defaults: defaults, account: "_A")
        #expect(server.ids(.private).isEmpty && server.ids(.shared).isEmpty && server.ids(.public).isEmpty)
        #expect(defaults.object(forKey: cacheKey) == nil)

        let log = server.log.count
        let restored = await CKContainer.reconcileInboxSubscriptions(
            client: server.client, forceRefresh: true, defaults: defaults, cacheKey: cacheKey
        )
        #expect(restored)
        #expect(server.ids(.private) == [privateID])
        #expect(server.ids(.shared) == [sharedID])
        let steps = Array(server.log[log...])
        let lastSave = try #require(steps.lastIndex { $0.hasPrefix("save") })
        #expect(steps.filter { $0.hasPrefix("save") } == ["save \(privateID)", "save \(sharedID)"])
        // Both scopes are read back from the server after the saves, before the flag is written.
        #expect(steps[(lastSave + 1)...].sorted() == ["read \(CKDatabase.Scope.private.rawValue)", "read \(CKDatabase.Scope.shared.rawValue)"].sorted())
        #expect(defaults.bool(forKey: cacheKey))
    }

    @Test func `a stale subscription flag never suppresses server reconciliation`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let cacheKey = AccountScope.key(Constant.databaseSubscriptionsCached, account: "_A")
        defaults.set(true, forKey: cacheKey)

        // The flag says both exist, but the server lost them (restore, deletion, another device's reset).
        let server = FakeSubscriptionServer()
        #expect(await CKContainer.reconcileInboxSubscriptions(
            client: server.client, forceRefresh: false, defaults: defaults, cacheKey: cacheKey
        ))
        #expect(server.ids(.private) == [CKContainer.privateDBSubscriptionID])
        #expect(server.ids(.shared) == [CKContainer.sharedDBSubscriptionID])

        // Registered subscriptions are not saved again.
        let saves = server.log.filter { $0.hasPrefix("save") }.count
        #expect(await CKContainer.reconcileInboxSubscriptions(
            client: server.client, forceRefresh: false, defaults: defaults, cacheKey: cacheKey
        ))
        #expect(server.log.filter { $0.hasPrefix("save") }.count == saves)

        // A save the server silently drops is caught by the read-back and clears the flag.
        let dropping = FakeSubscriptionServer()
        dropping.dropsSaves = true
        #expect(!(await CKContainer.reconcileInboxSubscriptions(
            client: dropping.client, forceRefresh: false, defaults: defaults, cacheKey: cacheKey
        )))
        #expect(defaults.object(forKey: cacheKey) == nil)
    }

    nonisolated enum SubscriptionFailure: CaseIterable { case lookup, save, verification }

    @Test(arguments: [CKDatabase.Scope.private, .shared], SubscriptionFailure.allCases)
    func subscriptionFailureStillRepairsAndVerifiesOtherScope(_ unavailable: CKDatabase.Scope,
                                                              _ failure: SubscriptionFailure) async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let cacheKey = AccountScope.key(Constant.databaseSubscriptionsCached, account: "_A")
        defaults.set(true, forKey: cacheKey)
        let server = FakeSubscriptionServer()
        let base = server.client
        var client = base
        client.existing = { scope in
            let ids = try await base.existing(scope)
            if scope == unavailable, failure == .lookup || (failure == .verification && !ids.isEmpty) {
                throw CKError(.networkFailure)
            }
            return ids
        }
        client.save = { subscription, scope in
            if scope == unavailable, failure == .save { throw CKError(.networkFailure) }
            try await base.save(subscription, scope)
        }

        #expect(!(await CKContainer.reconcileInboxSubscriptions(
            client: client, forceRefresh: false, defaults: defaults, cacheKey: cacheKey
        )))
        #expect(defaults.object(forKey: cacheKey) == nil)
        let healthy: CKDatabase.Scope = unavailable == .private ? .shared : .private
        let id = healthy == .shared ? CKContainer.sharedDBSubscriptionID : CKContainer.privateDBSubscriptionID
        #expect(server.ids(healthy) == [id])
        #expect(server.log.filter { $0 == "read \(healthy.rawValue)" }.count == 2)

        #expect(await CKContainer.reconcileInboxSubscriptions(
            client: base, forceRefresh: false, defaults: defaults, cacheKey: cacheKey
        ))
        #expect(defaults.bool(forKey: cacheKey))
        #expect(server.log.filter { $0 == "save \(id)" }.count == 1)
    }

    @Test @MainActor func `iCloud account change clears the cached identity and adopts the new account`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.creator] = CKRecord.Reference(recordID: .init(recordName: "_A"), action: .none)
        profile[UserAliasKey.name] = "Jo Chen"
        defaults.set("_A", forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: profile), forKey: Constant.userAccount)
        defaults.set("Jo Chen", forKey: Constant.currentUserName)
        defaults.set(Data([1, 2, 3]), forKey: Constant.currentUserAvatar)
        #expect(CKContainer.cachedUserRecordID(defaults: defaults)?.recordName == "_A")

        var resets = [String?]()
        await CKContainer.clearAccountSession(defaults: defaults, migrate: { _ in }, resetServices: { resets.append($0) })
        #expect(CKContainer.cachedUserRecordID(defaults: defaults) == nil)
        for key in [Constant.userAccount, Constant.currentUserName, Constant.currentUserAvatar] {
            #expect(defaults.object(forKey: key) == nil)
        }
        #expect(ProfileName.cachedSender(defaults: defaults) == nil)
        #expect(resets == [nil])

        // The refresh then reads the signed-in account from CloudKit, which is now B.
        let established = CKContainer.establishedAccount(defaults: defaults)
        #expect(established == "_A")
        await CKContainer.prepareAccountScope(
            for: CKRecord.ID(recordName: "_B"), establishedAccount: established,
            defaults: defaults, migrate: { _ in }, resetServices: { resets.append($0) }
        )
        #expect(CKContainer.cachedUserRecordID(defaults: defaults)?.recordName == "_B")
        #expect(defaults.string(forKey: Constant.previousUserRecordName) == "_A")
        #expect(defaults.object(forKey: Constant.userAccount) == nil)
        #expect(resets == [nil, nil, "_B"])

        // Signing back in to the same account keeps its services.
        await CKContainer.prepareAccountScope(
            for: CKRecord.ID(recordName: "_B"), establishedAccount: CKContainer.establishedAccount(defaults: defaults),
            defaults: defaults, migrate: { _ in }, resetServices: { resets.append($0) }
        )
        #expect(resets == [nil, nil, "_B"])
    }

    @Test @MainActor func `account change resets subjects sender names pairing and invitations`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let restoreAccount = AccountScope.current()?.recordName
        let previous = (Current.cloudKitUserSubject.value, Current.cloudKitGroupsSubject.value,
                        Current.cloudKitFriendsSubject.value, Current.cloudKitSelectedGroupSubject.value)

        let user = CKRecord(recordType: .userAlias)
        let group = CKRecord(recordType: "Group")
        Current.cloudKitUserSubject.send(user)
        Current.cloudKitGroupsSubject.send([group])
        Current.cloudKitFriendsSubject.send([FriendContact(recordName: "_sender", displayName: "Jo Chen")])
        Current.cloudKitSelectedGroupSubject.send(group)
        Current.outboxRecordsSubject.send([CKRecord(recordType: .message)])
        Current.loadingInitialGroups.send(false)
        Current.identityConflictSubject.send(true)
        let clip = URL.temporaryDirectory.appendingPathComponent("\(UUID().uuidString).mov")
        // Account A's inbox snapshot names a file no other test can publish, so the checks below can
        // tell it apart from inbox loads that suites running alongside this one publish. The file is
        // never created, so a playback deck elsewhere that sees this snapshot skips it.
        let accountAInbox = URL.temporaryDirectory.appendingPathComponent("account-a-inbox-\(UUID().uuidString).mov")
        Current.inboxURLsSubject.send(.completedFetching([accountAInbox]))
        try Data([0]).write(to: clip)
        defer { try? FileManager.default.removeItem(at: clip) }
        MovieSender.attach("_sender", to: clip)
        MovieSender.remember([FriendContact(recordName: "_sender", displayName: "Jo Chen")], viewer: "_A")
        #expect(MovieSender.name(for: clip, account: "_A") == "Jo Chen")
        await GroupInvitationInbox.shared.switchAccount(to: "_A")
        GroupInvitationInbox.errorMessage.send("Account A invitation failed")
        let bridge = NotificationCenterBridge(
            add: { _ in }, setBadgeCount: { _ in }, deliveredRequests: { [] }, removeDelivered: { _ in }
        )
        let notifications = InboxNotificationReconciler(defaults: defaults, bridge: bridge, account: "_A")
        notifications.recordPendingPeerMedia("account-a-media")

        // The inbox subject is process-wide, and other suites' inbox loads may publish to it while the
        // reset awaits. Record what is published during the switch instead of reading only the end state.
        var inboxStates = [InboxRequestState]()
        let inboxObserver = Current.inboxURLsSubject.dropFirst().sink { inboxStates.append($0) }
        await CKContainer.prepareAccountScope(
            for: CKRecord.ID(recordName: "_B"), establishedAccount: "_A", defaults: defaults, migrate: { _ in },
            resetServices: { await CKContainer.resetAccountServices(account: $0, notifications: notifications) }
        )
        inboxObserver.cancel()

        #expect(Current.cloudKitUserSubject.value == nil)
        #expect(Current.cloudKitGroupsSubject.value == nil)
        #expect(Current.cloudKitFriendsSubject.value == nil)
        #expect(Current.cloudKitSelectedGroupSubject.value == nil)
        #expect(Current.outboxRecordsSubject.value == nil)
        func isAccountASnapshot(_ state: InboxRequestState) -> Bool {
            if case let .completedFetching(urls) = state { urls?.contains(accountAInbox) == true } else { false }
        }
        // Each of the two service resets (no account, then B) clears the inbox to idle...
        #expect(inboxStates.count(where: { $0 == .idle }) >= 2, "The account reset did not clear the inbox")
        // ...and account A's snapshot is never republished or left behind.
        #expect(!inboxStates.contains(where: isAccountASnapshot), "Inbox republished account A's snapshot")
        #expect(!isAccountASnapshot(Current.inboxURLsSubject.value), "Inbox kept account A's snapshot")
        #expect(Current.loadingInitialGroups.value)
        #expect(!Current.identityConflictSubject.value)
        #expect(MovieSender.name(for: clip, account: "_A") == nil)
        #expect(MovieSender.name(for: clip, account: "_B") == nil)
        #expect(PeerPush.shared.registration == nil)
        #expect(GroupInvitationInbox.errorMessage.value == nil)
        #expect(notifications.pendingPeerMediaIDs().isEmpty)

        Current.cloudKitUserSubject.send(previous.0)
        Current.cloudKitGroupsSubject.send(previous.1)
        Current.cloudKitFriendsSubject.send(previous.2)
        Current.cloudKitSelectedGroupSubject.send(previous.3)
        await GroupInvitationInbox.shared.switchAccount(to: restoreAccount)
    }

    @Test @MainActor func `an iCloud change that keeps the same account scopes its services back to it`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let restoreAccount = AccountScope.current()?.recordName
        defaults.set("_A", forKey: Constant.currentUserRecordName)
        let bridge = NotificationCenterBridge(
            add: { _ in }, setBadgeCount: { _ in }, deliveredRequests: { [] }, removeDelivered: { _ in }
        )
        let notifications = InboxNotificationReconciler(defaults: defaults, bridge: bridge, account: "_A")
        notifications.recordPendingPeerMedia("account-a-media")
        var resets = [String?]()
        var scopes = [String?]()
        let reset: (String?) async -> Void = {
            resets.append($0)
            await CKContainer.resetAccountServices(account: $0, notifications: notifications)
        }
        let scope: (String?) async -> Void = {
            scopes.append($0)
            await CKContainer.scopeAccountServices(account: $0, notifications: notifications)
        }

        // CKAccountChanged fires (e.g. temporarily unavailable, then available again): the session is cleared...
        await CKContainer.clearAccountSession(defaults: defaults, migrate: { _ in }, resetServices: reset)
        #expect(notifications.pendingPeerMediaIDs().isEmpty)

        // ...and the refresh reads the same account back from CloudKit.
        await CKContainer.prepareAccountScope(
            for: CKRecord.ID(recordName: "_A"), establishedAccount: CKContainer.establishedAccount(defaults: defaults),
            defaults: defaults, migrate: { _ in }, resetServices: reset, scopeServices: scope
        )
        #expect(resets == [nil])
        #expect(scopes == ["_A"])
        #expect(AccountScope.current(defaults: defaults)?.recordName == "_A")
        #expect(notifications.pendingPeerMediaIDs() == ["account-a-media"])

        // A later sign-in for the already scoped account leaves the services alone.
        await CKContainer.prepareAccountScope(
            for: CKRecord.ID(recordName: "_A"), establishedAccount: CKContainer.establishedAccount(defaults: defaults),
            defaults: defaults, migrate: { _ in }, resetServices: reset, scopeServices: scope
        )
        #expect(resets == [nil])
        #expect(scopes == ["_A"])

        await GroupInvitationInbox.shared.switchAccount(to: restoreAccount)
    }

    @Test func `an interrupted upgrade rotation resumes on the next sync instead of locking out`() async throws {
        let directory = FakePublicKeyDirectory()
        let phone = try IdentityDevice(account: "_A", directory: directory)
        defer { phone.remove() }
        // An existing user: keys published before generation 2, so the next sync rotates.
        let old = IdentityKeySet()
        try phone.store.storeKey(old.encryption, base: Constant.privateEncryptionKey)
        try phone.store.storeKey(old.signing, base: Constant.privateSigningKey)
        phone.store.setKeyGeneration(1)
        _ = try await directory.saveIfUnchanged({
            let record = CKRecord(recordType: .publicKey, recordID: CKContainer.publicKeyRecordID(for: .init(recordName: "_A")))
            record[CryptoKey.encryption] = old.publicEncryption.rawRepresentation
            record[CryptoKey.signing] = old.publicSigning.rawRepresentation
            return record
        }(), owner: .init(recordName: "_A"))

        directory.failNextSave(with: CKError(.networkUnavailable))
        #expect(await phone.syncIgnoringError() != nil)
        #expect(phone.store.hasPendingIdentityUpdate)
        #expect(phone.store.keyGeneration == 1)
        #expect(phone.keys == old)
        #expect(old.matches(
            encryption: directory.published?[CryptoKey.encryption] as? Data ?? Data(),
            signing: directory.published?[CryptoKey.signing] as? Data ?? Data()
        ))

        // The published record still holds this device's own keys, so the update is finished, not refused.
        try await phone.sync()
        #expect(!phone.store.hasPendingIdentityUpdate)
        #expect(!phone.store.hasIdentityConflict)
        #expect(phone.store.keyGeneration == CKContainer.currentKeyGeneration)
        let rotated = try #require(phone.keys)
        #expect(rotated != old)
        #expect(phone.publishedMatches(directory.published))
        #expect(directory.published?[CryptoKey.previousSigning] as? Data == old.publicSigning.rawRepresentation)
        let legacy: Curve25519.KeyAgreement.PrivateKey? = try phone.store.readKey(Constant.legacyPrivateEncryptionKey)
        #expect(legacy?.rawRepresentation == old.encryption.rawRepresentation)
        #expect(try phone.store.activeSigningKeyForSending()?.rawRepresentation == rotated.signing.rawRepresentation)

        // A reset whose save fails offline also resumes once CloudKit is reachable.
        directory.failNextSave(with: CKError(.networkFailure))
        #expect(await phone.syncIgnoringError(reset: true) != nil)
        #expect(phone.store.hasPendingIdentityUpdate)
        try await phone.sync()
        #expect(!phone.store.hasPendingIdentityUpdate)
        #expect(phone.keys != rotated)
        #expect(phone.publishedMatches(directory.published))
    }

    @Test func `the losing writer of a simultaneous rotation keeps its keys and enters a visible conflict`() async throws {
        let directory = FakePublicKeyDirectory()
        let a = try IdentityDevice(account: "_A", directory: directory)
        let b = try IdentityDevice(account: "_A", directory: directory)
        defer { a.remove(); b.remove() }
        let old = IdentityKeySet()
        try a.store.storeKey(old.encryption, base: Constant.privateEncryptionKey)
        try a.store.storeKey(old.signing, base: Constant.privateSigningKey)
        a.store.setKeyGeneration(1)
        try await a.sync(reset: false) // generation 1 -> rotation publishes A's generation 2 identity
        let aKeys = try #require(a.keys)
        a.store.setKeyGeneration(1) // force a second rotation that will race

        // B's identity lands between A's read and A's conditional save.
        directory.beforeNextSave { _ = await b.syncIgnoringError() }
        let error = await a.syncIgnoringError()
        #expect((error as? CKError)?.code == .serverRecordChanged)
        #expect(b.publishedMatches(directory.published))
        #expect(a.store.hasPendingIdentityUpdate)

        // Next sync: the journal is dropped, the newer identity is left alone, and A says why it can't send.
        let next = await a.syncIgnoringError()
        #expect(next as? CloudKitSyncError == .identityActiveOnAnotherDevice)
        #expect(!a.store.hasPendingIdentityUpdate)
        #expect(a.store.hasIdentityConflict)
        #expect(a.keys == aKeys) // still decrypts what it already received
        #expect(b.publishedMatches(directory.published))
        let legacy: Curve25519.KeyAgreement.PrivateKey? = try a.store.readKey(Constant.legacyPrivateEncryptionKey)
        #expect(legacy?.rawRepresentation != aKeys.encryption.rawRepresentation)
        #expect(throws: CloudKitSyncError.identityActiveOnAnotherDevice) {
            _ = try a.store.activeSigningKeyForSending()
        }
    }

    @Test func `a second device takes over explicitly and the first stops sending until it is chosen again`() async throws {
        let directory = FakePublicKeyDirectory()
        let a = try IdentityDevice(account: "_A", directory: directory)
        let b = try IdentityDevice(account: "_A", directory: directory)
        defer { a.remove(); b.remove() }

        try await a.sync()
        let aKeys = try #require(a.keys)
        #expect(a.publishedMatches(directory.published))

        // A new phone has no device-only keys, so it publishes its own and keeps A's signer for the grace period.
        try await b.sync()
        let bKeys = try #require(b.keys)
        #expect(b.publishedMatches(directory.published))
        #expect(directory.published?[CryptoKey.previousSigning] as? Data == aKeys.publicSigning.rawRepresentation)

        // A never overwrites B and never signs with its unpublished key.
        let saves = directory.saveCount
        for _ in 0 ..< 2 {
            #expect(await a.syncIgnoringError() as? CloudKitSyncError == .identityActiveOnAnotherDevice)
        }
        #expect(directory.saveCount == saves)
        #expect(a.store.hasIdentityConflict)
        #expect(a.keys == aKeys)
        #expect(throws: CloudKitSyncError.identityActiveOnAnotherDevice) {
            _ = try a.store.activeSigningKeyForSending()
        }
        try await b.sync()
        #expect(!b.store.hasIdentityConflict)

        // Choosing A again (Use This Device) re-keys A, and B is now the one told to stop.
        try await a.sync(reset: true)
        #expect(!a.store.hasIdentityConflict)
        #expect(a.publishedMatches(directory.published))
        #expect(try a.store.activeSigningKeyForSending() != nil)
        #expect(await b.syncIgnoringError() as? CloudKitSyncError == .identityActiveOnAnotherDevice)
        #expect(b.store.hasIdentityConflict)
        #expect(b.keys == bKeys)
    }

    @Test func `key generation is recorded only after every key is stored and read back`() async throws {
        let directory = FakePublicKeyDirectory()
        let phone = try IdentityDevice(account: "_A", directory: directory)
        defer { phone.remove() }
        let old = IdentityKeySet()
        try phone.store.storeKey(old.encryption, base: Constant.privateEncryptionKey)
        try phone.store.storeKey(old.signing, base: Constant.privateSigningKey)
        phone.store.setKeyGeneration(1)

        // The atomic active identity bundle can't be written, so the commit fails cleanly.
        phone.keychain.failWrites(to: [phone.store.account(Constant.identityKeyBundle)])
        #expect(await phone.syncIgnoringError() is KeyStoreError)
        #expect(phone.store.keyGeneration == 1)
        #expect(phone.store.hasPendingIdentityUpdate)
        #expect(throws: CloudKitSyncError.incompleteLocalIdentity) {
            _ = try phone.store.activeSigningKeyForSending()
        }

        phone.keychain.failWrites(to: [])
        try await phone.sync()
        #expect(!phone.store.hasPendingIdentityUpdate)
        #expect(phone.store.keyGeneration == CKContainer.currentKeyGeneration)
        #expect(phone.publishedMatches(directory.published))
        #expect(phone.keys != old)
    }

    @Test func `partial or corrupt keychain identity recovers via journal and manual reset`() async throws {
        let directory = FakePublicKeyDirectory()
        let phone = try IdentityDevice(account: "_A", directory: directory)
        defer { phone.remove() }

        // Seed partial legacy state: encryption key exists without signing key (interrupted pre-atomic commit).
        let partialEncryption = Curve25519.KeyAgreement.PrivateKey()
        try phone.store.storeKey(partialEncryption, base: Constant.privateEncryptionKey)
        #expect(throws: CloudKitSyncError.incompleteLocalIdentity) {
            _ = try IdentityKeySet.load(from: phone.store)
        }

        // Case 1: With a valid staged journal already published remotely, recoverInterruptedUpdate() finishes commit.
        let staged = IdentityKeySet()
        let journal = IdentityUpdateJournal(
            keys: staged, previousSigning: nil, generation: CKContainer.currentKeyGeneration,
            rotatedAt: nil, reset: false
        )
        try await staged.stage(in: phone.store, update: journal.id)
        phone.defaults.set(try JSONEncoder().encode(journal), forKey: phone.store.account(IdentitySynchronizer.journalKey))
        _ = try await directory.saveIfUnchanged({
            let record = CKRecord(recordType: .publicKey, recordID: CKContainer.publicKeyRecordID(for: .init(recordName: "_A")))
            record[CryptoKey.encryption] = staged.publicEncryption.rawRepresentation
            record[CryptoKey.signing] = staged.publicSigning.rawRepresentation
            record[CryptoKey.cryptoVersion] = NSNumber(value: CKContainer.currentCryptoProtocolVersion)
            record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
            return record
        }(), owner: .init(recordName: "_A"))

        try await phone.sync()
        #expect(phone.keys == staged)
        #expect(!phone.store.hasPendingIdentityUpdate)

        // Case 2: Corrupt atomic bundle without a journal is still recoverable via manual Reset Keys (reset: true).
        try phone.store.passwords.storeData(Data([0xff, 0x00, 0x01]), account: phone.store.account(Constant.identityKeyBundle))
        #expect(throws: CloudKitSyncError.incompleteLocalIdentity) {
            _ = try IdentityKeySet.load(from: phone.store)
        }
        try await phone.sync(reset: true)
        #expect(phone.keys != nil)
        #expect(phone.publishedMatches(directory.published))
    }

    @Test func `legacy storage migration deletes unscoped metadata and rejects unowned accounts`() async throws {
        let directory = FakePublicKeyDirectory()
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let keychain = InMemoryKeychain()
        let passwords = GenericPasswordStore(client: keychain.client)

        let keysA = IdentityKeySet()
        try passwords.storeKey(keysA.encryption, account: Constant.privateEncryptionKey)
        try passwords.storeKey(keysA.signing, account: Constant.privateSigningKey)
        defaults.set(1, forKey: Constant.pkiKeyGeneration)
        defaults.set(1_700_000_000.0, forKey: Constant.legacyEncryptionKeyRotatedAt)
        _ = try await directory.saveIfUnchanged({
            let record = CKRecord(recordType: .publicKey, recordID: CKContainer.publicKeyRecordID(for: .init(recordName: "_A")))
            record[CryptoKey.encryption] = keysA.publicEncryption.rawRepresentation
            record[CryptoKey.signing] = keysA.publicSigning.rawRepresentation
            return record
        }(), owner: .init(recordName: "_A"))

        // Account B signing in after reinstall (no legacyPKIOwnerRecordName) must NOT adopt Account A's unscoped keys.
        let storeB = try #require(IdentityKeyStore(recordName: "_B", defaults: defaults, passwords: passwords))
        let syncB = IdentitySynchronizer(
            store: storeB, directory: FakePublicKeyDirectory(),
            creatorReference: CKRecord.Reference(recordID: .init(recordName: "_B"), action: .none)
        )
        try await syncB.sync(reset: false)
        let loadedB = try #require(try IdentityKeySet.load(from: storeB))
        #expect(loadedB != keysA)
        #expect(storeB.rotatedAt == 0)
        // Account A's unscoped keys remain intact for Account A.
        #expect(try passwords.readData(account: Constant.privateEncryptionKey) != nil)

        // Account A proves ownership via CloudKit PublicKey, migrates keys + metadata, and deletes unscoped entries.
        let storeA = try #require(IdentityKeyStore(recordName: "_A", defaults: defaults, passwords: passwords))
        let syncA = IdentitySynchronizer(
            store: storeA, directory: directory,
            creatorReference: CKRecord.Reference(recordID: .init(recordName: "_A"), action: .none)
        )
        try await syncA.sync(reset: false)
        #expect(try passwords.readData(account: Constant.privateEncryptionKey) == nil)
        #expect(try passwords.readData(account: Constant.privateSigningKey) == nil)
        #expect(defaults.object(forKey: Constant.pkiKeyGeneration) == nil)
        #expect(defaults.object(forKey: Constant.legacyEncryptionKeyRotatedAt) == nil)
    }

    @Test func `failed reset retains prior published journal and never revokes peer push routes early`() async throws {
        let directory = FakePublicKeyDirectory()
        let phone = try IdentityDevice(account: "_A", directory: directory)
        defer { phone.remove() }
        try await phone.sync()
        let initial = try #require(phone.keys)

        // Simulate an interrupted update whose new keys (E1, S1) already landed in CloudKit but haven't committed locally.
        let publishedNotCommitted = IdentityKeySet()
        let journal1 = IdentityUpdateJournal(
            keys: publishedNotCommitted, previousSigning: initial.publicSigning,
            generation: CKContainer.currentKeyGeneration, rotatedAt: 100, reset: false
        )
        try await publishedNotCommitted.stage(in: phone.store, update: journal1.id)
        phone.defaults.set(try JSONEncoder().encode(journal1), forKey: phone.store.account(IdentitySynchronizer.journalKey))
        let currentRecord = try #require(await directory.ownedRecord(for: .init(recordName: "_A")))
        currentRecord[CryptoKey.encryption] = publishedNotCommitted.publicEncryption.rawRepresentation
        currentRecord[CryptoKey.signing] = publishedNotCommitted.publicSigning.rawRepresentation
        currentRecord[CryptoKey.previousSigning] = initial.publicSigning.rawRepresentation
        currentRecord[CryptoKey.cryptoVersion] = NSNumber(value: CKContainer.currentCryptoProtocolVersion)
        currentRecord[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        _ = try await directory.saveIfUnchanged(currentRecord, owner: .init(recordName: "_A"))

        var revokedCount = 0
        var revokedPublicKeys = [Data]()
        var resetSync = phone.synchronizer
        resetSync.hooks.revokeAllForKeyReset = { keys in
            revokedCount += 1
            revokedPublicKeys.append(contentsOf: keys.map(\.publicKey.rawRepresentation))
        }

        // Offline/failing reset publish must NOT destroy (E1, S1) or invoke revokeAllForKeyReset.
        directory.failNextSave(with: CKError(.networkFailure))
        await #expect(throws: CKError.self) {
            try await resetSync.sync(reset: true)
        }
        #expect(revokedCount == 0)
        // (E1, S1) was durably committed before staging the new reset journal, so it is never lost.
        #expect(phone.keys == publishedNotCommitted)

        // When online again, reset completes and revokes all prior keys including initial and E1.
        try await resetSync.sync(reset: true)
        #expect(revokedCount == 1)
        #expect(revokedPublicKeys.contains(publishedNotCommitted.publicEncryption.rawRepresentation))
        #expect(phone.publishedMatches(directory.published))
    }

    @Test func `v2 sender to v1 recipient message stays readable under archived v1 key after v2 upgrade`() throws {
        let pki = PublicKeyCryptography()
        let aliceV2 = IdentityKeySet()
        let bobV1 = IdentityKeySet()
        let bobV2 = IdentityKeySet()
        let plaintext = Data("unread tap sent before upgrade".utf8)
        let contextAAD = CKContainer.messageContextAAD(groupRecordName: "group-1", recipientRecordName: "_bob")

        // Alice (v2) encrypts unbound because Bob advertised cryptoVersion == 1.
        let sendAAD = MessageCryptoPolicy.aad(
            recipientCryptoVersion: 1, scope: .shared, groupRecordName: "group-1", recipientRecordName: "_bob"
        )
        #expect(sendAAD.isEmpty)
        let sealed = try pki.encrypt(plaintext, to: bobV1.publicEncryption, signedBy: aliceV2.signing, authenticating: sendAAD)

        // After Bob upgrades to v2, Alice advertises v2 + current signing key -> sender policy disallows unbound on active v2 key.
        let allowForSender = MessageCryptoPolicy.allowsLegacyUnbound(senderCryptoVersion: 2, usedPreviousSigning: false)
        #expect(!allowForSender)

        // Active v2 key requires bound AAD (no downgrade).
        let activeCandidates = MessageCryptoPolicy.aadCandidates(
            contextAAD: contextAAD, allowLegacyUnboundForSender: allowForSender, keyAllowsLegacyUnbound: false
        )
        #expect(activeCandidates == [contextAAD])
        #expect(throws: (any Error).self) {
            _ = try pki.decrypt(sealed, using: bobV2.encryption, from: aliceV2.publicSigning, authenticating: contextAAD)
        }

        // Archived v1 legacy key permits unbound AAD fallback and decrypts Alice's unread tap.
        let legacyV1Candidates = MessageCryptoPolicy.aadCandidates(
            contextAAD: contextAAD, allowLegacyUnboundForSender: allowForSender, keyAllowsLegacyUnbound: true
        )
        #expect(legacyV1Candidates == [contextAAD, Data()])
        var opened: Data?
        for aad in legacyV1Candidates {
            if let data = try? pki.decrypt(sealed, using: bobV1.encryption, from: aliceV2.publicSigning, authenticating: aad) {
                opened = data
                break
            }
        }
        #expect(opened == plaintext)
    }

    @Test func `migrateLegacyInbox merges files idempotently even after scoped inbox exists`() throws {
        let base = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: base) }
        let account = "_accountUpgrade"
        let legacy = base.appendingPathComponent("inbox", isDirectory: true)
        let destination = URL.inboxURL(base: base, account: account)
        try FileManager.default.createDirectory(at: legacy, withIntermediateDirectories: true)
        try Data("tap-1".utf8).write(to: legacy.appendingPathComponent("tap1.heic"))
        try Data("dup-legacy".utf8).write(to: legacy.appendingPathComponent("dup.heic"))

        // Simulate AppDelegate creating the scoped inbox directory BEFORE migration runs.
        URL.ensureDirectoryExists(destination)
        try Data("dup-new".utf8).write(to: destination.appendingPathComponent("dup.heic"))

        try URL.migrateLegacyInbox(base: base, account: account)
        #expect(!FileManager.default.fileExists(atPath: legacy.path))
        #expect(try Data(contentsOf: destination.appendingPathComponent("tap1.heic")) == Data("tap-1".utf8))
        #expect(try Data(contentsOf: destination.appendingPathComponent("dup.heic")) == Data("dup-new".utf8))
        #expect(try destination.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    @Test func `explicit readOnly participant permission overrides publicPermission readWrite`() {
        #expect(!MessageRoutingHelper.canWriteToGroupZone(
            isOwnedByCurrentUser: false, participantPermission: .readOnly, publicPermission: .readWrite
        ))
        #expect(MessageRoutingHelper.targetDatabaseScope(
            isOwnedByCurrentUser: false, participantPermission: .readOnly, publicPermission: .readWrite
        ) == nil)
        #expect(MessageRoutingHelper.targetDatabaseScope(
            isOwnedByCurrentUser: false, participantPermission: .none, publicPermission: .readOnly
        ) == nil)
        #expect(MessageRoutingHelper.canWriteToGroupZone(
            isOwnedByCurrentUser: false,
            participantPermission: CKShare.ParticipantPermission.none,
            publicPermission: .readWrite
        ))
        #expect(MessageRoutingHelper.targetDatabaseScope(
            isOwnedByCurrentUser: false,
            participantPermission: CKShare.ParticipantPermission.none,
            publicPermission: .readWrite
        ) == .shared)
        #expect(MessageRoutingHelper.canWriteToGroupZone(
            isOwnedByCurrentUser: false, participantPermission: nil, publicPermission: .readWrite
        ))
        #expect(MessageRoutingHelper.canWriteToGroupZone(
            isOwnedByCurrentUser: false, participantPermission: .readWrite, publicPermission: .none
        ))
        #expect(MessageRoutingHelper.canWriteToGroupZone(
            isOwnedByCurrentUser: true, participantPermission: .readOnly, publicPermission: .none
        ))
        #expect(MessageRoutingHelper.targetDatabaseScope(
            isOwnedByCurrentUser: true, participantPermission: .readOnly, publicPermission: .none
        ) == .private)
    }

    @Test func `sendMessages refuses publicCloudDatabase uploads`() async {
        let record = CKRecord(recordType: .message)
        var uploadAttempted = false
        let result = await CKContainer.flashpaper.sendMessages(
            OutgoingMessageBatch(records: [record], databaseScope: .public, groupName: "ReadOnly")
        ) { _ in
            uploadAttempted = true
            return [:]
        }
        #expect(!uploadAttempted)
        #expect(result == .failed(CloudKitSyncError.readOnlyGroup.localizedDescription))
    }

    @Test func `account preferences isolate autoSave visualizer and autoFlush and clear legacy global keys`() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let scopeA = try #require(AccountScope(recordName: "_A"))
        let scopeB = try #require(AccountScope(recordName: "_B"))

        // Legacy bare global preferences migrate strictly to Account A and are deleted.
        defaults.set(true, forKey: Constant.settingAutoSave)
        defaults.set(true, forKey: Constant.showVisualizer)
        defaults.set(AutoFlushPolicy.oneWeek.rawValue, forKey: Constant.autoFlushServerMessages)
        let flushDate = Date(timeIntervalSince1970: 1_750_000_000)
        defaults.set(flushDate, forKey: Constant.lastAutoFlushDate)

        AccountPreferences.migrateLegacy(for: "_A", defaults: defaults)
        #expect(defaults.object(forKey: Constant.settingAutoSave) == nil)
        #expect(defaults.object(forKey: Constant.showVisualizer) == nil)
        #expect(defaults.object(forKey: Constant.autoFlushServerMessages) == nil)
        #expect(defaults.object(forKey: Constant.lastAutoFlushDate) == nil)

        #expect(AccountPreferences.autoSave(account: scopeA, defaults: defaults))
        #expect(AccountPreferences.showVisualizer(account: scopeA, defaults: defaults))
        #expect(AutoFlushPolicy.current(account: scopeA, defaults: defaults) == .oneWeek)
        #expect(AutoFlushPolicy.lastAutoFlushDate(account: scopeA, defaults: defaults) == flushDate)

        // Account B and signed-out nil scope never inherit Account A's destructive or UI preferences.
        #expect(!AccountPreferences.autoSave(account: scopeB, defaults: defaults))
        #expect(!AccountPreferences.showVisualizer(account: scopeB, defaults: defaults))
        #expect(AutoFlushPolicy.current(account: scopeB, defaults: defaults) == .off)
        #expect(AutoFlushPolicy.lastAutoFlushDate(account: scopeB, defaults: defaults) == nil)
        #expect(!AccountPreferences.autoSave(defaults: defaults))
        #expect(AutoFlushPolicy.current(defaults: defaults) == .off)
    }

    @Test func `interrupted update resumes only for the same remote identity`() {
        let candidate = IdentityKeySet()
        let other = IdentityKeySet()
        let journal = IdentityUpdateJournal(
            keys: candidate,
            previousSigning: nil,
            generation: CKContainer.currentKeyGeneration,
            rotatedAt: nil,
            reset: true
        )
        #expect(IdentityRemoteReconciliation.canResume(journal, encryption: nil, signing: nil))
        #expect(IdentityRemoteReconciliation.canResume(
            journal,
            encryption: candidate.publicEncryption.rawRepresentation,
            signing: candidate.publicSigning.rawRepresentation
        ))
        #expect(!IdentityRemoteReconciliation.canResume(
            journal,
            encryption: other.publicEncryption.rawRepresentation,
            signing: other.publicSigning.rawRepresentation
        ))
        #expect(!IdentityRemoteReconciliation.matches(
            localEncryption: candidate.publicEncryption.rawRepresentation,
            localSigning: candidate.publicSigning.rawRepresentation,
            encryption: other.publicEncryption.rawRepresentation,
            signing: other.publicSigning.rawRepresentation
        ))
    }

    @Test @MainActor func `key reset removes dependent pairing and notification state`() async throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let push = PeerPush(defaults: defaults)
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let row = PhoneMembership(
            group: UUID(), title: "Synthetic", peer: peer, owned: false,
            generation: 1, state: .member, viaLink: false
        )
        push.replaceRows([row], key: local)
        let localKey = local.publicKey.rawRepresentation.pushBase64
        let pairedKey = "pairedPhones." + local.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString()
        let labelKey = "peerPush." + localKey + "." + peer.pushBase64
        defaults.set(false, forKey: pairedKey)
        defaults.set("Phone", forKey: labelKey)
        #expect(push.rows(local).count == 1)

        await push.revokeAllForKeyReset(using: [local])
        #expect(push.rows(local).isEmpty)
        #expect(defaults.object(forKey: pairedKey) == nil)
        #expect(defaults.object(forKey: labelKey) == nil)

        let bridge = NotificationCenterBridge(
            add: { _ in },
            setBadgeCount: { _ in },
            deliveredRequests: { [] },
            removeDelivered: { _ in }
        )
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: bridge, account: "A")
        reconciler.recordPendingPeerMedia("account-a-media")
        #expect(reconciler.pendingPeerMediaIDs() == ["account-a-media"])
        await reconciler.switchAccount(to: "B")
        #expect(reconciler.pendingPeerMediaIDs().isEmpty)
        #expect(reconciler.totalBadgeCount(unreadInboxCount: 0) == 0)
        await reconciler.switchAccount(to: "A")
        #expect(reconciler.pendingPeerMediaIDs() == ["account-a-media"])
    }

    @Test func `interrupted key reset recovered via sync(reset: false) deletes legacy key and revokes pre-reset and legacy identities`() async throws {
        let directory = FakePublicKeyDirectory()
        let phone = try IdentityDevice(account: "_reset_recover", directory: directory)
        defer { phone.remove() }
        // Start at generation 1 so upgrading to v2 archives E1 as legacyPrivateEncryptionKey and makes E2 active.
        let v1 = IdentityKeySet()
        try phone.store.storeIdentityBundle(encryption: v1.encryption, signing: v1.signing)
        try v1.repairCachedPublicKeys(in: phone.store)
        phone.store.setKeyGeneration(1)
        let v1Record = try await directory.newRecord(for: .init(recordName: "_reset_recover"))
        v1Record[CryptoKey.encryption] = v1.publicEncryption.rawRepresentation
        v1Record[CryptoKey.signing] = v1.publicSigning.rawRepresentation
        v1Record[CryptoKey.creator] = CKRecord.Reference(recordID: .init(recordName: "_reset_recover"), action: .none)
        v1Record[CryptoKey.cryptoVersion] = NSNumber(value: 1)
        v1Record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
        _ = try await directory.saveIfUnchanged(v1Record, owner: .init(recordName: "_reset_recover"))

        try await phone.sync()
        let v2 = try #require(phone.keys)
        #expect(v2 != v1)
        #expect(try phone.store.readLegacyEncryptionKeyBestEffort()?.publicKey.rawRepresentation == v1.publicEncryption.rawRepresentation)
        #expect(phone.store.rotatedAt > 0)

        var revokedPubs = [Data]()
        var sync = phone.synchronizer
        sync.hooks.revokeAllForKeyReset = { keys in
            revokedPubs.append(contentsOf: keys.map(\.publicKey.rawRepresentation))
        }

        // Offline/failing reset publish leaves reset journal + staged revocation keys on disk.
        directory.failNextSave(with: CKError(.networkFailure))
        await #expect(throws: CKError.self) {
            try await sync.sync(reset: true)
        }
        #expect(revokedPubs.isEmpty)
        #expect(try #require(sync.readJournal()).reset == true)

        // Foreground recovery runs sync(reset: false) -> must complete reset cleanup instead of resurrecting legacy key (F005).
        try await sync.sync(reset: false)
        #expect(sync.readJournal() == nil)
        #expect(try phone.store.readLegacyEncryptionKeyBestEffort() == nil)
        #expect(phone.store.rotatedAt == 0)
        #expect(phone.store.legacyEncryptionKeyCryptoVersion == 0)
        #expect(revokedPubs.contains(v1.publicEncryption.rawRepresentation))
        #expect(revokedPubs.contains(v2.publicEncryption.rawRepresentation))
        let v3 = try #require(phone.keys)
        #expect(v3 != v2 && v3 != v1)
        #expect(!revokedPubs.contains(v3.publicEncryption.rawRepresentation))
    }

    @Test func `crash between reset commit and revocation still revokes pre-reset active key on recovery`() async throws {
        let directory = FakePublicKeyDirectory()
        let phone = try IdentityDevice(account: "_reset_crash", directory: directory)
        defer { phone.remove() }
        try await phone.sync()
        let oldActive = try #require(phone.keys)
        let oldLegacy = Curve25519.KeyAgreement.PrivateKey()
        try phone.store.storeKey(oldLegacy, base: Constant.legacyPrivateEncryptionKey)
        phone.store.setRotatedAt(100)

        // Simulate reset having published and overwritten the active bundle in Keychain, then crashing before cleanup.
        let replacement = IdentityKeySet()
        let journal = IdentityUpdateJournal(
            keys: replacement, previousSigning: nil,
            generation: CKContainer.currentKeyGeneration, rotatedAt: nil, reset: true
        )
        try await replacement.stage(in: phone.store, update: journal.id)
        try phone.store.storeResetRevocationKeys([oldActive.encryption, oldLegacy], update: journal.id)
        phone.defaults.set(try JSONEncoder().encode(journal), forKey: phone.store.account(IdentitySynchronizer.journalKey))
        let remote = try #require(await directory.ownedRecord(for: .init(recordName: "_reset_crash")))
        remote[CryptoKey.encryption] = replacement.publicEncryption.rawRepresentation
        remote[CryptoKey.signing] = replacement.publicSigning.rawRepresentation
        remote[CryptoKey.previousSigning] = nil
        _ = try await directory.saveIfUnchanged(remote, owner: .init(recordName: "_reset_crash"))
        try phone.store.storeIdentityBundle(encryption: replacement.encryption, signing: replacement.signing)

        var revokedPubs = [Data]()
        var sync = phone.synchronizer
        sync.hooks.revokeAllForKeyReset = { keys in
            revokedPubs.append(contentsOf: keys.map(\.publicKey.rawRepresentation))
        }

        try await sync.sync(reset: false)
        #expect(sync.readJournal() == nil)
        #expect(try phone.store.readLegacyEncryptionKeyBestEffort() == nil)
        #expect(try phone.store.readResetRevocationKeys(update: journal.id).isEmpty)
        #expect(Set(revokedPubs) == Set([oldActive.publicEncryption.rawRepresentation, oldLegacy.publicKey.rawRepresentation]))
    }
}

// MARK: - Timestamps, EXIF, and QuickTime Metadata

@Suite("Timestamps & Media Metadata", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct TimestampAndMetadataTests {
    @Test func publicSenderOnlyUsesTheSignedInAccount() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.creator] = CKRecord.Reference(recordID: .init(recordName: "one"), action: .none)
        profile[UserAliasKey.name] = ProfileName.placeholder
        defaults.set("one", forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: profile), forKey: Constant.userAccount)
        defaults.set("Jo Chen", forKey: Constant.currentUserName)
        #expect(ProfileName.cachedSender(defaults: defaults) == "Jo Chen")
        defaults.set("two", forKey: Constant.currentUserRecordName)
        #expect(ProfileName.cachedSender(defaults: defaults) == nil)
    }

    @Test func cachedAvatarBelongsToTheCurrentProfile() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        func profile(_ owner: String) -> CKRecord {
            let record = CKRecord(recordType: .userAlias)
            record[UserAliasKey.creator] = CKRecord.Reference(recordID: .init(recordName: owner), action: .none)
            record[UserAliasKey.avatar] = CKAsset(fileURL: URL.randomURL)
            return record
        }
        let first = profile("one"), second = profile("two")
        let firstBytes = Data("first avatar".utf8), secondBytes = Data("second avatar".utf8)
        defaults.set("one", forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: first), forKey: Constant.userAccount)
        ProfileName.cacheAvatar(firstBytes, for: first, defaults: defaults)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == firstBytes)
        ProfileName.cacheAvatar(secondBytes, for: second, defaults: defaults)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == firstBytes)
        defaults.set("two", forKey: Constant.currentUserRecordName)
        defaults.set(try CKRecord.archive(record: second), forKey: Constant.userAccount)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == secondBytes)
        ProfileName.cacheAvatar(nil, for: second, defaults: defaults)
        #expect(ProfileName.cachedAvatar(defaults: defaults) == nil)
        #expect(defaults.data(forKey: Constant.currentUserAvatar) == nil)
    }

    @MainActor @Test func firstMovieUsesMatchingPortraitAndIgnoresPlaceholder() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try Data("movie".utf8).write(to: url)
        let sender = UUID().uuidString
        let account = UUID().uuidString
        MovieSender.attach(sender, to: url)
        MovieSender.remember([FriendContact(recordName: "other", displayName: "Other Person")], viewer: account)
        #expect(MovieSender.name(for: url, account: account) == nil)
        MovieSender.remember([FriendContact(recordName: sender, displayName: "Jo Chen")], viewer: account)
        #expect(MovieSender.name(for: url, account: account) == "Jo Chen")
        #expect(MovieSender.name(for: url, account: "different") == nil)
        #expect(try Data(contentsOf: url) == Data("movie".utf8))
        for name in [" Flashpaper User ", "Flashpaper", "Flashpaper Member", "-", ""] {
            #expect(ProfileName.sender(name) == nil)
        }
        #expect(ProfileName.sender(" Jo Chen ") == "Jo Chen")
    }

    @Test func androidMovieReadsSenderPinAndRespectsLocationRedaction() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mp4")
        defer { try? FileManager.default.removeItem(at: url) }
        let avatar = try #require(makeSolidImage(size: CGSize(width: 24, height: 24), color: .green).jpegData(compressionQuality: 0.8))
        func box(_ fields: [String: Any]) throws -> Data {
            let json = try JSONSerialization.data(withJSONObject: fields)
            let identifier = Data([0xf1, 0xa5, 0xb4, 0xa0]) + Data("FLASHPAPERM1".utf8)
            var size = UInt32(8 + identifier.count + json.count).bigEndian
            return withUnsafeBytes(of: &size) { Data($0) } + Data("uuid".utf8) + identifier + json
        }

        let prefix = Data([0, 0, 0, 8]) + Data("free".utf8)
        let original = try box(["senderName": "Alex", "groupName": "Crew", "capturedAtEpochMs": 1_797_085_413_000,
                                "latitude": 37.1, "longitude": -122.2, "avatarData": avatar.base64EncodedString()])
        try (prefix + original).write(to: url)
        let metadata = await [AVMetadataItem]().loadPlaybackMetadata(movieURL: url)
        #expect(metadata.author == "Alex")
        #expect(metadata.group == "Crew")
        #expect(metadata.date.timeIntervalSince1970 == 1_797_085_413)
        #expect(metadata.location?.coordinate.latitude == 37.1)
        #expect(metadata.location?.coordinate.longitude == -122.2)
        #expect(metadata.thumbnail.size.width == 24)

        let damaged = try box(["senderName": "Alex", "latitude": 37.1, "longitude": -122.2, "avatarData": "invalid"])
        try (prefix + damaged).write(to: url)
        let pin = await [AVMetadataItem]().loadPlaybackMetadata(movieURL: url)
        #expect(pin.location != nil)
        #expect(pin.thumbnail.size == .zero)

        let stale = [AVMetadataItem].movieMetadata(group: "Crew", author: "Alex", address: nil, location: metadata.location,
                                                    date: metadata.date, avatarData: avatar)
        let redacted = try box(["senderName": "Alex", "groupName": "Private"])
        try (prefix + original + redacted).write(to: url)
        let hidden = await stale.loadPlaybackMetadata(movieURL: url)
        #expect(hidden.group == "Private")
        #expect(hidden.location == nil)
        #expect(hidden.thumbnail.size == .zero)

        try (prefix + original.dropLast()).write(to: url)
        let truncated = try await AndroidMovieMetadata.read(from: url)
        #expect(truncated == nil)
    }

    @Test func `EXIF date formatting round-trips in UTC`() throws {
        let reference = Date(timeIntervalSince1970: 1_797_056_613) // 2026-12-12T06:23:33Z
        let formatted = Formatter.exifDateString(from: reference)
        #expect(formatted == "2026:12:12 06:23:33")

        let parsed = try #require(Formatter.dateFromEXIFString(formatted))
        #expect(abs(parsed.timeIntervalSince(reference)) < 1.0)
    }

    @Test(arguments: [
        "2026-12-12T14:23:33.456Z",
        "2026-12-12T14:23:33Z",
        "2026:12:12 14:23:33",
        "1797085413.456",
    ])
    func `ISO-8601 and legacy timestamp parsing succeeds`(input: String) throws {
        let parsed = try #require(Formatter.dateFromISO8601OrTimestamp(input))
        #expect(parsed.timeIntervalSince1970 > 1_700_000_000)
    }

    @Test(arguments: ["", "not-a-date", "0", "-100", "NaN"])
    func `invalid timestamp strings return nil instead of 1970`(input: String) {
        #expect(Formatter.dateFromISO8601OrTimestamp(input) == nil)
    }

    @Test("The flight uses an upright thumbnail while the edited photo stays full size on disk")
    func flightPhotoResolution() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("heic")
        defer { try? FileManager.default.removeItem(at: url) }
        let pixels = try #require(makeSolidImage(size: CGSize(width: 1200, height: 900), color: .blue).cgImage)
        let original = UIImage(cgImage: pixels, scale: 1, orientation: .right)
        let data = try #require(original.jpegData(compressionQuality: 0.95))
        let ink = makeSolidImage(size: CGSize(width: 300, height: 100), color: .yellow)
        async let preview = CaptureStill.photo(data).thumbnail()
        let prepared = try await PhotoCompositor.prepare(data, watermark: ink, group: "Friends",
                                                         sensors: CaptureSensors(activity: .cycling))
        let photo = prepared.data
        try photo.write(to: url)
        let thumbnail = await preview
        #expect(thumbnail?.size == CGSize(width: 672, height: 896))
        #expect(prepared.fileExtension == .heic)
        #expect(try Data(contentsOf: url) == photo)
        #expect(UIImage(data: photo)?.size == CGSize(width: 900, height: 1200))
        #expect(photo.playbackMetadata?.group == "Friends")
        #expect(photo.playbackMetadata?.activity == .cycling)
    }

    @Test func photoPreparationRejectsFailuresAndUsesTheEncodedType() async throws {
        await #expect(throws: PhotoProcessingError.metadataPreparationFailed) {
            _ = try await PhotoCompositor.prepare(Data("not an image".utf8), watermark: nil,
                                                  group: "Friends", sensors: CaptureSensors())
        }
        let image = makeSolidImage(size: CGSize(width: 64, height: 96), color: .blue)
        let jpeg = try #require(image.jpegData(compressionQuality: 0.9))
        let prepared = try await PhotoCompositor.prepare(jpeg, watermark: nil, group: "Friends",
                                                         sensors: CaptureSensors())
        #expect(prepared.uniformTypeIdentifier == "public.jpeg")
        #expect(prepared.fileExtension == .jpg)
        let invalidWatermark = UIImage()
        await #expect(throws: PhotoProcessingError.invalidWatermark) {
            _ = try await PhotoCompositor.prepare(jpeg, watermark: invalidWatermark,
                                                  group: "Friends", sensors: CaptureSensors())
        }
    }

    @Test func requestedWatermarkSurvivesPhotoEncodingAndMetadataWriting() async throws {
        let original = makeSolidImage(size: CGSize(width: 64, height: 64), color: .blue)
        let jpeg = try #require(original.jpegData(compressionQuality: 1))
        let watermark = makeSolidImage(size: CGSize(width: 64, height: 16), color: .red)
        let prepared = try await PhotoCompositor.prepare(jpeg, watermark: watermark, group: "Friends",
                                                         sensors: CaptureSensors())
        #expect(prepared.uniformTypeIdentifier == "public.heic" && prepared.fileExtension == .heic)
        let decoded = try #require(UIImage(data: prepared.data)?.cgImage)
        let context = try #require(CGContext(data: nil, width: decoded.width, height: decoded.height,
                                             bitsPerComponent: 8, bytesPerRow: decoded.width * 4,
                                             space: CGColorSpaceCreateDeviceRGB(),
                                             bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        context.draw(decoded, in: CGRect(x: 0, y: 0, width: decoded.width, height: decoded.height))
        let pixels = try #require(context.data?.assumingMemoryBound(to: UInt8.self))
        func rgba(_ x: Int, _ y: Int) -> (r: UInt8, g: UInt8, b: UInt8) {
            let offset = (y * decoded.width + x) * 4
            return (pixels[offset], pixels[offset + 1], pixels[offset + 2])
        }
        let corner = rgba(2, 2), center = rgba(decoded.width / 2, decoded.height / 2)
        #expect(corner.b > 180 && corner.r < 80)
        #expect(center.r > 180 && center.b < 80)
    }

    @Test func photoProcessingRemovesSyntheticDeviceAndLocationMetadataWhenSharingIsOff() async throws {
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .green)
        let bytes = NSMutableData()
        let destination = try #require(CGImageDestinationCreateWithData(bytes, "public.jpeg" as CFString, 1, nil))
        let metadata: [String: Any] = [
            kCGImagePropertyTIFFDictionary as String: [
                kCGImagePropertyTIFFMake as String: "Synthetic Make",
                kCGImagePropertyTIFFModel as String: "Synthetic Model",
            ],
            kCGImagePropertyGPSDictionary as String: [
                kCGImagePropertyGPSLatitudeRef as String: "N",
                kCGImagePropertyGPSLatitude as String: 37.0,
                kCGImagePropertyGPSLongitudeRef as String: "W",
                kCGImagePropertyGPSLongitude as String: 122.0,
            ],
        ]
        CGImageDestinationAddImage(destination, try #require(image.cgImage), metadata as CFDictionary)
        #expect(CGImageDestinationFinalize(destination))
        let prepared = try await PhotoCompositor.prepare(bytes as Data, watermark: nil,
                                                         group: "Friends", sensors: CaptureSensors())
        let source = try #require(CGImageSourceCreateWithData(prepared.data as CFData, nil))
        let properties = try #require(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any])
        let tiff = properties[kCGImagePropertyTIFFDictionary as String]
        let gps = properties[kCGImagePropertyGPSDictionary as String]
        #expect(tiff == nil || tiff is NSNull)
        #expect(gps == nil || gps is NSNull)
        #expect(prepared.data.playbackMetadata?.sharedLocation == nil)
    }

    @Test("Photo metadata strips camera lens, serial, owner, local OffsetTime and ExifAux on JPEG and HEIC, and encodes EXIF UserComment as UNDEFINED (F195, F229)")
    func photoMetadataStripsAllCameraExifAndEncodesUserCommentAsUndefined() async throws {
        let image = makeSolidImage(size: CGSize(width: 48, height: 32), color: .systemTeal)
        let cgImage = try #require(image.cgImage)

        func makeSourceWithHardwareMetadata(uti: CFString) throws -> Data {
            let bytes = NSMutableData()
            let destination = try #require(CGImageDestinationCreateWithData(bytes, uti, 1, nil))
            let sourceProps: [String: Any] = [
                kCGImagePropertyOrientation as String: 6,
                kCGImagePropertyTIFFDictionary as String: [
                    kCGImagePropertyTIFFMake as String: "Apple",
                    kCGImagePropertyTIFFModel as String: "iPhone 17 Pro",
                    kCGImagePropertyTIFFSoftware as String: "26.0",
                    kCGImagePropertyTIFFOrientation as String: 6,
                ],
                kCGImagePropertyExifDictionary as String: [
                    kCGImagePropertyExifLensMake as String: "Apple",
                    kCGImagePropertyExifLensModel as String: "iPhone 17 Pro back triple camera",
                    kCGImagePropertyExifLensSpecification as String: [2.2, 12.0, 1.78, 2.8],
                    kCGImagePropertyExifBodySerialNumber as String: "BODY-SERIAL-999",
                    kCGImagePropertyExifCameraOwnerName as String: "Private Owner",
                    kCGImagePropertyExifOffsetTime as String: "-07:00",
                    kCGImagePropertyExifOffsetTimeOriginal as String: "-07:00",
                    kCGImagePropertyExifOffsetTimeDigitized as String: "-07:00",
                ],
                kCGImagePropertyExifAuxDictionary as String: [
                    kCGImagePropertyExifAuxLensModel as String: "Aux Lens Model",
                    kCGImagePropertyExifAuxSerialNumber as String: "AUX-SERIAL-999",
                ],
                kCGImagePropertyGPSDictionary as String: [
                    kCGImagePropertyGPSLatitudeRef as String: "N",
                    kCGImagePropertyGPSLatitude as String: 37.7749,
                    kCGImagePropertyGPSLongitudeRef as String: "W",
                    kCGImagePropertyGPSLongitude as String: 122.4194,
                ],
            ]
            CGImageDestinationAddImage(destination, cgImage, sourceProps as CFDictionary)
            try #require(CGImageDestinationFinalize(destination))
            return bytes as Data
        }

        func inspectUserCommentTag(in jpeg: Data) -> (type: UInt16, prefix: [UInt8])? {
            let bytes = [UInt8](jpeg)
            var i = 2
            while i + 4 < bytes.count, bytes[i] == 0xFF {
                let marker = bytes[i + 1]
                if marker == 0xDA { break }
                let len = (Int(bytes[i + 2]) << 8) | Int(bytes[i + 3])
                if marker == 0xE1, i + 10 < bytes.count,
                   String(bytes: bytes[(i + 4) ..< (i + 10)], encoding: .ascii) == "Exif\0\0" {
                    let tiffStart = i + 10
                    let littleEndian = bytes[tiffStart] == 0x49
                    func u16(_ o: Int) -> UInt16 {
                        littleEndian ? (UInt16(bytes[o]) | (UInt16(bytes[o + 1]) << 8))
                            : ((UInt16(bytes[o]) << 8) | UInt16(bytes[o + 1]))
                    }
                    func u32(_ o: Int) -> UInt32 {
                        littleEndian
                            ? (UInt32(bytes[o]) | (UInt32(bytes[o + 1]) << 8) | (UInt32(bytes[o + 2]) << 16) | (UInt32(bytes[o + 3]) << 24))
                            : ((UInt32(bytes[o]) << 24) | (UInt32(bytes[o + 1]) << 16) | (UInt32(bytes[o + 2]) << 8) | UInt32(bytes[o + 3]))
                    }
                    let ifd0 = tiffStart + Int(u32(tiffStart + 4))
                    let n0 = Int(u16(ifd0))
                    for e in 0 ..< n0 {
                        let off = ifd0 + 2 + e * 12
                        if u16(off) == 0x8769 {
                            let exifIfd = tiffStart + Int(u32(off + 8))
                            let ne = Int(u16(exifIfd))
                            for k in 0 ..< ne {
                                let eoff = exifIfd + 2 + k * 12
                                if u16(eoff) == 0x9286 {
                                    let type = u16(eoff + 2)
                                    let valOff = tiffStart + Int(u32(eoff + 8))
                                    guard valOff + 8 <= bytes.count else { return nil }
                                    return (type, Array(bytes[valOff ..< (valOff + 8)]))
                                }
                            }
                        }
                    }
                }
                i += 2 + len
            }
            return nil
        }

        for uti in ["public.jpeg" as CFString, "public.heic" as CFString] {
            let raw = try makeSourceWithHardwareMetadata(uti: uti)
            let prepared = try await PhotoCompositor.prepare(
                raw,
                watermark: nil,
                group: "Crew",
                sensors: CaptureSensors()
            )
            let source = try #require(CGImageSourceCreateWithData(prepared.data as CFData, nil))
            let props = try #require(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any])
            #expect(props[kCGImagePropertyOrientation as String] as? Int == 6)
            #expect(props[kCGImagePropertyExifAuxDictionary as String] == nil)
            #expect(props[kCGImagePropertyMakerAppleDictionary as String] == nil)
            #expect(props[kCGImagePropertyGPSDictionary as String] == nil)
            if let tiff = props[kCGImagePropertyTIFFDictionary as String] as? [String: Any] {
                #expect(tiff[kCGImagePropertyTIFFMake as String] == nil)
                #expect(tiff[kCGImagePropertyTIFFModel as String] == nil)
                #expect(tiff[kCGImagePropertyTIFFSoftware as String] == nil)
            }
            let exif = try #require(props[kCGImagePropertyExifDictionary as String] as? [String: Any])
            #expect(exif[kCGImagePropertyExifLensMake as String] == nil)
            #expect(exif[kCGImagePropertyExifLensModel as String] == nil)
            #expect(exif[kCGImagePropertyExifLensSpecification as String] == nil)
            #expect(exif[kCGImagePropertyExifBodySerialNumber as String] == nil)
            #expect(exif[kCGImagePropertyExifCameraOwnerName as String] == nil)
            #expect(exif[kCGImagePropertyExifOffsetTime as String] == nil)
            #expect(exif[kCGImagePropertyExifOffsetTimeOriginal as String] as? String == "+00:00")
            #expect(exif[kCGImagePropertyExifOffsetTimeDigitized as String] as? String == "+00:00")
            #expect(exif[kCGImagePropertyExifUserComment as String] is String)
            #expect(prepared.data.playbackMetadata?.group == "Crew")

            if (uti as String) == "public.jpeg" {
                let tag = try #require(inspectUserCommentTag(in: prepared.data))
                #expect(tag.type == 7) // TIFF UNDEFINED
                #expect(tag.prefix == [0x41, 0x53, 0x43, 0x49, 0x49, 0x00, 0x00, 0x00]) // "ASCII\0\0\0"
            }
        }
    }

    @Test func `photo watermark then metadata round-trip preserves EXIF, GPS, timestamp and avatar without music`() throws {
        let baseImage = makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemBlue)
        let watermark = makeSolidImage(size: CGSize(width: 240, height: 80), color: .systemYellow)
        let avatarData = try #require(makeSolidImage(size: CGSize(width: 32, height: 32), color: .systemGreen).pngData())

        let composited = PhotoCompositor.compositeWatermark(watermark, onto: baseImage)
        let encoded = try #require(PhotoCompositor.encodeImageData(from: composited))

        let captureDate = Date(timeIntervalSince1970: 1_797_085_413.25)
        let location = CLLocation(latitude: -33.8688, longitude: -151.2093) // South + West hemisphere test
        let withMetadata = try #require(
            encoded.updateMetadata(
                group: "Weekend Crew",
                author: "Joe",
                address: "Sydney, NSW",
                location: location,
                date: captureDate,
                avatarData: avatarData,
                activity: .cycling
            )
        )

        #expect(CKContainer.isImageData(withMetadata))
        #expect(UIImage(data: withMetadata) != nil)

        let parsed = try #require(withMetadata.playbackMetadata)
        #expect(parsed.group == "Weekend Crew")
        #expect(parsed.activity == .cycling)
        #expect(parsed.author == "Joe")
        #expect(parsed.address == "Sydney, NSW")
        #expect(abs(parsed.date.timeIntervalSince(captureDate)) < 0.005)
        #expect(parsed.title == nil)
        #expect(parsed.artist == nil)
        #expect(parsed.songId == nil)
        #expect(parsed.coverArt == nil)
        #expect(try withMetadata.removingLegacyPhotoMusic() == withMetadata)
        #expect(parsed.thumbnail.size.width > 0)

        let parsedLocation = try #require(parsed.location)
        #expect(abs(parsedLocation.coordinate.latitude - (-33.8688)) < 0.0001)
        #expect(abs(parsedLocation.coordinate.longitude - (-151.2093)) < 0.0001)
    }

    @Test(arguments: [
        ("+37.77490-122.41940+015.50/", 37.77490, -122.41940),
        ("-33.86880+151.20930+005.00/", -33.86880, 151.20930),
        ("+37.77490,-122.41940,+15,CRSWGS_84", 37.77490, -122.41940),
    ])
    func `ISO-6709 and legacy movie location parsing`(input: String, expectedLat: Double, expectedLon: Double) throws {
        let parsed = try #require([AVMetadataItem].parseISO6709Location(input))
        #expect(abs(parsed.coordinate.latitude - expectedLat) < 0.001)
        #expect(abs(parsed.coordinate.longitude - expectedLon) < 0.001)
    }

    @Test func `video watermarking with iOS 26 AVVideoComposition preserves metadata, timestamps, and works without audio`() async throws {
        let inputURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("test-input-\(UUID().uuidString).mov")
        defer { try? FileManager.default.removeItem(at: inputURL) }

        let captureDate = Date(timeIntervalSince1970: 1_797_085_413)
        let location = CLLocation(latitude: 37.7749, longitude: -122.4194)
        let area = try #require(WeatherArea(location: location))
        let metadata = [AVMetadataItem].movieMetadata(
            group: "Road Trip",
            author: "Alice",
            address: "San Francisco, CA",
            location: location,
            date: captureDate,
            music: MusicMetadataSnapshot(coverArtData: nil, title: "Midnight City", artist: "M83", songId: "1674217008"),
            activity: .running,
            weatherArea: area
        )

        try await writeSyntheticPortraitMovie(to: inputURL, metadata: metadata)
        let originalItems = try await AVURLAsset(url: inputURL).load(.metadata)
        #expect(await originalItems.loadPlaybackMetadata().activity == .running)

        let watermark = makeSolidImage(size: CGSize(width: 180, height: 60), color: .systemRed)
        let exportedURL = try await VideoWatermarkCompositor.addWatermark(
            to: AVURLAsset(url: inputURL),
            image: watermark,
            metadata: metadata
        )
        defer { try? FileManager.default.removeItem(at: exportedURL) }

        let exportedAsset = AVURLAsset(url: exportedURL)
        let exportedTracks = try await exportedAsset.loadTracks(withMediaType: .video)
        let videoTrack = try #require(exportedTracks.first)
        let layout = try await videoTrack.orientedRenderLayout()
        // Source is 320x180 rotated 90° -> upright portrait output should be 180x320.
        #expect(abs(layout.renderSize.width - 180) < 1)
        #expect(abs(layout.renderSize.height - 320) < 1)

        let loadedMetadataItems = try await exportedAsset.load(.metadata)
        let parsed = await loadedMetadataItems.loadPlaybackMetadata()
        #expect(parsed.group == "Road Trip")
        #expect(parsed.activity == .running)
        #expect(parsed.weatherArea == area)
        #expect(parsed.title == "Midnight City")
        #expect(parsed.artist == "M83")
        #expect(parsed.songId == "1674217008")
        #expect(parsed.author == "Alice")
        #expect(parsed.address == "San Francisco, CA")
        #expect(abs(parsed.date.timeIntervalSince(captureDate)) < 2.0)

        let parsedLocation = try #require(parsed.location)
        #expect(abs(parsedLocation.coordinate.latitude - 37.7749) < 0.001)
        #expect(abs(parsedLocation.coordinate.longitude - (-122.4194)) < 0.001)
    }

    @Test func `AVAssetTrack normalizedLayout maps 90-degree rotated camera frame into positive bounds`() {
        let naturalSize = CGSize(width: 1920, height: 1080)
        // Standard iPhone back camera portrait transform (90° CW + translate)
        let portraitTransform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: 1080, ty: 0)
        let layout = AVAssetTrack.normalizedLayout(naturalSize: naturalSize, preferredTransform: portraitTransform)

        #expect(abs(layout.renderSize.width - 1080) < 0.5)
        #expect(abs(layout.renderSize.height - 1920) < 0.5)

        let mappedRect = CGRect(origin: .zero, size: naturalSize).applying(layout.transform)
        #expect(abs(mappedRect.minX) < 0.5)
        #expect(abs(mappedRect.minY) < 0.5)
        #expect(abs(mappedRect.maxX - 1080) < 0.5)
        #expect(abs(mappedRect.maxY - 1920) < 0.5)
    }
}

// MARK: - CloudKit Sharing, Routing & Deduplication

@Suite("CloudKit Routing & Sync", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct CloudKitRoutingTests {
    @Test("Inbox downloads only unprocessed taps addressed to the current user")
    func selectiveInboxDownload() async throws {
        func header(_ name: String, _ recipient: String) -> CKRecord {
            let message = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: name))
            message[MessageKey.recipientRecordName] = recipient
            return message
        }
        let seen = header("seen", "me")
        let other = header("other", "someoneElse")
        let new = header("new", "me")
        let removed = header("removed", "me")
        let changed = header("changed", "me")
        let fetched = header("new", "me")
        fetched[MessageKey.notification] = "New Tap"
        let messages = try await MessageRoutingHelper.inboxMessages(
            from: [other, seen, new, removed, changed], for: "me", processed: ["seen"]
        ) { ids in
            #expect(ids == [new.recordID, removed.recordID, changed.recordID])
            return [new.recordID: fetched, changed.recordID: header("changed", "someoneElse")]
        }
        #expect(messages.map(\.recordID) == [seen.recordID, new.recordID])
        #expect(messages.last?[MessageKey.notification] as? String == "New Tap")
        #expect(Set(MessageRoutingHelper.routingKeys) == Set(["recipientRecordName", "recipient"]))

        let retry = try await MessageRoutingHelper.inboxMessages(from: [seen, other], for: "me", processed: ["seen"]) { _ in
            Issue.record("An already delivered video should require only a deletion retry")
            return [:]
        }
        #expect(retry.map(\.recordID) == [seen.recordID])
    }

    @Test("Pushes during one poll share one follow-up and keep the background fetch alive")
    @MainActor
    func pushDuringPoll() async {
        let refresh = InboxRefreshCoordinator()
        var scans = 0
        let poll = refresh.request(triggeredByPush: false) {
            scans += 1
            if scans == 1 {
                for isPush in [true, true, false] {
                    _ = refresh.request(triggeredByPush: isPush) {
                        Issue.record("Another scan started while the first one was in flight")
                        return .failed
                    }
                }
                return .noData
            }
            return .newData
        }
        let result = await poll.value
        #expect(result == .newData)
        #expect(scans == 2)
        let next = await refresh.request(triggeredByPush: false) { .noData }.value
        #expect(next == .noData)
    }

    @Test("Empty groups and missing keys skip media reads and never produce upload batches")
    @MainActor
    func noRecipientBatches() async {
        let group = CKRecord(recordType: .group)
        let movie = MediaCapture.movie(URL(filePath: "/missing.mov"))
        for count in [0, 1] {
            let recipients = MessageRecipients(group: group, groupName: "Test", scope: .private, expectedCount: count, publicKeys: [])
            let result = await CKContainer.flashpaper.prepareMessages(for: .success(recipients), with: movie)
            switch result {
            case .noOtherParticipants(groupName: "Test"): #expect(count == 0)
            case .missingRecipientKeys(groupName: "Test", expectedCount: 1): #expect(count == 1)
            default: Issue.record("Unexpected preparation result")
            }
        }
    }

    @Test func `group ownership distinguishes private zone from shared zone`() {
        let ownedZone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
        let ownedGroup = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "g1", zoneID: ownedZone))

        let foreignZone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "_otherUser123")
        let memberGroup = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "g2", zoneID: foreignZone))

        #expect(ownedGroup.isOwnedByCurrentUser)
        #expect(!memberGroup.isOwnedByCurrentUser)
    }

    @Test func `deduplicatedSortedGroups removes duplicate recordIDs`() {
        let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
        let idA = CKRecord.ID(recordName: "group-a", zoneID: zone)
        let idB = CKRecord.ID(recordName: "group-b", zoneID: zone)

        let a1 = CKRecord(recordType: .group, recordID: idA)
        let a2 = CKRecord(recordType: .group, recordID: idA)
        let b1 = CKRecord(recordType: .group, recordID: idB)

        let deduped = CKContainer.deduplicatedSortedGroups([b1, a1, a2])
        #expect(deduped.count == 2)
        #expect(deduped.map(\.recordID) == [idA, idB])
    }

    @Test func `latestPublicKeyRecordsByCreator deduplicates per creator`() {
        let creatorA = CKRecord.Reference(recordID: CKRecord.ID(recordName: "_alice"), action: .none)
        let creatorB = CKRecord.Reference(recordID: CKRecord.ID(recordName: "_bob"), action: .none)

        let r1 = CKRecord(recordType: .publicKey)
        r1[CryptoKey.creator] = creatorA
        let r2 = CKRecord(recordType: .publicKey)
        r2[CryptoKey.creator] = creatorA
        let r3 = CKRecord(recordType: .publicKey)
        r3[CryptoKey.creator] = creatorB

        let deduped = MessageRoutingHelper.latestPublicKeyRecordsByCreator([r1, r2, r3])
        #expect(deduped.count == 2)
    }

    @Test func `ProcessedMessageStore tracks and deduplicates message record names`() throws {
        let suiteName = "app.flashpaper.tests.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = ProcessedMessageStore(key: "test_processed_messages")
        #expect(!store.contains("msg-1", defaults: defaults))

        store.markProcessed(["msg-1", "msg-2", "msg-1"], defaults: defaults)
        #expect(store.contains("msg-1", defaults: defaults))
        #expect(store.contains("msg-2", defaults: defaults))
        #expect(!store.contains("msg-3", defaults: defaults))

        store.clear(defaults: defaults)
        #expect(!store.contains("msg-1", defaults: defaults))
    }

    @Test func `sortableTimestampUUID maintains strict chronological ordering`() {
        let earlier = URL.sortableTimestampUUID(for: Date(timeIntervalSince1970: 1_700_000_000.125))
        let later = URL.sortableTimestampUUID(for: Date(timeIntervalSince1970: 1_797_085_413.500))
        #expect(earlier < later)
    }

    @Test func `isImageData differentiates image bytes from non-image bytes`() throws {
        let imageBytes = try #require(makeSolidImage(size: CGSize(width: 20, height: 20), color: .white).pngData())
        let randomBytes = Data([0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x71, 0x74, 0x20, 0x20])

        #expect(CKContainer.isImageData(imageBytes))
        #expect(!CKContainer.isImageData(randomBytes))
    }

    @Test func `targetRecipientRecordName resolves zone string field and legacy reference`() {
        let sharedZone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "_owner1")
        let zoneMessage = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "m1", zoneID: sharedZone))
        zoneMessage[MessageKey.recipientRecordName] = "_recipientA"
        #expect(MessageRoutingHelper.targetRecipientRecordName(for: zoneMessage) == "_recipientA")

        let legacyMessage = CKRecord(recordType: .message)
        legacyMessage[MessageKey.recipient] = CKRecord.Reference(recordID: CKRecord.ID(recordName: "_recipientB"), action: .none)
        #expect(MessageRoutingHelper.targetRecipientRecordName(for: legacyMessage) == "_recipientB")

        let emptyMessage = CKRecord(recordType: .message)
        #expect(MessageRoutingHelper.targetRecipientRecordName(for: emptyMessage) == nil)
    }

    @Test("Processed IDs remain through cleanup retries and are removed only after acknowledgement")
    func processedIDsFollowRemoteCleanup() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = ProcessedMessageStore(key: "test_processed_messages")
        let ids = (0..<600).map { "message-\($0)" } + ["me/video-1"]
        store.markProcessed(ids, defaults: defaults)
        #expect(store.recordNames(defaults: defaults).count == 601)
        #expect(store.contains("message-0", defaults: defaults))
        store.markCleanedUp(["message-0", "me/video-1"], defaults: defaults)
        #expect(!store.contains("message-0", defaults: defaults))
        #expect(!store.contains("me/video-1", defaults: defaults))
        #expect(store.contains("message-599", defaults: defaults))
    }

    @Test("Zone snapshots and opaque change cursors survive reloads and are account scoped")
    func zoneCheckpointPersistence() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = ZoneChangeStore(root: root, key: "checkpoint")
        let record = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "pending"))
        record[MessageKey.recipientRecordName] = "me"
        let token = Data([0x01, 0x02, 0x03, 0x04])
        try store.save(records: [record], tokenData: token)
        let restored = try #require(ZoneChangeStore(root: root, key: "checkpoint").load())
        #expect(restored.records.map(\.recordID) == [record.recordID])
        #expect(restored.records.first?[MessageKey.recipientRecordName] as? String == "me")
        #expect(restored.tokenData == token)
        store.clear()
        #expect(ZoneChangeStore(root: root, key: "checkpoint").load() == nil)

        let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
        func key(for account: String) throws -> String {
            let scope = try #require(AccountScope(recordName: account))
            return ZoneChangeStore.make(
                zoneID: zone, in: CKContainer.flashpaper.privateCloudDatabase,
                recordType: .message, including: [.videoEnvelope], desiredKeys: ["recipientRecordName"], account: scope
            ).key
        }
        #expect(try key(for: "account-a") != key(for: "account-b"))

        // Legacy records file without a matching token file is rejected rather than seeding stale ghost records.
        let orphanStore = ZoneChangeStore(root: root, key: "orphan")
        let orphanDir = root.appendingPathComponent("orphan", isDirectory: true)
        try FileManager.default.createDirectory(at: orphanDir, withIntermediateDirectories: true)
        let archivedRecords = try NSKeyedArchiver.archivedData(withRootObject: [record], requiringSecureCoding: true)
        try archivedRecords.write(to: orphanDir.appendingPathComponent("records"))
        #expect(orphanStore.load() == nil)
    }

    @Test("ProcessedMessageStore partitions by zone in an account-scoped file and prunes each zone independently")
    func partitionedFileBackedProcessedStore() throws {
        let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: base) }
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let account = "_account-partition"
        // Seed legacy UserDefaults entry to verify automatic one-time file migration.
        defaults.set(["legacy-1"], forKey: AccountScope.key(Constant.processedMessageRecordNames, account: account))
        let store = ProcessedMessageStore(account: account, base: base)
        #expect(store.contains("legacy-1", defaults: defaults))
        #expect(defaults.object(forKey: AccountScope.key(Constant.processedMessageRecordNames, account: account)) == nil)

        let zoneA = InboxSourcePartition.sharedZone(ownerName: "_ownerA", zoneName: "SharedZone")
        let zoneB = InboxSourcePartition.sharedZone(ownerName: "_ownerB", zoneName: "SharedZone")
        store.markProcessed(["msg-priv"], in: .privateZone, defaults: defaults)
        store.markProcessed(["msg-a-gone", "msg-a-keep"], in: zoneA, defaults: defaults)
        store.markProcessed(["msg-b-stay"], in: zoneB, defaults: defaults)

        // Pruning zoneA independently removes msg-a-gone without touching zoneB (which may have failed).
        store.retainOnly(presentRecordNames: ["msg-a-keep"], in: zoneA, recipient: account, defaults: defaults)
        #expect(!store.contains("msg-a-gone", defaults: defaults))
        #expect(store.contains("msg-a-keep", defaults: defaults))
        #expect(store.contains("msg-b-stay", defaults: defaults))
        #expect(store.contains("msg-priv", defaults: defaults))
    }

    @Test("Asset reads reject oversized files and inbox names are idempotent and excluded from backup")
    func boundedAssetsAndInboxCommitNames() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let asset = root.appendingPathComponent("asset")
        try Data([1, 2, 3, 4]).write(to: asset)
        #expect(try CKContainer.readAssetData(at: asset, maximumBytes: 4) == Data([1, 2, 3, 4]))
        #expect(throws: (any Error).self) { try CKContainer.readAssetData(at: asset, maximumBytes: 3) }

        let inbox = root.appendingPathComponent("inbox", isDirectory: true)
        let date = Date(timeIntervalSince1970: 1_700_000_000)
        let first = URL.inboxSaveURL(in: inbox, deduplicationID: "record-1", pathExtension: "mov", date: date)
        let repeated = URL.inboxSaveURL(in: inbox, deduplicationID: "record-1", pathExtension: "mov", date: date)
        let other = URL.inboxSaveURL(in: inbox, deduplicationID: "record-2", pathExtension: "mov", date: date)
        #expect(first == repeated)
        #expect(first != other)
        #expect(try inbox.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    @Test("Mixed delivery reports partial success and large uploads use bounded chunks")
    func mixedDeliveryOutcome() {
        let error = NSError(domain: "test", code: 1, userInfo: [NSLocalizedDescriptionKey: "offline"])
        #expect(SendUploadResult.outcome(deliveredCount: 3, expectedCount: 3, groupName: "Group", error: nil)
            == .sent(count: 3, groupName: "Group"))
        #expect(SendUploadResult.outcome(deliveredCount: 2, expectedCount: 3, groupName: "Group", error: error)
            == .partial(deliveredCount: 2, expectedCount: 3, groupName: "Group", message: "offline"))
        #expect(SendUploadResult.outcome(deliveredCount: 0, expectedCount: 3, groupName: "Group", error: error)
            == .failed("offline"))
        #expect(Array(0..<123).chunked(into: 50).map(\.count) == [50, 50, 23])
    }

    @Test("Uploads retry brief failures, accept a save whose reply was lost and stop on permanent errors")
    func uploadRetries() async throws {
        let records = (0 ..< 3).map { CKRecord(recordType: "Message", recordID: CKRecord.ID(recordName: "r\($0)")) }
        let pauses = Mutex<[Duration]>([])
        let pause: @Sendable (Duration) async throws -> Void = { delay in pauses.withLock { $0.append(delay) } }
        let calls = Mutex<[[String]]>([])

        // Offline, then a reply that is lost for one record, then success for the other.
        let recovered = await CKContainer.uploadInChunks(records, pause: pause) { pending in
            let attempt = calls.withLock { $0.append(pending.map(\.recordID.recordName)); return $0.count }
            if attempt == 1 { throw CKError(.networkFailure) }
            return Dictionary(uniqueKeysWithValues: pending.map { record in
                let name = record.recordID.recordName
                if name == "r0" { return (record.recordID, Result<CKRecord, Error>.failure(CKError(.serverRecordChanged))) }
                if name == "r1", attempt == 2 { return (record.recordID, .failure(CKError(.zoneBusy))) }
                return (record.recordID, .success(record))
            })
        }
        #expect(recovered.savedCount == 3 && recovered.firstError == nil)
        #expect(calls.withLock { $0 } == [["r0", "r1", "r2"], ["r0", "r1", "r2"], ["r1"]])
        #expect(pauses.withLock { $0 } == [.seconds(0.5), .seconds(1)])

        let attempts = Mutex(0)
        let rejected = await CKContainer.uploadInChunks(records, pause: pause) { _ in
            attempts.withLock { $0 += 1 }
            throw CKError(.quotaExceeded)
        }
        #expect(rejected.savedCount == 0 && (rejected.firstError as? CKError)?.code == .quotaExceeded)
        #expect(attempts.withLock { $0 } == 1)

        attempts.withLock { $0 = 0 }
        await #expect(throws: CKError.self) {
            try await CloudRetry.run(pause: pause) { attempts.withLock { $0 += 1 }; throw CKError(.networkUnavailable) }
        }
        #expect(attempts.withLock { $0 } == CloudRetry.maximumAttempts)
        #expect(CloudRetry.isTransient(PushError.rejected(503)) && !CloudRetry.isTransient(PushError.rejected(400)))
        #expect(CloudRetry.delay(for: CKError(.requestRateLimited, userInfo: [CKErrorRetryAfterKey: 60]), attempt: 0) == nil)
    }

    @Test("Local rescans cannot end the last remote inbox refresh")
    @MainActor
    func inboxLoadState() {
        let state = InboxLoadState()
        #expect(state.canPublishLocalSnapshot)
        state.beginRemoteRefresh()
        state.beginRemoteRefresh()
        #expect(!state.canPublishLocalSnapshot)
        state.endRemoteRefresh()
        #expect(!state.canPublishLocalSnapshot)
        state.endRemoteRefresh()
        #expect(state.canPublishLocalSnapshot)
    }

    @Test("Manual and automatic cloud flushes are serialized")
    @MainActor
    func cloudFlushSerialization() async throws {
        let coordinator = CloudFlushCoordinator()
        var active = 0
        var maximum = 0
        var events = [String]()
        let first = Task { @MainActor in
            try await coordinator.run {
                active += 1
                maximum = max(maximum, active)
                events.append("first-start")
                try await Task.sleep(for: .milliseconds(30))
                events.append("first-end")
                active -= 1
                return 1
            }
        }
        await Task.yield()
        let second = Task { @MainActor in
            await coordinator.run {
                active += 1
                maximum = max(maximum, active)
                events.append("second")
                active -= 1
                return 2
            }
        }
        #expect(try await first.value == 1)
        #expect(await second.value == 2)
        #expect(maximum == 1)
        #expect(events == ["first-start", "first-end", "second"])
    }
}

// MARK: - Pending Send & Cancel Countdown State Machine

@Suite("Pending Send State Machine", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct PendingSendStateMachineTests {
    @Test("Cancel Send pops once, stays tappable on entry and survives an interrupted exit")
    @MainActor
    func cancelSendPop() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let host = UIViewController()
        let button = CancelSendButton(frame: .zero)
        button.heightAnchor.constraint(equalToConstant: 44).isActive = true
        host.navigationItem.titleView = button
        window.rootViewController = UINavigationController(rootViewController: host)
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        #expect(button.isHidden)
        button.setVisible(true, reduceMotion: false)
        window.layoutIfNeeded()
        #expect(!button.isHidden && button.isUserInteractionEnabled && button.isAccessibilityElement)
        #expect(button.bounds.height == 44 && button.bounds.width > 44)
        let showDeadline = ContinuousClock.now + .seconds(5)
        while (button.transform != .identity || button.alpha != 1), ContinuousClock.now < showDeadline {
            try await Task.sleep(for: .milliseconds(16))
        }
        button.setVisible(true, reduceMotion: false)
        #expect(button.transform == .identity && button.alpha == 1)

        button.setVisible(false, reduceMotion: false)
        #expect(!button.isHidden && !button.isUserInteractionEnabled && !button.isAccessibilityElement)
        try await Task.sleep(for: .milliseconds(90))
        button.setVisible(true, reduceMotion: false)
        let recoverDeadline = ContinuousClock.now + .seconds(5)
        while (button.transform != .identity || button.alpha != 1), ContinuousClock.now < recoverDeadline {
            try await Task.sleep(for: .milliseconds(16))
        }
        #expect(!button.isHidden && button.isUserInteractionEnabled)
        #expect(button.transform == .identity && button.alpha == 1)
        button.setVisible(false, reduceMotion: true)
        #expect(button.transform == .identity)
        // The animation completion schedules a separate main-actor task to hide the button.
        let deadline = ContinuousClock.now + .seconds(10)
        while !button.isHidden && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(16))
        }
        #expect(button.isHidden && !button.isUserInteractionEnabled)
    }

    @Test func `cancel and recording meters share the entire top area`() {
        let container = UIView(frame: CGRect(x: 0, y: 0, width: 420, height: 912))
        let recording = RecordProgressView(frame: .zero)
        let countdown = CancelSendProgressView(frame: .zero)
        CameraProgressLayout.install(recording, in: container)
        CameraProgressLayout.install(countdown, in: container)
        countdown.display(CancelSendWindow(sendID: UUID()))
        container.layoutIfNeeded()

        #expect(countdown.frame == recording.frame)
        #expect(countdown.frame.origin == .zero)
        #expect(countdown.bounds.width == container.bounds.width)
        #expect(countdown.frame.maxY == container.safeAreaLayoutGuide.layoutFrame.minY + 12)
        #expect(!countdown.isUserInteractionEnabled)
        countdown.display(nil)
        #expect(countdown.isHidden)
    }

    @Test func `countdown drains linearly over exactly three seconds`() {
        let start = ContinuousClock.now
        let window = CancelSendWindow(sendID: UUID(), now: start)
        #expect(window.deadline == start + .seconds(3))
        #expect(window.fractionRemaining(at: start) == 1)
        #expect(window.fractionRemaining(at: start + .milliseconds(1500)) == 0.5)
        #expect(window.fractionRemaining(at: start + .milliseconds(2999)) > 0)
        #expect(window.fractionRemaining(at: window.deadline) == 0)
    }

    @MainActor @Test func `countdown redisplays its current progress after an interrupted animation`() throws {
        let meter = CancelSendProgressView(frame: .zero)
        let window = CancelSendWindow(sendID: UUID(), now: .now - .seconds(1))
        meter.display(window)
        let layer = try #require(meter.layer.sublayers?.compactMap { $0 as? CAShapeLayer }.first)
        let first = try #require(layer.animation(forKey: "countdown") as? CABasicAnimation)
        meter.display(window)
        let restored = try #require(layer.animation(forKey: "countdown") as? CABasicAnimation)
        #expect(restored !== first)
        let fraction = try #require(restored.fromValue as? Double)
        #expect(abs(fraction - window.fractionRemaining(at: .now)) < 0.01)
        #expect(restored.duration > 1.8 && restored.duration <= 2)
        meter.display(nil)
        #expect(meter.isHidden && layer.animation(forKey: "countdown") == nil)
    }

    @Test func `fast encryption waits for countdown then sends once`() {
        var sm = PendingSendStateMachine<String>()
        let id = UUID()
        sm.begin(CancelSendWindow(sendID: id))
        #expect(sm.markPayloadReady("photo", for: id) == nil)
        #expect(!sm.isSending)
        #expect(sm.markCountdownElapsed(for: id) == "photo")
        #expect(sm.markCountdownElapsed(for: id) == nil)
        #expect(sm.latestWindow == nil)
        #expect(sm.isSending)
        sm.finish(id)
        #expect(!sm.isSending)
    }

    @Test func `slow encryption after countdown sends immediately when ready and clears progress`() {
        var sm = PendingSendStateMachine<String>()
        let id = UUID()
        sm.begin(CancelSendWindow(sendID: id))
        #expect(sm.markCountdownElapsed(for: id) == nil)
        #expect(sm.isSending)
        #expect(sm.markPayloadReady("video", for: id) == "video")
        sm.finish(id)
        #expect(!sm.isSending)
    }

    @Test func `cancelling before encryption completes discards late payloads and timers`() {
        var sm = PendingSendStateMachine<String>()
        let id = UUID()
        sm.begin(CancelSendWindow(sendID: id))
        sm.finish(id)
        #expect(sm.markPayloadReady("cancelled", for: id) == nil)
        #expect(sm.markCountdownElapsed(for: id) == nil)
        #expect(!sm.isSending)
    }

    @Test func `rapid captures have separate deadlines and cancel only releases the selected files`() {
        var sm = PendingSendStateMachine<String>()
        let now = ContinuousClock.now
        let first = CancelSendWindow(sendID: UUID(), now: now)
        let second = CancelSendWindow(sendID: UUID(), now: now + .seconds(1))
        sm.begin(first)
        #expect(sm.markPayloadReady("first", for: first.sendID) == nil)
        sm.begin(second)
        #expect(sm.markPayloadReady("second", for: second.sendID) == nil)
        #expect(sm.latestWindow == second)
        #expect(sm.finish(second.sendID) == "second")
        #expect(sm.latestWindow == first)
        #expect(sm.markCountdownElapsed(for: second.sendID) == nil)
        #expect(sm.markCountdownElapsed(for: first.sendID) == "first")
    }

    @Test func `finishing one send leaves other countdowns and uploads alone`() {
        var sm = PendingSendStateMachine<String>()
        let first = CancelSendWindow(sendID: UUID())
        let second = CancelSendWindow(sendID: UUID())
        sm.begin(first)
        _ = sm.markCountdownElapsed(for: first.sendID)
        sm.begin(second)
        #expect(sm.latestWindow == second)
        #expect(sm.isSending)
        _ = sm.markCountdownElapsed(for: second.sendID)
        sm.finish(first.sendID)
        #expect(sm.isSending)
        sm.finish(second.sendID)
        #expect(!sm.isSending)
    }

    @Test func `throbber stops even if it has not been drawn yet`() {
        let indicator = IndeterminateProgressView()
        #expect(indicator.subviews.first?.backgroundColor == .systemBlue)
        indicator.startAnimating()
        indicator.stopAnimating(withExitTransition: true, completion: nil)
        #expect(!indicator.isAnimating)
        indicator.isAnimating = true
        indicator.isAnimating = false
        #expect(!indicator.isAnimating)
        #expect(indicator.subviews.first?.layer.opacity == 0)
    }
}

@Suite("Capture state ordering", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct CaptureStateOrderingTests {
    @Test func reachabilityAndAudioChangesArriveInOrderOnTheMainActor() async throws {
        let reachability = Reachability(startMonitoring: false)
        let expectedPaths: [ReachabilityStatus] = [
            .offline, .online(.wifi), .online(.wwan), .unknown, .offline, .online(.wifi),
        ]
        var paths: [ReachabilityStatus] = []
        let subscription = reachability.reachabilitySubject.dropFirst().sink { paths.append($0) }
        defer { subscription.cancel() }

        let camera = CameraSessionController()
        let expectedAudio = [true, false, true, true, false, true]
        var audio: [Bool] = []
        camera.onVideoOnlyChange = { audio.append($0) }
        let queue = DispatchQueue(label: "CaptureStateOrderingTests")
        for status in expectedPaths { queue.async { reachability.publish(status) } }
        for silent in expectedAudio { queue.async { camera.publishVideoOnlyChange(silent) } }
        let deadline = ContinuousClock.now + .seconds(5)
        while (paths.count < expectedPaths.count || audio.count < expectedAudio.count),
              ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(paths == expectedPaths)
        #expect(audio == expectedAudio)
    }
}

@Suite("Profile setup", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct ProfileSetupTests {
    @Test("Only offer profile setup for missing details, once per account")
    func whenToOfferSetup() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.name] = ProfileName.placeholder
        #expect(ProfileSetupViewController.shouldPresent(for: profile, duringOnboarding: true, defaults: defaults))
        #expect(ProfileSetupViewController.shouldPresent(for: profile, duringOnboarding: false, defaults: defaults))
        defaults.set(true, forKey: Constant.profileSetupKey(for: profile.recordID.recordName))
        #expect(!ProfileSetupViewController.shouldPresent(for: profile, duringOnboarding: false, defaults: defaults))

        let other = CKRecord(recordType: .userAlias)
        other[UserAliasKey.name] = "Ada"
        #expect(ProfileSetupViewController.shouldPresent(for: other, duringOnboarding: true, defaults: defaults))
        #expect(!ProfileSetupViewController.shouldPresent(for: other, duringOnboarding: false, defaults: defaults))
        other[UserAliasKey.avatar] = CKAsset(fileURL: URL.randomURL)
        #expect(!ProfileSetupViewController.shouldPresent(for: other, duringOnboarding: true, defaults: defaults))
    }

    @Test("Name suggestions stay private and never replace typed, cleared or saved names")
    func suggestions() {
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.name] = ProfileName.placeholder
        let setup = ProfileSetupViewController(profile: profile)
        setup.loadViewIfNeeded()
        #expect(!setup.nameField.isFirstResponder)
        #expect(setup.nameField.textContentType == .name)
        #expect(!setup.continueButton.isEnabled)
        setup.applySuggestedName("  Kai Lee  ")
        #expect(setup.nameField.text == "Kai Lee")
        #expect(setup.continueButton.isEnabled)
        #expect(profile[UserAliasKey.name] as? String == ProfileName.placeholder)
        setup.nameField.text = "K"
        setup.nameField.sendActions(for: .editingChanged)
        setup.applySuggestedName("Other")
        #expect(setup.nameField.text == "K")
        setup.nameField.text = ""
        setup.nameField.sendActions(for: .editingChanged)
        setup.applySuggestedName("Other")
        #expect(setup.nameField.text == "")
        #expect(!setup.continueButton.isEnabled)

        profile[UserAliasKey.name] = "Avi"
        let existing = ProfileSetupViewController(profile: profile)
        existing.loadViewIfNeeded()
        existing.applySuggestedName("Other")
        #expect(existing.nameField.text == "Avi")
        #expect(existing.continueButton.isEnabled)
    }

    @Test("Selecting a contact previews a name and a square photo without writing to the account")
    func useContactCard() throws {
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.name] = ProfileName.placeholder
        let setup = ProfileSetupViewController(profile: profile)
        setup.loadViewIfNeeded()
        let card = CNMutableContact()
        card.givenName = "Jo"
        card.familyName = "Lee"
        card.imageData = makeSolidImage(size: CGSize(width: 240, height: 180), color: .systemIndigo).pngData()
        setup.contactPicker(CNContactPickerViewController(), didSelect: card)
        setup.applySuggestedName("Late suggestion")
        #expect(setup.nameField.text?.contains("Jo") == true)
        #expect(setup.nameField.text?.contains("Lee") == true)
        #expect(setup.continueButton.isEnabled)
        let avatar = try #require(setup.view.descendant(UIButton.self, label: "Change Photo"))
        #expect(avatar.currentImage?.size == CGSize(width: 256, height: 256))
        #expect(profile[UserAliasKey.name] as? String == ProfileName.placeholder)
        #expect(profile[UserAliasKey.avatar] == nil)
    }

    @Test("Selecting a partial card preserves missing fields and leaves the profile editable in Settings")
    func partialCard() throws {
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.name] = "My display name"
        let editor = ProfileSetupViewController(profile: profile, mode: .edit)
        editor.loadViewIfNeeded()
        let picker = CNContactPickerViewController()
        let photoOnly = CNMutableContact()
        photoOnly.imageData = makeSolidImage(size: CGSize(width: 128, height: 128), color: .orange).pngData()
        editor.contactPicker(picker, didSelect: photoOnly)
        #expect(editor.nameField.text == "My display name")
        let nameOnly = CNMutableContact()
        nameOnly.nickname = "Mo"
        editor.contactPicker(picker, didSelect: nameOnly)
        #expect(editor.nameField.text == "Mo")
        let empty = CNMutableContact()
        empty.emailAddresses = [CNLabeledValue(label: CNLabelHome, value: "test@example.org" as NSString)]
        editor.contactPicker(picker, didSelect: empty)
        #expect(editor.nameField.text == "Mo")
        #expect(editor.view.descendant(UIButton.self, label: "Change Photo")?.currentImage != nil)
        #expect(editor.continueButton.configuration?.title == "Save")
        #expect(profile[UserAliasKey.name] as? String == "My display name")
    }

    @Test("Blank, device and generic names are ignored")
    func validName() {
        for name in ["", "   \n", " iPhone", "iPad", "flashpaper USER "] {
            #expect(ProfileName.usable(name) == nil)
        }
        #expect(ProfileName.usable("  Jo 🌍\n") == "Jo 🌍")
        let longest = String(repeating: "a", count: 120)
        #expect(ProfileName.usable(longest) == longest)
        #expect(ProfileName.usable(longest + "x") == nil)
        #expect(ProfileName.usable(String(repeating: "🌍", count: 60)) != nil)
        #expect(ProfileName.usable(String(repeating: "🌍", count: 61)) == nil)
    }

    @Test("A reused profile cell ignores the previous account's avatar")
    func reusedAvatarCell() async throws {
        let previous = Current.cloudKitUserSubject.value
        defer { Current.cloudKitUserSubject.send(previous) }
        let first = CKRecord(recordType: .userAlias)
        let second = CKRecord(recordType: .userAlias)
        let oldAvatar = makeSolidImage(size: CGSize(width: 24, height: 24), color: .red)
        let newAvatar = makeSolidImage(size: CGSize(width: 24, height: 24), color: .blue)
        var continuation: CheckedContinuation<(username: String, avatar: UIImage?)?, Never>?
        let cell = AvatarNameTableViewCell(style: .default, reuseIdentifier: "profile")
        cell.fetchProfile = { id in
            if id == first.recordID {
                return await withCheckedContinuation { continuation = $0 }
            }
            return ("Second", newAvatar)
        }
        Current.cloudKitUserSubject.send(first)
        cell.configure()
        let deadline = ContinuousClock.now + .seconds(2)
        while continuation == nil && ContinuousClock.now < deadline { await Task.yield() }
        let pending = try #require(continuation)
        cell.prepareForReuse()
        Current.cloudKitUserSubject.send(second)
        cell.configure()
        pending.resume(returning: ("First", oldAvatar))
        while cell.avatarView.image(for: .normal) !== newAvatar && ContinuousClock.now < deadline {
            await Task.yield()
        }
        #expect(cell.avatarView.image(for: .normal) === newAvatar)
        await Task.yield()
        #expect(cell.avatarView.image(for: .normal) === newAvatar)
    }

    @Test("Profile photos use a centered, square thumbnail that fits in photo metadata")
    func avatar() throws {
        let image = UIGraphicsImageRenderer(size: CGSize(width: 300, height: 100)).image { context in
            UIColor.red.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 300, height: 100))
            UIColor.blue.setFill()
            context.fill(CGRect(x: 100, y: 0, width: 100, height: 100))
        }
        let data = try #require(image.profilePhotoData())
        let decoded = try #require(UIImage(data: data)?.cgImage)
        #expect(decoded.width == 256)
        #expect(decoded.height == 256)
        #expect(data.count <= 32_000)
        let context = try #require(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                             space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        context.draw(decoded, in: CGRect(x: 0, y: 0, width: 256, height: 256))
        let pixel = try #require(context.data?.assumingMemoryBound(to: UInt8.self))
        #expect(pixel[2] > 240)
        #expect(pixel[0] < 15)
    }

    @Test("An interrupted profile dismissal restores every editing control")
    func interruptedDismissal() throws {
        let profile = CKRecord(recordType: .userAlias)
        profile[UserAliasKey.name] = "Ada"
        let setup = ProfileSetupViewController(profile: profile)
        setup.loadViewIfNeeded()
        #expect(setup.continueButton.isEnabled && setup.nameField.isEnabled)
        let skip = try #require(setup.view.descendant(UIButton.self, label: L10n.onboardingNotNow))
        skip.sendActions(for: .touchUpInside)
        #expect(!setup.continueButton.isEnabled && !setup.nameField.isEnabled)
        setup.viewDidAppear(false)
        #expect(setup.continueButton.isEnabled && setup.nameField.isEnabled)
        #expect(setup.continueButton.configuration?.showsActivityIndicator == false)
    }
}

@Suite("CloudKit Fresh Container & Onboarding Tests", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct CloudKitBootstrapAndOnboardingTests {
    @Test("The installed app, CloudKit and nearby discovery use the Flashpaper identity")
    func appIdentity() throws {
        let bundle = Bundle.main
        let identifier = try #require(bundle.bundleIdentifier)
        #expect(identifier == "com.joeblau.flashpaper")
        #expect(bundle.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String == "Flashpaper")
        #expect(CKContainer.flashpaperContainerIdentifier == "iCloud.\(identifier)")
        let services = try #require(bundle.object(forInfoDictionaryKey: "NSBonjourServices") as? [String])
        #expect(Set(services) == ["_flashpaper-pair._tcp", "_flashpaper-pair._udp", "_DDFA310ED6D0._tcp"])
    }

    @Test("Sign-in keeps server record identifiers private and respects the requested retry delay")
    func signInFailure() {
        let failure = CKError(.permissionFailure, userInfo: [NSLocalizedDescriptionKey: "Private record ID 12345"])
        #expect(!CKContainer.signInMessage(for: failure).contains("12345"))
        #expect(CKContainer.signInMessage(for: failure).contains("Flashpaper"))
        #expect(CKContainer.signInRetryDelay(for: failure) == nil)
        let pending = CKError(.badContainer, userInfo: [CKErrorRetryAfterKey: 3.0])
        #expect(CKContainer.signInRetryDelay(for: pending) == 3)
        let limited = CKError(.requestRateLimited, userInfo: [CKErrorRetryAfterKey: 45.0])
        #expect(CKContainer.signInRetryDelay(for: limited) == nil)
    }

    #if DEBUG && FLASHPAPER_SIGN_IN_TESTS
    @Test("Continue with iCloud loads the signed-in user’s Flashpaper profile")
    @MainActor
    func liveSignIn() async throws {
        let container = CKContainer.flashpaper
        let profile = try await container.signIn()
        let account = try await container.userRecordID()
        let saved = try await container.publicCloudDatabase.record(for: profile.recordID)
        #expect((saved[UserAliasKey.creator] as? CKRecord.Reference)?.recordID == account)
        if let suggested = await container.suggestedProfileName(for: profile) {
            #expect(ProfileName.usable(suggested) != nil)
        }
    }
    #endif

    @Test("Deterministic CloudKit record IDs avoid requiring queryable indexes")
    func deterministicRecordIDs() {
        let userID = CKRecord.ID(recordName: "_abc123def456")
        let aliasID = CKContainer.userAliasRecordID(for: userID)
        let publicKeyID = CKContainer.publicKeyRecordID(for: userID)
        let privateKeyID = CKContainer.privateKeyRecordID

        #expect(aliasID.recordName == "flashpaper-user-_abc123def456")
        #expect(publicKeyID.recordName == "flashpaper-public-key-_abc123def456")
        #expect(privateKeyID.recordName == "flashpaper-private-key")
        #expect(aliasID != publicKeyID)
    }

    @Test("Missing schema or unindexed field CloudKit errors are identified cleanly")
    func missingSchemaOrIndexErrorDetection() {
        let unknownItem = NSError(domain: CKErrorDomain, code: CKError.unknownItem.rawValue)
        let invalidArgs = NSError(domain: CKErrorDomain, code: CKError.invalidArguments.rawValue)
        let networkError = NSError(domain: CKErrorDomain, code: CKError.networkUnavailable.rawValue)

        #expect(CKContainer.isMissingSchemaOrIndexError(unknownItem))
        #expect(CKContainer.isMissingSchemaOrIndexError(invalidArgs))
        #expect(!CKContainer.isMissingSchemaOrIndexError(networkError))
    }

    @Test("CloudKit Production undeployed field errors are detected for safe fallback")
    func productionSchemaFieldErrorDetection() {
        let rejected = NSError(domain: CKErrorDomain, code: CKError.serverRejectedRequest.rawValue)
        let invalidArgs = NSError(domain: CKErrorDomain, code: CKError.invalidArguments.rawValue)
        let partial = NSError(
            domain: CKErrorDomain,
            code: CKError.partialFailure.rawValue,
            userInfo: [CKPartialErrorsByItemIDKey: [CKRecord.ID(recordName: "pk"): rejected]]
        )
        let networkError = NSError(domain: CKErrorDomain, code: CKError.networkUnavailable.rawValue)
        let authError = NSError(domain: CKErrorDomain, code: CKError.notAuthenticated.rawValue)

        #expect(CKContainer.isProductionSchemaFieldError(rejected))
        #expect(CKContainer.isProductionSchemaFieldError(invalidArgs))
        #expect(CKContainer.isProductionSchemaFieldError(partial))
        #expect(!CKContainer.isProductionSchemaFieldError(networkError))
        #expect(!CKContainer.isProductionSchemaFieldError(authError))
    }

    @Test("Creator ownership check accepts __defaultOwner__ for self and blocks other users")
    func creatorOwnershipHandlesDefaultOwner() {
        let me = CKRecord.ID(recordName: "_self_user_id")
        let bob = CKRecord.ID(recordName: "_bob_user_id")

        // Self-created records in CloudKit public DB report __defaultOwner__.
        #expect(CKRecord.matchesCreatorRecordName(CKCurrentUserDefaultName, expectedUserID: me, currentUserID: me))
        #expect(CKRecord.matchesCreatorRecordName(me.recordName, expectedUserID: me, currentUserID: me))
        // __defaultOwner__ must NEVER authenticate someone else's record or when currentUserID is unknown.
        #expect(!CKRecord.matchesCreatorRecordName(CKCurrentUserDefaultName, expectedUserID: bob, currentUserID: me))
        #expect(!CKRecord.matchesCreatorRecordName(CKCurrentUserDefaultName, expectedUserID: me, currentUserID: nil))
        // Concrete record names match only the exact expected user.
        #expect(CKRecord.matchesCreatorRecordName(bob.recordName, expectedUserID: bob, currentUserID: me))
        #expect(!CKRecord.matchesCreatorRecordName(bob.recordName, expectedUserID: me, currentUserID: me))
        #expect(!CKRecord.matchesCreatorRecordName(nil, expectedUserID: me, currentUserID: me))
        // Unsaved local record has nil creatorUserRecordID and fails closed.
        let unsaved = CKRecord(recordType: .publicKey)
        #expect(!unsaved.isCreatedBy(me, currentUserID: me))
    }

    @Test("OnboardingViewController toggles loading, errors, and button titles cleanly")
    @MainActor
    func onboardingControllerStates() {
        let vc = OnboardingViewController(
            title: "iCloud",
            image: UIImage(systemName: "icloud.fill"),
            description: "Uses your iCloud account",
            buttonText: "Continue with iCloud",
            secondaryButtonText: "Not Now",
            valueAction: { _ in },
            secondaryAction: { _ in }
        )
        vc.loadViewIfNeeded()

        #expect(vc.valueError.isHidden)
        #expect(!vc.secondaryButton.isHidden)
        #expect(vc.valueButton.isEnabled)
        #expect(vc.valueButton.configuration?.title == "Continue with iCloud")

        vc.setLoading(true)
        #expect(!vc.valueButton.isEnabled)
        #expect(!vc.secondaryButton.isEnabled)
        #expect(vc.valueButton.configuration?.showsActivityIndicator == true)

        vc.setLoading(false)
        #expect(vc.valueButton.isEnabled)
        #expect(vc.valueButton.configuration?.showsActivityIndicator == false)
        #expect(vc.valueButton.configuration?.title == "Continue with iCloud")

        vc.show(error: "iCloud unavailable")
        #expect(!vc.valueError.isHidden)
        #expect(vc.valueError.text == "iCloud unavailable")

        vc.show(error: nil)
        #expect(vc.valueError.isHidden)

        vc.setLoading(true)
        vc.setButtonTitle("Open Settings")
        #expect(vc.valueButton.configuration?.title == nil)
        vc.setLoading(false)
        #expect(vc.valueButton.configuration?.title == "Open Settings")
    }

    @Test("Every onboarding step keeps the primary action in reach and only optional steps offer a skip",
          arguments: [CGSize(width: 375, height: 647), CGSize(width: 390, height: 763),
                      CGSize(width: 420, height: 816), CGSize(width: 768, height: 980)])
    @MainActor
    func onboardingStepLayout(size: CGSize) {
        let root = RootViewController()
        let steps = [root.onboardingICloud, root.onboardingCamera, root.onboardingMicrophone,
                     root.onboardingNotifications, root.onboardingLocation, root.onboardingMotion, root.onboardingWeather]
        var buttonPositions = Set<CGFloat>()
        for (index, page) in steps.enumerated() {
            page.traitOverrides.preferredContentSizeCategory = .large
            page.view.frame = CGRect(origin: .zero, size: size)
            page.view.layoutIfNeeded()
            let primary = page.valueButton.convert(page.valueButton.bounds, to: page.view)
            #expect(page.view.bounds.contains(primary))
            #expect(primary.height >= 56)
            #expect(primary.width <= 480)
            buttonPositions.insert(primary.midY)
            #expect(page.progress.numberOfPages == steps.count)
            #expect(page.progress.currentPage == index)
            #expect(!page.progress.isUserInteractionEnabled)
            #expect(page.progress.accessibilityLabel == L10n.onboardingProgress(index + 1, steps.count))
            let progress = page.progress.convert(page.progress.bounds, to: page.view)
            #expect(progress.maxY <= primary.minY)

            let optional = page === root.onboardingNotifications || page === root.onboardingLocation ||
                page === root.onboardingMotion || page === root.onboardingWeather
            #expect(page.secondaryButton.isHidden == !optional)
            if optional {
                let secondary = page.secondaryButton.convert(page.secondaryButton.bounds, to: page.view)
                #expect(secondary.height >= 44)
                #expect(secondary.minY >= primary.maxY)
                #expect(page.view.bounds.contains(secondary))
            }
        }
        #expect(buttonPositions.count == 1, "Primary button centers \(buttonPositions)")
    }

    @Test("Large text and permission errors keep all actions reachable by scrolling")
    @MainActor
    func onboardingAccessibilityLayout() throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let page = RootViewController().onboardingLocation
        window.traitOverrides.preferredContentSizeCategory = .accessibilityExtraExtraExtraLarge
        window.addSubview(page.view)
        page.view.frame = CGRect(x: 0, y: 0, width: 375, height: 647)

        page.show(error: "Enable location access in Settings, then return here to try again.")
        page.view.layoutIfNeeded()
        let normal = UITraitCollection(preferredContentSizeCategory: .large)
        let footnote = UIFont.preferredFont(forTextStyle: .footnote, compatibleWith: normal)
        #expect(page.valueError.font.pointSize > footnote.pointSize)

        let scroll = try #require(page.view.subviews.compactMap { $0 as? UIScrollView }.first)
        let error = page.valueError.convert(page.valueError.bounds, to: scroll)
        let primary = page.valueButton.convert(page.valueButton.bounds, to: scroll)
        let secondary = page.secondaryButton.convert(page.secondaryButton.bounds, to: scroll)
        #expect(scroll.contentSize.height > scroll.bounds.height)
        #expect(scroll.contentSize.width == scroll.bounds.width)
        #expect(error.maxY <= primary.minY)
        #expect(primary.maxY <= secondary.minY)
        #expect(secondary.maxY <= scroll.contentSize.height)
    }

    @Test("Existing media authorization states choose a complete onboarding action")
    @MainActor
    func existingMediaPermissions() {
        #expect(RootViewController.mediaPermissionAction(.authorized, deviceAvailable: true) == .advance)
        #expect(RootViewController.mediaPermissionAction(.notDetermined, deviceAvailable: true) == .request)
        #expect(RootViewController.mediaPermissionAction(.denied, deviceAvailable: true) == .settings)
        #expect(RootViewController.mediaPermissionAction(.restricted, deviceAvailable: true) == .settings)
        #expect(RootViewController.mediaPermissionAction(.notDetermined, deviceAvailable: false) == .advance)
    }

    @Test("Skipped and superseded permission requests cannot advance onboarding")
    @MainActor
    func stalePermissionRequests() {
        let root = RootViewController()
        let page = root.onboardingNotifications
        root.onboarding.setViewControllers([page], animated: false)
        let skipped = root.beginPermissionRequest(for: .notifications)
        root.cancelPermissionRequest(for: .notifications)
        #expect(!root.finishPermissionRequest(skipped, for: .notifications, controller: page))

        let stale = root.beginPermissionRequest(for: .notifications)
        let current = root.beginPermissionRequest(for: .notifications)
        #expect(!root.finishPermissionRequest(stale, for: .notifications, controller: page))
        #expect(root.finishPermissionRequest(current, for: .notifications, controller: page))

        let hidden = root.beginPermissionRequest(for: .notifications)
        root.onboarding.setViewControllers([root.onboardingICloud], animated: false)
        #expect(!root.finishPermissionRequest(hidden, for: .notifications, controller: page))
    }

    @Test("Root navigation retains the latest account across completed and cancelled dismissals")
    func rootNavigationRequests() {
        var state = RootNavigationState()
        let first = UUID()
        state.request(.loggedIn(account: "account-a"))
        state.beginDismissal(first)
        state.request(.loggedOut)
        let unknownDismissal = state.finishDismissal(UUID())
        let completedDismissal = state.finishDismissal(first)
        #expect(!unknownDismissal && completedDismissal)
        #expect(state.requested == .loggedOut && state.dismissalID == nil)

        let interrupted = UUID()
        state.beginDismissal(interrupted)
        state.request(.loggedIn(account: "account-b"))
        let interruptedDismissal = state.finishDismissal(interrupted)
        #expect(interruptedDismissal)
        #expect(state.requested == .loggedIn(account: "account-b") && state.dismissalID == nil)
        let retry = UUID()
        state.beginDismissal(retry)
        let retriedDismissal = state.finishDismissal(retry)
        #expect(retriedDismissal)
    }

    @Test("Root navigation settles on the latest account when requests interrupt presentations and dismissals")
    @MainActor
    func rootNavigationAcrossTransitions() async throws {
        final class Screen: UIViewController {
            let destination: RootDestination
            init(_ destination: RootDestination) {
                self.destination = destination
                super.init(nibName: nil, bundle: nil)
            }

            @available(*, unavailable)
            required init?(coder _: NSCoder) { nil }
        }
        let root = RootViewController()
        root.makeRootController = { Screen($0) }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = root
        window.isHidden = false
        defer { window.isHidden = true }
        func shown() -> RootDestination? { (root.presentedViewController as? Screen)?.destination }
        func waitUntil(_ condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now + .seconds(10)
            while !condition(), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(5))
            }
        }
        func settle() async throws {
            try await waitUntil {
                !root.isSettlingRoot && root.presentedViewController?.isBeingPresented != true &&
                    root.presentedViewController?.isBeingDismissed != true
            }
        }

        root.requestRoot(.loggedIn(account: "account-a"))
        try await settle()
        #expect(shown() == .loggedIn(account: "account-a"))

        // The signed-out screen animates in. A sign-in during that animation must wait for it.
        root.requestRoot(.loggedOut)
        try await waitUntil { shown() == .loggedOut && root.presentedViewController?.isBeingPresented == true }
        #expect(shown() == .loggedOut && root.presentedViewController?.isBeingPresented == true)
        root.requestRoot(.loggedIn(account: "account-a"))
        root.requestRoot(.loggedIn(account: "account-b"))
        try await settle()
        #expect(shown() == .loggedIn(account: "account-b"))

        // The signed-in screen is presenting its own sheet.
        let signedIn = try #require(root.presentedViewController)
        signedIn.present(UIViewController(), animated: true)
        root.requestRoot(.loggedIn(account: "account-c"))
        try await settle()
        #expect(shown() == .loggedIn(account: "account-c"))
        #expect(root.presentedViewController?.presentedViewController == nil)

        // Another dismissal of the signed-in screen is already running.
        let leaving = try #require(root.presentedViewController)
        leaving.dismiss(animated: true)
        root.requestRoot(.loggedIn(account: "account-d"))
        try await settle()
        #expect(shown() == .loggedIn(account: "account-d"))

        let current = root.presentedViewController
        root.requestRoot(.loggedIn(account: "account-d"))
        #expect(root.presentedViewController === current && !root.isSettlingRoot)
    }

    @Test("Root navigation recovers when UIKit drops or outlasts a root transition")
    @MainActor
    func rootNavigationRecoversFromDroppedTransitions() async throws {
        final class Screen: UIViewController {
            let destination: RootDestination
            var dropsNextDismissal = false
            var droppedDismissals = 0
            var dismissalsDuringSheetDismissal = 0
            init(_ destination: RootDestination) {
                self.destination = destination
                super.init(nibName: nil, bundle: nil)
            }

            @available(*, unavailable)
            required init?(coder _: NSCoder) { nil }

            // Stands in for a dismissal UIKit refuses: the completion never runs.
            override func dismiss(animated flag: Bool, completion: (() -> Void)? = nil) {
                if dropsNextDismissal {
                    dropsNextDismissal = false
                    droppedDismissals += 1
                    return
                }
                if presentedViewController?.isBeingDismissed == true { dismissalsDuringSheetDismissal += 1 }
                super.dismiss(animated: flag, completion: completion)
            }
        }
        // A sheet whose dismissal outlasts the root's 0.5 s transition check.
        final class SlowSheet: UIViewController, UIViewControllerTransitioningDelegate,
            UIViewControllerAnimatedTransitioning
        {
            init() {
                super.init(nibName: nil, bundle: nil)
                modalPresentationStyle = .overFullScreen
                transitioningDelegate = self
            }

            @available(*, unavailable)
            required init?(coder _: NSCoder) { nil }

            func animationController(forDismissed _: UIViewController) -> UIViewControllerAnimatedTransitioning? { self }
            func transitionDuration(using _: UIViewControllerContextTransitioning?) -> TimeInterval { 1.5 }
            func animateTransition(using context: UIViewControllerContextTransitioning) {
                let view = context.view(forKey: .from)
                UIView.animate(withDuration: transitionDuration(using: context), animations: { view?.alpha = 0 }) { _ in
                    context.completeTransition(!context.transitionWasCancelled)
                }
            }
        }
        let root = RootViewController()
        root.makeRootController = { Screen($0) }
        func shown() -> RootDestination? { (root.presentedViewController as? Screen)?.destination }
        func waitUntil(_ condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now + .seconds(10)
            while !condition(), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(5))
            }
        }
        func settle() async throws {
            try await waitUntil {
                !root.isSettlingRoot && root.presentedViewController?.isBeingPresented != true &&
                    root.presentedViewController?.isBeingDismissed != true
            }
        }

        // UIKit refuses the animated signed-out presentation while the root is off screen.
        root.loadViewIfNeeded()
        root.requestRoot(.loggedOut)
        #expect(root.presentedViewController == nil && root.isSettlingRoot)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = root
        window.isHidden = false
        defer { window.isHidden = true }
        try await settle()
        #expect(shown() == .loggedOut)

        root.requestRoot(.loggedIn(account: "account-a"))
        try await settle()
        #expect(shown() == .loggedIn(account: "account-a"))

        // The dismissal of the signed-in screen is dropped and never completes.
        let dropping = try #require(root.presentedViewController as? Screen)
        dropping.dropsNextDismissal = true
        root.requestRoot(.loggedIn(account: "account-b"))
        try await settle()
        #expect(dropping.droppedDismissals == 1)
        #expect(shown() == .loggedIn(account: "account-b"))

        // The signed-in screen's own sheet takes longer to leave than the root's check interval.
        let signedIn = try #require(root.presentedViewController as? Screen)
        signedIn.present(SlowSheet(), animated: false)
        root.requestRoot(.loggedIn(account: "account-c"))
        try await settle()
        #expect(shown() == .loggedIn(account: "account-c"))
        #expect(signedIn.dismissalsDuringSheetDismissal == 0)
    }

    @Test("Root dismissal settles without looping when outgoing root auto-presents a fullScreen child in viewDidAppear (F102)")
    @MainActor
    func rootDismissalBreaksFullScreenAutoPresentLoop() async throws {
        final class AutoPresentingScreen: UIViewController {
            let destination: RootDestination
            var childPresentations = 0
            private lazy var child: UIViewController = {
                let vc = UIViewController()
                vc.modalPresentationStyle = .fullScreen
                return vc
            }()

            init(_ destination: RootDestination) {
                self.destination = destination
                super.init(nibName: nil, bundle: nil)
            }

            @available(*, unavailable)
            required init?(coder _: NSCoder) { nil }

            override func viewDidAppear(_ animated: Bool) {
                super.viewDidAppear(animated)
                guard case .loggedIn = destination,
                      viewIfLoaded?.window != nil, !isBeingDismissed, presentedViewController == nil else { return }
                childPresentations += 1
                present(child, animated: false)
            }
        }

        let root = RootViewController()
        root.makeRootController = { AutoPresentingScreen($0) }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = root
        window.isHidden = false
        defer { window.isHidden = true }

        func shown() -> RootDestination? { (root.presentedViewController as? AutoPresentingScreen)?.destination }
        func waitUntil(_ condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now + .seconds(5)
            while !condition(), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
        }

        root.requestRoot(.loggedIn(account: "account-a"))
        try await waitUntil {
            !root.isSettlingRoot &&
                (root.presentedViewController as? AutoPresentingScreen)?.presentedViewController != nil
        }
        let outgoing = try #require(root.presentedViewController as? AutoPresentingScreen)
        #expect(outgoing.childPresentations == 1)
        #expect(outgoing.presentedViewController != nil)

        // Signing out must dismiss the entire stack atomically without re-triggering viewDidAppear on outgoing.
        root.requestRoot(.loggedOut)
        try await waitUntil {
            !root.isSettlingRoot && shown() == .loggedOut
        }
        #expect(shown() == .loggedOut)
        #expect(outgoing.childPresentations == 1)

        // Switching accounts must also settle cleanly.
        root.requestRoot(.loggedIn(account: "account-b"))
        try await waitUntil {
            !root.isSettlingRoot &&
                (root.presentedViewController as? AutoPresentingScreen)?.destination == .loggedIn(account: "account-b") &&
                root.presentedViewController?.presentedViewController != nil
        }
        let secondOutgoing = try #require(root.presentedViewController as? AutoPresentingScreen)
        root.requestRoot(.loggedIn(account: "account-c"))
        try await waitUntil {
            !root.isSettlingRoot && shown() == .loggedIn(account: "account-c")
        }
        #expect(shown() == .loggedIn(account: "account-c"))
        #expect(secondOutgoing.childPresentations == 1)
    }

    @Test("Profile aliases resolve to a stable creator account")
    func stableAccountIdentity() throws {
        let creator = CKRecord.ID(recordName: "_stable-user")
        func alias(_ recordName: String, _ displayName: String) -> CKRecord {
            let record = CKRecord(recordType: .userAlias, recordID: .init(recordName: recordName))
            record[UserAliasKey.creator] = CKRecord.Reference(recordID: creator, action: .none)
            record[UserAliasKey.name] = displayName
            return record
        }
        let original = alias("legacy-alias", "Before")
        let updated = alias("flashpaper-user-_stable-user", "After")
        #expect(original.stableAccountIdentifier == "_stable-user")
        #expect(updated.stableAccountIdentifier == original.stableAccountIdentifier)
        let other = CKRecord(recordType: .userAlias, recordID: .init(recordName: "other-alias"))
        other[UserAliasKey.creator] = CKRecord.Reference(recordID: .init(recordName: "_other-user"), action: .none)
        #expect(other.stableAccountIdentifier != original.stableAccountIdentifier)

        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let legacy = SavedTapStore.resolvedDirectory(root: root, account: original.recordID.recordName)
        try FileManager.default.createDirectory(at: legacy, withIntermediateDirectories: true)
        try Data("saved tap".utf8).write(to: legacy.appendingPathComponent("fixture.jpg"))
        let stable = SavedTapStore.resolvedDirectory(root: root,
                                                     account: original.stableAccountIdentifier,
                                                     legacyAccount: original.recordID.recordName)
        #expect(stable != legacy)
        #expect(FileManager.default.fileExists(atPath: stable.appendingPathComponent("fixture.jpg").path))
        let reopened = SavedTapStore.resolvedDirectory(root: root,
                                                       account: updated.stableAccountIdentifier,
                                                       legacyAccount: updated.recordID.recordName)
        #expect(reopened == stable)
    }
}


@MainActor
final class PreviewPlayer: NSObject, MusicPlaybackControlling {
    var nowPlayingItem: MPMediaItem? { nil }
    var playbackState = MPMusicPlaybackState.paused
    private var playbackTime = 63.0
    private(set) var playbackTimeReads = 0
    private(set) var notificationStartCount = 0
    private(set) var notificationEndCount = 0
    var currentPlaybackTime: TimeInterval {
        get {
            playbackTimeReads += 1
            return playbackTime
        }
        set { playbackTime = newValue }
    }
    func play() { playbackState = .playing }
    func pause() { playbackState = .paused }
    func beginGeneratingPlaybackNotifications() { notificationStartCount += 1 }
    func endGeneratingPlaybackNotifications() { notificationEndCount += 1 }
}


func testTone(frequency: Double, count: Int) -> [Int16] {
    let increment = 2 * Double.pi * frequency / 48_000
    return (0 ..< count).map { Int16(10_000 * sin(increment * Double($0))) }
}

func writeTestSong(to url: URL, format: AVAudioFormat) throws {
    let samples = [Int16](repeating: 0, count: 48_000) + testTone(frequency: 1200, count: 48_000)
    let file = try AVAudioFile(forWriting: url, settings: format.settings, commonFormat: .pcmFormatInt16, interleaved: true)
    let buffer = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(samples.count)))
    buffer.frameLength = buffer.frameCapacity
    let channel = try #require(buffer.int16ChannelData?[0])
    channel.update(from: samples, count: samples.count)
    try file.write(from: buffer)
}

/// Measure the two distinct signals in the decoded AAC, including after encryption and delivery.
func audioLevels(in asset: AVURLAsset) async throws -> (microphone: Double, music: Double) {
    let reader = try AVAssetReader(asset: asset)
    let tracks = try await asset.loadTracks(withMediaType: .audio)
    let track = try #require(tracks.first)
    let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
        AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: 1,
        AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false,
    ])
    let provider = reader.outputProvider(for: output)
    try reader.start()
    var samples: [Int16] = []
    while let frame = try await provider.next() {
        let decoded: [Int16] = try frame.withUnsafeSampleBuffer { buffer in
            try readAudioSamples(from: buffer, count: CMSampleBufferGetNumSamples(buffer))
        }
        samples.append(contentsOf: decoded)
    }
    try #require(!samples.isEmpty)
    func amplitude(_ frequency: Double) -> Double {
        let increment = 2 * Double.pi * frequency / 48_000
        var cosine = 0.0
        var sine = 0.0
        for (i, sample) in samples.enumerated() {
            let phase = increment * Double(i)
            cosine += Double(sample) * cos(phase)
            sine += Double(sample) * sin(phase)
        }
        return 2 * hypot(cosine, sine) / Double(samples.count)
    }
    return (amplitude(600), amplitude(1200))
}

func makeAudioSampleBuffer<T>(samples: [T], format: AVAudioFormat, timestamp: CMTime) throws -> CMSampleBuffer {
    let byteCount = samples.count * MemoryLayout<T>.stride
    var blockStorage: CMBlockBuffer?
    try #require(CMBlockBufferCreateWithMemoryBlock(
        allocator: kCFAllocatorDefault,
        memoryBlock: nil,
        blockLength: byteCount,
        blockAllocator: kCFAllocatorDefault,
        customBlockSource: nil,
        offsetToData: 0,
        dataLength: byteCount,
        flags: 0,
        blockBufferOut: &blockStorage
    ) == kCMBlockBufferNoErr)
    let block = try #require(blockStorage)
    try samples.withUnsafeBytes { raw in
        let base = try #require(raw.baseAddress)
        try #require(CMBlockBufferReplaceDataBytes(
            with: base,
            blockBuffer: block,
            offsetIntoDestination: 0,
            dataLength: byteCount
        ) == kCMBlockBufferNoErr)
    }
    let timing = CMSampleTimingInfo(
        duration: CMTime(value: 1, timescale: 48_000),
        presentationTimeStamp: timestamp,
        decodeTimeStamp: .invalid
    )
    return try CMSampleBuffer(
        dataBuffer: block,
        dataReady: true,
        formatDescription: format.formatDescription,
        numSamples: samples.count,
        sampleTimings: [timing],
        sampleSizes: [MemoryLayout<T>.stride],
        makeDataReadyHandler: { _ in noErr }
    )
}

func readAudioSamples<T>(from sampleBuffer: CMSampleBuffer, count: Int) throws -> [T] {
    let block = try #require(CMSampleBufferGetDataBuffer(sampleBuffer))
    let byteCount = count * MemoryLayout<T>.stride
    var data = Data(count: byteCount)
    try data.withUnsafeMutableBytes { dst in
        let base = try #require(dst.baseAddress)
        try #require(CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: byteCount, destination: base) == kCMBlockBufferNoErr)
    }
    return data.withUnsafeBytes { raw in
        Array(raw.bindMemory(to: T.self))
    }
}

// MARK: - Test Helpers

// AVCapture and the on-device real-time encoder use IOSurface-backed buffers.
var cameraPixelAttributes: CFDictionary {
    [kCVPixelBufferIOSurfacePropertiesKey: [:] as [CFString: Any]] as CFDictionary
}

extension UIView {
    func descendant<T: UIView>(_ type: T.Type, label: String? = nil) -> T? {
        if let match = descendant(type, where: { label == nil || $0.accessibilityLabel == label }) { return match }
        // UIKit only derives a configuration button's accessibilityLabel from its title when the
        // accessibility runtime is active, which varies between simulators. Fall back to the
        // visible title so lookups don't depend on that state.
        guard let label else { return nil }
        return descendant(type, where: { view in
            guard let button = view as? UIButton else { return false }
            return button.configuration?.title == label || button.currentTitle == label
        })
    }

    private func descendant<T: UIView>(_ type: T.Type, where matches: (UIView) -> Bool) -> T? {
        if let view = self as? T, matches(view) { return view }
        for child in subviews {
            if let match = child.descendant(type, where: matches) { return match }
        }
        return nil
    }
}

func makeSolidImage(size: CGSize, color: UIColor) -> UIImage {
    let format = UIGraphicsImageRendererFormat()
    format.scale = 1.0
    format.opaque = true
    return UIGraphicsImageRenderer(size: size, format: format).image { context in
        color.setFill()
        context.fill(CGRect(origin: .zero, size: size))
    }
}

/// Encodes each metadata-free synthetic movie once per process and hands out copies.
///
/// Actor methods are reentrant across `await`, so a cache that only stored finished URLs let every
/// concurrent caller start its own encode into the same file. Those writers deleted and reopened each
/// other's output and AVFoundation failed with -11823 "Cannot Save". Callers now share one in-flight
/// encode per orientation.
actor SyntheticMovieCache {
    static let shared = SyntheticMovieCache()

    private let directory: URL
    private var templates: [Bool: Task<URL, Error>] = [:]
    /// How many encodes each orientation started. Tests use it to check that callers shared one.
    private(set) var encodes: [Bool: Int] = [:]

    init(directory: URL = FileManager.default.temporaryDirectory) {
        self.directory = directory
    }

    func template(portrait: Bool) async throws -> URL {
        while true {
            if let task = templates[portrait] {
                let url: URL
                do {
                    url = try await task.value
                } catch {
                    // Let the next caller retry, unless another caller already replaced the task.
                    if templates[portrait] == task { templates[portrait] = nil }
                    throw error
                }
                if FileManager.default.fileExists(atPath: url.path) { return url }
                // The template was removed from disk. Encode it again.
                if templates[portrait] == task { templates[portrait] = nil }
                continue
            }
            let target = directory.appendingPathComponent(
                "flashpaper-synthetic-\(portrait ? "portrait" : "landscape")-\(ProcessInfo.processInfo.processIdentifier).mov"
            )
            encodes[portrait, default: 0] += 1
            templates[portrait] = Task {
                try? FileManager.default.removeItem(at: target)
                try await encodeSyntheticMovie(to: target, metadata: [], portrait: portrait)
                return target
            }
        }
    }
}

func writeSyntheticPortraitMovie(to url: URL, metadata: [AVMetadataItem], portrait: Bool = true) async throws {
    if metadata.isEmpty {
        let cached = try await SyntheticMovieCache.shared.template(portrait: portrait)
        try? FileManager.default.removeItem(at: url)
        try FileManager.default.copyItem(at: cached, to: url)
        return
    }
    try await encodeSyntheticMovie(to: url, metadata: metadata, portrait: portrait)
}

private func encodeSyntheticMovie(to url: URL, metadata: [AVMetadataItem], portrait: Bool) async throws {
    let width = 320
    let height = 180

    let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
    writer.metadata = metadata

    let videoSettings: [String: Any] = [
        AVVideoCodecKey: AVVideoCodecType.h264,
        AVVideoWidthKey: width,
        AVVideoHeightKey: height,
        AVVideoCompressionPropertiesKey: [
            AVVideoAllowFrameReorderingKey: false,
            AVVideoMaxKeyFrameIntervalKey: 1,
        ],
    ]
    let input = AVAssetWriterInput(mediaType: .video, outputSettings: videoSettings)
    input.expectsMediaDataInRealTime = false
    // Rotate 90° clockwise like an iPhone portrait video capture.
    if portrait { input.transform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: CGFloat(height), ty: 0) }

    let adaptor = AVAssetWriterInputPixelBufferAdaptor(
        assetWriterInput: input,
        sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32ARGB,
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height,
        ]
    )

    writer.add(input)
    guard writer.startWriting() else {
        throw writer.error ?? NSError(domain: "FlashpaperTests", code: 1, userInfo: [
            NSLocalizedDescriptionKey: "AVAssetWriter failed to start writing (status=\(writer.status.rawValue))",
        ])
    }
    writer.startSession(atSourceTime: .zero)

    for frameIndex in 0 ..< 2 {
        let readyDeadline = ContinuousClock.now + .seconds(45)
        while !input.isReadyForMoreMediaData {
            if writer.status != .writing {
                throw writer.error ?? NSError(domain: "FlashpaperTests", code: 2, userInfo: [
                    NSLocalizedDescriptionKey: "AVAssetWriter stopped writing (status=\(writer.status.rawValue))",
                ])
            }
            if ContinuousClock.now >= readyDeadline {
                writer.cancelWriting()
                throw NSError(domain: "FlashpaperTests", code: 3, userInfo: [
                    NSLocalizedDescriptionKey: "Timed out waiting for AVAssetWriterInput.isReadyForMoreMediaData",
                ])
            }
            try await Task.sleep(for: .milliseconds(5))
        }
        var pixelBuffer: CVPixelBuffer?
        CVPixelBufferCreate(
            kCFAllocatorDefault,
            width,
            height,
            kCVPixelFormatType_32ARGB,
            nil,
            &pixelBuffer
        )
        if let buffer = pixelBuffer {
            // A fresh pixel buffer can contain arbitrary bytes. Give overlay tests a known black frame.
            CVPixelBufferLockBaseAddress(buffer, [])
            if let base = CVPixelBufferGetBaseAddress(buffer) {
                memset(base, 0, CVPixelBufferGetBytesPerRow(buffer) * CVPixelBufferGetHeight(buffer))
            }
            CVPixelBufferUnlockBaseAddress(buffer, [])
            let presentationTime = CMTime(value: CMTimeValue(frameIndex), timescale: 30)
            if !adaptor.append(buffer, withPresentationTime: presentationTime) {
                throw writer.error ?? NSError(domain: "FlashpaperTests", code: 4, userInfo: [
                    NSLocalizedDescriptionKey: "AVAssetWriterInputPixelBufferAdaptor.append failed (status=\(writer.status.rawValue))",
                ])
            }
        }
    }

    input.markAsFinished()
    await writer.finishWriting()
    if let error = writer.error {
        throw error
    }
}

@Suite("Synthetic movie fixtures", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct SyntheticMovieFixtureTests {
    @Test func `concurrent callers share one in-flight encode per orientation`() async throws {
        let directory = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = SyntheticMovieCache(directory: directory)

        let templates = try await withThrowingTaskGroup(of: (Bool, URL).self) { group in
            for index in 0 ..< 16 {
                let portrait = index.isMultiple(of: 2)
                group.addTask { (portrait, try await cache.template(portrait: portrait)) }
            }
            var templates = [(Bool, URL)]()
            for try await template in group { templates.append(template) }
            return templates
        }
        #expect(templates.count == 16)
        #expect(await cache.encodes == [true: 1, false: 1])
        for portrait in [true, false] {
            let urls = Set(templates.filter { $0.0 == portrait }.map(\.1))
            #expect(urls.count == 1)
            let url = try #require(urls.first)
            let track = try #require(try await AVURLAsset(url: url).loadTracks(withMediaType: .video).first)
            #expect(try await track.load(.naturalSize) == CGSize(width: 320, height: 180))
            #expect(try await track.load(.preferredTransform).isIdentity != portrait)
        }

        // A template removed from disk is encoded again once, not handed out as a missing file.
        let portrait = try #require(templates.first { $0.0 }?.1)
        try FileManager.default.removeItem(at: portrait)
        async let first = cache.template(portrait: true)
        async let second = cache.template(portrait: true)
        let reencoded = try await [first, second]
        #expect(reencoded == [portrait, portrait])
        #expect(FileManager.default.fileExists(atPath: portrait.path))
        #expect(await cache.encodes == [true: 2, false: 1])
    }

    @Test func `concurrent copies of the shared template are all readable movies`() async throws {
        let directory = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let files = (0 ..< 12).map { directory.appendingPathComponent("movie-\($0).mov") }

        try await withThrowingTaskGroup(of: Void.self) { group in
            for (index, file) in files.enumerated() {
                group.addTask { try await writeSyntheticPortraitMovie(to: file, metadata: [], portrait: index.isMultiple(of: 3)) }
            }
            try await group.waitForAll()
        }
        for file in files {
            let duration = try await AVURLAsset(url: file).load(.duration)
            #expect(duration.seconds > 0)
        }
    }
}

// MARK: - Inbox Notification Stacking & Badge Reconciliation

@Suite("Inbox Notification Stacking & Badge Reconciliation", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct InboxNotificationReconcilerTests {
    private final class MockNotificationCenter {
        var addedRequests = [UNNotificationRequest]()
        var badgeHistory = [Int]()
        var delivered = [DeliveredNotificationSnapshot]()
        var removedIdentifierBatches = [[String]]()

        func makeBridge() -> NotificationCenterBridge {
            NotificationCenterBridge(
                add: { [self] request in
                    addedRequests.append(request)
                    delivered.removeAll { $0.identifier == request.identifier }
                    delivered.append(NotificationCenterBridge.snapshot(request))
                },
                setBadgeCount: { [self] count in
                    badgeHistory.append(count)
                },
                deliveredRequests: { [self] in
                    delivered
                },
                removeDelivered: { [self] ids in
                    guard !ids.isEmpty else { return }
                    removedIdentifierBatches.append(ids)
                    let removedSet = Set(ids)
                    delivered.removeAll { removedSet.contains($0.identifier) }
                }
            )
        }
    }

    private func makeIsolatedDefaults() -> (UserDefaults, String) {
        let suiteName = "com.joeblau.flashpaper.tests.notifications.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defaults.removePersistentDomain(forName: suiteName)
        return (defaults, suiteName)
    }

    @Test func `ten sequential taps stack per group and increment badge to ten`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let center = MockNotificationCenter()
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())

        for index in 1 ... 10 {
            let groupID = index <= 6 ? "group-weekend" : "group-family"
            let groupName = index <= 6 ? "Weekend Crew" : "Family"
            let tap = DeliveredTapNotification(
                tapID: "20261218-\(index).jpg",
                title: "Photo from Friend\(index)",
                groupID: groupID,
                groupName: groupName
            )
            await reconciler.postDeliveredTaps([tap], totalUnreadInboxCount: index)
        }

        #expect(center.addedRequests.count == 10)
        #expect(center.badgeHistory == Array(1 ... 10))
        #expect(center.addedRequests.last?.content.badge == 10)
        #expect(center.addedRequests.filter { $0.content.threadIdentifier == "group-weekend" }.count == 6)
        #expect(center.addedRequests.filter { $0.content.threadIdentifier == "group-family" }.count == 4)
        #expect(center.delivered.count == 10)
    }

    @Test func `batch delivery plays sound once on newest card while setting full badge`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let center = MockNotificationCenter()
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())

        let batch = (1 ... 5).map { idx in
            DeliveredTapNotification(
                tapID: "batch-\(idx).jpg",
                title: "Photo from Friend\(idx)",
                groupID: "group-batch",
                groupName: "Batch Crew"
            )
        }
        await reconciler.postDeliveredTaps(batch, totalUnreadInboxCount: 5)

        #expect(center.addedRequests.count == 5)
        for index in 0 ..< 4 {
            #expect(center.addedRequests[index].content.sound == nil)
            #expect(center.addedRequests[index].content.badge == 5)
        }
        #expect(center.addedRequests[4].content.sound == .default)
        #expect(center.addedRequests[4].content.badge == 5)
        #expect(center.badgeHistory.last == 5)
    }

    @Test func `consuming taps removes delivered notification cards and decrements badge to zero`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let center = MockNotificationCenter()
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())

        let urls = (1 ... 10).map { URL(fileURLWithPath: "/tmp/inbox/tap-\($0).jpg") }
        let delivered = urls.enumerated().map { idx, url in
            DeliveredTapNotification(
                tapID: url.lastPathComponent,
                title: "Photo from Friend\(idx + 1)",
                groupID: "group-1",
                groupName: "Crew"
            )
        }
        await reconciler.postDeliveredTaps(delivered, totalUnreadInboxCount: 10)
        #expect(center.delivered.count == 10)

        // Consume 3 taps -> 7 remain in Notification Center and badge drops to 7.
        let remainingSeven = Array(urls.dropFirst(3))
        await reconciler.reconcile(unreadURLs: remainingSeven)
        #expect(center.badgeHistory.last == 7)
        #expect(center.delivered.count == 7)
        let removedThree = Set(center.removedIdentifierBatches.last ?? [])
        #expect(removedThree == Set([
            InboxNotificationReconciler.tapNotificationIdentifier(for: "tap-1.jpg"),
            InboxNotificationReconciler.tapNotificationIdentifier(for: "tap-2.jpg"),
            InboxNotificationReconciler.tapNotificationIdentifier(for: "tap-3.jpg"),
        ]))

        // Consume all remaining taps -> Notification Center clears and badge drops to 0.
        await reconciler.reconcile(unreadURLs: [])
        #expect(center.badgeHistory.last == 0)
        #expect(center.delivered.isEmpty)
    }

    @Test func `opening the app clears peer notices but preserves real unread taps and invitations`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())
        let file = URL(fileURLWithPath: "/tmp/inbox/unread.jpg")
        await reconciler.postDeliveredTaps(
            [.init(tapID: file.lastPathComponent, title: "Photo", groupID: nil, groupName: nil)],
            totalUnreadInboxCount: 1
        )
        let group = UNMutableNotificationContent()
        group.threadIdentifier = "phone-groups"
        group.userInfo = ["type": "peer_sync_v1"]
        for id in ["invite", "flashpaper-inbox-old"] {
            center.delivered.append(NotificationCenterBridge.snapshot(.init(identifier: id, content: group, trigger: nil)))
        }
        reconciler.recordEphemeralPeerTap("tap")
        reconciler.recordPendingPeerMedia("media")
        for id in ["tap", "media"] {
            await reconciler.postPeerNotification(
                id: id, title: "Weekend", body: "New Flash", threadIdentifier: "weekend",
                isMedia: id == "media", replacingRemoteRoute: nil, replacingRemoteBox: nil,
                unreadInboxCount: 1, silent: true
            )
        }
        await reconciler.reconcile(unreadURLs: [file])
        #expect(center.badgeHistory.last == 2)
        #expect(center.delivered.count == 5)

        // On cold start, the in-memory tap set is gone but iOS still has its card.
        let restarted = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())
        restarted.acknowledgePeerAlerts()
        #expect(restarted.pendingMediaCount == 1)
        #expect(restarted.pendingPeerMediaIDs() == ["media"])
        await restarted.reconcile(unreadURLs: [file])
        #expect(center.badgeHistory.last == 1)
        #expect(center.delivered.map(\.identifier) == ["flashpaper-tap-unread.jpg", "invite", "flashpaper-inbox-old"])
        await restarted.reconcile(unreadURLs: [])
        #expect(center.badgeHistory.last == 0)
        #expect(center.delivered.map(\.identifier) == ["invite"])
        #expect(restarted.markPendingPeerMediaResolved("media"))
        #expect(restarted.pendingMediaCount == 0)
        restarted.recordPendingPeerMedia("foreground", foreground: true)
        #expect(restarted.pendingMediaCount == 1)
        #expect(restarted.totalBadgeCount(unreadInboxCount: 0) == 0)
        restarted.recordPendingPeerMedia("next")
        #expect(restarted.pendingMediaCount == 2)
        #expect(restarted.totalBadgeCount(unreadInboxCount: 0) == 0)
    }

    @Test func `clearing pending media preserves new alerts and playable media across relaunch`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())
        inbox.recordPendingPeerMedia("late")
        inbox.recordPendingPeerMedia("arriving")
        let confirmed = inbox.pendingPeerMediaIDs()
        // While the confirmation is open, one video finishes and another alert appears.
        #expect(inbox.markPendingPeerMediaResolved("arriving"))
        inbox.recordPendingPeerMedia("new")
        inbox.recordEphemeralPeerTap("tap")
        for id in ["late", "new", "tap"] {
            await inbox.postPeerNotification(
                id: id, title: "Group", body: "Flash", threadIdentifier: nil,
                isMedia: id != "tap", replacingRemoteRoute: nil, replacingRemoteBox: nil,
                unreadInboxCount: 1, silent: false
            )
        }
        #expect(center.delivered.count == 3)
        let unread = [URL(filePath: "/tmp/inbox/arriving.mov")]
        await inbox.clearPendingPeerMedia(confirmed, unreadURLs: unread)
        #expect(inbox.pendingMediaCount == 1)
        #expect(inbox.pendingPeerMediaIDs() == ["new"])
        #expect(center.delivered.map(\.identifier) == ["flashpaper-peer-media-new", "tap"])
        #expect(center.badgeHistory.last == 2)
        let restarted = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())
        #expect(restarted.pendingPeerMediaIDs() == ["new"])
        await restarted.clearPendingPeerMedia(["new"], unreadURLs: unread)
        #expect(center.badgeHistory.last == 1)
        #expect(InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge()).pendingMediaCount == 0)
    }

    @Test func `reset removes a stale app badge and media cards even when the last alert already expired`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        var time: TimeInterval = 100
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge(), now: { time })
        inbox.recordPendingPeerMedia("old")
        await inbox.postPeerNotification(
            id: "old", title: "Group", body: "Flash", threadIdentifier: nil,
            isMedia: true, replacingRemoteRoute: nil, replacingRemoteBox: nil,
            unreadInboxCount: 0, silent: false
        )
        #expect(center.badgeHistory.last == 0)
        #expect(inbox.isDownloadingMedia)
        time += InboxNotificationReconciler.pendingTTL + 1
        #expect(inbox.pendingPeerMediaIDs().isEmpty)
        #expect(!inbox.isDownloadingMedia && center.delivered.isEmpty)
        await inbox.clearPendingPeerMedia([], unreadURLs: [])
        #expect(center.badgeHistory.last == 0)
        #expect(center.delivered.isEmpty)
    }

    @Test func `a stalled download expires without a refresh and its late file still counts`() async throws {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge(), inactivityLimit: 0.08)
        inbox.recordPendingPeerMedia("stalled")
        await inbox.postPeerNotification(
            id: "stalled", title: "Group", body: "Flash", threadIdentifier: nil,
            isMedia: true, replacingRemoteRoute: nil, replacingRemoteBox: nil,
            unreadInboxCount: 0, silent: false
        )
        #expect(inbox.isDownloadingMedia && center.delivered.count == 1)
        let deadline = ContinuousClock.now + .seconds(3)
        while inbox.isDownloadingMedia && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(!inbox.isDownloadingMedia && inbox.pendingMediaCount == 0)
        #expect(center.delivered.isEmpty && center.badgeHistory.last == 0)
        #expect(!inbox.markPendingPeerMediaResolved("stalled"))
        await inbox.reconcile(unreadURLs: [URL(filePath: "/tmp/inbox/late.mov")])
        #expect(center.badgeHistory.last == 1)
    }

    @Test func `video progress extends only the active transfer and failed alerts stay dismissed`() {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        var time: TimeInterval = 100
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge(), now: { time })
        inbox.recordPendingPeerMedia("failed")
        inbox.recordPendingPeerMedia("video")
        time += 10
        inbox.recordPeerMediaProgress("video")
        time += 6
        #expect(inbox.pendingPeerMediaIDs() == ["video"])
        #expect(inbox.isDownloadingMedia)
        inbox.dismissPeerMediaAlerts(["video"])
        #expect(!inbox.isDownloadingMedia)
        #expect(InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge()).pendingMediaCount == 0)
        inbox.recordPeerMediaProgress("no-push")
        #expect(inbox.isDownloadingMedia)
        #expect(!inbox.markPendingPeerMediaResolved("no-push"))
        #expect(!inbox.isDownloadingMedia)
    }

    @Test func `a notification finishing after Clear cannot put the badge back`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        var bridge = center.makeBridge()
        let add = bridge.add
        var onAdd: (@MainActor () async -> Void)?
        bridge.add = { request in
            await onAdd?()
            try await add(request)
            // Simulate an older notification already in the system queue.
            center.badgeHistory.append(1)
        }
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: bridge)
        inbox.recordPendingPeerMedia("late")
        onAdd = { [weak inbox] in
            await inbox?.clearPendingPeerMedia(["late"], unreadURLs: [])
        }
        await inbox.postPeerNotification(
            id: "late", title: "Group", body: "Flash", threadIdentifier: nil,
            isMedia: true, replacingRemoteRoute: nil, replacingRemoteBox: nil,
            unreadInboxCount: 0, silent: false
        )
        #expect(center.badgeHistory == [0, 1, 0])
        #expect(center.delivered.isEmpty)
    }

    @Test func `a tap notification finishing after a newer snapshot cannot remain delivered`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        var bridge = center.makeBridge()
        let add = bridge.add
        var onAdd: (@MainActor () async -> Void)?
        bridge.add = { request in
            await onAdd?()
            try await add(request)
            center.badgeHistory.append(request.content.badge?.intValue ?? 0)
        }
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: bridge)
        onAdd = { [weak inbox] in await inbox?.reconcile(unreadURLs: []) }
        await inbox.postDeliveredTaps(
            [.init(tapID: "late.mov", title: "New Video", groupID: "group", groupName: "Group")],
            totalUnreadInboxCount: 1
        )
        #expect(center.badgeHistory == [0, 1, 0])
        #expect(center.delivered.isEmpty)
    }

    @Test func `pending timers survive a backward wall-clock change without living forever`() {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        var time: TimeInterval = 10_000
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: MockNotificationCenter().makeBridge(), now: { time })
        inbox.recordPendingPeerMedia("media")
        time = 100
        #expect(inbox.pendingPeerMediaIDs() == ["media"])
        time += InboxNotificationReconciler.pendingTTL - 1
        #expect(inbox.pendingPeerMediaIDs() == ["media"])
        time += 1
        #expect(inbox.pendingPeerMediaIDs().isEmpty)
    }

    @Test @MainActor func `settings clears seven pending alerts and offers a badge reset when empty`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())
        let menu = MenuViewController()
        menu.inboxNotifications = inbox
        menu.loadViewIfNeeded()
        let path = MenuViewController.clearPendingMediaPath
        let empty = menu.tableView(menu.tableView, cellForRowAt: path)
        #expect(empty.textLabel?.text == "Reset App Badge")
        #expect(empty.isUserInteractionEnabled)
        #expect(menu.clearPendingMediaAlert().actions.map(\.style) == [.cancel, .default])
        for i in 1...7 { inbox.recordPendingPeerMedia("pending-\(i)", foreground: true) }
        let pending = menu.tableView(menu.tableView, cellForRowAt: path)
        #expect(pending.textLabel?.text == "Clear Pending Media")
        #expect(pending.detailTextLabel?.text == "Dismiss download alerts on this iPhone")
        #expect(pending.isUserInteractionEnabled)
        #expect(pending.imageView?.image != nil)
        let alert = menu.clearPendingMediaAlert()
        #expect(alert.message?.contains("7 pending") == false)
        #expect(alert.message?.contains("app badge") == true)
        #expect(alert.actions.map(\.style) == [.cancel, .destructive])
        #expect(inbox.pendingMediaCount == 7)
        await inbox.clearPendingPeerMedia(inbox.pendingPeerMediaIDs(), unreadURLs: [])
        #expect(center.badgeHistory.last == 0)
        #expect(menu.tableView(menu.tableView, cellForRowAt: path).textLabel?.text == "Reset App Badge")
    }

    @Test(arguments: [true, false])
    func `failed peer upgrade keeps the original APNs alert`(isMedia: Bool) async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        let original = DeliveredNotificationSnapshot(
            identifier: "remote", route: "route", box: "box", isPushTrigger: true, peerTapID: nil
        )
        center.delivered = [original]
        var bridge = center.makeBridge()
        bridge.add = { request in
            center.addedRequests.append(request)
            #expect(center.delivered == [original])
            throw CocoaError(.fileWriteUnknown)
        }
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: bridge)
        if isMedia {
            inbox.recordPendingPeerMedia("event")
        } else {
            inbox.recordEphemeralPeerTap("event")
        }
        await inbox.postPeerNotification(
            id: "event", title: "Group", body: "Flash", threadIdentifier: nil,
            isMedia: isMedia, replacingRemoteRoute: "route", replacingRemoteBox: "box",
            unreadInboxCount: 2, silent: true
        )
        #expect(center.addedRequests.count == 1)
        #expect(center.badgeHistory.last == (isMedia ? 2 : 3))
        await inbox.reconcile(unreadURLs: [])
        #expect(center.delivered == [original])
        #expect(center.removedIdentifierBatches.isEmpty)
    }

    @Test func `peer upgrade removes only matching remote cards and preserves a reused identifier`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        center.delivered = [
            .init(identifier: "remote", route: "route", box: "box", isPushTrigger: true, peerTapID: nil),
            .init(identifier: "event", route: "route", box: "box", isPushTrigger: true, peerTapID: nil),
            .init(identifier: "other", route: "route", box: "other", isPushTrigger: true, peerTapID: nil),
            .init(identifier: "local", route: "route", box: "box", isPushTrigger: false, peerTapID: nil),
        ]
        var bridge = center.makeBridge()
        // Notification Center can return a snapshot taken before the upgrade became visible.
        let prior = center.delivered
        bridge.deliveredRequests = { prior }
        let inbox = InboxNotificationReconciler(defaults: defaults, bridge: bridge)
        inbox.recordEphemeralPeerTap("event")
        await inbox.postPeerNotification(
            id: "event", title: "Group", body: "Flash", threadIdentifier: nil,
            isMedia: false, replacingRemoteRoute: "route", replacingRemoteBox: "box",
            unreadInboxCount: 0, silent: true
        )
        #expect(center.removedIdentifierBatches == [["remote"]])
        #expect(center.delivered.map(\.identifier) == ["other", "local", "event"])
        #expect(center.delivered.last?.peerTapID == "event")
    }

    @Test func `pending peer media upgrades generic APNs alert silently and deduplicates on commit`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }

        let center = MockNotificationCenter()
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge())

        // Simulate a generic APNs system alert ("New Flash") delivered for an incoming peer_sync_v1 media push.
        center.delivered.append(
            DeliveredNotificationSnapshot(
                identifier: "apns-remote-uuid-1",
                route: "route-abc",
                box: "box-xyz",
                isPushTrigger: true,
                peerTapID: nil
            )
        )

        // Foreground inbox reads can finish before the deferred remote payload is decoded.
        await reconciler.reconcile(unreadURLs: [])
        #expect(center.delivered.map(\.identifier) == ["apns-remote-uuid-1"])
        #expect(center.removedIdentifierBatches.isEmpty)

        let mediaID = "media-uuid-42"
        reconciler.recordPendingPeerMedia(mediaID)
        await reconciler.postPeerNotification(
            id: mediaID,
            title: "Cross-Platform Crew",
            body: "Alice sent a photo.",
            threadIdentifier: "group-cross-1",
            isMedia: true,
            replacingRemoteRoute: "route-abc",
            replacingRemoteBox: "box-xyz",
            unreadInboxCount: 2,
            silent: true
        )

        // Generic APNs placeholder removed; silent decrypted card carries threadIdentifier and counts only the two local files.
        #expect(center.removedIdentifierBatches.first == ["apns-remote-uuid-1"])
        let upgraded = center.addedRequests.last
        #expect(upgraded?.identifier == InboxNotificationReconciler.peerMediaNotificationIdentifier(for: mediaID))
        #expect(upgraded?.content.title == "Cross-Platform Crew")
        #expect(upgraded?.content.body == "Alice sent a photo.")
        #expect(upgraded?.content.threadIdentifier == "group-cross-1")
        #expect(upgraded?.content.sound == nil)
        #expect(upgraded?.content.interruptionLevel == .passive)
        #expect(upgraded?.content.badge == 2)
        #expect(center.badgeHistory.last == 2)

        // Once PhoneMedia commits the file to inbox/ (now 3 local files), replace the pending card
        // with its delivered-media card without dropping the alert.
        let localThree = (1 ... 3).map { URL(fileURLWithPath: "/tmp/inbox/file-\($0).jpg") }
        await reconciler.resolvePendingPeerMedia(
            mediaID,
            deliveredTap: DeliveredTapNotification(
                tapID: localThree[2].lastPathComponent,
                title: "Photo from Alice",
                groupID: "group-cross-1",
                groupName: "Cross-Platform Crew"
            ),
            unreadURLs: localThree,
            postDeliveryAlert: true
        )
        #expect(center.badgeHistory.last == 3)
        #expect(center.delivered.contains { $0.identifier == InboxNotificationReconciler.peerMediaNotificationIdentifier(for: mediaID) } == false)
        #expect(center.delivered.contains { $0.identifier == InboxNotificationReconciler.tapNotificationIdentifier(for: localThree[2].lastPathComponent) })

        // Ephemeral tap-only notifications clear on foreground without disturbing unread inbox file counts.
        reconciler.recordEphemeralPeerTap("tap-ephemeral-1")
        #expect(reconciler.totalBadgeCount(unreadInboxCount: 3) == 4)
        reconciler.acknowledgePeerAlerts()
        #expect(reconciler.totalBadgeCount(unreadInboxCount: 3) == 3)
    }

    @Test func `pending peer media is bounded and acknowledgements reconcile to surviving IDs`() async {
        let (defaults, suite) = makeIsolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let center = MockNotificationCenter()
        var time: TimeInterval = 1_000
        let reconciler = InboxNotificationReconciler(defaults: defaults, bridge: center.makeBridge(), now: { time })
        for index in 0..<(InboxNotificationReconciler.maxPendingPeerMedia + 5) {
            time += 0.01
            reconciler.recordPendingPeerMedia("media-\(index)")
        }
        #expect(reconciler.pendingPeerMediaIDs().count == InboxNotificationReconciler.maxPendingPeerMedia)
        #expect(!reconciler.pendingPeerMediaIDs().contains("media-0"))
        let newest = "media-\(InboxNotificationReconciler.maxPendingPeerMedia + 4)"
        #expect(reconciler.pendingPeerMediaIDs().contains(newest))
        reconciler.acknowledgePeerAlerts()
        #expect(reconciler.totalBadgeCount(unreadInboxCount: 0) == 0)
        #expect(reconciler.markPendingPeerMediaResolved(newest))
        #expect(!reconciler.pendingPeerMediaIDs().contains(newest))
        await reconciler.reconcile(unreadURLs: [])
        #expect(center.badgeHistory.last == 0)
    }
}

// MARK: - Notification delegate callbacks

@Suite("Notification delegate completions", .serialized, .simulatorExclusive, .timeLimit(.minutes(1)))
struct NotificationDelegateTests {
    @Test("CloudKit account changes posted on a background queue reach the main actor")
    func backgroundAccountChange() async {
        let app = AppDelegate()
        let center = NotificationCenter()
        defer { withExtendedLifetime(app) {} }

        let onMain = await withCheckedContinuation { continuation in
            app.observeAccountChanges(in: center) {
                continuation.resume(returning: Thread.isMainThread)
            }
            DispatchQueue.global().async {
                center.post(name: .CKAccountChanged, object: nil)
            }
        }
        #expect(onMain)
    }

    // These system types have no public initializer. Use their coding initializers
    // so the test exercises the same Objective-C delegate callbacks as UIKit.
    private nonisolated static func fixture<T: NSObject & NSSecureCoding>(
        _ type: T.Type, fields: [String: NSObject]
    ) throws -> T {
        let archive = NSKeyedArchiver(requiringSecureCoding: true)
        for (key, value) in fields { archive.encode(value, forKey: key) }
        archive.finishEncoding()
        let decoder = try NSKeyedUnarchiver(forReadingFrom: archive.encodedData)
        defer { decoder.finishDecoding() }
        return try #require(T(coder: decoder))
    }

    nonisolated enum Scenario: CaseIterable { case unknown, inbox, peerMedia, peerSync, offlineWarning }

    @Test(arguments: Scenario.allCases)
    func notificationCompletionsRunOnMain(_ scenario: Scenario) async throws {
        let app = AppDelegate()
        try await Task.detached {
            let delegate: any UNUserNotificationCenterDelegate = app
            let content = UNMutableNotificationContent()
            var trigger: UNNotificationTrigger?
            switch scenario {
            case .unknown: break
            case .inbox: content.userInfo = ["tapID": "test.jpg"]
            case .peerMedia: content.userInfo = ["isPeerMedia": true]
            case .peerSync: content.userInfo = ["type": "peer_sync_v1", "route": "test", "box": "test"]
            case .offlineWarning: trigger = UNTimeIntervalNotificationTrigger(timeInterval: 60, repeats: false)
            }
            let request = UNNotificationRequest(identifier: "test", content: content, trigger: trigger)
            let notification = try Self.fixture(UNNotification.self, fields: ["request": request, "date": NSDate()])
            let response = try Self.fixture(UNNotificationResponse.self, fields: [
                "notification": notification, "actionIdentifier": UNNotificationDefaultActionIdentifier as NSString,
            ])
            try #require(response.notification.request.identifier == request.identifier)
            let tapOnMain: Bool = await withCheckedContinuation { continuation in
                #expect(!Thread.isMainThread)
                delegate.userNotificationCenter?(.current(), didReceive: response, withCompletionHandler: {
                    continuation.resume(returning: Thread.isMainThread)
                })
            }
            #expect(tapOnMain)

            let (foregroundOnMain, options): (Bool, UNNotificationPresentationOptions) = await withCheckedContinuation { continuation in
                delegate.userNotificationCenter?(.current(), willPresent: notification, withCompletionHandler: { options in
                    continuation.resume(returning: (Thread.isMainThread, options))
                })
            }
            #expect(foregroundOnMain)
            #expect(options == (scenario == .offlineWarning ? [.banner, .list, .sound] : []))
        }.value
    }

    @Test func foregroundNotificationWorkIsBounded() async {
        let start = ContinuousClock.now
        await NotificationCallbackBudget.run(seconds: 0.05) {
            try? await Task.sleep(for: .seconds(5))
        }
        #expect(start.duration(to: .now) < .seconds(1))
    }

    // Real callback work awaits unstructured tasks that never observe cancellation.
    @Test func foregroundNotificationBudgetDoesNotWaitForWorkThatIgnoresCancellation() async {
        let start = ContinuousClock.now
        await NotificationCallbackBudget.run(seconds: 0.05) {
            await withCheckedContinuation { continuation in
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { continuation.resume() }
            }
        }
        #expect(start.duration(to: .now) < .seconds(1))
    }
}
