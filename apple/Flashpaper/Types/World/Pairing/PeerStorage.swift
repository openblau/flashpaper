// PeerStorage.swift
import CloudKit
import Foundation
import os

/// Only sealed bytes are stored here. The key stays in the authenticated peer message.
nonisolated struct PeerStorage: Sendable {
    enum CloudKitEnvironment: String, Equatable, Sendable {
        case development
        case production
    }

    enum StorageBackend: Equatable, Sendable {
        case cloudKitShare(name: String, guid: String, environment: CloudKitEnvironment?)
        case cloudKitPublic(recordName: String)
        case googleDrive(fileID: String)
        case unsupported(prefix: String)
    }

    enum Failure: Error, Equatable {
        case invalid
        case unavailable
        case notFound
        case unsupportedFormat
        case environmentMismatch(expected: CloudKitEnvironment, actual: CloudKitEnvironment)
    }

    /// Streaming download ceiling: 64 MiB media maximum + 1 MiB framing overhead (F112, F139).
    static let maximumDownloadBytes = 64 * 1024 * 1024 + 1024 * 1024
    static let maxRedirects = 5
    static let deliveryZoneName = "PhoneDeliveries"
    static let deliveryRecordType = "PhoneDelivery"
    static var deliveryZoneID: CKRecordZone.ID {
        CKRecordZone.ID(zoneName: deliveryZoneName, ownerName: CKCurrentUserDefaultName)
    }

    static var currentCloudKitEnvironment: CloudKitEnvironment {
        #if DEBUG
        .development
        #else
        .production
        #endif
    }

    private var container: CKContainer { CKContainer(identifier: "iCloud.com.joeblau.flashpaper") }

    static func isValidFileID(_ id: String) -> Bool {
        guard (1...200).contains(id.utf8.count) else { return false }
        return id.utf8.allSatisfy { b in
            (0x30...0x39).contains(b) || (0x41...0x5A).contains(b) || (0x61...0x7A).contains(b) || b == 0x5F || b == 0x2D
        }
    }

    static func normalizedEmail(_ raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              (3...128).contains(trimmed.utf8.count),
              trimmed.contains("@"),
              !trimmed.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) }) else {
            return nil
        }
        return trimmed
    }

    static func parseBackend(_ id: String) throws -> StorageBackend {
        guard isValidFileID(id) else { throw Failure.invalid }
        if id.hasPrefix("cks_") {
            let parts = try shareParts(id, expectedPrefix: "cks_")
            return .cloudKitShare(name: parts.name, guid: parts.guid, environment: nil)
        }
        if id.hasPrefix("ckd_") {
            let parts = try shareParts(id, expectedPrefix: "ckd_")
            return .cloudKitShare(name: parts.name, guid: parts.guid, environment: .development)
        }
        if id.hasPrefix("ckp_") {
            let parts = try shareParts(id, expectedPrefix: "ckp_")
            return .cloudKitShare(name: parts.name, guid: parts.guid, environment: .production)
        }
        if id.hasPrefix("ck1_") {
            guard UUID(uuidString: String(id.dropFirst(4))) != nil else { throw Failure.invalid }
            return .cloudKitPublic(recordName: id)
        }
        // Any unrecognized `ck<tag>_` prefix represents a newer/unknown CloudKit backend format;
        // never fall through to Google Drive HTTP 404 and silently discard the delivery (F086).
        if id.hasPrefix("ck"), let underscore = id.firstIndex(of: "_") {
            let prefix = String(id[...underscore])
            let tag = id[id.index(id.startIndex, offsetBy: 2)..<underscore]
            if !tag.isEmpty, tag.count <= 8,
               tag.unicodeScalars.allSatisfy({ ($0.value >= 0x30 && $0.value <= 0x39) || ($0.value >= 0x61 && $0.value <= 0x7A) }) {
                return .unsupported(prefix: prefix)
            }
        }
        return .googleDrive(fileID: id)
    }

    static func isAllowedGoogleDownloadHost(_ host: String) -> Bool {
        let lower = host.lowercased()
        let allowedExact: Set<String> = ["googleapis.com", "googleusercontent.com", "google.com"]
        if allowedExact.contains(lower) { return true }
        return lower.hasSuffix(".googleapis.com")
            || lower.hasSuffix(".googleusercontent.com")
            || lower.hasSuffix(".google.com")
    }

    static func validatedRedirectRequest(
        from originalRequest: URLRequest,
        newRequest: URLRequest,
        redirectCount: Int
    ) -> URLRequest? {
        guard redirectCount < maxRedirects,
              let url = newRequest.url,
              url.scheme?.lowercased() == "https",
              url.port == nil || url.port == 443,
              url.user == nil, url.password == nil,
              let host = url.host?.lowercased(),
              isAllowedGoogleDownloadHost(host) else {
            return nil
        }
        var sanitized = URLRequest(url: url)
        sanitized.httpMethod = "GET"
        if let range = originalRequest.value(forHTTPHeaderField: "Range") ?? newRequest.value(forHTTPHeaderField: "Range") {
            sanitized.setValue(range, forHTTPHeaderField: "Range")
        }
        // Only send API key and bundle identifier to the pinned Google API origin; strip on CDN redirects (F139).
        if host == "www.googleapis.com" {
            if let apiKey = originalRequest.value(forHTTPHeaderField: "X-Goog-Api-Key") {
                sanitized.setValue(apiKey, forHTTPHeaderField: "X-Goog-Api-Key")
            }
            if let bundleID = originalRequest.value(forHTTPHeaderField: "X-Ios-Bundle-Identifier") {
                sanitized.setValue(bundleID, forHTTPHeaderField: "X-Ios-Bundle-Identifier")
            }
        }
        return sanitized
    }

    static func request(id: String, key: String, limit: Int? = nil) throws -> URLRequest {
        let trimmedKey = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidFileID(id), !trimmedKey.isEmpty,
              let url = URL(string: "https://www.googleapis.com/drive/v3/files/\(id)?alt=media") else { throw Failure.invalid }
        var request = URLRequest(url: url)
        request.setValue(trimmedKey, forHTTPHeaderField: "X-Goog-Api-Key")
        request.setValue("com.joeblau.flashpaper", forHTTPHeaderField: "X-Ios-Bundle-Identifier")
        if let limit {
            guard (1...maximumDownloadBytes).contains(limit) else { throw Failure.invalid }
            request.setValue("bytes=0-\(limit)", forHTTPHeaderField: "Range")
        }
        return request
    }

    static let disclosure = "People with an iCloud share link can see your Apple Account name and email. Your photos and videos stay encrypted."
    private var zone: CKRecordZone.ID { Self.deliveryZoneID }

    /// The record UUID identifies the sender's cleanup target. Only the GUID resolves the read-only share.
    static func shareParts(_ id: String, expectedPrefix: String = "cks_") throws -> (name: String, guid: String) {
        guard id.hasPrefix(expectedPrefix), isValidFileID(id), id.utf8.count <= 128 else { throw Failure.invalid }
        let tail = id.dropFirst(expectedPrefix.count)
        let name = String(tail.prefix(36))
        guard UUID(uuidString: name) != nil, tail.dropFirst(36).first == "_" else { throw Failure.invalid }
        let guid = String(tail.dropFirst(37))
        guard !guid.isEmpty else { throw Failure.invalid }
        return (name, guid)
    }

    func upload(_ ciphertext: Data) async throws -> String {
        guard (1...Self.maximumDownloadBytes).contains(ciphertext.count) else { throw Failure.invalid }
        let database = container.privateCloudDatabase
        do { _ = try await database.recordZone(for: zone) }
        catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
            _ = try await database.save(CKRecordZone(zoneID: zone))
        }
        let name = UUID().uuidString
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(name)
        defer { try? FileManager.default.removeItem(at: file) }
        try ciphertext.write(to: file, options: .atomic)
        let record = CKRecord(recordType: Self.deliveryRecordType, recordID: CKRecord.ID(recordName: name, zoneID: zone))
        record["payload"] = CKAsset(fileURL: file)
        let share = CKShare(rootRecord: record)
        share.publicPermission = .readOnly
        let result = try await database.modifyRecords(saving: [record, share], deleting: [], atomically: true)
        do {
            _ = try result.saveResults[record.recordID]?.get()
            guard let saved = try result.saveResults[share.recordID]?.get() as? CKShare,
                  let guid = saved.url?.lastPathComponent else { throw Failure.unavailable }
            let id = "cks_" + name + "_" + guid
            _ = try Self.shareParts(id)
            return id
        } catch {
            _ = try? await database.deleteRecord(withID: record.recordID)
            throw error
        }
    }

    func delete(fileID: String, expectedAccount: AccountScope? = nil) async throws {
        let backend = try Self.parseBackend(fileID)
        if let expectedAccount {
            guard AccountScope.current() == expectedAccount,
                  try await container.userRecordID().recordName == expectedAccount.recordName else {
                throw CloudKitSyncError.remoteIdentityChanged
            }
        }
        do {
            switch backend {
            case let .cloudKitShare(name, _, _):
                // Deleting a shared root also revokes its CKShare.
                _ = try await container.privateCloudDatabase.deleteRecord(withID: CKRecord.ID(recordName: name, zoneID: zone))
            case let .cloudKitPublic(recordName):
                _ = try await container.publicCloudDatabase.deleteRecord(withID: CKRecord.ID(recordName: recordName))
            case .googleDrive, .unsupported:
                return
            }
        } catch let error as CKError where [.unknownItem, .zoneNotFound, .userDeletedZone].contains(error.code) { return }
    }

    /// Sweeps expired `PhoneDelivery` records (and their read-only CKShares) directly from the private
    /// `PhoneDeliveries` zone independently of local UserDefaults survival (F138).
    @discardableResult
    func sweepExpiredDeliveries(olderThan maxAge: TimeInterval = 86_400,
                                now: Date = Date(),
                                account: AccountScope) async throws -> Int {
        guard AccountScope.current() == account,
              try await container.userRecordID().recordName == account.recordName else {
            throw CloudKitSyncError.remoteIdentityChanged
        }
        let database = container.privateCloudDatabase
        let expiredIDs: [CKRecord.ID]
        do {
            var token: CKServerChangeToken?
            var matched = [CKRecord.ID]()
            while true {
                try Task.checkCancellation()
                let page = try await database.recordZoneChanges(inZoneWith: zone, since: token, desiredKeys: [])
                for (_, modification) in page.modificationResultsByID {
                    guard case let .success(change) = modification else { continue }
                    let record = change.record
                    guard record.recordType == Self.deliveryRecordType else { continue }
                    if maxAge <= 0 {
                        matched.append(record.recordID)
                    } else if let createdAt = record.creationDate,
                              WallClock.elapsed(since: createdAt.timeIntervalSince1970, now: now.timeIntervalSince1970) >= maxAge {
                        matched.append(record.recordID)
                    }
                }
                token = page.changeToken
                if !page.moreComing { break }
            }
            expiredIDs = matched
        } catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
            return 0
        }

        guard !expiredIDs.isEmpty else { return 0 }
        guard AccountScope.current() == account,
              try await container.userRecordID().recordName == account.recordName else {
            throw CloudKitSyncError.remoteIdentityChanged
        }
        var deleted = 0
        for chunk in expiredIDs.chunked(into: 50) {
            let result = try await database.modifyRecords(saving: [], deleting: chunk, atomically: false)
            for deleteResult in result.deleteResults.values {
                switch deleteResult {
                case .success:
                    deleted += 1
                case let .failure(error) where (error as? CKError)?.code == .unknownItem:
                    deleted += 1
                case .failure:
                    break
                }
            }
        }
        return deleted
    }

    /// Purges the entire `PhoneDeliveries` zone (and revokes all read-only CKShares) during key reset (F138).
    func purgeAllDeliveries(account: AccountScope) async {
        do {
            guard AccountScope.current() == account,
                  try await container.userRecordID().recordName == account.recordName else { return }
            _ = try await container.privateCloudDatabase.deleteRecordZone(withID: zone)
        } catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
            return
        } catch {
            _ = try? await sweepExpiredDeliveries(olderThan: 0, account: account)
        }
    }

    @concurrent func download(fileID: String, limit: Int) async throws -> Data {
        guard (1...Self.maximumDownloadBytes).contains(limit) else { throw Failure.invalid }
        let backend = try Self.parseBackend(fileID)
        switch backend {
        case .unsupported:
            throw Failure.unsupportedFormat
        case let .cloudKitShare(name, guid, taggedEnvironment):
            if let taggedEnvironment, taggedEnvironment != Self.currentCloudKitEnvironment {
                throw Failure.environmentMismatch(expected: Self.currentCloudKitEnvironment, actual: taggedEnvironment)
            }
            do {
                let link = URL(string: "https://www.icloud.com/share/")!.appendingPathComponent(guid)
                let operation = CKFetchShareMetadataOperation(shareURLs: [link])
                operation.shouldFetchRootRecord = true
                operation.rootRecordDesiredKeys = ["payload"]
                let (results, stream) = AsyncThrowingStream<CKShare.Metadata, Error>.makeStream()
                operation.perShareMetadataResultBlock = { _, result in
                    switch result {
                    case .success(let metadata): stream.yield(metadata)
                    case .failure(let error): stream.finish(throwing: error)
                    }
                }
                operation.fetchShareMetadataResultBlock = { result in
                    if case .failure(let error) = result { stream.finish(throwing: error) }
                    else { stream.finish() }
                }
                container.add(operation)
                var iterator = results.makeAsyncIterator()
                guard let root = try await iterator.next()?.rootRecord,
                      root.recordID.recordName == name else { throw Failure.invalid }
                guard root.recordType == Self.deliveryRecordType,
                      let url = (root["payload"] as? CKAsset)?.fileURL else { throw Failure.invalid }
                return try Self.readDelivery(url, limit: limit)
            } catch let error as CKError where error.code == .unknownItem {
                throw Failure.notFound
            }
        case let .cloudKitPublic(recordName):
            do {
                let record = try await container.publicCloudDatabase.record(for: CKRecord.ID(recordName: recordName))
                guard record.recordType == Self.deliveryRecordType,
                      let url = (record["payload"] as? CKAsset)?.fileURL else { throw Failure.invalid }
                return try Self.readDelivery(url, limit: limit)
            } catch let error as CKError where error.code == .unknownItem {
                throw Failure.notFound
            }
        case let .googleDrive(driveID):
            guard let url = Bundle.main.url(forResource: "GoogleService-Info", withExtension: "plist"),
                  let plist = try PropertyListSerialization.propertyList(from: Data(contentsOf: url), format: nil) as? [String: Any],
                  let rawKey = plist["DRIVE_DOWNLOAD_KEY"] as? String else { throw Failure.unavailable }
            let key = rawKey.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !key.isEmpty else { throw Failure.unavailable }
            let request = try Self.request(id: driveID, key: key, limit: limit)
            return try await Self.executeDownload(request: request, limit: limit)
        }
    }

    /// Streams to disk via an explicit `URLSessionDownloadTask` so `URLSessionDownloadDelegate.didWriteData`
    /// cancels oversized streams before filling disk (F089) and validates bounded HTTPS redirects (F139).
    static func executeDownload(
        request: URLRequest,
        limit: Int,
        configuration: URLSessionConfiguration = .ephemeral
    ) async throws -> Data {
        guard (1...maximumDownloadBytes).contains(limit) else { throw Failure.invalid }
        let delegate = DownloadGuard(limit: limit)
        let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }

        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                let task = session.downloadTask(with: request)
                let shouldStart = delegate.attach(task: task, continuation: continuation)
                if shouldStart {
                    task.resume()
                }
            }
        } onCancel: {
            delegate.cancelFromTask()
        }
    }

    static func readDelivery(_ file: URL, limit: Int) throws -> Data {
        guard (1...maximumDownloadBytes).contains(limit) else { throw Failure.invalid }
        // A URL may still cache the previous file's size after the path is reused.
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        guard try handle.seekToEnd() == UInt64(limit) else { throw Failure.invalid }
        try handle.seek(toOffset: 0)
        guard let bytes = try handle.read(upToCount: limit), bytes.count == limit else { throw Failure.invalid }
        return bytes
    }

    private final class DownloadGuard: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
        private struct State {
            var redirectCount = 0
            var exceededLimit = false
            var rejectedRedirect = false
            var cancelledByCaller = false
            var finishedResult: Result<Data, Error>?
            var continuation: CheckedContinuation<Data, Error>?
            var task: URLSessionDownloadTask?
        }

        let limit: Int64
        private let state = OSAllocatedUnfairLock(initialState: State())

        init(limit: Int) { self.limit = Int64(limit) }

        func attach(task: URLSessionDownloadTask, continuation: CheckedContinuation<Data, Error>) -> Bool {
            enum Action {
                case start
                case resumeNow(Result<Data, Error>)
            }
            let action: Action = state.withLock { s in
                if s.cancelledByCaller {
                    return .resumeNow(.failure(CancellationError()))
                }
                s.task = task
                s.continuation = continuation
                return .start
            }
            switch action {
            case .start:
                return true
            case let .resumeNow(result):
                continuation.resume(with: result)
                return false
            }
        }

        func cancelFromTask() {
            let taskToCancel: URLSessionDownloadTask? = state.withLock { s in
                s.cancelledByCaller = true
                return s.task
            }
            taskToCancel?.cancel()
        }

        func urlSession(_: URLSession, downloadTask: URLSessionDownloadTask, didWriteData _: Int64,
                        totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
            if totalBytesWritten > limit || (totalBytesExpectedToWrite > 0 && totalBytesExpectedToWrite > limit) {
                state.withLock { $0.exceededLimit = true }
                downloadTask.cancel()
            }
        }

        func urlSession(_: URLSession, downloadTask: URLSessionDownloadTask,
                        didFinishDownloadingTo location: URL) {
            let status = (downloadTask.response as? HTTPURLResponse)?.statusCode
            let result: Result<Data, Error>
            if status == 404 {
                result = .failure(Failure.notFound)
            } else if status == 416 {
                result = .failure(Failure.invalid)
            } else if status != 200 && status != 206 {
                result = .failure(Failure.unavailable)
            } else {
                do {
                    let bytes = try PeerStorage.readDelivery(location, limit: Int(limit))
                    result = .success(bytes)
                } catch {
                    result = .failure(error)
                }
            }
            state.withLock { s in
                if s.finishedResult == nil {
                    s.finishedResult = result
                }
            }
        }

        func urlSession(_: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            let completion: (CheckedContinuation<Data, Error>, Result<Data, Error>)? = state.withLock { s in
                guard let continuation = s.continuation else { return nil }
                s.continuation = nil
                s.task = nil
                if s.exceededLimit {
                    return (continuation, .failure(Failure.invalid))
                }
                if s.rejectedRedirect {
                    return (continuation, .failure(Failure.unavailable))
                }
                if let finished = s.finishedResult {
                    return (continuation, finished)
                }
                if s.cancelledByCaller {
                    return (continuation, .failure(CancellationError()))
                }
                if let status = (task.response as? HTTPURLResponse)?.statusCode {
                    if status == 404 { return (continuation, .failure(Failure.notFound)) }
                    if status == 416 { return (continuation, .failure(Failure.invalid)) }
                }
                if let error {
                    return (continuation, .failure(error))
                }
                return (continuation, .failure(Failure.unavailable))
            }
            if let (continuation, result) = completion {
                continuation.resume(with: result)
            }
        }

        func urlSession(_: URLSession, task: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse,
                        newRequest: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
            let count = state.withLock { s -> Int in
                let current = s.redirectCount
                s.redirectCount += 1
                return current
            }
            let original = task.originalRequest ?? newRequest
            guard let sanitized = PeerStorage.validatedRedirectRequest(
                from: original,
                newRequest: newRequest,
                redirectCount: count
            ) else {
                state.withLock { $0.rejectedRedirect = true }
                completionHandler(nil)
                task.cancel()
                return
            }
            completionHandler(sanitized)
        }
    }
}
