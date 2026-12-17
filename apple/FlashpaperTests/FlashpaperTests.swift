// FlashpaperTests.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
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
        let photo = try await PhotoCompositor.prepare(data, watermark: ink, group: "Friends",
                                                      sensors: CaptureSensors(activity: .cycling), at: url)
        let thumbnail = await preview
        #expect(thumbnail?.size == CGSize(width: 672, height: 896))
        #expect(try Data(contentsOf: url) == photo)
        #expect(UIImage(data: photo)?.size == CGSize(width: 900, height: 1200))
        #expect(photo.playbackMetadata?.group == "Friends")
        #expect(photo.playbackMetadata?.activity == .cycling)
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

@Suite("CloudKit Routing & Sync", .timeLimit(.minutes(2)))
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
}

@Suite("Playback cards", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct PlaybackCardTests {
    private let size = CGSize(width: 370, height: 660)

    @Test("The heart keeps the original movie and metadata after an immediate inbox swipe")
    @MainActor
    func savedMovie() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = SavedTapStore(directory: root.appending(path: "gallery", directoryHint: .isDirectory))
        #expect(try store.items().isEmpty)
        let url = root.appending(component: "0001-first.mov")
        let metadata = [AVMetadataItem].movieMetadata(group: "Friends", author: "Alex", address: nil, location: nil, date: Date())
        try await writeSyntheticPortraitMovie(to: url, metadata: metadata)
        let bytes = try Data(contentsOf: url)
        let tap = PlaybackViewController(messageURL: url, savedTaps: store)
        tap.loadViewIfNeeded()
        let heart = try #require(tap.view.descendant(UIButton.self, label: "Favorite"))
        heart.sendActions(for: .touchUpInside)
        #expect(heart.accessibilityLabel == "Remove from Saved Taps")
        #expect(tap.view.descendant(UIButton.self, label: "Save to Photos")?.isEnabled == true)
        #expect(try store.directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        try store.save(url)
        #expect(try store.items().count == 1)
        heart.sendActions(for: .touchUpInside)
        #expect(try store.items().isEmpty)
        #expect(try Data(contentsOf: url) == bytes)
        heart.sendActions(for: .touchUpInside)
        try FileManager.default.removeItem(at: url)
        let reopened = SavedTapStore(directory: store.directory)
        let saved = try #require(try reopened.items().first)
        #expect(try Data(contentsOf: saved) == bytes)
        let asset = AVURLAsset(url: saved)
        let received = try await asset.load(.metadata).loadPlaybackMetadata()
        #expect(received.author == "Alex")
        #expect(received.group == "Friends")
        #expect(try await asset.load(.isPlayable))
        try reopened.remove(saved)
        #expect(try reopened.items().isEmpty)
    }

    @Test("Edit selects only the open Saved Taps tab and Done clears the selection")
    @MainActor
    func savedGalleryEditing() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = SavedTapStore(directory: root.appending(path: "gallery", directoryHint: .isDirectory))
        let video = root.appending(component: "0001.mov")
        try await writeSyntheticPortraitMovie(to: video, metadata: [])
        try store.save(video)
        let image = try #require(makeSolidImage(size: size, color: .systemMint).pngData())
        let photos = ["0002.png", "0003.png"].map { root.appending(component: $0) }
        for photo in photos {
            try image.write(to: photo)
            try store.save(photo)
        }

        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let gallery = SavedTapsViewController(store: store)
        let nav = UINavigationController(rootViewController: gallery)
        window.rootViewController = nav
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        let grid = try #require(gallery.collectionView)
        let types = try #require(gallery.navigationItem.titleView as? UISegmentedControl)
        #expect(gallery.navigationItem.rightBarButtonItem === gallery.editButtonItem)
        #expect(grid.numberOfItems(inSection: 0) == 1)
        types.selectedSegmentIndex = 1
        types.sendActions(for: .valueChanged)
        #expect(grid.numberOfItems(inSection: 0) == 2)
        let first = IndexPath(item: 0, section: 0)
        #expect(gallery.collectionView(grid, contextMenuConfigurationForItemsAt: [first], point: .zero) != nil)
        gallery.setEditing(true, animated: false)
        #expect(grid.isEditing && grid.allowsMultipleSelectionDuringEditing)
        #expect(gallery.navigationItem.titleView == nil && !nav.isToolbarHidden)
        #expect(gallery.collectionView(grid, contextMenuConfigurationForItemsAt: [first], point: .zero) == nil)
        let all = try #require(gallery.toolbarItems?.first)
        let trash = try #require(gallery.toolbarItems?.last)
        #expect(!trash.isEnabled)
        grid.selectItem(at: first, animated: false, scrollPosition: [])
        gallery.collectionView(grid, didSelectItemAt: first)
        #expect(gallery.presentedViewController == nil && trash.isEnabled)
        #expect(grid.indexPathsForSelectedItems == [first])
        let action = try #require(all.action)
        UIApplication.shared.sendAction(action, to: all.target, from: all, for: nil)
        #expect(grid.indexPathsForSelectedItems?.count == 2 && all.title == "Deselect All")
        UIApplication.shared.sendAction(action, to: all.target, from: all, for: nil)
        #expect(grid.indexPathsForSelectedItems?.isEmpty == true && !trash.isEnabled)
        UIApplication.shared.sendAction(action, to: all.target, from: all, for: nil)
        gallery.setEditing(false, animated: false)
        #expect(grid.indexPathsForSelectedItems?.isEmpty == true && nav.isToolbarHidden)
        #expect(gallery.navigationItem.titleView === types)
        #expect(try store.items().count == 3)

        gallery.setEditing(true, animated: false)
        await gallery.deleteTaps(photos)
        #expect(!gallery.isEditing && nav.isToolbarHidden)
        #expect(gallery.navigationItem.titleView == nil && grid.numberOfItems(inSection: 0) == 1)
        #expect(store.contains(video))
        for photo in photos {
            #expect(!store.contains(photo))
            #expect(try Data(contentsOf: photo) == image)
        }
        await gallery.deleteTaps([video])
        #expect(try store.items().isEmpty)
        #expect(gallery.contentUnavailableConfiguration != nil && gallery.navigationItem.rightBarButtonItem == nil)
        #expect(FileManager.default.fileExists(atPath: video.path))
    }

    @Test("Gallery playback moves in both directions without consuming saved taps")
    @MainActor
    func savedPages() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = SavedTapStore(directory: root.appending(path: "gallery", directoryHint: .isDirectory))
        let first = root.appending(component: "0001-first.mov")
        let second = root.appending(component: "0002-second.mov")
        try await writeSyntheticPortraitMovie(to: first, metadata: [])
        try FileManager.default.copyItem(at: first, to: second)
        try store.save(first)
        try store.save(second)
        let items = try store.items()
        #expect(items.map(\.lastPathComponent) == [second.lastPathComponent, first.lastPathComponent])
        let pager = SavedTapPager(items: items, startingAt: 1, store: store)
        #expect(pager.navigationOrientation == .vertical)
        let current = try #require(pager.viewControllers?.first as? PlaybackViewController)
        #expect(current.messageURL == items[1])
        #expect(current.view.descendant(UIButton.self, label: "Remove from Saved Taps") != nil)
        #expect(current.view.descendant(UIButton.self, label: "Save to Photos") != nil)
        #expect(current.view.descendant(PlaybackCardStack.self) == nil)
        #expect(pager.pageViewController(pager, viewControllerAfter: current) == nil)
        let previous = try #require(pager.pageViewController(pager, viewControllerBefore: current) as? PlaybackViewController)
        #expect(previous.messageURL == items[0])
        #expect(pager.pageViewController(pager, viewControllerBefore: previous) == nil)
        let next = pager.pageViewController(pager, viewControllerAfter: previous) as? PlaybackViewController
        #expect(next?.messageURL == items[1])
        current.dismissAction()
        #expect(try store.items() == items)
    }

    @Test("New arrivals join the end of the active movie queue without replacing the player or preview")
    @MainActor
    func livePlayback() async throws {
        let files = (0 ..< 4).map { _ in URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov") }
        defer { for url in files { try? FileManager.default.removeItem(at: url) } }
        try await writeSyntheticPortraitMovie(to: files[0], metadata: [])
        for url in files.dropFirst() { try FileManager.default.copyItem(at: files[0], to: url) }
        let deck = PlaybackNavigationController()
        deck.enqueue([files[0]])
        let first = try #require(deck.topViewController as? PlaybackViewController)
        first.loadViewIfNeeded()
        let player = try #require(first.looper)
        #expect(deck.preview == nil)
        deck.enqueue([files[2], files[1], files[0]])
        let second = try #require(deck.preview)
        #expect(second.messageURL == files[1])
        deck.enqueue([files[2], files[3], files[1], files[0], files[3]])
        #expect(deck.topViewController === first)
        #expect(first.looper === player)
        #expect(deck.preview === second)
        for expected in files.dropFirst() {
            #expect(deck.advance())
            #expect((deck.topViewController as? PlaybackViewController)?.messageURL == expected)
            deck.enqueue(files)
        }
        #expect(!deck.advance())
    }

    @Test("Back dissolves the whole stack once, silences playback, and leaves queued taps unread")
    @MainActor
    func backToCamera() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = UIViewController()
        window.rootViewController = camera
        window.isHidden = false
        let previous = Current.presentViewContollersSubject.value
        Current.presentViewContollersSubject.send(.none)
        defer {
            window.isHidden = true
            Current.presentViewContollersSubject.send(previous)
        }
        let files = (0 ..< 3).map { _ in URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov") }
        defer { for url in files { try? FileManager.default.removeItem(at: url) } }
        try await writeSyntheticPortraitMovie(to: files[0], metadata: [])
        for url in files.dropFirst() { try FileManager.default.copyItem(at: files[0], to: url) }

        let deck = PlaybackNavigationController()
        deck.modalPresentationStyle = .overCurrentContext
        deck.isNavigationBarHidden = true
        deck.enqueue([files[1], files[0]]) // Inbox snapshots arrive newest first.
        camera.present(deck, animated: false)
        defer { camera.dismiss(animated: false) }
        let tap = try #require(deck.topViewController as? PlaybackViewController)
        try #require(tap.messageURL == files[0])
        let stack = try #require(tap.view.descendant(PlaybackCardStack.self))
        let back = try #require(stack.descendant(UIButton.self, label: "Back to camera"))
        #expect(back.configuration?.image == UIImage(systemName: "chevron.backward"))
        try await Task.sleep(for: .milliseconds(300))
        back.sendActions(for: .touchUpInside)
        back.sendActions(for: .touchUpInside)
        deck.enqueue([files[2]])
        #expect(deck.isReturningToCamera && !stack.isUserInteractionEnabled)
        #expect(tap.looper?.isPaused == true)
        #expect(!deck.advance())
        #expect(deck.topViewController === tap)
        #expect(deck.preview?.messageURL == files[1])
        // Navigation and the card dissolve can finish on different main-actor turns.
        let deadline = ContinuousClock.now + .seconds(10)
        while (Current.presentViewContollersSubject.value != .camera || (!stack.isHidden && stack.alpha != 0)),
              ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(Current.presentViewContollersSubject.value == .camera)
        #expect(stack.isHidden || stack.alpha == 0)
        #expect(stack.layer.mask == nil)
        #expect(tap.view.layer.sublayers?.contains(where: { $0 is CAMetalLayer }) != true)
        #expect(!FileManager.default.fileExists(atPath: files[0].path))
        #expect(files.dropFirst().allSatisfy { FileManager.default.fileExists(atPath: $0.path) })
    }

    @Test("A preview arriving under a moving card leaves the gesture intact")
    @MainActor
    func arrivalDuringDrag() throws {
        let stack = PlaybackCardStack(frame: CGRect(origin: .zero, size: size))
        let visible = UIView()
        let incoming = UIView()
        stack.show(visible, over: nil)
        stack.track(CGPoint(x: -126, y: 25))
        let front = try #require(visible.superview)
        let moving = front.layer.transform
        #expect(!CATransform3DIsIdentity(moving))
        stack.setPreview(incoming)
        #expect(incoming.superview?.isHidden == false)
        #expect(CATransform3DEqualToTransform(moving, front.layer.transform))
    }

    @Test("A deliberate lift plucks once, then slide pulses grow until the threshold")
    func dragFeedback() {
        var feedback = PlaybackDragFeedback()
        let threshold = PlaybackFlick.distanceThreshold(in: size)
        var pulses: [CGFloat] = []
        for step in 0 ..< 4 {
            let distance = (CGFloat(step) + 0.5) * threshold / 4
            let time = TimeInterval(step)
            let cue = feedback.update(distance: distance, in: size, now: time)
            if step == 0 { #expect(cue == .pluck) }
            if case let .drag(strength) = cue { pulses.append(strength) }
            let held = feedback.update(distance: distance, in: size, now: time + 0.5)
            #expect(held == nil)
        }
        #expect(pulses.count == 3)
        #expect(zip(pulses, pulses.dropFirst()).allSatisfy { $0 < $1 })
        let cues = [1.01, 1.03, 0.99, 1.02, 0.6, 1.1].compactMap { (progress: CGFloat) in
            feedback.update(distance: threshold * progress, in: size, now: 5)
        }
        #expect(cues == [.threshold, .selection, .threshold])
    }

    @Test("Fast movement skips intermediate pulses without delaying the threshold")
    func rapidDragFeedback() {
        var feedback = PlaybackDragFeedback()
        let cues = [10, 65, 105, 140, 170].compactMap { distance in
            feedback.update(distance: CGFloat(distance), in: size, now: 0)
        }
        #expect(cues == [.pluck, .threshold])
    }

    @Test("Jitter stays quiet and dragging the card home by hand rearms pickup exactly once")
    func manualSnapBack() {
        var feedback = PlaybackDragFeedback()
        let cues = [0, 2, 5, 7, 15, 15, 4, 1, 0, 2, 7, 0].enumerated().compactMap { step, distance in
            feedback.update(distance: CGFloat(distance), in: size, now: Double(step) / 10)
        }
        #expect(cues == [.pluck, .settle, .pluck, .settle])
        #expect(!feedback.didMove)
    }

    @Test("The return impact follows the displayed card home, with no extra tap on interruption")
    @MainActor
    func snapBackFeedback() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIViewController()
        window.isHidden = false
        defer { window.isHidden = true }
        let stack = PlaybackCardStack(frame: CGRect(origin: .zero, size: size))
        let card = UIView()
        window.rootViewController?.view.addSubview(stack)
        stack.show(card, over: UIView())
        stack.layoutIfNeeded()
        let front = try #require(card.superview?.layer)
        var cues: [Haptics.Cue] = []
        var landingOffsets: [CGFloat] = []
        stack.onFeedback = { cue in
            cues.append(cue)
            if cue == .settle {
                let offset = front.presentation()?.transform.m42 ?? front.transform.m42
                landingOffsets.append(offset)
            }
        }
        stack.track(CGPoint(x: 0, y: -90))
        try await Task.sleep(for: .milliseconds(80))
        #expect(cues == [.pluck])
        stack.release(velocity: CGPoint(x: 0, y: 220))
        #expect(cues == [.pluck])
        // A busy simulator may resume the test before it delivers the next
        // display link callback. Check the actual landing, including its offset.
        let deadline = ContinuousClock.now + .seconds(10)
        while landingOffsets.isEmpty && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(16))
        }
        #expect(cues == [.pluck, .settle])
        let landing = try #require(landingOffsets.first)
        #expect(abs(landing) < 20)

        stack.track(CGPoint(x: 0, y: 72))
        stack.release(velocity: .zero)
        stack.track(CGPoint(x: 0, y: 60))
        try await Task.sleep(for: .milliseconds(450))
        #expect(cues == [.pluck, .settle, .pluck])
        stack.release(velocity: CGPoint(x: 0, y: 1000))
        try await Task.sleep(for: .milliseconds(550))
        #expect(cues == [.pluck, .settle, .pluck, .flick])
    }

    @Test("Playback fills the screen behind the bars and reveals a full-size tap during a drag")
    @MainActor
    func fullBleedPlayback() throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("jpg")
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        try #require(image.jpegData(compressionQuality: 1)).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }

        let controller = PlaybackViewController(messageURL: url)
        controller.additionalSafeAreaInsets = UIEdgeInsets(top: 110, left: 0, bottom: 90, right: 0)
        controller.view.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        controller.view.layoutIfNeeded()
        #expect(controller.view.descendant(CurrentSongView.self)?.isHidden == true)
        let stack = try #require(controller.view.subviews.compactMap { $0 as? PlaybackCardStack }.first)
        let card = UIView()
        let preview = UIView()
        stack.show(card, over: preview)
        #expect(card.convert(card.bounds, to: controller.view) == controller.view.bounds)
        #expect(card.superview?.layer.cornerRadius == 0)
        stack.track(CGPoint(x: -120, y: 30))
        #expect(preview.convert(preview.bounds, to: controller.view) == controller.view.bounds)
        #expect(preview.superview?.layer.cornerRadius == 0)
    }

    @Test("Legacy photos ignore song info and omit it when saved", arguments: ["public.jpeg", "public.heic"])
    @MainActor
    func legacyPhoto(_ type: String) throws {
        let fields = ["group": "Weekend", "author": "Jane", "songTitle": "Title", "songArtist": "Artist",
                      "songId": "12345", "songCoverArt": "Y292ZXI="]
        let comment = try JSONEncoder().encode(fields).base64EncodedString()
        let metadata = [kCGImagePropertyExifDictionary: [kCGImagePropertyExifUserComment: comment]]
        let image = makeSolidImage(size: CGSize(width: 64, height: 64), color: .blue)
        let bytes = NSMutableData()
        let dest = try #require(CGImageDestinationCreateWithData(bytes, type as CFString, 1, nil))
        CGImageDestinationAddImage(dest, try #require(image.cgImage), metadata as CFDictionary)
        try #require(CGImageDestinationFinalize(dest))
        let photo = bytes as Data
        #expect(photo.playbackMetadata?.group == "Weekend")
        #expect(photo.playbackMetadata?.title == nil)
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try photo.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let controller = PlaybackViewController(messageURL: url)
        controller.loadViewIfNeeded()
        #expect(controller.view.descendant(CurrentSongView.self)?.isHidden == true)

        let saved = try photo.removingLegacyPhotoMusic()
        let source = try #require(CGImageSourceCreateWithData(saved as CFData, nil))
        let props = try #require(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any])
        let exif = try #require(props[kCGImagePropertyExifDictionary as String] as? [String: Any])
        let clean = try #require(exif[kCGImagePropertyExifUserComment as String] as? String)
        let data = try #require(Data(base64Encoded: clean))
        let result = try JSONDecoder().decode([String: String].self, from: data)
        #expect(result == ["group": "Weekend", "author": "Jane"])
    }

    @Test("The video row keeps music between Download and Favorite above a full-width footer",
          arguments: [false, true])
    @MainActor
    func songWithoutArtwork(gallery: Bool) async throws {
        let title = "A very long song title that needs to truncate"
        let music = MusicMetadataSnapshot(coverArtData: nil, title: title, artist: nil, songId: nil)
        // Encoding a movie on a busy simulator can outlast the "Just now" window.
        let recordedAt = Date(timeIntervalSince1970: 1_577_836_800)
        let metadata = [AVMetadataItem].movieMetadata(group: nil, author: nil, address: "Stale address",
                                                      location: nil, date: recordedAt, music: music)
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        try await writeSyntheticPortraitMovie(to: url, metadata: metadata)
        defer { try? FileManager.default.removeItem(at: url) }

        let controller = PlaybackViewController(messageURL: url, source: gallery ? .gallery : .inbox)
        controller.view.frame = CGRect(x: 0, y: 0, width: 320, height: 568)
        controller.view.layoutIfNeeded()
        let deadline = ContinuousClock.now + .seconds(15)
        let song = try #require(controller.view.descendant(CurrentSongView.self))
        while song.isHidden, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(!song.isHidden)
        #expect(song.accessibilityLabel == title)
        controller.view.layoutIfNeeded()
        let save = try #require(controller.view.descendant(UIButton.self, label: "Save to Photos"))
        let heart = try #require(controller.view.descendant(UIButton.self, label: "Favorite"))
        let location = try #require(controller.view.descendant(PlaybackLocationView.self))
        #expect(song.frame.minX == save.frame.maxX + 12)
        #expect(song.frame.maxX == heart.frame.minX - 12)
        #expect(song.frame.midX == controller.view.bounds.midX)
        #expect(song.frame.height == save.frame.height && song.frame.height == heart.frame.height)
        #expect(song.frame.midY == save.frame.midY && song.frame.midY == heart.frame.midY)
        #expect(location.frame.minX == save.frame.minX)
        #expect(location.frame.maxX == heart.frame.maxX)
        #expect(location.effect is UIGlassEffect)
        #expect(song.allTargets.count == 1)
        #expect(location.accessibilityLabel == recordedAt.formatted(.relative(presentation: .numeric, unitsStyle: .abbreviated)))
        #expect(controller.view.descendant(MKMapView.self) == nil)
        #expect(controller.view.descendant(MapViewOverlay.self) == nil)
        let mosaic = song.superview?.subviews.compactMap { $0 as? UIImageView }
            .first { $0.image === MapViewOverlay.privacyMosaic }
        if gallery {
            #expect(mosaic == nil)
            #expect(song.frame.maxY == location.frame.minY - 16)
        } else {
            let map = try #require(mosaic)
            #expect(map.layer.magnificationFilter == .nearest)
            #expect(song.frame.maxY == map.frame.minY - 16)
            #expect(map.frame.contains(location.frame))
        }
    }

    @Test("A sender pin uses the embedded portrait, never the song cover or the viewer's location",
          arguments: [true, false])
    @MainActor
    func senderMapPin(hasPortrait: Bool) async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let portrait = makeSolidImage(size: CGSize(width: 70, height: 42), color: .green)
        let album = makeSolidImage(size: CGSize(width: 42, height: 42), color: .red)
        let song = MusicMetadataSnapshot(coverArtData: album.pngData(), title: "Song", artist: "Artist", songId: nil)
        let metadata = [AVMetadataItem].movieMetadata(group: "Friends", author: "Alex", address: nil,
                                                      location: CLLocation(latitude: 37.8, longitude: -122.45),
                                                      date: Date(timeIntervalSince1970: 1_577_836_800),
                                                      avatarData: hasPortrait ? portrait.pngData() : nil, music: song)
        try await writeSyntheticPortraitMovie(to: url, metadata: metadata)
        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: 420, height: 912)
        controller.view.layoutIfNeeded()
        let deadline = ContinuousClock.now + .seconds(15)
        while controller.view.descendant(MKMapView.self) == nil, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let map = try #require(controller.view.descendant(MKMapView.self))
        controller.view.layoutIfNeeded()
        let songView = try #require(controller.view.descendant(CurrentSongView.self))
        #expect(songView.accessibilityLabel == "Song, Artist")
        #expect(songView.frame.maxY == map.convert(map.bounds, to: songView.superview).minY - 16)
        let link = try #require(songView.subviews.compactMap { $0 as? UIImageView }
            .first { $0.image == UIImage(systemName: "arrow.up.right") })
        #expect(link.bounds.width > 0 && link.bounds.width == link.intrinsicContentSize.width)
        let sender = try #require(map.annotations.compactMap { $0 as? MKPointAnnotation }.first)
        let marker = try #require(controller.mapView(map, viewFor: sender))
        #expect(controller.mapView(map, viewFor: map.userLocation) == nil)
        #expect(controller.view.descendant(UIButton.self, label: "Next tap") == nil)
        if hasPortrait {
            let pin = try #require(marker as? SenderPhotoPin)
            let image = try #require(pin.image)
            #expect(pin.accessibilityLabel == "Alex")
            #expect(pin.centerOffset.y == -image.size.height / 2)
            let ci = try #require(CIImage(image: image))
            let context = CIContext()
            func pixel(_ y: CGFloat) -> [UInt8] {
                var rgba = [UInt8](repeating: 0, count: 4)
                context.render(ci, toBitmap: &rgba, rowBytes: 4,
                               bounds: CGRect(x: ci.extent.midX, y: y * image.scale, width: 1, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
                return rgba
            }
            let center = pixel(30)
            #expect(center[1] > 220 && center[0] < 60)
            #expect(pixel(7)[3] == 255, "There should be no seam between the tip and portrait")
        } else {
            #expect((marker as? MKMarkerAnnotationView)?.markerTintColor == .systemYellow)
        }
    }

    @Test("The footer omits stale addresses and distances without a valid shared location")
    @MainActor
    func locationPrivacy() {
        let panel = PlaybackLocationView()
        var metadata = PlaybackMetadata(group: "Friends", author: "Alex", thumbnail: UIImage(), date: .now,
                                        location: CLLocation(latitude: 37.8, longitude: -122.45),
                                        address: "San Francisco, California, United States")
        panel.configure(playbackMetadata: metadata)
        #expect(panel.accessibilityLabel?.contains("San Francisco") == true)
        metadata.location = CLLocation(latitude: 100, longitude: 0)
        panel.configure(playbackMetadata: metadata)
        #expect(panel.accessibilityLabel == "Just now")
        metadata.location = nil
        panel.configure(playbackMetadata: metadata)
        #expect(panel.accessibilityLabel == "Just now")
        panel.configure(playbackMetadata: nil)
        #expect(panel.isHidden)
        #expect(panel.accessibilityLabel == nil)
    }

    @Test("Header, map and footer buttons line up on both edges", arguments: [320, 402, 420])
    @MainActor
    func playbackControlAlignment(width: Int) throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("jpg")
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        let photo = try #require(image.jpegData(compressionQuality: 1))
        let shared = try #require(photo.updateMetadata(group: "Test", author: "Alex",
                                                        address: "San Francisco, California, United States",
                                                        location: CLLocation(latitude: 37.8, longitude: -122.45),
                                                        date: .now))
        try shared.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: width, height: 800)
        controller.view.layoutIfNeeded()
        let root = try #require(controller.view)
        func frame(_ name: String) throws -> CGRect {
            let control = try #require(root.descendant(UIButton.self, label: name))
            return control.convert(control.bounds, to: root)
        }
        let close = try frame("Back to camera")
        #expect(root.descendant(UIButton.self, label: "Next tap") == nil)
        let dismiss = try #require(root.descendant(UIButton.self, label: "Back to camera"))
        #expect(dismiss.configuration?.image == UIImage(systemName: "flame.fill"))
        #expect(dismiss.accessibilityCustomActions?.contains { $0.name == "Next tap" } == true)
        #expect(close.size == CGSize(width: 48, height: 48))
        let save = try frame("Save to Photos")
        let heart = try frame("Favorite")
        let panel = try #require(root.descendant(PlaybackLocationView.self))
        let footer = panel.convert(panel.bounds, to: root)
        #expect(!panel.isHidden)
        #expect(panel.accessibilityLabel?.contains("San Francisco") == true)
        #expect(footer.midX == root.bounds.midX)
        #expect(footer.minX == save.minX && footer.maxX == heart.maxX)
        #expect(footer.height == save.height && footer.maxY == root.bounds.maxY - 8)
        #expect(save.midY == heart.midY && save.maxY == 0.66 * root.bounds.height - 16)
        #expect(save.midX == close.midX)
        #expect(root.descendant(CurrentSongView.self)?.isHidden == true)
        let layer = try frame("Show satellite map")
        let dimension = try frame("Show 3D map")
        let plus = try frame("Zoom in")
        let minus = try frame("Zoom out")
        let both = try frame("Show both locations")
        #expect(layer.midX == close.midX && dimension.midX == close.midX)
        #expect(heart.midX == CGFloat(width) - close.midX)
        #expect(plus.midX == heart.midX && minus.midX == heart.midX && both.midX == heart.midX)
        #expect(layer.midY == both.midY && dimension.midY == plus.midY)
        #expect(both.maxY < plus.minY && plus.maxY == minus.minY)
        #expect(heart.maxY < both.minY && minus.maxY < footer.minY)
        #expect(save.maxY < layer.minY && layer.maxY < dimension.minY && dimension.maxY < footer.minY)
        for control in [layer, dimension, plus, minus, both, heart] {
            #expect(control.size == close.size)
        }
    }

    @Test("Playback maps zoom in and out from street level and support live camera tilt")
    @MainActor
    func playbackMapZoom() throws {
        let url = URL.randomURL.appendingPathExtension("jpg")
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        let photo = try #require(image.jpegData(compressionQuality: 1))
        let sender = CLLocation(latitude: 37.8, longitude: -122.45)
        let shared = try #require(photo.updateMetadata(group: "Test", author: "Alex", address: "San Francisco",
                                                      location: sender, date: .now))
        try shared.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let oldTilt = Current.mapDimensionSubject.value
        let oldGroup = Current.mapAnnotationsSubject.value
        let oldLayer = Current.mapSatelliteSubject.value
        defer {
            Current.mapDimensionSubject.send(oldTilt)
            Current.mapAnnotationsSubject.send(oldGroup)
            Current.mapSatelliteSubject.send(oldLayer)
        }
        Current.mapDimensionSubject.send(.two)
        Current.mapAnnotationsSubject.send(.them)
        Current.mapSatelliteSubject.send(false)
        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        controller.view.layoutIfNeeded()
        let overlay = try #require(controller.view.descendant(MapViewOverlay.self))
        let map = try #require(controller.view.descendant(MKMapView.self))
        let zoomIn = try #require(overlay.descendant(UIButton.self, label: "Zoom in"))
        let zoomOut = try #require(overlay.descendant(UIButton.self, label: "Zoom out"))
        #expect(zoomIn.configuration?.image == UIImage(systemName: "plus"))
        #expect(zoomOut.configuration?.image == UIImage(systemName: "minus"))
        let ancestors = sequence(first: zoomIn as UIView, next: { $0.superview })
        let glass = try #require(ancestors.compactMap { $0 as? UIVisualEffectView }.first)
        #expect(glass.effect is UIGlassEffect)
        #expect(zoomOut.isDescendant(of: glass.contentView))
        #expect(glass.bounds.size == CGSize(width: 48, height: 96))
        let layer = try #require(overlay.descendant(UIButton.self, label: "Show satellite map"))
        let tilt = try #require(overlay.descendant(UIButton.self, label: "Show 3D map"))
        let both = try #require(overlay.descendant(UIButton.self, label: "Show both locations"))
        #expect(zoomIn.isEnabled && zoomOut.isEnabled)
        #expect(overlay.zoom.distance == 1000)
        let slider = try #require(overlay.descendant(UISlider.self, label: "Map angle"))
        #expect(slider.isHidden)
        tilt.sendActions(for: .touchUpInside)
        controller.view.layoutIfNeeded()
        #expect(!slider.isHidden && slider.isContinuous)
        #expect(tilt.accessibilityLabel == "Show 2D map")
        let track = slider.convert(slider.bounds, to: overlay)
        let button = tilt.convert(tilt.bounds, to: overlay)
        #expect(track.midX == button.midX && track.minY == button.maxY)
        #expect(track.width >= 44 && track.height > track.width)
        #expect(track.maxY < overlay.bounds.height - 56)
        let hit = try #require(overlay.hitTest(CGPoint(x: track.midX, y: track.midY), with: nil))
        #expect(hit === slider || hit.isDescendant(of: slider))
        let heading = map.camera.heading
        for angle: Float in [10, 25, 0, 30] {
            slider.value = angle
            slider.sendActions(for: .valueChanged)
            #expect(abs(map.camera.pitch - CGFloat(angle)) < 1)
            #expect(abs(map.camera.heading - heading) < 1)
            #expect(abs(map.camera.centerCoordinateDistance - 1000) < 5)
            #expect(slider.accessibilityValue == "\(Int(angle))°")
        }
        tilt.sendActions(for: .touchUpInside)
        #expect(slider.isHidden && map.camera.pitch == 0)
        #expect(tilt.accessibilityLabel == "Show 3D map")

        for direction in [zoomIn, zoomOut] {
            let inward = direction === zoomIn
            let reverse = inward ? zoomOut : zoomIn
            var steps = 0
            while direction.isEnabled && steps < 24 {
                let before = map.camera.centerCoordinateDistance
                direction.sendActions(for: .touchUpInside)
                let after = map.camera.centerCoordinateDistance
                #expect(inward ? after < before : after > before)
                steps += 1
                if !inward && steps == 3 {
                    #expect(zoomIn.accessibilityValue == "City")
                    #expect(overlay.zoom.distance == 15000 && zoomOut.isEnabled)
                }
                if direction.isEnabled {
                    #expect(abs(map.camera.centerCoordinate.latitude - sender.coordinate.latitude) < 0.001)
                    #expect(abs(map.camera.centerCoordinate.longitude - sender.coordinate.longitude) < 0.001)
                }
            }
            #expect(!direction.isEnabled && reverse.isEnabled)
            let limit = map.camera.centerCoordinateDistance
            #expect(inward ? limit < 50 : limit > 10_000_000)
            direction.sendActions(for: .touchUpInside)
            #expect(map.camera.centerCoordinateDistance == limit)
            for _ in 0 ..< steps {
                reverse.sendActions(for: .touchUpInside)
            }
            #expect(overlay.zoom.distance == 1000)
            #expect(zoomIn.isEnabled && zoomOut.isEnabled)
        }
        zoomOut.sendActions(for: .touchUpInside)
        #expect(overlay.zoom.distance == 2500)
        let next = MapViewOverlay()
        #expect(next.zoom.distance == 1000)
        layer.sendActions(for: .touchUpInside)
        #expect(map.mapType == .hybridFlyover)
        #expect(layer.accessibilityLabel == "Show street map")
        tilt.sendActions(for: .touchUpInside)
        #expect(map.mapType == .hybridFlyover)
        #expect(tilt.accessibilityLabel == "Show 2D map")
        #expect(abs(map.camera.pitch - 30) < 1)
        layer.sendActions(for: .touchUpInside)
        #expect(map.mapType == .mutedStandard)
        #expect(tilt.accessibilityLabel == "Show 2D map")
        both.sendActions(for: .touchUpInside)
        #expect(!zoomIn.isEnabled && !zoomOut.isEnabled && !tilt.isEnabled && slider.isHidden)
        zoomIn.sendActions(for: .touchUpInside)
        #expect(overlay.zoom.distance == 2500)
        #expect(both.accessibilityLabel == "Zoom to sender")
        both.sendActions(for: .touchUpInside)
        #expect(zoomIn.isEnabled && zoomOut.isEnabled && tilt.isEnabled && !slider.isHidden)
        zoomIn.sendActions(for: .touchUpInside)
        #expect(zoomOut.accessibilityValue == "Street")
        #expect(abs(map.camera.pitch - 30) < 1)
        slider.value = 60
        slider.sendActions(for: .valueChanged)
        let streetAngle = map.camera.pitch
        zoomOut.sendActions(for: .touchUpInside)
        #expect(abs(CGFloat(slider.value) - map.camera.pitch) < 1)
        zoomIn.sendActions(for: .touchUpInside)
        #expect(abs(map.camera.pitch - streetAngle) < 1)
    }

    @Test("Apple Music links use a positive catalog ID or an escaped title and artist search")
    func songDestinations() throws {
        let song = try #require(PlaybackSong(title: "  Midnight City ", artist: "M83", songID: "1674217008"))
        #expect(song.musicURL?.absoluteString == "https://music.apple.com/song/1674217008")
        for id in [nil, "0", "invalid/track", "-1"] as [String?] {
            let track = try #require(PlaybackSong(title: "A+B & C", artist: "X #2", songID: id))
            #expect(track.musicURL?.absoluteString == "https://music.apple.com/search?term=A%2BB%20%26%20C%20X%20%232")
        }
        #expect(PlaybackSong(title: "  ", artist: "M83", songID: nil) == nil)
    }

    private func project(_ p: CGPoint, through t: CATransform3D) -> CGPoint {
        let w = t.m14 * p.x + t.m24 * p.y + t.m44
        return CGPoint(x: (t.m11 * p.x + t.m21 * p.y + t.m41) / w,
                       y: (t.m12 * p.x + t.m22 * p.y + t.m42) / w)
    }

    @Test("The grabbed point stays under the finger as the card tilts in 3D")
    func gripTracking() {
        for grip in [CGPoint.zero, CGPoint(x: 85, y: -220), CGPoint(x: -96, y: 192)] {
            let motion = PlaybackCardMotion(size: size, grip: grip)
            #expect(CATransform3DIsIdentity(motion.drag(.zero)))
            for delta in [CGPoint(x: 150, y: 35), CGPoint(x: 0, y: -195), CGPoint(x: -60, y: 130)] {
                let pose = motion.drag(delta)
                let position = project(grip, through: pose)
                #expect(abs(position.x - grip.x - delta.x) < 0.001)
                #expect(abs(position.y - grip.y - delta.y) < 0.001)
                #expect(!CATransform3DIsAffine(pose))
            }
        }
    }

    @Test("Opposite grips spin in opposite directions for both horizontal and vertical swipes")
    func gripChangesRoll() {
        let right = CGPoint(x: 165, y: 0)
        let up = CGPoint(x: 0, y: -165)
        let top = PlaybackCardMotion(size: size, grip: CGPoint(x: 0, y: -120))
        let bottom = PlaybackCardMotion(size: size, grip: CGPoint(x: 0, y: 120))
        let left = PlaybackCardMotion(size: size, grip: CGPoint(x: -120, y: 0))
        let rightHand = PlaybackCardMotion(size: size, grip: CGPoint(x: 120, y: 0))
        #expect(top.drag(right).m12 > 0.1)
        #expect(bottom.drag(right).m12 < -0.1)
        #expect(left.drag(up).m21 < -0.1)
        #expect(rightHand.drag(up).m21 > 0.1)
        let end = PlaybackFlick.exitPoint(along: right, in: size)
        let slow = top.flight(to: end, speed: 0)
        let fast = top.flight(to: end, speed: 2200)
        #expect(abs(atan2(fast.m12, fast.m11)) > abs(atan2(slow.m12, slow.m11)))
    }

    @Test("Every rotated corner clears the screen even on a tall phone")
    func flightClearsScreen() {
        for viewport in [CGSize(width: 420, height: 912), CGSize(width: 1024, height: 768)] {
            let halfX = viewport.width / 2
            let halfY = viewport.height / 2
            let corners = [CGPoint(x: halfX, y: halfY), CGPoint(x: -halfX, y: halfY),
                           CGPoint(x: -halfX, y: -halfY), CGPoint(x: halfX, y: -halfY)]
            let motion = PlaybackCardMotion(size: viewport, grip: CGPoint(x: 60, y: -120))
            for angle in stride(from: 0.0, to: 2 * Double.pi, by: Double.pi / 8) {
                let direction = CGPoint(x: cos(angle), y: sin(angle))
                let destination = PlaybackFlick.exitPoint(along: direction, in: viewport)
                let pose = motion.flight(to: destination, speed: 2200)
                let points = corners.map { project($0, through: pose) }
                let clearsX = points.allSatisfy { $0.x > halfX } || points.allSatisfy { $0.x < -halfX }
                let clearsY = points.allSatisfy { $0.y > halfY } || points.allSatisfy { $0.y < -halfY }
                #expect(clearsX || clearsY)
            }
        }
    }

    @Test("A short drag or a pull back toward the center keeps the current tap")
    func returnsToCenter() {
        let short = PlaybackFlick(translation: CGPoint(x: 65, y: 20), velocity: .zero)
        let reverse = PlaybackFlick(translation: CGPoint(x: -190, y: 20), velocity: CGPoint(x: 500, y: 0))
        let jitter = PlaybackFlick(translation: CGPoint(x: 3, y: 5), velocity: CGPoint(x: 800, y: 900))
        #expect(short.destination(in: size) == nil)
        #expect(reverse.destination(in: size) == nil)
        #expect(jitter.destination(in: size) == nil)
    }

    @Test("Flicks carry momentum and long drags work equally in either axis")
    func directionalFlicks() throws {
        let quick = PlaybackFlick(translation: CGPoint(x: 31, y: 0), velocity: CGPoint(x: 950, y: -500))
        let destination = try #require(quick.destination(in: size))
        #expect(destination.x > size.width)
        #expect(destination.y < 0)
        for offset in [CGPoint(x: -180, y: 0), CGPoint(x: 0, y: -180), CGPoint(x: 0, y: 180)] {
            let drag = PlaybackFlick(translation: offset, velocity: .zero)
            let end = try #require(drag.destination(in: size))
            #expect(abs(end.x) > size.width || abs(end.y) > size.height)
            #expect(end.x * offset.x + end.y * offset.y > 0)
        }
    }

    @Test("Cancelling a drag preserves the card and repeated releases advance only once")
    @MainActor
    func cancelAndAdvance() async throws {
        let stack = PlaybackCardStack(frame: CGRect(origin: .zero, size: size))
        let card = UIView()
        stack.show(card, over: UIView())
        stack.layoutIfNeeded()
        var advances = 0
        var cues = [Haptics.Cue]()
        stack.onFeedback = { cues.append($0) }
        stack.onAdvance = { advances += 1 }
        stack.track(CGPoint(x: 210, y: 30))
        let movingLayer = try #require(card.superview?.layer)
        let position = project(.zero, through: movingLayer.transform)
        #expect(position == CGPoint(x: 210, y: 30))
        stack.release(velocity: .zero, cancelled: true)
        #expect(!stack.isAdvancing)
        #expect(CATransform3DIsIdentity(movingLayer.transform))
        #expect(advances == 0)
        #expect(!cues.contains(.flick))

        stack.track(CGPoint(x: -32, y: 0))
        stack.release(velocity: CGPoint(x: -1100, y: 0))
        stack.release(velocity: CGPoint(x: -1100, y: 0))
        #expect(stack.isAdvancing)
        let deadline = ContinuousClock.now + .seconds(10)
        while advances == 0, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(advances == 1)
        #expect(cues.filter { $0 == .flick }.count == 1)
    }
}

@Suite("Movie recording across camera changes", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct MovieRecordingTests {
    @Test("HEVC delivery budget preserves 1080p, frame rate and lower camera bitrates")
    func videoDeliveryBudget() throws {
        func settings(codec: AVVideoCodecType = .hevc, rate: Int = 7_651_584, fps: Int = 30) -> [String: Any] {
            CameraOrientationPolicy.portraitVideoSettings(from: [
                AVVideoCodecKey: codec, AVVideoWidthKey: 1920, AVVideoHeightKey: 1080,
                AVVideoCompressionPropertiesKey: [
                    AVVideoAverageBitRateKey: rate, AVVideoExpectedSourceFrameRateKey: fps,
                    AVVideoMaxKeyFrameIntervalKey: 30,
                ],
            ])
        }
        let adjusted = settings()
        let properties = try #require(adjusted[AVVideoCompressionPropertiesKey] as? [String: Int])
        #expect(adjusted[AVVideoWidthKey] as? Int == 1080)
        #expect(adjusted[AVVideoHeightKey] as? Int == 1920)
        #expect(properties[AVVideoAverageBitRateKey] == 5_000_000)
        #expect(properties[AVVideoExpectedSourceFrameRateKey] == 30)
        #expect(properties[AVVideoMaxKeyFrameIntervalKey] == 30)
        for (raw, expected) in [(settings(rate: 3_000_000), 3_000_000), (settings(fps: 60), 7_651_584),
                                (settings(codec: .h264), 7_651_584)] {
            let original = try #require(raw[AVVideoCompressionPropertiesKey] as? [String: Int])
            #expect(original[AVVideoAverageBitRateKey] == expected)
        }
    }

    // Capture supplies per-channel VBR settings on the iPhone Air and 17 Pro.
    private var deviceAudioSettings: [String: Any] {
        [
            AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: 1,
            AVEncoderBitRateStrategyKey: AVAudioBitRateStrategy_Variable,
            AVEncoderAudioQualityForVBRKey: 91, AVEncoderBitRatePerChannelKey: 96_000,
        ]
    }

    @Test("AAC uses exactly one bitrate key, preserving the device's VBR configuration")
    func musicEncoderSettings() {
        let adjusted = RecordingAudioSettings.highFidelityAudioSettings(from: deviceAudioSettings)
        #expect(adjusted[AVEncoderBitRateKey] == nil)
        #expect(adjusted[AVEncoderBitRatePerChannelKey] as? Int == 128_000)
        #expect(adjusted[AVEncoderBitRateStrategyKey] as? String == AVAudioBitRateStrategy_Variable)
        #expect(adjusted[AVEncoderAudioQualityForVBRKey] as? Int == 91)
        let pcm = RecordingAudioSettings.highFidelityAudioSettings(from: [AVFormatIDKey: kAudioFormatLinearPCM])
        #expect(pcm[AVEncoderBitRateKey] == nil)
    }

    @Test("The sent movie starts at touch-down and drains stabilized frames only through release")
    func pressToRelease() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let start = CMTime(value: 900, timescale: 30)
        func time(_ index: Int) -> CMTime { start + CMTime(value: Int64(index), timescale: 30) }
        let pressed = CapturePreroll(pressedAt: start)
        #if targetEnvironment(simulator)
        let codec = AVVideoCodecType.h264
        #else
        let codec = AVVideoCodecType.hevc
        #endif
        let lastFrame = Mutex<CIImage?>(nil)
        let movie = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: codec, AVVideoWidthKey: 1080, AVVideoHeightKey: 1920],
            audioSettings: deviceAudioSettings, metadata: [],
            onLastFrame: { frame in lastFrame.withLock { $0 = frame } }
        )
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)
        // Reuse one camera surface. Each frame has a distinct luminance to detect stale pixels.
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 1080, 1920, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                         cameraPixelAttributes, &storage) == kCVReturnSuccess)
        let shared = try #require(storage)
        for tick in -2 ... 30 {
            let index = tick - 3 // Video stabilization lags the microphone by 100 ms.
            if tick == 11 { try pressed.drain(into: movie) }
            if tick == 26 {
                movie.release(at: time(26))
                #expect(!movie.hasReachedRelease)
            }
            let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: time(tick))
            var fresh: CVPixelBuffer?
            if tick >= 11 {
                try #require(CVPixelBufferCreate(nil, 1080, 1920, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                                 cameraPixelAttributes, &fresh) == kCVReturnSuccess)
            }
            let pixels = fresh ?? shared
            CVPixelBufferLockBaseAddress(pixels, [])
            for plane in 0 ..< 2 {
                let bytes = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane)
                memset(CVPixelBufferGetBaseAddressOfPlane(pixels, plane), plane == 0 ? Int32(48 + index * 6) : 128, bytes)
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: time(index), decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                           formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            if tick < 11 {
                pressed.capture(sound, isVideo: false, rotation: 0)
                pressed.capture(frame, isVideo: true, rotation: 0)
            } else {
                try movie.append(sound, isVideo: false)
                try movie.append(frame, isVideo: true)
                try await Task.sleep(for: .milliseconds(33))
            }
        }
        #expect(movie.hasReachedRelease)
        let written = try await withCheckedThrowingContinuation { continuation in
            movie.finish { continuation.resume(with: $0) }
        }
        let ready = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: written), watermark: nil, metadata: [], music: nil)
        let asset = AVURLAsset(url: ready)
        let duration = try await asset.load(.duration)
        #expect(abs(duration.seconds - 26.0 / 30) < 0.01)
        let tracks = try await asset.loadTracks(withMediaType: .video)
        let track = try #require(tracks.first)
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
        ])
        let provider = reader.outputProvider(for: output)
        try reader.start()
        var values = [Int]()
        while let frame = try await provider.next() {
            let luma = try frame.withUnsafeSampleBuffer { sample -> Int in
                let pixels = try #require(sample.imageBuffer)
                CVPixelBufferLockBaseAddress(pixels, .readOnly)
                defer { CVPixelBufferUnlockBaseAddress(pixels, .readOnly) }
                let base = try #require(CVPixelBufferGetBaseAddressOfPlane(pixels, 0))
                return Int(base.load(as: UInt8.self))
            }
            values.append(luma)
        }
        #expect(values.count == 26)
        #expect(zip(values, values.dropFirst()).allSatisfy { $0 < $1 })
        #expect(abs((values.first ?? 0) - 48) <= 4)
        #expect(abs((values.last ?? 0) - 198) <= 4)
        // The flight uses frame 25, including the stabilizer drain but excluding frames after release.
        let still = try #require(lastFrame.withLock { $0 })
        let thumbnail = await CaptureStill.video(still).thumbnail()
        #expect(thumbnail?.size == CGSize(width: 504, height: 896))
        let buffer = try #require(still.pixelBuffer)
        CVPixelBufferLockBaseAddress(buffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let base = try #require(CVPixelBufferGetBaseAddressOfPlane(buffer, 0))
        #expect(base.load(as: UInt8.self) == 198)
    }

    @Test("A lens switch cuts the missing frames from both tracks, including release during the switch",
          arguments: [true, false])
    func lensGap(releaseDuringGap: Bool) async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let music = MusicMetadataSnapshot(coverArtData: nil, title: "Song", artist: "Artist", songId: "12345")
        let metadata = [AVMetadataItem].movieMetadata(group: "Group", author: "A", address: nil, location: nil,
                                                      date: Date(), music: music)
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: deviceAudioSettings,
            metadata: metadata
        )
        let frames = releaseDuringGap ? 12 : 24
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48000, channels: 1,
                                             interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)
        for index in 0 ..< frames {
            let timestamp = CMTime(value: Int64(index), timescale: 30)
            if !(8 ..< 15).contains(index) {
                var storage: CVPixelBuffer?
                // Exercise the recorder's fallback for buffers without IOSurface backing.
                let status = CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA, nil, &storage)
                try #require(status == kCVReturnSuccess)
                let pixels = try #require(storage)
                CVPixelBufferLockBaseAddress(pixels, [])
                if let base = CVPixelBufferGetBaseAddress(pixels) {
                    memset(base, index < 8 ? 0 : 255, CVPixelBufferGetBytesPerRow(pixels) * CVPixelBufferGetHeight(pixels))
                }
                CVPixelBufferUnlockBaseAddress(pixels, [])
                let format = try CMVideoFormatDescription(imageBuffer: pixels)
                let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                                presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
                let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true, formatDescription: format,
                                               sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
                try recorder.append(frame, isVideo: true)
                if index == 15 { try recorder.append(frame, isVideo: true) }
            }

            let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: timestamp)
            try recorder.append(sound, isVideo: false)
            try await Task.sleep(for: .milliseconds(8))
        }
        let writtenURL = try await withCheckedThrowingContinuation { continuation in
            recorder.finish { continuation.resume(with: $0) }
        }
        let asset = AVURLAsset(url: writtenURL)
        let videos = try await asset.loadTracks(withMediaType: .video)
        let audios = try await asset.loadTracks(withMediaType: .audio)
        #expect(videos.count == 1)
        #expect(audios.count == 1)
        let videoRange = try await #require(videos.first).load(.timeRange)
        let audioRange = try await #require(audios.first).load(.timeRange)
        let expected = Double(releaseDuringGap ? 8 : 17) / 30
        let duration = try await asset.load(.duration)
        #expect(abs(duration.seconds - expected) < 0.02)
        #expect(abs(videoRange.duration.seconds - expected) < 0.02)
        #expect(abs(audioRange.duration.seconds - expected) < 0.04)
        let parsed = try await asset.load(.metadata).loadPlaybackMetadata()
        #expect(parsed.group == "Group")
        #expect(parsed.title == "Song")
        #expect(parsed.artist == "Artist")
        #expect(parsed.songId == "12345")
        let unavailable = MusicClip(url: url.appendingPathExtension("missing"), start: 0)
        let fallback = try await VideoWatermarkCompositor.prepare(asset, watermark: nil, metadata: metadata, music: unavailable)
        #expect(fallback == url)
        let levels = try await audioLevels(in: AVURLAsset(url: fallback))
        #expect(levels.microphone > 4_000)
        #expect(levels.music < 500)
    }

    @Test("Releasing before the first video frame fails without sending an empty movie")
    func noFrames() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: nil, metadata: []
        )
        let result = await withCheckedContinuation { continuation in
            recorder.finish { continuation.resume(returning: $0) }
        }
        if case .success = result { Issue.record("An empty recording should fail") }
    }
}

@MainActor
private final class PreviewPlayer: NSObject, MusicPlaybackControlling {
    var nowPlayingItem: MPMediaItem? { nil }
    var playbackState = MPMusicPlaybackState.paused
    var currentPlaybackTime: TimeInterval = 63
    func play() { playbackState = .playing }
    func pause() { playbackState = .paused }
    func beginGeneratingPlaybackNotifications() {}
    func endGeneratingPlaybackNotifications() {}
}

@Suite("Inviting to Flashpaper", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct GroupInvitationTests {
    @MainActor @Test func phoneLinkSurvivesLaunchAndSignIn() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let now: Int64 = 1_800_000_000_123
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let offer = GroupSignal(action: .invite, group: UUID(), generation: now, title: "CONTENT", sentAt: now / 1000)
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: offer)
        let incoming = try #require(URL(string: PhoneGroupLink.app + link.bytes.pushBase64))
        #expect(SceneDelegate.queuePhoneLink([incoming], defaults: defaults))
        #expect(!SceneDelegate.queuePhoneLink([URL(string: "com.joeblau.flashpaper.spotify://callback")!], defaults: defaults))
        let queued = try #require(UserDefaults(suiteName: suite)?.string(forKey: SceneDelegate.pendingLink))
        #expect(try PhoneGroupLink(queued, now: now + 60_000).url == link.url)
    }

    @Test func phoneLinkUsesTheSameWireFormatAsAndroid() throws {
        let now: Int64 = 1_800_000_000_123
        let text = PhoneGroupLink.web + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh9GUEcxAQAAAABrSdIAEAAAAAAAQACAAAAAAAAAASAAAAAAAEAAgAAAAAAAAAIAAAGjGFxQe1dlZWtlbmQg8J-agA"
        let example = try PhoneGroupLink(text, now: now)
        #expect(example.offer.title == "Weekend 🚀")
        // Captured from the Kotlin implementation using the same synthetic keys.
        let androidBox = "NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlTHVSOlRBpXUbu9YnTrWR_nyIojkUPBDCUJCqS1-GVmpmceMq3ErJJ800NJJ0ZkFKcaL-liRPoSwR_MKJu-t6sIJ98-bg3Zo8P0NUkPf8mG5rA"
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let fixture = try PhoneGroupLink(owner: a.publicKey.rawRepresentation, offer: example.offer)
        #expect(try fixture.claimant(androidBox, key: a, now: now) == b.publicKey.rawRepresentation)
        #expect(example.url.absoluteString == text)
        #expect(example.route == "CNZdKRK25qF4-yh_PQN4140H92FtquLdoPtq58iYNKo")
        #expect(throws: PushError.self) { try PhoneGroupLink(text, now: now + 86_400_000) }
        #expect(throws: PushError.self) { try PhoneGroupLink(text + "=", now: now) }
        #expect(throws: PushError.self) { try PhoneGroupLink(text.replacingOccurrences(of: "web.app", with: "example.com"), now: now) }

        let owner = Curve25519.KeyAgreement.PrivateKey()
        let member = Curve25519.KeyAgreement.PrivateKey()
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: example.offer)
        let box = try link.request(using: member)
        #expect(try link.claimant(box, key: owner, now: now) == member.publicKey.rawRepresentation)
        #expect(throws: PushError.self) { try link.request(using: owner) }
        var different = example.offer
        different.id = UUID()
        let other = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: different)
        #expect(throws: PushError.self) { try other.claimant(box, key: owner, now: now) }

        let invited = link.membership(peer: member.publicKey.rawRepresentation, owned: true)
        let waiting = link.membership(peer: owner.publicKey.rawRepresentation, owned: false)
        let accepted = try #require(GroupEffect.apply(waiting.signal(.join), from: invited.peer, rows: [invited], now: now))
        let confirmed = try #require(GroupEffect.apply(accepted.entry.signal(.confirm), from: waiting.peer, rows: [waiting], now: now))
        #expect(confirmed.entry.state == .member && confirmed.entry.viaLink == true)
    }

    @Test("Edit Group can generate an invite before a share exists without saving an edit")
    func editorInvite() async throws {
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Hikers"
        let editor = GroupEditorViewController(group: group)
        let url = try #require(URL(string: "https://www.icloud.com/share/hikers"))
        var requests: [CKRecord.ID] = []
        editor.loadInviteURL = { selected in
            requests.append(selected.recordID)
            return url
        }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UINavigationController(rootViewController: editor)
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        let invite = try #require(editor.view.descendant(UIButton.self, label: "Invite Link"))
        #expect(editor.view.descendant(UIButton.self, label: "Invite iPhone or Android") != nil)
        #expect(requests.isEmpty && invite.isEnabled && group.share == nil)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == false)
        invite.sendActions(for: .touchUpInside)
        #expect(!invite.isEnabled)
        let deadline = ContinuousClock.now + .seconds(5)
        while editor.presentedViewController == nil && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let options = try #require(editor.presentedViewController as? UIAlertController)
        #expect(requests == [group.recordID])
        #expect(options.message == url.absoluteString)
        #expect(options.actions.map(\.title).contains("Copy Link"))
        #expect(options.actions.map(\.title).contains("Share Link"))
        #expect(invite.isEnabled && editor.navigationItem.rightBarButtonItem?.isEnabled == false)
    }

    @Test("Only existing groups owned by the editor have an invite button")
    func editorInviteOwnership() {
        let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "anotherOwner")
        let member = CKRecord(recordType: .group, recordID: .init(recordName: "member", zoneID: zone))
        for editor in [GroupEditorViewController(), GroupEditorViewController(group: member)] {
            editor.loadViewIfNeeded()
            #expect(editor.view.descendant(UIButton.self, label: "Invite Link") == nil)
            #expect(editor.view.descendant(UIButton.self, label: "Invite iPhone or Android") == nil)
        }
    }

    @Test("A late share response cannot present over another screen or a closed menu")
    func sharePresentation() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let menu = MenuViewController()
        #expect(!menu.canPresentGroupShare)
        let navigation = UINavigationController(rootViewController: menu)
        window.rootViewController = navigation
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        #expect(menu.canPresentGroupShare)
        window.isHidden = true
        #expect(!menu.canPresentGroupShare)
        window.isHidden = false
        let sheet = UIViewController()
        sheet.modalPresentationStyle = .pageSheet
        menu.present(sheet, animated: false)
        let presentDeadline = ContinuousClock.now + .seconds(5)
        while menu.presentedViewController !== sheet && ContinuousClock.now < presentDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(menu.presentedViewController === sheet)
        #expect(!menu.canPresentGroupShare)
        sheet.dismiss(animated: false)
        let dismissDeadline = ContinuousClock.now + .seconds(5)
        while menu.presentedViewController != nil && ContinuousClock.now < dismissDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(menu.presentedViewController == nil)
        #expect(menu.canPresentGroupShare)
        navigation.pushViewController(UIViewController(), animated: false)
        #expect(!menu.canPresentGroupShare)
        window.rootViewController = nil
        #expect(!menu.canPresentGroupShare)
    }

    @Test("An accepted invite during a foreground reload collapses duplicate reads into one fresh pass")
    func refreshDuringJoin() async {
        let refresh = RefreshCoordinator()
        var reads = 0
        var published = [Int]()
        let foreground = refresh.request {
            reads += 1
            for change in 1...100 {
                _ = refresh.request(afterChange: true) {
                    reads += 1
                    published.append(change)
                }
                _ = refresh.request { Issue.record("A concurrent read bypassed the active reload") }
            }
            if !refresh.hasPendingRefresh { published.append(0) }
        }
        let duplicate = refresh.request { Issue.record("Login started a duplicate foreground scan") }
        await duplicate.value
        #expect(reads == 2)
        #expect(published == [100])
        #expect(!refresh.hasPendingRefresh)
        await foreground.value
        await refresh.request { reads += 1 }.value
        #expect(reads == 3)
    }

    @Test("A failed zone keeps its tiles, while a removed group disappears and a new share appears")
    func partialGroupReload() {
        func group(_ name: String, owner: String) -> CKRecord {
            let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: owner)
            return CKRecord(recordType: .group, recordID: .init(recordName: name, zoneID: zone))
        }
        let unavailable = group("team", owner: "a")
        let departed = group("team", owner: "b")
        let joined = group("new", owner: "c")
        let refreshed = CKContainer.mergedGroups([joined], previous: [unavailable, departed],
                                                 failedZones: [unavailable.recordID.zoneID])
        #expect(Set(refreshed.map(\.recordID)) == [unavailable.recordID, joined.recordID])
        #expect(CKContainer.mergedGroups([], previous: refreshed, failedZones: []).isEmpty)
    }

    @Test("Menu offers Invite and only the sender’s own groups can be included")
    func menu() {
        let menu = MenuViewController()
        menu.loadViewIfNeeded()
        #expect(menu.navigationItem.rightBarButtonItem?.title == "Invite")
        let mine = CKRecord(recordType: .group)
        let theirs = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "_anotherUser")
        let other = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "g", zoneID: theirs))
        #expect(GroupInvitation.ownedGroups([other, mine]).map(\.recordID) == [mine.recordID])
        #expect(GroupInvitation.ownedGroups([other]).isEmpty)
    }

    @Test("My Groups has only new group and nearby pairing in its toolbar")
    func scopedGroupsToolbar() throws {
        let controller = MyGroupsViewController()
        controller.loadViewIfNeeded()
        let buttons = try #require(controller.navigationItem.rightBarButtonItems)
        #expect(buttons.count == 2)
        #expect(buttons.contains { $0.accessibilityLabel == "Tap to Pair" })
        #expect(!buttons.contains { $0.accessibilityLabel == "Paired Phones" })
        #expect(controller.view.descendant(UIButton.self, label: "Manage Members") == nil)
        #expect(controller.view.descendant(MyGroupsCollectionView.self) != nil)
    }

    @Test("Nearby sharing for one group cannot switch to another after a refresh")
    func restrictedPairing() {
        let selected = CKRecord(recordType: .group)
        let other = CKRecord(recordType: .group)
        let refreshed = CKRecord(recordType: .group, recordID: selected.recordID)
        let groups = GroupInvitation.ownedGroups([other, refreshed], restrictedTo: selected.recordID)
        #expect(groups.count == 1 && groups.first === refreshed)
        #expect(GroupInvitation.ownedGroups([other], restrictedTo: selected.recordID).isEmpty)
    }

    @Test("Only this group’s paired members and pending invitations block an invite")
    func scopedMembers() {
        let id = UUID()
        let owner = GroupMemberSelection.owned(CKRecord.ID(recordName: id.uuidString))
        func row(_ peer: UInt8, in group: UUID, _ state: PhoneMembership.State, owned: Bool = true) -> PhoneMembership {
            PhoneMembership(group: group, title: "Friends", peer: Data([peer]), owned: owned, generation: 1, state: state)
        }
        let member = row(1, in: id, .member)
        let invited = row(2, in: id, .invited)
        let other = row(3, in: UUID(), .member)
        let closed = row(4, in: id, .closed)
        let received = row(5, in: id, .member, owned: false)
        let rows = [member, invited, other, closed, received, row(1, in: other.group, .member)]
        #expect(owner.memberships(in: rows) == [member, invited])
        let candidates = owner.inviteCandidates(phones: rows.prefix(5).map(\.peer), memberships: rows)
        #expect(candidates == [other.peer, closed.peer, received.peer])
        #expect(GroupMemberSelection.received(received).inviteCandidates(phones: [other.peer], memberships: rows).isEmpty)
    }

    @Test("Incoming details follow the same owner and invitation through confirmation and leave")
    func scopedIncoming() {
        let group = UUID()
        func membership(_ peer: UInt8, _ generation: Int64, _ state: PhoneMembership.State) -> PhoneMembership {
            PhoneMembership(group: group, title: "Test", peer: Data([peer]), owned: false, generation: generation, state: state)
        }
        let selection = GroupMemberSelection.received(membership(1, 1, .invited))
        let other = membership(2, 1, .member)
        let replacement = membership(1, 2, .invited)
        for state in [PhoneMembership.State.joining, .member] {
            let current = membership(1, 1, state)
            #expect(selection.memberships(in: [other, current]) == [current])
        }
        #expect(selection.memberships(in: [other, membership(1, 1, .closed), replacement]).isEmpty)
    }

    @Test("A single share message keeps the group and optional TestFlight links together")
    func invitation() throws {
        let group = try #require(URL(string: "https://www.icloud.com/share/test-group"))
        let beta = "https://testflight.apple.com/join/AbCd1234"
        let invitation = GroupInvitation(group: ("Friends", group), publicLink: beta)
        #expect(invitation.message.contains("Friends"))
        #expect(invitation.message.contains(group.absoluteString))
        #expect(invitation.message.contains(beta))
        let appOnly = GroupInvitation(publicLink: beta)
        #expect(appOnly.message.contains(beta))
        #expect(!appOnly.message.contains(group.absoluteString))
        for value in [nil, "", "$(TESTFLIGHT_PUBLIC_LINK)", "https://example.com/join/abc", "https://testflight.apple.com/join/"] as [String?] {
            let message = GroupInvitation(group: ("Friends", group), publicLink: value).message
            #expect(message.contains(group.absoluteString))
            #expect(!message.contains("TestFlight"))
            #expect(!GroupInvitation(publicLink: value).message.contains("https://"))
        }
    }

    @Test("Invites survive temporary iCloud errors but revoked shares stop retrying")
    func retry() {
        #expect(GroupInvitationInbox.shouldRetry(CKError(.notAuthenticated)))
        #expect(GroupInvitationInbox.shouldRetry(CKError(.networkUnavailable)))
        #expect(!GroupInvitationInbox.shouldRetry(CKError(.unknownItem)))
        #expect(!GroupInvitationInbox.shouldRetry(CKError(.permissionFailure)))
    }
}

@Suite("Camera group grid", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct CameraGroupGridTests {
    @Test("My Groups uses the same eight slots as each camera page")
    func groupSections() {
        let groups = (0..<17).map { _ in CKRecord(recordType: .group) }
        for (count, sizes) in [(0, []), (1, [1]), (8, [8]), (9, [8, 1]), (16, [8, 8]), (17, [8, 8, 1])] {
            let snapshot = GroupPages.snapshot(Array(groups.prefix(count)))
            #expect(snapshot.sectionIdentifiers.map { snapshot.numberOfItems(inSection: $0) } == sizes)
            #expect(snapshot.itemIdentifiers.compactMap(\.recordID) == groups.prefix(count).map(\.recordID))
        }
    }

    @Test("Dragging a group keeps it on its destination page and repacks the other rows")
    func moveAcrossPages() {
        let groups = (0..<17).map { _ in CKRecord(recordType: .group) }
        let initial = GroupPages.snapshot(groups)
        let items = initial.itemIdentifiers
        for (source, before, expected) in [(0, 8, 8), (7, 8, 8), (1, 12, 12), (2, 16, 16),
                                            (16, 1, 1), (10, 7, 7), (7, 1, 1), (0, 6, 5)] {
            var final = initial
            final.deleteItems([items[source]])
            final.insertItems([items[source]], beforeItem: items[before])
            let result = GroupPages.reordered(from: initial, to: final)
            var expectedIDs = groups.map(\.recordID)
            let moved = expectedIDs.remove(at: source)
            expectedIDs.insert(moved, at: expected)
            #expect(result.map(\.recordID) == expectedIDs)
        }
        var last = initial
        last.deleteItems([items[16]])
        last.appendItems([items[16]], toSection: 0)
        let moved = GroupPages.reordered(from: initial, to: last)
        #expect(moved[7].recordID == groups[16].recordID)
    }

    @Test("Group order survives refresh and renaming, isolates accounts and appends new groups")
    func savedPageOrder() throws {
        let suite = "Flashpaper.GroupPages.\(UUID())"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let zone = CKRecordZone.ID(zoneName: "Shared", ownerName: "Other")
        let owned = CKRecord(recordType: .group, recordID: .init(recordName: "Team"))
        let joined = CKRecord(recordType: .group, recordID: .init(recordName: "Team", zoneID: zone))
        let added = CKRecord(recordType: .group)
        GroupPages(defaults: defaults).save([joined, owned], account: "A")
        let pages = GroupPages(defaults: defaults)
        let updated = CKRecord(recordType: .group, recordID: joined.recordID)
        updated[GroupKey.name] = "Renamed"
        let refresh = [added, owned, updated]
        #expect(pages.ordered(refresh, account: "B").map(\.recordID) == refresh.map(\.recordID))
        #expect(pages.ordered([added, owned], account: "A").map(\.recordID) == [owned.recordID, added.recordID])
        let ordered = pages.ordered(refresh, account: "A")
        #expect(ordered.map(\.recordID) == [joined.recordID, owned.recordID, added.recordID])
        #expect(ordered.first === updated)
        let list = MyGroupsCollectionView()
        list.frame = CGRect(x: 0, y: 0, width: 375, height: 648)
        list.groupsDataSource.apply(GroupPages.snapshot(ordered), animatingDifferences: false)
        list.layoutIfNeeded()
        let first = try #require(list.cellForItem(at: IndexPath(item: 0, section: 0)) as? MyGroupCollectionViewCell)
        let second = try #require(list.cellForItem(at: IndexPath(item: 1, section: 0)) as? MyGroupCollectionViewCell)
        #expect(first.record === updated && second.record === owned)
        #expect(abs(first.frame.maxY - second.frame.minY) < 0.01)
        #expect(first.frame.width == second.frame.width)
        #expect(first.descendant(UIButton.self, label: "Renamed group details") != nil)
        #expect(second.descendant(UIButton.self, label: "Edit \(L10n.titleGroupName)") != nil)
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: 375, height: 187.5)
        #expect(grid.showGroups(ordered) == 1)
        grid.layoutIfNeeded()
        let tile = try #require(grid.cellForItem(at: IndexPath(item: 0, section: 0)))
        #expect(tile.descendant(UILabel.self)?.text == "Renamed")
    }

    @Test("Loading never adds capture targets or covers existing groups")
    func groupPlaceholders() throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: 420, height: 210)
        let group = CKRecord(recordType: .group)
        grid.setLoading(true)
        grid.layoutIfNeeded()
        let placeholder = try #require(grid.backgroundView)
        #expect(!placeholder.isUserInteractionEnabled)
        #expect(grid.visibleCells.isEmpty)
        #expect(grid.visibleCell(for: group.recordID) == nil)
        grid.setLoading(true)
        #expect(grid.backgroundView === placeholder)

        grid.setLoading(false) // failed read
        #expect(grid.backgroundView == nil)
        grid.setLoading(true)
        #expect(grid.showGroups([]) == 0)
        #expect(grid.backgroundView == nil)

        grid.setLoading(true)
        #expect(grid.showGroups([group]) == 1)
        #expect(grid.backgroundView == nil)
        let cell = try #require(grid.visibleCell(for: group.recordID))
        grid.setLoading(true)
        #expect(grid.backgroundView == nil)
        #expect(grid.visibleCell(for: group.recordID) === cell)
    }

    @Test("Group loading finishes with the first page immediately interactive")
    func groupReveal() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let controller = UIViewController()
        window.rootViewController = controller
        window.isHidden = false
        defer { window.isHidden = true }
        let grid = ContactsCollectionView()
        controller.view.addSubview(grid)
        grid.frame = CGRect(x: 0, y: 200, width: 390, height: 195)
        grid.setLoading(true)
        grid.layoutIfNeeded()
        let placeholder = try #require(grid.backgroundView)
        #expect(placeholder.bounds.size == grid.bounds.size)
        let layers = try #require(placeholder.layer.sublayers)
        #expect(!layers.contains { $0 is CAGradientLayer })
        let tiles = layers.compactMap { $0 as? CAShapeLayer }
        #expect(tiles.count == GroupPages.capacity)
        let pulses = tiles.compactMap { $0.animation(forKey: "pulse") as? CABasicAnimation }
        if UIAccessibility.isReduceMotionEnabled {
            #expect(pulses.isEmpty)
        } else {
            #expect(pulses.count == tiles.count)
            #expect(pulses.allSatisfy { $0.keyPath == "opacity" && $0.autoreverses })
            #expect(Set(pulses.map(\.timeOffset)).count == tiles.count)
        }

        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try GroupIcon(mark: .emoji("🚀"), tint: .orange).pngData().write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Friends"
        group[GroupKey.avatar] = CKAsset(fileURL: url)
        #expect(grid.showGroups([group]) == 1)
        #expect((grid.layer.animation(forKey: kCATransition) as? CATransition)?.type == .fade)
        #expect(placeholder.window == nil)
        #expect(tiles.allSatisfy { $0.animation(forKey: "pulse") == nil })
        let cell = try #require(grid.visibleCell(for: group.recordID))
        let hit = try #require(grid.hitTest(CGPoint(x: 40, y: 40), with: nil))
        #expect(hit.isDescendant(of: cell))

        let avatar = try #require(cell.descendant(GroupAvatarView.self))
        avatar.layer.speed = 0
        let fallback = avatar.image
        let avatarDeadline = ContinuousClock.now + .seconds(10)
        while avatar.image === fallback, ContinuousClock.now < avatarDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(avatar.image !== fallback)
        #expect((avatar.layer.animation(forKey: kCATransition) as? CATransition)?.type == .fade)
        cell.prepareForReuse()
        #expect(avatar.layer.animation(forKey: kCATransition) == nil)
    }

    @Test("One point of open space separates the camera tiles with flush outer edges", arguments: [375, 390, 420])
    func groupSpacing(width: Int) throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: CGFloat(width), height: CGFloat(width) / 2)
        grid.setLoading(true)
        grid.layoutIfNeeded()
        let loading = try #require(grid.backgroundView?.layer.sublayers?.compactMap { ($0 as? CAShapeLayer)?.frame })
        try #require(loading.count == 8)
        _ = grid.showGroups((0..<8).map { _ in CKRecord(recordType: .group) })
        grid.layoutIfNeeded()
        let frames = try (0..<8).map { index in
            try #require(grid.layoutAttributesForItem(at: IndexPath(item: index, section: 0))).frame
        }
        // A 375-point screen gives the grid a half-pixel bottom edge at 3x.
        let edgeTolerance = 0.5 / max(1, grid.traitCollection.displayScale) + 0.001
        for tiles in [loading, frames] {
            #expect(tiles.first?.origin == .zero)
            let last = try #require(tiles.last)
            #expect(abs(last.maxX - grid.bounds.width) <= edgeTolerance)
            #expect(abs(last.maxY - grid.bounds.height) <= edgeTolerance)
            for index in 0..<8 {
                if index % 4 != 0 { #expect(abs(tiles[index].minX - tiles[index - 1].maxX - 1) < 0.001) }
                if index >= 4 { #expect(abs(tiles[index].minY - tiles[index - 4].maxY - 1) < 0.001) }
            }
        }
        let gap = CGPoint(x: frames[0].maxX + 0.5, y: frames[0].midY)
        #expect(!frames.contains { $0.contains(gap) })
        _ = grid.showGroups([])
        let slots = try #require(grid.layer.sublayers?.compactMap { $0 as? CAShapeLayer }.first)
        #expect(slots.strokeColor == nil)
        #expect(slots.path?.contains(gap) == false)
    }

    @Test("Empty slots stay on the final page without creating capture targets")
    func emptyGroupSlots() throws {
        let grid = ContactsCollectionView()
        let groups = (0..<17).map { _ in CKRecord(recordType: .group) }
        for (count, page, occupied) in [(0, 0, 0), (1, 0, 1), (8, 0, 8), (9, 1, 1), (17, 2, 1), (6, 0, 6)] {
            _ = grid.showGroups(Array(groups.prefix(count)))
            for width in [CGFloat(390), 420] {
                grid.frame = CGRect(x: 0, y: 0, width: width, height: width / 2)
                grid.layoutIfNeeded()
                grid.contentOffset.x = CGFloat(page) * width
                grid.layoutIfNeeded()
                let slots = try #require(grid.layer.sublayers?.compactMap { $0 as? CAShapeLayer }.first)
                let path = try #require(slots.path)
                #expect(slots.frame == grid.bounds)
                #expect(slots.animationKeys()?.isEmpty ?? true)
                #expect(grid.numberOfItems(inSection: 0) == count)
                for index in 0..<8 {
                    let center = CGPoint(x: (CGFloat(index % 4) + 0.5) * width / 4,
                                         y: (CGFloat(index / 4) + 0.5) * width / 4)
                    #expect(path.contains(center) == (index >= occupied))
                    let point = CGPoint(x: grid.contentOffset.x + center.x, y: center.y)
                    #expect((grid.indexPathForItem(at: point) == nil) == (index >= occupied))
                }
            }
        }
    }

    @Test("Only groups occupy the camera grid, starting at the top left")
    func firstGroup() throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: 420, height: 210)
        #expect(grid.showGroups([]) == 0)
        grid.layoutIfNeeded()
        #expect(grid.numberOfItems(inSection: 0) == 0)

        let record = CKRecord(recordType: .group)
        record[GroupKey.name] = "Test"
        #expect(grid.showGroups([record]) == 1)
        grid.layoutIfNeeded()
        #expect(grid.numberOfItems(inSection: 0) == 1)
        let first = IndexPath(item: 0, section: 0)
        let group = try #require(grid.cellForItem(at: first) as? ContactCollectionViewCell)
        #expect(group.descendant(UILabel.self)?.text == "Test")
        #expect(group.frame.origin == .zero)
    }

    @Test("The capture lands on the original recipient on a later page, even for identical group names",
          arguments: [true, false])
    func captureFlight(reduceMotion: Bool) async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let controller = UIViewController()
        window.rootViewController = controller
        window.isHidden = false
        defer { window.isHidden = true }
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 390, height: 800))
        controller.view.addSubview(host)
        // Inspect the overlay before its completion handler can remove it.
        host.layer.speed = 0
        let preview = UIView(frame: CGRect(x: 0, y: 0, width: 390, height: 605))
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 605, width: 390, height: 195)
        grid.contentInsetAdjustmentBehavior = .never
        let groups = (0..<16).map { _ in CKRecord(recordType: .group) }
        groups.forEach { $0[GroupKey.name] = "Team" }
        _ = grid.showGroups(groups)
        host.addSubview(grid)
        host.addSubview(preview)
        grid.layoutIfNeeded()
        grid.contentOffset.x = grid.bounds.width
        grid.layoutIfNeeded()
        let recipient = groups[15].recordID
        #expect(grid.visibleCell(for: groups[7].recordID) == nil)
        let tile = try #require(grid.cellForItem(at: IndexPath(item: 15, section: 0)))
        #expect(grid.visibleCell(for: recipient) === tile)
        let destination = tile.convert(tile.bounds, to: host)

        let flight = CaptureFlight()
        let previous = UUID(), current = UUID()
        let watermark = makeSolidImage(size: preview.bounds.size, color: .clear)
        let photo = makeSolidImage(size: preview.bounds.size, color: .systemOrange)
        let data = try #require(photo.jpegData(compressionQuality: 0.9))
        flight.begin(previous)
        flight.begin(current)
        flight.show(.photo(data), watermark: nil, to: groups[8].recordID, for: previous,
                    from: preview, in: grid, reduceMotion: reduceMotion)
        flight.show(.photo(data), watermark: watermark, to: recipient, for: current,
                    from: preview, in: grid, reduceMotion: reduceMotion)
        let deadline = ContinuousClock.now + .seconds(10)
        while host.subviews.count == 2, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        flight.cancel(previous)
        #expect(host.subviews.count == 3)
        let overlay = try #require(host.subviews.last)
        #expect(!overlay.isUserInteractionEnabled)
        #expect(overlay.frame == destination)
        if reduceMotion {
            #expect(overlay.transform == .identity)
            #expect(overlay.subviews.isEmpty)
        } else {
            let card = try #require(overlay.subviews.first)
            #expect(card.bounds == preview.bounds)
            #expect(overlay.bounds.contains(card.frame))
            #expect(card.center == CGPoint(x: overlay.bounds.midX, y: overlay.bounds.midY))
            let image = try #require(card.subviews.first as? UIImageView)
            #expect(image.image != nil)
            #expect((image.subviews.first as? UIImageView)?.image === watermark)
        }
        flight.cancel(current)
        #expect(host.subviews.count == 2)
    }

    @Test("Each camera page fits eight groups", arguments: [375, 402, 420])
    func paging(width: Int) throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: CGFloat(width), height: CGFloat(width) / 2)
        let records = (0..<17).map { _ in CKRecord(recordType: .group) }
        for (count, pages) in [(8, 1), (9, 2), (16, 2), (17, 3), (1, 1)] {
            #expect(grid.showGroups(Array(records.prefix(count))) == pages)
            grid.layoutIfNeeded()
            #expect(grid.numberOfItems(inSection: 0) == count)
            #expect(abs(grid.contentSize.width - CGFloat(width * pages)) < 1)
            let index = count - 1
            let last = try #require(grid.layoutAttributesForItem(at: IndexPath(item: index, section: 0)))
            #expect(abs(last.frame.minX - CGFloat(index / 8 * width) - CGFloat(index % 4 * width) / 4) < 1)
            #expect(abs(last.frame.minY - CGFloat(index % 8 / 4 * width) / 4) < 1)
        }
    }
}

@Suite("Camera editing and switching", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct CameraFlipAnimationTests {
    @Test("A stalled preview gets one automatic repair and a retry only if it is still blank")
    @MainActor
    func previewRecovery() async {
        var attempts = 0
        var retries = 0
        var stalled = false
        await CameraPreviewRecovery.check(after: .zero) { stalled } repair: {
            attempts += 1
        } showRetry: {
            retries += 1
        }
        #expect(attempts == 0 && retries == 0)

        stalled = true
        await CameraPreviewRecovery.check(after: .zero) { stalled } repair: {
            attempts += 1
            stalled = false
        } showRetry: {
            retries += 1
        }
        #expect(attempts == 1 && retries == 0)

        stalled = true
        await CameraPreviewRecovery.check(after: .zero) { stalled } repair: {
            attempts += 1
        } showRetry: {
            retries += 1
        }
        #expect(attempts == 2 && retries == 1)
    }

    @Test("Backgrounding again cancels a pending camera reconnect")
    @MainActor
    func cancelPreviewRecovery() async {
        let pending = Task {
            await CameraPreviewRecovery.check(after: .zero) { true } repair: {
                Issue.record("Reconnected a background camera")
            } showRetry: {
                Issue.record("Displayed a stale retry button")
            }
        }
        pending.cancel()
        await pending.value
    }

    @Test("Leaving during a shutter press and returning to the same view releases the camera grid")
    @MainActor
    func interruptedShutter() async throws {
        let original = Current.mediaActionSubject.value
        defer { Current.mediaActionSubject.send(original) }
        let camera = CameraViewController()
        camera.loadViewIfNeeded()
        let grid = try #require(camera.view.descendant(ContactsCollectionView.self))
        let preview = try #require(camera.view.descendant(CameraPreviewView.self))
        let session = try #require(preview.previewLayer?.session)
        Current.mediaActionSubject.send(.primeVideo(at: .zero))
        NotificationCenter.default.post(name: UIApplication.willResignActiveNotification, object: UIApplication.shared)
        #expect(Current.mediaActionSubject.value == .none)
        for _ in 0..<5 {
            Current.mediaActionSubject.send(.primeVideo(at: .zero))
            NotificationCenter.default.post(name: AVCaptureSession.wasInterruptedNotification, object: session)
            NotificationCenter.default.post(name: AVCaptureSession.interruptionEndedNotification, object: session)
            await flushCameraUpdates()
            #expect(Current.mediaActionSubject.value == .none)
            #expect(grid.isScrollEnabled)
        }
    }

    @Test("Camera launch and backgrounding keep the keyboard closed without erasing the draft")
    @MainActor
    func cameraKeyboardFocus() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let delegate = SceneDelegate()
        let window = UIWindow(windowScene: scene)
        delegate.window = window
        let previous = Current.editingSubject.value
        defer { Current.editingSubject.send(previous) }
        Current.editingSubject.send(.none)
        let overlay = CameraOverlayView()
        window.addSubview(overlay)
        let text = try #require(overlay.descendant(TextOverlayView.self))
        #expect(!text.canBecomeFirstResponder)
        #expect(!text.becomeFirstResponder())
        #expect(!text.isFirstResponder)
        let keyboard = try #require(overlay.descendant(UIButton.self, label: "Text"))
        keyboard.sendActions(for: .touchUpInside)
        #expect(Current.editingSubject.value == .keyboard)
        #expect(text.canBecomeFirstResponder)
        text.text = "Keep this caption"
        delegate.sceneDidEnterBackground(scene)
        await Task.yield()
        #expect(Current.editingSubject.value == .none)
        #expect(!text.canBecomeFirstResponder)
        #expect(!text.isFirstResponder)
        #expect(text.text == "Keep this caption")
    }

    @Test("Typing and backspacing a scaled or rotated multi-line caption never collapses or clips the textbox")
    @MainActor
    func captionMultiLineTypingDoesNotCollapse() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        let previous = Current.editingSubject.value
        defer {
            Current.editingSubject.send(previous)
            window.isHidden = true
        }
        Current.editingSubject.send(.none)

        let host = UIView(frame: CGRect(x: 0, y: 0, width: 402, height: 616))
        window.addSubview(host)
        window.makeKeyAndVisible()

        let overlay = CameraOverlayView()
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor),
        ])
        host.layoutIfNeeded()

        let textButton = try #require(overlay.descendant(UIButton.self, label: "Text"))
        textButton.sendActions(for: .touchUpInside)
        let textView = try #require(overlay.descendant(TextOverlayView.self))
        let transformContainer = try #require(textView.superview)
        host.layoutIfNeeded()

        func laidOutString(in tv: UITextView) -> String {
            var rendered = ""
            tv.textLayoutManager?.enumerateTextLayoutFragments(from: nil, options: []) { fragment in
                guard let paragraph = fragment.textElement as? NSTextParagraph else { return true }
                let source = paragraph.attributedString.string as NSString
                for line in fragment.textLineFragments {
                    let r = line.characterRange
                    if NSMaxRange(r) <= source.length {
                        rendered += source.substring(with: r)
                    }
                }
                return true
            }
            return rendered
        }

        let transforms: [(String, CGAffineTransform)] = [
            ("scaled-0.6-panned", CGAffineTransform(translationX: 0, y: -40).scaledBy(x: 0.6, y: 0.6)),
            ("scaled-0.4-rotated-45", CGAffineTransform(rotationAngle: .pi / 4).scaledBy(x: 0.4, y: 0.4)),
            ("rotated-90-scaled-1.5", CGAffineTransform(rotationAngle: .pi / 2).scaledBy(x: 1.5, y: 1.5)),
            ("identity", .identity),
        ]

        let phrase = "I have been slacking on running weird that its making the text disappear"
        for (label, transform) in transforms {
            overlay.clearEdits()
            transformContainer.transform = transform
            host.setNeedsLayout()
            host.layoutIfNeeded()

            var maxHeightSeen: CGFloat = 0
            for ch in phrase {
                textView.insertText(String(ch))
                host.setNeedsLayout()
                host.layoutIfNeeded()
                let currentText = textView.text ?? ""
                #expect(textView.transform == .identity, "\(label): UITextView must never hold a direct transform")
                #expect(abs(textView.textContainer.size.width - textView.bounds.width) < 1,
                        "\(label) len=\(currentText.count): textContainer width \(textView.textContainer.size.width) != bounds width \(textView.bounds.width)")
                #expect(textView.contentOffset == .zero, "\(label) len=\(currentText.count): contentOffset drifted to \(textView.contentOffset)")
                #expect(textView.bounds.height >= maxHeightSeen - 1,
                        "\(label) len=\(currentText.count): height shrank from \(maxHeightSeen) to \(textView.bounds.height)")
                let laidOut = laidOutString(in: textView)
                #expect(laidOut == currentText,
                        "\(label) len=\(currentText.count): laid out '\(laidOut)' != '\(currentText)' (bounds=\(textView.bounds.size), container=\(textView.textContainer.size))")
                maxHeightSeen = max(maxHeightSeen, textView.bounds.height)
            }

            // Backspace across multiple word/line boundaries
            for _ in 0 ..< 30 {
                textView.deleteBackward()
                host.setNeedsLayout()
                host.layoutIfNeeded()
                let currentText = textView.text ?? ""
                #expect(abs(textView.textContainer.size.width - textView.bounds.width) < 1,
                        "\(label) backspace len=\(currentText.count): container width drifted")
                #expect(textView.contentOffset == .zero)
                let laidOut = laidOutString(in: textView)
                #expect(laidOut == currentText,
                        "\(label) backspace len=\(currentText.count): laid out '\(laidOut)' != '\(currentText)'")
            }

            // Dismissing with Done keeps all text laid out and renders a non-empty watermark
            Current.editingSubject.send(.none)
            host.setNeedsLayout()
            host.layoutIfNeeded()
            let afterDoneText = textView.text ?? ""
            #expect(laidOutString(in: textView) == afterDoneText, "\(label): text clipped after Done")
            let watermark = try #require(overlay.captureWatermarkImage(), "\(label): watermark missing after Done")
            if label == "scaled-0.6-panned" {
                // Verify the rendered watermark actually paints multi-line text centered horizontally
                let cgImage = try #require(watermark.cgImage)
                let ctx = try #require(CGContext(data: nil, width: cgImage.width, height: cgImage.height, bitsPerComponent: 8,
                                                 bytesPerRow: cgImage.width, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0))
                ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: cgImage.width, height: cgImage.height))
                let pixels = try #require(ctx.data?.assumingMemoryBound(to: UInt8.self))
                var minX = cgImage.width, maxX = 0, minY = cgImage.height, maxY = 0
                for y in 0 ..< cgImage.height {
                    let row = y * cgImage.width
                    for x in 0 ..< cgImage.width where pixels[row + x] > 200 {
                        minX = min(minX, x); maxX = max(maxX, x)
                        minY = min(minY, y); maxY = max(maxY, y)
                    }
                }
                let midX = CGFloat(minX + maxX) / 2
                let paintedHeight = CGFloat(maxY - minY) / watermark.scale
                #expect(abs(midX - CGFloat(cgImage.width) / 2) < 12 * watermark.scale,
                        "Scaled caption watermark drifted horizontally: midX=\(midX) expected=\(CGFloat(cgImage.width) / 2)")
                #expect(paintedHeight > 70, "Scaled multi-line caption watermark was vertically clipped: height=\(paintedHeight)pt")
            }
            textButton.sendActions(for: .touchUpInside)
        }
    }

    @Test("Camera launch never flashes keyboard, color panel, or bottom chrome, and backgrounding clears Draw synchronously")
    @MainActor
    func cameraLaunchAndBackgroundClearPanelsSynchronously() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let delegate = SceneDelegate()
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 420, height: 912)
        delegate.window = window

        let previousMode = Current.editingSubject.value
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer {
            Current.editingSubject.send(previousMode)
            Current.cloudKitGroupsSubject.send(previousGroups)
            window.rootViewController = nil
            window.isHidden = true
        }

        // Simulate stale state and empty groups before CameraViewController mounts.
        Current.cloudKitGroupsSubject.send(nil)
        Current.editingSubject.send(.drawing)

        let keyboardShowCount = Mutex(0)
        let token = NotificationCenter.default.addObserver(
            forName: UIResponder.keyboardWillShowNotification,
            object: nil,
            queue: .main
        ) { _ in
            keyboardShowCount.withLock { $0 += 1 }
        }
        defer { NotificationCenter.default.removeObserver(token) }

        let camera = CameraViewController()
        let nav = UINavigationController(navigationBarClass: PassthroughNavigationBar.self, toolbarClass: nil)
        nav.setViewControllers([camera], animated: false)
        nav.isToolbarHidden = false
        window.rootViewController = nav
        window.makeKeyAndVisible()
        nav.view.layoutIfNeeded()
        camera.view.layoutIfNeeded()

        // Frame 0 (synchronously, before any async DispatchQueue.main turn):
        let editorBar = try #require(camera.view.descendant(CameraEditorBar.self))
        let contacts = try #require(camera.view.descendant(ContactsCollectionView.self))
        let overlay = try #require(camera.view.descendant(CameraOverlayView.self))
        let text = try #require(overlay.descendant(TextOverlayView.self))
        let canvas = try #require(overlay.descendant(PKCanvasView.self))
        let pageItem = try #require(camera.toolbarItems?.first { $0.customView === camera.contactPageControl })

        #expect(Current.editingSubject.value == .none)
        #expect(editorBar.isHidden)
        #expect(!contacts.isHidden)
        #expect(camera.contactPageControl.isHidden)
        #expect(pageItem.hidesSharedBackground)
        #expect(!text.isEditable)
        #expect(!text.isSelectable)
        #expect(!text.canBecomeFirstResponder)
        #expect(!text.canBecomeFocused)
        #expect(!text.isFirstResponder)
        #expect(text.inputView == nil)
        #expect(text.tintColor == .clear)
        #expect(!canvas.isDrawingEnabled)
        #expect(!canvas.isUserInteractionEnabled)
        #expect(!canvas.canBecomeFirstResponder)
        #expect(!canvas.canBecomeFocused)
        #expect(canvas.pencilKitResponderState.activeToolPicker == nil)
        #expect(canvas.pencilKitResponderState.toolPickerVisibility == .inactive)
        #expect(text.pencilKitResponderState.toolPickerVisibility == .inactive)
        #expect(overlay.pencilKitResponderState.toolPickerVisibility == .inactive)
        #expect(camera.pencilKitResponderState.toolPickerVisibility == .inactive)

        // Drain the main run loop and confirm nothing appears late during launch either.
        try await Task.sleep(for: .milliseconds(50))
        #expect(keyboardShowCount.withLock { $0 } == 0)
        #expect(editorBar.isHidden)
        #expect(text.inputView == nil)
        #expect(!text.isFirstResponder)

        // Open Draw (color panel), then background the scene: everything must tear down
        // synchronously before sceneDidEnterBackground returns (before UIKit snapshots the scene).
        let drawButton = try #require(overlay.descendant(UIButton.self, label: "Draw"))
        drawButton.sendActions(for: .touchUpInside)
        #expect(Current.editingSubject.value == .drawing)
        #expect(!editorBar.isHidden)
        #expect(contacts.isHidden)
        #expect(text.inputView is DrawingToolsView)
        #expect(canvas.isDrawingEnabled)
        #expect(canvas.isUserInteractionEnabled)

        delegate.sceneDidEnterBackground(scene)
        // Assert synchronously — NO Task.yield() or sleep!
        #expect(Current.editingSubject.value == .none)
        #expect(editorBar.isHidden)
        #expect(!contacts.isHidden)
        #expect(text.inputView == nil)
        #expect(!text.isFirstResponder)
        #expect(!text.isEditable)
        #expect(!text.canBecomeFirstResponder)
        #expect(!canvas.isDrawingEnabled)
        #expect(!canvas.isUserInteractionEnabled)
    }

    @Test("Drawing keeps the caption and pen settings across Music, and clearing leaves Draw selected")
    @MainActor
    func drawingEditor() async throws {
        let overlay = CameraOverlayView()
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 420, height: 616))
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor),
        ])
        host.layoutIfNeeded()
        let text = try #require(overlay.descendant(TextOverlayView.self))
        let canvas = try #require(overlay.descendant(PKCanvasView.self))
        let mode = Current.editingSubject.value
        defer { Current.editingSubject.send(mode) }
        text.text = "Hey"
        let drawButton = try #require(overlay.descendant(UIButton.self, label: "Draw"))
        drawButton.sendActions(for: .touchUpInside)
        var deadline = ContinuousClock.now + .seconds(10)
        while !canvas.isUserInteractionEnabled, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        let panel = try #require(text.inputView as? DrawingToolsView)
        #expect(canvas.pencilKitResponderState.activeToolPicker == nil)
        #expect(canvas.pencilKitResponderState.toolPickerVisibility == .inactive)
        let sizes = try #require(panel.descendant(UISegmentedControl.self))
        #expect(sizes.numberOfSegments == 5)
        let names = ["White", "Red", "Orange", "Yellow", "Black", "Green", "Blue", "Purple"]
        let colors = try names.map { name in try #require(panel.descendant(UIButton.self, label: name)) }
        #expect(colors[0].isSelected)
        #expect(sizes.selectedSegmentIndex == 2)
        for (index, width) in [1, 6, 12, 18, 25].enumerated() {
            sizes.selectedSegmentIndex = index
            sizes.sendActions(for: .valueChanged)
            let pen = try #require(canvas.tool as? PKInkingTool)
            #expect(pen.inkType == .pen)
            #expect(pen.width == CGFloat(width))
        }
        for color in colors {
            color.sendActions(for: .touchUpInside)
            #expect(colors.filter { $0.isSelected } == [color])
        }
        let selected = try #require(canvas.tool as? PKInkingTool)
        #expect(selected.width == 25)
        let purple = UIColor.systemPurple.resolvedColor(with: panel.traitCollection)
        #expect(selected == PKInkingTool(.pen, color: purple.withAlphaComponent(0.8), width: 25))
        Current.editingSubject.send(.music)
        deadline = ContinuousClock.now + .seconds(10)
        while canvas.isUserInteractionEnabled, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        let music = try #require(text.inputView as? CameraInputPanel)
        if MusicProvider.current == .spotify {
            #expect(music is SpotifyMusicView)
        } else {
            #expect(music is MusicPlaybackView)
        }
        #expect(music.frame.height == panel.frame.height)
        #expect(music.cornerConfiguration == panel.cornerConfiguration)
        #expect(music.cornerConfiguration == .uniformEdges(topRadius: .fixed(34), bottomRadius: .containerConcentric(minimum: 34)))
        Current.editingSubject.send(.drawing)
        deadline = ContinuousClock.now + .seconds(10)
        while !canvas.isUserInteractionEnabled, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(text.inputView === panel)
        #expect((canvas.tool as? PKInkingTool) == selected)
        #expect(text.text == "Hey")
        host.layoutIfNeeded()
        #expect(canvas.bounds.width == 420)
        #expect(overlay.captureWatermarkImage() != nil)
        overlay.clearEdits()
        #expect(overlay.captureWatermarkImage() == nil)
        #expect(Current.editingSubject.value == .drawing)
        Current.editingSubject.send(.none)
        deadline = ContinuousClock.now + .seconds(10)
        while canvas.isUserInteractionEnabled, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(text.inputView == nil)
        #expect(!canvas.isUserInteractionEnabled)
    }

    #if !targetEnvironment(simulator)
    @Test("Music Sync stays open across playback ticks and item changes",
          .enabled(if: MPMediaLibrary.authorizationStatus() == .authorized))
    @MainActor
    func musicRefresh() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let panel = MusicPlaybackView(keyboardHeight: 347)
        panel.frame.size.width = 420
        let player = MPMusicPlayerController.systemMusicPlayer
        for _ in 0 ..< 2 {
            window.addSubview(panel)
            try await Task.sleep(for: .milliseconds(1150))
            NotificationCenter.default.post(name: .MPMusicPlayerControllerNowPlayingItemDidChange, object: player)
            try await Task.sleep(for: .milliseconds(100))
            #expect(panel.descendant(UISwitch.self)?.isEnabled == true)
            panel.removeFromSuperview()
        }
    }
    #endif

    @Test("Both the artwork and native switch toggle music sync exactly once")
    @MainActor
    func musicSyncCard() throws {
        let original = Current.musicSyncSubject.value
        defer { Current.musicSyncSubject.send(original) }
        Current.musicSyncSubject.send(false)
        let panel = MusicPlaybackView(keyboardHeight: 347, player: PreviewPlayer())
        panel.frame.size.width = 420
        panel.configure(artwork: nil, title: "Song", artist: "Artist", position: 63, duration: 158)
        panel.layoutIfNeeded()
        let toggle = try #require(panel.descendant(UISwitch.self))
        let card = try #require(toggle.superview as? UIControl)
        #expect(panel.hitTest(CGPoint(x: 90, y: 175), with: nil) === card)
        #expect(panel.hitTest(CGPoint(x: 262, y: 140), with: nil) === card)
        let slider = try #require(panel.descendant(UISlider.self, label: "Song position"))
        let timeline = try #require(slider.superview as? UIStackView)
        #expect(timeline.arrangedSubviews.compactMap { ($0 as? UILabel)?.text } == ["1:03", "2:38"])
        #expect(slider.accessibilityValue == "1:03 of 2:38")
        card.sendActions(for: .touchUpInside)
        #expect(toggle.isOn)
        #expect(Current.musicSyncSubject.value)
        toggle.isOn = false
        toggle.sendActions(for: .valueChanged)
        #expect(!Current.musicSyncSubject.value)
        panel.configure(artwork: nil, title: nil, artist: nil, position: .nan, duration: nil)
        #expect(timeline.isHidden)
        #expect(panel.descendant(UIStackView.self, label: "Not Playing, Start a song in Apple Music to sync") != nil)
    }

    @Test("Preview, rewind and scrubbing set the recording playhead independently of Music Sync")
    @MainActor
    func musicControls() throws {
        let sync = Current.musicSyncSubject.value
        let player = PreviewPlayer()
        let panel = MusicPlaybackView(keyboardHeight: 328, player: player)
        panel.frame.size.width = 375
        panel.configure(artwork: nil, title: "Song", artist: "Artist", position: 63, duration: 158)
        panel.layoutIfNeeded()
        let play = try #require(panel.descendant(UIButton.self, label: "Play"))
        let rewind = try #require(panel.descendant(UIButton.self, label: "Rewind 5 seconds"))
        let slider = try #require(panel.descendant(UISlider.self, label: "Song position"))
        #expect(rewind.configuration?.image != nil)
        for control in [play, rewind, slider] as [UIControl] {
            let rect = control.convert(control.bounds, to: panel)
            #expect(rect.height >= 44 && rect.width >= 44)
            let hit = try #require(panel.hitTest(CGPoint(x: rect.midX, y: rect.midY), with: nil))
            #expect(hit.isDescendant(of: control))
        }
        play.sendActions(for: .touchUpInside)
        #expect(player.playbackState == .playing)
        #expect(play.accessibilityLabel == "Pause")
        rewind.sendActions(for: .touchUpInside)
        #expect(player.currentPlaybackTime == 58)
        #expect(player.playbackState == .playing)
        play.sendActions(for: .touchUpInside)
        #expect(player.playbackState == .paused)
        #expect(play.accessibilityLabel == "Play")
        slider.sendActions(for: .touchDown)
        slider.value = 90
        slider.sendActions(for: .valueChanged)
        #expect(slider.accessibilityValue == "1:30 of 2:38")
        #expect(player.currentPlaybackTime == 58)
        slider.sendActions(for: .touchUpOutside)
        #expect(player.currentPlaybackTime == 90)
        slider.sendActions(for: .touchDown)
        slider.value = 47
        slider.sendActions(for: .valueChanged)
        slider.sendActions(for: .touchCancel)
        #expect(slider.value == 90)
        #expect(player.currentPlaybackTime == 90)
        slider.value = 3
        slider.sendActions(for: .valueChanged)
        #expect(player.currentPlaybackTime == 3)
        #expect(slider.accessibilityValue == "0:03 of 2:38")
        rewind.sendActions(for: .touchUpInside)
        #expect(player.currentPlaybackTime == 0)
        play.sendActions(for: .touchUpInside)
        player.currentPlaybackTime = 9.5
        panel.finishPreview()
        #expect(player.playbackState == .paused)
        #expect(player.currentPlaybackTime == 9.5)
        #expect(Current.musicSyncSubject.value == sync)
    }

    @Test("An untouched song keeps playing and a stale drag cannot seek a new track")
    @MainActor
    func musicTrackChange() throws {
        let player = PreviewPlayer()
        player.play()
        let panel = MusicPlaybackView(keyboardHeight: 347, player: player)
        panel.configure(artwork: nil, title: "Song", artist: nil, position: 63, duration: 158)
        let slider = try #require(panel.descendant(UISlider.self))
        slider.sendActions(for: .touchDown)
        slider.value = 14
        slider.sendActions(for: .valueChanged)
        player.currentPlaybackTime = 1
        panel.configure(artwork: nil, title: "Next", artist: nil, position: 1, duration: 100)
        slider.sendActions(for: .touchUpInside)
        #expect(player.currentPlaybackTime == 1)
        #expect(slider.value == 1)
        panel.configure(artwork: nil, title: "Live", artist: nil, position: .nan, duration: .infinity)
        #expect(slider.superview?.isHidden == true)
        #expect(panel.descendant(UIButton.self, label: "Rewind 5 seconds")?.isEnabled == false)
        panel.finishPreview()
        #expect(player.playbackState == .playing)
    }

    @Test("Closing the editor highlights only attached edits, and clearing them restores monochrome")
    @MainActor
    func attachmentColors() async throws {
        let previousMode = Current.editingSubject.value
        let previousSync = Current.musicSyncSubject.value
        defer {
            Current.editingSubject.send(previousMode)
            Current.musicSyncSubject.send(previousSync)
        }
        Current.editingSubject.send(.keyboard)
        let overlay = CameraOverlayView()
        let text = try #require(overlay.descendant(TextOverlayView.self))
        let caption = try #require(overlay.descendant(UIButton.self, label: "Text"))
        let music = try #require(overlay.descendant(UIButton.self, label: "Music Sync"))
        let draw = try #require(overlay.descendant(UIButton.self, label: "Draw"))
        text.text = "Hey"
        Current.musicSyncSubject.send(true)
        Current.editingSubject.send(.none)
        var deadline = ContinuousClock.now + .seconds(10)
        while (!caption.isSelected || !music.isSelected), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(caption.tintColor == CameraEditorTool.text.color)
        #expect(music.tintColor == .systemRed)
        #expect(!draw.isSelected && draw.tintColor == .label)
        overlay.clearEdits()
        #expect(!caption.isSelected && caption.tintColor == .label)
        #expect(music.isSelected)
        Current.musicSyncSubject.send(false)
        deadline = ContinuousClock.now + .seconds(10)
        while music.isSelected, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(music.tintColor == .label)
    }

    @Test("Flipping during recording preserves the active capture")
    @MainActor
    func flipDuringRecording() throws {
        let overlay = CameraOverlayView()
        let preview = try #require(overlay.descendant(UIView.self, label: "Camera preview"))
        let flip = try #require(preview.accessibilityCustomActions?.first { $0.name == "Flip camera" })
        let start = Current.activeCameraSubject.value
        let action = Current.mediaActionSubject.value
        defer {
            Current.activeCameraSubject.send(start)
            Current.mediaActionSubject.send(action)
        }
        Current.mediaActionSubject.send(.captureVideoStart)
        #expect(flip.actionHandler?(flip) == true)
        #expect(Current.activeCameraSubject.value != start)
        #expect(Current.mediaActionSubject.value == .captureVideoStart)
        #expect(flip.actionHandler?(flip) == true)
        #expect(Current.activeCameraSubject.value == start)
    }

    @Test("The live preview stays full-size during the hardware switch")
    @MainActor
    func blurOnlyFlip() async throws {
        let preview = CameraPreviewView(session: AVCaptureSession())
        var switched = false
        preview.animateCameraFlip(reduceMotion: false) {
            #expect(preview.isFlipBlurVisible)
            #expect(CATransform3DIsIdentity(preview.previewLayerTransform))
            switched = true
        }
        let deadline = ContinuousClock.now + .seconds(10)
        while !switched, ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(5)) }
        #expect(switched)
    }

    @Test("Rapidly interrupted camera flips settle cleanly at identity with blur hidden")
    @MainActor
    func rapidInterruptedFlipsSettleCleanly() async throws {
        let preview = CameraPreviewView(session: AVCaptureSession())
        preview.frame = CGRect(x: 0, y: 0, width: 390, height: 600)
        preview.layoutIfNeeded()

        let completedSwitches = Mutex<[AVCaptureDevice.Position]>([])
        preview.animateCameraFlip(reduceMotion: false) {
            try? await Task.sleep(for: .milliseconds(30))
            completedSwitches.withLock { $0.append(.front) }
        }
        try await Task.sleep(for: .milliseconds(40))
        preview.animateCameraFlip(reduceMotion: false) {
            try? await Task.sleep(for: .milliseconds(20))
            completedSwitches.withLock { $0.append(.back) }
        }

        // Wait for the second flip to finish its reveal phase cleanly under parallel test load.
        let deadline = ContinuousClock.now + .seconds(10)
        while preview.isFlipBlurVisible || !CATransform3DEqualToTransform(preview.previewLayerTransform, CATransform3DIdentity) || completedSwitches.withLock({ $0.last }) != .back {
            if ContinuousClock.now >= deadline { break }
            try await Task.sleep(for: .milliseconds(25))
        }

        #expect(completedSwitches.withLock { $0.last } == .back)
        #expect(!preview.isFlipBlurVisible)
        #expect(CATransform3DEqualToTransform(preview.previewLayerTransform, CATransform3DIdentity))
    }

    @Test("Reduced motion camera flip keeps transform at identity and clears blur")
    @MainActor
    func reducedMotionFlipKeepsIdentityTransform() async throws {
        let preview = CameraPreviewView(session: AVCaptureSession())
        preview.frame = CGRect(x: 0, y: 0, width: 390, height: 600)
        preview.layoutIfNeeded()

        let didSwitch = Mutex(false)
        preview.animateCameraFlip(reduceMotion: true) {
            try? await Task.sleep(for: .milliseconds(20))
            didSwitch.withLock { $0 = true }
        }

        let deadline = ContinuousClock.now + .seconds(10)
        while !didSwitch.withLock({ $0 }) || preview.isFlipBlurVisible {
            if ContinuousClock.now >= deadline { break }
            try await Task.sleep(for: .milliseconds(25))
        }

        #expect(didSwitch.withLock { $0 })
        #expect(!preview.isFlipBlurVisible)
        #expect(CATransform3DEqualToTransform(preview.previewLayerTransform, CATransform3DIdentity))
    }

    @Test("The glass fades in once, then only the unread digits transition")
    @MainActor
    func unreadArrivals() throws {
        let button = UnreadTapsButton(frame: .zero)
        let spinner = UnreadTapsButton.makeLoadingIndicator()
        #expect(spinner.isAnimating)
        #expect(spinner.color == UIColor.systemRed)
        #expect(spinner.color == button.configuration?.baseBackgroundColor)

        button.update(count: 1, reduceMotion: false)
        let entry = try #require(button.layer.animation(forKey: "arrival") as? CABasicAnimation)
        #expect(entry.keyPath == "opacity")
        #expect(button.accessibilityValue == "1")
        #expect(button.intrinsicContentSize == CGSize(width: 44, height: 44))
        #expect(button.layer.shadowOpacity == 0)
        #expect(button.transform == .identity)
        let digits = try #require(button.subviews.first { $0 is UIContentView })
        #expect(!digits.isUserInteractionEnabled)
        #expect(digits.accessibilityElementsHidden)

        button.layer.removeAnimation(forKey: "arrival")
        for count in [2, 3, 9, 10, 11, 11, 9, 100] {
            button.update(count: count, reduceMotion: false)
            #expect(button.accessibilityValue == String(count))
            #expect(button.layer.animation(forKey: "arrival") == nil)
            #expect(digits.superview === button)
        }
        #expect(button.intrinsicContentSize.width > 44)

        button.update(count: 101, reduceMotion: true)
        let fade = try #require(digits.layer.animation(forKey: "arrival") as? CABasicAnimation)
        #expect(fade.keyPath == "opacity")
        #expect(button.layer.animation(forKey: "arrival") == nil)
        digits.layer.removeAnimation(forKey: "arrival")
        button.update(count: 101, reduceMotion: true)
        button.update(count: 1, reduceMotion: true)
        #expect(digits.layer.animation(forKey: "arrival") == nil)
        button.update(count: 0)
        button.update(count: 1, reduceMotion: true)
        #expect(button.layer.animation(forKey: "arrival") != nil)
        #expect(button.intrinsicContentSize == CGSize(width: 44, height: 44))
    }

    @Test("The unread button stays tappable and keeps its glass during rapid arrivals and refreshes")
    @MainActor
    func unreadBar() throws {
        let camera = CameraViewController()
        let navigation = camera.navigationItem
        camera.updateInbox(.fetching)
        #expect(navigation.rightBarButtonItem?.customView is UIActivityIndicatorView)
        let urls = (0..<100).map { URL(filePath: "/test-\($0).mov") }
        camera.updateInbox(.completedFetching([urls[0]]))
        let item = try #require(navigation.rightBarButtonItem)
        let slot = try #require(item.customView as? UIStackView)
        let button = try #require(slot.arrangedSubviews.first as? UnreadTapsButton)
        #expect(item.hidesSharedBackground)
        for count in [2, 8, 9, 10, 11, 99, 100, 2] {
            camera.updateInbox(.fetching)
            camera.updateInbox(.completedFetching(Array(urls.prefix(count))))
            #expect(navigation.rightBarButtonItem === item)
            #expect(button.accessibilityValue == String(count))
            slot.frame.size = slot.systemLayoutSizeFitting(UIView.layoutFittingCompressedSize)
            slot.layoutIfNeeded()
            #expect(button.bounds.size == button.intrinsicContentSize)
            #expect(button.hitTest(CGPoint(x: 22, y: 22), with: nil) === button)
        }
        camera.updateInbox(.completedFetching([]))
        #expect(navigation.rightBarButtonItem == nil)
        camera.updateInbox(.completedFetching([urls[99]]))
        #expect(button.accessibilityValue == "1")
        #expect(button.layer.animation(forKey: "arrival") != nil)
    }

    @Test("Music and Draw use the same keyboard height and follow keyboard resizing")
    @MainActor
    func editorModeHeight() {
        let panel = MusicPlaybackView(keyboardHeight: 347)
        #expect(panel.bounds.height == 347)
        let air = CGSize(width: 420, height: 912)
        let pro = CGSize(width: 402, height: 874)
        let measured = CGSize(width: 420, height: 368)
        #expect(CameraEditorBar.panelHeight(in: air, measuredKeyboard: nil) == 347)
        #expect(CameraEditorBar.panelHeight(in: pro, measuredKeyboard: nil) == 328)
        #expect(CameraEditorBar.panelHeight(in: air, measuredKeyboard: measured) == 368)
        #expect(CameraEditorBar.panelHeight(in: pro, measuredKeyboard: measured) == 328)

        let parent = UIView(frame: CGRect(x: 0, y: 0, width: 420, height: 912))
        let bar = CameraEditorBar { Current.editingSubject.send($0) }
        parent.addSubview(bar)
        let aboveKeyboard = bar.bottomAnchor.constraint(equalTo: parent.bottomAnchor, constant: -357)
        aboveKeyboard.priority = .defaultHigh
        NSLayoutConstraint.activate([
            bar.centerXAnchor.constraint(equalTo: parent.centerXAnchor),
            bar.widthAnchor.constraint(equalToConstant: 388),
            bar.heightAnchor.constraint(equalToConstant: 44),
            aboveKeyboard,
        ])
        func layout(_ mode: EditState, keyboardHeight: CGFloat) {
            bar.show(mode)
            aboveKeyboard.constant = -keyboardHeight - 10
            // This detached host has no window to schedule a layout pass.
            parent.setNeedsLayout()
            parent.layoutIfNeeded()
        }
        layout(.keyboard, keyboardHeight: 347)
        let reference = bar.frame
        #expect(reference.maxY == 555)
        layout(.drawing, keyboardHeight: 347)
        #expect(bar.frame == reference)
        layout(.music, keyboardHeight: 347)
        #expect(bar.frame == reference)
        layout(.drawing, keyboardHeight: 381)
        #expect(bar.frame.maxY == 521)
        layout(.keyboard, keyboardHeight: 381)
        #expect(bar.frame.maxY == 521)
    }

    @Test("Sensors aligns with the Draw, Music and Text row and editor symbols stay white",
          arguments: [320, 375, 402, 420])
    @MainActor
    func cameraTools(width: Int) throws {
        // Other suites exercise the shared music provider. Start with all
        // three tools inactive for this synchronous layout check.
        let originalSync = Current.musicSyncSubject.value
        defer { Current.musicSyncSubject.send(originalSync) }
        Current.musicSyncSubject.send(false)
        let overlay = CameraOverlayView()
        let host = UIView(frame: CGRect(x: 0, y: 0, width: CGFloat(width), height: 540))
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor),
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor)
        ])
        host.layoutIfNeeded()
        #expect(overlay.bounds.width == CGFloat(width))
        let bar = CameraEditorBar { Current.editingSubject.send($0) }
        let selector = try #require(bar.descendant(UISegmentedControl.self))
        let sensors = try #require(overlay.descendant(UIButton.self, label: "Sensors"))
        #expect(sensors.currentImage == UIImage(systemName: "dot.radiowaves.left.and.right"))
        for oldLabel in ["Include motion activity", "Include local weather", "Include location", "Keep edits between sends"] {
            #expect(overlay.descendant(UIButton.self, label: oldLabel) == nil)
        }
        let previous = Current.editingSubject.value
        defer { Current.editingSubject.send(previous) }
        let left = sensors.convert(sensors.bounds, to: overlay)
        #expect(left.minX == 12)
        #expect(left.maxY == overlay.bounds.maxY - 12)
        let tools = try ["Draw", "Music Sync", "Text"].map { name in
            try #require(overlay.descendant(UIButton.self, label: name))
        }
        for control in [sensors] + tools {
            let configuration = try #require(control.configuration)
            let glass = try #require(configuration.background.customView as? UIVisualEffectView)
            #expect(glass.effect is UIGlassEffect)
            #expect(glass.bounds.size == CGSize(width: 40, height: 40))
            #expect(control.bounds.size == CGSize(width: 48, height: 48))
            #expect(!glass.isUserInteractionEnabled)
            #expect(control.layer.shadowOpacity == 0)
        }
        var previousRight = left.maxX
        for tool in tools {
            let frame = tool.convert(tool.bounds, to: overlay)
            #expect(frame.minX >= previousRight + 16)
            #expect(frame.midY == left.midY)
            previousRight = frame.maxX
        }
        #expect(previousRight == overlay.bounds.maxX - 12)

        let modes: [EditState] = [.drawing, .music, .keyboard]
        for (index, name) in ["Draw", "Music Sync", "Text"].enumerated() {
            let button = try #require(overlay.descendant(UIButton.self, label: name))
            #expect(button.tintColor == .label)
            bar.show(modes[index])
            for segment in modes.indices {
                let icon = try #require(selector.imageForSegment(at: segment))
                let symbol = CameraEditorTool.all[segment].symbol
                let white = UIImage(systemName: symbol)?.withTintColor(.white, renderingMode: .alwaysOriginal)
                #expect(icon.renderingMode == .alwaysOriginal)
                #expect(icon == white)
            }
            #expect(selector.selectedSegmentIndex == index)
            selector.sendActions(for: .valueChanged)
            #expect(Current.editingSubject.value == modes[index])
        }
    }

    // Wait for the camera’s Combine subscriptions scheduled on the main queue.
    @MainActor
    private func flushCameraUpdates() async {
        await withCheckedContinuation { continuation in
            DispatchQueue.main.async { continuation.resume() }
        }
    }

    @Test("Group page dots stay free of a toolbar bezel and follow taps and swipes")
    @MainActor
    func groupPageDots() async throws {
        let previous = Current.cloudKitGroupsSubject.value
        defer { Current.cloudKitGroupsSubject.send(previous) }
        Current.cloudKitGroupsSubject.send([CKRecord(recordType: .group)])
        let camera = CameraViewController()
        camera.loadViewIfNeeded()
        camera.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        camera.view.layoutIfNeeded()
        let dots = camera.contactPageControl
        let item = try #require(camera.toolbarItems?.first { $0.customView === dots })
        let grid = try #require(camera.view.descendant(ContactsCollectionView.self))
        await flushCameraUpdates()
        #expect(dots.numberOfPages == 1)
        #expect(!dots.isHidden)
        #expect(dots.backgroundStyle == .automatic)
        #expect(item.hidesSharedBackground)

        Current.cloudKitGroupsSubject.send((0..<17).map { _ in CKRecord(recordType: .group) })
        await flushCameraUpdates()
        grid.layoutIfNeeded()
        #expect(dots.numberOfPages == 3)
        #expect(item.hidesSharedBackground)
        dots.currentPage = 2
        dots.sendActions(for: .valueChanged)
        let scrollDeadline = ContinuousClock.now + .seconds(10)
        while abs(grid.contentOffset.x - grid.bounds.width * 2) >= 1, ContinuousClock.now < scrollDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(abs(grid.contentOffset.x - grid.bounds.width * 2) < 1)
        grid.contentOffset.x = grid.bounds.width
        camera.scrollViewDidEndDecelerating(grid)
        #expect(dots.currentPage == 1)
        grid.isScrollEnabled = false
        dots.currentPage = 0
        dots.sendActions(for: .valueChanged)
        #expect(dots.currentPage == 1)
        #expect(grid.contentOffset.x == grid.bounds.width)
    }

    @Test("Camera glass leaves the space between controls, the editor and the watermark clear")
    @MainActor
    func cameraControlContrast() async throws {
        let previous = Current.editingSubject.value
        defer { Current.editingSubject.send(previous) }
        Current.editingSubject.send(.none)
        let overlay = CameraOverlayView()
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 390, height: 600))
        overlay.sensors.configure(groups: [CKRecord(recordType: "Group")], account: UUID().uuidString)
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.widthAnchor.constraint(equalTo: host.widthAnchor),
            overlay.heightAnchor.constraint(equalTo: host.heightAnchor),
            overlay.centerXAnchor.constraint(equalTo: host.centerXAnchor),
            overlay.centerYAnchor.constraint(equalTo: host.centerYAnchor)
        ])
        host.layoutIfNeeded()
        let buttons = try ["Sensors", "Draw", "Music Sync", "Text"].map { label in
            try #require(overlay.descendant(UIButton.self, label: label))
        }
        let frames = buttons.map { $0.convert($0.bounds, to: overlay) }
        for (button, frame) in zip(buttons, frames) {
            #expect(overlay.hitTest(CGPoint(x: frame.midX, y: frame.midY), with: nil) === button)
        }
        #expect(overlay.captureWatermarkImage() == nil)

        // Sample the white preview outside the glass and between adjacent buttons.
        func brightness(_ x: CGFloat, _ y: CGFloat) throws -> UInt8 {
            let pixel = try #require(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8,
                                               bytesPerRow: 4, space: CGColorSpaceCreateDeviceRGB(),
                                               bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
            pixel.setFillColor(UIColor.white.cgColor)
            pixel.fill(CGRect(x: 0, y: 0, width: 1, height: 1))
            pixel.translateBy(x: -x, y: -y)
            overlay.layer.render(in: pixel)
            let data = try #require(pixel.data)
            return data.load(as: UInt8.self)
        }

        for (left, right) in zip(frames, frames.dropFirst()) {
            #expect(try brightness((left.maxX + right.minX) / 2, left.midY) == 255)
        }
        for frame in frames {
            #expect(try brightness(frame.midX, frame.minY - 8) == 255)
        }
        Current.editingSubject.send(.drawing)
        await flushCameraUpdates()
        for frame in frames {
            #expect(try brightness(frame.midX, frame.midY) == 255)
        }
    }

    @Test("Camera zoom presets stay accessible without a visible zoom control")
    @MainActor
    func zoomWithoutReadout() throws {
        let overlay = CameraOverlayView()
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 390, height: 600))
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor),
        ])
        host.layoutIfNeeded()

        #expect(overlay.descendant(UIButton.self, label: "Camera zoom") == nil)
        #expect(overlay.descendant(UIButton.self, label: "Flip camera") == nil)
        let gestures = overlay.gestureRecognizers?.compactMap { $0 as? UITapGestureRecognizer }
        #expect(gestures?.contains { $0.numberOfTapsRequired == 2 && $0.isEnabled } == true)
        let preview = try #require(overlay.descendant(UIView.self, label: "Camera preview"))
        #expect(preview.accessibilityCustomActions?.contains { $0.name == "Cycle camera zoom" } == true)
        #expect(overlay.captureWatermarkImage() == nil)
    }
}

private nonisolated final class SpotifyFixtureProtocol: URLProtocol, @unchecked Sendable {
    static let commands = Mutex<[String]>([])
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        guard let url = request.url else { return }
        let status: Int
        let body: String
        if url.absoluteString == "https://accounts.spotify.com/api/token", request.httpMethod == "POST" {
            status = 200
            body = #"{"access_token":"mock","expires_in":3600,"refresh_token":"rotated"}"#
        } else if url.host == "open.spotify.com", url.path == "/oembed" {
            status = 200
            body = #"{"title":"Preview"}"#
        } else if url.host == "api.spotify.com", request.value(forHTTPHeaderField: "Authorization") == "Bearer mock" {
            switch (request.httpMethod, url.path, url.query) {
            case ("GET", "/v1/tracks/11dFghVXANMlKmJXsNCbNl", nil):
                status = 200
                body = """
                {"id":"11dFghVXANMlKmJXsNCbNl","name":"Example","duration_ms":180000,"type":"track",
                "artists":[{"name":"Singer"},{"name":"Guest"}],"album":{"images":[]}}
                """
            case ("GET", "/v1/me/player", nil):
                status = 200
                body = """
                {"device":{"id":"phone","is_private_session":false,"is_restricted":false},"is_playing":true,"progress_ms":10000,
                "item":{"id":"11dFghVXANMlKmJXsNCbNl","name":"Example","duration_ms":180000,"type":"track",
                "artists":[{"name":"Artist"}],"album":{"images":[]}}}
                """
            case ("PUT", "/v1/me/player/play", nil) where request.value(forHTTPHeaderField: "Content-Type") == "application/json":
                var bytes = request.httpBody ?? Data()
                if let stream = request.httpBodyStream {
                    stream.open()
                    defer { stream.close() }
                    var buffer = [UInt8](repeating: 0, count: 512)
                    let count = stream.read(&buffer, maxLength: buffer.count)
                    if count > 0 { bytes = Data(buffer.prefix(count)) }
                }
                let payload = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any]
                status = payload?["uris"] as? [String] == ["spotify:track:11dFghVXANMlKmJXsNCbNl"] ? 204 : 403
                if let ms = payload?["position_ms"] as? Int {
                    Self.commands.withLock { $0.append("start@\(ms)") }
                }
                body = ""
            case ("PUT", "/v1/me/player/pause", "device_id=phone"):
                Self.commands.withLock { $0.append("pause phone") }
                status = 204
                body = ""
            case ("PUT", "/v1/me/player/play", nil), ("PUT", "/v1/me/player/pause", nil),
                 ("PUT", "/v1/me/player/seek", "position_ms=5000"):
                status = 204
                body = ""
            default:
                status = 403
                body = ""
            }
        } else {
            status = 400
            body = ""
        }
        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        if !body.isEmpty { client?.urlProtocol(self, didLoad: Data(body.utf8)) }
        client?.urlProtocolDidFinishLoading(self)
    }
}

@Suite("Spotify and music provider selection", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
@MainActor
struct SpotifyTests {
    private let id = "11dFghVXANMlKmJXsNCbNl"

    @Test func providerSelectionRespectsOverridesAndPlayback() {
        func choose(_ selection: MusicProvider, apple: Bool, spotify: Bool, installed: Bool = true) -> MusicProvider {
            selection.resolve(applePlaying: apple, spotifyConnected: spotify,
                              appleInstalled: installed, spotifyInstalled: true)
        }
        #expect(choose(.automatic, apple: true, spotify: true) == .appleMusic)
        #expect(choose(.automatic, apple: false, spotify: true) == .spotify)
        #expect(choose(.automatic, apple: false, spotify: false) == .appleMusic)
        #expect(choose(.automatic, apple: false, spotify: false, installed: false) == .spotify)
        #expect(choose(.appleMusic, apple: false, spotify: true) == .appleMusic)
        #expect(choose(.spotify, apple: true, spotify: false) == .spotify)
        #expect(MusicProvider.appleMusic.icon != nil && MusicProvider.spotify.icon != nil)
        #expect(SpotifyClient.shared.isConfigured)
    }

    @Test func refreshAndRemoteControlsUseOnlyTheConnectedAccount() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SpotifyFixtureProtocol.self]
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let key = "com.joeblau.flashpaper.spotify.refresh." + clientID
        let store = GenericPasswordStore()
        try store.storeKey(SymmetricKey(data: Data("fixture".utf8)), account: key)
        defer { try? store.deleteKey(account: key) }
        let client = SpotifyClient(clientID: clientID, configuration: config)
        #expect(client.isConnected)
        let playback = try await client.playback()
        #expect(playback?.track?.artist == "Artist")
        #expect(playback?.track?.id.value == id)
        let rotated: SymmetricKey? = try store.readKey(account: key)
        #expect(rotated?.rawRepresentation == Data("rotated".utf8))
        try await client.send(.pause)
        try await client.send(.seek(5000))
        try await client.send(.play)
        let selected = try #require(SpotifyTrackID(id))
        try await client.send(.start(selected))
        let different = try #require(SpotifyTrackID("4uLU6hMCjMI75M1A2tKUQC"))
        await #expect(throws: SpotifyError.restricted) { try await client.send(.start(different)) }
        #expect(client.isConnected)
        await #expect(throws: SpotifyError.restricted) { try await client.send(.seek(7000)) }
        try client.disconnect()
        #expect(!client.isConnected)
        let deleted: SymmetricKey? = try store.readKey(account: key)
        #expect(deleted == nil)
        await #expect(throws: SpotifyError.signIn) { try await client.send(.pause) }
    }

    @Test func restoredAccountStaysConnectedWithoutPlaybackAndUpdatesBothViewsOnDisconnect() throws {
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let key = "com.joeblau.flashpaper.spotify.refresh." + clientID
        let store = GenericPasswordStore()
        try store.storeKey(SymmetricKey(data: Data("saved".utf8)), account: key)
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let pasted = MusicProvider.pastedLink
        defer {
            try? store.deleteKey(account: key)
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment, pasted: pasted) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        let client = SpotifyClient(clientID: clientID)
        let settings = MusicSettingsViewController(client: client)
        settings.loadViewIfNeeded()
        let status = IndexPath(row: 0, section: 1)
        func accountText() -> String? {
            let row = settings.tableView(settings.tableView, cellForRowAt: status)
            return (row.contentConfiguration as? UIListContentConfiguration)?.text
        }
        #expect(accountText() == "Connected")
        settings.tableView(settings.tableView, didSelectRowAt: status)
        #expect(client.isConnected)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
        panel.receive(.state(nil, canSeek: false))
        let connected = try #require(panel.descendant(UILabel.self, label: "Spotify connected"))
        #expect(!connected.isHidden)
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") == nil)
        let track = SpotifyTrack(id: try #require(SpotifyTrackID(id)), title: "National Treasures", artist: nil, artworkURL: nil)
        MusicProvider.attach(track, pasted: true)
        panel.receive(.state(nil, canSeek: false))
        #expect(panel.descendant(UIButton.self, label: "Play in Spotify") != nil)
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") == nil)
        #expect(!connected.isHidden)
        try client.disconnect()
        #expect(connected.isHidden)
        #expect(accountText() == "Connect Spotify")
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") != nil)
    }

    @Test func pastedURLsAndTextShareOnlyTheCanonicalTrack() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SpotifyFixtureProtocol.self]
        let client = SpotifyClient(clientID: "", configuration: config)
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        defer {
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment) }
            Current.musicSyncSubject.send(originalSync)
        }
        let link = "https://open.spotify.com/track/\(id)?si=ignored"
        for source in [NSItemProvider(object: link as NSString), NSItemProvider(object: URL(string: link)! as NSURL)] {
            MusicProvider.clearAttachment()
            let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
            panel.paste(itemProviders: [source])
            let deadline = ContinuousClock.now + .seconds(10)
            while MusicProvider.attachedSpotify?.title != "Preview", ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
            let song = try #require(MusicProvider.attachedSpotify)
            #expect(song.title == "Preview")
            #expect(song.metadata.songId == "spotify:track:\(id)")
            let toggle = try #require(panel.descendant(UISwitch.self, label: L10n.titleMusicSync))
            #expect(toggle.isEnabled && toggle.isOn)
            toggle.isOn = false
            toggle.sendActions(for: .valueChanged)
            #expect(MusicProvider.attachedSpotify == nil && !Current.musicSyncSubject.value)
        }
    }

    @Test func spotifyAuthorizationRoutesOnlyToTheRegisteredCallback() {
        let callback = SpotifyAuthorization.redirect
        #expect(SpotifyPhoneLogin.isCallback(URL(string: callback + "?code=example&state=example")!))
        #expect(!SpotifyPhoneLogin.isCallback(URL(string: callback + ".invalid?code=example")!))
        #expect(!SpotifyPhoneLogin.isCallback(URL(string: callback + "/other")!))
        #expect(!SpotifyPhoneLogin.isCallback(URL(string: "https://example.com/callback")!))
    }

    @Test func automaticOffersSpotifyForOtherAudioOnlyWhenInstalled() {
        for installed in [false, true] {
            let choice = MusicProvider.automatic.resolve(applePlaying: false, spotifyConnected: false,
                                                         appleInstalled: true, spotifyInstalled: installed,
                                                         otherAudioPlaying: true)
            #expect(choice == (installed ? MusicProvider.spotify : .appleMusic))
        }
        #expect(MusicProvider.automatic.resolve(applePlaying: true, spotifyConnected: true,
                                               appleInstalled: true, spotifyInstalled: true, otherAudioPlaying: true) == .appleMusic)
    }

    @Test func nowPlayingUpdatesShowTransportAndKeepPastedLinksPinned() throws {
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let pasted = MusicProvider.pastedLink
        defer {
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment, pasted: pasted) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        let client = SpotifyClient(clientID: UUID().uuidString.replacingOccurrences(of: "-", with: ""))
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
        panel.frame.size.width = 375
        panel.layoutIfNeeded()
        #expect(panel.descendant(UIButton.self, label: "Connect Spotify") != nil)
        func state(_ track: String, playing: Bool) -> SpotifyPlayback {
            SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                            item: .init(id: track, name: track, type: "track", duration_ms: 140000,
                                        artists: [.init(name: "Singer")], album: nil),
                            progress_ms: 34000, is_playing: playing)
        }
        let first = state(id, playing: true)
        panel.receive(.state(first, canSeek: true))
        let toggle = try #require(panel.descendant(UISwitch.self, label: L10n.titleMusicSync))
        let slider = try #require(panel.descendant(UISlider.self, label: "Spotify song position"))
        #expect(panel.descendant(UIButton.self, label: "Pause") != nil)
        #expect(slider.value == 34 && slider.isEnabled)
        #expect(toggle.isEnabled && !toggle.isOn)
        #expect(MusicProvider.attachedSpotify == nil)
        toggle.isOn = true
        toggle.sendActions(for: .valueChanged)
        #expect(MusicProvider.attachedSpotify?.id.value == id)
        let next = state("4uLU6hMCjMI75M1A2tKUQC", playing: false)
        panel.receive(.state(next, canSeek: false))
        #expect(panel.descendant(UIButton.self, label: "Play") != nil)
        #expect(!slider.isEnabled)
        #expect(MusicProvider.attachedSpotify?.id == next.track?.id)
        panel.receive(.state(nil, canSeek: false))
        #expect(!toggle.isEnabled && MusicProvider.attachedSpotify == nil)
        MusicProvider.attach(try #require(first.track), pasted: true)
        panel.receive(.state(next, canSeek: true))
        #expect(MusicProvider.attachedSpotify?.id.value == id)
        // The pinned track keeps its duration, but it cannot seek the other song.
        #expect(slider.superview?.isHidden == false)
        #expect(!slider.isEnabled && slider.value == 0 && slider.maximumValue == 140)
    }

    @Test func nowPlayingIsAutomaticAndCanReplaceAPinnedSong() throws {
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let pasted = MusicProvider.pastedLink
        defer {
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment, pasted: pasted) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        let panel = SpotifyMusicView(keyboardHeight: 347, client: SpotifyClient(clientID: ""))
        let options = try #require(panel.descendant(UIButton.self, label: "Spotify options"))
        let playing = SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                                      item: .init(id: id, name: "Live song", type: "track", duration_ms: 120000,
                                                  artists: [.init(name: "Live artist")], album: nil),
                                      progress_ms: 21000, is_playing: true)
        panel.receive(.state(playing, canSeek: true))
        #expect(panel.title.text == "Live song" && panel.artist.text == "Live artist")
        #expect(!panel.toggle.isOn && MusicProvider.attachedSpotify == nil)
        let pinned = SpotifyTrack(id: try #require(SpotifyTrackID("4uLU6hMCjMI75M1A2tKUQC")),
                                  title: "Pinned song", artist: "Other artist", artworkURL: nil)
        MusicProvider.attach(pinned, pasted: true)
        panel.receive(.state(playing, canSeek: false))
        let cover = try #require(UIImage(systemName: "music.note"))
        panel.receive(.artwork(try #require(SpotifyTrackID(id)), cover))
        #expect(panel.title.text == "Pinned song")
        let titles = options.menu?.children.map(\.title)
        #expect(titles == ["Use Now Playing", "Paste Song Link"])
        panel.useNowPlaying()
        #expect(!MusicProvider.pastedLink && MusicProvider.attachedSpotify?.id.value == id)
        #expect(panel.title.text == "Live song" && panel.artist.text == "Live artist")
        #expect(panel.cover.image === cover)
        #expect(!panel.scrubber.isEnabled && panel.scrubber.value == 21)
        #expect(panel.toggle.isOn)
        panel.receive(.state(nil, canSeek: false))
        #expect(MusicProvider.attachedSpotify == nil && !panel.toggle.isOn)
    }

    @Test func pastedSongHasCreditsAndPreviewsFromTheChosenPosition() async throws {
        let clientID = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let store = GenericPasswordStore()
        let key = "com.joeblau.flashpaper.spotify.refresh." + clientID
        try store.storeKey(SymmetricKey(data: Data("fixture".utf8)), account: key)
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let pasted = MusicProvider.pastedLink
        defer {
            try? store.deleteKey(account: key)
            MusicProvider.clearAttachment()
            if let attachment { MusicProvider.attach(attachment, pasted: pasted) }
            Current.musicSyncSubject.send(originalSync)
        }
        MusicProvider.clearAttachment()
        SpotifyFixtureProtocol.commands.withLock { $0.removeAll() }
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [SpotifyFixtureProtocol.self]
        let client = SpotifyClient(clientID: clientID, configuration: config)
        let panel = SpotifyMusicView(keyboardHeight: 347, client: client)
        panel.frame.size.width = 420
        panel.pasteLink("spotify:track:" + id)
        var deadline = ContinuousClock.now + .seconds(10)
        while MusicProvider.attachedSpotify?.artist == nil, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let snapshot = MovieMetadataSnapshot.capture(group: "Test")
        #expect(snapshot.music?.title == "Example")
        #expect(snapshot.music?.artist == "Singer, Guest")
        #expect(snapshot.music?.clip == nil)
        #expect(panel.heading.text == L10n.titleMusicSync)
        #expect(panel.artist.text == "Singer, Guest")
        panel.layoutIfNeeded()
        let apple = MusicPlaybackView(keyboardHeight: 347, player: PreviewPlayer())
        apple.frame = panel.frame
        apple.configure(artwork: nil, title: "Example", artist: "Singer, Guest", position: 0, duration: 180)
        apple.layoutIfNeeded()
        for (lhs, rhs) in [(panel.cover, apple.cover), (panel.playPause, apple.playPause),
                           (panel.rewind, apple.rewind), (panel.scrubber, apple.scrubber)] as [(UIView, UIView)] {
            let rect = lhs.convert(lhs.bounds, to: panel)
            #expect(rect == rhs.convert(rhs.bounds, to: apple))
            #expect(rect.height >= 44 && rect.width >= 44)
        }
        let slider = panel.scrubber
        #expect(slider.isEnabled && slider.maximumValue == 180)
        slider.value = 26
        slider.sendActions(for: .valueChanged)
        panel.rewind.sendActions(for: .touchUpInside)
        #expect(slider.accessibilityValue == "0:21 of 3:00")
        slider.sendActions(for: .touchDown)
        slider.value = 44
        slider.sendActions(for: .valueChanged)
        slider.sendActions(for: .touchCancel)
        #expect(slider.value == 21)
        #expect(client.previewID == nil)
        panel.playPause.sendActions(for: .touchUpInside)
        deadline = ContinuousClock.now + .seconds(10)
        while !panel.playPause.isSelected, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(client.previewID?.value == id)
        #expect(panel.playPause.isSelected)
        client.finishPreview()
        client.finishPreview()
        deadline = ContinuousClock.now + .seconds(10)
        while SpotifyFixtureProtocol.commands.withLock({ $0.count }) < 2, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let commands = SpotifyFixtureProtocol.commands.withLock { $0 }
        #expect(commands == ["start@21000", "pause phone"])
        #expect(client.previewID == nil)
    }

    @Test func externalTrackChangesEndPreviewOwnershipAndCancelScrubs() throws {
        let client = SpotifyClient(clientID: "")
        let panel = SpotifyMusicView(keyboardHeight: 328, client: client)
        let first = try #require(SpotifyTrackID(id))
        func state(_ id: String) -> SpotifyPlayback {
            SpotifyPlayback(device: .init(is_private_session: false, is_restricted: false),
                            item: .init(id: id, name: "Title", type: "track", duration_ms: 72000,
                                        artists: [.init(name: "Artist")], album: nil),
                            progress_ms: 2300, is_playing: true)
        }
        panel.receive(.state(state(id), canSeek: true))
        #expect(client.previewID == nil)
        client.beginPreview(first, device: nil)
        panel.scrubber.sendActions(for: .touchDown)
        panel.scrubber.value = 40
        panel.scrubber.sendActions(for: .valueChanged)
        panel.receive(.state(state("4uLU6hMCjMI75M1A2tKUQC"), canSeek: true))
        panel.scrubber.sendActions(for: .touchUpInside)
        #expect(panel.scrubber.value == 2.3)
        #expect(client.previewID == nil)
    }

    @Test func onlySpotifyTrackLinksAreAccepted() throws {
        let track = try #require(SpotifyTrackID(id))
        for link in ["spotify:track:\(id)", "https://open.spotify.com/track/\(id)?si=ignored",
                     "https://open.spotify.com/intl-es/track/\(id)"] {
            #expect(SpotifyTrackID(link: link) == track)
        }
        for link in ["spotify:track:1", "spotify:track:\(id)/", "https://open.spotify.com/artist/\(id)",
                     "https://open.spotify.com@evil.example/track/\(id)", "https://open.spotify.com.evil.example/track/\(id)"] {
            #expect(SpotifyTrackID(link: link) == nil)
        }
        #expect(PlaybackSong(title: "Song", artist: nil, songID: "spotify:track:invalid") == nil)
    }

    @Test func spotifySignInVerifiesTheCallbackAndPKCE() throws {
        let challenge = SpotifyAuthorization.challenge(for: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        #expect(challenge == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
        let auth = SpotifyAuthorization(clientID: "public-client")
        let redirect = SpotifyAuthorization.redirect
        let valid = try #require(URL(string: "\(redirect)?state=\(auth.state)&code=valid"))
        #expect(try auth.code(from: valid) == "valid")
        for link in ["\(redirect)?state=invalid&code=valid", "\(redirect)?state=\(auth.state)&error=access_denied",
                     "\(redirect)/different?state=\(auth.state)&code=valid"] {
            let callback = try #require(URL(string: link))
            #expect(throws: SpotifyError.self) { try auth.code(from: callback) }
        }
        let request = SpotifyAuthorization.tokenRequest(["code": "test+code&more"])
        #expect(request.httpBody == Data("code=test%2Bcode%26more".utf8))
    }

    @Test func privateListeningAndNonMusicAreExcluded() throws {
        func track(_ kind: String, hidden: Bool) throws -> SpotifyTrack? {
            let response = """
            {"device":{"is_private_session":\(hidden),"is_restricted":false},"is_playing":true,"progress_ms":5000,
            "item":{"id":"\(id)","name":"Example","duration_ms":180000,"type":"\(kind)",
            "artists":[{"name":"One"},{"name":"Two"}],"album":{"images":[]}}}
            """
            return try JSONDecoder().decode(SpotifyPlayback.self, from: Data(response.utf8)).track
        }
        #expect(try track("track", hidden: false)?.artist == "One, Two")
        #expect(try track("track", hidden: true) == nil)
        #expect(try track("episode", hidden: false) == nil)
    }

    @Test func songLinkSurvivesMovieExportWithoutStartingAppleMusic() async throws {
        let track = SpotifyTrack(id: try #require(SpotifyTrackID(id)), title: "Example", artist: "Artist", artworkURL: nil)
        let original = MusicProvider.preference
        let originalSync = Current.musicSyncSubject.value
        let attachment = MusicProvider.attachedSpotify
        let movie: MovieMetadataSnapshot
        do {
            defer {
                MusicProvider.preference = original
                if let attachment { MusicProvider.attach(attachment) }
                Current.musicSyncSubject.send(originalSync)
            }
            MusicProvider.preference = .spotify
            MusicProvider.attach(track)
            movie = MovieMetadataSnapshot.capture(group: "Example")
            #expect(movie.music?.clip == nil && !movie.syncsAppleMusic)
            #expect(!MusicProvider.syncsAppleMusic)
            MusicProvider.preference = .appleMusic
            #expect(!Current.musicSyncSubject.value && MusicProvider.attachedSpotify == nil)
        }
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mov")
        defer { try? FileManager.default.removeItem(at: file) }
        try await writeSyntheticPortraitMovie(to: file, metadata: movie.items)
        let items = try await AVURLAsset(url: file).load(.metadata)
        let parsed = await items.loadPlaybackMetadata()
        #expect(parsed.songId == track.id.uri)
        #expect(parsed.title == track.title && parsed.artist == track.artist)
        let song = try #require(PlaybackSong(title: parsed.title, artist: parsed.artist, songID: parsed.songId))
        #expect(song.musicURL == track.id.url)
    }

    @Test func spotifyCardUsesKeyboardHeightAndExplicitSharing() throws {
        let panel = SpotifyMusicView(keyboardHeight: 328, client: SpotifyClient(clientID: ""))
        panel.frame.size.width = 375
        panel.layoutIfNeeded()
        #expect(panel.bounds.height == 328)
        let toggle = try #require(panel.descendant(UISwitch.self, label: L10n.titleMusicSync))
        #expect(!toggle.isOn && !toggle.isEnabled)
        #expect(panel.descendant(UIPasteControl.self) == nil)
        let options = try #require(panel.descendant(UIButton.self, label: "Spotify options"))
        #expect(options.showsMenuAsPrimaryAction)
        let paste = try #require(options.menu?.children.compactMap { $0 as? UIAction }.first)
        #expect(paste.title == "Paste Song Link" && paste.identifier == .paste)
        panel.pasteLink("https://wrong.example/track/\(id)")
        #expect(!toggle.isOn)
    }
}

@Suite("Group icons", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct GroupIconTests {
    @Test(arguments: [false, true])
    func memberTilesFillRowsInOrderAndLeaveUnusedSlotsEmpty(thumbnail: Bool) throws {
        let red = makeSolidImage(size: CGSize(width: 6, height: 4), color: .red)
        let green = makeSolidImage(size: CGSize(width: 4, height: 6), color: .green)
        let pixel = try #require(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                          space: CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        let bytes = try #require(pixel.data).assumingMemoryBound(to: UInt8.self)
        for (count, side) in [(1, 1), (2, 2), (3, 2), (4, 2), (5, 3), (6, 3), (9, 3), (10, 4), (16, 4)] {
            #expect(GroupMemberGrid.columns(for: count) == side)
            let people = (0..<count).map { GroupMemberGrid.Portrait(photo: $0.isMultiple(of: 2) ? red : green) }
            let image = try #require(GroupIcon(mark: .members).image(members: people, thumbnail: thumbnail).cgImage)
            #expect(image.width == (thumbnail ? 144 : 512))
            let width = CGFloat(image.width) / CGFloat(side)
            let height = width
            for slot in 0..<(side * side) {
                let center = CGRect(x: (CGFloat(slot % side) + 0.5) * width,
                                    y: (CGFloat(slot / side) + 0.5) * height, width: 1, height: 1)
                let sample = try #require(image.cropping(to: center))
                pixel.draw(sample, in: CGRect(x: 0, y: 0, width: 1, height: 1))
                if slot < count {
                    let channel = bytes[slot % 2]
                    let fade = thumbnail ? 0 : max(0, (center.minY / CGFloat(image.height) - 0.58) / 0.42)
                    let expected = 255 * (1 - 0.72 * fade)
                    #expect(abs(CGFloat(channel) - expected) < 12, "Missing portrait or incorrect gradient in slot \(slot) of \(count)")
                } else {
                    #expect(bytes[0] < 80 && bytes[1] < 80 && bytes[2] < 80)
                }
            }
        }
    }

    @Test func memberGridSizesUseOnlyTheOtherPeopleInTheGroup() {
        let members = (0..<18).map { index in
            GroupMemberGrid.Member(id: CKRecord.ID(recordName: "person-\(index)"),
                                   isOwner: index == 0, accepted: true, name: nil)
        }
        for (count, side) in [(1, 1), (2, 1), (3, 2), (5, 2), (6, 3), (10, 3), (11, 4), (16, 4), (17, 4), (18, 4)] {
            let group = Array(members.prefix(count))
            for viewer in group.compactMap(\.id) {
                let visible = GroupMemberGrid.roster(group, excluding: viewer)
                #expect(!visible.contains { $0.id == viewer })
                #expect(visible.count == min(count - 1, 16))
                #expect(GroupMemberGrid.roster(group, excluding: viewer, limit: .max).count == count - 1)
                #expect(GroupMemberGrid.columns(for: visible.count) == side)
            }
        }
    }

    @Test func memberRosterKeepsOwnerFirstAndSkipsPendingAndDuplicateParticipants() {
        func member(_ name: String, owner: Bool = false, accepted: Bool = true) -> GroupMemberGrid.Member {
            .init(id: CKRecord.ID(recordName: name), isOwner: owner, accepted: accepted, name: name)
        }
        let people = [member("b"), member("z", owner: true, accepted: false), member("a"),
                      member("b"), member("invited", accepted: false), member(CKCurrentUserDefaultName)]
        let viewer = CKRecord.ID(recordName: "b")
        #expect(GroupMemberGrid.roster(people, excluding: viewer).map(\.name) == ["z", "a"])
        let other = CKRecord.ID(recordName: "a")
        #expect(GroupMemberGrid.roster(people.reversed(), excluding: other).map(\.name) == ["z", "b"])
    }

    @Test func memberPortraitUsesProfileAssetWithNameAndAnonymousFallbacks() throws {
        let alias = CKRecord(recordType: .userAlias)
        alias[UserAliasKey.name] = "Alex Lee"
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let photo = makeSolidImage(size: CGSize(width: 8, height: 8), color: .red)
        try #require(photo.pngData()).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        alias[UserAliasKey.avatar] = CKAsset(fileURL: url)
        let portrait = GroupMemberGrid.Portrait(alias: alias, fallback: "Alex")
        #expect(portrait.name == "Alex Lee")
        #expect(portrait.photo?.size == photo.size)
        alias[UserAliasKey.avatar] = nil
        alias[UserAliasKey.name] = ProfileName.placeholder
        let fallback = GroupMemberGrid.Portrait(alias: alias, fallback: "Alex")
        #expect(fallback.name == "Alex" && fallback.photo == nil)
        let anonymous = GroupMemberGrid.Portrait(alias: nil)
        #expect(anonymous.name == nil && anonymous.photo == nil)
    }

    @Test @MainActor func membersModeReopensInEditorAndClearsReusedGroupTiles() throws {
        let icon = GroupIcon(mark: .members)
        let data = try icon.pngData()
        #expect(GroupIcon.read(from: data) == icon)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try data.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Friends"
        group[GroupKey.avatar] = CKAsset(fileURL: url)
        let editor = GroupEditorViewController(group: group)
        editor.loadViewIfNeeded()
        let members = try #require(editor.view.descendant(UIButton.self, label: "Members"))
        let symbol = try #require(editor.view.descendant(UIButton.self, label: "Friends"))
        let tint = try #require(editor.view.descendant(UIButton.self, label: "Rose"))
        #expect(members.isSelected && !tint.isEnabled)
        symbol.sendActions(for: .touchUpInside)
        #expect(symbol.isSelected && !members.isSelected && tint.isEnabled)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == true)
        members.sendActions(for: .touchUpInside)
        #expect(members.isSelected && !symbol.isSelected && !tint.isEnabled)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == false)

        let camera = ContactCollectionViewCell(frame: .zero)
        let menu = MyGroupCollectionViewCell(frame: .zero)
        camera.configure(record: group)
        menu.configure(record: group)
        for cell: UICollectionViewCell in [camera, menu] {
            let avatar = try #require(cell.descendant(GroupAvatarView.self))
            #expect(avatar.image != nil)
            cell.prepareForReuse()
            #expect(avatar.image == nil)
        }
    }

    @Test func `the ten group symbols are available and editable after saving`() throws {
        #expect(GroupIcon.symbols.count == 10)
        #expect(Set(GroupIcon.symbols.map(\.0)).count == 10)
        for (symbol, _) in GroupIcon.symbols {
            #expect(UIImage(systemName: symbol) != nil)
            let icon = GroupIcon(mark: .symbol(symbol), tint: .teal)
            let avatar = try icon.pngData()
            #expect(UIImage(data: avatar)?.size == CGSize(width: 512, height: 512))
            #expect(GroupIcon.read(from: avatar) == icon)
        }
    }

    @Test func `keyboard emoji round trip with skin tones flags and joined characters`() throws {
        let emoji = ["👍🏽", "🇮🇹", "🏳️‍🌈", "👩🏾‍🚀", "1️⃣", "❤️", "🪩"]
        for (value, tint) in zip(emoji, GroupIcon.Tint.allCases) {
            let icon = GroupIcon(mark: .emoji(value), tint: tint)
            let avatar = try icon.pngData()
            #expect(GroupIcon.read(from: avatar) == icon)
        }
        for character in "word #1*字" {
            #expect(!GroupIcon.isEmoji(character))
        }
    }

    @Test func `regular photos and unsupported icon data are not interpreted as editable icons`() throws {
        let photo = try #require(GroupIcon().image().pngData())
        #expect(GroupIcon.read(from: photo) == nil)
        for mark in [GroupIcon.Mark.symbol("unknown"), .emoji("abc"), .emoji("🌵🌵")] {
            let data = try GroupIcon(mark: mark).pngData()
            #expect(GroupIcon.read(from: data) == nil)
        }
    }
}

@Suite("Tap-to-Pair Proximity Pairing", .timeLimit(.minutes(2)))
struct ProximityPairingTests {
    @Test("Apple and Android decrypt identical media chunks and reject expired, malformed and tampered frames")
    func mediaWireFormat() throws {
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let channel = try PeerChannel(local: b, peer: a.publicKey.rawRepresentation)
        var box = try #require(Data(pushBase64: "AQIDBAUGBwgJCgsMWtRjSsh9d-jWRCUqVkcP5LNz1XGYJc0h92NmXlzLh_VnI1ME4XnQB3OvPwXEmgnACEdV_-Ij87Lb_AM6i-7P-xtPCcOiamt10ak1JZg"))
        let bytes = try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: box), using: channel.mediaReceive)
        let now: Int64 = 1700000000123
        let f = try MediaFrame.decode(bytes, now: now)
        #expect(f.type == 3 && f.size == 3 && f.toOwner)
        #expect(f.group.uuidString.lowercased() == "12345678-abcd-4000-8000-000000000002")
        #expect(f.encode(Data([1, 2, 3])) == bytes)
        #expect(try MediaFrame.decode(f.ack.encode(), now: now) == f.ack)
        var row = PhoneMembership(group: f.group, title: "Media", peer: a.publicKey.rawRepresentation,
                                  owned: true, generation: now, state: .member)
        #expect(f.matches(row, inbound: true))
        #expect(!f.matches(row, inbound: false))
        let other = PhoneMembership(group: f.group, title: "Media", peer: Data(64..<96),
                                    owned: true, generation: now - 1, state: .member)
        let newer = PhoneMembership(group: f.group, title: "Media", peer: Data(96..<128),
                                    owned: true, generation: now + 1, state: .member)
        let wrong = PhoneMembership(group: UUID(), title: "Media", peer: Data(128..<160),
                                    owned: true, generation: now, state: .member)
        #expect(f.forwardingTargets(from: row, members: [other, newer, row, wrong]) == [other])
        row.state = .closed
        #expect(f.forwardingTargets(from: row, members: [other]).isEmpty)
        #expect(!f.matches(row, inbound: true))
        #expect(throws: (any Error).self) { try MediaFrame.decode(bytes.dropLast(), now: now) }
        #expect(throws: (any Error).self) { try MediaFrame.decode(bytes, now: now + MediaFrame.day + 1) }
        box[10] ^= 1
        #expect(throws: (any Error).self) { try ChaChaPoly.open(ChaChaPoly.SealedBox(combined: box), using: channel.mediaReceive) }
    }

    @Test("Incoming media notices use the confirmed group and original sender")
    func flashNotificationPreview() throws {
        let group = try #require(UUID(uuidString: "12345678-abcd-4000-8000-000000000002"))
        let notice = try #require(UUID(uuidString: "cafebabe-0000-4000-8000-000000000001"))
        let now: Int64 = 1700000000123
        let row = PhoneMembership(group: group, title: "Friends 🌎", peer: Data(0..<32), owned: false,
                                  generation: now, state: .member)
        var signal = GroupSignal(action: .groupMedia, group: group, generation: now, sentAt: now / 1000, id: notice,
                                 preview: FlashPreview(sender: "Joe Blau", type: 1))
        let hex = "4650473109000000006553f100cafebabe00004000800000000000000112345678abcd400080000000000000020000018bcfe5687b504a6f6520426c6175"
        let bytes = try signal.encode()
        #expect(bytes.map { String(format: "%02x", $0) }.joined() == hex)
        let decoded = try GroupSignal.decode(bytes, now: now / 1000)
        let effect = try #require(GroupEffect.apply(decoded, from: row.peer, rows: [row], now: now))
        #expect(effect.entry.title == "Friends 🌎")
        #expect(effect.notificationBody(peerLabel: "Owner") == "Joe Blau sent a photo.")
        #expect(GroupEffect.apply(decoded, from: Data(32..<64), rows: [row], now: now) == nil)
        #expect(decoded.action.delivery == "notify")
        #expect(GroupSignal.Action.invite.delivery == "group")

        signal.preview = FlashPreview(sender: "Joe Blau", type: 4)
        let video = try #require(GroupEffect.apply(signal, from: row.peer, rows: [row], now: now))
        #expect(video.notificationBody(peerLabel: "Owner") == "Joe Blau sent a video.")
        signal.preview = FlashPreview(sender: String(repeating: "🌎", count: 70), type: 3)
        let longName = try signal.encode()
        #expect(longName.count <= 163)
        #expect(try GroupSignal.decode(longName, now: now / 1000) == signal)
        signal.preview = nil
        #expect(try GroupSignal.decode(signal.encode(), now: now / 1000) == signal)
    }

    @Test("Paired group frames match Android, including Unicode names and the relay size limit")
    func groupWireFormat() throws {
        let id = try #require(UUID(uuidString: "12345678-abcd-4000-8000-000000000002"))
        let notice = try #require(UUID(uuidString: "cafebabe-0000-4000-8000-000000000001"))
        let signal = GroupSignal(action: .invite, group: id, generation: 1700000000123, title: "Friends 🌎",
                                 sentAt: 1700000000, id: notice)
        let bytes = try signal.encode()
        let hex = "4650473101000000006553f100cafebabe00004000800000000000000112345678abcd400080000000000000020000018bcfe5687b467269656e647320f09f8c8e"
        #expect(bytes.map { String(format: "%02x", $0) }.joined() == hex)
        #expect(try GroupSignal.decode(bytes, now: signal.sentAt) == signal)
        #expect(throws: (any Error).self) { try GroupSignal.decode(bytes, now: signal.sentAt + 86401) }
        #expect(throws: (any Error).self) { try GroupSignal.decode(bytes.prefix(52), now: signal.sentAt) }
        #expect(throws: (any Error).self) { try GroupSignal.decode(bytes + Data([255]), now: signal.sentAt) }
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let sender = try PeerChannel(local: a, peer: b.publicKey.rawRepresentation)
        let receiver = try PeerChannel(local: b, peer: a.publicKey.rawRepresentation)
        for code: UInt8 in 1...7 {
            let action = try #require(GroupSignal.Action(rawValue: code))
            let frame = GroupSignal(action: action, group: id, generation: signal.generation,
                                    title: action == .invite ? String(repeating: "a", count: 110) : "",
                                    sentAt: signal.sentAt, id: notice)
            let box = try sender.sealBytes(frame.encode())
            #expect(box.count <= 256)
            #expect(try GroupSignal.decode(receiver.decrypt(box), now: signal.sentAt) == frame)
        }
        var bad = signal
        bad.title = String(repeating: "a", count: 111)
        #expect(throws: (any Error).self) { try bad.encode() }
    }

    @Test("Phone group invitations require a matching owner, peer, generation and explicit acceptance")
    func phoneMembership() throws {
        let now: Int64 = 1700000000123
        let android = Data(0..<32)
        let ios = Data(32..<64)
        let invite = PhoneMembership(group: UUID(), title: "Friends", peer: android, owned: true, generation: now, state: .invited)
        let incoming = try #require(GroupEffect.apply(invite.signal(.invite), from: ios, rows: [], now: now)?.entry)
        #expect(!incoming.owned && incoming.state == .invited)
        let earlyCancel = try #require(GroupEffect.apply(invite.signal(.remove), from: ios, rows: [], now: now))
        #expect(GroupEffect.apply(invite.signal(.invite), from: ios, rows: [earlyCancel.entry], now: now) == nil)
        #expect(GroupEffect.apply(invite.signal(.confirm), from: ios, rows: [incoming], now: now) == nil)
        let join = incoming.signal(.join)
        #expect(GroupEffect.apply(join, from: android, rows: [], now: now) == nil)
        #expect(GroupEffect.apply(join, from: ios, rows: [invite], now: now) == nil)
        #expect(GroupEffect.apply(join, from: android, rows: [invite], now: now + 86_400_001) == nil)
        let stale = GroupSignal(action: .join, group: invite.group, generation: now - 1)
        #expect(GroupEffect.apply(stale, from: android, rows: [invite], now: now) == nil)
        let accepted = try #require(GroupEffect.apply(join, from: android, rows: [invite], now: now))
        #expect(accepted.entry.state == .member)
        #expect(accepted.replies.first?.1 == .confirm)
        let retry = try #require(GroupEffect.apply(join, from: android, rows: [accepted.entry], now: now))
        #expect(retry.message == nil && retry.replies.first?.1 == .confirm)
        var waiting = incoming
        waiting.state = .joining
        let joined = try #require(GroupEffect.apply(invite.signal(.confirm), from: ios, rows: [waiting], now: now)?.entry)
        #expect(joined.state == .member)
        let closed = try #require(GroupEffect.apply(invite.signal(.remove), from: ios, rows: [joined], now: now)?.entry)
        #expect(closed.state == .closed)
        #expect(GroupEffect.apply(invite.signal(.invite), from: ios, rows: [closed], now: now) == nil)
        #expect(GroupEffect.apply(invite.signal(.confirm), from: ios, rows: [closed], now: now) == nil)

        let second = PhoneMembership(group: invite.group, title: "Friends", peer: Data(64..<96),
                                     owned: true, generation: now, state: .member)
        let other = PhoneMembership(group: UUID(), title: "Other", peer: android, owned: true, generation: now, state: .member)
        let roster = [accepted.entry, second, other]
        let tap = invite.signal(.sendTap)
        #expect(GroupEffect.apply(tap, from: android, rows: [invite], now: now) == nil)
        let effect = try #require(GroupEffect.apply(tap, from: android, rows: roster, now: now))
        #expect(effect.replies.count == 1 && effect.replies.first?.0 == second && effect.replies.first?.1 == .groupTap)
        let leave = try #require(GroupEffect.apply(joined.signal(.leave), from: android, rows: roster, now: now))
        let remaining = [second, other, leave.entry]
        #expect(GroupEffect.apply(tap, from: android, rows: remaining, now: now) == nil)
        #expect(GroupEffect.apply(other.signal(.sendTap), from: android, rows: remaining, now: now) != nil)
    }

    #if FLASHPAPER_NEARBY_TESTS
    // Use a signed iPhone with an Android peer in the complementary Join Group or Share Group mode.
    // Stop at verification. The test never accepts a code or records a new peer.
    @Test("Nearby discovery reaches the verification prompt with a physical Android phone")
    @MainActor
    func discoversAndroidDevice() async throws {
        try await checkPhonePairing(advertising: false)
    }

    @Test("Nearby advertising reaches verification with an Android phone in discovery mode")
    @MainActor
    func advertisesToAndroidDevice() async throws {
        try await checkPhonePairing(advertising: true)
    }

    @MainActor
    private func checkPhonePairing(advertising: Bool) async throws {
        var state: PhonePairingSession.State = .searching
        let session = PhonePairingSession(group: advertising ? UUID() : nil) { state = $0 }
        defer { session.stop() }
        session.start()
        for _ in 0..<150 {
            switch state {
            case let .verify(code):
                // Android mirrors Nearby's five-character, uppercased web-safe Base64 prefix.
                let validFormat = code.wholeMatch(of: /[A-Z0-9_-]{5}/) != nil
                #expect(validFormat)
                return
            case let .failed(message):
                Issue.record("Nearby discovery failed. \(message)")
                return
            default:
                try await Task.sleep(for: .milliseconds(200))
            }
        }
        Issue.record("No Android verification prompt appeared within 30 seconds.")
    }
    #endif

    @Test("Paired notifications match Android and an independent X25519/HKDF/ChaChaPoly fixture")
    func peerPushWireFormat() throws {
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0..<32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32..<64))
        let sender = try PeerChannel(local: a, peer: b.publicKey.rawRepresentation)
        let receiver = try PeerChannel(local: b, peer: a.publicKey.rawRepresentation)
        #expect(sender.destination == "jYNwSTIGyC1jpdUTf6vVOhRrz8M3QkvElFvS875jQxE")
        #expect(sender.destination == receiver.incoming)
        #expect(sender.incoming == receiver.destination)
        #expect(receiver.incoming != receiver.destination)
        #expect(receiver.incoming != receiver.owner)
        let fixture = "AQIDBAUGBwgJCgsM87JA7JSugIpXxhNCbbBURLejwxfvT8ghf1n7kUJdPiVET1xrmdmSlCKctY-gZm0Lr9Zke2uVpqD-aqIgYFmeuSHsPxebxnghJkdJ9b4hr4pG1Biwv6yDssD2wcvSfrZYDcJRGA"
        let notice = try receiver.open(fixture, now: 1700000000)
        #expect(notice.id.uuidString == "CAFEBABE-0000-4000-8000-000000000001")
        let roundTrip = try receiver.open(sender.seal(notice), now: 1700000000)
        #expect(roundTrip == notice)
        #expect(throws: (any Error).self) { try sender.open(fixture, now: 1700000000) }
        #expect(throws: (any Error).self) { try receiver.open(fixture, now: 1700086401) }
        #expect(throws: (any Error).self) { try receiver.open("B" + fixture.dropFirst(), now: 1700000000) }
        #expect(throws: (any Error).self) { try PeerChannel(local: a, peer: a.publicKey.rawRepresentation) }
        #expect(throws: (any Error).self) { try PeerChannel(local: a, peer: Data(count: 32)) }
    }

    @Test("Direct pairing accepts only a different phone’s public key and matches Android receipts")
    func phoneWireFormat() {
        let own = Data(repeating: 1, count: 32)
        let peer = Data(0..<32)
        let frame = Data("FPD1".utf8) + peer
        #expect(PhonePairingWire.service == "com.joeblau.flashpaper.device.v1")
        #expect(PhonePairingWire.supports(PhonePairingWire.android))
        #expect(PhonePairingWire.supports(PhonePairingWire.ios))
        #expect(!PhonePairingWire.supports(Data("other".utf8)))
        #expect(PhonePairingWire.identity(peer) == frame)
        #expect(PhonePairingWire.readIdentity(frame, own: own) == peer)
        #expect(PhonePairingWire.readIdentity(frame, own: peer) == nil)
        #expect(PhonePairingWire.readIdentity(frame.dropLast(), own: own) == nil)
        #expect(PhonePairingWire.readIdentity(PhonePairingWire.identity(Data(count: 32)), own: own) == nil)
        #expect(PhonePairingWire.receipt(peer) == Data("FPA1".utf8) + peer)
        #expect(PhonePairingWire.readIdentity(PhonePairingWire.receipt(peer), own: own) == nil)
    }


    @Test("ProximityTapDetector ramps closeness smoothly and debounces near-threshold readings")
    func proximityDetectorDebounceAndTrigger() {
        var detector = ProximityTapDetector()
        let t0 = Date(timeIntervalSince1970: 1_800_000_000)

        let far = detector.record(distance: 0.90, at: t0)
        #expect(far.closeness == 0)
        #expect(!far.didTriggerTap)

        let approaching = detector.record(distance: 0.40, at: t0.addingTimeInterval(0.2))
        #expect(approaching.closeness > 0.3 && approaching.closeness < 0.8)
        #expect(!approaching.didTriggerTap)

        // First sample inside 18cm waits for second consecutive confirmation.
        let near1 = detector.record(distance: 0.16, at: t0.addingTimeInterval(0.4))
        #expect(!near1.didTriggerTap)

        // Second consecutive sample within gap triggers the tap exactly once.
        let near2 = detector.record(distance: 0.15, at: t0.addingTimeInterval(0.6))
        #expect(near2.didTriggerTap)
        #expect(detector.hasTriggered)

        // Subsequent readings never double-trigger until reset.
        let afterTrigger = detector.record(distance: 0.08, at: t0.addingTimeInterval(0.8))
        #expect(!afterTrigger.didTriggerTap)

        detector.reset()
        #expect(!detector.hasTriggered)
    }

    @Test("ProximityTapDetector triggers immediately on very close physical touch (<= 13cm)")
    func proximityDetectorInstantTap() {
        var detector = ProximityTapDetector()
        let invalid = detector.record(distance: -0.5)
        #expect(!invalid.didTriggerTap)

        let touch = detector.record(distance: 0.10)
        #expect(touch.didTriggerTap)
        #expect(touch.closeness == 1.0)
    }

    @Test("PairingWireMessage encodes and decodes all pairing protocol cases cleanly")
    func wireMessageRoundTrip() throws {
        let shareURL = try #require(URL(string: "https://www.icloud.com/share/0ab123456789"))
        let messages: [PairingWireMessage] = [
            .discoveryToken(tokenData: Data([0x01, 0x02, 0x03]), displayName: "Joe"),
            .uwbUnavailable(displayName: "SR2"),
            .tapDetected,
            .groupInvite(
                shareURL: shareURL,
                groupName: "Weekend Crew",
                hostName: "Joe",
                containerIdentifier: CKContainer.flashpaperContainerIdentifier
            ),
            .joinResult(displayName: "SR2", outcome: .joined),
            .joinResult(displayName: "SR2", outcome: .alreadyMember),
            .joinResult(displayName: "SR2", outcome: .failed("No iCloud")),
        ]

        let encoder = JSONEncoder()
        let decoder = JSONDecoder()
        for message in messages {
            let data = try encoder.encode(message)
            let decoded = try decoder.decode(PairingWireMessage.self, from: data)
            #expect(decoded == message)
        }
    }

    @Test("ProximityPairingViewController renders host, joiner, and joined states cleanly")
    @MainActor
    func pairingViewControllerStates() {
        let vc = ProximityPairingViewController()
        vc.loadViewIfNeeded()

        vc.renderPhone(.searching)
        #expect(vc.statusTitleLabel.text == "Looking for a Group")
        #expect(vc.actionButton.isHidden)
        vc.renderPhone(.verify("AX2F3"))
        #expect(vc.actionButton.configuration?.title == "Codes Match")
        vc.renderPhone(.failed("Try again"))
        #expect(vc.actionButton.configuration?.title == "Try Again")
    }
}

@Suite("Server Message Flush & Retention", .timeLimit(.minutes(2)))
struct ServerMessageFlushTests {
    @Test("MessageFlushWindow computes accurate 1-week, 1-month, 1-year, and all cutoffs")
    func flushWindowCutoffs() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(secondsFromGMT: 0))
        let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 12, day: 12, hour: 12)))

        let weekCutoff = try #require(MessageFlushWindow.oneWeek.cutoffDate(relativeTo: now, calendar: calendar))
        let monthCutoff = try #require(MessageFlushWindow.oneMonth.cutoffDate(relativeTo: now, calendar: calendar))
        let yearCutoff = try #require(MessageFlushWindow.oneYear.cutoffDate(relativeTo: now, calendar: calendar))

        #expect(weekCutoff == calendar.date(from: DateComponents(year: 2026, month: 12, day: 5, hour: 12)))
        #expect(monthCutoff == calendar.date(from: DateComponents(year: 2026, month: 11, day: 12, hour: 12)))
        #expect(yearCutoff == calendar.date(from: DateComponents(year: 2025, month: 12, day: 12, hour: 12)))
        #expect(MessageFlushWindow.all.cutoffDate(relativeTo: now, calendar: calendar) == nil)
    }

    @Test("shouldFlush enforces age cutoffs and protects other members' messages in shared zones")
    func shouldFlushAgeAndScopeBoundaries() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(secondsFromGMT: 0))
        let now = try #require(calendar.date(from: DateComponents(year: 2026, month: 12, day: 12, hour: 12)))
        let eightDaysAgo = try #require(calendar.date(byAdding: .day, value: -8, to: now))
        let twoDaysAgo = try #require(calendar.date(byAdding: .day, value: -2, to: now))

        // Owner's private SharedZone: all expired messages are eligible regardless of recipient.
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_friendB",
            scope: .private,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // Newer than 1 week is preserved.
        #expect(!MessageRoutingHelper.shouldFlush(
            creationDate: twoDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_me",
            scope: .private,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // In someone else's shared zone: messages between two other users are NEVER flushed.
        #expect(!MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_friendB",
            scope: .shared,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // In someone else's shared zone: expired messages sent by me OR addressed to me ARE flushed.
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_me",
            scope: .shared,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: eightDaysAgo,
            recipientRecordName: "_me",
            creatorRecordName: "_friendB",
            scope: .shared,
            currentUserRecordName: "_me",
            window: .oneWeek,
            now: now,
            calendar: calendar
        ))

        // Window `.all` matches even recent messages belonging to this scope/user.
        #expect(MessageRoutingHelper.shouldFlush(
            creationDate: twoDaysAgo,
            recipientRecordName: "_friendA",
            creatorRecordName: "_me",
            scope: .private,
            currentUserRecordName: "_me",
            window: .all,
            now: now,
            calendar: calendar
        ))
    }

    @Test("AutoFlushPolicy persists selected retention window cleanly")
    func autoFlushPolicyPersistence() throws {
        let suiteName = "app.flashpaper.tests.flush.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        #expect(AutoFlushPolicy.current(defaults: defaults) == .off)
        #expect(AutoFlushPolicy.off.flushWindow == nil)

        for policy in [AutoFlushPolicy.oneWeek, .oneMonth, .oneYear, .off] {
            AutoFlushPolicy.setCurrent(policy, defaults: defaults)
            #expect(AutoFlushPolicy.current(defaults: defaults) == policy)
        }
    }
}

@Suite("Camera orientation & smooth multi-lens zoom", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct CameraOrientationAndZoomTests {
    #if !targetEnvironment(simulator)
    @Test("Front and rear connections use their own portrait angles after each switch",
          .enabled(if: AVCaptureDevice.authorizationStatus(for: .video) == .authorized))
    @MainActor
    func cameraConnectionCalibration() async throws {
        guard #available(iOS 27.0, *) else { return }
        let controller = CameraSessionController()
        let preview = CameraPreviewView(session: controller.session)
        controller.attachPreviewLayer(preview.previewLayer)
        // Configure the physical sensors without starting capture or recording.
        controller.bootstrap()
        let checkMicrophone = AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
        for (index, position) in [AVCaptureDevice.Position.front, .back, .front, .back].enumerated() {
            // Queue the same audio transitions used when opening and closing the inbox.
            if checkMicrophone, index == 1 { controller.detachMicrophoneForPlayback() }
            if checkMicrophone, index == 2 { controller.restoreMicrophone() }
            let actual = await controller.setCamera(to: position)
            if checkMicrophone {
                let audio = AVAudioSession.sharedInstance()
                let output = try #require(controller.session.outputs.compactMap { $0 as? AVCaptureAudioDataOutput }.first)
                #expect(audio.allowHapticsAndSystemSoundsDuringRecording)
                #expect(audio.mode == .default)
                #expect(audio.categoryOptions.contains(.mixWithOthers))
                #expect(audio.category == .playAndRecord)
                #expect(audio.categoryOptions.contains(.defaultToSpeaker))
                if index == 1 {
                    #expect(output.connection(with: .audio) == nil)
                } else {
                    #expect(output.connection(with: .audio)?.isEnabled == true)
                }
            }
            try #require(actual == position)
            let output = try #require(controller.session.outputs.compactMap { $0 as? AVCaptureVideoDataOutput }.first)
            let video = try #require(output.connection(with: .video))
            let display = try #require(preview.previewLayer?.connection)
            let input = try #require(video.inputPorts.first?.input as? AVCaptureDeviceInput)
            let rotation = AVCaptureDevice.RotationCoordinator(device: input.device, previewLayer: nil)
            let portrait = rotation.videoRotationAngleRelative(toDeviceOrientation: .portrait)
            #expect(input.device.position == position)
            #expect(display.inputPorts.first?.input === input)
            #expect(video.videoRotationAngle == portrait)
            #expect(display.videoRotationAngle == portrait)
            #expect(video.isVideoMirrored == (position == .front))
            #expect(display.isVideoMirrored == (position == .front))
            #expect(!output.deliversPreviewSizedOutputBuffers)
            #expect(controller.session.sessionPreset == .hd1920x1080)
        }
    }
    #endif

    @Test("CameraOrientationPolicy normalizes angles, portrait settings, and dynamic aspect ratios")
    func orientationPolicyCalculations() {
        #expect(CameraOrientationPolicy.normalizedAngle(0) == 0)
        #expect(CameraOrientationPolicy.normalizedAngle(90) == 90)
        #expect(CameraOrientationPolicy.normalizedAngle(180) == 180)
        #expect(CameraOrientationPolicy.normalizedAngle(270) == 270)
        #expect(CameraOrientationPolicy.normalizedAngle(360) == 0)
        #expect(CameraOrientationPolicy.normalizedAngle(-90) == 270)
        #expect(CameraOrientationPolicy.normalizedAngle(450) == 90)

        // Landscape sensor (needs 90° rotation for portrait) -> pick 16:9 so rotated frame is 9:16 portrait.
        let ratios: [AVCaptureDevice.AspectRatio] = [.ratio4x3, .ratio3x4, .ratio16x9, .ratio9x16, .ratio1x1]
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 90) == .ratio16x9)
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 270) == .ratio16x9)
        // Native portrait sensor (needs 0° or 180° rotation) -> pick 9:16 directly.
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 0) == .ratio9x16)
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 180) == .ratio9x16)
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: [], portraitRotationAngle: 90) == nil)

        // Portrait video settings always enforce width < height and aspect-fill scaling.
        let landscapeSettings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.hevc,
            AVVideoWidthKey: 1920,
            AVVideoHeightKey: 1080,
        ]
        let normalized = CameraOrientationPolicy.portraitVideoSettings(from: landscapeSettings)
        #expect((normalized[AVVideoWidthKey] as? Int) == 1080)
        #expect((normalized[AVVideoHeightKey] as? Int) == 1920)
        #expect((normalized[AVVideoScalingModeKey] as? String) == AVVideoScalingModeResizeAspectFill)
        for width in [1920, 1440] {
            let cropped = CameraOrientationPolicy.portraitVideoSettings(from: [
                AVVideoWidthKey: width, AVVideoHeightKey: 1920,
            ])
            #expect(cropped[AVVideoWidthKey] as? Int == 1080)
            #expect(cropped[AVVideoHeightKey] as? Int == 1920)
        }

        // Residual rotation angle accounts for connection angle lag during camera swaps.
        #expect(CameraOrientationPolicy.residualRotationAngle(expectedPortraitAngle: 90, connectionAngle: 90) == 0)
        #expect(CameraOrientationPolicy.residualRotationAngle(expectedPortraitAngle: 90, connectionAngle: 0) == 90)
        #expect(CameraOrientationPolicy.residualRotationAngle(expectedPortraitAngle: 0, connectionAngle: 90) == 270)
    }

    @Test("VideoFrameNormalizer rotates landscape pixels 90° clockwise into upright portrait pixels")
    func pixelAccurateClockwiseRotation() throws {
        // Create 320x180 BGRA landscape buffer: top half (y < 90) = RED, bottom half (y >= 90) = BLUE.
        var storage: CVPixelBuffer?
        let status = CVPixelBufferCreate(nil, 320, 180, kCVPixelFormatType_32BGRA, nil, &storage)
        try #require(status == kCVReturnSuccess)
        let source = try #require(storage)

        CVPixelBufferLockBaseAddress(source, [])
        let base = try #require(CVPixelBufferGetBaseAddress(source)).assumingMemoryBound(to: UInt8.self)
        let stride = CVPixelBufferGetBytesPerRow(source)
        for y in 0 ..< 180 {
            let isTop = y < 90
            for x in 0 ..< 320 {
                let offset = y * stride + x * 4
                base[offset + 0] = isTop ? 0 : 255   // B
                base[offset + 1] = 0                 // G
                base[offset + 2] = isTop ? 255 : 0   // R
                base[offset + 3] = 255               // A
            }
        }
        CVPixelBufferUnlockBaseAddress(source, [])

        let normalizer = VideoFrameNormalizer(targetWidth: 180, targetHeight: 320)
        defer { normalizer.invalidate() }

        let rotated = try #require(normalizer.normalizePixelBuffer(
            source,
            sourceWidth: 320,
            sourceHeight: 180,
            sourceFormat: kCVPixelFormatType_32BGRA,
            targetFormat: kCVPixelFormatType_32BGRA,
            rotationDegrees: 90
        ))
        #expect(CVPixelBufferGetWidth(rotated) == 180)
        #expect(CVPixelBufferGetHeight(rotated) == 320)

        // Rotating 90° CW sends old TOP half -> new RIGHT half (x > 90), old BOTTOM half -> new LEFT half (x < 90).
        CVPixelBufferLockBaseAddress(rotated, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(rotated, .readOnly) }
        let outBase = try #require(CVPixelBufferGetBaseAddress(rotated)).assumingMemoryBound(to: UInt8.self)
        let outStride = CVPixelBufferGetBytesPerRow(rotated)

        let leftPixel = 160 * outStride + 30 * 4
        let rightPixel = 160 * outStride + 150 * 4
        #expect(outBase[leftPixel + 0] > 200 && outBase[leftPixel + 2] < 50)   // Blue on left
        #expect(outBase[rightPixel + 2] > 200 && outBase[rightPixel + 0] < 50) // Red on right
    }

    // Red above blue is asymmetric under all quarter turns. The square sensor
    // has green edges outside the 9:16 crop, so stretching also fails this test.
    private func paintOrientationMarkers(_ pixels: CVPixelBuffer, angle: Int, invalid: Bool) throws {
        CVPixelBufferLockBaseAddress(pixels, [])
        defer { CVPixelBufferUnlockBaseAddress(pixels, []) }
        let base = try #require(CVPixelBufferGetBaseAddress(pixels)).assumingMemoryBound(to: UInt32.self)
        let stride = CVPixelBufferGetBytesPerRow(pixels) / 4
        let width = CVPixelBufferGetWidth(pixels)
        let height = CVPixelBufferGetHeight(pixels)
        for y in 0 ..< height {
            for x in 0 ..< width {
                let top = switch angle {
                case 90: x < width / 2
                case 270: x >= width / 2
                default: y < height / 2
                }
                let outside = width == height && (x < width / 5 || x >= width * 4 / 5)
                let red: UInt32 = angle == 0 ? 0xFFFF0000 : 0xFFFFFF00
                base[y * stride + x] = invalid || outside ? 0xFF00FF00 : (top ? red : 0xFF0000FF)
            }
        }
    }

    private func checkDecodedMovie(_ movie: AVURLAsset, watermarked: Bool) async throws {
        let size = try await OutgoingMovie.validate(movie)
        #expect(size == CGSize(width: 180, height: 320))
        let audio = try await movie.loadTracks(withMediaType: .audio)
        #expect(audio.count == 1)
        let generator = AVAssetImageGenerator(asset: movie)
        generator.appliesPreferredTrackTransform = true
        generator.requestedTimeToleranceBefore = CMTime(value: 2, timescale: 30)
        generator.requestedTimeToleranceAfter = .zero
        let context = CIContext()
        for index in 0 ..< 24 {
            let time = CMTime(value: Int64(index), timescale: 30)
            let image = try await generator.image(at: time).image
            let ci = CIImage(cgImage: image)
            func pixel(_ x: Int, _ y: Int) -> [UInt8] {
                var rgba = [UInt8](repeating: 0, count: 4)
                context.render(ci, toBitmap: &rgba, rowBytes: 4, bounds: CGRect(x: x, y: y, width: 1, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
                return rgba
            }
            // Core Image uses a bottom-left origin. Check both sides of the crop.
            for x in [16, 164] {
                let top = pixel(x, 245)
                let bottom = pixel(x, 75)
                #expect(top[0] > 160 && top[2] < 90, "Top of frame \\(index) at \\(x)")
                #expect(bottom[2] > 160 && bottom[0] < 90, "Bottom of frame \\(index) at \\(x)")
                if index % 6 == 4 {
                    // Every alternate lens has a yellow top, so a frozen video cannot pass.
                    #expect((top[1] > 130) == (index / 6 % 2 == 1))
                }
            }
            if watermarked {
                let center = pixel(90, 160)
                #expect(center[0] > 160 && center[1] > 160 && center[2] > 160)
            }
        }
    }

    @Test("Full HD camera buffers retain 1080 × 1920 after a lens change and watermark export")
    func fullHDExport() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        #if targetEnvironment(simulator)
        let codec = AVVideoCodecType.h264
        #else
        let codec = AVVideoCodecType.hevc
        #endif
        let writer = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: codec, AVVideoWidthKey: 1920, AVVideoHeightKey: 1080],
            audioSettings: nil, metadata: []
        )
        let sources = [(1080, 1920, 0), (1920, 1080, 90), (1440, 1920, 0), (1080, 1920, 0)]
        for (index, (width, height, angle)) in sources.enumerated() {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                             cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            CVPixelBufferLockBaseAddress(pixels, [])
            for plane in 0 ..< CVPixelBufferGetPlaneCount(pixels) {
                let ptr = try #require(CVPixelBufferGetBaseAddressOfPlane(pixels, plane))
                let count = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane)
                memset(ptr, plane == 0 ? Int32(50 + 50 * index) : 128, count)
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: CMTime(value: Int64(index), timescale: 30),
                                            decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                           formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            try writer.append(frame, isVideo: true, residualRotationDegrees: CGFloat(angle))
            try await Task.sleep(for: .milliseconds(34))
        }
        let recorded = try await withCheckedThrowingContinuation { continuation in
            writer.finishMovie { continuation.resume(with: $0) }
        }
        #expect(recorded.audioMode == .videoOnly)
        let movie = AVURLAsset(url: recorded.url)
        let size = try await OutgoingMovie.validate(movie)
        #expect(size == CGSize(width: 1080, height: 1920))
        let watermark = makeSolidImage(size: CGSize(width: 180, height: 12), color: .white)
        let output = try await VideoWatermarkCompositor.prepare(movie, watermark: watermark, metadata: [],
                                                               music: nil, audioMode: recorded.audioMode)
        defer { try? FileManager.default.removeItem(at: output) }
        let rendered = AVURLAsset(url: output)
        let exportedSize = try await OutgoingMovie.validate(rendered)
        #expect(exportedSize == size)
        #expect(try await rendered.loadTracks(withMediaType: .audio).isEmpty)
        let duration = try await rendered.load(.duration)
        #expect(duration.seconds >= 0.1)
    }

    @Test("Reject a sideways delivery before encryption")
    func rejectLandscapeMovie() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [], portrait: false)
        await #expect(throws: OutgoingMovie.ValidationError.self) {
            _ = try await OutgoingMovie.validate(AVURLAsset(url: url))
        }
    }

    @Test("MovieRecording produces upright portrait video across mid-recording orientation and aspect-ratio flips")
    func movieRecordingAcrossOrientationAndAspectRatioFlips() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }

        // Deliberately pass landscape settings to verify portrait normalization kicks in automatically.
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 320, AVVideoHeightKey: 180],
            audioSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48000, AVNumberOfChannelsKey: 1],
            metadata: []
        )
        #expect(recorder.targetVideoSize == CGSize(width: 180, height: 320))

        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)
        for index in 0 ..< 24 {
            let timestamp = CMTime(value: Int64(index), timescale: 30)
            // At each handoff inject a sideways buffer with no trustworthy rotation.
            let invalid = index > 0 && index.isMultiple(of: 6)
            let (w, h, residual): (Int, Int, Int) = switch index {
            case 6, 12, 18: (320, 180, 0)
            case 0 ..< 6: (180, 320, 0)
            case 7 ..< 12: (320, 180, 90)
            case 13 ..< 18: (240, 240, 0)
            default: (320, 180, 270)
            }

            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, w, h, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            try paintOrientationMarkers(pixels, angle: residual, invalid: invalid)
            let format = try CMVideoFormatDescription(imageBuffer: pixels)
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true, formatDescription: format,
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            try recorder.append(frame, isVideo: true, residualRotationDegrees: CGFloat(residual))

            let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: timestamp)
            try recorder.append(sound, isVideo: false)
            try await Task.sleep(for: .milliseconds(5))
        }

        let writtenURL = try await withCheckedThrowingContinuation { continuation in
            recorder.finish { continuation.resume(with: $0) }
        }
        let asset = AVURLAsset(url: writtenURL)
        let tracks = try await asset.loadTracks(withMediaType: .video)
        let videoTrack = try #require(tracks.first)
        let (naturalSize, transform, range) = try await videoTrack.load(.naturalSize, .preferredTransform, .timeRange)
        #expect(naturalSize == CGSize(width: 180, height: 320))
        #expect(transform == .identity)
        #expect(range.duration.seconds > 0.7)
        try await checkDecodedMovie(asset, watermarked: false)

        let watermark = makeSolidImage(size: CGSize(width: 180, height: 16), color: .white)
        // The first second of the song is silent. Only the selected position contains music.
        let song = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("caf")
        defer { try? FileManager.default.removeItem(at: song) }
        try writeTestSong(to: song, format: pcm)
        let exported = try await VideoWatermarkCompositor.prepare(asset, watermark: watermark, metadata: [],
                                                                  music: MusicClip(url: song, start: 1))
        defer { try? FileManager.default.removeItem(at: exported) }
        let pki = PublicKeyCryptography()
        let sender = Curve25519.Signing.PrivateKey()
        let recipient = Curve25519.KeyAgreement.PrivateKey()
        let data = try Data(contentsOf: exported)
        let sealed = try pki.encrypt(data, to: recipient.publicKey, signedBy: sender)
        let received = try pki.decrypt(sealed, using: recipient, from: sender.publicKey)
        #expect(data == received)
        let copy = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: copy) }
        try received.write(to: copy)
        let receivedMovie = AVURLAsset(url: copy)
        try await checkDecodedMovie(receivedMovie, watermarked: true)
        let levels = try await audioLevels(in: receivedMovie)
        #expect(levels.microphone > 1_500)
        #expect(levels.music > 1_500)
    }

    @Test("The camera indicates video-only mode and recovers even if the call still owns the lens")
    @MainActor
    func callCameraRecovery() async throws {
        let call = Mutex(true)
        let camera = CameraSessionController(hasActiveCall: { _ in call.withLock { $0 } })
        let container = UIView()
        CameraProgressLayout.installMicrophoneStatus(in: container, camera: camera)
        let badge = try #require(container.subviews.first)
        #expect(badge.isHidden)
        camera.restoreMicrophone()
        let deadline = ContinuousClock.now + .seconds(10)
        while badge.isHidden, ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(5)) }
        #expect(camera.isVideoOnly && !badge.isHidden)
        #expect(camera.session.inputs.isEmpty)

        // No camera input is attached. An unsuccessful start must release the
        // silent mode just like a finished clip, even without a finger-up.
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let result = await withCheckedContinuation { continuation in
            camera.startRecording(url: url) { continuation.resume(returning: $0) }
        }
        guard case .failure(RecordingError.unavailable) = result else {
            Issue.record("Expected the camera to reject a recording without video input")
            return
        }
        call.withLock { $0 = false }
        camera.detachMicrophoneForPlayback()
        let end = ContinuousClock.now + .seconds(10)
        while !badge.isHidden, ContinuousClock.now < end { try await Task.sleep(for: .milliseconds(5)) }
        #expect(!camera.isVideoOnly && badge.isHidden)
    }

    @Test("A call can reserve the microphone without making permission and hardware errors silent")
    func microphonePriority() {
        for code in [AVAudioSession.ErrorCode.insufficientPriority, .cannotInterruptOthers] {
            #expect(CameraAudio.isPriorityConflict(NSError(domain: NSOSStatusErrorDomain, code: code.rawValue)))
            #expect(!CameraAudio.isPriorityConflict(NSError(domain: NSCocoaErrorDomain, code: code.rawValue)))
        }
        #expect(!CameraAudio.isPriorityConflict(RecordingError.noAudio))
    }

    @Test("Video-only call captures pass through to encryption and loop without an audio track")
    func callVideoDelivery() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        let prepared = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: url), watermark: nil,
                                                                 metadata: [], music: nil, audioMode: .videoOnly)
        #expect(prepared == url)
        let loop = try #require(try await PlayerLooper.buildSeamlessLoopComposition(from: AVURLAsset(url: prepared)))
        #expect(loop.repeatCount > 1 && loop.singleLoopRange.duration > .zero)
        #expect(loop.composition.tracks(withMediaType: .audio).isEmpty)
        #expect(loop.composition.tracks(withMediaType: .video).count == 1)
    }

    @Test("A movie without recorded sound cannot silently proceed to upload")
    func rejectMissingSound() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        await #expect(throws: OutgoingMovie.ValidationError.self) {
            _ = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: url), watermark: nil, metadata: [], music: nil)
        }
    }

    @Test("CameraZoomProfile configures Triple, DualWide, and Single-lens cameras accurately")
    func zoomProfileAcrossCameraHardware() {
        // Triple camera (e.g. iPhone 17 Pro / 15 Pro Max): 0.5x Ultra Wide, 1x Wide, 5x Telephoto.
        let triple = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 120.0,
            formatMaxZoomFactor: 120.0,
            displayMultiplier: 0.5,
            switchOverFactors: [2.0, 10.0],
            hasUltraWideConstituent: true
        )
        #expect(triple.supportsZoom)
        #expect(triple.minZoomFactor == 1.0)
        #expect(triple.defaultZoomFactor == 2.0)
        #expect(triple.displayZoom(for: 1.0) == 0.5)
        #expect(triple.displayZoom(for: 2.0) == 1.0)
        #expect(triple.displayZoom(for: 10.0) == 5.0)
        #expect(triple.maxZoomFactor == 30.0) // 15x display ceiling (3x beyond 5x telephoto)
        #expect(triple.opticalPresetFactors == [1.0, 2.0, 4.0, 10.0])
        #expect(triple.nextOpticalPreset(after: 1.0) == 2.0)
        #expect(triple.nextOpticalPreset(after: 2.0) == 4.0)
        #expect(triple.nextOpticalPreset(after: 4.0) == 10.0)
        #expect(triple.nextOpticalPreset(after: 10.0) == 1.0) // wraps to 0.5x

        // Dual Wide camera (0.5x Ultra Wide + 1x Wide): default must be 2.0 (1x Wide), not 1.0!
        let dualWide = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 20.0,
            formatMaxZoomFactor: 20.0,
            displayMultiplier: 0.5,
            switchOverFactors: [2.0],
            hasUltraWideConstituent: true
        )
        #expect(dualWide.defaultZoomFactor == 2.0)
        #expect(dualWide.opticalPresetFactors == [1.0, 2.0, 4.0])

        // Single Wide camera (e.g. iPhone Air): 1x Wide -> 2x optical crop -> 10x max.
        let singleWide = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 10.0,
            formatMaxZoomFactor: 10.0,
            displayMultiplier: 1.0,
            switchOverFactors: [],
            hasUltraWideConstituent: false
        )
        #expect(singleWide.defaultZoomFactor == 1.0)
        #expect(singleWide.maxZoomFactor == 10.0)
        #expect(singleWide.opticalPresetFactors == [1.0, 2.0])
    }

    @Test("Logarithmic zoom tracks finger 1:1 continuously across all lens switchovers with zero jumps or dead zones")
    func smoothLogarithmicZoomContinuity() {
        let triple = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 120.0,
            formatMaxZoomFactor: 120.0,
            displayMultiplier: 0.5,
            switchOverFactors: [2.0, 8.0],
            hasUltraWideConstituent: true
        )

        // Sweep continuously from 0.5x (raw 1.0) across 1x (raw 2.0) and 4x (raw 8.0) up to 12x (raw 24.0).
        var zoom = triple.minZoomFactor
        let expectedStepRatio = pow(2.0, 1.0 / CameraZoomProfile.defaultPointsPerDoubling)
        var switchOversCrossed = 0

        for _ in 0 ..< 800 {
            let next = triple.zoomFactor(from: zoom, verticalDelta: -1.0)
            if next < triple.maxZoomFactor {
                let ratio = next / zoom
                #expect(abs(ratio - expectedStepRatio) < 1e-6)
            }
            if triple.didCrossSwitchOver(from: zoom, to: next) {
                switchOversCrossed += 1
            }
            zoom = next
        }

        // Must have smoothly crossed both switchovers (0.5x->1x and 1x->4x) exactly once each!
        #expect(switchOversCrossed == 2)
        #expect(zoom > 16.0)

        // Reversing direction after hitting the floor has zero dead zone.
        let atFloor = triple.zoomFactor(from: triple.minZoomFactor, verticalDelta: 400)
        #expect(atFloor == triple.minZoomFactor)
        let nudgedUp = triple.zoomFactor(from: atFloor, verticalDelta: -5)
        #expect(nudgedUp > triple.minZoomFactor)

        // Round-trip drag up 180pt and back down 180pt lands exactly back on start.
        let doubled = triple.zoomFactor(from: 2.0, verticalDelta: -180)
        #expect(abs(doubled - 4.0) < 1e-6)
        let returned = triple.zoomFactor(from: doubled, verticalDelta: 180)
        #expect(abs(returned - 2.0) < 1e-6)

        let pinched = triple.zoomFactor(from: 2.0, pinchScaleDelta: 1.5)
        #expect(pinched == 3.0)
        #expect(abs(triple.zoomFactor(from: pinched, pinchScaleDelta: 2.0 / 3.0) - 2.0) < 1e-6)
        #expect(triple.zoomFactor(from: triple.maxZoomFactor, pinchScaleDelta: 1.1) == triple.maxZoomFactor)
    }

    @Test("AAC settings preserve per-channel quality for mono and stereo")
    func recordingBitRates() {
        // AAC settings upgrade iOS's 64 kbps default to >= 128 kbps per channel.
        let monoUpgraded = RecordingAudioSettings.highFidelityAudioSettings(from: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 64_000,
        ])
        #expect((monoUpgraded[AVEncoderBitRateKey] as? Int) == 128_000)

        let stereoUpgraded = RecordingAudioSettings.highFidelityAudioSettings(from: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVNumberOfChannelsKey: 2,
            AVEncoderBitRateKey: 96_000,
        ])
        #expect((stereoUpgraded[AVEncoderBitRateKey] as? Int) == 256_000)
    }

    @Test("MovieTimelineAlignment trims overhanging audio or video tails so loops never pause")
    func timelineAlignmentTrimsOverhangs() {
        // Audio overhangs video by 150ms and starts 20ms late -> intersection clips both ends cleanly.
        let video = CMTimeRange(start: .zero, duration: CMTime(seconds: 2.95, preferredTimescale: 600))
        let audio = CMTimeRange(
            start: CMTime(seconds: 0.02, preferredTimescale: 600),
            duration: CMTime(seconds: 3.08, preferredTimescale: 600)
        )
        let aligned = MovieTimelineAlignment.alignedTimeRange(
            videoRange: video,
            audioRange: audio,
            containerDuration: CMTime(seconds: 3.10, preferredTimescale: 600)
        )
        #expect(aligned.isValid)
        #expect(abs(aligned.start.seconds - 0.02) < 0.001)
        #expect(abs(aligned.end.seconds - 2.95) < 0.001)
        #expect(abs(aligned.duration.seconds - 2.93) < 0.001)

        // Video longer than audio -> trims silent tail so audio never drops out at the loop seam.
        let shortAudio = CMTimeRange(start: .zero, duration: CMTime(seconds: 2.80, preferredTimescale: 600))
        let trimmedTail = MovieTimelineAlignment.alignedTimeRange(
            videoRange: video,
            audioRange: shortAudio,
            containerDuration: video.duration
        )
        #expect(abs(trimmedTail.start.seconds) < 0.001)
        #expect(abs(trimmedTail.duration.seconds - 2.80) < 0.001)

        // Short clips repeat enough times inside a single in-memory composition to avoid per-loop teardown pauses.
        #expect(MovieTimelineAlignment.seamlessRepeatCount(for: CMTime(seconds: 3.0, preferredTimescale: 600)) == 20)
        #expect(MovieTimelineAlignment.seamlessRepeatCount(for: CMTime(seconds: 10.0, preferredTimescale: 600)) == 6)
    }

    @Test("Music Sync recording discards pre-music hold preroll and tracks camera-flip segments for song alignment")
    func musicSyncPrerollTrimAndSegmentAlignment() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }

        let t0 = CMTime(value: 300, timescale: 30) // Touch-down at 10.0s
        let musicStart = t0 + CMTime(value: 11, timescale: 30) // Music starts 0.367s later on long-press .began
        let preroll = CapturePreroll(pressedAt: t0)
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)

        let movie = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: 1],
            metadata: []
        )

        func makePortraitFrame(at timestamp: CMTime, luma: UInt8) throws -> CMSampleBuffer {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            CVPixelBufferLockBaseAddress(pixels, [])
            if let base = CVPixelBufferGetBaseAddress(pixels) {
                memset(base, Int32(luma), CVPixelBufferGetBytesPerRow(pixels) * CVPixelBufferGetHeight(pixels))
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
            return try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                      formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                      sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
        }

        // Capture 11 pre-music frames (0..10) + 2 post-music frames (11..12) into preroll.
        for i in 0 ... 12 {
            let ts = t0 + CMTime(value: Int64(i), timescale: 30)
            preroll.capture(try makePortraitFrame(at: ts, luma: UInt8(i * 10)), isVideo: true, rotation: 0)
            preroll.capture(try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: ts), isVideo: false, rotation: 0)
        }
        // Drain with overrideStart = musicStart: pre-music frames 0..10 MUST be discarded!
        try preroll.drain(into: movie, startingAt: musicStart)

        // Continue recording: frames 13..18, then a 0.20s camera-flip hole (19..24), then frames 25..30.
        for i in 13 ... 30 {
            let ts = t0 + CMTime(value: Int64(i), timescale: 30)
            if !(19 ... 24).contains(i) {
                try movie.append(try makePortraitFrame(at: ts, luma: UInt8(min(255, i * 8))), isVideo: true)
            }
            try movie.append(try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: ts), isVideo: false)
        }

        let recorded = try await withCheckedThrowingContinuation { continuation in
            movie.finishMovie { continuation.resume(with: $0) }
        }
        #expect(recorded.audioMode == .microphone)
        // Expect 2 continuous segments separated by the 6-frame (0.20s) camera-flip cut!
        #expect(recorded.segments.count == 2)
        #expect(abs(recorded.segments[0].outputStart.seconds) < 0.001)
        #expect(abs(recorded.segments[0].sourceOffset.seconds) < 0.001)
        #expect(abs(recorded.segments[0].duration.seconds - 8.0 / 30.0) < 0.02)
        // Segment 2 starts immediately after segment 1 in output time, but jumps +0.20s in source/song time.
        #expect(abs(recorded.segments[1].outputStart.seconds - 8.0 / 30.0) < 0.02)
        #expect(abs(recorded.segments[1].sourceOffset.seconds - 14.0 / 30.0) < 0.02)

        // Verify total recorded movie is strictly post-music (~14 frames = 0.47s), NOT including the 0.37s preroll.
        let rawAsset = AVURLAsset(url: recorded.url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let rawDuration = try await rawAsset.load(.duration)
        #expect(abs(rawDuration.seconds - 14.0 / 30.0) < 0.04)

        // Verify mixMusic aligns the overlaid song across the segments and trims to exact video∩audio overlap.
        let songURL = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("caf")
        defer { try? FileManager.default.removeItem(at: songURL) }
        try writeTestSong(to: songURL, format: pcm)
        let mixedURL = try await VideoWatermarkCompositor.prepare(
            rawAsset,
            watermark: nil,
            metadata: [],
            music: MusicClip(url: songURL, start: 1.0),
            segments: recorded.segments
        )
        defer { try? FileManager.default.removeItem(at: mixedURL) }

        let mixedAsset = AVURLAsset(url: mixedURL, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let vRange = try await #require(try await mixedAsset.loadTracks(withMediaType: .video).first).load(.timeRange)
        let aRange = try await #require(try await mixedAsset.loadTracks(withMediaType: .audio).first).load(.timeRange)
        #expect(abs(vRange.duration.seconds - aRange.duration.seconds) < 0.05)
        let levels = try await audioLevels(in: mixedAsset)
        #expect(levels.microphone > 1_000)
        #expect(levels.music > 1_000)
    }

    @Test("PlayerLooper builds a seamless multi-loop composition trimmed to exact video∩audio overlap")
    func seamlessLoopCompositionTrimsOverhangAndPreservesOrientation() async throws {
        // Create a movie where audio intentionally overhangs video by 200ms (the classic loop-pause trigger).
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }

        let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        let videoInput = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: 180,
            AVVideoHeightKey: 320,
        ])
        videoInput.expectsMediaDataInRealTime = false
        let audioInput = AVAssetWriterInput(mediaType: .audio, outputSettings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 48_000,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 128_000,
        ])
        audioInput.expectsMediaDataInRealTime = false
        let videoReceiver = writer.inputReceiver(for: videoInput)
        let audioReceiver = writer.inputReceiver(for: audioInput)
        try writer.start()
        writer.startSession(atSourceTime: .zero)

        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)

        // Write 15 frames of video (0.50s) and 21 buffers of audio (0.70s -> 200ms audio overhang!).
        for i in 0 ..< 21 {
            let ts = CMTime(value: Int64(i), timescale: 30)
            if i < 15 {
                var storage: CVPixelBuffer?
                try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
                let pixels = try #require(storage)
                let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                                presentationTimeStamp: ts, decodeTimeStamp: .invalid)
                nonisolated(unsafe) let frame = try CMSampleBuffer(
                    imageBuffer: pixels, dataReady: true,
                    formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                    sampleTiming: timing, makeDataReadyHandler: { _ in noErr }
                )
                try await videoReceiver.append(CMReadySampleBuffer(unsafeBuffer: frame))
            }
            nonisolated(unsafe) let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: ts)
            try await audioReceiver.append(CMReadySampleBuffer(unsafeBuffer: sound))
        }
        videoReceiver.finish()
        audioReceiver.finish()
        await writer.finishWriting()
        #expect(writer.status == .completed)

        let sourceAsset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let seamless = try #require(try await PlayerLooper.buildSeamlessLoopComposition(from: sourceAsset, targetWindowSeconds: 5))
        #expect(seamless.repeatCount >= 8)
        // Single loop duration must trim away the 200ms audio overhang (~0.50s, not ~0.70s!).
        #expect(abs(seamless.singleLoopRange.duration.seconds - 0.50) < 0.04)

        let compVideo = try #require(seamless.composition.tracks(withMediaType: .video).first)
        let compAudio = try #require(seamless.composition.tracks(withMediaType: .audio).first)
        let compVideoRange = compVideo.timeRange
        let compAudioRange = compAudio.timeRange
        // Video and audio tracks in the seamless loop composition are locked to the exact same duration!
        #expect(abs(compVideoRange.duration.seconds - compAudioRange.duration.seconds) < 0.01)
        #expect(abs(compVideoRange.duration.seconds - seamless.singleLoopRange.duration.seconds * Double(seamless.repeatCount)) < 0.02)
    }
}

private func testTone(frequency: Double, count: Int) -> [Int16] {
    let increment = 2 * Double.pi * frequency / 48_000
    return (0 ..< count).map { Int16(10_000 * sin(increment * Double($0))) }
}

private func writeTestSong(to url: URL, format: AVAudioFormat) throws {
    let samples = [Int16](repeating: 0, count: 48_000) + testTone(frequency: 1200, count: 48_000)
    let file = try AVAudioFile(forWriting: url, settings: format.settings, commonFormat: .pcmFormatInt16, interleaved: true)
    let buffer = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(samples.count)))
    buffer.frameLength = buffer.frameCapacity
    let channel = try #require(buffer.int16ChannelData?[0])
    channel.update(from: samples, count: samples.count)
    try file.write(from: buffer)
}

/// Measure the two distinct signals in the decoded AAC, including after encryption and delivery.
private func audioLevels(in asset: AVURLAsset) async throws -> (microphone: Double, music: Double) {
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

private func makeAudioSampleBuffer<T>(samples: [T], format: AVAudioFormat, timestamp: CMTime) throws -> CMSampleBuffer {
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

private func readAudioSamples<T>(from sampleBuffer: CMSampleBuffer, count: Int) throws -> [T] {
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
private var cameraPixelAttributes: CFDictionary {
    [kCVPixelBufferIOSurfacePropertiesKey: [:] as [CFString: Any]] as CFDictionary
}

extension UIView {
    func descendant<T: UIView>(_ type: T.Type, label: String? = nil) -> T? {
        if let view = self as? T, label == nil || accessibilityLabel == label { return view }
        for child in subviews {
            if let match = child.descendant(type, label: label) { return match }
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

func writeSyntheticPortraitMovie(to url: URL, metadata: [AVMetadataItem], portrait: Bool = true) async throws {
    let width = 320
    let height = 180

    let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
    writer.metadata = metadata

    let videoSettings: [String: Any] = [
        AVVideoCodecKey: AVVideoCodecType.h264,
        AVVideoWidthKey: width,
        AVVideoHeightKey: height,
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

    for frameIndex in 0 ..< 6 {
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

// MARK: - Flashpaper launch

@Suite("Flashpaper launch", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct FlashpaperLaunchTests {
    @Test("The launch vibration runs through the fire and ends before the ember trail")
    func haptics() async throws {
        let pattern = try FlashpaperFeedback.pattern()
        #expect(pattern.duration > 0.72 && pattern.duration < 0.85)
        guard CHHapticEngine.capabilitiesForHardware().supportsHaptics else { return }
        let feedback = FlashpaperFeedback()
        defer { feedback.stop() }
        await feedback.prepare()
        feedback.update(at: 0.04)
        try #require(feedback.state == .ready)
        feedback.update(at: 0.09)
        try #require(feedback.state == .playing)
        try await Task.sleep(for: .milliseconds(450))
        feedback.update(at: 0.54)
        #expect(feedback.state == .playing)
        let finishDeadline = ContinuousClock.now + .seconds(3)
        while feedback.state != .finished, ContinuousClock.now < finishDeadline {
            try await Task.sleep(for: .milliseconds(25))
        }
        #expect(feedback.state == .finished)
    }

    @Test("Skipping the burn cancels a pending vibration")
    func skipBurn() async {
        let feedback = FlashpaperFeedback()
        feedback.stop()
        await feedback.prepare()
        feedback.update(at: 0.12)
        #expect(feedback.state == .stopped)
    }

    @Test("A seeded fire eats all four edges of the live card without repainting its center")
    func cardBurnFrames() async throws {
        let width = 120, height = 240
        let descriptor = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm,
                                                                  width: width, height: height, mipmapped: false)
        descriptor.storageMode = .shared
        descriptor.usage = .renderTarget
        func pixels(_ texture: MTLTexture) -> [SIMD4<UInt8>] {
            var result = [SIMD4<UInt8>](repeating: .zero, count: width * height)
            result.withUnsafeMutableBytes { bytes in
                guard let base = bytes.baseAddress else { return }
                texture.getBytes(base, bytesPerRow: width * 4, from: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0)
            }
            return result
        }

        var previousPattern: [UInt8]?
        for seed: Float in [53, 871] {
            let prepared = try await FlashpaperRenderer.prepare(paper: nil, cardSeed: seed)
            let renderer = try #require(prepared)
            let target = try #require(renderer.device.makeTexture(descriptor: descriptor))
            let mask = try #require(renderer.device.makeTexture(descriptor: descriptor))
            func render(_ time: Float) async throws {
                let command = try #require(renderer.draw(to: target, time: time, mask: mask))
                let completed: Bool = await withCheckedContinuation { continuation in
                    command.addCompletedHandler { result in continuation.resume(returning: result.status == .completed) }
                    command.commit()
                }
                try #require(completed)
            }

            try await render(0)
            #expect(pixels(mask).allSatisfy { $0.w == 255 })
            #expect(pixels(target).allSatisfy { $0 == .zero })
            try await render(0.45)
            let middle = pixels(mask).map(\.w)
            let center = (height / 2) * width + width / 2
            #expect(middle[center] == 255)
            let overlay = pixels(target)
            #expect(overlay[center] == .zero)
            #expect(overlay.contains { $0.z > 220 && $0.x < 100 })
            #expect(middle.prefix(width).allSatisfy { $0 == 0 } && middle.suffix(width).allSatisfy { $0 == 0 })
            #expect((0 ..< height).allSatisfy { middle[$0 * width] == 0 && middle[($0 + 1) * width - 1] == 0 })
            if let previousPattern { #expect(middle != previousPattern) }
            previousPattern = middle

            try await render(0.65)
            let late = pixels(mask)
            #expect(middle.indices.allSatisfy { late[$0].w <= middle[$0] })
            try await render(Float(FlashpaperRenderer.duration))
            #expect(pixels(mask).allSatisfy { $0.w == 0 })
            #expect(pixels(target).allSatisfy { $0 == .zero })
        }
    }

    @Test("The GPU starts on the launch texture, reveals from the top and leaves no opaque pixels")
    func burnFrames() async throws {
        let size = 160
        let descriptor = MTLTextureDescriptor.texture2DDescriptor(
            pixelFormat: .bgra8Unorm, width: size, height: size * 2, mipmapped: false
        )
        descriptor.storageMode = .shared
        descriptor.usage = .renderTarget

        for style in [UIUserInterfaceStyle.dark, .light] {
            let traits = UITraitCollection(userInterfaceStyle: style)
            let sheet = try #require(UIImage(named: "FlashpaperSheet", in: .main, compatibleWith: traits)?.cgImage)
            let prepared = try await FlashpaperRenderer.prepare(paper: sheet)
            let renderer = try #require(prepared)
            let target = try #require(renderer.device.makeTexture(descriptor: descriptor))
            func frame(at time: Float) async throws -> [SIMD4<UInt8>] {
                let buffer = try #require(renderer.draw(to: target, time: time))
                let completed: Bool = await withCheckedContinuation { continuation in
                    buffer.addCompletedHandler { result in continuation.resume(returning: result.status == .completed) }
                    buffer.commit()
                }
                try #require(completed)
                var pixels = [SIMD4<UInt8>](repeating: .zero, count: size * size * 2)
                pixels.withUnsafeMutableBytes { bytes in
                    guard let base = bytes.baseAddress else { return }
                    target.getBytes(base, bytesPerRow: size * 4, from: MTLRegionMake2D(0, 0, size, size * 2), mipmapLevel: 0)
                }
                return pixels
            }

            let start = try await frame(at: 0)
            #expect(start.allSatisfy { $0.w == 255 })
            #expect((start[size * size].y > 128) == (style == .light))
            let mid = try await frame(at: 0.51)
            #expect(mid.prefix(size * 40).filter { $0.w == 0 }.count > size * 36)
            #expect(mid.suffix(size * 40).allSatisfy { $0.w == 255 })
            #expect(mid.contains { $0.z > 235 && $0.x < 60 && $0.w > 220 })
            let trail = try await frame(at: 1.05)
            #expect(trail.contains { $0.z > 0 && $0.z > $0.x })
            let end = try await frame(at: Float(FlashpaperRenderer.duration))
            #expect(end.allSatisfy { $0 == .zero })
        }
    }

    @Test("Launch audio hands off once when skipped or when the camera becomes interactive")
    func launchAudioHandoff() {
        for skipped in [false, true] {
            let sound = FlashpaperLaunchSound()
            var handoffs = 0
            sound.onFinish = { handoffs += 1 }
            sound.update(timeUntilInteraction: 0.04)
            #expect(handoffs == 0)
            #expect(FlashpaperLaunchSound.current === sound)
            if skipped {
                sound.finish()
            } else {
                sound.update(timeUntilInteraction: 0)
            }
            #expect(handoffs == 1)
            #expect(FlashpaperLaunchSound.current == nil)
            sound.finish()
            #expect(handoffs == 1)
        }
    }

    @Test("The fuse passes overhead, sparks pass either ear, and embers recede behind the listener")
    func burnPositions() {
        typealias Source = FlashpaperSpatialBurn.Source
        #expect(Source.strike.position(at: 0.06).z < 0)
        #expect(Source.fuse.position(at: 0.15).z < 0)
        #expect(Source.fuse.position(at: 0.64).y > 0.95)
        #expect(Source.fuse.position(at: 0.9).z > 0)
        #expect(Source.sparksLeft.position(at: 0.45).x < 0)
        #expect(Source.sparksRight.position(at: 0.45).x > 0)
        for source in [Source.sparksLeft, .sparksRight] {
            #expect(source.position(at: 0.2).z < 0)
            #expect(source.position(at: 0.8).z > 0)
        }
        for source in [Source.embersLeft, .embersRight] {
            #expect(source.position(at: 0.95).z > source.position(at: 0.5).z)
        }
    }

    @Test("The bundled mono sources render a clear stereo burn that fades with the animation")
    func renderSpatialBurn() async throws {
        let burn = try await FlashpaperSpatialBurn.load()
        let engine = burn.engine
        let sources = engine.attachedNodes.compactMap { $0 as? AVAudioPlayerNode }
        #expect(sources.count == FlashpaperSpatialBurn.Source.allCases.count)
        for source in sources {
            #expect(source.outputFormat(forBus: 0).channelCount == 1)
            #expect(engine.outputConnectionPoints(for: source, outputBus: 0).first?.node === burn.environment)
        }

        let format = try #require(AVAudioFormat(standardFormatWithSampleRate: 44100, channels: 2))
        let frames = AVAudioFrameCount(format.sampleRate / 60)
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
        burn.environment.outputType = .headphones
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: frames)
        defer { burn.stop() }
        try burn.start()
        try burn.play()

        var peak: Float = 0
        var difference: Float = 0
        var mono: Float = 0
        var tail: Float = 0
        for frame in 0 ..< Int(FlashpaperRenderer.duration * 60) {
            burn.followPlayback()
            if frame == 38 {
                #expect(sources.contains { $0.position.y > 0.95 && abs($0.position.x) < 0.2 })
            }
            let status = try engine.renderOffline(frames, to: buffer)
            try #require(status == .success)
            let channels = try #require(buffer.floatChannelData)
            for index in 0 ..< Int(buffer.frameLength) {
                let left = channels[0][index]
                let right = channels[1][index]
                let amplitude = max(abs(left), abs(right))
                peak = max(peak, amplitude)
                difference += abs(left - right)
                mono += abs(left + right)
                if frame >= 69 { tail = max(tail, amplitude) }
            }
        }
        #expect(peak > 0.02 && peak < 1)
        #expect(difference > mono * 0.05)
        #expect(mono > difference * 0.5)
        #expect(tail < peak * 0.01)
    }

    @Test("The stereo fallback has distinct channels and ends before the embers disappear")
    func soundLength() throws {
        let file = try #require(Bundle.main.url(forResource: "FlashBurn", withExtension: "wav"))
        let player = try AVAudioPlayer(contentsOf: file)
        #expect(player.numberOfChannels == 2)
        let audio = try AVAudioFile(forReading: file)
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: audio.processingFormat,
                                                  frameCapacity: AVAudioFrameCount(audio.length)))
        try audio.read(into: buffer)
        try #require(buffer.format.channelCount == 2)
        let channels = try #require(buffer.floatChannelData)
        let frames = 0 ..< Int(buffer.frameLength)
        #expect(frames.contains { abs(channels[0][$0] - channels[1][$0]) > 0.01 })
        #expect(player.duration > 0.8 && player.duration < FlashpaperRenderer.duration)
        #expect(FlashpaperRenderer.duration < 2)
    }
}
