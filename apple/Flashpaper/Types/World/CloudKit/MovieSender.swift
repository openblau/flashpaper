import CloudKit
import CryptoKit
import Foundation

/// A local hint for movies created before the sender had a profile. It follows
/// saved hard links, never changes the movie bytes, and dies with the last copy.
@MainActor
enum MovieSender {
    nonisolated private static let attribute = "com.joeblau.flashpaper.movie-sender"
    private static var names = [Data: String]()
    private static var viewer: String?
    private static let refresh = RefreshCoordinator()

    nonisolated private static func digest(_ id: String) -> Data {
        Data(SHA256.hash(data: Data(id.utf8)))
    }

    nonisolated static func attach(_ recordName: String?, to url: URL) {
        guard let recordName, !recordName.isEmpty, url.isFileURL else { return }
        let id = digest(recordName)
        url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return }
            id.withUnsafeBytes { bytes in
                _ = setxattr(path, attribute, bytes.baseAddress, bytes.count, 0, XATTR_NOFOLLOW)
            }
        }
    }

    static func resetAccount() {
        names.removeAll()
        viewer = nil
    }

    static func remember(_ contacts: [FriendContact], viewer account: String) {
        if viewer != account { names.removeAll() }
        viewer = account
        for contact in contacts {
            names[digest(contact.recordName)] = ProfileName.sender(contact.displayName)
        }
    }

    private static func senderID(for url: URL) -> Data? {
        guard url.isFileURL else { return nil }
        var id = Data(count: 32)
        let count = url.withUnsafeFileSystemRepresentation { path in
            guard let path else { return -1 }
            return id.withUnsafeMutableBytes { bytes in
                getxattr(path, attribute, bytes.baseAddress, bytes.count, 0, XATTR_NOFOLLOW)
            }
        }
        return count == id.count ? id : nil
    }

    static func name(for url: URL, account: String? = UserDefaults.standard.string(forKey: Constant.currentUserRecordName)) -> String? {
        guard let account, viewer == account, let id = senderID(for: url) else { return nil }
        return names[id]
    }

    // A clip can open before its tile, or belong to a group with a custom icon.
    // Wait for a roster lookup only after playback has already started.
    static func resolveMissingName(for url: URL) async -> String? {
        guard let id = senderID(for: url),
              let account = UserDefaults.standard.string(forKey: Constant.currentUserRecordName),
              Current.cloudKitUserSubject.value != nil else { return nil }
        if viewer == account, let known = names[id] { return known }
        await refresh.request { await CKContainer.flashpaper.fetchAllFriendsWithApp() }.value
        guard viewer == account, account == UserDefaults.standard.string(forKey: Constant.currentUserRecordName) else { return nil }
        return names[id]
    }
}
