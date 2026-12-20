// PeerStorage.swift
import CloudKit
import Foundation

/// Only sealed bytes are stored here. The key stays in the authenticated peer message.
nonisolated struct PeerStorage {
    enum Failure: Error { case invalid, unavailable, notFound }
    private var database: CKDatabase { CKContainer(identifier: "iCloud.com.joeblau.flashpaper").publicCloudDatabase }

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

    func upload(_ ciphertext: Data) async throws -> String {
        let name = "ck1_" + UUID().uuidString
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(name)
        defer { try? FileManager.default.removeItem(at: file) }
        try ciphertext.write(to: file, options: .atomic)
        let record = CKRecord(recordType: "PhoneDelivery", recordID: CKRecord.ID(recordName: name))
        record["payload"] = CKAsset(fileURL: file)
        _ = try await database.save(record)
        return name
    }

    func delete(fileID: String) async throws {
        guard fileID.hasPrefix("ck1_"), UUID(uuidString: String(fileID.dropFirst(4))) != nil else { return }
        do { _ = try await database.deleteRecord(withID: CKRecord.ID(recordName: fileID)) }
        catch let error as CKError where error.code == .unknownItem { return }
    }

    func download(fileID: String, limit: Int) async throws -> Data {
        if fileID.hasPrefix("ck1_") {
            guard UUID(uuidString: String(fileID.dropFirst(4))) != nil else { throw Failure.invalid }
            do {
                let record = try await database.record(for: CKRecord.ID(recordName: fileID))
                guard record.recordType == "PhoneDelivery", let url = (record["payload"] as? CKAsset)?.fileURL,
                      try url.resourceValues(forKeys: [.fileSizeKey]).fileSize == limit else { throw Failure.invalid }
                return try Data(contentsOf: url)
            } catch let error as CKError where error.code == .unknownItem { throw Failure.notFound }
        }
        guard let url = Bundle.main.url(forResource: "GoogleService-Info", withExtension: "plist"),
              let plist = try PropertyListSerialization.propertyList(from: Data(contentsOf: url), format: nil) as? [String: Any],
              let key = plist["DRIVE_DOWNLOAD_KEY"] as? String else { throw Failure.unavailable }
        let session = URLSession(configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.bytes(for: Self.request(id: fileID, key: key))
        let status = (response as? HTTPURLResponse)?.statusCode
        if status == 404 { throw Failure.notFound }
        guard status == 200, response.expectedContentLength <= Int64(limit) else { throw Failure.unavailable }
        var data = Data()
        data.reserveCapacity(limit)
        for try await byte in bytes {
            guard data.count < limit else { throw Failure.invalid }
            data.append(byte)
        }
        guard data.count == limit else { throw Failure.invalid }
        return data
    }

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_: URLSession, task _: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse,
                        newRequest _: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }
}
