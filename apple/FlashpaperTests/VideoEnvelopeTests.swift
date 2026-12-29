// VideoEnvelopeTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CryptoKit
import Darwin
import Foundation
import Synchronization
import Testing
import UIKit
import UserNotifications
@testable import Flashpaper

@Suite("Group video envelopes", .simulatorExclusive, .timeLimit(.minutes(2)))
struct VideoEnvelopeTests {
    private let group = CKRecord(recordType: .group, recordID: CKRecord.ID(
        recordName: "group", zoneID: CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
    ))
    private let sender = Curve25519.Signing.PrivateKey()
    private let alice = Curve25519.KeyAgreement.PrivateKey()
    private let bob = Curve25519.KeyAgreement.PrivateKey()
    private let movie = Data(repeating: 0xa5, count: 256 * 1024)

    private func seal() throws -> CKRecord {
        try VideoEnvelope.seal(movie, in: group, recipients: ["alice": alice.publicKey, "bob": bob.publicKey],
                               signedBy: sender, notification: "New video")
    }

    private func asset(_ record: CKRecord) throws -> URL {
        try #require((record[MessageKey.ciphertext] as? CKAsset)?.fileURL)
    }

    private func header(_ record: CKRecord) -> CKRecord {
        let copy = CKRecord(recordType: record.recordType, recordID: record.recordID)
        copy.setParent(group)
        for key in VideoEnvelope.routingKeys { copy[key] = record[key] }
        return copy
    }

    @Test("A maximum-size movie has bounded peak memory and exact receipt identifiers")
    func maximumMovieMemoryAndReceiptFormat() async throws {
        let maximum = Data(count: VideoEnvelope.maximumMovieBytes)
        let record = try VideoEnvelope.seal(maximum, in: group, recipients: ["alice": alice.publicKey],
                                            signedBy: sender, notification: "Large")
        let encrypted = try asset(record)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: encrypted)
            try? FileManager.default.removeItem(at: output)
        }
        let envelope = try VideoEnvelope(record, expectedSigner: sender.publicKey)
        // Peak phys_footprint around receive only (#85 G1_099). The ciphertext is file-mapped, but CryptoKit's
        // one-shot ChaChaPoly (the wire format is a single sealed box; there is no streaming API) copies the box
        // and returns the whole plaintext, so iOS holds two 64 MiB buffers while decrypting. This is the accepted
        // asymmetry with Android's streaming open; the bound fails on any further full-size copy.
        var opened: (CKRecord, URL?)?
        let peakGrowth = try await PeakFootprintSampler.measure {
            opened = try envelope.receive(for: "alice", using: alice, processed: [], destination: output)
        }
        let (receipt, written) = try #require(opened)
        #expect(peakGrowth < 2 * UInt64(VideoEnvelope.maximumMovieBytes) + 24 * 1024 * 1024,
                "Peak footprint growth was \(peakGrowth) bytes")
        #expect(written == output)
        #expect(try output.resourceValues(forKeys: [.fileSizeKey]).fileSize == maximum.count)
        #expect(VideoEnvelope.isValidReceiptName(receipt.recordID.recordName))
        #expect(VideoEnvelope.isValidReceiptName(receipt.recordID.recordName.lowercased()))
        #expect(!VideoEnvelope.isValidReceiptName("receipt-not-a-uuid"))
        #expect(!VideoEnvelope.isValidReceiptName(receipt.recordID.recordName + "0"))
    }

    @Test("Ciphertext above 64 MiB plus the AEAD overhead is rejected before it is read")
    func oversizedCiphertextIsRejected() throws {
        let record = try seal()
        let ciphertext = try asset(record)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: ciphertext)
            try? FileManager.default.removeItem(at: output)
        }
        let envelope = try VideoEnvelope(record, expectedSigner: sender.publicKey)
        let handle = try FileHandle(forWritingTo: ciphertext)
        try handle.truncate(atOffset: UInt64(VideoEnvelope.maximumMovieBytes + 29))
        try handle.close()
        #expect(throws: PublicKeyCryptography.DecryptionErrors.invalidCiphertext) {
            _ = try envelope.receive(for: "alice", using: alice, processed: [], destination: output)
        }
        #expect(!FileManager.default.fileExists(atPath: output.path))
    }

    @Test("One video asset opens for each intended recipient, with no access for an unrelated key")
    func oneUpload() throws {
        let record = try seal()
        let ciphertext = try asset(record)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: ciphertext)
            try? FileManager.default.removeItem(at: output)
        }
        #expect(record.recordType == .videoEnvelope)
        #expect(record.parent?.recordID == group.recordID)
        #expect(record.allKeys().filter { record[$0] is CKAsset } == ["ciphertext"])
        #expect(!VideoEnvelope.routingKeys.contains("ciphertext"))
        #expect(try Data(contentsOf: ciphertext).count == movie.count + 28)
        let envelope = try VideoEnvelope(record, expectedSigner: sender.publicKey)
        let wrongSigner = Curve25519.Signing.PrivateKey().publicKey
        #expect(throws: PublicKeyCryptography.DecryptionErrors.authenticationError) {
            try VideoEnvelope(record, expectedSigner: wrongSigner)
        }
        #expect(envelope.notification == "New video")
        #expect(throws: (any Error).self) {
            try envelope.receive(for: "alice", using: bob, processed: [], destination: output)
        }
        #expect(throws: (any Error).self) {
            try envelope.receive(for: "other", using: alice, processed: [], destination: output)
        }
        #expect(!FileManager.default.fileExists(atPath: output.path))
        for (name, key) in [("alice", alice), ("bob", bob)] {
            let (receipt, writtenURL) = try envelope.receive(for: name, using: key, processed: [], destination: output)
            #expect(writtenURL == output)
            #expect(try Data(contentsOf: output) == movie)
            #expect(receipt.recordType == .videoReceipt)
            #expect(receipt.parent?.recordID == record.recordID)
            let ref = try #require(receipt[MessageKey.videoReference] as? CKRecord.Reference)
            #expect(ref.recordID == record.recordID)
            #expect(ref.action == .deleteSelf)
            try FileManager.default.removeItem(at: output)
        }
    }

    @Test("A late reader can still download after other readers finish, retry, or receive duplicate pushes")
    func offlineReader() throws {
        let record = try seal()
        let ciphertext = try asset(record)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: ciphertext)
            try? FileManager.default.removeItem(at: output)
        }
        let stub = header(record)
        let envelope = try VideoEnvelope(record, expectedSigner: sender.publicKey)
        let (aliceReceipt, _) = try envelope.receive(for: "alice", using: alice, processed: [], destination: output)
        let processed: Set<String> = [envelope.processedID(for: "alice")]
        let retry = VideoEnvelope.plan(headers: [stub], recipient: "alice", processed: processed)
        #expect(retry.downloads.isEmpty)
        #expect(retry.completed.isEmpty)
        let retryRecord = try #require(retry.receiptRetries.first)
        #expect(retryRecord[MessageKey.ciphertext] == nil)
        let (repeated, _) = try VideoEnvelope(retryRecord, expectedSigner: sender.publicKey).receive(for: "alice", using: alice, processed: processed)
        #expect(repeated.recordID == aliceReceipt.recordID)
        let fake = CKRecord(recordType: .videoReceipt, recordID: CKRecord.ID(
            recordName: "receipt-" + UUID().uuidString, zoneID: record.recordID.zoneID
        ))
        fake.setParent(record)
        fake[MessageKey.videoReference] = aliceReceipt[MessageKey.videoReference]
        let partial = [stub, aliceReceipt, repeated, fake]
        for name in ["alice", "bob", "other"] {
            let plan = VideoEnvelope.plan(headers: partial, recipient: name, processed: processed)
            #expect(plan.downloads == (name == "bob" ? [record.recordID] : []))
            #expect(plan.receiptRetries.isEmpty)
            #expect(plan.completed.isEmpty)
        }
        let (bobReceipt, _) = try envelope.receive(for: "bob", using: bob, processed: [], destination: output)
        #expect(aliceReceipt.recordID != bobReceipt.recordID)
        let done = VideoEnvelope.plan(headers: [bobReceipt] + partial, recipient: "alice", processed: [])
        #expect(done.completed == [record.recordID])
        #expect(done.downloads.isEmpty)
        #expect(done.receiptRetries.isEmpty)
        bobReceipt.setParent(group)
        #expect(VideoEnvelope.plan(headers: partial + [bobReceipt], recipient: "bob", processed: []).completed.isEmpty)
    }

    @Test("A damaged video, failed write or altered recipient manifest cannot produce a delivery")
    func failedDelivery() throws {
        let record = try seal()
        let other = try seal()
        let firstURL = try asset(record)
        let otherURL = try asset(other)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: firstURL)
            try? FileManager.default.removeItem(at: otherURL)
            try? FileManager.default.removeItem(at: output)
        }
        #expect(try Data(contentsOf: firstURL) != Data(contentsOf: otherURL))
        let envelope = try VideoEnvelope(record)
        #expect(throws: (any Error).self) {
            try envelope.receive(for: "alice", using: alice, processed: [],
                                 destination: output.appendingPathComponent("missing/movie.mov"))
        }
        record[MessageKey.ciphertext] = CKAsset(fileURL: otherURL)
        #expect(throws: PublicKeyCryptography.DecryptionErrors.authenticationError) {
            try envelope.receive(for: "alice", using: alice, processed: [], destination: output)
        }
        #expect(!FileManager.default.fileExists(atPath: output.path))
        #expect(VideoEnvelope.plan(headers: [record], recipient: "alice", processed: []).downloads == [record.recordID])
        record[MessageKey.manifestSignature] = other[MessageKey.manifestSignature]
        #expect(throws: (any Error).self) { try VideoEnvelope(record) }
        record[MessageKey.videoManifest] = other[MessageKey.videoManifest]
        #expect(throws: (any Error).self) { try VideoEnvelope(record) }
        let invalid = VideoEnvelope.plan(headers: [record], recipient: "alice", processed: [])
        #expect(invalid.downloads.isEmpty)
        #expect(invalid.completed.isEmpty)
    }

    @Test("Only complete key sets can send and compatibility is negotiated for movies only")
    func compatibility() {
        func publicKey(_ name: String, _ key: Curve25519.KeyAgreement.PrivateKey) -> CKRecord {
            let record = CKRecord(recordType: .publicKey)
            record[CryptoKey.creator] = CKRecord.Reference(recordID: CKRecord.ID(recordName: name), action: .none)
            record[CryptoKey.encryption] = key.publicKey.rawRepresentation
            record[CryptoKey.videoEnvelopeVersion] = NSNumber(value: VideoEnvelope.version)
            return record
        }
        let a = publicKey("alice", alice)
        let b = publicKey("bob", bob)
        func recipients(_ records: [CKRecord], _ scope: CKDatabase.Scope = .private,
                        receiptsWritable: Bool = true) -> MessageRecipients {
            MessageRecipients(group: group, groupName: "Test", scope: scope, expectedCount: 2,
                              publicKeys: records, zoneReceiptsWritable: receiptsWritable)
        }
        let capture = MediaCapture.movie(.randomURL)
        #expect(recipients([a]).encryptionKeys == nil)
        #expect(recipients([a, a]).encryptionKeys == nil)
        #expect(recipients([a, b]).encryptionKeys?.count == 2)
        #expect(recipients([a, b]).usesVideoEnvelope(for: capture))
        #expect(recipients([a, b], .shared).usesVideoEnvelope(for: capture))
        #expect(!recipients([a, b], .public).usesVideoEnvelope(for: capture))
        #expect(!recipients([a, b], receiptsWritable: false).usesVideoEnvelope(for: capture))
        #expect(!recipients([a, b]).usesVideoEnvelope(for: .photo(.randomURL)))
        b[CryptoKey.videoEnvelopeVersion] = nil
        #expect(!recipients([a, b]).usesVideoEnvelope(for: capture))
        b[CryptoKey.encryption] = Data([42])
        #expect(recipients([a, b]).encryptionKeys == nil)
    }

    @Test("Graceful key rotation keeps in-flight envelopes readable across previous signing and encryption keys")
    func gracefulKeyRotationCompatibility() throws {
        let senderOld = Curve25519.Signing.PrivateKey()
        let senderNew = Curve25519.Signing.PrivateKey()
        let recipientOld = Curve25519.KeyAgreement.PrivateKey()
        let recipientNew = Curve25519.KeyAgreement.PrivateKey()
        let movie = Data("graceful-rotation-movie".utf8)

        // Envelope sealed with legacy v1 (unbound AAD) to recipientOld, signed by senderOld
        let v1Record = try VideoEnvelope.seal(movie, in: group, recipients: ["alice": recipientOld.publicKey],
                                              signedBy: senderOld, notification: "", bindContext: false)
        // Envelope sealed with v2 (AAD-bound) to recipientOld, signed by senderOld
        let v2Record = try VideoEnvelope.seal(movie, in: group, recipients: ["alice": recipientOld.publicKey],
                                              signedBy: senderOld, notification: "", bindContext: true)
        defer { CKContainer.flashpaper.cleanUpAssetFiles(for: [v1Record, v2Record]) }

        let out1 = URL.randomURL
        let out2 = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: out1)
            try? FileManager.default.removeItem(at: out2)
        }

        // After both sender and recipient rotate, passing [newSigner, oldSigner] and [newKey, oldKey] opens both seamlessly.
        let env1 = try VideoEnvelope(v1Record, expectedSigners: [senderNew.publicKey, senderOld.publicKey])
        _ = try env1.receive(for: "alice", using: [recipientNew, recipientOld], processed: [], destination: out1)
        #expect(try Data(contentsOf: out1) == movie)

        let env2 = try VideoEnvelope(v2Record, expectedSigners: [senderNew.publicKey, senderOld.publicKey])
        _ = try env2.receive(for: "alice", using: [recipientNew, recipientOld], processed: [], destination: out2)
        #expect(try Data(contentsOf: out2) == movie)

        // Once grace window expires (only senderNew / recipientNew active), old keys are cleanly rejected.
        #expect(throws: (any Error).self) {
            _ = try VideoEnvelope(v2Record, expectedSigners: [senderNew.publicKey])
        }
        #expect(throws: (any Error).self) {
            _ = try env2.receive(for: "alice", using: [recipientNew], processed: [], destination: out2)
        }
    }

    // Generated once by Android's VideoEnvelopeCodec.seal (google/core/crypto) for synthetic keys and a
    // synthetic movie, so Apple's PropertyListDecoder must accept Android's binary-plist manifest and key packet.
    private static let androidSealedManifest = [
        "YnBsaXN0MDDXAAAAAAAAAAEAAAAAAAAAAwAAAAAAAAAEAAAAAAAAAAYAAAAAAAAACAAAAAAAAAAKAAAAAAAAABgAAAAAAAAA",
        "AgAAAAAAAAADAAAAAAAAAAUAAAAAAAAABwAAAAAAAAAJAAAAAAAAAAsAAAAAAAAAGVd2ZXJzaW9uEwAAAAAAAAABVWdyb3Vw",
        "XxAQc2VuZGVyU2lnbmluZ0tleU8QIDSr5q0ydWizIFxsvgPXKdZ4d3BkyHs2EVol5GnNhupiXG5vdGlmaWNhdGlvbl1BbmRy",
        "b2lkIHZpZGVvXmNpcGhlcnRleHRIYXNoTxAgUMUqCG6go5tQkV6fNEd+Gjhh59CfdDYRaP72kK7zqPlXcGFja2V0c9EAAAAA",
        "AAAADAAAAAAAAAANVWFsaWNl0gAAAAAAAAAOAAAAAAAAABYAAAAAAAAADwAAAAAAAAAXV3dyYXBwZWTTAAAAAAAAABAAAAAA",
        "AAAAEgAAAAAAAAAUAAAAAAAAABEAAAAAAAAAEwAAAAAAAAAVXxAWZXBoZW1lcmFsUHVibGljS2V5RGF0YU8QIK2hsviP/KFq",
        "8a7gCh6kpZ+Jq3I4oGMtzSWM/keGzttfXmNpcGhlcnRleHREYXRhTxDl9iYUHsE3kTa2G64cxcXi+QCvCVB6+KooeoRmATQI",
        "sKXtZErs31RdoGB3nJGxKZD3Wol/hOIrJ7TeEzDtn6uKMJR7blQoUMA42Dkw8if/M2PVD+2yyssaxDfBb8Rgg6mI9B3yFc+T",
        "y2Q8Gver0LssSJ0QodY9vX0XJ9/xMEFM2qICizh82zMpD+8RiC/QZdpUR2c6DTHFYj0MUMk/EJO3lrxid9WIhfelLFlRC02L",
        "YWvG4dn31kQEk+U+ViILodohDRUDOiA7iXVfw5PXpzv69K7HcNeXmt/lYLcY1bgJZGRx5KEBIF1zaWduYXR1cmVEYXRhTxBA",
        "y3ryG8I7NY1xaeg1M9rNF3EeNUxpiLHNFDcuZaoWulSmcAyq4xOiotrW4mAOA/cZWyl30i8XszzWhYyTugf3BVtyZWNlaXB0",
        "SGFzaE8QICNYorPpvF+chWyiFQJ8U7DNbxbD0BB7zLp4L6tGPAWUWGFhZEJvdW5kCQAAAAAAAAAIAAAAAAAAAHkAAAAAAAAA",
        "gQAAAAAAAACKAAAAAAAAAJAAAAAAAAAAowAAAAAAAADGAAAAAAAAANMAAAAAAAAA4QAAAAAAAADwAAAAAAAAARMAAAAAAAAB",
        "GwAAAAAAAAEsAAAAAAAAATIAAAAAAAABUwAAAAAAAAFbAAAAAAAAAYwAAAAAAAABpQAAAAAAAAHIAAAAAAAAAdcAAAAAAAAC",
        "vwAAAAAAAALNAAAAAAAAAxAAAAAAAAADHAAAAAAAAAM/AAAAAAAAA0gAAAAAAAAICAAAAAAAAAAaAAAAAAAAAAAAAAAAAAAD",
        "SQ==",
    ].joined()

    @Test("Apple opens a video envelope sealed by Android")
    func androidSealedEnvelopeOpensOnApple() throws {
        let manifest = try #require(Data(base64Encoded: Self.androidSealedManifest))
        let signer = try Curve25519.Signing.PublicKey(rawRepresentation: #require(Data(
            base64Encoded: "NKvmrTJ1aLMgXGy+A9cp1nh3cGTIezYRWiXkac2G6mI="
        )))
        let recipient = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: #require(Data(
            base64Encoded: "uJXsKOrus9y5bMzUkINrf5ZTpasI62gkAEsJyQOH+2k="
        )))
        let ciphertext = try #require(Data(base64Encoded: "Mu7blJ6KB103i3qo9ShLB98ZMT9ix73TTgv/ziYSD2Kt9CzL228HLbIyI3F83Wdnt00RTF9QXKvVGA=="))
        let record = CKRecord(recordType: .videoEnvelope, recordID: CKRecord.ID(
            recordName: "video-d27bd277e9e65d7473da2f07af7fe02e1ecfc0f25dea185103f7f2265a898ea3",
            zoneID: group.recordID.zoneID
        ))
        record.setParent(group)
        record[MessageKey.videoManifest] = manifest
        let signature: Data = try #require(Data(base64Encoded:
            "kueZ2wcU9sU9jyQoOLR6Dpy9vTjiSiuX1AIe4hC2IJICv/qqnnDnEqGH4z1WsadjUjVrsJqgK6JJNxDxfte/Cg=="
        ))
        record[MessageKey.manifestSignature] = signature
        let encrypted = URL.randomURL
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: encrypted)
            try? FileManager.default.removeItem(at: output)
        }
        try ciphertext.write(to: encrypted)
        record[MessageKey.ciphertext] = CKAsset(fileURL: encrypted)

        let envelope = try VideoEnvelope(record, expectedSigner: signer)
        #expect(envelope.notification == "Android video")
        let (receipt, written) = try envelope.receive(for: "alice", using: recipient, processed: [], destination: output)
        #expect(written == output)
        #expect(try Data(contentsOf: output) == Data("Android-sealed movie for Apple".utf8))
        #expect(receipt.recordID.recordName == "receipt-D17696F0-2AA7-4A47-8D45-230A4414ABC4")
        #expect(throws: (any Error).self) {
            try envelope.receive(for: "alice", using: Curve25519.KeyAgreement.PrivateKey(), processed: [],
                                 destination: output)
        }
    }

    @Test("Manual and scheduled flushes protect unexpired videos and reclaim expired owner videos")
    func flushProtection() {
        let fallback = CKRecord(recordType: .message, recordID: CKRecord.ID(
            recordName: MessageRoutingHelper.legacyMoviePrefix + UUID().uuidString
        ))
        for record in [CKRecord(recordType: .videoEnvelope), CKRecord(recordType: .videoReceipt), fallback] {
            for window in MessageFlushWindow.allCases {
                #expect(!MessageRoutingHelper.shouldFlush(record: record, scope: .private,
                                                          currentUserRecordName: "owner", window: window))
            }
        }
    }

    @Test("Pre-download VideoEnvelope verification checks header signature and key unwrap without asset")
    func preDownloadHeaderUnwrapCheck() throws {
        let record = try seal()
        let ciphertext = try asset(record)
        defer { try? FileManager.default.removeItem(at: ciphertext) }
        let stub = header(record)
        #expect(stub[MessageKey.ciphertext] == nil)

        let envelope = try VideoEnvelope(stub, expectedSigner: sender.publicKey)
        #expect(envelope.canUnwrap(for: "alice", using: [alice]))
        #expect(!envelope.canUnwrap(for: "alice", using: [bob]))
        #expect(!envelope.canUnwrap(for: "charlie", using: [alice]))
    }

    @Test("VideoEnvelope.plan prunes departed recipients for owner and reclaims envelopes past retention TTL")
    func ownerReclamationPrunesDepartedMembersAndExpiredTTL() throws {
        let record = try seal()
        let ciphertext = try asset(record)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: ciphertext)
            try? FileManager.default.removeItem(at: output)
        }
        let stub = header(record)
        let envelope = try VideoEnvelope(record, expectedSigner: sender.publicKey)
        let (aliceReceipt, _) = try envelope.receive(for: "alice", using: alice, processed: [], destination: output)

        // Without activeMembersByGroup, bob is still required so the video stays pending.
        let withoutPruning = VideoEnvelope.plan(headers: [stub, aliceReceipt], recipient: "owner", processed: [])
        #expect(withoutPruning.completed.isEmpty)

        // When bob left the group (only alice remains in activeMembersByGroup), alice's receipt completes it!
        let pruned = VideoEnvelope.plan(
            headers: [stub, aliceReceipt],
            recipient: "owner",
            processed: [],
            activeMembersByGroup: [group.recordID: ["alice"]]
        )
        #expect(pruned.completed == [record.recordID])
    }

    @Test("A group owner's own copy is required before their video is deleted")
    func ownerStillNeedsTheirVideo() throws {
        let record = try seal()
        let ciphertext = try asset(record)
        let output = URL.randomURL
        defer {
            try? FileManager.default.removeItem(at: ciphertext)
            try? FileManager.default.removeItem(at: output)
        }
        let stub = header(record)
        let envelope = try VideoEnvelope(record, expectedSigner: sender.publicKey)
        let (bobReceipt, _) = try envelope.receive(for: "bob", using: bob, processed: [], destination: output)
        let (aliceReceipt, _) = try envelope.receive(for: "alice", using: alice, processed: [], destination: output)

        // Alice owns the group. The active member list never includes the person viewing it.
        for members in [["bob"], []] as [Set<String>] {
            let waiting = VideoEnvelope.plan(headers: [stub, bobReceipt], recipient: "alice", processed: [],
                                             activeMembersByGroup: [group.recordID: members])
            #expect(waiting.completed.isEmpty)
            #expect(waiting.downloads == [record.recordID])

            let done = VideoEnvelope.plan(headers: [stub, bobReceipt, aliceReceipt], recipient: "alice", processed: [],
                                          activeMembersByGroup: [group.recordID: members])
            #expect(done.completed == [record.recordID])
        }
    }
}

#if DEBUG && FLASHPAPER_CLOUDKIT_TESTS
/// Opt in on a development device with iCloud. No group share, invitations or real media.
@Suite("Private CloudKit video delivery", .timeLimit(.minutes(2)))
struct VideoCloudTests {
    @Test("Two independent downloads gate the asset and receipt cascade")
    func receiptRoundTrip() async throws {
        let db = CKContainer.flashpaper.privateCloudDatabase
        let zone = try await db.save(CKRecordZone(zoneName: "EnvelopeTest-" + UUID().uuidString))
        do {
            try await checkDelivery(in: db, zone: zone.zoneID)
        } catch {
            _ = try await db.deleteRecordZone(withID: zone.zoneID)
            throw error
        }
        _ = try await db.deleteRecordZone(withID: zone.zoneID)
    }

    private func checkDelivery(in db: CKDatabase, zone: CKRecordZone.ID) async throws {
        let group = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "temporary", zoneID: zone))
        group[GroupKey.name] = "Synthetic video test"
        _ = try await db.save(group)
        let alice = Curve25519.KeyAgreement.PrivateKey()
        let bob = Curve25519.KeyAgreement.PrivateKey()
        let movie = Data(repeating: 0xBA, count: 512 * 1024)
        let video = try VideoEnvelope.seal(movie, in: group, recipients: ["alice": alice.publicKey, "bob": bob.publicKey],
                                           signedBy: Curve25519.Signing.PrivateKey(), notification: "Test")
        let output = URL.randomURL
        defer {
            CKContainer.flashpaper.cleanUpAssetFiles(for: [video])
            try? FileManager.default.removeItem(at: output)
        }
        _ = try await db.save(video)
        func scan() async throws -> [CKRecord] {
            try await CKContainer.flashpaper.fetchAllRecordsInZone(
                zoneID: zone, in: db, recordType: .message, including: [.videoEnvelope, .videoReceipt],
                desiredKeys: MessageRoutingHelper.routingKeys + VideoEnvelope.routingKeys
            )
        }
        for (name, key) in [("alice", alice), ("bob", bob)] {
            let headers = try await scan()
            #expect(headers.allSatisfy { $0[MessageKey.ciphertext] == nil })
            let plan = VideoEnvelope.plan(headers: headers, recipient: name, processed: [])
            try #require(plan.completed.isEmpty && plan.downloads == [video.recordID])
            let record = try await db.record(for: video.recordID)
            let (receipt, _) = try VideoEnvelope(record).receive(for: name, using: key, processed: [], destination: output)
            try #require(try Data(contentsOf: output) == movie)
            try FileManager.default.removeItem(at: output)
            _ = try await db.save(receipt)
        }
        let headers = try await scan()
        try #require(headers.count == 3)
        let completed = VideoEnvelope.plan(headers: headers, recipient: "sender", processed: []).completed
        try #require(completed == [video.recordID])
        _ = try await db.deleteRecord(withID: video.recordID)
        let remaining = try await scan()
        #expect(remaining.isEmpty)
    }
}
#endif

// MARK: - CloudKit delivery and group synchronization (#83)

nonisolated private struct SyntheticInvite: Codable, Sendable {
    let id: String
}

nonisolated private final class Attempts: Sendable {
    private let storage = Mutex([String]())
    var values: [String] { storage.withLock { $0 } }
    func append(_ value: String) { storage.withLock { $0.append(value) } }
}

@MainActor
private final class EventLog {
    var events = [String]()
}

private func temporaryDirectory() throws -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent("issue83-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

private func isolatedDefaults() throws -> (UserDefaults, String) {
    let suite = "Flashpaper.issue83.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defaults.removePersistentDomain(forName: suite)
    return (defaults, suite)
}

@Suite("CloudKit partial failures and timers", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct CloudKitPartialFailureTests {
    private let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)

    private func message(_ name: String) -> CKRecord {
        CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: name, zoneID: zone))
    }

    private func publicKey(for user: CKRecord.ID, name: String) -> CKRecord {
        let record = CKRecord(recordType: .publicKey, recordID: CKRecord.ID(recordName: name))
        record[CryptoKey.creator] = CKRecord.Reference(recordID: user, action: .none)
        return record
    }

    @Test("A failed record chunk keeps the records found in the other chunks")
    func failedChunkKeepsOtherChunks() async throws {
        let ids = (0..<250).map { CKRecord.ID(recordName: "record-\($0)") }
        var chunkSizes = [Int]()
        let found = try await CKContainer.collectRecords(for: ids) { chunk in
            chunkSizes.append(chunk.count)
            if chunkSizes.count == 2 { throw CKError(.networkFailure) }
            return Dictionary(uniqueKeysWithValues: chunk.map { ($0, .success(CKRecord(recordType: .message, recordID: $0))) })
        }
        #expect(chunkSizes == [100, 100, 50])
        #expect(found.count == 150)
        #expect(found[ids[0]] != nil && found[ids[249]] != nil && found[ids[100]] == nil)
    }

    @Test("A per-record zone change failure returns loaded records and keeps the saved checkpoint")
    func zoneChangePartialFailure() async throws {
        let root = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let store = ZoneChangeStore(root: root, key: "zone")
        let old = Data("old-token".utf8)
        let new = Data("new-token".utf8)
        try store.save(records: [message("kept")], tokenData: old)

        var requestedTokens = [Data?]()
        let partial = try await CKContainer.collectZoneChanges(
            store: store, recordTypes: [.message], failsOnRecordError: false, isValidToken: { _ in true }
        ) { token in
            requestedTokens.append(token)
            return ZoneChangePage(modifications: [
                (CKRecord.ID(recordName: "new", zoneID: zone), .success(message("new"))),
                (CKRecord.ID(recordName: "unreadable", zoneID: zone), .failure(CKError(.serverRejectedRequest))),
            ], deletions: [], tokenData: new, moreComing: false)
        }
        #expect(requestedTokens == [old])
        #expect(Set(partial.records.map(\.recordID.recordName)) == ["kept", "new"])
        #expect(!partial.isComplete)
        #expect(store.load()?.tokenData == old)
        #expect(store.load()?.records.map(\.recordID.recordName) == ["kept"])

        // The replay starts from the old checkpoint and advances it once nothing fails.
        let complete = try await CKContainer.collectZoneChanges(
            store: store, recordTypes: [.message], failsOnRecordError: false, isValidToken: { _ in true }
        ) { token in
            requestedTokens.append(token)
            return ZoneChangePage(modifications: [
                (CKRecord.ID(recordName: "unreadable", zoneID: zone), .success(message("unreadable"))),
            ], deletions: [CKRecord.ID(recordName: "kept", zoneID: zone)], tokenData: new, moreComing: false)
        }
        #expect(requestedTokens == [old, old])
        #expect(complete.isComplete)
        #expect(Set(complete.records.map(\.recordID.recordName)) == ["unreadable"])
        #expect(store.load()?.tokenData == new)

        // Group zones treat any record failure as a failed zone.
        await #expect(throws: CKError.self) {
            _ = try await CKContainer.collectZoneChanges(
                store: store, recordTypes: [.group], failsOnRecordError: true, isValidToken: { _ in true }
            ) { _ in
                ZoneChangePage(modifications: [(CKRecord.ID(recordName: "bad", zoneID: zone), .failure(CKError(.serverRejectedRequest)))],
                               deletions: [], tokenData: Data("other".utf8), moreComing: false)
            }
        }
        #expect(store.load()?.tokenData == new)

        // Mid-flight account change (canSave returning false) prevents overwriting the checkpoint.
        _ = try await CKContainer.collectZoneChanges(
            store: store, recordTypes: [.message], failsOnRecordError: false, isValidToken: { _ in true },
            canSave: { false }
        ) { _ in
            ZoneChangePage(modifications: [(CKRecord.ID(recordName: "other-account", zoneID: zone), .success(message("other-account")))],
                           deletions: [], tokenData: Data("wrong-account-token".utf8), moreComing: false)
        }
        #expect(store.load()?.tokenData == new)
    }

    @Test("Concurrent zone scans on the same checkpoint serialize cleanly without interleaving")
    func zoneChangeConcurrentSerialization() async throws {
        let root = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let store = ZoneChangeStore(root: root, key: "serialized-zone")
        let log = EventLog()
        let (firstStarted, firstStartedCont) = AsyncStream<Void>.makeStream()
        let (releaseFirst, releaseFirstCont) = AsyncStream<Void>.makeStream()

        let task1 = Task {
            try await CKContainer.collectZoneChanges(
                store: store, recordTypes: [.message], failsOnRecordError: false, isValidToken: { _ in true }
            ) { _ in
                await MainActor.run { log.events.append("1-start") }
                firstStartedCont.yield()
                for await _ in releaseFirst { break }
                await MainActor.run { log.events.append("1-end") }
                return ZoneChangePage(modifications: [], deletions: [], tokenData: Data("t1".utf8), moreComing: false)
            }
        }
        for await _ in firstStarted { break }
        let task2 = Task {
            try await CKContainer.collectZoneChanges(
                store: store, recordTypes: [.message], failsOnRecordError: false, isValidToken: { _ in true }
            ) { token in
                await MainActor.run { log.events.append("2-start:\(token == Data("t1".utf8))") }
                return ZoneChangePage(modifications: [], deletions: [], tokenData: Data("t2".utf8), moreComing: false)
            }
        }
        try await Task.sleep(for: .milliseconds(50))
        releaseFirstCont.yield()
        _ = try await (task1.value, task2.value)
        await MainActor.run {
            #expect(log.events == ["1-start", "1-end", "2-start:true"])
        }
        #expect(store.load()?.tokenData == Data("t2".utf8))
    }

    @Test("A failed continuation page keeps the first page only when partial pages are allowed")
    func continuationPageFailure() async throws {
        let first = CKRecord(recordType: .publicKey, recordID: CKRecord.ID(recordName: "first"))
        let partial = try await CKContainer.collectQueryPages(allowsPartialPageFailure: true, first: {
            QueryPage<Int>(results: [.success(first)], cursor: 1)
        }, next: { _ in throw CKError(.networkFailure) })
        #expect(partial.records == [first])
        #expect(!partial.isComplete)

        await #expect(throws: CKError.self) {
            _ = try await CKContainer.collectQueryPages(allowsPartialPageFailure: false, first: {
                QueryPage<Int>(results: [.success(first)], cursor: 1)
            }, next: { _ in throw CKError(.networkFailure) })
        }

        let complete = try await CKContainer.collectQueryPages(allowsPartialPageFailure: false, first: {
            QueryPage<Int>(results: [.success(first)], cursor: 1)
        }, next: { _ in QueryPage<Int>(results: [], cursor: nil) })
        #expect(complete.isComplete && complete.records == [first])
    }

    @Test("A failed legacy key chunk keeps keys from the direct lookup and earlier chunks")
    func legacyKeyLookupIsolation() async throws {
        let users = (0..<150).map { CKRecord.ID(recordName: "_user\($0)") }
        var legacyChunks = [Int]()
        let keys = try await CKContainer.resolveRecipientKeys(for: users, fetchDirect: { ids in
            let id = CKContainer.publicKeyRecordID(for: users[0])
            #expect(ids.contains(id))
            return [id: publicKey(for: users[0], name: id.recordName)]
        }, queryLegacy: { chunk in
            legacyChunks.append(chunk.count)
            if legacyChunks.count == 2 { throw CKError(.networkFailure) }
            return chunk.map { publicKey(for: $0.recordID, name: "legacy-\($0.recordID.recordName)") }
        }, isCreatedBy: { _, _, _ in true })
        #expect(legacyChunks == [100, 49])
        let creators = Set(keys.compactMap { ($0[CryptoKey.creator] as? CKRecord.Reference)?.recordID })
        #expect(creators == Set(users[0...100]))

        // A failed direct lookup still lets the legacy chunks resolve keys.
        let fallback = try await CKContainer.resolveRecipientKeys(for: Array(users[0..<3]), fetchDirect: { _ in
            throw CKError(.networkFailure)
        }, queryLegacy: { chunk in
            chunk.map { publicKey(for: $0.recordID, name: "legacy-\($0.recordID.recordName)") }
        }, isCreatedBy: { _, _, _ in true })
        #expect(fallback.count == 3)
    }

    /// Adds a participant to a share through archiving. `addParticipant` needs a CloudKit entitlement for
    /// a participant made outside CloudKit, but a decoded share carries any participant it was encoded with.
    private final class ParticipantInjector: NSObject, NSKeyedArchiverDelegate {
        let extra: CKShare.Participant
        init(_ extra: CKShare.Participant) { self.extra = extra }
        func archiver(_ archiver: NSKeyedArchiver, willEncode object: Any) -> Any? {
            guard let list = object as? [Any], list.contains(where: { ($0 as? CKShare.Participant)?.role == .owner })
            else { return object }
            return list + [extra]
        }
    }

    private func injecting(_ participant: CKShare.Participant, into share: CKShare) throws -> CKShare {
        let injector = ParticipantInjector(participant)
        let archiver = NSKeyedArchiver(requiringSecureCoding: true)
        archiver.delegate = injector
        share.encode(with: archiver)
        archiver.finishEncoding()
        let unarchiver = try NSKeyedUnarchiver(forReadingFrom: archiver.encodedData)
        unarchiver.requiresSecureCoding = true
        return CKShare(coder: unarchiver)
    }

    @Test("An iCloud group invitation refreshes its title and artwork without changing permissions")
    func shareMetadataKeepsPermissions() async throws {
        let group = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: UUID().uuidString, zoneID: zone))
        group[GroupKey.name] = "Hikers"
        let original = CKShare(rootRecord: group)
        original.publicPermission = .readOnly
        // A member the owner deliberately made read-only (#83 G1_030).
        let viewer = CKShare.Participant.oneTimeURLParticipant()
        viewer.role = .privateUser
        viewer.permission = .readOnly
        let share = try injecting(viewer, into: original)
        let readOnly = share.participants.filter { $0.role != .owner }
        #expect(readOnly.count == 1)
        #expect(readOnly.allSatisfy { $0.permission == .readOnly })
        let before = share.participants.map { "\($0.role.rawValue):\($0.permission.rawValue)" }

        #expect(await CKContainer.applyMetadata(to: share, group: group))
        #expect(share[CKShare.SystemFieldKey.title] as? String == "Hikers")
        let card = try #require(share[CKShare.SystemFieldKey.thumbnailImageData] as? Data)
        #expect(UIImage(data: card)?.size == CGSize(width: 800, height: 420))
        #expect(!(await CKContainer.applyMetadata(to: share, group: group)))

        // A reused link may still have the old avatar even when the title matches.
        let avatar = try #require(UIImage(systemName: "person.2.fill")?.pngData())
        share[CKShare.SystemFieldKey.thumbnailImageData] = avatar
        #expect(!(await CKContainer.applyMetadata(to: share, group: group, refreshThumbnail: false)))
        #expect(share[CKShare.SystemFieldKey.thumbnailImageData] as? Data == avatar)
        #expect(await CKContainer.applyMetadata(to: share, group: group))
        #expect(share[CKShare.SystemFieldKey.thumbnailImageData] as? Data == card)

        group[GroupKey.name] = "Weekend Crew"
        #expect(await CKContainer.applyMetadata(to: share, group: group, refreshThumbnail: false))
        #expect(share[CKShare.SystemFieldKey.title] as? String == "Weekend Crew")
        let renamed = try #require(share[CKShare.SystemFieldKey.thumbnailImageData] as? Data)
        #expect(renamed != card)
        #expect(renamed == (await GroupInvitation.thumbnail(for: "Weekend Crew")))
        group[GroupKey.name] = nil
        #expect(!(await CKContainer.applyMetadata(to: share, group: group, refreshThumbnail: false)))
        #expect(share[CKShare.SystemFieldKey.title] as? String == "Weekend Crew")
        #expect(share[CKShare.SystemFieldKey.thumbnailImageData] as? Data == renamed)
        #expect(share.publicPermission == .readOnly)
        #expect(share.participants.map { "\($0.role.rawValue):\($0.permission.rawValue)" } == before)
        #expect(share.participants.filter { $0.role != .owner }.allSatisfy { $0.permission == .readOnly })
    }

    @Test("iCloud invitation cards support long and multilingual names")
    func invitationArtwork() async {
        let names = ["Weekend Crew", "Hikers", "Friends & Family 🎉", "春の旅 🌸", "مغامراتنا", String(repeating: "W", count: 120)]
        for (index, name) in names.enumerated() {
            let card = await GroupInvitation.thumbnail(for: name)
            #expect(UIImage(data: card)?.size == CGSize(width: 800, height: 420))
            #expect(card.count < 100_000)
            Attachment.record(card, named: "invitation-\(index).jpg")
        }
    }

    @Test("An invitation stamped while the clock ran ahead expires one day after the clock is corrected")
    func membershipAfterClockCorrection() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local })
        let now: Int64 = 1_800_000_000_000
        let ahead = now + 30 * 86_400_000
        let day: Int64 = 86_400_000
        var clock = ahead
        push.membershipClock = { Date(timeIntervalSince1970: TimeInterval(clock) / 1000) }
        let owned = PhoneMembership(group: UUID(), title: "Owned", peer: peer, owned: true, generation: ahead, state: .invited)
        let received = PhoneMembership(group: UUID(), title: "Received", peer: peer, owned: false, generation: ahead, state: .invited)
        let member = PhoneMembership(group: UUID(), title: "Member", peer: peer, owned: false, generation: ahead, state: .member)
        let current = PhoneMembership(group: UUID(), title: "Current", peer: peer, owned: true, generation: now - 1000, state: .invited)
        // Stored while this phone's clock ran 30 days ahead, so the first-seen stamps are in the future.
        for row in [owned, received, member, current] { _ = push.put(row, key: local) }

        clock = now
        push.clampMembershipClock()
        let rows = Dictionary(uniqueKeysWithValues: push.rows(local).map { ($0.title, $0) })
        // Generation is still the identity and ordering stamp; only the local first-seen stamp moved (#83 C0088).
        #expect(rows.values.allSatisfy { $0.generation == ahead || $0.title == "Current" })
        #expect(rows["Owned"]?.firstSeen == now)
        #expect(rows["Received"]?.firstSeen == now)
        #expect(rows["Current"]?.firstSeen == now - 1000)
        #expect(rows["Member"] == member)
        #expect(rows["Current"] == current)
        for title in ["Owned", "Received"] {
            #expect(rows[title]?.expired(now + day) == false)
            #expect(rows[title]?.expired(now + day + 1) == true)
        }
        #expect(rows["Member"]?.expired(now + 365 * day) == false)

        // A later sweep with a sane clock leaves the stamp alone, so the day is not restarted.
        clock = now + day / 2
        push.clampMembershipClock()
        #expect(push.rows(local).first { $0.title == "Owned" }?.firstSeen == now)
    }

    @Test("Processed IDs follow remote deletions and survive failed cleanup")
    func processedIDsFollowRemoteState() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = ProcessedMessageStore(key: "processed")
        store.markProcessed(["message-a", "me/video-b", "message-gone", "me/video-gone"], defaults: defaults)
        // Another member deleted video-gone and the sender removed message-gone.
        store.retainOnly(presentRecordNames: ["message-a", "video-b", "unrelated"], recipient: "me", defaults: defaults)
        #expect(store.recordNames(defaults: defaults) == ["message-a", "me/video-b"])

        store.markProcessed(["message-c", "message-d"], defaults: defaults)
        store.applyCleanup([
            CKRecord.ID(recordName: "video-b"): .success(()),
            CKRecord.ID(recordName: "message-c"): .failure(CKError(.unknownItem)),
            CKRecord.ID(recordName: "message-d"): .failure(CKError(.permissionFailure)),
        ], recipient: "me", defaults: defaults)
        #expect(store.recordNames(defaults: defaults) == ["message-a", "message-d"])
    }

    @Test("Uploads continue after a failed chunk and report partial delivery")
    func chunkedUploadPartialFailure() async throws {
        let records = try (0..<120).map { index in
            let url = URL.randomEncryptedOutboxSaveURL(with: .dat)
            try Data([UInt8(index % 255)]).write(to: url)
            let record = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "upload-\(index)", zoneID: zone))
            record[MessageKey.ciphertext] = CKAsset(fileURL: url)
            return (record, url)
        }
        let failure = CKError(.limitExceeded)
        let chunkSizes = Mutex([Int]())
        let result = await CKContainer.flashpaper.sendMessages(
            OutgoingMessageBatch(records: records.map(\.0), databaseScope: .private, groupName: "Hikers")
        ) { chunk in
            let attempt = chunkSizes.withLock { sizes in
                sizes.append(chunk.count)
                return sizes.count
            }
            if attempt == 2 { throw failure }
            return Dictionary(uniqueKeysWithValues: chunk.map { ($0.recordID, .success($0)) })
        }
        #expect(chunkSizes.withLock { $0 } == [50, 50, 20])
        #expect(result == .partial(deliveredCount: 70, expectedCount: 120, groupName: "Hikers",
                                   message: failure.localizedDescription))
        // Every sealed asset is removed whatever the outcome.
        #expect(records.allSatisfy { !FileManager.default.fileExists(atPath: $0.1.path) })
    }

    @Test("A preparation step that fails after sealing removes the sealed assets")
    func preparationFailureCleansOutbox() async throws {
        let url = URL.randomEncryptedOutboxSaveURL(with: .dat)
        try Data([1, 2, 3]).write(to: url)
        let record = CKRecord(recordType: .message)
        record[MessageKey.ciphertext] = CKAsset(fileURL: url)
        await #expect(throws: CocoaError.self) {
            _ = try await CKContainer.preparingRecords({ [record] }, then: { _ -> Int in
                throw CocoaError(.fileReadNoSuchFile)
            }, cleanUp: CKContainer.flashpaper.cleanUpAssetFiles)
        }
        #expect(!FileManager.default.fileExists(atPath: url.path))

        let kept = URL.randomEncryptedOutboxSaveURL(with: .dat)
        try Data([4]).write(to: kept)
        defer { try? FileManager.default.removeItem(at: kept) }
        let ready = CKRecord(recordType: .message)
        ready[MessageKey.ciphertext] = CKAsset(fileURL: kept)
        let count = try await CKContainer.preparingRecords({ [ready] }, then: { $0.count },
                                                           cleanUp: CKContainer.flashpaper.cleanUpAssetFiles)
        #expect(count == 1 && FileManager.default.fileExists(atPath: kept.path))
    }

    @Test("A relaunch sweep removes sealed assets left by an interrupted upload")
    func launchSweepRemovesOrphans() throws {
        let orphan = URL.randomEncryptedOutboxSaveURL(with: .dat)
        try Data([9]).write(to: orphan)
        CKContainer.flashpaper.cleanUpEncryptedOutbox()
        #expect(!FileManager.default.fileExists(atPath: orphan.path))
    }

    @Test("Owned paired memberships close when a complete group read lacks their group, even with no prior snapshot")
    func ownedMembershipReconciliation() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local })
        let kept = PhoneMembership(group: UUID(), title: "Kept", peer: peer, owned: true, generation: 1, state: .member)
        let deleted = PhoneMembership(group: UUID(), title: "Deleted", peer: peer, owned: true, generation: 1, state: .member)
        let joined = PhoneMembership(group: UUID(), title: "Joined", peer: peer, owned: false, generation: 1, state: .member)
        for row in [kept, deleted, joined] { _ = push.put(row, key: local) }

        let keptRecord = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: kept.group.uuidString, zoneID: zone))
        let otherZone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "_other")
        let sharedRecord = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: joined.group.uuidString, zoneID: otherZone))
        // Cold launch: no previous snapshot, so the diff finds nothing to close.
        #expect(CKContainer.removedOwnedGroups(previous: [], current: [keptRecord, sharedRecord]).isEmpty)
        #expect(CKContainer.ownedGroupIDs([keptRecord, sharedRecord]) == [kept.group])

        push.reconcileOwnedGroups(present: CKContainer.ownedGroupIDs([keptRecord, sharedRecord]))
        let states = Dictionary(uniqueKeysWithValues: push.rows(local).map { ($0.group, $0.state) })
        #expect(states[kept.group] == .member)
        #expect(states[joined.group] == .member)
        #expect(states[deleted.group] == .closed)
        #expect(push.pendingDepartures(local).contains { $0.row.group == deleted.group })
    }

    @Test("Replay evidence stamped while the clock ran ahead expires one retention period after correction")
    func replayEvidenceAfterClockCorrection() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let push = PeerPush(defaults: defaults)
        let now: Int64 = 1_800_000_000
        let ahead = now + 30 * 86_400
        push.markMediaSeen("ahead", route: "route-a", now: ahead)
        #expect(push.hasSeenMedia("ahead", route: "route-a", now: now))
        #expect(push.hasSeenMedia("ahead", route: "route-a", now: now + PeerPush.replayRetentionSeconds))
        #expect(!push.hasSeenMedia("ahead", route: "route-a", now: now + PeerPush.replayRetentionSeconds + 1))

        push.markMediaSeen("ahead", route: "route-b", now: ahead)
        push.pruneRouteMetadata(now: now)
        #expect(defaults.dictionary(forKey: "media.seen.route-b") as? [String: Int64] == ["ahead": now])
        push.pruneRouteMetadata(now: now + PeerPush.replayRetentionSeconds + 1)
        #expect(defaults.dictionary(forKey: "media.seen.route-b") == nil)
    }

    @Test("A foreground CloudKit push refreshes groups before reading the inbox as push-triggered")
    func foregroundPushOrdering() async {
        let log = EventLog()
        let options = await AppDelegate.foregroundPresentation(
            peer: nil, isPush: true, isOfflineWarning: false,
            receivePeer: { _ in log.events.append("peer") },
            refreshGroups: {
                log.events.append("groups")
                try? await Task.sleep(for: .milliseconds(30))
                log.events.append("groups-done")
            },
            fetchInbox: { triggeredByPush in
                log.events.append("fetch:\(triggeredByPush)")
                try? await Task.sleep(for: .milliseconds(30))
                log.events.append("fetched")
            }
        )
        log.events.append("complete")
        #expect(log.events == ["groups", "groups-done", "fetch:true", "fetched", "complete"])
        #expect(options.isEmpty)
        let offline = await AppDelegate.foregroundPresentation(
            peer: nil, isPush: false, isOfflineWarning: true,
            receivePeer: { _ in log.events.append("peer") }, fetchInbox: { _ in log.events.append("fetch") }
        )
        #expect(offline == [.banner, .list, .sound])
        #expect(log.events.count == 5)
    }

    @Test("A background CloudKit push finishes refreshing group access before reading the inbox")
    func backgroundPushOrdering() async {
        let log = EventLog()
        let result = await AppDelegate.handleCloudKitPush(refreshGroups: {
            log.events.append("groups")
            try? await Task.sleep(for: .milliseconds(50))
            log.events.append("groups-done")
        }, fetchInbox: {
            log.events.append("inbox")
            return .newData
        })
        #expect(log.events == ["groups", "groups-done", "inbox"])
        #expect(result == .newData)
    }
}

/// #83 C0088: pending membership expiry runs on a locally persisted first-seen clock, not on the generation.
@Suite("Phone membership clock", .serialized, .timeLimit(.minutes(2)))
@MainActor
struct PhoneMembershipClockTests {
    private let start: Int64 = 1_800_000_000_000
    private let day: Int64 = 86_400_000
    private let window = PhoneMembership.pendingWindowMS

    private func row(generation: Int64, firstSeen: Int64? = nil, state: PhoneMembership.State = .invited) -> PhoneMembership {
        PhoneMembership(group: UUID(), title: "Synthetic", peer: Data(repeating: 7, count: 32), owned: false,
                        generation: generation, state: state, firstSeen: firstSeen)
    }

    private func invite(_ group: UUID, generation: Int64, now: Int64) throws -> Data {
        try GroupSignal(action: .invite, group: group, generation: generation, title: "Synthetic", sentAt: now / 1000).encode()
    }

    private func stored(_ defaults: UserDefaults, _ key: Curve25519.KeyAgreement.PrivateKey) throws -> [PhoneMembership] {
        let data = try #require(defaults.data(forKey: "peer.groups." + key.publicKey.rawRepresentation.pushBase64))
        return try JSONDecoder().decode([PhoneMembership].self, from: data)
    }

    @Test("A future-stamped generation expires one window after it was first seen, and stays expired")
    func futureStampedGeneration() {
        let seen = row(generation: start + day).settled(start)
        #expect(seen.firstSeen == start)
        #expect(!seen.expired(start + window))
        #expect(seen.expired(start + window + 1))
        // A stamp written while the clock ran 30 days ahead counts from the correction.
        let clamped = row(generation: start, firstSeen: start + 30 * day).settled(start)
        #expect(clamped.firstSeen == start)
        #expect(clamped.expired(start + window + 1))
        // A backwards jump can never make the elapsed time negative or revive a latched row.
        let lapsed = seen.settled(start + window + 1)
        #expect(lapsed.lapsed == true)
        #expect(lapsed.expired(start - 2 * day))
        #expect(!row(generation: start, state: .member).settled(start + 10 * day).expired(start + 10 * day))
    }

    @Test("Rows saved before first-seen existed decode and keep their generation window")
    func legacyRowsDecode() throws {
        let legacy = Data("""
        [{"group":"\(UUID().uuidString)","title":"Synthetic","peer":"\(Data(repeating: 7, count: 32).base64EncodedString())",
          "owned":false,"generation":\(start),"state":"invited","viaLink":true}]
        """.utf8)
        let decoded = try #require(try JSONDecoder().decode([PhoneMembership].self, from: legacy).first)
        #expect(decoded.firstSeen == nil && decoded.lapsed == nil)
        #expect(decoded.seen(start + 1000) == start)
        #expect(decoded.seen(start - day) == start - day)
        #expect(decoded == decoded.settled(start + 2 * day))

        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let key = Curve25519.KeyAgreement.PrivateKey()
        var now = start + 3_600_000
        let push = PeerPush(defaults: defaults, identity: { key }, legacyIdentity: { nil })
        push.membershipClock = { Date(timeIntervalSince1970: TimeInterval(now) / 1000) }
        defaults.set(legacy, forKey: "peer.groups." + key.publicKey.rawRepresentation.pushBase64)
        #expect(push.memberships().count == 1)
        #expect(try stored(defaults, key).first?.firstSeen == start)
        now = start + window + 1
        #expect(push.memberships().isEmpty)
        #expect(try stored(defaults, key).first?.lapsed == true)
    }

    @Test("Stored invitations are stamped locally, latched once expired, and a higher generation still wins")
    func storedInvitationClock() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let key = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        defaults.set(true, forKey: "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
        var now = start
        let push = PeerPush(defaults: defaults, identity: { key }, legacyIdentity: { nil })
        push.membershipClock = { Date(timeIntervalSince1970: TimeInterval(now) / 1000) }
        let group = UUID()
        let future = start + day

        // Clock +1 day on the sender: the generation is a day ahead of this phone.
        let first = try push.receiveOffer(invite(group, generation: future, now: future), peer: peer)
        #expect(first.generation == future)
        #expect(try stored(defaults, key).first?.firstSeen == start)
        now = start + window
        #expect(push.memberships() == [first])
        now = start + window + 1
        #expect(push.memberships().isEmpty)
        #expect(try stored(defaults, key).first?.lapsed == true)

        // A backwards clock jump does not resurrect the expired invitation.
        now = start - day
        #expect(push.memberships().isEmpty)

        // The same generation is still a replay; a higher generation still wins and gets its own clock.
        now = start + window + 1
        #expect(throws: PushError.self) { try push.receiveOffer(invite(group, generation: future, now: now), peer: peer) }
        let again = try push.receiveOffer(invite(group, generation: future + 1, now: now), peer: peer)
        #expect(again.generation == future + 1)
        let fresh = try #require(try stored(defaults, key).first)
        #expect(fresh.firstSeen == now && fresh.lapsed != true)
        #expect(push.memberships() == [again])
        #expect(throws: PushError.self) { try push.receiveOffer(invite(group, generation: future, now: now), peer: peer) }
    }
}

@Suite("Pending group invitations", .serialized, .timeLimit(.minutes(2)))
@MainActor
struct PendingInvitationQueueTests {
    private func queue(base: URL, attempts: Attempts,
                       readFile: @escaping @Sendable (URL) throws -> Data = { try Data(contentsOf: $0) },
                       protectedDataAvailable: @escaping @MainActor @Sendable () -> Bool = { true },
                       accept: (@Sendable (SyntheticInvite) async throws -> Void)? = nil) -> InvitationQueue<SyntheticInvite> {
        InvitationQueue(environment: .init(
            base: base,
            key: { $0.id },
            isAllowed: { _ in true },
            encode: { try JSONEncoder().encode($0) },
            decode: { try JSONDecoder().decode([SyntheticInvite].self, from: $0) },
            readFile: readFile,
            protectedDataAvailable: protectedDataAvailable,
            activeAccount: { nil },
            isSignedIn: { true },
            accept: accept ?? { invite in attempts.append(invite.id) },
            report: { _ in }
        ))
    }

    private func saved(at url: URL) throws -> [String] {
        try JSONDecoder().decode([SyntheticInvite].self, from: Data(contentsOf: url)).map(\.id)
    }

    @Test("A corrupt saved queue is set aside instead of blocking new invitations")
    func corruptQueueIsSetAside() async throws {
        let base = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: base) }
        let url = InvitationQueue<SyntheticInvite>.storageURL(base: base, account: nil)
        try Data("not an invitation archive".utf8).write(to: url)
        let attempts = Attempts()
        let invitations = queue(base: base, attempts: attempts)
        await invitations.process(receiving: SyntheticInvite(id: "first"))
        #expect(attempts.values == ["first"])
        #expect(await invitations.pendingKeys.isEmpty)
        #expect(!FileManager.default.fileExists(atPath: url.path))
        #expect(FileManager.default.fileExists(atPath: url.appendingPathExtension("unreadable").path))
        await invitations.process(receiving: SyntheticInvite(id: "second"))
        #expect(attempts.values == ["first", "second"])
    }

    @Test("An invitation received while protected storage is locked is kept and merged after unlock")
    func lockedQueueKeepsNewInvitation() async throws {
        let base = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: base) }
        let url = InvitationQueue<SyntheticInvite>.storageURL(base: base, account: nil)
        try JSONEncoder().encode([SyntheticInvite(id: "saved")]).write(to: url)
        let unlocked = Mutex(false)
        let attempts = Attempts()
        let invitations = queue(base: base, attempts: attempts, readFile: { file in
            guard unlocked.withLock({ $0 }) else { throw CocoaError(.fileReadNoPermission) }
            return try Data(contentsOf: file)
        }, protectedDataAvailable: { unlocked.withLock { $0 } })

        await invitations.process(receiving: SyntheticInvite(id: "new"))
        #expect(attempts.values.isEmpty)
        #expect(await invitations.pendingKeys == ["new"])
        #expect(try saved(at: url) == ["saved"])

        unlocked.withLock { $0 = true }
        await invitations.process()
        #expect(attempts.values == ["saved", "new"])
        #expect(await invitations.pendingKeys.isEmpty)
        #expect(!FileManager.default.fileExists(atPath: url.path))
    }

    @Test("An invitation received while the queue is draining is persisted and attempted in the same drain")
    func invitationDuringDrain() async throws {
        let base = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: base) }
        let url = InvitationQueue<SyntheticInvite>.storageURL(base: base, account: nil)
        let attempts = Attempts()
        let (started, startedContinuation) = AsyncStream<String>.makeStream()
        let (release, releaseContinuation) = AsyncStream<Void>.makeStream()
        let invitations = queue(base: base, attempts: attempts, accept: { invite in
            attempts.append(invite.id)
            startedContinuation.yield(invite.id)
            if invite.id == "A" {
                for await _ in release { break }
            }
        })

        let drain = Task { await invitations.process(receiving: SyntheticInvite(id: "A")) }
        for await id in started {
            #expect(id == "A")
            break
        }
        await invitations.process(receiving: SyntheticInvite(id: "B"))
        #expect(await invitations.pendingKeys == ["A", "B"])
        #expect(try saved(at: url) == ["A", "B"])
        #expect(attempts.values == ["A"])

        releaseContinuation.yield()
        await drain.value
        #expect(attempts.values == ["A", "B"])
        #expect(await invitations.pendingKeys.isEmpty)
        #expect(!FileManager.default.fileExists(atPath: url.path))
    }

    @Test("Signed-out invitations are adopted into the first account on switchAccount and never leaked to account B")
    func signedOutInvitationAdoptedOnSwitchAccount() async throws {
        let base = try temporaryDirectory()
        defer { try? FileManager.default.removeItem(at: base) }
        let unassignedURL = InvitationQueue<SyntheticInvite>.storageURL(base: base, account: nil)
        let accountAURL = InvitationQueue<SyntheticInvite>.storageURL(base: base, account: "_A")
        let active = Mutex<String?>(nil)
        let signedIn = Mutex(false)
        let attempts = Attempts()
        let invitations = InvitationQueue<SyntheticInvite>(environment: .init(
            base: base,
            key: { $0.id },
            isAllowed: { _ in true },
            encode: { try JSONEncoder().encode($0) },
            decode: { try JSONDecoder().decode([SyntheticInvite].self, from: $0) },
            protectedDataAvailable: { true },
            activeAccount: { active.withLock { $0 } },
            isSignedIn: { signedIn.withLock { $0 } },
            accept: { invite in attempts.append("\(active.withLock { $0 } ?? "nil"):\(invite.id)") },
            report: { _ in }
        ))

        // 1. Invite arrives while signed out -> saved to unassigned PendingGroupInvites.
        await invitations.process(receiving: SyntheticInvite(id: "invite-1"))
        #expect(FileManager.default.fileExists(atPath: unassignedURL.path))
        #expect(attempts.values.isEmpty)

        // 2. prepareAccountScope calls switchAccount(to: "_A") BEFORE resumeAfterSignIn/process().
        active.withLock { $0 = "_A" }
        await invitations.switchAccount(to: "_A")
        #expect(!FileManager.default.fileExists(atPath: unassignedURL.path))
        #expect(FileManager.default.fileExists(atPath: accountAURL.path))

        // 3. Sign-in finishes and process() accepts the adopted invite for "_A".
        signedIn.withLock { $0 = true }
        await invitations.process()
        #expect(attempts.values == ["_A:invite-1"])
        #expect(!FileManager.default.fileExists(atPath: accountAURL.path))

        // 4. Switching to Account B (even after cold restart with a fresh queue) never claims Account A's invite.
        active.withLock { $0 = "_B" }
        await invitations.switchAccount(to: "_B")
        await invitations.process()
        #expect(attempts.values == ["_A:invite-1"])
    }
}

@Suite("Group editor save ordering", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct GroupEditorSaveOrderingTests {
    private func present(_ editor: GroupEditorViewController) async throws -> (UIWindow, UIViewController) {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let host = UIViewController()
        window.rootViewController = host
        window.isHidden = false
        host.present(UINavigationController(rootViewController: editor), animated: false)
        try await wait { host.presentedViewController != nil }
        editor.loadViewIfNeeded()
        window.layoutIfNeeded()
        let field = try #require(editor.view.descendant(UITextField.self, label: L10n.titleGroupName))
        field.text = "Hikers"
        field.sendActions(for: .editingChanged)
        return (window, host)
    }

    private func wait(_ condition: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(5)
        while !condition(), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    private func tapSave(_ editor: GroupEditorViewController) throws {
        let item = try #require(editor.navigationItem.rightBarButtonItem)
        #expect(item.isEnabled)
        let action = try #require(item.action)
        UIApplication.shared.sendAction(action, to: item.target, from: item, for: nil)
    }

    @Test("Pairing starts only after the group save returns")
    func createdAfterSave() async throws {
        let log = EventLog()
        let (release, releaseContinuation) = AsyncStream<Void>.makeStream()
        let saved = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "saved"))
        let editor = GroupEditorViewController { log.events.append("created:\($0.recordID.recordName)") }
        editor.saveGroup = { recordID, name, _ in
            log.events.append("save:\(name):\(recordID == nil)")
            for await _ in release { break }
            log.events.append("saved")
            return saved
        }
        let (window, _) = try await present(editor)
        defer { window.isHidden = true }
        try tapSave(editor)
        try await wait { !log.events.isEmpty }
        try await Task.sleep(for: .milliseconds(200))
        #expect(log.events == ["save:Hikers:true"])
        releaseContinuation.yield()
        try await wait { log.events.count == 3 }
        #expect(log.events == ["save:Hikers:true", "saved", "created:saved"])
    }

    @Test("A failed save never starts pairing")
    func failedSaveSkipsPairing() async throws {
        let log = EventLog()
        let editor = GroupEditorViewController { _ in log.events.append("created") }
        editor.saveGroup = { _, _, _ in
            log.events.append("save")
            throw CKError(.networkUnavailable)
        }
        let (window, _) = try await present(editor)
        defer { window.isHidden = true }
        try tapSave(editor)
        try await wait { editor.presentedViewController is UIAlertController }
        #expect(editor.presentedViewController is UIAlertController)
        try await Task.sleep(for: .milliseconds(200))
        #expect(log.events == ["save"])
    }
}
