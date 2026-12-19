// VideoEnvelopeTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CryptoKit
import Darwin
import Foundation
import Testing
@testable import Flashpaper

@Suite("Group video envelopes", .timeLimit(.minutes(2)))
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

    private func memoryHighWater() -> UInt64 {
        var info = mach_task_basic_info()
        var count = mach_msg_type_number_t(MemoryLayout<mach_task_basic_info>.size / MemoryLayout<integer_t>.size)
        let status = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(MACH_TASK_BASIC_INFO), $0, &count)
            }
        }
        return status == KERN_SUCCESS ? info.resident_size_max : 0
    }

    @Test("A maximum-size movie has bounded peak memory and exact receipt identifiers")
    func maximumMovieMemoryAndReceiptFormat() throws {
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
        let before = memoryHighWater()
        let (receipt, written) = try envelope.receive(for: "alice", using: alice, processed: [], destination: output)
        let peakGrowth = memoryHighWater() - before
        #expect(peakGrowth < 320 * 1024 * 1024)
        #expect(written == output)
        #expect(try output.resourceValues(forKeys: [.fileSizeKey]).fileSize == maximum.count)
        #expect(VideoEnvelope.isValidReceiptName(receipt.recordID.recordName))
        #expect(VideoEnvelope.isValidReceiptName(receipt.recordID.recordName.lowercased()))
        #expect(!VideoEnvelope.isValidReceiptName("receipt-not-a-uuid"))
        #expect(!VideoEnvelope.isValidReceiptName(receipt.recordID.recordName + "0"))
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

    @Test("Manual and scheduled flushes cannot remove protected movies or receipts")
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
