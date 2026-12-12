// TapsnapTests.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import CloudKit
import CoreLocation
import CryptoKit
import Foundation
import Synchronization
import Testing
import UIKit
@testable import Tapsnap

// MARK: - Cryptography & Multi-Recipient Encryption

@Suite("Public Key Cryptography")
struct PublicKeyCryptographyTests {
    private let pki = PublicKeyCryptography()

    @Test func `encrypt and decrypt round-trip preserves exact bytes`() throws {
        let aliceSigning = Curve25519.Signing.PrivateKey()
        let bobEncryption = Curve25519.KeyAgreement.PrivateKey()
        let payload = Data("Hello TapSnap iOS 26!".utf8) + Data(repeating: 0xAB, count: 4096)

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
        let account = "app.tapsnap.tests.key.\(UUID().uuidString)"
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

@Suite("Timestamps & Media Metadata")
struct TimestampAndMetadataTests {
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

    @Test func `photo watermark then metadata round-trip preserves EXIF, GPS, timestamp, music, and avatar`() throws {
        let baseImage = makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemBlue)
        let watermark = makeSolidImage(size: CGSize(width: 240, height: 80), color: .systemYellow)
        let avatarData = try #require(makeSolidImage(size: CGSize(width: 32, height: 32), color: .systemGreen).pngData())

        let composited = PhotoCompositor.compositeWatermark(watermark, onto: baseImage)
        let encoded = try #require(PhotoCompositor.encodeImageData(from: composited))

        let captureDate = Date(timeIntervalSince1970: 1_797_085_413.25)
        let location = CLLocation(latitude: -33.8688, longitude: -151.2093) // South + West hemisphere test
        let cover = try #require(makeSolidImage(size: CGSize(width: 64, height: 64), color: .purple).pngData())
        let music = MusicMetadataSnapshot(coverArtData: cover, title: "Midnight City", artist: "M83", songId: "12345")

        let withMetadata = try #require(
            encoded.updateMetadata(
                group: "Weekend Crew",
                author: "Joe",
                address: "Sydney, NSW",
                location: location,
                date: captureDate,
                avatarData: avatarData,
                music: music
            )
        )

        #expect(CKContainer.isImageData(withMetadata))
        #expect(UIImage(data: withMetadata) != nil)

        let parsed = try #require(withMetadata.playbackMetadata)
        #expect(parsed.group == "Weekend Crew")
        #expect(parsed.author == "Joe")
        #expect(parsed.address == "Sydney, NSW")
        #expect(abs(parsed.date.timeIntervalSince(captureDate)) < 0.005)
        #expect(parsed.title == "Midnight City")
        #expect(parsed.artist == "M83")
        #expect(parsed.songId == "12345")
        #expect(parsed.coverArt?.size == CGSize(width: 64, height: 64))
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
        let metadata = [AVMetadataItem].movieMetadata(
            group: "Road Trip",
            author: "Alice",
            address: "San Francisco, CA",
            location: location,
            date: captureDate
        )

        try await writeSyntheticPortraitMovie(to: inputURL, metadata: metadata)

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

@Suite("CloudKit Routing & Sync")
struct CloudKitRoutingTests {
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
        let suiteName = "app.tapsnap.tests.\(UUID().uuidString)"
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

@Suite("Pending Send State Machine")
struct PendingSendStateMachineTests {
    @Test func `fast encryption waits for countdown then sends`() {
        var sm = PendingSendStateMachine<[String]>()
        let (sendID, flushed) = sm.beginCapture()
        #expect(flushed == nil)
        #expect(sm.isCancellable)

        let readyResult = sm.markPayloadReady(["msg1"], for: sendID)
        #expect(readyResult == nil)
        let toSend = sm.markCountdownElapsed(for: sendID)
        #expect(toSend == ["msg1"])
        #expect(!sm.isCancellable)
    }

    @Test func `slow encryption after countdown sends immediately when ready`() {
        var sm = PendingSendStateMachine<[String]>()
        let (sendID, _) = sm.beginCapture()

        let elapsedResult = sm.markCountdownElapsed(for: sendID)
        #expect(elapsedResult == nil)
        let toSend = sm.markPayloadReady(["video-msg"], for: sendID)
        #expect(toSend == ["video-msg"])
    }

    @Test func `cancelling before encryption completes discards payload`() {
        var sm = PendingSendStateMachine<[String]>()
        let (sendID, _) = sm.beginCapture()

        let didCancel = sm.cancelActiveSend()
        #expect(didCancel)
        let readyAfterCancel = sm.markPayloadReady(["cancelled-msg"], for: sendID)
        #expect(readyAfterCancel == nil)
        let elapsedAfterCancel = sm.markCountdownElapsed(for: sendID)
        #expect(elapsedAfterCancel == nil)
    }

    @Test func `cancelling during countdown prevents send when timer fires`() {
        var sm = PendingSendStateMachine<[String]>()
        let (sendID, _) = sm.beginCapture()

        let readyResult = sm.markPayloadReady(["msg"], for: sendID)
        #expect(readyResult == nil)
        let didCancel = sm.cancelActiveSend()
        #expect(didCancel)
        let elapsedAfterCancel = sm.markCountdownElapsed(for: sendID)
        #expect(elapsedAfterCancel == nil)
    }

    @Test func `rapid second capture flushes ready first payload`() {
        var sm = PendingSendStateMachine<[String]>()
        let (firstID, _) = sm.beginCapture()
        let firstReady = sm.markPayloadReady(["first-group"], for: firstID)
        #expect(firstReady == nil)

        let (secondID, flushed) = sm.beginCapture()
        #expect(flushed == ["first-group"])
        let staleElapsed = sm.markCountdownElapsed(for: firstID)
        #expect(staleElapsed == nil)
        let secondReady = sm.markPayloadReady(["second-group"], for: secondID)
        #expect(secondReady == nil)
        let secondElapsed = sm.markCountdownElapsed(for: secondID)
        #expect(secondElapsed == ["second-group"])
    }
}

@Suite("CloudKit Fresh Container & Onboarding Tests")
struct CloudKitBootstrapAndOnboardingTests {
    @Test("Deterministic CloudKit record IDs avoid requiring queryable indexes")
    func deterministicRecordIDs() {
        let userID = CKRecord.ID(recordName: "_abc123def456")
        let aliasID = CKContainer.userAliasRecordID(for: userID)
        let publicKeyID = CKContainer.publicKeyRecordID(for: userID)
        let privateKeyID = CKContainer.privateKeyRecordID

        #expect(aliasID.recordName == "tapsnap-user-_abc123def456")
        #expect(publicKeyID.recordName == "tapsnap-public-key-_abc123def456")
        #expect(privateKeyID.recordName == "tapsnap-private-key")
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

        vc.setButtonTitle("Open Settings")
        #expect(vc.valueButton.configuration?.title == "Open Settings")
    }

    @Test("Every onboarding step keeps the primary action in reach and only optional steps offer a skip")
    @MainActor
    func onboardingStepLayout() {
        let root = RootViewController()
        let steps = [root.onboardingICloud, root.onboardingCamera, root.onboardingMicrophone,
                     root.onboardingNotifications, root.onboardingLocation]
        var buttonPositions = Set<CGFloat>()
        for page in steps {
            page.traitOverrides.preferredContentSizeCategory = .large
            page.view.frame = CGRect(x: 0, y: 0, width: 375, height: 647)
            page.view.layoutIfNeeded()
            let primary = page.valueButton.convert(page.valueButton.bounds, to: page.view)
            #expect(page.view.bounds.contains(primary))
            #expect(primary.height >= 44)
            buttonPositions.insert(primary.midY)

            let optional = page === root.onboardingNotifications || page === root.onboardingLocation
            #expect(page.secondaryButton.isHidden == !optional)
            if optional {
                let secondary = page.secondaryButton.convert(page.secondaryButton.bounds, to: page.view)
                #expect(secondary.minY >= primary.maxY)
                #expect(page.view.bounds.contains(secondary))
            }
        }
        #expect(buttonPositions.count == 1)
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

@Suite("Playback cards")
struct PlaybackCardTests {
    private let size = CGSize(width: 370, height: 660)

    @Test("Drag pulses increase with travel, stay quiet at rest and rearm after pulling back")
    func dragFeedback() {
        var feedback = PlaybackDragFeedback()
        let threshold = PlaybackFlick.distanceThreshold(in: size)
        var pulses: [CGFloat] = []
        for step in 0 ..< 4 {
            let distance = (CGFloat(step) + 0.5) * threshold / 4
            let time = TimeInterval(step)
            if case let .drag(strength) = feedback.update(distance: distance, in: size, now: time) {
                pulses.append(strength)
            }
            let held = feedback.update(distance: distance, in: size, now: time + 0.5)
            #expect(held == nil)
        }
        #expect(pulses.count == 4)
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
        #expect(cues == [.drag(0.25), .threshold])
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
        #expect(controller.toolbarItems?.contains { $0.customView is CurrentSongView } == false)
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

    @Test("A title alone shows the song between Save and Heart, even on a narrow screen")
    @MainActor
    func songWithoutArtwork() throws {
        let title = "A very long song title that needs to truncate"
        let music = MusicMetadataSnapshot(coverArtData: nil, title: title, artist: nil, songId: nil)
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        let photo = try #require(image.jpegData(compressionQuality: 1))
        let data = try #require(photo.updateMetadata(group: nil, author: nil, address: nil,
                                                     location: nil, date: Date(), music: music))
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("jpg")
        try data.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }

        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: 320, height: 568)
        controller.view.layoutIfNeeded()
        let items = try #require(controller.toolbarItems)
        #expect(items.first?.accessibilityLabel == "Save to Photos")
        #expect(items.last?.accessibilityLabel == "Favorite")
        let song = try #require(items.compactMap { $0.customView as? CurrentSongView }.first)
        #expect(song.accessibilityLabel == title)
        let size = song.systemLayoutSizeFitting(UIView.layoutFittingCompressedSize)
        #expect(size.width > 100 && size.width < 200)
        #expect(size.height == 48)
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
        #expect(card.superview?.transform.tx == 210)
        stack.release(velocity: .zero, cancelled: true)
        #expect(!stack.isAdvancing)
        #expect(card.superview?.transform == .identity)
        #expect(advances == 0)
        #expect(!cues.contains(.flick))

        stack.track(CGPoint(x: -32, y: 0))
        stack.release(velocity: CGPoint(x: -1100, y: 0))
        stack.release(velocity: CGPoint(x: -1100, y: 0))
        #expect(stack.isAdvancing)
        let deadline = ContinuousClock.now + .seconds(2)
        while advances == 0, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(advances == 1)
        #expect(cues.filter { $0 == .flick }.count == 1)
    }
}

@Suite("Camera Flip Animation")
struct CameraFlipAnimationTests {
    @Test("Flip direction is symmetric between front and back cameras")
    func symmetricFlipDirection() {
        let toFront = CameraFlipGeometry.directionSign(for: .front)
        let toBack = CameraFlipGeometry.directionSign(for: .back)
        #expect(toFront == -toBack)
        #expect(abs(toFront) == 1.0)
    }

    @Test("Flip transform applies 3D perspective and non-zero midpoint scale")
    func transformPerspectiveAndScale() {
        let rest = CameraFlipGeometry.transform(angle: 0, scale: 1.0)
        #expect(rest.m34 == CameraFlipGeometry.perspectiveDepth)
        #expect(rest.m34 < 0)

        let midpoint = CameraFlipGeometry.transform(angle: .pi / 2, scale: CameraFlipGeometry.midpointScale)
        let expectedPerspectiveTerm = abs(CameraFlipGeometry.perspectiveDepth * CameraFlipGeometry.midpointScale)
        #expect(abs(abs(midpoint.m14) - expectedPerspectiveTerm) < 0.00001)
        #expect(abs(midpoint.m22 - CameraFlipGeometry.midpointScale) < 0.0001)
        #expect(CameraFlipGeometry.midpointScale > 0.85)
    }

    @Test("Rapidly interrupted camera flips settle cleanly at identity with blur hidden")
    @MainActor
    func rapidInterruptedFlipsSettleCleanly() async throws {
        let preview = CameraPreviewView(session: AVCaptureSession())
        preview.frame = CGRect(x: 0, y: 0, width: 390, height: 600)
        preview.layoutIfNeeded()

        let completedSwitches = Mutex<[AVCaptureDevice.Position]>([])
        preview.animateCameraFlip(to: .front, reduceMotion: false) {
            try? await Task.sleep(for: .milliseconds(30))
            completedSwitches.withLock { $0.append(.front) }
        }
        try await Task.sleep(for: .milliseconds(40))
        preview.animateCameraFlip(to: .back, reduceMotion: false) {
            try? await Task.sleep(for: .milliseconds(20))
            completedSwitches.withLock { $0.append(.back) }
        }

        // Wait for the second flip to finish its reveal phase cleanly under parallel test load.
        let deadline = ContinuousClock.now + .seconds(2)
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
        preview.animateCameraFlip(to: .front, reduceMotion: true) {
            try? await Task.sleep(for: .milliseconds(20))
            didSwitch.withLock { $0 = true }
        }

        let deadline = ContinuousClock.now + .seconds(2)
        while !didSwitch.withLock({ $0 }) || preview.isFlipBlurVisible {
            if ContinuousClock.now >= deadline { break }
            try await Task.sleep(for: .milliseconds(25))
        }

        #expect(didSwitch.withLock { $0 })
        #expect(!preview.isFlipBlurVisible)
        #expect(CATransform3DEqualToTransform(preview.previewLayerTransform, CATransform3DIdentity))
    }
}

@Suite("Tap-to-Pair Proximity Pairing")
struct ProximityPairingTests {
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
                containerIdentifier: CKContainer.tapsnapContainerIdentifier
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

        vc.render(state: .searching(role: .join, groupName: nil))
        #expect(vc.statusTitleLabel.text == "Hold Near a Friend's iPhone")
        #expect(vc.actionButton.isHidden)

        let peer = PairingPeerSummary(
            peerKey: "TS-1234",
            displayName: "SR2",
            distanceMeters: 0.24,
            closeness: 0.87,
            uwbAvailable: true
        )
        vc.render(state: .connected(role: .host, peer: peer, groupName: "Crew"))
        #expect(vc.statusTitleLabel.text == "Connected to SR2")
        #expect(!vc.actionButton.isHidden)
        #expect(vc.actionButton.configuration?.title == "Send Invite Now")

        vc.render(state: .joined(groupName: "Crew", hostName: "Joe", alreadyMember: false))
        #expect(vc.statusTitleLabel.text == "Joined \"Crew\"!")
        #expect(vc.actionButton.configuration?.title == "Done")
    }
}

// MARK: - Test Helpers

private func makeSolidImage(size: CGSize, color: UIColor) -> UIImage {
    let format = UIGraphicsImageRendererFormat()
    format.scale = 1.0
    format.opaque = true
    return UIGraphicsImageRenderer(size: size, format: format).image { context in
        color.setFill()
        context.fill(CGRect(origin: .zero, size: size))
    }
}

private func writeSyntheticPortraitMovie(to url: URL, metadata: [AVMetadataItem]) async throws {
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
    input.transform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: CGFloat(height), ty: 0)

    let adaptor = AVAssetWriterInputPixelBufferAdaptor(
        assetWriterInput: input,
        sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32ARGB,
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height,
        ]
    )

    writer.add(input)
    writer.startWriting()
    writer.startSession(atSourceTime: .zero)

    for frameIndex in 0 ..< 6 {
        while !input.isReadyForMoreMediaData {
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
            let presentationTime = CMTime(value: CMTimeValue(frameIndex), timescale: 30)
            adaptor.append(buffer, withPresentationTime: presentationTime)
        }
    }

    input.markAsFinished()
    await writer.finishWriting()
    if let error = writer.error {
        throw error
    }
}
