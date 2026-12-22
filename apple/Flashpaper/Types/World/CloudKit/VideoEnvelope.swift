// VideoEnvelope.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CryptoKit
import Foundation

/// One immutable video in the group's zone. Only the small key packets grow with the group.
nonisolated struct VideoEnvelope: Sendable {
    static let version = 1
    static let maximumMovieBytes = 64 * 1024 * 1024
    static let retentionTTLSeconds: TimeInterval = 30 * 86_400
    static let routingKeys = [MessageKey.videoManifest, .manifestSignature, .videoReference].map(\.rawValue)
    private static let domain = Data("Flashpaper/video-manifest/v1".utf8)
    private static let wrapper = PublicKeyCryptography(protocolSalt: Data("Flashpaper/video-key/v1".utf8))

    private struct KeyMaterial: Codable {
        let key: Data
        let receiptID: UUID
        var receiptName: String { "receipt-" + receiptID.uuidString }
    }

    private struct Packet: Codable {
        let wrapped: SealedMessage
        let receiptHash: Data
    }

    private struct Manifest: Codable {
        let version: Int
        let group: String
        let senderSigningKey: Data
        let notification: String
        let ciphertextHash: Data
        let packets: [String: Packet]
        var aadBound: Bool? = nil
    }

    private let manifest: Manifest
    private let record: CKRecord
    private let signer: Curve25519.Signing.PublicKey

    static func isValidReceiptName(_ name: String) -> Bool {
        guard name.hasPrefix("receipt-"), name.utf8.count == 44 else { return false }
        let value = String(name.dropFirst(8))
        guard let id = UUID(uuidString: value) else { return false }
        return id.uuidString.caseInsensitiveCompare(value) == .orderedSame
    }

    private static func digest(_ data: Data) -> Data {
        Data(SHA256.hash(data: data))
    }

    // Naming the record by the signed manifest prevents replacement with a shorter recipient list.
    private static func recordName(for manifest: Data) -> String {
        "video-" + digest(manifest).map { String(format: "%02x", $0) }.joined()
    }

    static func seal(_ movie: Data, in group: CKRecord,
                     recipients: [String: Curve25519.KeyAgreement.PublicKey],
                     signedBy sender: Curve25519.Signing.PrivateKey,
                     notification: String,
                     bindContext: Bool = true) throws -> CKRecord {
        guard !recipients.isEmpty else { throw CloudKitSyncError.noRecipientsInGroup }
        guard !movie.isEmpty else { throw CocoaError(.fileReadCorruptFile) }
        guard movie.count <= maximumMovieBytes else { throw CocoaError(.fileReadTooLarge) }
        let key = SymmetricKey(size: .bits256)
        let aad = bindContext ? (Self.domain + Data(group.recordID.recordName.utf8)) : Data()
        let ciphertext = try (aad.isEmpty
            ? ChaChaPoly.seal(movie, using: key).combined
            : ChaChaPoly.seal(movie, using: key, authenticating: aad).combined)
        // C0224 (accepted): v1 manifests and key material are binary plist on both platforms; Apple has
        // always written binary plist. Android keeps a JSON decode only as a read fallback for envelopes
        // sealed by its earlier builds. Older Android builds that read JSON only cannot open new envelopes;
        // that is intentionally unsupported (users update), with no capability flag or version bump.
        let encoder = PropertyListEncoder()
        encoder.outputFormat = .binary
        let packets = try recipients.mapValues { recipient in
            // The receipt name is a random capability, revealed only inside this recipient's packet.
            let material = KeyMaterial(key: key.withUnsafeBytes { Data($0) }, receiptID: UUID())
            let wrapped = try wrapper.encrypt(encoder.encode(material), to: recipient, signedBy: sender,
                                              authenticating: aad)
            return Packet(wrapped: wrapped, receiptHash: digest(Data(material.receiptName.utf8)))
        }
        let manifest = Manifest(version: version, group: group.recordID.recordName,
                                senderSigningKey: sender.publicKey.rawRepresentation,
                                notification: notification, ciphertextHash: digest(ciphertext),
                                packets: packets, aadBound: bindContext ? true : nil)
        let bytes = try encoder.encode(manifest)
        let id = CKRecord.ID(recordName: recordName(for: bytes), zoneID: group.recordID.zoneID)
        let record = CKRecord(recordType: .videoEnvelope, recordID: id)
        record.setParent(group)
        record[MessageKey.videoManifest] = bytes
        record[MessageKey.manifestSignature] = try sender.signature(for: domain + bytes)
        let url = URL.randomEncryptedOutboxSaveURL(with: .dat)
        try ciphertext.write(to: url, options: .atomic)
        record[MessageKey.ciphertext] = CKAsset(fileURL: url)
        return record
    }

    /// Verify the original recipient snapshot even when scanning headers without downloading assets.
    /// When `expectedSigners` is supplied (required on receive), rejects any manifest signed by another key.
    init(_ record: CKRecord, expectedSigners: [Curve25519.Signing.PublicKey]? = nil) throws {
        guard record.recordType == .videoEnvelope,
              let bytes = record[MessageKey.videoManifest] as? Data,
              record.recordID.recordName == Self.recordName(for: bytes),
              let signature = record[MessageKey.manifestSignature] as? Data else {
            throw PublicKeyCryptography.DecryptionErrors.authenticationError
        }
        let manifest = try PropertyListDecoder().decode(Manifest.self, from: bytes)
        let signer = try Curve25519.Signing.PublicKey(rawRepresentation: manifest.senderSigningKey)
        if let expectedSigners {
            guard expectedSigners.contains(where: { $0.rawRepresentation == signer.rawRepresentation }) else {
                throw PublicKeyCryptography.DecryptionErrors.authenticationError
            }
        }
        guard manifest.version == Self.version,
              manifest.group == record.parent?.recordID.recordName,
              !manifest.packets.isEmpty,
              Set(manifest.packets.values.map(\.receiptHash)).count == manifest.packets.count,
              signer.isValidSignature(signature, for: Self.domain + bytes) else {
            throw PublicKeyCryptography.DecryptionErrors.authenticationError
        }
        self.manifest = manifest
        self.record = record
        self.signer = signer
    }

    init(_ record: CKRecord, expectedSigner: Curve25519.Signing.PublicKey) throws {
        try self.init(record, expectedSigners: [expectedSigner])
    }

    var notification: String { manifest.notification }

    func processedID(for recipient: String) -> String {
        "\(recipient)/\(record.recordID.recordName)"
    }

    private func unwrapKeyMaterial(for recipient: String,
                                   using privateKeys: [Curve25519.KeyAgreement.PrivateKey]) throws -> KeyMaterial {
        guard let packet = manifest.packets[recipient], !privateKeys.isEmpty else {
            throw PublicKeyCryptography.DecryptionErrors.authenticationError
        }
        let aad = manifest.aadBound == true ? (Self.domain + Data(manifest.group.utf8)) : Data()
        var unwrappedBytes: Data?
        var lastError: Error = PublicKeyCryptography.DecryptionErrors.authenticationError
        for key in privateKeys {
            do {
                unwrappedBytes = try Self.wrapper.decrypt(packet.wrapped, using: key, from: signer, authenticating: aad)
                break
            } catch {
                lastError = error
            }
        }
        guard let bytes = unwrappedBytes else { throw lastError }
        let material = try PropertyListDecoder().decode(KeyMaterial.self, from: bytes)
        guard material.key.count == 32, Self.digest(Data(material.receiptName.utf8)) == packet.receiptHash else {
            throw PublicKeyCryptography.DecryptionErrors.authenticationError
        }
        return material
    }

    /// Confirms that one of `privateKeys` can unwrap `recipient`'s key packet from the already-fetched
    /// manifest header before downloading up to 64 MiB of ciphertext.
    func canUnwrap(for recipient: String, using privateKeys: [Curve25519.KeyAgreement.PrivateKey]) -> Bool {
        (try? unwrapKeyMaterial(for: recipient, using: privateKeys)) != nil
    }

    /// A retry unwraps only the small packet. A new delivery must authenticate and atomically
    /// persist the full movie before the receipt can leave the device.
    /// Supports passing `[currentKey, legacyKey]` during graceful key rotation.
    func receive(for recipient: String, using privateKeys: [Curve25519.KeyAgreement.PrivateKey],
                 processed: Set<String>, destination: URL? = nil) throws -> (receipt: CKRecord, outputURL: URL?) {
        let material = try unwrapKeyMaterial(for: recipient, using: privateKeys)
        let aad = manifest.aadBound == true ? (Self.domain + Data(manifest.group.utf8)) : Data()
        var writtenURL: URL?
        if !processed.contains(processedID(for: recipient)) {
            guard let url = (record[MessageKey.ciphertext] as? CKAsset)?.fileURL,
                  let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                  (28...Self.maximumMovieBytes + 28).contains(size) else {
                throw PublicKeyCryptography.DecryptionErrors.invalidCiphertext
            }
            let ciphertext = try CKContainer.readAssetData(at: url, maximumBytes: Self.maximumMovieBytes + 28)
            guard Self.digest(ciphertext) == manifest.ciphertextHash else {
                throw PublicKeyCryptography.DecryptionErrors.authenticationError
            }
            // Accepted asymmetry (C0139): CryptoKit has no streaming AEAD, so iOS opens the whole box in
            // memory while Android streams to disk. Recordings are capped at 10 s (MovieRecording.maximumDuration,
            // about 6 MB), and maximumMovieBytes (64 MiB) still bounds a malicious envelope. Streaming here
            // would need a chunked v2 envelope format.
            let box = try ChaChaPoly.SealedBox(combined: ciphertext)
            let symKey = SymmetricKey(data: material.key)
            let movie = try (aad.isEmpty
                ? ChaChaPoly.open(box, using: symKey)
                : ChaChaPoly.open(box, using: symKey, authenticating: aad))
            guard movie.count <= Self.maximumMovieBytes else {
                throw PublicKeyCryptography.DecryptionErrors.invalidCiphertext
            }
            let output = destination ?? URL.inboxSaveURL(
                deduplicationID: processedID(for: recipient), fileExtension: .mov, date: record.creationDate ?? Date()
            )
            try movie.write(to: output, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            MovieSender.attach(record.creatorUserRecordID?.recordName, to: output)
            writtenURL = output
        }
        let id = CKRecord.ID(recordName: material.receiptName, zoneID: record.recordID.zoneID)
        let receipt = CKRecord(recordType: .videoReceipt, recordID: id)
        receipt.setParent(record)
        receipt[MessageKey.videoReference] = CKRecord.Reference(recordID: record.recordID, action: .deleteSelf)
        return (receipt, writtenURL)
    }

    func receive(for recipient: String, using privateKey: Curve25519.KeyAgreement.PrivateKey,
                 processed: Set<String>, destination: URL? = nil) throws -> (receipt: CKRecord, outputURL: URL?) {
        try receive(for: recipient, using: [privateKey], processed: processed, destination: destination)
    }

    struct InboxPlan: Sendable {
        var downloads = [CKRecord.ID]()
        var downloadHeaders = [CKRecord]()
        var receiptRetries = [CKRecord]()
        var completed = [CKRecord.ID]()
    }

    /// Each device writes an independent, idempotent receipt. Delete only when a zone scan
    /// contains every distinct proof for this specific video (pruning departed members when the
    /// owner supplies the authoritative active participant set, or after the retention TTL expires).
    static func plan(headers: [CKRecord],
                     recipient: String,
                     processed: Set<String>,
                     activeMembersByGroup: [CKRecord.ID: Set<String>]? = nil,
                     now: Date? = nil,
                     retentionTTL: TimeInterval = retentionTTLSeconds) -> InboxPlan {
        var proofs = [CKRecord.ID: Set<Data>]()
        for receipt in headers where receipt.recordType == .videoReceipt {
            guard let video = receipt[MessageKey.videoReference] as? CKRecord.Reference,
                  video.action == .deleteSelf, receipt.parent?.recordID == video.recordID,
                  receipt.recordID.zoneID == video.recordID.zoneID,
                  isValidReceiptName(receipt.recordID.recordName) else { continue }
            proofs[video.recordID, default: []].insert(digest(Data(receipt.recordID.recordName.utf8)))
        }
        var plan = InboxPlan()
        for record in headers where record.recordType == .videoEnvelope {
            guard let envelope = try? VideoEnvelope(record) else { continue }
            if let now, let created = record.creationDate,
               WallClock.elapsed(since: created.timeIntervalSince1970, now: now.timeIntervalSince1970) >= retentionTTL {
                plan.completed.append(record.recordID)
                continue
            }
            let packets = envelope.manifest.packets
            let delivered = proofs[record.recordID] ?? []
            let requiredPackets: [Packet]
            if let activeMembersByGroup,
               let groupID = record.parent?.recordID,
               let activeMembers = activeMembersByGroup[groupID] {
                requiredPackets = packets.filter {
                    // The member list leaves out the viewer, who still has to download their own copy.
                    $0.key == recipient || activeMembers.contains($0.key)
                }.map(\.value)
            } else {
                requiredPackets = Array(packets.values)
            }
            if requiredPackets.allSatisfy({ delivered.contains($0.receiptHash) }) {
                plan.completed.append(record.recordID)
            } else if let packet = packets[recipient], !delivered.contains(packet.receiptHash) {
                if processed.contains(envelope.processedID(for: recipient)) {
                    plan.receiptRetries.append(record)
                } else {
                    plan.downloads.append(record.recordID)
                    plan.downloadHeaders.append(record)
                }
            }
        }
        return plan
    }
}
