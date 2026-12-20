// PeerStorage.swift
import CloudKit
import Foundation

/// Only sealed bytes are stored here. The key stays in the authenticated peer message.
nonisolated struct PeerStorage {
    enum Failure: Error { case invalid, unavailable, notFound }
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

    static func request(id: String, key: String) throws -> URLRequest {
        guard isValidFileID(id), !key.isEmpty,
              let url = URL(string: "https://www.googleapis.com/drive/v3/files/\(id)?alt=media") else { throw Failure.invalid }
        var request = URLRequest(url: url)
        request.setValue(key, forHTTPHeaderField: "X-Goog-Api-Key")
        request.setValue("com.joeblau.flashpaper", forHTTPHeaderField: "X-Ios-Bundle-Identifier")
        return request
    }

    static let disclosure = "People with an iCloud share link can see your Apple Account name and email. Your photos and videos stay encrypted."
    private var zone: CKRecordZone.ID {
        CKRecordZone.ID(zoneName: "PhoneDeliveries", ownerName: CKCurrentUserDefaultName)
    }

    /// The record UUID identifies the sender's cleanup target. Only the GUID resolves the read-only share.
    static func shareParts(_ id: String) throws -> (name: String, guid: String) {
        guard id.hasPrefix("cks_"), isValidFileID(id), id.utf8.count <= 128 else { throw Failure.invalid }
        let tail = id.dropFirst(4)
        let name = String(tail.prefix(36))
        guard UUID(uuidString: name) != nil, tail.dropFirst(36).first == "_" else { throw Failure.invalid }
        let guid = String(tail.dropFirst(37))
        guard !guid.isEmpty else { throw Failure.invalid }
        return (name, guid)
    }

    func upload(_ ciphertext: Data) async throws -> String {
        let database = container.privateCloudDatabase
        do { _ = try await database.recordZone(for: zone) }
        catch let error as CKError where error.code == .zoneNotFound || error.code == .userDeletedZone {
            _ = try await database.save(CKRecordZone(zoneID: zone))
        }
        let name = UUID().uuidString
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(name)
        defer { try? FileManager.default.removeItem(at: file) }
        try ciphertext.write(to: file, options: .atomic)
        let record = CKRecord(recordType: "PhoneDelivery", recordID: CKRecord.ID(recordName: name, zoneID: zone))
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

    func delete(fileID: String) async throws {
        do {
            if fileID.hasPrefix("cks_") {
                let parts = try Self.shareParts(fileID)
                // Deleting a shared root also revokes its CKShare.
                _ = try await container.privateCloudDatabase.deleteRecord(withID: CKRecord.ID(recordName: parts.name, zoneID: zone))
            } else if fileID.hasPrefix("ck1_"), UUID(uuidString: String(fileID.dropFirst(4))) != nil {
                _ = try await container.publicCloudDatabase.deleteRecord(withID: CKRecord.ID(recordName: fileID))
            }
        } catch let error as CKError where [.unknownItem, .zoneNotFound, .userDeletedZone].contains(error.code) { return }
    }

    @concurrent func download(fileID: String, limit: Int) async throws -> Data {
        if fileID.hasPrefix("cks_") || fileID.hasPrefix("ck1_") {
            do {
                let record: CKRecord
                if fileID.hasPrefix("cks_") {
                    let parts = try Self.shareParts(fileID)
                    let link = URL(string: "https://www.icloud.com/share/")!.appendingPathComponent(parts.guid)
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
                          root.recordID.recordName == parts.name else { throw Failure.invalid }
                    record = root
                } else {
                    guard UUID(uuidString: String(fileID.dropFirst(4))) != nil else { throw Failure.invalid }
                    record = try await container.publicCloudDatabase.record(for: CKRecord.ID(recordName: fileID))
                }
                guard record.recordType == "PhoneDelivery", let url = (record["payload"] as? CKAsset)?.fileURL else { throw Failure.invalid }
                return try Self.readDelivery(url, limit: limit)
            } catch let error as CKError where error.code == .unknownItem { throw Failure.notFound }
        }
        guard let url = Bundle.main.url(forResource: "GoogleService-Info", withExtension: "plist"),
              let plist = try PropertyListSerialization.propertyList(from: Data(contentsOf: url), format: nil) as? [String: Any],
              let key = plist["DRIVE_DOWNLOAD_KEY"] as? String else { throw Failure.unavailable }
        let session = URLSession(configuration: .ephemeral, delegate: DownloadGuard(limit: limit), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        // Stream to disk off the UI actor. AsyncBytes iteration per byte can exhaust
        // the background execution window on full-resolution photos and videos.
        let (file, response) = try await session.download(for: Self.request(id: fileID, key: key))
        defer { try? FileManager.default.removeItem(at: file) }
        let status = (response as? HTTPURLResponse)?.statusCode
        if status == 404 { throw Failure.notFound }
        guard status == 200 else { throw Failure.unavailable }
        return try Self.readDelivery(file, limit: limit)
    }

    static func readDelivery(_ file: URL, limit: Int) throws -> Data {
        // A URL may still cache the previous file's size after the path is reused.
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        guard limit > 0, try handle.seekToEnd() == UInt64(limit) else { throw Failure.invalid }
        try handle.seek(toOffset: 0)
        guard let bytes = try handle.read(upToCount: limit), bytes.count == limit else { throw Failure.invalid }
        return bytes
    }

    private final class DownloadGuard: NSObject, URLSessionDownloadDelegate {
        let limit: Int64

        init(limit: Int) { self.limit = Int64(limit) }

        func urlSession(_: URLSession, downloadTask: URLSessionDownloadTask, didWriteData _: Int64,
                        totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
            if totalBytesWritten > limit || totalBytesExpectedToWrite > limit { downloadTask.cancel() }
        }

        func urlSession(_: URLSession, downloadTask _: URLSessionDownloadTask,
                        didFinishDownloadingTo _: URL) {}

        func urlSession(_: URLSession, task _: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse,
                        newRequest _: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }
}
