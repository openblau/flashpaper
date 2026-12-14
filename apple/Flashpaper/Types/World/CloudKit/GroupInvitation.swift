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

    // Send a single message so destinations that only accept one item keep both links.
    init(group: (name: String, url: URL)? = nil,
         publicLink: String? = Bundle.main.object(forInfoDictionaryKey: "TestFlightPublicLink") as? String) {
        let beta = Self.testFlightLink(publicLink)
        if let group {
            var body = "Join “\(group.name)” on Flashpaper\n\(group.url.absoluteString)"
            if let beta {
                body += "\n\nNew to Flashpaper? Install it with TestFlight, then tap the group link above.\n\(beta.absoluteString)"
            }
            message = body
        } else if let beta {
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

/// Only iOS-delivered shares enter this queue. Hold them through iCloud sign-in
/// and interrupted onboarding, including a relaunch before sign-in finishes.
/// Isolate secure archiving and file I/O from the main thread. Serialize writes
/// with incoming links, including links received during an acceptance request.
actor GroupInvitationInbox {
    static let shared = GroupInvitationInbox()
    @MainActor static let errorMessage = CurrentValueSubject<String?, Never>(nil)
    private let file = URL.applicationSupportDirectory.appendingPathComponent("PendingGroupInvites")
    private var pending: [CKShare.Metadata] = []
    private var restored = false
    private var processing = false

    private init() {}

    private func restoreIfNeeded() {
        guard !restored else { return }
        restored = true
        if let data = try? Data(contentsOf: file),
           let shares = try? NSKeyedUnarchiver.unarchivedArrayOfObjects(ofClass: CKShare.Metadata.self, from: data) {
            pending = shares.filter { $0.containerIdentifier == CKContainer.flashpaperContainerIdentifier }
        }
    }

    nonisolated func receive(_ metadata: CKShare.Metadata) {
        guard metadata.containerIdentifier == CKContainer.flashpaperContainerIdentifier else { return }
        Task { await process(receiving: metadata) }
    }

    nonisolated func resumeAfterSignIn() {
        Task { await process() }
    }

    private func process(receiving metadata: CKShare.Metadata? = nil) async {
        restoreIfNeeded()
        if let metadata, !pending.contains(where: { $0.share.recordID == metadata.share.recordID }) {
            pending.append(metadata)
            persist()
        }
        guard !pending.isEmpty, !processing else { return }
        processing = true
        defer { processing = false }
        var attempted = Set<CKRecord.ID>()
        while let metadata = pending.first(where: { !attempted.contains($0.share.recordID) }) {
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
            pending.removeAll { $0.share.recordID == id }
            persist()
        }
    }

    static func shouldRetry(_ error: Error) -> Bool {
        guard let error = error as? CKError else { return false }
        switch error.code {
        case .networkUnavailable, .networkFailure, .serviceUnavailable, .requestRateLimited,
             .zoneBusy, .notAuthenticated, .accountTemporarilyUnavailable, .operationCancelled:
            return true
        default:
            return false
        }
    }

    private func persist() {
        do {
            if pending.isEmpty {
                try FileManager.default.removeItem(at: file)
                return
            }
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            let data = try NSKeyedArchiver.archivedData(withRootObject: pending, requiringSecureCoding: true)
            try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            var localFile = file
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try localFile.setResourceValues(flags)
        } catch {
            AppLogger.cloudKit.error("Could not update pending group invitations")
        }
    }
}
