// GroupInvitation.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import Foundation
import os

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
    private var account: String?
    private var file: URL { Self.storageURL(account: account) }
    private var pending: [CKShare.Metadata] = []
    private var restored = false
    private var processing = false
    private var generation = 0

    private init() {}

    static func storageURL(base: URL = .applicationSupportDirectory, account: String?) -> URL {
        guard let scope = AccountScope(recordName: account) else {
            return base.appendingPathComponent("PendingGroupInvites")
        }
        return base.appendingPathComponent("PendingGroupInvites.\(scope.identifier)")
    }

    private func restoreIfNeeded() -> Bool {
        guard !restored else { return true }
        do {
            if FileManager.default.fileExists(atPath: file.path) {
                let data = try Data(contentsOf: file)
                guard let shares = try NSKeyedUnarchiver.unarchivedArrayOfObjects(ofClass: CKShare.Metadata.self, from: data) else {
                    throw CocoaError(.fileReadCorruptFile)
                }
                pending = shares.filter { $0.containerIdentifier == CKContainer.flashpaperContainerIdentifier }
            }
            restored = true
            return true
        } catch {
            AppLogger.cloudKit.notice("Pending group invitations are still protected")
            return false
        }
    }

    func switchAccount(to account: String?) async {
        guard self.account != account else { return }
        generation += 1
        self.account = account
        pending = []
        restored = false
        processing = false
        await MainActor.run { Self.errorMessage.send(nil) }
    }

    nonisolated func receive(_ metadata: CKShare.Metadata) {
        guard metadata.containerIdentifier == CKContainer.flashpaperContainerIdentifier else { return }
        Task { await process(receiving: metadata) }
    }

    nonisolated func resumeAfterSignIn() {
        Task { await process() }
    }

    private func process(receiving metadata: CKShare.Metadata? = nil) async {
        guard restoreIfNeeded() else { return }
        let activeAccount = await MainActor.run { AccountScope.current()?.recordName }
        if account == nil, let activeAccount {
            let unassigned = pending
            account = activeAccount
            pending = []
            restored = false
            guard restoreIfNeeded() else {
                account = nil
                pending = unassigned
                restored = true
                return
            }
            for invite in unassigned where !pending.contains(where: { $0.share.recordID == invite.share.recordID }) {
                pending.append(invite)
            }
            if !unassigned.isEmpty {
                guard persist() else { return }
                try? FileManager.default.removeItem(at: Self.storageURL(account: nil))
            }
        } else if account != activeAccount {
            return
        }

        if let metadata, !pending.contains(where: { $0.share.recordID == metadata.share.recordID }) {
            pending.append(metadata)
        }
        _ = persist()
        guard !pending.isEmpty, !processing else { return }
        let run = generation
        processing = true
        defer { if generation == run { processing = false } }
        var attempted = Set<CKRecord.ID>()
        while let metadata = pending.first(where: { !attempted.contains($0.share.recordID) }) {
            guard run == generation, persist() else { return }
            guard await MainActor.run(body: { Current.cloudKitUserSubject.value != nil }) else { return }
            let id = metadata.share.recordID
            attempted.insert(id)
            do {
                let outcome = try await CKContainer.flashpaper.acceptGroupShare(metadata)
                if case .joined = outcome { await Haptics.play(.success) }
            } catch {
                if Self.shouldRetry(error) {
                    AppLogger.cloudKit.notice("Will retry the group invitation when Flashpaper reconnects")
                    continue
                }
                await MainActor.run { Self.errorMessage.send("Couldn’t join the group. Ask for a new invite.") }
            }
            guard run == generation else { return }
            pending.removeAll { $0.share.recordID == id }
            _ = persist()
        }
    }

    static func shouldRetry(_ error: Error) -> Bool {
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
            let data = try NSKeyedArchiver.archivedData(withRootObject: pending, requiringSecureCoding: true)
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
