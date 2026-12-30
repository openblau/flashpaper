// CameraEditorAndGridTests.swift
// Copyright (c) 2026 Flashpaper, LLC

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
import NearbyConnections
import PencilKit
import Synchronization
import Testing
import UIKit
@testable import Flashpaper

private final class RejectingInvitationPresenter: UIViewController {
    override func present(_: UIViewController, animated _: Bool, completion _: (() -> Void)? = nil) {}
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
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let credentials = PeerCredentialStore(directory: directory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let incoming = try #require(URL(string: PhoneGroupLink.app + link.bytes.pushBase64))
        #expect(SceneDelegate.queuePhoneLink([incoming], defaults: defaults, credentials: credentials))
        #expect(!SceneDelegate.queuePhoneLink([URL(string: "com.joeblau.flashpaper.spotify://callback")!], defaults: defaults, credentials: credentials))
        let stored = try #require(credentials.read(SceneDelegate.pendingLink))
        let queued = try #require(stored.first)
        #expect(try PhoneGroupLink(queued, now: now + 60_000).url == link.url)
        #expect(SceneDelegate.scopedPhoneLink(stored, account: "account-a") == [queued, "account-a"])
        #expect(SceneDelegate.scopedPhoneLink([queued, "account-a"], account: "account-b") == nil)
        #expect(defaults.stringArray(forKey: SceneDelegate.pendingLink) == nil)
        #expect(defaults.object(forKey: SceneDelegate.pendingLink) as? Bool == true)
    }

    @Test("A queued phone invitation survives a profile alias update")
    func phoneLinkSurvivesAliasUpdate() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let credentials = PeerCredentialStore(directory: directory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let creator = CKRecord.ID(recordName: "_stable-\(UUID().uuidString)")
        func alias(_ recordName: String) -> CKRecord {
            let record = CKRecord(recordType: .userAlias, recordID: .init(recordName: recordName))
            record[UserAliasKey.creator] = CKRecord.Reference(recordID: creator, action: .none)
            return record
        }
        let original = alias("legacy-alias-\(UUID().uuidString)")
        let updated = alias("flashpaper-user-\(creator.recordName)")
        let previousProfile = Current.cloudKitUserSubject.value
        defer { Current.cloudKitUserSubject.send(previousProfile) }
        Current.cloudKitUserSubject.send(original)
        let incoming = try #require(URL(string: PhoneGroupLink.app + "fixture"))
        #expect(SceneDelegate.queuePhoneLink([incoming], defaults: defaults, credentials: credentials))
        let stored = try #require(credentials.read(SceneDelegate.pendingLink))
        #expect(stored.last == creator.recordName)
        #expect(SceneDelegate.scopedPhoneLink(stored, for: updated) == [incoming.absoluteString, creator.recordName])
        // Links queued before stable scoping still belong to the current alias.
        #expect(SceneDelegate.scopedPhoneLink([incoming.absoluteString, original.recordID.recordName], for: original) != nil)
        let other = CKRecord(recordType: .userAlias, recordID: .init(recordName: "other-alias"))
        #expect(SceneDelegate.scopedPhoneLink(stored, for: other) == nil)
    }

    @Test("A rejected phone invitation presentation clears its in-flight state for retry")
    func rejectedPhoneLinkPresentation() async throws {
        let defaults = UserDefaults.standard
        let credentials = PeerCredentialStore.shared
        let previousLink = defaults.object(forKey: SceneDelegate.pendingLink)
        let previousStored = credentials.read(SceneDelegate.pendingLink)
        let previousProfile = Current.cloudKitUserSubject.value
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer {
            if let previousLink { defaults.set(previousLink, forKey: SceneDelegate.pendingLink) }
            else { defaults.removeObject(forKey: SceneDelegate.pendingLink) }
            if let previousStored { try? credentials.write(previousStored, for: SceneDelegate.pendingLink) }
            else { credentials.remove(SceneDelegate.pendingLink) }
            Current.cloudKitUserSubject.send(previousProfile)
            Current.cloudKitGroupsSubject.send(previousGroups)
        }
        let profile = CKRecord(recordType: .userAlias)
        // Pending links are account-scoped and live in the protected credential store (#82).
        try credentials.write(["synthetic-invite", profile.recordID.recordName], for: SceneDelegate.pendingLink)
        defaults.set(true, forKey: SceneDelegate.pendingLink)
        Current.cloudKitUserSubject.send(profile)
        Current.cloudKitGroupsSubject.send([])

        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let presenter = RejectingInvitationPresenter()
        window.rootViewController = presenter
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        let delegate = SceneDelegate()
        delegate.window = window
        delegate.showPhoneLink()
        #expect(delegate.presentingLink)
        for _ in 0 ..< 20 where delegate.presentingLink {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(!delegate.presentingLink)
        #expect(credentials.read(SceneDelegate.pendingLink) == ["synthetic-invite", profile.recordID.recordName])
    }

    @Test("Identity conflict alert clears presenting flag if dropped and retries cleanly when presenter is ready")
    @MainActor
    func identityConflictPresentationRetriesAfterDropOrBlocker() async throws {
        let previousConflict = Current.identityConflictSubject.value
        defer { Current.identityConflictSubject.send(previousConflict) }
        Current.identityConflictSubject.send(true)

        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let rejecting = RejectingInvitationPresenter()
        window.rootViewController = rejecting
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()

        let delegate = SceneDelegate()
        delegate.window = window
        delegate.showIdentityConflict()
        #expect(delegate.presentingIdentityConflict)
        for _ in 0 ..< 20 where delegate.presentingIdentityConflict {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(!delegate.presentingIdentityConflict)

        // Once a normal presenter is installed, retrying presents the alert cleanly.
        let ready = UIViewController()
        window.rootViewController = ready
        window.layoutIfNeeded()
        delegate.showIdentityConflict()
        #expect(delegate.presentingIdentityConflict)
        let alert = try #require(ready.presentedViewController as? UIAlertController)
        #expect(alert.title == "Flashpaper Is Active on Another Device")
        alert.dismiss(animated: false)
    }

    @Test func phoneLinkUsesTheSameWireFormatAsAndroid() throws {
        let now: Int64 = 1_800_000_000_123
        let text = PhoneGroupLink.web + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh9GUEcxAQAAAABrSdIAEAAAAAAAQACAAAAAAAAAASAAAAAAAEAAgAAAAAAAAAIAAAGjGFxQe1dlZWtlbmQg8J-agA"
        let example = try PhoneGroupLink(text, now: now)
        #expect(example.offer.title == "Weekend 🚀")
        // Legacy 151-char v1 box from un-updated Android client still accepted during rolling migration.
        let androidBoxV1 = "NYBy1jZYgNGu6jKa35EhODhR7SGijjt16WXQ0s0WYlTHVSOlRBpXUbu9YnTrWR_nyIojkUPBDCUJCqS1-GVmpmceMq3ErJJ800NJJ0ZkFKcaL-liRPoSwR_MKJu-t6sIJ98-bg3Zo8P0NUkPf8mG5rA"
        // Hardened 215-char v2 ephemeral + HMAC possession-proof box (hides joiner's static pubkey).
        let v2Box = "Z13VdO13iTELPS52gfN5C0ZsdzsVIf7PNld5WDcepS8BAgMEBQYHCAkKCwyfUhQHTv8lsrv7JFuIJNd7mqVZZu6qOd0piDm26uZ6dyzAmw94oJTr0CAjbY9eEwUiNcgkZcS2H6dH6eb0Le5NQEvMniZfBuY4C8UnywZwa_7c3mLQvCpbEgI5nA-Hm3Pt3yFCDfYS4prGBkHcRZRzDEHBGzQ"
        let a = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(0 ..< 32))
        let b = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(32 ..< 64))
        let c = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(64 ..< 96))
        let fixture = try PhoneGroupLink(owner: a.publicKey.rawRepresentation, offer: example.offer)
        #expect(try fixture.claimant(androidBoxV1, key: a, now: now) == b.publicKey.rawRepresentation)
        #expect(try fixture.claimant(v2Box, key: a, now: now) == b.publicKey.rawRepresentation)
        #expect(!v2Box.contains(b.publicKey.rawRepresentation.pushBase64.prefix(16)))
        #expect(example.url.absoluteString == text)
        #expect(example.route == "CNZdKRK25qF4-yh_PQN4140H92FtquLdoPtq58iYNKo")
        #expect(throws: PushError.self) { try PhoneGroupLink(text, now: now + 86_400_000) }
        #expect(throws: PushError.self) { try PhoneGroupLink(text + "=", now: now) }
        #expect(throws: PushError.self) { try PhoneGroupLink(text.replacingOccurrences(of: "web.app", with: "example.com"), now: now) }

        // Cross-platform FPK1 / FPK2 graceful peer key rotation vectors (must match Android PeerPushTest).
        let rotID = try #require(UUID(uuidString: "CAFEBABE-0000-4000-8000-000000000042"))
        let fpk1 = try PeerKeyRotate.create(oldKey: a, newKey: c, peer: b.publicKey.rawRepresentation, sentAt: now / 1000, id: rotID)
        #expect(fpk1.pushBase64 == "RlBLMQAAAABrSdIAyv66vgAAQACAAAAAAAAAQnmmMe7eG_nJjxIDLN6t0OegeTmPx4a4jMhG7ImvhaUa5SwoMOngyTOeZHf4ovumgQ")
        let decodedRotate = try PeerKeyRotate.decodeAndVerify(fpk1, localKey: b, oldPeerPublicKey: a.publicKey.rawRepresentation, now: now / 1000)
        #expect(decodedRotate.id == rotID)
        #expect(decodedRotate.newPublicKey == c.publicKey.rawRepresentation)
        var tamperedFpk1 = fpk1
        tamperedFpk1[75] ^= 0x01
        #expect(throws: PushError.self) {
            _ = try PeerKeyRotate.decodeAndVerify(tamperedFpk1, localKey: b, oldPeerPublicKey: a.publicKey.rawRepresentation, now: now / 1000)
        }
        let fpk2 = try PeerKeyRotate.encodeAck(oldPublicKey: a.publicKey.rawRepresentation, id: rotID, sentAt: now / 1000)
        #expect(fpk2.pushBase64 == "RlBLMgAAAABrSdIAyv66vgAAQACAAAAAAAAAQo9Axa22jyViSuWyFOp2em7JTYKdPXteGtG6bz4hOChf")
        #expect(try PeerKeyRotate.decodeAck(fpk2, expectedOldPublicKey: a.publicKey.rawRepresentation, now: now / 1000) == rotID)
        #expect(throws: PushError.self) {
            _ = try PeerKeyRotate.decodeAck(fpk2, expectedOldPublicKey: c.publicKey.rawRepresentation, now: now / 1000)
        }

        let owner = Curve25519.KeyAgreement.PrivateKey()
        let member = Curve25519.KeyAgreement.PrivateKey()
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: example.offer)
        let box = try link.request(using: member)
        #expect(box.utf8.count == 215)
        #expect(!box.contains(member.publicKey.rawRepresentation.pushBase64.prefix(16)))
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

    @Test func handoffAcknowledgesBeforeRevocationAndStopsAfterFailure() async throws {
        enum SyntheticFailure: Error { case step }
        var events = [String]()
        try await PeerHandoff.run(
            registerRoute: { events.append("register") },
            sendAcknowledgement: { events.append("acknowledge") },
            revokeOldRoute: { events.append("revoke") }
        )
        #expect(events == ["register", "acknowledge", "revoke"])

        for failedStep in 1...2 {
            events.removeAll()
            var failed = false
            do {
                try await PeerHandoff.run(
                    registerRoute: {
                        events.append("register")
                        if failedStep == 1 { throw SyntheticFailure.step }
                    },
                    sendAcknowledgement: {
                        events.append("acknowledge")
                        if failedStep == 2 { throw SyntheticFailure.step }
                    },
                    revokeOldRoute: { events.append("revoke") }
                )
            } catch {
                failed = true
            }
            #expect(failed)
            #expect(events == (failedStep == 1 ? ["register"] : ["register", "acknowledge"]))
        }
    }

    @Test("Each phone link admits one new member independently, even when issued together")
    func independentPhoneLinks() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let credentials = PeerCredentialStore(directory: directory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let push = PeerPush(defaults: defaults, credentials: credentials)
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let first = Curve25519.KeyAgreement.PrivateKey()
        let second = Curve25519.KeyAgreement.PrivateKey()
        let third = Curve25519.KeyAgreement.PrivateKey()
        let group = UUID()
        let record = CKRecord(recordType: .group, recordID: .init(recordName: group.uuidString))
        let now: Int64 = 1_800_000_000_123
        func issue(_ time: Int64) throws -> PhoneGroupLink {
            let offer = GroupSignal(action: .invite, group: group, generation: time, title: "Weekend", sentAt: time / 1000)
            let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: offer)
            try push.saveLink(link, credential: offer.id.uuidString, now: time)
            return link
        }
        func joined(_ link: PhoneGroupLink, _ box: String, at time: Int64) -> Bool {
            let result = push.acceptLink(route: link.route, box: box, key: owner, groups: [record], now: time)
            guard case let .joined(effect, credential) = result else { return false }
            #expect(credential == link.offer.id.uuidString)
            #expect(effect.entry.state == .member && effect.entry.viaLink == true)
            return true
        }

        let a = try issue(now)
        let b = try issue(now)
        #expect(a.url != b.url)
        let credentialSlot = "peer.invite." + owner.publicKey.rawRepresentation.pushBase64 + "." + a.route
        #expect(credentials.read(credentialSlot) == [a.url.absoluteString, a.offer.id.uuidString])
        #expect(defaults.stringArray(forKey: credentialSlot) == nil)
        #expect(defaults.object(forKey: credentialSlot) as? Bool == true)
        let firstBox = try a.request(using: first)
        let secondBox = try b.request(using: second)
        #expect(!joined(a, secondBox, at: now))
        _ = push.acceptLink(route: a.route, box: firstBox, key: owner, groups: nil, now: now)
        _ = push.acceptLink(route: b.route, box: secondBox, key: owner, groups: nil, now: now)
        #expect(push.rows(owner).isEmpty)
        let pending = PeerPush(defaults: defaults, credentials: credentials).pendingLinkRequests(for: owner.publicKey.rawRepresentation)
        #expect(pending == [a.route: firstBox, b.route: secondBox])
        #expect(try joined(b, #require(pending[b.route]), at: now))
        #expect(push.pendingLinkRequests(for: owner.publicKey.rawRepresentation) == [a.route: firstBox])
        #expect(!joined(b, secondBox, at: now))
        #expect(try !joined(b, b.request(using: third), at: now))
        #expect(try !joined(a, a.request(using: second), at: now))
        let c = try issue(now + 1)
        #expect(joined(a, firstBox, at: now + 60000))
        #expect(push.pendingLinkRequests(for: owner.publicKey.rawRepresentation).isEmpty)
        #expect(try joined(c, c.request(using: third), at: now + 120_000))
        #expect(Set(push.rows(owner).map(\.peer)) == Set([first, second, third].map { $0.publicKey.rawRepresentation }))

        let late = Curve25519.KeyAgreement.PrivateKey()
        let d = try issue(now + 120_000)
        let e = try issue(now + 180_000)
        let expiry = d.offer.generation + 86_400_000
        #expect(try !joined(d, d.request(using: late), at: expiry))
        #expect(try joined(e, e.request(using: late), at: expiry))
    }

    @Test("Private groups can send to phone members without a CloudKit share")
    func privateGroupRecipients() async throws {
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Hikers"
        let result = await CKContainer.flashpaper.resolveRecipients(for: group)
        let recipients = try result.get()
        #expect(recipients.group.recordID == group.recordID)
        #expect(recipients.expectedCount == 0 && recipients.publicKeys.isEmpty)
        #expect(recipients.scope == .private && group.share == nil)
    }

    @Test("Edit Group offers separate iCloud (iPhone) and Android / Cross-Platform invite actions")
    func editorInvite() async throws {
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Hikers"
        let editor = GroupEditorViewController(group: group)
        let iCloudURL = try #require(URL(string: "https://www.icloud.com/share/hikers"))
        let crossURL = try #require(URL(string: PhoneGroupLink.web + "hikers"))
        var iCloudRequests: [CKRecord.ID] = []
        var crossRequests: [CKRecord.ID] = []
        editor.loadInviteURL = { selected in
            iCloudRequests.append(selected.recordID)
            return iCloudURL
        }
        editor.loadCrossPlatformInviteURL = { selected in
            crossRequests.append(selected.recordID)
            return crossURL
        }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UINavigationController(rootViewController: editor)
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        let iCloudButton = try #require(editor.view.descendant(UIButton.self, label: "Invite iPhone (iCloud)"))
        let androidButton = try #require(editor.view.descendant(UIButton.self, label: "Invite Android"))
        #expect(iCloudRequests.isEmpty && crossRequests.isEmpty && iCloudButton.isEnabled && androidButton.isEnabled)
        #expect(editor.navigationItem.rightBarButtonItem?.isEnabled == false)
        iCloudButton.sendActions(for: .touchUpInside)
        #expect(!iCloudButton.isEnabled && !androidButton.isEnabled)
        let deadline1 = ContinuousClock.now + .seconds(5)
        while editor.presentedViewController == nil, ContinuousClock.now < deadline1 {
            try await Task.sleep(for: .milliseconds(20))
        }
        let iCloudSheet = try #require(editor.presentedViewController as? UIAlertController)
        #expect(iCloudRequests == [group.recordID] && crossRequests.isEmpty)
        #expect(iCloudSheet.message?.contains("iCloud share") == true)
        #expect(iCloudSheet.actions.map(\.title).contains("Copy Link"))
        #expect(iCloudSheet.actions.map(\.title).contains("Share Link"))
        iCloudSheet.dismiss(animated: false)
        let dismissDeadline = ContinuousClock.now + .seconds(5)
        while editor.presentedViewController != nil && ContinuousClock.now < dismissDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }

        androidButton.sendActions(for: .touchUpInside)
        let deadline2 = ContinuousClock.now + .seconds(5)
        while editor.presentedViewController == nil && ContinuousClock.now < deadline2 {
            try await Task.sleep(for: .milliseconds(20))
        }
        let androidSheet = try #require(editor.presentedViewController as? UIAlertController)
        #expect(crossRequests == [group.recordID])
        #expect(androidSheet.message?.contains("once on iPhone or Android") == true)
        #expect(iCloudButton.isEnabled && androidButton.isEnabled && editor.navigationItem.rightBarButtonItem?.isEnabled == false)
    }

    @Test("Only existing groups owned by the editor have invite and delete buttons")
    func editorInviteOwnership() {
        let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "anotherOwner")
        let member = CKRecord(recordType: .group, recordID: .init(recordName: "member", zoneID: zone))
        for editor in [GroupEditorViewController(), GroupEditorViewController(group: member)] {
            editor.loadViewIfNeeded()
            #expect(editor.view.descendant(UIButton.self, label: "Invite iPhone (iCloud)") == nil)
            #expect(editor.view.descendant(UIButton.self, label: "Invite Android") == nil)
            #expect(editor.view.descendant(UIButton.self, label: L10n.titleDeleteGroup) == nil)
        }
    }

    @Test("Edit Group shows Delete Group with a CONFIRM alert warning that everybody is removed")
    func editorDeleteGroupConfirmation() async throws {
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Hikers"
        let editor = GroupEditorViewController(group: group)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UINavigationController(rootViewController: editor)
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()

        let deleteButton = try #require(editor.view.descendant(UIButton.self, label: L10n.titleDeleteGroup))
        #expect(deleteButton.isEnabled)
        deleteButton.sendActions(for: .touchUpInside)
        let deadline = ContinuousClock.now + .seconds(5)
        while editor.presentedViewController == nil, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let alert = try #require(editor.presentedViewController as? UIAlertController)
        #expect(alert.title == L10n.titleDeleteGroup)
        #expect(alert.message?.contains("Hikers") == true)
        #expect(alert.message?.contains("remove everybody") == true)
        let confirmAction = try #require(alert.actions.first { $0.title == L10n.titleDelete })
        let field = try #require(alert.textFields?.first)
        #expect(!confirmAction.isEnabled)
        field.text = "confirm"
        field.sendActions(for: .editingChanged)
        #expect(!confirmAction.isEnabled)
        field.text = "CONFIRM "
        field.sendActions(for: .editingChanged)
        #expect(!confirmAction.isEnabled)
        field.text = "CONFIRM"
        field.sendActions(for: .editingChanged)
        #expect(confirmAction.isEnabled)
    }

    @Test("Deferred weather sources and flush results do not present once the menu is hidden or covered")
    func deferredMenuPresentations() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let menu = MenuViewController()
        window.rootViewController = UINavigationController(rootViewController: menu)
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        func waitFor(_ condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now + .seconds(5)
            while !condition(), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
        }
        func dismissPresented() async throws {
            menu.presentedViewController?.dismiss(animated: false)
            try await waitFor { menu.presentedViewController == nil }
        }
        var weather: CheckedContinuation<URL?, Never>?
        menu.weatherSourcesURL = { await withCheckedContinuation { weather = $0 } }
        var flush: CheckedContinuation<MessageFlushReport, Error>?
        menu.flushServerMessages = { _ in try await withCheckedThrowingContinuation { flush = $0 } }
        let report = MessageFlushReport(scannedCount: 0, matchedCount: 0, deletedCount: 0, failedCount: 0)

        // A visible menu presents the result.
        menu.showWeatherSources()
        try await waitFor { weather != nil }
        weather?.resume(returning: nil)
        weather = nil
        try await waitFor { menu.presentedViewController is UIAlertController }
        #expect(menu.presentedViewController is UIAlertController)
        try await dismissPresented()

        // The menu's window was hidden while the request ran.
        menu.showWeatherSources()
        try await waitFor { weather != nil }
        window.isHidden = true
        weather?.resume(returning: nil)
        weather = nil
        try await Task.sleep(for: .milliseconds(200))
        #expect(menu.presentedViewController == nil)
        window.isHidden = false

        menu.performServerMessageFlush(olderThan: .oneWeek)
        try await waitFor { flush != nil }
        window.isHidden = true
        flush?.resume(returning: report)
        flush = nil
        try await waitFor { !menu.isFlushingMessages }
        try await Task.sleep(for: .milliseconds(100))
        #expect(menu.presentedViewController == nil)
        window.isHidden = false

        // Another sheet covered the menu while the flush ran.
        menu.performServerMessageFlush(olderThan: .oneWeek)
        try await waitFor { flush != nil }
        let sheet = UIViewController()
        menu.present(sheet, animated: false)
        try await waitFor { menu.presentedViewController === sheet }
        flush?.resume(throwing: CKError(.networkFailure))
        flush = nil
        try await waitFor { !menu.isFlushingMessages }
        try await Task.sleep(for: .milliseconds(100))
        #expect(menu.presentedViewController === sheet)
        try await dismissPresented()
    }

    @Test("Menu rows render the action their section declares after the sections are reordered")
    func menuRowsFollowDefinitions() {
        let menu = MenuViewController()
        menu.menuSections = MenuViewController.sections.reversed().map {
            SectionItem(header: $0.header, footer: $0.footer, menuItems: $0.menuItems.reversed())
        }
        menu.loadViewIfNeeded()
        for (section, definition) in menu.menuSections.enumerated() {
            for (row, item) in definition.menuItems.enumerated() {
                let path = IndexPath(row: row, section: section)
                #expect(menu.menuIndexPath(for: item.action) == path)
                let cell = menu.tableView(menu.tableView, cellForRowAt: path)
                switch item.action {
                case .profile:
                    #expect(cell is AvatarNameTableViewCell)
                case .autoSave, .visualizer:
                    #expect(cell is ToggleTableViewCell && cell.textLabel?.text == item.titleText)
                case .music:
                    #expect((cell.contentConfiguration as? UIListContentConfiguration)?.text == item.titleText)
                case .clearPendingMedia:
                    #expect(["Reset App Badge", item.titleText].contains(cell.textLabel?.text))
                default:
                    #expect(cell is MenuCellTableViewCell && cell.textLabel?.text == item.titleText, "\(item.action)")
                }
            }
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
        while menu.presentedViewController !== sheet, ContinuousClock.now < presentDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(menu.presentedViewController === sheet)
        #expect(!menu.canPresentGroupShare)
        sheet.dismiss(animated: false)
        let dismissDeadline = ContinuousClock.now + .seconds(5)
        while menu.presentedViewController != nil, ContinuousClock.now < dismissDeadline {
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
            for change in 1 ... 100 {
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

    @Test("Only owned groups removed from a successful snapshot reconcile paired memberships")
    func removedOwnedGroups() {
        let ownedZone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
        let otherZone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: "other")
        let deleted = CKRecord(recordType: .group, recordID: .init(recordName: "deleted", zoneID: ownedZone))
        let retained = CKRecord(recordType: .group, recordID: .init(recordName: "retained", zoneID: ownedZone))
        let joined = CKRecord(recordType: .group, recordID: .init(recordName: "joined", zoneID: otherZone))
        let removed = CKContainer.removedOwnedGroups(previous: [deleted, retained, joined], current: [retained])
        #expect(removed.map(\.recordID) == [deleted.recordID])
        let accountA = CKRecord.ID(recordName: "account-a")
        let accountB = CKRecord.ID(recordName: "account-b")
        #expect(CKContainer.previousGroups([deleted], for: accountA, loadedAccount: accountA) == [deleted])
        #expect(CKContainer.previousGroups([deleted], for: accountB, loadedAccount: accountA).isEmpty)
    }

    @Test("Partial group deletion leaves the parent for a complete retry")
    func groupDeletionRetry() async {
        let ids = (0..<120).map { CKRecord.ID(recordName: "child-\($0)") }
        var events = [Int]()
        do {
            try await CKContainer.deleteGroupAfterChildren(fetchChildIDs: { ids }, deleteChildren: {
                events.append($0.count)
                throw NSError(domain: "test", code: 1)
            }, deleteGroup: { events.append(-1) })
            Issue.record("The child failure should stop group deletion")
        } catch { }
        #expect(events == [50])

        events.removeAll()
        do {
            try await CKContainer.deleteGroupAfterChildren(fetchChildIDs: { ids }, deleteChildren: {
                events.append($0.count)
            }, deleteGroup: { events.append(-1) })
        } catch {
            Issue.record("The complete retry should succeed: \(error)")
        }
        #expect(events == [50, 50, 20, -1])
    }

    @Test("Deleting an iCloud group deletes its CKShare first to remove all participants and ignores already-removed shares")
    func groupDeletionRevokesShareFirst() async throws {
        let shareID = CKRecord.ID(recordName: "share-1")
        let groupID = CKRecord.ID(recordName: "group-1")
        var deleted = [CKRecord.ID]()
        try await CKContainer.deleteShareAndGroup(shareID: shareID, deleteRecord: { deleted.append($0) }, groupID: groupID)
        #expect(deleted == [shareID, groupID])

        deleted.removeAll()
        try await CKContainer.deleteShareAndGroup(shareID: shareID, deleteRecord: { id in
            deleted.append(id)
            if id == shareID { throw CKError(.unknownItem) }
        }, groupID: groupID)
        #expect(deleted == [shareID, groupID])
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
        let actions = menu.menuSections.flatMap(\.menuItems).map(\.action)
        #expect(Set(actions).count == actions.count)
        for (section, definition) in menu.menuSections.enumerated() {
            for (row, item) in definition.menuItems.enumerated() {
                #expect(MenuViewController.indexPath(for: item.action) == IndexPath(row: row, section: section))
            }
        }
        #expect(MenuViewController.clearPendingMediaPath == MenuViewController.indexPath(for: .clearPendingMedia))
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

    @Test("Group invites only include the universal link and app invites keep TestFlight")
    func invitation() throws {
        let group = try #require(URL(string: PhoneGroupLink.web + "test-group"))
        let beta = "https://testflight.apple.com/join/AbCd1234"
        let invitation = GroupInvitation(group: ("Friends", group), publicLink: beta)
        #expect(invitation.message.contains("Friends"))
        #expect(invitation.message.contains(group.absoluteString))
        #expect(!invitation.message.contains(beta))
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
        let nested = CKError(.partialFailure, userInfo: [
            CKPartialErrorsByItemIDKey: ["share": CKError(.networkUnavailable)],
        ])
        #expect(GroupInvitationInbox.shouldRetry(nested))
        let mixed = CKError(.partialFailure, userInfo: [
            CKPartialErrorsByItemIDKey: ["share": CKError(.networkUnavailable), "other": CKError(.permissionFailure)],
        ])
        #expect(!GroupInvitationInbox.shouldRetry(mixed))
        let underlying = NSError(domain: "test", code: 1, userInfo: [NSUnderlyingErrorKey: CKError(.networkFailure)])
        #expect(GroupInvitationInbox.shouldRetry(underlying))
    }

    @Test("Group names share cloud limits and deletion keeps only dependent media")
    func groupNameAndDeletionPlan() {
        let longest = String(repeating: "a", count: 120)
        #expect(GroupName.usable(longest) == longest)
        #expect(GroupName.usable(longest + "x") == nil)
        #expect(GroupName.usable(String(repeating: "🌍", count: 60)) != nil)
        #expect(GroupName.usable(String(repeating: "🌍", count: 61)) == nil)
        #expect(GroupName.usable(" \n") == nil)

        let zone = CKRecordZone.ID(zoneName: "SharedZone", ownerName: CKCurrentUserDefaultName)
        let group = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "group", zoneID: zone))
        let otherGroup = CKRecord(recordType: .group, recordID: CKRecord.ID(recordName: "other", zoneID: zone))
        let envelope = CKRecord(recordType: .videoEnvelope, recordID: CKRecord.ID(recordName: "video", zoneID: zone))
        envelope.setParent(group)
        let movie = CKRecord(recordType: .message, recordID: CKRecord.ID(
            recordName: MessageRoutingHelper.legacyMoviePrefix + "legacy", zoneID: zone
        ))
        movie.setParent(group)
        let receipt = CKRecord(recordType: .videoReceipt, recordID: CKRecord.ID(recordName: "receipt", zoneID: zone))
        receipt.setParent(envelope)
        receipt[MessageKey.videoReference] = CKRecord.Reference(recordID: envelope.recordID, action: .deleteSelf)
        let unrelatedMovie = CKRecord(recordType: .message, recordID: CKRecord.ID(recordName: "unrelated", zoneID: zone))
        unrelatedMovie.setParent(otherGroup)
        let orphan = CKRecord(recordType: .videoReceipt, recordID: CKRecord.ID(recordName: "orphan", zoneID: zone))
        orphan[MessageKey.videoReference] = CKRecord.Reference(recordID: CKRecord.ID(recordName: "missing", zoneID: zone), action: .deleteSelf)

        let plan = CKContainer.groupChildDeletionPlan(
            records: [unrelatedMovie, orphan, movie, envelope, receipt], groupID: group.recordID
        )
        #expect(plan == [receipt.recordID, envelope.recordID, movie.recordID])
        #expect(!plan.contains(orphan.recordID))
        #expect(!plan.contains(unrelatedMovie.recordID))
    }
}

@Suite("Camera group grid", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct CameraGroupGridTests {
    @Test("My Groups uses the same eight slots as each camera page")
    func groupSections() {
        let groups = (0 ..< 17).map { _ in CKRecord(recordType: .group) }
        for (count, sizes) in [(0, []), (1, [1]), (8, [8]), (9, [8, 1]), (16, [8, 8]), (17, [8, 8, 1])] {
            let snapshot = GroupPages.snapshot(Array(groups.prefix(count)))
            #expect(snapshot.sectionIdentifiers.map { snapshot.numberOfItems(inSection: $0) } == sizes)
            #expect(snapshot.itemIdentifiers.compactMap(\.recordID) == groups.prefix(count).map(\.recordID))
        }
    }

    @Test("Camera pages deduplicate records without creating invalid visible items")
    func uniqueVisibleGroups() throws {
        let original = CKRecord(recordType: .group)
        let refreshed = CKRecord(recordType: .group, recordID: original.recordID)
        refreshed[GroupKey.name] = "Current name"
        let snapshot = GroupPages.snapshot([original, refreshed])
        #expect(snapshot.numberOfItems == 1)
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: 375, height: 187.5)
        #expect(grid.showGroups([original, refreshed]) == 1)
        grid.layoutIfNeeded()
        #expect(grid.numberOfItems(inSection: 0) == 1)
        #expect(grid.visibleCell(for: original.recordID) != nil)
    }

    @Test("Removing the final group applies an empty list snapshot")
    func removeFinalGroup() {
        let list = MyGroupsCollectionView()
        let group = CKRecord(recordType: .group)
        list.groupsDataSource.apply(MyGroupsDiffableDataSource.snapshot(groups: [group]), animatingDifferences: false)
        #expect(list.groupsDataSource.snapshot().numberOfItems == 1)
        list.groupsDataSource.apply(MyGroupsDiffableDataSource.snapshot(groups: []), animatingDifferences: false)
        #expect(list.groupsDataSource.snapshot().numberOfItems == 0)
        #expect(list.groupsDataSource.snapshot().sectionIdentifiers.isEmpty)
    }

    @Test("My Groups shows the empty state when the final group disappears from iCloud")
    func myGroupsRemovesFinalGroup() async throws {
        let previousGroups = Current.cloudKitGroupsSubject.value
        let previousLoading = Current.loadingInitialGroups.value
        defer {
            Current.cloudKitGroupsSubject.send(previousGroups)
            Current.loadingInitialGroups.send(previousLoading)
        }
        Current.loadingInitialGroups.send(false)
        let group = CKRecord(recordType: .group, recordID: .init(recordName: UUID().uuidString))
        group[GroupKey.name] = "Friends"
        Current.cloudKitGroupsSubject.send([group])
        let controller = MyGroupsViewController()
        controller.refreshGroups = {}
        controller.memberships = { [] }
        controller.loadViewIfNeeded()
        let list = controller.myGroupsCollectionView
        try await waitFor { list.groupsDataSource.snapshot().numberOfItems == 1 }
        #expect(list.groupsDataSource.snapshot().numberOfItems == 1)
        #expect(controller.emptyLabel.isHidden)

        Current.cloudKitGroupsSubject.send([])
        try await waitFor { list.groupsDataSource.snapshot().numberOfItems == 0 }
        #expect(list.groupsDataSource.snapshot().numberOfItems == 0)
        #expect(!controller.emptyLabel.isHidden)
    }

    @Test("Phone groups and invitations stay visible when a load ends without an iCloud snapshot")
    func phoneGroupsWithoutCloudSnapshot() async throws {
        let previousGroups = Current.cloudKitGroupsSubject.value
        let previousLoading = Current.loadingInitialGroups.value
        defer {
            Current.cloudKitGroupsSubject.send(previousGroups)
            Current.loadingInitialGroups.send(previousLoading)
        }
        Current.loadingInitialGroups.send(true)
        Current.cloudKitGroupsSubject.send(nil)
        let joined = PhoneMembership(group: UUID(), title: "Joined", peer: Data([1]), owned: false, generation: 1, state: .member)
        let invited = PhoneMembership(group: UUID(), title: "Invited", peer: Data([2]), owned: false, generation: 1, state: .invited)
        let controller = MyGroupsViewController()
        controller.refreshGroups = {}
        controller.memberships = { [joined, invited] }
        controller.loadViewIfNeeded()
        let list = controller.myGroupsCollectionView
        try await Task.sleep(for: .milliseconds(100))
        #expect(list.groupsDataSource.snapshot().numberOfItems == 0)

        // The load finished without a snapshot (offline, account unavailable).
        Current.loadingInitialGroups.send(false)
        try await waitFor { list.groupsDataSource.snapshot().numberOfItems == 2 }
        let shown = Set(list.groupsDataSource.snapshot().itemIdentifiers.compactMap(\.recordID))
        #expect(shown == [joined.displayRecord.recordID, invited.displayRecord.recordID])
        #expect(controller.emptyLabel.isHidden)

        // A later reload keeps the phone groups instead of clearing them.
        Current.loadingInitialGroups.send(true)
        try await Task.sleep(for: .milliseconds(100))
        #expect(list.groupsDataSource.snapshot().numberOfItems == 2)

        var cameraGroups: [[CKRecord]?] = []
        let camera = Current.cameraGroupsByPage(memberships: { [joined] }).sink { cameraGroups.append($0.groups) }
        defer { camera.cancel() }
        try await waitFor { !cameraGroups.isEmpty }
        #expect(cameraGroups.last.map { $0 == nil } == true)
        Current.loadingInitialGroups.send(false)
        try await waitFor { cameraGroups.last??.count == 1 }
        #expect(cameraGroups.last??.map(\.recordID) == [joined.displayRecord.recordID])
    }

    private func waitFor(_ condition: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(3)
        while !condition(), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
    }

    @Test("Phone memberships do not turn a loading cloud snapshot into replacement groups")
    func loadingSnapshotPreservesGroups() {
        let phone = CKRecord(recordType: "PhoneGroup")
        #expect(CameraGroupSnapshot.combining(native: nil, joined: [phone]) == nil)
        #expect(CameraGroupSnapshot.combining(native: nil, joined: [phone], loading: false)?.map(\.recordID) == [phone.recordID])
        #expect(CameraGroupSnapshot.combining(native: nil, joined: [], loading: false) == nil)
        let combined = CameraGroupSnapshot.combining(native: [], joined: [phone])
        #expect(combined?.map(\.recordID) == [phone.recordID])
        let cloud = CKRecord(recordType: .group)
        #expect(CameraGroupSnapshot.combining(native: [cloud], joined: [phone])?.map(\.recordID) == [cloud.recordID, phone.recordID])
    }

    @Test("Camera tiles reconfigure when a replacement record has the same diffable identity")
    func refreshIdenticalTileIdentity() throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: 375, height: 187.5)
        let original = CKRecord(recordType: "PhoneGroup", recordID: .init(recordName: "phone.fixture"))
        original[GroupKey.name] = "Friends"
        #expect(grid.showGroups([original]) == 1)
        grid.layoutIfNeeded()
        let path = IndexPath(item: 0, section: 0)
        let cell = try #require(grid.cellForItem(at: path) as? ContactCollectionViewCell)
        #expect(cell.record === original)
        let replacement = CKRecord(recordType: "PhoneGroup", recordID: original.recordID)
        replacement[GroupKey.name] = "Friends"
        #expect(GroupValue(record: original) == GroupValue(record: replacement))
        #expect(grid.showGroups([replacement]) == 1)
        grid.layoutIfNeeded()
        let refreshed = try #require(grid.cellForItem(at: path) as? ContactCollectionViewCell)
        #expect(refreshed.record === replacement)
    }

    @Test("Dragging a group keeps it on its destination page and repacks the other rows")
    func moveAcrossPages() throws {
        let groups = (0..<17).map { _ in CKRecord(recordType: .group) }
        let initial = GroupPages.snapshot(groups)
        let items = initial.itemIdentifiers
        for (source, before, expected) in [(0, 8, 8), (7, 8, 8), (1, 12, 12), (2, 16, 16),
                                           (16, 1, 1), (10, 7, 7), (7, 1, 1), (0, 6, 5)]
        {
            var final = initial
            final.deleteItems([items[source]])
            final.insertItems([items[source]], beforeItem: items[before])
            let result = try #require(GroupPages.reordered(from: initial, to: final))
            var expectedIDs = groups.map(\.recordID)
            let moved = expectedIDs.remove(at: source)
            expectedIDs.insert(moved, at: expected)
            #expect(result.map(\.recordID) == expectedIDs)
        }
        var last = initial
        last.deleteItems([items[16]])
        last.appendItems([items[16]], toSection: 0)
        let moved = try #require(GroupPages.reordered(from: initial, to: last))
        #expect(moved[7].recordID == groups[16].recordID)
    }

    @Test("Reordering rejects missing, foreign, nil, and duplicate group identifiers")
    func validateReorderedGroups() {
        let groups = (0..<3).map { _ in CKRecord(recordType: .group) }
        let initial = GroupPages.snapshot(groups)
        let items = initial.itemIdentifiers

        var missing = initial
        missing.deleteItems([items[1]])
        #expect(GroupPages.reordered(from: initial, to: missing) == nil)

        var foreign = initial
        foreign.deleteItems([items[1]])
        foreign.insertItems([GroupValue(record: CKRecord(recordType: .group))], beforeItem: items[2])
        #expect(GroupPages.reordered(from: initial, to: foreign) == nil)

        var duplicate = initial
        let refreshed = CKRecord(recordType: .group, recordID: groups[0].recordID)
        refreshed[GroupKey.name] = "Refreshed"
        duplicate.deleteItems([items[1]])
        duplicate.insertItems([GroupValue(record: refreshed)], beforeItem: items[2])
        #expect(GroupPages.reordered(from: initial, to: duplicate) == nil)

        var nilRecord = initial
        nilRecord.deleteItems([items[1]])
        nilRecord.insertItems([GroupValue(record: nil)], beforeItem: items[2])
        #expect(GroupPages.reordered(from: initial, to: nilRecord) == nil)
    }

    @Test("Reordering with pending phone invitations keeps exact destination page indices and rejects negative sections (F190)")
    func reorderWithPendingInvitationsAndRejectNegativeSections() throws {
        let groups = (0 ..< 17).map { index -> CKRecord in
            let record = CKRecord(recordType: .group, recordID: .init(recordName: "group-\(index)"))
            record[GroupKey.name] = "Group \(index)"
            return record
        }
        let pending = (0 ..< 2).map { index in
            PhoneMembership(
                group: UUID(),
                title: "Invite \(index)",
                peer: Data(repeating: UInt8(index + 1), count: 32),
                owned: false,
                generation: 1,
                state: .invited,
                viaLink: false
            )
        }

        let initial = MyGroupsDiffableDataSource.snapshot(groups: groups, pending: pending)
        #expect(initial.sectionIdentifiers.first == .invitations)
        #expect(initial.itemIdentifiers(inSection: .invitations).count == 2)

        // Drag Group 0 from Page 1 (section .page(0), row 0) to Page 2 (section .page(1), row 0).
        let page0Items = initial.itemIdentifiers(inSection: .page(0))
        let page1Items = initial.itemIdentifiers(inSection: .page(1))
        var final = initial
        final.deleteItems([page0Items[0]])
        final.insertItems([page0Items[0]], beforeItem: page1Items[0])

        let reordered = try #require(MyGroupsDiffableDataSource.reordered(from: initial, to: final))
        #expect(reordered.count == groups.count)
        // Must land at exact Page 2 row 0 (index 8), NOT shifted earlier by P=2 invitations (index 6).
        #expect(reordered[8].recordID == groups[0].recordID)
        #expect(reordered[0].recordID == groups[1].recordID)

        // Raw GroupPages.reordered must reject negative section identifiers rather than trapping.
        var badInitial = GroupPages.snapshot(groups)
        badInitial.insertSections([-1], beforeSection: 0)
        let badItem = GroupValue(record: CKRecord(recordType: .group, recordID: .init(recordName: "inv")))
        badInitial.appendItems([badItem], toSection: -1)
        var badFinal = badInitial
        let moved = badFinal.itemIdentifiers(inSection: 0)[0]
        badFinal.deleteItems([moved])
        badFinal.appendItems([moved], toSection: -1)
        #expect(GroupPages.reordered(from: badInitial, to: badFinal) == nil)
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
        let migrated = pages.ordered(refresh, account: "_stable-account", legacyAccount: "A")
        #expect(migrated.map(\.recordID) == ordered.map(\.recordID))
        #expect(defaults.array(forKey: "camera.groupOrder._stable-account") != nil)
        #expect(defaults.array(forKey: "camera.groupOrder.A") == nil)
        pages.save(refresh, account: "_stable-account", legacyAccount: "A")
        #expect(defaults.array(forKey: "camera.groupOrder.A") == nil)
        #expect(pages.ordered(refresh, account: "_stable-account").map(\.recordID) == refresh.map(\.recordID))
        let list = MyGroupsCollectionView()
        list.frame = CGRect(x: 0, y: 0, width: 375, height: 648)
        list.groupsDataSource.apply(MyGroupsDiffableDataSource.snapshot(groups: ordered), animatingDifferences: false)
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

    @Test("Identical camera group values do not reapply a diffable snapshot")
    func redundantSnapshots() throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: 375, height: 187.5)
        let group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Team"
        let original = grid.snapshotApplier
        var applications = 0
        grid.snapshotApplier = { snapshot, animated in
            applications += 1
            original(snapshot, animated)
        }
        #expect(grid.showGroups([group]) == 1)
        #expect(grid.showGroups([group]) == 1)
        #expect(applications == 1)
        let renamed = CKRecord(recordType: .group, recordID: group.recordID)
        renamed[GroupKey.name] = "Renamed"
        #expect(grid.showGroups([renamed]) == 1)
        #expect(applications == 2)

        // Phone groups are rebuilt as new record objects on every membership change. Equal values
        // must not reapply the snapshot, yet visible tiles still receive the newest objects.
        let phone = PhoneMembership(group: UUID(), title: "Phone", peer: Data(repeating: 7, count: 32),
                                    owned: false, generation: 1, state: .member)
        #expect(grid.showGroups([renamed, phone.displayRecord]) == 1)
        #expect(applications == 3)
        grid.layoutIfNeeded()
        var latest = (renamed, phone.displayRecord)
        for _ in 0 ..< 3 {
            let fresh = CKRecord(recordType: .group, recordID: group.recordID)
            fresh[GroupKey.name] = "Renamed"
            latest = (fresh, phone.displayRecord)
            #expect(grid.showGroups([latest.0, latest.1]) == 1)
        }
        #expect(applications == 3)
        let cloudTile = try #require(grid.cellForItem(at: IndexPath(item: 0, section: 0)) as? ContactCollectionViewCell)
        let phoneTile = try #require(grid.cellForItem(at: IndexPath(item: 1, section: 0)) as? ContactCollectionViewCell)
        #expect(cloudTile.record === latest.0)
        #expect(phoneTile.record === latest.1)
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

    @Test("One point of open space separates the camera tiles with flush outer edges", arguments: [375, 420])
    func groupSpacing(width: Int) throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: CGFloat(width), height: CGFloat(width) / 2)
        grid.setLoading(true)
        grid.layoutIfNeeded()
        let loading = try #require(grid.backgroundView?.layer.sublayers?.compactMap { ($0 as? CAShapeLayer)?.frame })
        try #require(loading.count == 8)
        _ = grid.showGroups((0 ..< 8).map { _ in CKRecord(recordType: .group) })
        grid.layoutIfNeeded()
        let frames = try (0 ..< 8).map { index in
            try #require(grid.layoutAttributesForItem(at: IndexPath(item: index, section: 0))).frame
        }
        // A 375-point screen gives the grid a half-pixel bottom edge at 3x.
        let edgeTolerance = 0.5 / max(1, grid.traitCollection.displayScale) + 0.001
        for tiles in [loading, frames] {
            #expect(tiles.first?.origin == .zero)
            let last = try #require(tiles.last)
            #expect(abs(last.maxX - grid.bounds.width) <= edgeTolerance)
            #expect(abs(last.maxY - grid.bounds.height) <= edgeTolerance)
            for index in 0 ..< 8 {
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
        let groups = (0 ..< 17).map { _ in CKRecord(recordType: .group) }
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
                for index in 0 ..< 8 {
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
        let groups = (0 ..< 16).map { _ in CKRecord(recordType: .group) }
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
            let edits = try #require(image.subviews.first as? UIImageView)
            #expect(edits.image === watermark)
            #expect(edits.contentMode == image.contentMode)
        }
        flight.cancel(current)
        #expect(host.subviews.count == 2)
    }

    @Test("Each camera page fits eight groups", arguments: [375, 420])
    func paging(width: Int) throws {
        let grid = ContactsCollectionView()
        grid.frame = CGRect(x: 0, y: 0, width: CGFloat(width), height: CGFloat(width) / 2)
        // Four columns and two rows share one-point gaps. UIKit rounds each tile
        // origin to the nearest pixel, which can differ between 2× and 3× screens.
        let columnStride = (grid.bounds.width + 1) / 4
        let rowStride = (grid.bounds.height + 1) / 2
        let edgeTolerance = 0.5 / max(1, grid.traitCollection.displayScale) + 0.001
        let records = (0 ..< 17).map { _ in CKRecord(recordType: .group) }
        for (count, pages) in [(8, 1), (9, 2), (16, 2), (17, 3), (1, 1)] {
            #expect(grid.showGroups(Array(records.prefix(count))) == pages)
            grid.layoutIfNeeded()
            #expect(grid.numberOfItems(inSection: 0) == count)
            #expect(abs(grid.contentSize.width - CGFloat(width * pages)) < 1)
            let index = count - 1
            let last = try #require(grid.layoutAttributesForItem(at: IndexPath(item: index, section: 0)))
            let pageOrigin = CGFloat(index / 8 * width)
            #expect(abs(last.frame.minX - pageOrigin - CGFloat(index % 4) * columnStride) <= edgeTolerance)
            #expect(abs(last.frame.minY - CGFloat(index % 8 / 4) * rowStride) <= edgeTolerance)
        }
    }
}

@Suite("Camera editing and switching", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct CameraFlipAnimationTests {
    @Test("Pending camera presentations wait for visibility and are consumed once")
    func presentationQueue() {
        var queue = CameraPresentationQueue()
        queue.request(.playback)
        let blocked = queue.consume(ready: false)
        #expect(blocked == nil)
        #expect(queue.pending == .playback)
        queue.request(.menu)
        let presented = queue.consume(ready: true)
        #expect(presented == .menu)
        let duplicate = queue.consume(ready: true)
        #expect(duplicate == nil && queue.pending == nil)
        queue.request(.playback)
        queue.request(.camera)
        let dismissed = queue.consume(ready: true)
        #expect(queue.pending == nil && dismissed == nil)
        queue.request(.search)
        queue.request(.none)
        #expect(queue.pending == nil)
    }

    @MainActor @Test("The camera menu can reopen without overlapping its previous presentation")
    func reopenCameraMenu() async throws {
        let previous = Current.presentViewContollersSubject.value
        Current.presentViewContollersSubject.send(.none)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = CameraViewController()
        window.rootViewController = UINavigationController(rootViewController: camera)
        window.isHidden = false
        defer {
            camera.dismiss(animated: false)
            window.isHidden = true
            Current.presentViewContollersSubject.send(previous)
        }
        window.layoutIfNeeded()
        // Each wait gets its own deadline. Under full-suite load one presentation plus its dismissal
        // can take most of a shared budget, which left the second step no time at all.
        func wait(until condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now + .seconds(10)
            while !condition(), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
        }
        let item = try #require(camera.navigationItem.leftBarButtonItem)
        let action = try #require(item.action)
        for _ in 0..<2 {
            UIApplication.shared.sendAction(action, to: item.target, from: item, for: nil)
            // `presentedViewController` is set as soon as the animated presentation starts. A dismissal
            // requested before it finishes is deferred by UIKit until the presentation completes, so wait
            // for the transition to end before dismissing.
            try await wait {
                camera.presentedViewController?.isBeingPresented == false && camera.transitionCoordinator == nil
            }
            let menu = try #require(camera.presentedViewController as? UINavigationController)
            #expect(menu.topViewController is MenuViewController)
            #expect(camera.transitionCoordinator == nil)
            camera.dismiss(animated: false)
            try await wait { camera.presentedViewController == nil && camera.transitionCoordinator == nil }
            #expect(camera.presentedViewController == nil)
        }
    }

    @Test("A repeated request for the controller on screen is dropped instead of replayed")
    func repeatedPresentationIsDropped() {
        var queue = CameraPresentationQueue()
        queue.request(.menu)
        #expect(queue.consume(ready: false, onScreen: .menu) == nil)
        #expect(queue.pending == nil)
        queue.request(.search)
        #expect(queue.consume(ready: false, onScreen: .menu) == nil)
        #expect(queue.pending == .search)
        #expect(queue.consume(ready: true, onScreen: nil) == .search)
        queue.request(.playback)
        #expect(queue.consume(ready: true, onScreen: .playback) == nil && queue.pending == nil)
    }

    @MainActor @Test("A request made during a programmatic dismissal is presented once it finishes, and a repeat is not replayed")
    func presentationAfterProgrammaticDismissal() async throws {
        let previous = Current.presentViewContollersSubject.value
        Current.presentViewContollersSubject.send(.none)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = CameraViewController()
        window.rootViewController = UINavigationController(rootViewController: camera)
        window.isHidden = false
        defer {
            camera.dismiss(animated: false)
            window.isHidden = true
            Current.presentViewContollersSubject.send(previous)
        }
        window.layoutIfNeeded()
        func wait(until condition: () -> Bool) async throws {
            let deadline = ContinuousClock.now + .seconds(5)
            while !condition(), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
        }
        func topOfSheet() -> UIViewController? {
            (camera.presentedViewController as? UINavigationController)?.topViewController
        }

        let item = try #require(camera.navigationItem.leftBarButtonItem)
        let action = try #require(item.action)
        UIApplication.shared.sendAction(action, to: item.target, from: item, for: nil)
        try await wait { topOfSheet() is MenuViewController && camera.transitionCoordinator == nil }
        let menu = try #require(topOfSheet() as? MenuViewController)

        // The menu's Close button dismisses programmatically. Ask for search while it leaves.
        menu.closeMenuAction()
        #expect(camera.presentedViewController?.isBeingDismissed == true)
        Current.presentViewContollersSubject.send(.search)
        try await wait { topOfSheet() is SearchContactsViewController && camera.transitionCoordinator == nil }
        #expect(topOfSheet() is SearchContactsViewController)

        // Asking again while search is up must not reopen it after it closes.
        Current.presentViewContollersSubject.send(.none)
        Current.presentViewContollersSubject.send(.search)
        try await Task.sleep(for: .milliseconds(50))
        camera.dismiss(animated: true)
        try await wait { camera.presentedViewController == nil }
        try await Task.sleep(for: .milliseconds(300))
        #expect(camera.presentedViewController == nil)
    }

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
        for _ in 0 ..< 5 {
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
        #expect(text.keyboardType == .default)
        #expect(text.autocorrectionType == .yes)
        text.text = "Keep this caption"
        delegate.sceneDidEnterBackground(scene)
        await Task.yield()
        #expect(Current.editingSubject.value == .none)
        #expect(!text.canBecomeFirstResponder)
        #expect(!text.isFirstResponder)
        #expect(text.text == "Keep this caption")
    }

    @Test("Repeated pinches enlarge captions and emoji past 4× in the preview and capture", arguments: ["W", "🟡"])
    @MainActor
    func captionZoom(_ caption: String) throws {
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 400, height: 600))
        let overlay = CameraOverlayView()
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor),
        ])
        let text = try #require(overlay.descendant(TextOverlayView.self))
        let container = try #require(text.superview)
        text.text = caption
        host.layoutIfNeeded()

        overlay.scaleText(by: 4)
        overlay.scaleText(by: 2)
        #expect(container.transform.a == 8)
        #expect(text.transform == .identity)

        // At 8× the glyph extends outside the center half of the capture.
        let watermark = try #require(overlay.captureWatermarkImage())
        #expect(watermark.size.width == 400)
        #expect(abs(watermark.size.height - 400 * 16 / 9) < 1)
        let image = try #require(watermark.cgImage)
        let context = try #require(CGContext(data: nil, width: 64, height: 64, bitsPerComponent: 8,
                                             bytesPerRow: 64, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0))
        context.draw(image, in: CGRect(x: 0, y: 0, width: 64, height: 64))
        let pixels = try #require(context.data?.assumingMemoryBound(to: UInt8.self))
        #expect((0..<4096).contains { $0 % 64 < 16 && pixels[$0] > 128 })

        overlay.scaleText(by: .greatestFiniteMagnitude)
        #expect(container.transform.a == 8)
        overlay.scaleText(by: 0.01)
        #expect(abs(container.transform.a - 0.4) < 0.001)
    }

    @Test("A caption larger than the preview reaches the top and bottom of the saved photo and video", arguments: [40, 1])
    @MainActor
    func captionFillsSavedFrame(_ scale: CGFloat) throws {
        // The saved frame is 9:16. This preview shows only the middle 1080 x 1585 of it.
        let host = UIView(frame: CGRect(x: 0, y: 0, width: 402, height: 590))
        let overlay = CameraOverlayView()
        host.addSubview(overlay)
        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: host.topAnchor),
            overlay.leadingAnchor.constraint(equalTo: host.leadingAnchor),
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
            overlay.trailingAnchor.constraint(equalTo: host.trailingAnchor),
        ])
        try #require(overlay.descendant(TextOverlayView.self)).text = "🟡"
        host.layoutIfNeeded()
        overlay.scaleText(by: scale)
        let watermark = try #require(overlay.captureWatermarkImage())

        let size = CGSize(width: 1080, height: 1920)
        let photo = PhotoCompositor.compositeWatermark(watermark, onto: makeSolidImage(size: size, color: .black))
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 1080, 1920, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
        let blank = try #require(storage)
        CVPixelBufferLockBaseAddress(blank, [])
        memset(CVPixelBufferGetBaseAddress(blank), 0, CVPixelBufferGetBytesPerRow(blank) * 1920)
        CVPixelBufferUnlockBaseAddress(blank, [])
        let sample = try CMSampleBuffer(imageBuffer: blank, dataReady: true,
                                        formatDescription: CMVideoFormatDescription(imageBuffer: blank),
                                        sampleTiming: CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                                                         presentationTimeStamp: .zero, decodeTimeStamp: .invalid),
                                        makeDataReadyHandler: { _ in noErr })
        let caption = try #require(watermark.cgImage)
        let edits = try #require(FrameWatermark(caption, size: size))
        let output = try #require(try edits.apply(to: sample).imageBuffer)
        let frame = CIImage(cvPixelBuffer: output)
        let video = try #require(CIContext().createCGImage(frame, from: frame.extent))
        let still = try #require(photo.cgImage)

        for (label, image) in [("photo", still), ("video", video)] {
            let context = try #require(CGContext(data: nil, width: 1080, height: 1920, bitsPerComponent: 8, bytesPerRow: 1080,
                                                 space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0))
            context.draw(image, in: CGRect(origin: .zero, size: size))
            let pixels = try #require(context.data?.assumingMemoryBound(to: UInt8.self))
            let painted = (0 ..< 1920).filter { row in (0 ..< 1080).contains { pixels[row * 1080 + $0] > 100 } }
            let first = try #require(painted.first, "\(label): caption missing")
            let last = try #require(painted.last)
            if scale > 1 {
                #expect(first < 5 && last > 1914, "\(label): caption cut off at rows \(first) and \(last)")
            } else {
                // A caption inside the preview keeps its size and stays centered.
                #expect(abs(first + last - 1920) < 40, "\(label): caption moved to rows \(first)-\(last)")
                #expect((40 ... 130).contains(last - first), "\(label): caption resized to \(last - first) rows")
            }
        }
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
            ("identity", .identity),
        ]

        let chunks = ["I have been ", "slacking on ", "running weird ", "that its making ", "the text disappear"]
        for (label, transform) in transforms {
            overlay.clearEdits()
            transformContainer.transform = transform
            host.setNeedsLayout()
            host.layoutIfNeeded()

            var maxHeightSeen: CGFloat = 0
            for chunk in chunks {
                textView.insertText(chunk)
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
            for step in 0 ..< 16 {
                textView.deleteBackward()
                if step % 4 == 3 {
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

    @Test("Music progress and notification generation stop when the panel leaves its window")
    @MainActor
    func musicTimerStopsOnViewChanges() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        defer { window.isHidden = true }
        let player = PreviewPlayer()
        let panel = MusicPlaybackView(keyboardHeight: 347, player: player)
        window.addSubview(panel)
        #expect(player.notificationStartCount == 1)
        panel.removeFromSuperview()
        #expect(player.notificationEndCount == 1)
        let reads = player.playbackTimeReads
        try await Task.sleep(for: .milliseconds(650))
        #expect(player.playbackTimeReads == reads)
        window.addSubview(panel)
        panel.removeFromSuperview()
        #expect(player.notificationStartCount == 2)
        #expect(player.notificationEndCount == 2)
    }

    @Test("Finishing a photo capture recovers a missing processing callback independently")
    @MainActor
    func photoCaptureFinishesWithoutProcessing() {
        let controller = CameraViewController()
        let sensors = CaptureSensors(location: nil, address: nil, activity: nil, weatherArea: nil)
        controller.photoCaptures[41] = .init(sendID: UUID(), group: nil, watermark: nil, sensors: sensors)
        controller.photoCaptures[42] = .init(sendID: UUID(), group: nil, watermark: nil, sensors: sensors)
        controller.failPhoto(41)
        #expect(controller.photoCaptures[41] == nil)
        #expect(controller.photoCaptures[42] != nil)
        controller.failPhoto(41)
        #expect(controller.photoCaptures.count == 1)
    }

    @Test("Cancelling a photo send while it is being prepared stops before the file write and upload preparation")
    @MainActor
    func photoSendCancelledDuringPreparation() async throws {
        let harness = try SendCancellationHarness()
        let gate = AsyncGate()
        harness.steps.preparePhoto = { _, _, _, _ in
            await gate.wait()
            return PreparedPhoto(data: Data([1, 2, 3]), uniformTypeIdentifier: "public.jpeg")
        }
        harness.install()
        let sendID = harness.beginSend(photoID: 51)
        let send = Task { await harness.camera.sendCapturedPhoto(harness.photo, id: 51) }
        try await gate.waitUntilEntered()
        harness.cancelSend()
        #expect(!harness.camera.isSendPending(sendID))
        gate.open()
        await send.value
        #expect(harness.events == [])
        #expect(!FileManager.default.fileExists(atPath: harness.output.path))
    }

    @Test("Cancelling a photo send while recipients resolve skips upload preparation and removes the outbox file")
    @MainActor
    func photoSendCancelledDuringRecipientLookup() async throws {
        let harness = try SendCancellationHarness()
        let gate = AsyncGate()
        harness.steps.resolveRecipients = { [harness] _ in
            harness.record(FileManager.default.fileExists(atPath: harness.output.path) ? "resolve:written" : "resolve")
            await gate.wait()
            return .failure(CancellationError())
        }
        harness.install()
        harness.beginSend(photoID: 52)
        let send = Task { await harness.camera.sendCapturedPhoto(harness.photo, id: 52) }
        try await gate.waitUntilEntered()
        harness.cancelSend()
        gate.open()
        await send.value
        #expect(harness.events == ["output", "resolve:written"])
        #expect(!FileManager.default.fileExists(atPath: harness.output.path))
    }

    @Test("Auto-save is deferred until after CancelSendWindow elapses and upload succeeds")
    @MainActor
    func autoSaveSkippedWhenCancelledDuringCountdown() async throws {
        let previousAccount = UserDefaults.standard.string(forKey: Constant.currentUserRecordName)
        let testAccount = "_autosave_test_\(UUID().uuidString)"
        let testScope = try #require(AccountScope(recordName: testAccount))
        UserDefaults.standard.set(testAccount, forKey: Constant.currentUserRecordName)
        AccountPreferences.setAutoSave(true, account: testScope)
        defer {
            AccountPreferences.setAutoSave(false, account: testScope)
            if let previousAccount {
                UserDefaults.standard.set(previousAccount, forKey: Constant.currentUserRecordName)
            } else {
                UserDefaults.standard.removeObject(forKey: Constant.currentUserRecordName)
            }
        }

        let harness = try SendCancellationHarness()
        var autoSavedCount = 0
        harness.steps.preparePhoto = { _, _, _, _ in
            PreparedPhoto(data: Data([1, 2, 3, 4]), uniformTypeIdentifier: "public.jpeg")
        }
        harness.steps.resolveRecipients = { group in
            .success(MessageRecipients(group: group, groupName: "Test", scope: .private, expectedCount: 1, publicKeys: []))
        }
        harness.steps.prepareMessages = { _, _ in
            .ready(OutgoingMessageBatch(records: [], databaseScope: .private, groupName: "Test"))
        }
        harness.steps.sendMessages = { _ in .sent(count: 1, groupName: "Test") }
        harness.steps.saveAutoSavedMedia = { _ in autoSavedCount += 1 }
        harness.install()

        let sendID = harness.beginSend(photoID: 59)
        await harness.camera.sendCapturedPhoto(harness.photo, id: 59)
        // Batch is ready during the 3-second countdown, so auto-save must NOT have executed yet.
        #expect(harness.camera.isSendPending(sendID))
        #expect(autoSavedCount == 0)

        // Cancel during the 3-second countdown: auto-save must never fire.
        harness.cancelSend()
        #expect(!harness.camera.isSendPending(sendID))
        #expect(autoSavedCount == 0)
    }

    @Test("Cancelling a video send during watermark export skips upload preparation and deletes both movies")
    @MainActor
    func videoSendCancelledDuringExport() async throws {
        let harness = try SendCancellationHarness()
        let gate = AsyncGate()
        let recorded = URL.temporaryDirectory.appending(path: "\(UUID().uuidString).mov")
        let exported = URL.temporaryDirectory.appending(path: "\(UUID().uuidString).mov")
        defer {
            try? FileManager.default.removeItem(at: recorded)
            try? FileManager.default.removeItem(at: exported)
        }
        try Data([0]).write(to: recorded)
        harness.steps.prepareMovie = { _, _, _, _ in
            await gate.wait()
            try Data([1]).write(to: exported)
            return exported
        }
        harness.install()
        let sendID = harness.beginSend()
        let movie = RecordedMovie(url: recorded, segments: [], audioMode: .videoOnly)
        let send = Task {
            await harness.camera.finishRecording(movie, metadata: .capture(group: "Friends"), watermark: nil,
                                                 group: harness.group, sendID: sendID)
        }
        try await gate.waitUntilEntered()
        harness.cancelSend()
        gate.open()
        await send.value
        #expect(!harness.events.contains("prepareMessages"))
        #expect(!FileManager.default.fileExists(atPath: recorded.path))
        #expect(!FileManager.default.fileExists(atPath: exported.path))
    }

    @Test("A failed video preparation deletes the recorded movie")
    @MainActor
    func failedVideoPreparationDeletesRecording() async throws {
        let harness = try SendCancellationHarness()
        let recorded = URL.temporaryDirectory.appending(path: "\(UUID().uuidString).mov")
        defer { try? FileManager.default.removeItem(at: recorded) }
        try Data([0]).write(to: recorded)
        harness.steps.prepareMovie = { _, _, _, _ in throw CocoaError(.fileReadCorruptFile) }
        harness.install()
        let sendID = harness.beginSend()
        await harness.camera.finishRecording(RecordedMovie(url: recorded, segments: [], audioMode: .videoOnly),
                                             metadata: .capture(group: "Friends"), watermark: nil,
                                             group: harness.group, sendID: sendID)
        #expect(!harness.events.contains("prepareMessages"))
        #expect(!FileManager.default.fileExists(atPath: recorded.path))
        #expect(!harness.camera.isSendPending(sendID))
    }

    @Test("Launch removes capture files left by a previous process and keeps this launch's files")
    func launchSweepsCaptureLeftovers() throws {
        let directory = URL.temporaryDirectory.appending(path: "outbox-sweep-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let stale = directory.appending(path: "stale.mov")
        let current = directory.appending(path: "current.jpg")
        try Data([0]).write(to: stale)
        try Data([1]).write(to: current)
        let launch = Date()
        try FileManager.default.setAttributes([.creationDate: launch.addingTimeInterval(-60)], ofItemAtPath: stale.path)
        try FileManager.default.setAttributes([.creationDate: launch.addingTimeInterval(1)], ofItemAtPath: current.path)
        URL.removeCaptureLeftovers(createdBefore: launch, in: [directory])
        #expect(!FileManager.default.fileExists(atPath: stale.path))
        #expect(FileManager.default.fileExists(atPath: current.path))
    }

    @Test("A finished photo capture without processing fails its pending send")
    @MainActor
    func photoCaptureFinishFailsUnprocessedSend() async throws {
        let controller = CameraViewController()
        let sensors = CaptureSensors(location: nil, address: nil, activity: nil, weatherArea: nil)
        let sendID = UUID()
        controller.startCancelCountdown(for: sendID)
        controller.photoCaptures[51] = .init(sendID: sendID, group: nil, watermark: nil, sensors: sensors)
        controller.photoCaptureFinished(51)
        let deadline = ContinuousClock.now + .seconds(5)
        while controller.isSendPending(sendID), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(!controller.isSendPending(sendID))
        #expect(controller.photoCaptures.isEmpty)
        #expect(controller.statusToastLabel.text?.contains("Couldn’t capture photo.") == true)
    }

    @Test("Processing that arrives before the finish callback owns the capture")
    @MainActor
    func photoProcessingPrecedesFinishFailure() async throws {
        let controller = CameraViewController()
        let sensors = CaptureSensors(location: nil, address: nil, activity: nil, weatherArea: nil)
        let sendID = UUID()
        controller.startCancelCountdown(for: sendID)
        // Without a group, processing fails with its own message. A finish callback that
        // ran first would remove the capture and report a capture failure instead.
        controller.photoCaptures[52] = .init(sendID: sendID, group: nil, watermark: nil, sensors: sensors)
        let photo = makeSolidImage(size: CGSize(width: 64, height: 64), color: .systemRed)
        controller.photoProcessed(52, data: try #require(photo.jpegData(compressionQuality: 0.8)))
        controller.photoCaptureFinished(52)
        let deadline = ContinuousClock.now + .seconds(5)
        while controller.isSendPending(sendID), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(!controller.isSendPending(sendID))
        #expect(controller.photoCaptures.isEmpty)
        let message = controller.statusToastLabel.text ?? ""
        #expect(message.contains("No group selected."))
        #expect(!message.contains("Couldn’t capture photo."))
    }

    @Test("Both the artwork and native switch toggle music sync exactly once")
    @MainActor
    func musicSyncCard() throws {
        let original = Current.musicSyncSubject.value
        defer { Current.musicSyncSubject.send(original) }
        Current.musicSyncSubject.send(false)
        let panel = MusicPlaybackView(keyboardHeight: 347, player: PreviewPlayer())
        #expect(panel.options.menu?.children.map(\.title) == ["Add Audio File"])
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
        while !caption.isSelected || !music.isSelected, ContinuousClock.now < deadline {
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
        let button = try #require(overlay.descendant(UIButton.self, label: "Flip camera"))
        button.sendActions(for: .touchUpInside)
        #expect(Current.activeCameraSubject.value != start)
        #expect(Current.mediaActionSubject.value == .captureVideoStart)
        button.sendActions(for: .touchUpInside)
        #expect(Current.activeCameraSubject.value == start)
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
        while !switched, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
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

    @Test("Cancel Send stays centered and tappable while messages download")
    @MainActor
    func cancelSendCenter() throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = CameraViewController()
        let nav = UINavigationController(navigationBarClass: PassthroughNavigationBar.self, toolbarClass: nil)
        nav.setViewControllers([camera], animated: false)
        window.rootViewController = nav
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        let bar = nav.navigationBar
        let sendID = UUID()
        camera.updateInbox(.completedFetching([]), downloading: true)
        window.layoutIfNeeded()
        UIView.performWithoutAnimation { camera.startCancelCountdown(for: sendID) }
        let cancel = try #require(bar.descendant(CancelSendButton.self))
        // On asymmetric top-bar hardware (e.g. iPhone Duo right safe-area cutout), UINavigationBar centers
        // titleView within its layoutMarginsGuide (which equals bar.bounds.midX on symmetric iPhones).
        let centerX = bar.layoutMarginsGuide.layoutFrame.midX
        for downloading in [true, false, true] {
            camera.updateInbox(.completedFetching([]), downloading: downloading)
            window.layoutIfNeeded()
            let frame = cancel.convert(cancel.bounds, to: bar)
            #expect(abs(frame.midX - centerX) <= 0.5)
            #expect(frame.height >= 44)
            #expect(bar.hitTest(CGPoint(x: centerX, y: frame.midY), with: nil) === cancel)
            #expect((camera.navigationItem.rightBarButtonItem != nil) == downloading)
            #expect(camera.navigationItem.leftBarButtonItem?.accessibilityLabel == "Menu")
            #expect(camera.navigationItem.leftBarButtonItems?.count == 1)
        }
        let item = try #require(camera.navigationItem.rightBarButtonItem)
        let slot = try #require(item.customView)
        let spinner = try #require(slot.descendant(UIActivityIndicatorView.self))
        let badge = try #require(slot.descendant(UnreadTapsButton.self))
        let loading = spinner.convert(spinner.bounds, to: bar)
        #expect(loading.midX > centerX && spinner.isAnimating && badge.isHidden)
        camera.updateInbox(.completedFetching([URL(filePath: "/first.mov")]), downloading: true)
        window.layoutIfNeeded()
        let ready = badge.convert(badge.bounds, to: bar)
        #expect(camera.navigationItem.rightBarButtonItem === item)
        #expect(!badge.isHidden && spinner.isHidden && !spinner.isAnimating)
        #expect(abs(loading.midX - ready.midX) <= 0.5 && abs(loading.midY - ready.midY) <= 0.5)
        #expect(abs(cancel.convert(cancel.bounds, to: bar).midX - centerX) <= 0.5)
        cancel.sendActions(for: .touchUpInside)
        #expect(!camera.isSendPending(sendID))
    }

    @Test("The unread button stays tappable and keeps its glass during rapid arrivals and refreshes")
    @MainActor
    func unreadBar() throws {
        let camera = CameraViewController()
        let navigation = camera.navigationItem
        camera.updateInbox(.fetching)
        let item = try #require(navigation.rightBarButtonItem)
        let slot = try #require(item.customView as? UIStackView)
        let spinner = try #require(slot.descendant(UIActivityIndicatorView.self))
        let button = try #require(slot.descendant(UnreadTapsButton.self))
        #expect(spinner.isAnimating && button.isHidden)
        #expect(navigation.leftBarButtonItem == nil)
        let urls = (0..<100).map { URL(filePath: "/test-\($0).mov") }
        camera.updateInbox(.completedFetching([urls[0]]))
        #expect(navigation.rightBarButtonItem === item)
        #expect(spinner.isHidden && !button.isHidden)
        #expect(item.hidesSharedBackground)
        for count in [2, 8, 9, 10, 11, 99, 100, 2] {
            camera.updateInbox(.fetching, downloading: true)
            #expect(navigation.rightBarButtonItem === item)
            #expect(!button.isHidden && spinner.isHidden && !spinner.isAnimating)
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
        camera.updateInbox(.completedFetching([]), downloading: true)
        #expect(spinner.isAnimating && spinner.accessibilityLabel == "Downloading messages")
        #expect(navigation.rightBarButtonItem === item && button.isHidden)
        camera.updateInbox(.completedFetching([urls[99]]), downloading: true)
        #expect(spinner.isHidden && !button.isHidden)
        #expect(navigation.rightBarButtonItem === item)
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

    @Test("Sensors aligns with Draw, Music, Text and Flip, and editor symbols stay white",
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
            overlay.bottomAnchor.constraint(equalTo: host.bottomAnchor),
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
        let tools = try ["Draw", "Music Sync", "Text", "Flip camera"].map { name in
            try #require(overlay.descendant(UIButton.self, label: name))
        }
        let flipIcon = try #require(UIImage(systemName: "arrow.trianglehead.2.clockwise.rotate.90.camera"))
        #expect(tools.last?.currentImage == flipIcon)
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
            #expect(frame.minX >= previousRight + (width == 320 ? 14 : 16))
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

        Current.cloudKitGroupsSubject.send((0 ..< 17).map { _ in CKRecord(recordType: .group) })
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
            overlay.centerYAnchor.constraint(equalTo: host.centerYAnchor),
        ])
        host.layoutIfNeeded()
        let buttons = try ["Sensors", "Draw", "Music Sync", "Text", "Flip camera"].map { label in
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
        #expect(overlay.descendant(UIButton.self, label: "Flip camera") != nil)
        let gestures = overlay.gestureRecognizers?.compactMap { $0 as? UITapGestureRecognizer }
        #expect(gestures?.contains { $0.numberOfTapsRequired == 2 && $0.isEnabled } == true)
        let preview = try #require(overlay.descendant(UIView.self, label: "Camera preview"))
        #expect(preview.accessibilityCustomActions?.contains { $0.name == "Cycle camera zoom" } == true)
        #expect(overlay.captureWatermarkImage() == nil)
    }
}

@Suite("Paired media and membership reliability", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
@MainActor
struct PairedReliabilityTests {
    private func isolatedDefaults() throws -> (UserDefaults, String) {
        let suite = "Flashpaper.issue84.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        return (defaults, suite)
    }

    private func credentials() -> (PeerCredentialStore, URL) {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        return (PeerCredentialStore(directory: url), url)
    }

    private func member(
        _ key: Curve25519.KeyAgreement.PrivateKey,
        peer: Data,
        group: UUID = UUID(),
        owned: Bool = true,
        generation: Int64 = 1,
        state: PhoneMembership.State = .member
    ) -> PhoneMembership {
        PhoneMembership(group: group, title: "Synthetic", peer: peer, owned: owned,
                        generation: generation, state: state)
    }

    private func pair(_ defaults: UserDefaults, local: Curve25519.KeyAgreement.PrivateKey, peer: Data) {
        let entry = "pairedPhones." + local.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString()
        defaults.set(true, forKey: entry)
    }

    @Test("FCM can arrive before APNs and registration resumes after identity readiness")
    func registrationReadiness() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var requests = [[String: String]]()
        var current: Curve25519.KeyAgreement.PrivateKey?
        let push = PeerPush(defaults: defaults, transport: { requests.append($0) }, identity: { current })
        push.registered("synthetic-fcm")
        #expect(push.token == "synthetic-fcm")
        #expect(push.registration == nil)
        push.hasAPNSToken = true
        push.refresh()
        #expect(requests.isEmpty)
        current = local
        push.refresh()
        await push.registration?.value
        #expect(requests.contains { $0["action"] == "register" })
    }

    @Test("An uncertain link response leaves a retryable join under the same identity")
    func uncertainJoin() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = credentials()
        defer { try? FileManager.default.removeItem(at: store.1) }
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let local = Curve25519.KeyAgreement.PrivateKey()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: UUID(), generation: now, title: "Synthetic", sentAt: now / 1000
        ))
        var requests = [[String: String]]()
        let fail = Mutex(true)
        let push = PeerPush(
            defaults: defaults,
            credentials: store.0,
            transport: {
                requests.append($0)
                if fail.withLock({ $0 }) && $0["action"] == "group" { throw PushError.rejected(503) }
            },
            identity: { local },
            token: "synthetic-fcm"
        )
        await #expect(throws: PushError.self) {
            try await push.joinLink(link.url.absoluteString)
        }
        let waiting = try #require(push.rows(local).first)
        #expect(waiting.state == .joining && waiting.viaLink == true)
        #expect(requests.count == 3)
        fail.withLock { $0 = false }
        try await push.joinGroup(waiting)
        #expect(push.rows(local) == [waiting])
        #expect(requests.count == 4)
    }

    @Test("Departure retries reuse the signal and release the final nearby pair only after success")
    func departureRetry() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let remote = Curve25519.KeyAgreement.PrivateKey()
        let peer = remote.publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        let row = member(local, peer: peer)
        var requests = [[String: String]]()
        let fail = Mutex(true)
        let push = PeerPush(defaults: defaults, transport: {
            requests.append($0)
            if fail.withLock({ $0 }) { throw PushError.rejected(503) }
        }, identity: { local })
        _ = push.put(row, key: local)
        await #expect(throws: PushError.self) { try await push.endMembership(row) }
        #expect(push.pendingDepartures(local).count == 1)
        #expect(push.peers(local) == [peer])
        fail.withLock { $0 = false }
        await push.retryDepartures()
        #expect(push.pendingDepartures(local).isEmpty)
        #expect(push.peers(local).isEmpty)
        let departures = requests.filter { $0["action"] == "group" }
        #expect(departures.count == 2)
        let receiver = try PeerChannel(local: remote, peer: local.publicKey.rawRepresentation)
        let signals = try departures.map {
            try GroupSignal.decode(receiver.decrypt($0["box"] ?? ""), now: Int64(Date().timeIntervalSince1970))
        }
        #expect(signals.map(\.id).count == 2)
        #expect(signals.first?.id == signals.last?.id)
        #expect(signals.first?.action == .remove)
    }

    @Test("Other active memberships retain the nearby pair and saved lists contain only available phones")
    func nearbyPairAndContacts() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let current = Curve25519.KeyAgreement.PrivateKey()
        let legacy = Curve25519.KeyAgreement.PrivateKey()
        let first = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let second = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: current, peer: first)
        pair(defaults, local: legacy, peer: second)
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { current }, legacyIdentity: { legacy })
        let firstGroup = member(current, peer: first)
        let secondGroup = member(current, peer: first)
        _ = push.put(firstGroup, key: current)
        _ = push.put(secondGroup, key: current)
        try await push.endMembership(firstGroup)
        #expect(push.peers(current) == [first])
        #expect(push.pendingDepartures(current).isEmpty)
        push.saveList("Team", selection: [first, second])
        #expect(Set(push.contacts().lists["Team"] ?? []) == Set([first, second]))
        push.unpair(second)
        #expect(push.contacts().phones == [first])
        #expect(push.contacts().lists["Team"] == [first])
    }

    @Test("Every membership and migrated row resolves against its own local identity generation")
    func identityGenerationAndMigration() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let current = Curve25519.KeyAgreement.PrivateKey()
        let legacy = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: current, peer: peer)
        pair(defaults, local: legacy, peer: peer)
        let currentRow = member(current, peer: peer)
        let legacyRow = member(legacy, peer: peer)
        let push = PeerPush(defaults: defaults, identity: { current }, legacyIdentity: { legacy })
        _ = push.put(currentRow, key: current)
        _ = push.put(legacyRow, key: legacy)
        #expect(push.localKey(for: currentRow)?.publicKey.rawRepresentation == current.publicKey.rawRepresentation)
        #expect(push.localKey(for: legacyRow)?.publicKey.rawRepresentation == legacy.publicKey.rawRepresentation)
        #expect(push.supportsMediaSession(peer: peer, local: legacy.publicKey.rawRepresentation))

        let oldPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let newPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let group = UUID()
        let stale = member(current, peer: oldPeer, group: group, generation: 10, state: .member)
        let existing = member(current, peer: newPeer, group: group, generation: 20, state: .invited)
        push.replaceRows([stale, existing], key: current)
        push.migrateRemotePeer(from: oldPeer, to: newPeer, under: current)
        #expect(push.rows(current) == [existing])
    }

    @Test("A phone tile's id is the identifier its sensor choices are keyed by (#85 C0123)")
    func phoneTileIDIsTheSensorPreferenceIdentifier() {
        let row = PhoneMembership(group: UUID(), title: "Crew", peer: Data(repeating: 7, count: 32), owned: false,
                                  generation: 1, state: .member)
        let tile = row.displayRecord.recordID
        #expect(tile.recordName == row.cameraID)
        // GroupSensorControls keys each target by the tile's record id; the rename hook keys by cameraID.
        #expect(GroupCapturePreferences.key(account: "A", group: tile)
            == GroupCapturePreferences.phoneTileKey(account: "A", cameraID: row.cameraID))
        #expect(GroupCapturePreferences.phoneTileKey(account: "A", cameraID: row.cameraID).hasPrefix("camera.phoneGroup."))
    }

    @Test("A remote key rotation moves sensor choices and tile order to the new phone tile id (#85 C0123)")
    func remoteRotationMovesSavedTileState() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let oldPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let newPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: local, peer: oldPeer)
        let pages = GroupPages(defaults: defaults)
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local })
        push.onCameraTilesRenamed { PeerPush.renameTiles($0, account: "A", defaults: defaults, pages: pages) }
        let crew = member(local, peer: oldPeer, owned: false)
        let club = member(local, peer: oldPeer, owned: false)
        push.replaceRows([crew, club], key: local)
        let newCrew = "phone.\(newPeer.pushBase64).\(crew.group.uuidString)"
        let newClub = "phone.\(newPeer.pushBase64).\(club.group.uuidString)"
        let key = { (tile: String) in GroupCapturePreferences.phoneTileKey(account: "A", cameraID: tile) }
        let motion = GroupCapturePreferences.Setting.motion.rawValue
        let weather = GroupCapturePreferences.Setting.weather.rawValue
        defaults.set(motion, forKey: key(crew.cameraID))
        defaults.set(GroupCapturePreferences.Setting.location.rawValue, forKey: key(club.cameraID))
        defaults.set(weather, forKey: key(newClub))
        // Another account's choices for the same tile are not this account's to move.
        let otherAccount = GroupCapturePreferences.phoneTileKey(account: "B", cameraID: crew.cameraID)
        defaults.set(motion, forKey: otherAccount)
        let native = ["__defaultOwner__", "_defaultZone", "Team", "private"]
        defaults.set([native, ["__defaultOwner__", "_defaultZone", crew.cameraID],
                      ["__defaultOwner__", "_defaultZone", club.cameraID],
                      ["__defaultOwner__", "_defaultZone", newClub]],
                     forKey: "camera.groupOrder.A")

        push.migrateRemotePeer(from: oldPeer, to: newPeer, under: local)

        #expect(Set(push.rows(local).map(\.cameraID)) == [newCrew, newClub])
        #expect(defaults.integer(forKey: key(newCrew)) == motion)
        #expect(defaults.integer(forKey: key(newClub)) == weather, "an existing new-id choice wins")
        #expect(defaults.object(forKey: key(crew.cameraID)) == nil)
        #expect(defaults.object(forKey: key(club.cameraID)) == nil)
        #expect(defaults.integer(forKey: otherAccount) == motion)
        let expectedOrder = [native, ["__defaultOwner__", "_defaultZone", newCrew],
                             ["__defaultOwner__", "_defaultZone", newClub]]
        #expect(defaults.array(forKey: "camera.groupOrder.A") as? [[String]] == expectedOrder)

        // Idempotent: replaying the rename changes nothing.
        PeerPush.renameTiles([crew.cameraID: newCrew, club.cameraID: newClub], account: "A",
                             defaults: defaults, pages: pages)
        #expect(defaults.integer(forKey: key(newCrew)) == motion)
        #expect(defaults.integer(forKey: key(newClub)) == weather)
        #expect(defaults.array(forKey: "camera.groupOrder.A") as? [[String]] == expectedOrder)
    }

    @Test("Join and Retry revalidate the current membership before sending")
    func joinRevalidatesMembership() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, transport: { requests.append($0) }, identity: { local })
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let row = member(local, peer: peer, owned: false, generation: now, state: .invited)
        _ = push.put(row, key: local)
        push.replaceRows([], key: local)
        await #expect(throws: PushError.self) { try await push.joinGroup(row) }
        #expect(requests.isEmpty)
    }

    @Test("joinGroup retries transient 404 responses until the owner route finishes registering")
    func joinGroupRetriesTransient404UntilOwnerRouteRegisters() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var attempts = 0
        let push = PeerPush(defaults: defaults, transport: { _ in
            attempts += 1
            if attempts < 3 { throw PushError.rejected(404) }
        }, identity: { local })
        push.joinRetryDelays = [.milliseconds(1), .milliseconds(1), .milliseconds(1)]
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let row = member(local, peer: peer, owned: false, generation: now, state: .invited)
        _ = push.put(row, key: local)

        try await push.joinGroup(row)
        #expect(attempts == 3)
        #expect(push.rows(local).first?.state == .joining)
    }

    @Test("Recipient Tap to Pair screen shows live connecting status while waiting for confirmation")
    func pairingOfferShowsConnectingStatusWhileWaitingForConfirmation() {
        let vc = ProximityPairingViewController()
        vc.loadViewIfNeeded()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let invited = PhoneMembership(group: UUID(), title: "Googl", peer: peer, owned: false, generation: 1, state: .invited)
        let joining = PhoneMembership(group: invited.group, title: "Googl", peer: peer, owned: false, generation: 1, state: .joining)
        let joined = PhoneMembership(group: invited.group, title: "Googl", peer: peer, owned: false, generation: 1, state: .member)

        vc.renderOffer(invited, connecting: true)
        #expect(vc.spinnerView.isAnimating)
        #expect(!vc.distancePillLabel.isHidden)
        #expect(vc.distancePillLabel.text?.contains("Connecting") == true)
        #expect(vc.actionButton.isHidden)

        vc.renderOffer(joining, connecting: false)
        #expect(vc.spinnerView.isAnimating)
        #expect(!vc.distancePillLabel.isHidden)
        #expect(vc.statusSubtitleLabel.text?.contains("Connecting") == true)
        #expect(!vc.actionButton.isHidden)

        vc.renderOffer(joined, connecting: false)
        #expect(!vc.spinnerView.isAnimating)
        #expect(vc.distancePillLabel.isHidden)
        #expect(vc.actionButton.configuration?.title == "Done")
    }

    @Test("A sync event is complete only after processing and forwarding finishes")
    func syncCompletionAfterProcessing() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let remote = Curve25519.KeyAgreement.PrivateKey()
        let peer = remote.publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, transport: { requests.append($0) }, identity: { local })
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let invite = member(local, peer: peer, generation: now, state: .invited)
        let signal = invite.signal(.join)
        let sender = try PeerChannel(local: remote, peer: local.publicKey.rawRepresentation)
        let box = try sender.sealBytes(signal.encode())
        let data: [AnyHashable: Any] = ["route": sender.destination, "box": box]
        #expect(await push.receive(data) == .noData)
        _ = push.put(invite, key: local)
        #expect(await push.receive(data) == .newData)
        #expect(push.rows(local).first?.state == .member)
        #expect(requests.contains { $0["action"] == "group" })
        #expect(await push.receive(data) == .noData)
    }

    @Test("Replay evidence outlives the old FIFO limit and expires only after the supported lifetime")
    func replayLifetime() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let push = PeerPush(defaults: defaults)
        let now: Int64 = 1_800_000_000
        for index in 0..<4_100 {
            push.markMediaSeen("media-\(index)", route: "synthetic-route", now: now)
        }
        #expect(push.hasSeenMedia("media-0", route: "synthetic-route", now: now + 100))
        #expect(push.hasSeenMedia("media-4099", route: "synthetic-route", now: now + 100))
        // Retention covers the one-day freshness window plus the allowed future clock skew (#85 C0134).
        #expect(push.hasSeenMedia("media-0", route: "synthetic-route", now: now + 86_401))
        #expect(push.hasSeenMedia("media-0", route: "synthetic-route", now: now + PeerPush.replayRetentionSeconds))
        #expect(!push.hasSeenMedia("media-0", route: "synthetic-route", now: now + PeerPush.replayRetentionSeconds + 1))
    }

    @Test("New explicit profiles clear fields while legacy partial metadata preserves them")
    func profileClearsFieldsAndNormalizesNames() throws {
        let jpeg = try #require(makeSolidImage(size: CGSize(width: 32, height: 32), color: .orange)
            .jpegData(compressionQuality: 0.8))
        let old = PhoneProfile(name: "Old", jpeg: jpeg, sent: 10)
        let cleared = try #require(PhoneProfile(name: nil, jpeg: nil, sent: 11).merging(old))
        #expect(cleared.name == nil && cleared.jpeg == nil)
        #expect(PhoneProfile(name: nil, jpeg: nil, sent: 0).merging(old) == nil)
        #expect(PhoneProfile(name: "New", jpeg: nil, sent: 0).merging(old) == nil)
        let legacyOld = PhoneProfile(name: nil, jpeg: jpeg, sent: 0)
        let partial = try #require(PhoneProfile(name: "New", jpeg: nil, sent: 0).merging(legacyOld))
        #expect(partial.name == "New" && partial.jpeg != nil)
        for name in ["-", "flashpaper", "FLASHPAPER USER", "Flashpaper Member", "iPad", "iPhone", "Android"] {
            #expect(PhoneProfile(name: name).name == nil)
        }
        #expect(PhoneProfile(name: "  Zoë  ").name == "Zoë")
        #expect(FlashPreview(sender: "A\u{202e}B", type: 1).sender == "AB")
    }

    @Test("Delayed notifications include only files that remain unread")
    func delayedNotificationRecheck() {
        let keep = DeliveredTapNotification(tapID: "keep.jpg", title: "Photo", groupID: nil, groupName: nil)
        let consumed = DeliveredTapNotification(tapID: "consumed.jpg", title: "Photo", groupID: nil, groupName: nil)
        let unread = [URL(fileURLWithPath: "/tmp/inbox/keep.jpg")]
        #expect(MessageRoutingHelper.unreadTaps([keep, consumed], unreadURLs: unread) == [keep])
        #expect(MessageRoutingHelper.unreadTaps([keep], unreadURLs: []).isEmpty)
    }

    @Test("Final pairing completion waits for receipt delivery and cancellation rolls back provisional state")
    func pairingReceiptAndCancellation() throws {
        var receipt: (@MainActor () -> Void)?
        var completed = false
        PhonePairingSession.finishAfterReceipt { receipt = $0 } completion: { completed = true }
        #expect(!completed)
        receipt?()
        #expect(completed)

        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let entry = "pairedPhones.synthetic"
        defaults.set(true, forKey: entry)
        let session = PhonePairingSession(defaults: defaults) { _ in }
        session.pendingEntry = entry
        session.stop()
        #expect(defaults.object(forKey: entry) == nil)
        #expect(session.pendingEntry == nil)
    }

    // OptionSet.intersection drops these bits, so mask the raw protection class explicitly.
    private func protectionClass(_ options: Data.WritingOptions) -> Data.WritingOptions {
        Data.WritingOptions(rawValue: options.rawValue & Data.WritingOptions.fileProtectionMask.rawValue)
    }

    @Test("Peer credential store writes with background-readable data protection")
    func credentialProtection() throws {
        let scratch = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: scratch) }
        #expect(PeerDataProtection.writingOption == .completeFileProtectionUntilFirstUserAuthentication)
        #expect(PeerDataProtection.fileProtection == .completeUntilFirstUserAuthentication)
        let credentialEvents = Mutex([PeerDataProtection.Event]())
        let directory = scratch.appendingPathComponent("credentials")
        let store = PeerCredentialStore(directory: directory, audit: { event in credentialEvents.withLock { $0.append(event) } })
        try store.write(["synthetic"], for: "slot")
        let recorded = credentialEvents.withLock { $0 }
        #expect(recorded.contains(.protect(directory, .completeUntilFirstUserAuthentication)))
        #expect(recorded.contains {
            if case let .write(_, options) = $0 {
                protectionClass(options) == .completeFileProtectionUntilFirstUserAuthentication
            } else { false }
        })
    }

    @Test("A joined row that exists only under the legacy identity keeps its roster when the peer is also paired under the current one")
    func legacyRowRoster() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let current = Curve25519.KeyAgreement.PrivateKey()
        let legacy = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: current, peer: peer)
        pair(defaults, local: legacy, peer: peer)
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { current }, legacyIdentity: { legacy })
        let row = member(legacy, peer: peer, owned: false)
        _ = push.put(row, key: legacy)
        defer { push.profiles.remove(row, local: legacy.publicKey.rawRepresentation) }
        #expect(push.localKey(for: peer)?.publicKey.rawRepresentation == current.publicKey.rawRepresentation)
        #expect(push.localKey(for: row)?.publicKey.rawRepresentation == legacy.publicKey.rawRepresentation)
        let roster = Data([1, 0, 1, 1, 0x41, 0, 0])
        #expect(PhoneRoster(payload: roster, sent: 10) != nil)
        push.storeRoster(roster, sent: 10, for: row, local: current.publicKey.rawRepresentation)
        #expect(push.roster(for: row) == nil)
        push.storeRoster(roster, sent: 10, for: row, local: legacy.publicKey.rawRepresentation)
        #expect(push.roster(for: row)?.people.first?.name == "A")
    }

    @Test("Finishing key bootstrap or signing in registers routes once the identity is ready")
    func refreshAfterBootstrapAndSignIn() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var requests = [[String: String]]()
        var current: Curve25519.KeyAgreement.PrivateKey?
        let push = PeerPush(defaults: defaults, transport: { requests.append($0) }, identity: { current }, token: "synthetic-fcm")
        await push.refreshAfterKeyBootstrap { current = local }
        await push.registration?.value
        #expect(requests.contains { $0["action"] == "register" })

        let (signedIn, signedInSuite) = try isolatedDefaults()
        defer { signedIn.removePersistentDomain(forName: signedInSuite) }
        pair(signedIn, local: local, peer: peer)
        var signInRequests = [[String: String]]()
        let signInPush = PeerPush(defaults: signedIn, transport: { signInRequests.append($0) },
                                  identity: { local }, token: "synthetic-fcm")
        let users = PassthroughSubject<CKRecord?, Never>()
        let subscription = signInPush.refreshOnSignIn(users)
        defer { subscription.cancel() }
        users.send(nil)
        try await Task.sleep(for: .milliseconds(50))
        #expect(signInPush.registration == nil)
        users.send(CKRecord(recordType: "Users"))
        for _ in 0 ..< 100 where signInRequests.isEmpty {
            try await Task.sleep(for: .milliseconds(10))
        }
        await signInPush.registration?.value
        #expect(signInRequests.contains { $0["action"] == "register" })
    }

    private func deliverOffer(to session: PhonePairingSession, own: Data, peer: Data) throws -> ConnectionManager {
        let manager = ConnectionManager(serviceID: "com.joeblau.flashpaper.test", strategy: .pointToPoint)
        session.attach(endpoint: "endpoint", ownKey: own)
        session.connectionManager(manager, didReceive: "1234", from: "endpoint", verificationHandler: { _ in })
        session.confirm()
        session.connectionManager(manager, didChangeTo: .connected, for: "endpoint")
        session.connectionManager(manager, didReceive: PhonePairingWire.identity(peer), withID: 1, from: "endpoint")
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let offer = GroupSignal(action: .invite, group: UUID(), generation: now, title: "Synthetic", sentAt: now / 1000)
        session.connectionManager(manager, didReceive: PhonePairingWire.receipt(own) + (try offer.encode()), withID: 2, from: "endpoint")
        return manager
    }

    @Test("The discoverer stays paired when the advertiser disconnects before the receipt send completes")
    func pairingSurvivesEarlyDisconnect() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let own = local.publicKey.rawRepresentation
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local })
        var sent = [(Data, @Sendable (Error?) -> Void)]()
        var states = [PhonePairingSession.State]()
        let session = PhonePairingSession(defaults: defaults, push: push, link: .init(
            send: { data, _, done in sent.append((data, done)) }, disconnect: { _ in }
        )) { states.append($0) }
        let entry = "pairedPhones." + own.base64EncodedString() + "." + peer.base64EncodedString()
        let manager = try deliverOffer(to: session, own: own, peer: peer)
        #expect(sent.count == 2)
        #expect(sent.last?.0 == PhonePairingWire.receipt(peer))
        #expect(session.pendingEntry == entry)
        #expect(!states.contains(.paired(known: false)))
        session.connectionManager(manager, didChangeTo: .disconnected, for: "endpoint")
        #expect(!states.contains { if case .failed = $0 { true } else { false } })
        #expect(defaults.bool(forKey: entry))
        sent[1].1(nil)
        for _ in 0 ..< 100 where states.last != .paired(known: false) {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(states.last == .paired(known: false))
        #expect(defaults.bool(forKey: entry))
        #expect(session.pendingEntry == nil)
        #expect(push.rows(local).count == 1)
    }

    @Test("Cancelling while the receipt is in flight removes the provisional pairing and its invitation")
    func pairingCancellationRollsBackOffer() throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let own = local.publicKey.rawRepresentation
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local })
        var sent = 0
        let session = PhonePairingSession(defaults: defaults, push: push, link: .init(
            send: { _, _, _ in sent += 1 }, disconnect: { _ in }
        )) { _ in }
        let entry = "pairedPhones." + own.base64EncodedString() + "." + peer.base64EncodedString()
        _ = try deliverOffer(to: session, own: own, peer: peer)
        #expect(sent == 2)
        #expect(session.pendingEntry == entry && defaults.bool(forKey: entry))
        #expect(push.rows(local).count == 1)
        session.stop()
        #expect(defaults.object(forKey: entry) == nil)
        #expect(session.pendingEntry == nil)
        #expect(push.rows(local).isEmpty)
    }

    @Test("An uncertain link response keeps the join when an older row for the same group exists")
    func uncertainJoinOverOlderRow() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = credentials()
        defer { try? FileManager.default.removeItem(at: store.1) }
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let local = Curve25519.KeyAgreement.PrivateKey()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let group = UUID()
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: group, generation: now, title: "Synthetic", sentAt: now / 1000
        ))
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: store.0, transport: {
            requests.append($0)
            if $0["action"] == "group" { throw PushError.rejected(503) }
        }, identity: { local }, token: "synthetic-fcm")
        for state in [PhoneMembership.State.closed, .invited] {
            let older = PhoneMembership(group: group, title: "Synthetic", peer: owner.publicKey.rawRepresentation,
                                        owned: false, generation: now - 60_000, state: state, viaLink: true)
            push.replaceRows([older], key: local)
            requests.removeAll()
            await #expect(throws: PushError.self) {
                try await push.joinLink(link.url.absoluteString)
            }
            let waiting = try #require(push.rows(local).first { $0.group == group })
            #expect(waiting.state == .joining && waiting.generation == now && waiting.viaLink == true)
            #expect(requests.filter { $0["action"] == "group" }.count == 2)
        }
    }

    @Test("Authenticated remote cards are removed after processed, replayed and no-op group signals")
    func remoteCardsReconcile() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Curve25519.KeyAgreement.PrivateKey()
        let remote = Curve25519.KeyAgreement.PrivateKey()
        let peer = remote.publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var removed = [String]()
        let state = Mutex(UIApplication.State.active)
        let push = PeerPush(defaults: defaults, transport: { _ in }, identity: { local },
                            applicationState: { state.withLock { $0 } }, removeDelivered: { removed += $0 })
        let invite = member(local, peer: peer, generation: Int64(Date().timeIntervalSince1970 * 1000), state: .invited)
        _ = push.put(invite, key: local)
        let sender = try PeerChannel(local: remote, peer: local.publicKey.rawRepresentation)
        func payload(_ action: GroupSignal.Action) throws -> [AnyHashable: Any] {
            ["route": sender.destination, "box": try sender.sealBytes(invite.signal(action).encode())]
        }
        let join = try payload(.join)
        #expect(await push.receive(join, systemAlert: true, deliveredIdentifier: "join") == .newData)
        #expect(await push.receive(join, systemAlert: true, deliveredIdentifier: "replay") == .noData)
        #expect(await push.receive(try payload(.leave), systemAlert: true, deliveredIdentifier: "leave") == .newData)
        #expect(push.rows(local).first?.state == .closed)
        // A later leave for the closed group changes nothing, but its card is still stale.
        #expect(await push.receive(try payload(.leave), systemAlert: true, deliveredIdentifier: "closed") == .noData)
        #expect(removed == ["join", "replay", "leave", "closed"])
        state.withLock { $0 = .background }
        #expect(await push.receive(try payload(.leave), systemAlert: true, deliveredIdentifier: "background") == .noData)
        #expect(removed.count == 4)
    }

    @Test("Sender names follow the vector shared with the Android unit tests")
    func senderNamesMatchSharedVector() throws {
        struct Vector: Decodable {
            struct Case: Decodable {
                let input: String?
                let expected: String
            }
            let cases: [Case]
        }
        let repository = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent()
        let data = try Data(contentsOf: repository.appendingPathComponent("fixtures/sender-names.json"))
        let vector = try JSONDecoder().decode(Vector.self, from: data)
        #expect(vector.cases.count > 20)
        for item in vector.cases {
            let sender = FlashPreview(sender: item.input, type: 1).sender
            #expect(Array(sender.unicodeScalars) == Array(item.expected.unicodeScalars), "\(String(describing: item.input))")
        }
    }

    @Test("Photos rejects a damaged movie and accepts a synthetic playable container")
    func photoVideoValidation() async throws {
        let invalid = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        let valid = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer {
            try? FileManager.default.removeItem(at: invalid)
            try? FileManager.default.removeItem(at: valid)
        }
        try Data("not a movie".utf8).write(to: invalid)
        await #expect(throws: PhotoLibraryAssetError.self) {
            try await PhotoLibraryAsset.video(invalid).save()
        }
        try await writeSyntheticPortraitMovie(to: valid, metadata: [])
        try await PhotoLibraryAsset.validateVideo(at: valid)
    }
}

@Suite("Paired route lifecycle", .serialized, .timeLimit(.minutes(2)))
@MainActor
struct PairedRouteLifecycleTests {
    private typealias Key = Curve25519.KeyAgreement.PrivateKey

    private func isolatedDefaults() throws -> (UserDefaults, String) {
        let suite = "Flashpaper.issue80.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        return (defaults, suite)
    }

    private func pair(_ defaults: UserDefaults, local: Key, peer: Data) {
        defaults.set(true, forKey: "pairedPhones." + local.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
    }

    private func stamps(_ defaults: UserDefaults) -> [String] {
        defaults.dictionaryRepresentation().keys.filter { $0.hasPrefix("peer.registration.") }
    }

    @Test("A rotation acknowledgement is persisted, survives an account change and completes from refresh in order")
    func persistedRotationHandoff() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Key()
        let oldPeer = Key()
        let newPeer = Key()
        let localPub = local.publicKey.rawRepresentation
        pair(defaults, local: local, peer: oldPeer.publicKey.rawRepresentation)
        let id = UUID()
        let sender = try PeerChannel(local: oldPeer, peer: localPub)
        let box = try sender.sealBytes(PeerKeyRotate.create(oldKey: oldPeer, newKey: newPeer, peer: localPub, id: id))

        // Offline when FPK1 arrives: the acknowledgement must be persisted rather than fire-and-forget.
        let offline = PeerPush(defaults: defaults, transport: { _ in throw PushError.rejected(503) }, identity: { local })
        #expect(await offline.receive(["route": sender.destination, "box": box]) == .newData)
        let slot = "peer.rotate.ack." + localPub.pushBase64 + "." + oldPeer.publicKey.rawRepresentation.pushBase64
        #expect(defaults.array(forKey: slot) != nil)
        offline.resetForAccountChange()
        await offline.accountRetirement?.value
        #expect(defaults.array(forKey: slot) != nil)

        var requests = [[String: String]]()
        let online = PeerPush(defaults: defaults, transport: { requests.append($0) }, identity: { local }, token: "synthetic-fcm")
        online.refresh()
        await online.registration?.value
        let next = try PeerChannel(local: local, peer: newPeer.publicKey.rawRepresentation)
        let old = try PeerChannel(local: local, peer: oldPeer.publicKey.rawRepresentation)
        let register = try #require(requests.firstIndex { $0["action"] == "register" && $0["route"] == next.incoming })
        let ack = try #require(requests.firstIndex { $0["action"] == "silent" && $0["route"] == next.destination })
        #expect(register < ack)
        #expect(!requests.contains { $0["action"] == "notify" })
        // Old route stays open while awaiting inbound traffic on nextChannel so dropped silent FPK2s recover (F020).
        #expect(!requests.contains { $0["action"] == "revoke" && $0["route"] == old.incoming })
        #expect(defaults.stringArray(forKey: slot)?.last == "awaiting_inbound")
        let receiver = try PeerChannel(local: newPeer, peer: localPub)
        let bytes = try receiver.decrypt(try #require(requests[ack]["box"]))
        let now = Int64(Date().timeIntervalSince1970)
        #expect(try PeerKeyRotate.decodeAck(bytes, expectedOldPublicKey: oldPeer.publicKey.rawRepresentation, now: now) == id)

        // If the rotating peer missed the silent FPK2 and repeats FPK1 on old.incoming, re-emit FPK2 on next.destination.
        let repeatBox = try sender.sealBytes(PeerKeyRotate.create(oldKey: oldPeer, newKey: newPeer, peer: localPub, id: UUID()))
        #expect(await online.receive(["route": sender.destination, "box": repeatBox]) == .newData)
        await online.registration?.value
        #expect(requests.filter { $0["action"] == "silent" && $0["route"] == next.destination }.count == 2)

        // Once inbound authenticated traffic arrives on next.incoming, old.incoming is revoked and the slot clears.
        let tapBox = try receiver.seal(PeerNotice())
        #expect(await online.receive(["route": receiver.destination, "box": tapBox]) == .newData)
        let revoke = try #require(requests.firstIndex { $0["action"] == "revoke" && $0["route"] == old.incoming })
        #expect(register < ack && ack < revoke)
        #expect(defaults.object(forKey: slot) == nil)
    }

    @Test("An account change revokes the previous account's peer and link routes, then the same account re-registers")
    func accountChangeRetiresRoutes() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let local = Key()
        let peer = Key().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory),
                            transport: { requests.append($0) }, identity: { local }, token: "synthetic-fcm")
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let link = try PhoneGroupLink(owner: local.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: UUID(), generation: now, title: "Synthetic", sentAt: now / 1000
        ))
        try push.saveLink(link, credential: "link-credential", now: now)
        let channel = try PeerChannel(local: local, peer: peer)
        func registered(_ route: String) -> Bool {
            requests.contains { $0["action"] == "register" && $0["route"] == route }
        }
        push.refresh()
        await push.registration?.value
        #expect(registered(channel.incoming) && registered(link.route))
        #expect(stamps(defaults).count == 2)

        requests.removeAll()
        push.resetForAccountChange()
        #expect(stamps(defaults).isEmpty)
        await push.accountRetirement?.value
        #expect(requests.contains {
            $0["action"] == "revoke" && $0["route"] == channel.incoming && $0["owner"] == channel.owner
        })
        #expect(requests.contains {
            $0["action"] == "revoke" && $0["route"] == link.route && $0["owner"] == "link-credential"
        })
        #expect(push.peers(local) == [peer])
        #expect(push.storedCredential(for: "peer.invite." + local.publicKey.rawRepresentation.pushBase64 + "." + link.route) != nil)

        requests.removeAll()
        push.refresh()
        await push.registration?.value
        #expect(registered(channel.incoming) && registered(link.route))
    }

    @Test("An overlapping refresh keeps the live route and registers only the latest token",
          arguments: [false, true], [false, true])
    func overlappingRegistration(invite: Bool, rotateToken: Bool) async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let local = Key()
        var requests = [[String: String]]()
        weak var service: PeerPush?
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory), transport: { body in
            requests.append(body)
            guard requests.count == 1 else { return }
            // Trigger a refresh while the first registration is still awaiting its response.
            if rotateToken {
                service?.registered("intermediate")
                service?.registered("replacement")
            } else {
                service?.refresh()
            }
        }, identity: { local }, token: "original")
        service = push
        push.hasAPNSToken = true
        if invite {
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            let link = try PhoneGroupLink(owner: local.publicKey.rawRepresentation, offer: GroupSignal(
                action: .invite, group: UUID(), generation: now, title: "Example", sentAt: now / 1000
            ))
            try push.saveLink(link, credential: "link-credential", now: now)
        } else {
            pair(defaults, local: local, peer: Key().publicKey.rawRepresentation)
        }

        push.refresh()
        await push.registration?.value
        #expect(requests.allSatisfy { $0["action"] == "register" })
        #expect(Set(requests.compactMap { $0["route"] }).count == 1)
        #expect(requests.compactMap { $0["token"] } == (rotateToken ? ["original", "replacement"] : ["original"]))
        #expect(stamps(defaults).count == 1)

        // A subsequent refresh must find a valid stamp for the surviving registration.
        let completed = requests
        push.refresh()
        await push.registration?.value
        #expect(requests == completed)
    }

    @Test("A failed registration leaves no stamp and is retried by the next refresh")
    func failedRegistrationRetries() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Key()
        pair(defaults, local: local, peer: Key().publicKey.rawRepresentation)
        var registers = 0
        var fail = true
        let push = PeerPush(defaults: defaults, transport: { body in
            guard body["action"] == "register" else { return }
            registers += 1
            if fail { throw PushError.rejected(503) }
        }, identity: { local }, token: "synthetic-fcm")
        push.refresh()
        await push.registration?.value
        #expect(registers == 1 && stamps(defaults).isEmpty)
        fail = false
        push.refresh()
        await push.registration?.value
        #expect(registers == 2 && stamps(defaults).count == 1)
        push.refresh()
        await push.registration?.value
        #expect(registers == 2)
    }

    @Test("Upgrading repairs a route with a fresh pre-fix stamp exactly once")
    func repairPreviouslyRevokedRegistration() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Key()
        let peer = Key().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        let route = try PeerChannel(local: local, peer: peer).incoming
        let token = "original"
        let oldStamp = "peer.registration." + Data(SHA256.hash(data: Data((token + route).utf8))).pushBase64
        defaults.set(Date().timeIntervalSince1970, forKey: oldStamp)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, transport: { requests.append($0) }, identity: { local }, token: token)
        push.refresh()
        await push.registration?.value
        push.refresh()
        await push.registration?.value
        #expect(requests.map { $0["action"] } == ["register"])
        #expect(requests.first?["route"] == route)
        #expect(requests.first?["token"] == token)
    }

    @Test("A token that returns during registration replaces the intervening server token")
    func returningTokenRegistersAgain() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Key()
        pair(defaults, local: local, peer: Key().publicKey.rawRepresentation)
        var tokens = [String]()
        weak var service: PeerPush?
        let push = PeerPush(defaults: defaults, transport: { body in
            let token = try #require(body["token"])
            tokens.append(token)
            if token == "temporary" { service?.registered("original") }
        }, identity: { local }, token: "original")
        service = push
        push.hasAPNSToken = true
        push.refresh()
        await push.registration?.value
        push.registered("temporary")
        await push.registration?.value
        #expect(tokens == ["original", "temporary", "original"])
        #expect(stamps(defaults).count == 1)
    }

    @Test("HTTP 429 pauses a registration burst and resumes it without repeating successes")
    func rateLimitedRegistrationResumes() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Key()
        let peers = (0..<4).map { _ in Key().publicKey.rawRepresentation }
        for peer in peers { pair(defaults, local: local, peer: peer) }
        var outcomes = [(route: String, status: Int)]()
        weak var service: PeerPush?
        let push = PeerPush(defaults: defaults, transport: { body in
            guard body["action"] == "register", let route = body["route"] else { return }
            let status = outcomes.count == 1 ? 429 : 204
            outcomes.append((route, status))
            if status != 204 {
                service?.refresh() // A queued refresh must respect the same pause.
                throw PushError.rejected(status)
            }
        }, identity: { local }, token: "synthetic-fcm")
        service = push
        push.rateLimitPause = .milliseconds(100)
        push.refresh()
        await push.registration?.value
        #expect(outcomes.map(\.status) == [204, 429])

        for _ in 0..<250 where outcomes.filter({ $0.status == 204 }).count < peers.count {
            try await Task.sleep(for: .milliseconds(20))
        }
        await push.registration?.value
        let succeeded = outcomes.filter { $0.status == 204 }.map(\.route)
        let expected = try peers.map { try PeerChannel(local: local, peer: $0).incoming }
        #expect(succeeded.count == peers.count)
        #expect(Set(succeeded) == Set(expected))
        #expect(stamps(defaults).count == peers.count)
    }

    @Test("An identity change during registration revokes the new route with its owner and leaves no stamp")
    func identityChangeDuringRegistrationRevokes() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let local = Key()
        let peer = Key().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        let channel = try PeerChannel(local: local, peer: peer)
        var identity: Key? = local
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory), transport: { body in
            requests.append(body)
            if body["action"] == "register" { identity = Key() }
        }, identity: { identity }, token: "synthetic-fcm")
        push.refresh()
        await push.registration?.value
        #expect(requests.map { $0["action"] } == ["register", "revoke"])
        #expect(requests.last?["route"] == channel.incoming && requests.last?["owner"] == channel.owner)
        #expect(stamps(defaults).isEmpty)
    }

    @Test("Group tap fan-out is paced under the budget and a paced send is retried instead of dropped")
    func groupTapFanOutIsPaced() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let local = Key()
        let peers = (0..<3).map { _ in Key().publicKey.rawRepresentation }
        for peer in peers { pair(defaults, local: local, peer: peer) }
        let group = UUID()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let rows = peers.map { PhoneMembership(group: group, title: "Crew", peer: $0, owned: true, generation: now, state: .member) }
        defaults.set(try JSONEncoder().encode(rows), forKey: "peer.groups." + local.publicKey.rawRepresentation.pushBase64)
        let limited = try PeerChannel(local: local, peer: peers[1]).destination
        var throttled = false
        var sends = [(at: ContinuousClock.Instant, body: [String: String], status: Int)]()
        let push = PeerPush(defaults: defaults, transport: { body in
            let status = body["route"] == limited && !throttled ? 429 : 204
            if status == 429 { throttled = true }
            sends.append((ContinuousClock.now, body, status))
            if status != 204 { throw PushError.rejected(status) }
        }, identity: { local })
        push.rateLimitPause = .milliseconds(300)
        push.requestBudget = 2
        push.requestWindow = .milliseconds(600)

        try await push.tapGroup(rows[0])

        let notifies = sends.filter { $0.body["action"] == "notify" }
        let expected = try Set(peers.map { try PeerChannel(local: local, peer: $0).destination })
        #expect(Set(notifies.filter { $0.status == 204 }.compactMap { $0.body["route"] }) == expected)
        #expect(notifies.filter { $0.status == 204 }.count == 3)
        let toLimited = notifies.filter { $0.body["route"] == limited }
        #expect(toLimited.map(\.status) == [429, 204])
        #expect(toLimited.first?.body["box"] == toLimited.last?.body["box"])
        let times = sends.map(\.at).sorted()
        for index in times.indices.dropFirst(2) {
            #expect(times[index] - times[index - 2] >= .milliseconds(590))
        }
    }

    @Test("A rotation probe rejected by an older backend never falls back to a visible notify")
    func silentRotationNeverNotifies() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let current = Key()
        let legacy = Key()
        let peer = Key().publicKey.rawRepresentation
        pair(defaults, local: legacy, peer: peer)
        for status in [400, 404, 503] {
            var requests = [[String: String]]()
            let push = PeerPush(defaults: defaults, transport: { body in
                requests.append(body)
                if body["action"] == "silent" { throw PushError.rejected(status) }
            }, identity: { current }, legacyIdentity: { legacy }, token: "synthetic-fcm")
            push.refresh()
            await push.registration?.value
            let probes = requests.filter { $0["action"] == "silent" }
            #expect(probes.count == 1)
            #expect(probes.first?["route"] == (try PeerChannel(local: legacy, peer: peer)).destination)
            #expect(!requests.contains { $0["action"] == "notify" }, "HTTP \(status)")
            #expect(defaults.object(forKey: "peer.rotate.sent." + peer.pushBase64) == nil)
        }
    }

    @Test("Any authenticated non-FPK2 packet on (current, legacyPeer) migrates local identity and processes payload (F017/F020)")
    func nonFpk2PacketMigratesLegacyPeerAndProcessesPayload() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let current = Key()
        let legacy = Key()
        let peerKey = Key()
        let peer = peerKey.publicKey.rawRepresentation
        pair(defaults, local: legacy, peer: peer)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory),
                            transport: { requests.append($0) }, identity: { current }, legacyIdentity: { legacy })
        let nowMS = Int64(Date().timeIntervalSince1970 * 1000)
        let row = PhoneMembership(group: UUID(), title: "Old", peer: peer, owned: false, generation: nowMS, state: .member)
        _ = push.put(row, key: legacy)

        // Peer sends a group rename on (current, peer) after silent FPK2 was dropped.
        let sender = try PeerChannel(local: peerKey, peer: current.publicKey.rawRepresentation)
        let update = GroupSignal(action: .update, group: row.group, generation: row.generation,
                                 title: "Migrated", sentAt: nowMS / 1000)
        let box = try sender.sealBytes(update.encode())

        #expect(await push.receive(["route": sender.destination, "box": box]) == .newData)
        #expect(push.peers(current) == [peer])
        #expect(push.peers(legacy).isEmpty)
        #expect(push.rows(current).first?.title == "Migrated")
        let oldChannel = try PeerChannel(local: legacy, peer: peer)
        #expect(requests.contains { $0["action"] == "revoke" && $0["route"] == oldChannel.incoming })
    }

    @Test("Simultaneous dual-side FPK1 rotations converge directly to (A2, B2) without deadlock (F021)")
    func simultaneousDualSideRotationConverges() async throws {
        let (defaultsA, suiteA) = try isolatedDefaults()
        let (defaultsB, suiteB) = try isolatedDefaults()
        defer {
            defaultsA.removePersistentDomain(forName: suiteA)
            defaultsB.removePersistentDomain(forName: suiteB)
        }
        let dirA = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let dirB = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer {
            try? FileManager.default.removeItem(at: dirA)
            try? FileManager.default.removeItem(at: dirB)
        }
        let a1 = Key(), a2 = Key()
        let b1 = Key(), b2 = Key()
        pair(defaultsA, local: a1, peer: b1.publicKey.rawRepresentation)
        pair(defaultsB, local: b1, peer: a1.publicKey.rawRepresentation)
        var reqA = [[String: String]]()
        var reqB = [[String: String]]()
        let pushA = PeerPush(defaults: defaultsA, credentials: PeerCredentialStore(directory: dirA),
                             transport: { reqA.append($0) }, identity: { a2 }, legacyIdentity: { a1 }, token: "tokA")
        let pushB = PeerPush(defaults: defaultsB, credentials: PeerCredentialStore(directory: dirB),
                             transport: { reqB.append($0) }, identity: { b2 }, legacyIdentity: { b1 }, token: "tokB")

        // Step 1: Both sides refresh and emit FPK1 on (A1, B1).
        pushA.refresh()
        pushB.refresh()
        await pushA.registration?.value
        await pushB.registration?.value
        let fpk1A = try #require(reqA.first { $0["action"] == "silent" })
        let fpk1B = try #require(reqB.first { $0["action"] == "silent" })
        reqA.removeAll()
        reqB.removeAll()

        // Step 2: Both process the counterpart's FPK1 before either sees FPK2.
        #expect(await pushA.receive(["route": fpk1B["route"]!, "box": fpk1B["box"]!]) == .newData)
        #expect(await pushB.receive(["route": fpk1A["route"]!, "box": fpk1A["box"]!]) == .newData)
        await pushA.registration?.value
        await pushB.registration?.value

        // Both recorded grace-window aliases and emitted FPK2 on (A1, B2)->(B2, A1) and (B1, A2)->(A2, B1).
        #expect(!pushA.legacyPeerAliases(for: a1).isEmpty)
        #expect(!pushB.legacyPeerAliases(for: b1).isEmpty)
        let b2FromA1Route = try PeerChannel(local: b2, peer: a1.publicKey.rawRepresentation).incoming
        let a2FromB1Route = try PeerChannel(local: a2, peer: b1.publicKey.rawRepresentation).incoming
        let fpk2FromA = try #require(reqA.last { $0["action"] == "silent" && $0["route"] == b2FromA1Route })
        let fpk2FromB = try #require(reqB.last { $0["action"] == "silent" && $0["route"] == a2FromB1Route })

        // Step 3: Deliver both FPK2 ACKs -> both resolve aliases and converge to (A2, B2).
        #expect(await pushB.receive(["route": fpk2FromA["route"]!, "box": fpk2FromA["box"]!]) == .newData)
        #expect(await pushA.receive(["route": fpk2FromB["route"]!, "box": fpk2FromB["box"]!]) == .newData)
        await pushA.registration?.value
        await pushB.registration?.value

        #expect(pushA.peers(a2) == [b2.publicKey.rawRepresentation])
        #expect(pushA.peers(a1).isEmpty)
        #expect(pushB.peers(b2) == [a2.publicKey.rawRepresentation])
        #expect(pushB.peers(b1).isEmpty)

        // Step 4: Verify live traffic on (A2, B2) succeeds cleanly.
        let ch = try PeerChannel(local: a2, peer: b2.publicKey.rawRepresentation)
        #expect(await pushB.receive(["route": ch.destination, "box": try ch.seal(PeerNotice())]) == .newData)
    }

    @Test("Unpair revokes across all active identities and paired-only operations find legacy-paired peers (F018)")
    func unpairAcrossAllIdentitiesAndLegacyPairedHelpers() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let current = Key()
        let legacy = Key()
        let peer = Key().publicKey.rawRepresentation
        pair(defaults, local: legacy, peer: peer)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory),
                            transport: { requests.append($0) }, identity: { current }, legacyIdentity: { legacy })
        let nowMS = Int64(Date().timeIntervalSince1970 * 1000)
        // Peer is paired under legacy AND link-joined under current.
        let currentLinkRow = PhoneMembership(group: UUID(), title: "Link", peer: peer, owned: false,
                                             generation: nowMS, state: .member, viaLink: true)
        _ = push.put(currentLinkRow, key: current)

        push.rename(peer, to: "LegacyFriend")
        #expect(push.customLabel(peer) == "LegacyFriend")
        try await push.send(PeerNotice(), to: peer)
        let legacyChannel = try PeerChannel(local: legacy, peer: peer)
        let currentChannel = try PeerChannel(local: current, peer: peer)
        #expect(requests.contains { $0["action"] == "notify" && $0["route"] == legacyChannel.destination })

        requests.removeAll()
        await push.unpair(peer)?.value
        #expect(push.peers(legacy).isEmpty)
        #expect(push.rows(current).isEmpty)
        #expect(push.customLabel(peer) == nil)
        #expect(requests.contains { $0["action"] == "revoke" && $0["route"] == legacyChannel.incoming })
        #expect(requests.contains { $0["action"] == "revoke" && $0["route"] == currentChannel.incoming })
    }

    @Test("Offline account retirement persists revocations and drains even while signed out (F097)")
    func offlineAccountRetirementPersistsAndDrainsWhenSignedOut() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let local = Key()
        let peer = Key().publicKey.rawRepresentation
        pair(defaults, local: local, peer: peer)
        var signedInKey: Key? = local
        let fail = Mutex(true)
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory), transport: { body in
            requests.append(body)
            if fail.withLock({ $0 }) { throw PushError.rejected(503) }
        }, identity: { signedInKey }, token: "synthetic-fcm")
        let channel = try PeerChannel(local: local, peer: peer)

        push.resetForAccountChange()
        await push.accountRetirement?.value
        let slot = PeerPush.pendingRevokePrefix + channel.incoming
        #expect(push.storedCredential(for: slot)?.first == channel.owner)

        // Signed out (`identity() == nil`), connectivity returns -> refresh() still drains pending revokes.
        signedInKey = nil
        requests.removeAll()
        fail.withLock { $0 = false }
        push.refresh()
        #expect(push.registration == nil)
        await push.accountRetirement?.value
        #expect(requests == [["action": "revoke", "route": channel.incoming, "owner": channel.owner]])
        #expect(push.storedCredential(for: slot) == nil)
    }

    @Test("Pending handoff re-verifies validity after register and never sends FPK2 after unpair (F179)")
    func handoffRechecksValidityAndSkipsAckAfterUnpair() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let local = Key()
        let oldPeer = Key().publicKey.rawRepresentation
        let newPeer = Key().publicKey.rawRepresentation
        pair(defaults, local: local, peer: newPeer)
        let slot = "peer.rotate.ack." + local.publicKey.rawRepresentation.pushBase64 + "." + oldPeer.pushBase64
        defaults.set([newPeer.pushBase64, UUID().uuidString, String(Int64(Date().timeIntervalSince1970))], forKey: slot)

        var pushRef: PeerPush?
        var requests = [[String: String]]()
        let push = PeerPush(defaults: defaults, credentials: PeerCredentialStore(directory: directory), transport: { body in
            requests.append(body)
            if body["action"] == "register" {
                _ = pushRef?.unpair(newPeer)
            }
        }, identity: { local }, token: "synthetic-fcm")
        pushRef = push

        await push.completePendingHandoffs(token: "synthetic-fcm")
        let nextChannel = try PeerChannel(local: local, peer: newPeer)
        #expect(requests.contains { $0["action"] == "register" && $0["route"] == nextChannel.incoming })
        #expect(requests.contains { $0["action"] == "revoke" && $0["route"] == nextChannel.incoming })
        #expect(!requests.contains { $0["action"] == "silent" })
    }
}

@Suite("Peer migration, retirement and title compatibility (#85)", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
@MainActor
struct PeerMigrationGapTests {
    private struct Harness {
        let push: PeerPush
        let defaults: UserDefaults
        let cleanup: () -> Void
    }

    private final class Recorder {
        var requests = [[String: String]]()
        var fails: ([String: String]) -> Bool = { _ in false }
    }

    private func harness(
        identity: Curve25519.KeyAgreement.PrivateKey,
        legacy: Curve25519.KeyAgreement.PrivateKey? = nil,
        recorder: Recorder = Recorder(),
        token: String? = nil
    ) throws -> Harness {
        let suite = "Flashpaper.issue85.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let push = PeerPush(
            defaults: defaults,
            credentials: PeerCredentialStore(directory: base.appendingPathComponent("credentials")),
            transport: { body in
                recorder.requests.append(body)
                if recorder.fails(body) { throw PushError.unavailable }
            },
            identity: { identity },
            legacyIdentity: { legacy },
            token: token
        )
        return Harness(push: push, defaults: defaults) {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: base)
        }
    }

    private func pair(_ defaults: UserDefaults, local: Curve25519.KeyAgreement.PrivateKey, peer: Data) {
        defaults.set(true, forKey: "pairedPhones." + local.publicKey.rawRepresentation.base64EncodedString()
            + "." + peer.base64EncodedString())
    }

    private func scope(_ key: Curve25519.KeyAgreement.PrivateKey) -> String {
        "peerPush." + key.publicKey.rawRepresentation.pushBase64 + "."
    }

    private func row(_ peer: Data, owned: Bool = false, state: PhoneMembership.State = .member,
                     generation: Int64 = PeerDriveMedia.nowMS) -> PhoneMembership {
        PhoneMembership(group: UUID(), title: "Crew", peer: peer, owned: owned, generation: generation, state: state)
    }

    @Test("A remote FPK1 rotation moves replay history, labels and lists to the new route")
    func remotePeerRotation() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let oldPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let newPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try harness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: oldPeer)
        h.defaults.set("Kitchen", forKey: scope(local) + oldPeer.pushBase64)
        h.defaults.set(["Family": [oldPeer]], forKey: scope(local) + "lists")
        let membership = row(oldPeer)
        h.push.replaceRows([membership], key: local)
        let oldChannel = try PeerChannel(local: local, peer: oldPeer)
        let newChannel = try PeerChannel(local: local, peer: newPeer)
        h.push.markMediaSeen("seen", route: oldChannel.incoming)

        h.push.migrateRemotePeer(from: oldPeer, to: newPeer, under: local)
        await h.push.mediaMaintenance?.value

        #expect(h.push.hasSeenMedia("seen", route: newChannel.incoming))
        #expect(!h.push.hasSeenMedia("seen", route: oldChannel.incoming))
        let contacts = h.push.contacts()
        #expect(contacts.names[newPeer] == "Kitchen")
        #expect(contacts.lists["Family"] == [newPeer])
        #expect(h.push.rows(local).map(\.peer) == [newPeer])
    }

    @Test("A local FPK2 identity migration moves replay history, labels and lists to the current key")
    func localIdentityMigration() async throws {
        let current = Curve25519.KeyAgreement.PrivateKey()
        let legacy = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let other = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try harness(identity: current, legacy: legacy)
        defer { h.cleanup() }
        pair(h.defaults, local: legacy, peer: peer)
        pair(h.defaults, local: legacy, peer: other)
        h.defaults.set("Den", forKey: scope(legacy) + peer.pushBase64)
        h.defaults.set(["Family": [peer, other], "Solo": [peer]], forKey: scope(legacy) + "lists")
        let membership = row(peer, owned: true)
        h.push.replaceRows([membership], key: legacy)
        let oldChannel = try PeerChannel(local: legacy, peer: peer)
        let newChannel = try PeerChannel(local: current, peer: peer)
        h.push.markMediaSeen("seen", route: oldChannel.incoming)

        h.push.migrateLocalIdentity(for: peer, from: legacy, to: current)
        await h.push.mediaMaintenance?.value

        #expect(h.push.hasSeenMedia("seen", route: newChannel.incoming))
        #expect(!h.push.hasSeenMedia("seen", route: oldChannel.incoming))
        #expect(h.defaults.string(forKey: scope(current) + peer.pushBase64) == "Den")
        #expect(h.defaults.string(forKey: scope(legacy) + peer.pushBase64) == nil)
        let newLists = h.defaults.dictionary(forKey: scope(current) + "lists") as? [String: [Data]]
        let oldLists = h.defaults.dictionary(forKey: scope(legacy) + "lists") as? [String: [Data]]
        #expect(newLists?["Family"] == [peer] && newLists?["Solo"] == [peer])
        #expect(oldLists?["Family"] == [other] && oldLists?["Solo"] == nil)
        #expect(h.push.rows(current) == [membership])
        #expect(h.push.rows(legacy).isEmpty)
    }

    @Test("Unpairing retires replay history and retries a failed revoke")
    func unpairRetiresAndRetriesRevoke() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let recorder = Recorder()
        recorder.fails = { _ in true }
        let h = try harness(identity: local, recorder: recorder)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)
        let channel = try PeerChannel(local: local, peer: peer)
        h.push.markMediaSeen("seen", route: channel.incoming)

        await h.push.unpair(peer)?.value

        #expect(!h.push.hasSeenMedia("seen", route: channel.incoming))
        let slot = PeerPush.pendingRevokePrefix + channel.incoming
        #expect(h.push.storedCredential(for: slot)?.first == channel.owner)
        recorder.requests.removeAll()
        recorder.fails = { _ in false }
        await h.push.retryPendingRevocations()
        #expect(recorder.requests == [["action": "revoke", "route": channel.incoming, "owner": channel.owner]])
        #expect(h.push.storedCredential(for: slot) == nil)

        // A route that is wanted again is never revoked by a stale retry.
        try h.push.saveCredential([channel.owner, "1"], for: slot)
        pair(h.defaults, local: local, peer: peer)
        recorder.requests.removeAll()
        await h.push.retryPendingRevocations()
        #expect(recorder.requests.isEmpty)
        #expect(h.push.storedCredential(for: slot) == nil)
    }

    @Test("Pending FPK2 acknowledgements stop retrying after the replay window")
    func acknowledgementRetryBound() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let oldPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let newPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let recorder = Recorder()
        recorder.fails = { $0["action"] != "revoke" }
        let h = try harness(identity: local, recorder: recorder)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: newPeer)
        let slot = "peer.rotate.ack." + local.publicKey.rawRepresentation.pushBase64 + "." + oldPeer.pushBase64
        h.defaults.set([newPeer.pushBase64, UUID().uuidString], forKey: slot)
        let start: Int64 = 1_800_000_000
        await h.push.completePendingHandoffs(token: "token", now: start)
        #expect((h.defaults.stringArray(forKey: slot) ?? []).count == 3)
        #expect(recorder.requests.contains { $0["action"] == "register" })
        await h.push.completePendingHandoffs(token: "token", now: start + PeerPush.ackRetryWindowSeconds)
        #expect(h.defaults.object(forKey: slot) != nil)
        recorder.requests.removeAll()
        await h.push.completePendingHandoffs(token: "token", now: start + PeerPush.ackRetryWindowSeconds + 1)
        #expect(h.defaults.object(forKey: slot) == nil)
        #expect(!recorder.requests.contains { $0["action"] == "register" || $0["action"] == "silent" })
        let oldChannel = try PeerChannel(local: local, peer: oldPeer)
        #expect(recorder.requests.contains { $0["action"] == "revoke" && $0["route"] == oldChannel.incoming })

        let orphan = "peer.rotate.ack.orphan.peer"
        h.defaults.set(["x", "y"], forKey: orphan)
        h.push.pruneRouteMetadata(now: start)
        #expect(h.defaults.stringArray(forKey: orphan)?.last == String(start))
        h.push.pruneRouteMetadata(now: start + 2 * PeerPush.ackRetryWindowSeconds + 1)
        #expect(h.defaults.object(forKey: orphan) == nil)
    }

    @Test("A key reset leaves another identity's contacts and replay history intact")
    func scopedKeyReset() async throws {
        let mine = Curve25519.KeyAgreement.PrivateKey()
        let theirs = Curve25519.KeyAgreement.PrivateKey()
        let myPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let theirPeer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try harness(identity: mine, token: "token")
        defer { h.cleanup() }
        pair(h.defaults, local: mine, peer: myPeer)
        pair(h.defaults, local: theirs, peer: theirPeer)
        h.defaults.set("Mine", forKey: scope(mine) + myPeer.pushBase64)
        h.defaults.set("Theirs", forKey: scope(theirs) + theirPeer.pushBase64)
        let theirRow = row(theirPeer)
        h.push.replaceRows([theirRow], key: theirs)
        let myChannel = try PeerChannel(local: mine, peer: myPeer)
        let theirChannel = try PeerChannel(local: theirs, peer: theirPeer)
        h.push.markMediaSeen("a", route: myChannel.incoming)
        h.push.markMediaSeen("b", route: theirChannel.incoming)
        func received(_ channel: PeerChannel) -> String {
            "peer.received." + Data(SHA256.hash(data: Data(channel.incoming.utf8))).pushBase64
        }
        h.defaults.set(["x": Int64(1)], forKey: received(myChannel))
        h.defaults.set(["y": Int64(1)], forKey: received(theirChannel))
        h.defaults.set(1.0, forKey: "peer.rotate.sent." + myPeer.pushBase64)
        h.defaults.set(1.0, forKey: "peer.rotate.sent." + theirPeer.pushBase64)

        await h.push.revokeAllForKeyReset(using: [mine])

        #expect(h.defaults.string(forKey: scope(mine) + myPeer.pushBase64) == nil)
        #expect(!h.push.hasSeenMedia("a", route: myChannel.incoming))
        #expect(h.defaults.object(forKey: received(myChannel)) == nil)
        #expect(h.defaults.object(forKey: "peer.rotate.sent." + myPeer.pushBase64) == nil)
        #expect(h.push.peers(mine).isEmpty)

        #expect(h.defaults.string(forKey: scope(theirs) + theirPeer.pushBase64) == "Theirs")
        #expect(h.push.hasSeenMedia("b", route: theirChannel.incoming))
        #expect(h.defaults.object(forKey: received(theirChannel)) != nil)
        #expect(h.defaults.object(forKey: "peer.rotate.sent." + theirPeer.pushBase64) != nil)
        #expect(h.push.peers(theirs) == [theirPeer])
        #expect(h.push.rows(theirs) == [theirRow])
    }

    @Test("Route metadata expires on its own schedule and expired invitations are revoked")
    func routeMetadataPruning() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let recorder = Recorder()
        let h = try harness(identity: local, recorder: recorder)
        defer { h.cleanup() }
        let now = Int64(Date().timeIntervalSince1970)
        h.defaults.set(["old": now - PeerPush.replayRetentionSeconds - 1], forKey: "peer.received.stale")
        h.defaults.set(["new": now], forKey: "peer.received.fresh")
        h.defaults.set(Double(now - 32 * 86_400), forKey: "peer.registration.stale")
        h.defaults.set(Double(now - 3_600), forKey: "peer.registration.fresh")
        h.defaults.set(Double(now) - CKContainer.legacyKeyMaxGraceSeconds - 1, forKey: "peer.rotate.sent.stale")
        try h.push.saveCredential(["cred", String(now - 32 * 86_400)], for: PeerPush.pendingRevokePrefix + "stale")
        let old = (now - 2 * 86_400) * 1000
        let link = try PhoneGroupLink(owner: local.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: UUID(), generation: old, title: "Crew", sentAt: old / 1000))
        let inviteSlot = "peer.invite." + local.publicKey.rawRepresentation.pushBase64 + "." + link.route
        try h.push.saveCredential([link.url.absoluteString, "invite-cred"], for: inviteSlot)

        h.push.pruneRouteMetadata(now: now)

        #expect(h.defaults.object(forKey: "peer.received.stale") == nil)
        #expect(h.defaults.object(forKey: "peer.received.fresh") != nil)
        #expect(h.defaults.object(forKey: "peer.registration.stale") == nil)
        #expect(h.defaults.object(forKey: "peer.registration.fresh") != nil)
        #expect(h.defaults.object(forKey: "peer.rotate.sent.stale") == nil)
        #expect(h.push.storedCredential(for: PeerPush.pendingRevokePrefix + "stale") == nil)
        #expect(h.push.storedCredential(for: inviteSlot) == nil)
        for _ in 0..<100 where recorder.requests.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
        #expect(recorder.requests == [["action": "revoke", "route": link.route, "owner": "invite-cred"]])
    }

    @Test("Owner-minted links survive a wall-clock rollback past the allowed skew")
    func linkClockRollback() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let joiner = Curve25519.KeyAgreement.PrivateKey()
        let h = try harness(identity: owner)
        defer { h.cleanup() }
        let real: Int64 = 1_800_000_000_000
        let rolledBack = real - 3 * 86_400_000
        let group = UUID()
        h.defaults.set(real, forKey: "peer.invite.generation." + owner.publicKey.rawRepresentation.pushBase64 + "." + group.uuidString)
        let generation = h.push.nextInvitationGeneration(for: group, key: owner, now: rolledBack)
        #expect(generation > real)
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: group, generation: generation, title: "Crew", sentAt: generation / 1000))
        try h.push.saveLink(link, credential: "cred", now: rolledBack)

        #expect(try PhoneGroupLink(link.url.absoluteString, now: rolledBack, ownerMinted: true).route == link.route)
        h.push.pruneRouteMetadata(now: rolledBack / 1000)
        let slot = "peer.invite." + owner.publicKey.rawRepresentation.pushBase64 + "." + link.route
        #expect(h.push.storedCredential(for: slot)?.first == link.url.absoluteString)
        #expect(try link.claimant(link.request(using: joiner), key: owner, now: rolledBack)
            == joiner.publicKey.rawRepresentation)
        #expect(throws: (any Error).self) { try PhoneGroupLink(link.url.absoluteString, now: rolledBack) }
        #expect(throws: (any Error).self) {
            try PhoneGroupLink(link.url.absoluteString, now: generation + 86_400_001, ownerMinted: true)
        }
    }

    @Test("Refresh re-registers owner-minted links after the wall clock rolled back past the allowed skew")
    func linkClockRollbackRefresh() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let recorder = Recorder()
        let h = try harness(identity: owner, recorder: recorder, token: "synthetic-fcm")
        defer { h.cleanup() }
        // Minted before the clock moved back three days, so its generation is ahead of the current clock.
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let generation = now + 3 * 86_400_000
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: UUID(), generation: generation, title: "Crew", sentAt: generation / 1000))
        try h.push.saveLink(link, credential: "cred", now: now)

        h.push.refresh()
        await h.push.registration?.value
        #expect(recorder.requests.contains { $0["action"] == "register" && $0["route"] == link.route && $0["owner"] == "cred" })

        // After an account-change retirement clears the stamps, the next refresh registers it again.
        h.push.resetForAccountChange()
        await h.push.accountRetirement?.value
        #expect(recorder.requests.contains { $0["action"] == "revoke" && $0["route"] == link.route })
        recorder.requests.removeAll()
        h.push.refresh()
        await h.push.registration?.value
        #expect(recorder.requests.contains { $0["action"] == "register" && $0["route"] == link.route && $0["owner"] == "cred" })
    }

    @Test("Pre-upgrade invite titles are normalized on receive while legacy links are rejected")
    func legacyInviteTitles() throws {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        func legacyInvite(_ title: String, action: UInt8 = 1) -> Data {
            var data = Data("FPG1".utf8)
            data.append(action)
            withUnsafeBytes(of: (now / 1000).bigEndian) { data.append(contentsOf: $0) }
            data.append(Data(repeating: 1, count: 16))
            withUnsafeBytes(of: UUID().uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: now.bigEndian) { data.append(contentsOf: $0) }
            data.append(contentsOf: title.utf8)
            return data
        }
        let cases = [
            "Team\u{07} \u{202E}one": "Team one",
            String(repeating: "a", count: 109) + " ": String(repeating: "a", count: 109),
            " Crew\u{2066}": "Crew",
        ]
        for (raw, expected) in cases {
            #expect(try GroupSignal.decode(legacyInvite(raw), now: now / 1000).title == expected)
            #expect(try GroupSignal.decode(legacyInvite(raw, action: 10), now: now / 1000).title == expected)
            let owner = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
            let url = PhoneGroupLink.web + (owner + legacyInvite(raw)).pushBase64
            #expect(throws: (any Error).self) { try PhoneGroupLink(url, now: now) }
        }
    }

    @Test("Title and sender normalization fixtures are byte-identical to Android")
    func sharedNormalizationFixtures() {
        // Same table as PeerMigrationGapTest.sharedTitleAndSenderNormalizationFixturesMatchIos.
        let titles: [(String, String)] = [
            ("\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467} Crew", "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467} Crew"),
            ("\u{202E}evilTitle\u{2066}x\u{2069}", "evilTitlex"),
            ("a\u{0}b\u{7}c\u{85}d", "abcd"),
            ("Zero\u{200B}Width\u{AD}Soft\u{FEFF}End", "Zero\u{200B}Width\u{AD}Soft\u{FEFF}End"),
            (String(repeating: "a", count: 109) + " b", String(repeating: "a", count: 109)),
            (String(repeating: "a", count: 108) + "\u{1F30E}", String(repeating: "a", count: 108)),
            (" \t ", "Group"),
            ("  Team \u{9}", "Team"),
        ]
        for (input, expected) in titles {
            #expect(Array(normalizeGroupTitle(input).utf8) == Array(expected.utf8), "\(input)")
        }
        let senders: [(String, String)] = [
            ("iPhone", ""), ("FLASHPAPER user", ""), ("Android", ""), ("-", ""), ("flashpaper Member", ""),
            ("Ada\u{200D}\u{202E}", "Ada\u{200D}"),
            (String(repeating: "b", count: 130), String(repeating: "b", count: 109)),
            (String(repeating: "\u{E9}", count: 60), String(repeating: "\u{E9}", count: 54)),
        ]
        for (input, expected) in senders {
            #expect(Array(FlashPreview(sender: input, type: 1).sender.utf8) == Array(expected.utf8), "\(input)")
        }
    }

    @Test("Membership history merges by generation exactly like Android")
    func sharedMembershipMergeFixture() throws {
        // Same sequences as PeerMigrationGapTest.membershipHistoryMergeMatchesIosFixture.
        let group = try #require(UUID(uuidString: "12345678-ABCD-4000-8000-000000000001"))
        let peer = Data(repeating: 7, count: 32)
        func row(_ generation: Int64, _ state: PhoneMembership.State, _ title: String = "t") -> PhoneMembership {
            PhoneMembership(group: group, title: title, peer: peer, owned: false, generation: generation, state: state)
        }
        let cases: [([PhoneMembership], PhoneMembership)] = [
            ([row(10, .member), row(20, .invited)], row(20, .invited)),
            ([row(20, .invited), row(10, .member)], row(20, .invited)),
            ([row(10, .member), row(10, .closed)], row(10, .closed)),
            ([row(10, .closed), row(10, .member)], row(10, .closed)),
            ([row(10, .invited), row(10, .joining)], row(10, .joining)),
            ([row(10, .joining), row(10, .invited)], row(10, .joining)),
            ([row(10, .invited, "a"), row(10, .invited, "b")], row(10, .invited, "b")),
            ([row(10, .member, "a"), row(10, .member, "b")], row(10, .member, "b")),
        ]
        for (input, expected) in cases { #expect(mergeMembershipHistory(input) == [expected]) }
    }

    @Test("Renames reach members and pending invitations, and duplicate records never trap")
    func groupTitleSync() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let invitee = Curve25519.KeyAgreement.PrivateKey()
        let linked = Curve25519.KeyAgreement.PrivateKey()
        let recorder = Recorder()
        let h = try harness(identity: local, recorder: recorder)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: invitee.publicKey.rawRepresentation)
        let group = UUID()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        var member = PhoneMembership(group: group, title: "Old", peer: linked.publicKey.rawRepresentation, owned: true,
                                     generation: now, state: .member)
        member.viaLink = true
        let pending = PhoneMembership(group: group, title: "Old", peer: invitee.publicKey.rawRepresentation, owned: true,
                                      generation: now, state: .invited)
        h.push.replaceRows([member, pending], key: local)
        let zone = CKRecordZone.ID(zoneName: "Groups", ownerName: CKCurrentUserDefaultName)
        let record = CKRecord(recordType: "Group", recordID: .init(recordName: group.uuidString, zoneID: zone))
        record[GroupKey.name] = "  New\u{202E} name "
        let duplicate = CKRecord(recordType: "Group", recordID: .init(recordName: group.uuidString, zoneID: zone))
        duplicate[GroupKey.name] = "Other"

        h.push.syncGroupTitles([record, duplicate])

        #expect(h.push.rows(local).map(\.title) == ["New name", "New name"])
        for _ in 0..<200 where recorder.requests.count < 2 { try await Task.sleep(for: .milliseconds(10)) }
        let updates = try recorder.requests.filter { $0["action"] == "group" }.map { request in
            let receiver = try [linked, invitee].compactMap { key -> PeerChannel? in
                let channel = try PeerChannel(local: key, peer: local.publicKey.rawRepresentation)
                return channel.incoming == request["route"] ? channel : nil
            }.first
            return try GroupSignal.decode(try #require(receiver).decrypt(request["box"] ?? ""), now: now / 1000)
        }
        #expect(updates.count == 2)
        #expect(updates.allSatisfy { $0.action == .update && $0.title == "New name" })
        let signal = try #require(updates.first)
        let sender = Data(repeating: 3, count: 32)
        for state in [PhoneMembership.State.invited, .joining, .member] {
            let received = PhoneMembership(group: group, title: "Old", peer: sender, owned: false,
                                           generation: now, state: state)
            #expect(GroupEffect.apply(signal, from: sender, rows: [received], now: now)?.entry.title == "New name")
        }
    }

    @Test("A member stores only member-row rosters and accepts authenticated snapshots across clock rollbacks")
    func rosterCacheOrdering() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = PhoneProfileCache(directory: directory)
        let local = Data(repeating: 1, count: 32)
        let member = row(Data(repeating: 2, count: 32))
        let firstBytes = try #require(PhoneRoster.encode([.init(name: "Ada"), .init(name: "Bo")], showMembers: true))
        let secondBytes = try #require(PhoneRoster.encode([.init(name: "Ada")], showMembers: false))
        let first = try #require(PhoneRoster(payload: firstBytes, sent: 10))
        let rolledBack = try #require(PhoneRoster(payload: secondBytes, sent: 9))
        let samePayloadLater = try #require(PhoneRoster(payload: secondBytes, sent: 11))
        #expect(cache.update(first, row: member, local: local))
        #expect(!cache.update(first, row: member, local: local))
        // Authenticated roster with earlier wall-clock timestamp still applies (F175).
        #expect(cache.update(rolledBack, row: member, local: local))
        #expect(cache.roster(member, local: local) == rolledBack)
        // Identical people/showMembers content is a no-op even with a later sent timestamp.
        #expect(!cache.update(samePayloadLater, row: member, local: local))
        #expect(cache.roster(member, local: local)?.people.count == 1)
        let owned = PhoneMembership(group: member.group, title: member.title, peer: member.peer, owned: true,
                                    generation: member.generation, state: .member)
        #expect(!cache.update(first, row: owned, local: local))
        #expect(!cache.update(first, row: row(member.peer, state: .invited), local: local))
        #expect(PhoneRoster(payload: Data([9]), sent: 12) == nil)
    }

    @Test("FPG1 replay check precedes applyGroup, preserves profile cache on rename, and rejects older out-of-order updates (F079/F172)")
    func fpg1ReplayOrderingAndMonotonicTitles() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let remote = Curve25519.KeyAgreement.PrivateKey()
        let peer = remote.publicKey.rawRepresentation
        let h = try harness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)
        let now = Int64(Date().timeIntervalSince1970)
        let membership = PhoneMembership(group: UUID(), title: "Alpha", peer: peer, owned: false,
                                         generation: now * 1000, state: .member)
        _ = h.push.put(membership, key: local)
        h.push.remember(PhoneProfile(name: "OwnerName", sent: now * 1000), for: membership, local: local.publicKey.rawRepresentation)
        defer { h.push.profiles.remove(membership, local: local.publicKey.rawRepresentation) }

        let sender = try PeerChannel(local: remote, peer: local.publicKey.rawRepresentation)
        func sendUpdate(_ title: String, sentAt: Int64, id: UUID = UUID()) async throws -> UIBackgroundFetchResult {
            let sig = GroupSignal(action: .update, group: membership.group, generation: membership.generation,
                                  title: title, sentAt: sentAt, id: id)
            return await h.push.receive(["route": sender.destination, "box": try sender.sealBytes(sig.encode())])
        }

        let betaID = UUID()
        #expect(try await sendUpdate("Beta", sentAt: now, id: betaID) == .newData)
        #expect(try await sendUpdate("Gamma", sentAt: now + 5) == .newData)
        #expect(h.push.rows(local).first?.title == "Gamma")
        // Profile cache must survive group renames (F079/M078).
        #expect(h.push.profile(for: try #require(h.push.rows(local).first))?.name == "OwnerName")
        // Replaying earlier Beta update must NOT overwrite Gamma.
        #expect(try await sendUpdate("Beta", sentAt: now, id: betaID) == .noData)
        #expect(h.push.rows(local).first?.title == "Gamma")
        // Distinct out-of-order older update must NOT regress Gamma.
        #expect(try await sendUpdate("Stale", sentAt: now + 1) == .noData)
        #expect(h.push.rows(local).first?.title == "Gamma")

        // Out-of-order LEAVE before membership exists must NOT burn signalId (F172).
        let laterGroup = UUID()
        let leaveID = UUID()
        let leave = GroupSignal(action: .leave, group: laterGroup, generation: now * 1000, sentAt: now, id: leaveID)
        let leaveBox = try sender.sealBytes(leave.encode())
        #expect(await h.push.receive(["route": sender.destination, "box": leaveBox]) == .noData)
        let ownedRow = PhoneMembership(group: laterGroup, title: "Crew", peer: peer, owned: true,
                                       generation: now * 1000, state: .member)
        _ = h.push.put(ownedRow, key: local)
        #expect(await h.push.receive(["route": sender.destination, "box": leaveBox]) == .newData)
        #expect(h.push.rows(local).first { $0.group == laterGroup }?.state == .closed)
    }

    @Test("PhoneGroupLink clamps titles to 109 bytes (<=194 raw / <=259 base64url) and trims U+200B/U+FEFF identically (F082/F177)")
    func linkTitleCapAndUnicodeEdgeTrim() throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let longNormalized = normalizeGroupTitle(String(repeating: "a", count: 120))
        #expect(longNormalized.utf8.count == 109)
        let offer = GroupSignal(action: .invite, group: UUID(), generation: now, title: longNormalized, sentAt: now / 1000)
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: offer)
        #expect(link.bytes.count == 194)
        #expect(link.bytes.pushBase64.utf8.count == 259)
        #expect(try PhoneGroupLink(link.url.absoluteString, now: now).route == link.route)

        // Direct 110-byte offer is rejected by PhoneGroupLink constructor.
        let tooLong = GroupSignal(action: .invite, group: UUID(), generation: now,
                                  title: String(repeating: "a", count: 110), sentAt: now / 1000)
        #expect(throws: PushError.self) { try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: tooLong) }

        // Edge-trim parity for U+200B, U+00A0, U+3000, and U+FEFF while preserving interior joiners/ZWSP.
        #expect(normalizeGroupTitle("\u{200B}Crew\u{200B}") == "Crew")
        #expect(normalizeGroupTitle("\u{FEFF}\u{00A0}Crew\u{3000}\u{FEFF}") == "Crew")
        #expect(normalizeGroupTitle("\u{200B}") == "Group")
        #expect(normalizeGroupTitle("\u{FEFF}") == "Group")
        #expect(normalizeGroupTitle(String(repeating: "a", count: 106) + "\u{200B}" + "xx") == String(repeating: "a", count: 106))
        #expect(GroupName.usable("\u{200B}") == nil)
        #expect(GroupName.usable("\u{FEFF}") == nil)
        #expect(GroupName.usable("\u{200B}Crew\u{FEFF}") == "Crew")
    }

    @Test("joinLink rolls back on definitive 404, joinGroup retries link.route first, and expired .joining rows expire (F084/F178)")
    func linkJoin404RollbackAndViaLinkRetry() async throws {
        let owner = Curve25519.KeyAgreement.PrivateKey()
        let joiner = Curve25519.KeyAgreement.PrivateKey()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let link = try PhoneGroupLink(owner: owner.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: UUID(), generation: now, title: "Party", sentAt: now / 1000
        ))
        let recorder = Recorder()
        let h = try harness(identity: joiner, recorder: recorder, token: "synthetic-fcm")
        defer { h.cleanup() }
        // Definitive HTTP 404 on first joinLink attempt rolls back waiting without calling joinGroup.
        let push404 = PeerPush(defaults: h.defaults, credentials: h.push.credentials, transport: { body in
            recorder.requests.append(body)
            if body["action"] == "group" { throw PushError.rejected(404) }
        }, identity: { joiner }, token: "synthetic-fcm")
        await #expect(throws: PushError.self) { try await push404.joinLink(link.url.absoluteString) }
        #expect(push404.rows(joiner).isEmpty)
        #expect(recorder.requests.filter { $0["action"] == "group" }.count == 1)

        // Successful joinLink (HTTP 204) retains pending link payload so Retry tries link.route first,
        // and falls back to channel.destination if link.route later returns 404 (owner already redeemed).
        recorder.requests.removeAll()
        let linkRoute404 = Mutex(false)
        let pushRetry = PeerPush(defaults: h.defaults, credentials: h.push.credentials, transport: { body in
            recorder.requests.append(body)
            if body["action"] == "group", body["route"] == link.route, linkRoute404.withLock({ $0 }) {
                throw PushError.rejected(404)
            }
        }, identity: { joiner }, token: "synthetic-fcm")
        try await pushRetry.joinLink(link.url.absoluteString)
        let waiting = try #require(pushRetry.rows(joiner).first)
        recorder.requests.removeAll()
        try await pushRetry.joinGroup(waiting)
        #expect(recorder.requests.map { $0["route"] } == [link.route])

        recorder.requests.removeAll()
        linkRoute404.withLock { $0 = true }
        try await pushRetry.joinGroup(waiting)
        let directRoute = try PeerChannel(local: joiner, peer: owner.publicKey.rawRepresentation).destination
        #expect(recorder.requests.map { $0["route"] } == [link.route, directRoute])

        // Expired .joining rows drop out of memberships() and deliveryPeers().
        pushRetry.membershipClock = { Date(timeIntervalSince1970: TimeInterval(now + PhoneMembership.pendingWindowMS + 1000) / 1000) }
        #expect(pushRetry.memberships().isEmpty)
        #expect(!pushRetry.deliveryPeers(joiner).contains(owner.publicKey.rawRepresentation))
        await #expect(throws: PushError.self) { try await pushRetry.joinGroup(waiting) }
    }

    @Test("Aborted pairing discards newly created INVITED rows even when already paired, without deleting pre-existing INVITED rows (F091/F092)")
    func pairingRollbackForKnownPeersAndPreexistingOffers() throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let own = local.publicKey.rawRepresentation
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try harness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)

        // Joiner with known == true: newly received INVITED row MUST be discarded on stop().
        let manager = ConnectionManager(serviceID: "com.joeblau.flashpaper.test", strategy: .pointToPoint)
        let joinSession = PhonePairingSession(defaults: h.defaults, push: h.push, link: .init(
            send: { _, _, _ in }, disconnect: { _ in }
        )) { _ in }
        joinSession.attach(endpoint: "ep", ownKey: own)
        joinSession.connectionManager(manager, didReceive: "1234", from: "ep", verificationHandler: { _ in })
        joinSession.confirm()
        joinSession.connectionManager(manager, didChangeTo: .connected, for: "ep")
        joinSession.connectionManager(manager, didReceive: PhonePairingWire.identity(peer), withID: 1, from: "ep")
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let offer = GroupSignal(action: .invite, group: UUID(), generation: now, title: "NewGroup", sentAt: now / 1000)
        joinSession.connectionManager(manager, didReceive: PhonePairingWire.receipt(own) + (try offer.encode()), withID: 2, from: "ep")
        #expect(joinSession.pendingEntry == nil)
        #expect(joinSession.provisionalOffer != nil)
        #expect(h.push.rows(local).count == 1)
        joinSession.stop()
        #expect(h.push.rows(local).isEmpty)
        #expect(h.push.peers(local) == [peer])

        // Advertiser with pre-existing unexpired owned INVITED row (even after title refresh): stop() MUST keep it!
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer { Current.cloudKitGroupsSubject.send(previousGroups) }
        let groupID = UUID()
        let record = CKRecord(recordType: .group, recordID: .init(recordName: groupID.uuidString))
        record[GroupKey.name] = "Renamed"
        Current.cloudKitGroupsSubject.send([record])
        let existingInvite = PhoneMembership(group: groupID, title: "Original", peer: peer, owned: true,
                                             generation: now - 5_000, state: .invited)
        _ = h.push.put(existingInvite, key: local)
        let hostSession = PhonePairingSession(group: groupID, defaults: h.defaults, push: h.push, link: .init(
            send: { _, _, _ in }, disconnect: { _ in }
        )) { _ in }
        hostSession.attach(endpoint: "ep2", ownKey: own)
        hostSession.connectionManager(manager, didReceive: "1234", from: "ep2", verificationHandler: { _ in })
        hostSession.confirm()
        hostSession.connectionManager(manager, didChangeTo: .connected, for: "ep2")
        hostSession.connectionManager(manager, didReceive: PhonePairingWire.identity(peer), withID: 1, from: "ep2")
        #expect(hostSession.provisionalOffer == nil)
        hostSession.stop()
        #expect(h.push.rows(local).first?.group == groupID)
        #expect(h.push.rows(local).first?.state == .invited)
    }

    @Test("retryLinkRequests retries deferred claims under legacyIdentity and reconcileOwnedGroups revokes orphan links (F046/F159)")
    func legacyRetryLinkRequestsAndOrphanLinkReconciliation() async throws {
        let current = Curve25519.KeyAgreement.PrivateKey()
        let legacy = Curve25519.KeyAgreement.PrivateKey()
        let joiner = Curve25519.KeyAgreement.PrivateKey()
        let recorder = Recorder()
        let h = try harness(identity: current, legacy: legacy, recorder: recorder, token: "synthetic-fcm")
        defer { h.cleanup() }
        let previousGroups = Current.cloudKitGroupsSubject.value
        defer { Current.cloudKitGroupsSubject.send(previousGroups) }

        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let liveGroup = UUID()
        let deadGroup = UUID()
        let liveLink = try PhoneGroupLink(owner: legacy.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: liveGroup, generation: now, title: "Live", sentAt: now / 1000
        ))
        let deadLink = try PhoneGroupLink(owner: current.publicKey.rawRepresentation, offer: GroupSignal(
            action: .invite, group: deadGroup, generation: now, title: "Dead", sentAt: now / 1000
        ))
        try h.push.saveLink(liveLink, credential: "cred-live", now: now)
        try h.push.saveLink(deadLink, credential: "cred-dead", now: now)

        // Defer liveLink claim while groups == nil.
        Current.cloudKitGroupsSubject.send(nil)
        let box = try liveLink.request(using: joiner)
        #expect(await h.push.receive(["route": liveLink.route, "box": box]) == .noData)
        #expect(h.push.pendingLinkRequests(for: legacy.publicKey.rawRepresentation)[liveLink.route] == box)

        // Load groups with only liveGroup -> retryLinkRequests redeems legacy link, reconcileOwnedGroups revokes deadLink.
        let liveRecord = CKRecord(recordType: .group, recordID: .init(recordName: liveGroup.uuidString))
        liveRecord[GroupKey.name] = "Live"
        Current.cloudKitGroupsSubject.send([liveRecord])
        await h.push.retryLinkRequests()
        #expect(h.push.rows(legacy).first?.group == liveGroup)
        #expect(h.push.rows(legacy).first?.state == .member)

        h.push.reconcileOwnedGroups(present: [liveGroup])
        for _ in 0..<100 where !recorder.requests.contains(where: { $0["action"] == "revoke" && $0["route"] == deadLink.route }) {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(recorder.requests.contains { $0["action"] == "revoke" && $0["route"] == deadLink.route && $0["owner"] == "cred-dead" })
    }

    @Test("completeDeparture cleans pairing metadata in lockstep and departures enforce TTL, 256 cap, and terminal errors (F170/F171)")
    func departureLockstepCleanupAndBoundedRetries() async throws {
        let local = Curve25519.KeyAgreement.PrivateKey()
        let peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let h = try harness(identity: local)
        defer { h.cleanup() }
        pair(h.defaults, local: local, peer: peer)
        h.defaults.set("Bestie", forKey: scope(local) + peer.pushBase64)
        h.defaults.set(["VIP": [peer]], forKey: scope(local) + "lists")
        let channel = try PeerChannel(local: local, peer: peer)
        h.push.markMediaSeen("m1", route: channel.incoming)
        let membership = row(peer, owned: true)
        _ = h.push.put(membership, key: local)

        try await h.push.endMembership(membership)
        await h.push.mediaMaintenance?.value
        #expect(h.push.peers(local).isEmpty)
        #expect(h.defaults.string(forKey: scope(local) + peer.pushBase64) == nil)
        #expect(h.defaults.dictionary(forKey: scope(local) + "lists") == nil)
        #expect(!h.push.hasSeenMedia("m1", route: channel.incoming))

        // Departures terminate after 24h of persistent 404s or 30-day TTL, and respect 256 cap + 429 bailout.
        let nowSec: Int64 = 1_800_000_000
        var clockSec = nowSec
        let peer2 = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(h.defaults, local: local, peer: peer2)
        let status = Mutex(404)
        let groupRoutesAttempted = Mutex(Set<String>())
        let push = PeerPush(defaults: h.defaults, credentials: h.push.credentials, transport: { body in
            if body["action"] == "group", let route = body["route"] {
                groupRoutesAttempted.withLock { _ = $0.insert(route) }
            }
            throw PushError.rejected(status.withLock { $0 })
        }, identity: { local })
        push.rateLimitPause = .milliseconds(1)
        push.membershipClock = { Date(timeIntervalSince1970: TimeInterval(clockSec)) }
        let row2 = PhoneMembership(group: UUID(), title: "Crew", peer: peer2, owned: true, generation: nowSec * 1000, state: .member)
        _ = push.put(row2, key: local)
        await #expect(throws: PushError.self) { try await push.endMembership(row2) }
        await push.retryDepartures()
        #expect(push.pendingDepartures(local).count == 1)
        clockSec = nowSec + PeerPush.departureNotFoundMaxAgeSeconds + 1
        await push.retryDepartures()
        #expect(push.pendingDepartures(local).isEmpty)
        #expect(push.peers(local).isEmpty)

        // HTTP 429 bails out of retryDepartures immediately without hammering remaining queued departures.
        let peer3 = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let peer4 = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        pair(h.defaults, local: local, peer: peer3)
        pair(h.defaults, local: local, peer: peer4)
        let r3 = PhoneMembership(group: UUID(), title: "G3", peer: peer3, owned: true, generation: nowSec * 1000, state: .closed)
        let r4 = PhoneMembership(group: UUID(), title: "G4", peer: peer4, owned: true, generation: nowSec * 1000, state: .closed)
        push.saveDepartures([
            PendingDeparture(row: r3, signal: r3.signal(.remove), createdAt: clockSec),
            PendingDeparture(row: r4, signal: r4.signal(.remove), createdAt: clockSec),
        ], key: local)
        status.withLock { $0 = 429 }
        groupRoutesAttempted.withLock { $0.removeAll() }
        await push.retryDepartures()
        // Only r3's route is attempted; retryDepartures bails on 429 before ever touching r4.
        #expect(groupRoutesAttempted.withLock { $0.count } == 1)
        #expect(push.pendingDepartures(local).count == 2)

        // Prune expired departures in pruneRouteMetadata.
        let expiredDep = PendingDeparture(row: row2, signal: row2.signal(.remove), createdAt: nowSec - PeerPush.departureMaxAgeSeconds - 10)
        push.saveDepartures([expiredDep], key: local)
        push.pruneRouteMetadata(now: nowSec)
        #expect(push.pendingDepartures(local).isEmpty)
    }

    @Test("GroupSignal generation bounds and nextInvitationGeneration prevent Int64 overflow (F204)")
    func generationBoundsPreventOverflow() throws {
        let now: Int64 = 1_800_000_000
        let group = UUID()
        func rawFPG1(generation: Int64) -> Data {
            var data = Data("FPG1".utf8)
            data.append(GroupSignal.Action.remove.rawValue)
            withUnsafeBytes(of: now.bigEndian) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: UUID().uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
            withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
            return data
        }
        #expect(throws: PushError.self) { try GroupSignal.decode(rawFPG1(generation: Int64.max), now: now) }
        #expect(throws: PushError.self) { try GroupSignal.decode(rawFPG1(generation: Int64.max - 1), now: now) }
        #expect(throws: PushError.self) { try GroupSignal.decode(rawFPG1(generation: PhoneMembership.maxGeneration + 1), now: now) }
        #expect(try GroupSignal.decode(rawFPG1(generation: PhoneMembership.maxGeneration), now: now).generation == PhoneMembership.maxGeneration)

        // nextInvitationGeneration ignores unowned rows and never traps near Int64.max.
        let local = Curve25519.KeyAgreement.PrivateKey()
        let h = try harness(identity: local)
        defer { h.cleanup() }
        let unownedHuge = PhoneMembership(group: group, title: "Spoof", peer: Data(repeating: 9, count: 32),
                                          owned: false, generation: PhoneMembership.maxGeneration, state: .invited)
        h.push.replaceRows([unownedHuge], key: local)
        let generated = h.push.nextInvitationGeneration(for: group, key: local, now: now * 1000)
        #expect(generated == now * 1000)
        // Closed expiry never overflows even for small `now`.
        let closed = PhoneMembership(group: group, title: "", peer: Data(repeating: 1, count: 32),
                                     owned: false, generation: PhoneMembership.maxGeneration, state: .closed)
        #expect(!closed.expired(now * 1000))
        #expect(!closed.expired(100))
    }
}

/// Suspends one asynchronous send step until the test has cancelled the send.
@MainActor
private final class AsyncGate {
    private var waiter: CheckedContinuation<Void, Never>?
    private var isOpen = false
    private(set) var entered = false

    func wait() async {
        entered = true
        guard !isOpen else { return }
        await withCheckedContinuation { waiter = $0 }
    }

    func waitUntilEntered() async throws {
        let deadline = ContinuousClock.now + .seconds(5)
        while !entered, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        try #require(entered)
    }

    func open() {
        isOpen = true
        waiter?.resume()
        waiter = nil
    }
}

/// A camera whose asynchronous send steps record what ran after a cancellation.
@MainActor
private final class SendCancellationHarness {
    let camera = CameraViewController()
    let group: CKRecord
    let output = URL.temporaryDirectory.appending(path: "\(UUID().uuidString).jpg")
    let photo: Data
    var steps = CaptureSendSteps.live
    private(set) var events = [String]()

    init() throws {
        camera.loadViewIfNeeded()
        group = CKRecord(recordType: .group)
        group[GroupKey.name] = "Friends"
        photo = try #require(makeSolidImage(size: CGSize(width: 64, height: 64), color: .red).jpegData(compressionQuality: 0.8))
        steps.preparePhoto = { _, _, _, _ in PreparedPhoto(data: Data([1, 2, 3]), uniformTypeIdentifier: "public.jpeg") }
        steps.prepareMovie = { _, _, _, _ in throw CocoaError(.fileReadCorruptFile) }
        steps.outputURL = { [unowned self] _ in
            record("output")
            return output
        }
        steps.resolveRecipients = { [unowned self] _ in
            record("resolve")
            return .failure(CancellationError())
        }
        steps.prepareMessages = { [unowned self] _, _ in
            record("prepareMessages")
            return .failed("Test")
        }
    }

    func record(_ event: String) { events.append(event) }

    func install() { camera.captureSendSteps = steps }

    @discardableResult
    func beginSend(photoID: Int64? = nil) -> UUID {
        let sendID = UUID()
        camera.startCancelCountdown(for: sendID)
        if let photoID {
            camera.photoCaptures[photoID] = .init(sendID: sendID, group: group, watermark: nil, sensors: CaptureSensors())
        }
        return sendID
    }

    func cancelSend() {
        camera.perform(NSSelectorFromString("cancelSendAction"))
    }
}
