// GroupInvitation.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import Foundation
import os
import UIKit

struct GroupInvitation {
    let message: String

    static func ownedGroups(_ groups: [CKRecord], restrictedTo id: CKRecord.ID? = nil) -> [CKRecord] {
        groups.filter { $0.recordType == .group && $0.isOwnedByCurrentUser && (id == nil || $0.recordID == id) }
    }

    static func name(of group: CKRecord) -> String {
        let name = (group[GroupKey.name] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        return name.flatMap { $0.isEmpty ? nil : $0 } ?? "Group"
    }

    init(group: (name: String, url: URL)? = nil,
         publicLink: String? = Bundle.main.object(forInfoDictionaryKey: "TestFlightPublicLink") as? String) {
        if let group {
            message = "Join “\(group.name)” on Flashpaper\n\(group.url.absoluteString)"
        } else if let beta = Self.testFlightLink(publicLink) {
            message = "Try Flashpaper with me on TestFlight!\n\(beta.absoluteString)"
        } else {
            message = "Want to try Flashpaper with me when the TestFlight beta opens?"
        }
    }

    private static func testFlightLink(_ value: String?) -> URL? {
        guard let value,
              let url = URL(string: value.trimmingCharacters(in: .whitespacesAndNewlines), encodingInvalidCharacters: false),
              url.scheme == "https", url.host == "testflight.apple.com",
              url.pathComponents.count == 3, url.pathComponents[1] == "join",
              url.lastPathComponent.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber) }) else { return nil }
        return url
    }
}

/// Invitations received while signed out are claimed once by the first verified account.
/// Subsequent retries and relaunches remain in that account's private persistence slot.
actor GroupInvitationInbox {
    static let shared = GroupInvitationInbox()
    @MainActor static let errorMessage = CurrentValueSubject<String?, Never>(nil)
    private let queue: InvitationQueue<CKShare.Metadata>

    private init() {
        queue = InvitationQueue(environment: .init(
            base: .applicationSupportDirectory,
            key: { metadata in
                let id = metadata.share.recordID
                return "\(id.zoneID.ownerName)/\(id.zoneID.zoneName)/\(id.recordName)"
            },
            isAllowed: { $0.containerIdentifier == CKContainer.flashpaperContainerIdentifier },
            encode: { try NSKeyedArchiver.archivedData(withRootObject: $0, requiringSecureCoding: true) },
            decode: { data in
                guard let shares = try NSKeyedUnarchiver.unarchivedArrayOfObjects(ofClass: CKShare.Metadata.self, from: data) else {
                    throw CocoaError(.fileReadCorruptFile)
                }
                return shares
            },
            protectedDataAvailable: { UIApplication.shared.isProtectedDataAvailable },
            activeAccount: { AccountScope.current()?.recordName },
            isSignedIn: { Current.cloudKitUserSubject.value != nil },
            accept: { metadata in
                let outcome = try await CKContainer.flashpaper.acceptGroupShare(metadata)
                if case .joined = outcome { await Haptics.play(.success) }
            },
            report: { GroupInvitationInbox.errorMessage.send($0) }
        ))
    }

    nonisolated static func storageURL(base: URL = .applicationSupportDirectory, account: String?) -> URL {
        InvitationQueue<CKShare.Metadata>.storageURL(base: base, account: account)
    }

    func switchAccount(to account: String?) async {
        await queue.switchAccount(to: account)
    }

    nonisolated func receive(_ metadata: CKShare.Metadata) {
        guard metadata.containerIdentifier == CKContainer.flashpaperContainerIdentifier else { return }
        Task { await queue.process(receiving: metadata) }
    }

    nonisolated func resumeAfterSignIn() {
        Task { await queue.process() }
    }

    nonisolated static func shouldRetry(_ error: Error) -> Bool {
        if let error = error as? CKError {
            switch error.code {
            case .networkUnavailable, .networkFailure, .serviceUnavailable, .requestRateLimited,
                 .zoneBusy, .notAuthenticated, .accountTemporarilyUnavailable, .operationCancelled:
                return true
            case .partialFailure:
                guard let partials = error.userInfo[CKPartialErrorsByItemIDKey] as? [AnyHashable: Error], !partials.isEmpty else { return false }
                return partials.values.allSatisfy { shouldRetry($0) }
            default:
                break
            }
        }
        if let underlying = (error as NSError).userInfo[NSUnderlyingErrorKey] as? Error {
            return shouldRetry(underlying)
        }
        return false
    }
}

/// The durable invitation queue behind `GroupInvitationInbox`. It is generic so the storage and
/// draining rules can be exercised with synthetic invitations.
actor InvitationQueue<Invite: Sendable> {
    nonisolated struct Environment: Sendable {
        var base: URL
        var key: @Sendable (Invite) -> String
        var isAllowed: @Sendable (Invite) -> Bool
        var encode: @Sendable ([Invite]) throws -> Data
        var decode: @Sendable (Data) throws -> [Invite]
        var readFile: @Sendable (URL) throws -> Data = { try Data(contentsOf: $0) }
        var protectedDataAvailable: @MainActor @Sendable () -> Bool
        var activeAccount: @MainActor @Sendable () -> String?
        var isSignedIn: @MainActor @Sendable () -> Bool
        var accept: @Sendable (Invite) async throws -> Void
        var shouldRetry: @Sendable (Error) -> Bool = { GroupInvitationInbox.shouldRetry($0) }
        var report: @MainActor @Sendable (String?) -> Void
    }

    private let env: Environment
    private var account: String?
    private var file: URL { Self.storageURL(base: env.base, account: account) }
    private var pending: [Invite] = []
    private var restored = false
    private var processing = false
    private var generation = 0

    init(environment: Environment) {
        env = environment
    }

    var pendingKeys: [String] { pending.map(env.key) }

    nonisolated static func storageURL(base: URL, account: String?) -> URL {
        guard let scope = AccountScope(recordName: account) else {
            return base.appendingPathComponent("PendingGroupInvites")
        }
        return base.appendingPathComponent("PendingGroupInvites.\(scope.identifier)")
    }

    private func add(_ invite: Invite) {
        let key = env.key(invite)
        guard !pending.contains(where: { env.key($0) == key }) else { return }
        pending.append(invite)
    }

    /// Returns false only while protected data is unavailable. A file that cannot be decoded, or
    /// cannot be read while protected data is available, is moved aside so it never blocks new
    /// invitations. Invitations received in the meantime stay in memory and are merged here.
    private func restoreIfNeeded() async -> Bool {
        guard !restored else { return true }
        let url = file
        guard FileManager.default.fileExists(atPath: url.path) else {
            restored = true
            return true
        }
        let data: Data
        do {
            data = try env.readFile(url)
        } catch {
            let available = await env.protectedDataAvailable()
            guard !restored else { return true }
            guard url == file else { return false }
            guard available else {
                AppLogger.cloudKit.notice("Pending group invitations are still protected")
                return false
            }
            quarantine(url)
            restored = true
            return true
        }
        do {
            let loaded = try env.decode(data).filter(env.isAllowed)
            let received = pending
            pending = []
            for invite in loaded + received { add(invite) }
        } catch {
            quarantine(url)
        }
        restored = true
        return true
    }

    private func quarantine(_ url: URL) {
        let aside = url.appendingPathExtension("unreadable")
        try? FileManager.default.removeItem(at: aside)
        if (try? FileManager.default.moveItem(at: url, to: aside)) == nil {
            try? FileManager.default.removeItem(at: url)
        }
        AppLogger.cloudKit.error("Set aside an unreadable pending group invitation file")
    }

    func switchAccount(to account: String?) async {
        guard self.account != account else { return }
        generation += 1
        self.account = account
        pending = []
        restored = false
        processing = false
        await env.report(nil)
    }

    func process(receiving invite: Invite? = nil) async {
        // Keep a new invitation even when the saved queue can't be read yet.
        if let invite, env.isAllowed(invite) { add(invite) }
        guard await restoreIfNeeded() else { return }
        let activeAccount = await env.activeAccount()
        if account == nil, let activeAccount {
            let unassigned = pending
            account = activeAccount
            pending = []
            restored = false
            guard await restoreIfNeeded() else {
                let received = pending
                account = nil
                pending = unassigned
                for invite in received { add(invite) }
                restored = true
                return
            }
            for invite in unassigned { add(invite) }
            if !unassigned.isEmpty {
                guard persist() else { return }
                try? FileManager.default.removeItem(at: Self.storageURL(base: env.base, account: nil))
            }
        } else if account != activeAccount {
            return
        }

        _ = persist()
        guard !pending.isEmpty, !processing else { return }
        let run = generation
        processing = true
        defer { if generation == run { processing = false } }
        var attempted = Set<String>()
        // An invitation received while this loop awaits is appended to `pending` and picked up here.
        while let invite = pending.first(where: { !attempted.contains(env.key($0)) }) {
            guard run == generation, persist() else { return }
            guard await env.isSignedIn() else { return }
            let key = env.key(invite)
            attempted.insert(key)
            do {
                try await env.accept(invite)
            } catch {
                if env.shouldRetry(error) {
                    AppLogger.cloudKit.notice("Will retry the group invitation when Flashpaper reconnects")
                    continue
                }
                await env.report("Couldn’t join the group. Ask for a new invite.")
            }
            guard run == generation else { return }
            pending.removeAll { env.key($0) == key }
            _ = persist()
        }
    }

    @discardableResult
    private func persist() -> Bool {
        do {
            if pending.isEmpty {
                if FileManager.default.fileExists(atPath: file.path) {
                    try FileManager.default.removeItem(at: file)
                }
                return true
            }
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            let data = try env.encode(pending)
            try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            var localFile = file
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try localFile.setResourceValues(flags)
            return true
        } catch {
            AppLogger.cloudKit.error("Could not update pending group invitations")
            return false
        }
    }
}
