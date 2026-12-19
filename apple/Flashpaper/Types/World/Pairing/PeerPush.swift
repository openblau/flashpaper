// PeerPush.swift

import CloudKit
import Combine
import CryptoKit
import FirebaseAppCheck
import FirebaseCore
import FirebaseMessaging
import Foundation
import os
import UIKit
import UserNotifications

nonisolated extension Data {
    var pushBase64: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    init?(pushBase64 string: String) {
        var base = string.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        base += String(repeating: "=", count: (4 - base.count % 4) % 4)
        self.init(base64Encoded: base)
        guard pushBase64 == string else { return nil }
    }
}

/// Only a verified pair can derive both directions. The registration credential
/// also needs the receiving phone's private key. It never goes to the sender.
nonisolated struct PeerChannel {
    let destination: String
    let incoming: String
    let owner: String
    let mediaSend: SymmetricKey
    let mediaReceive: SymmetricKey
    private let sendingKey: SymmetricKey
    private let receivingKey: SymmetricKey

    init(local: Curve25519.KeyAgreement.PrivateKey, peer: Data) throws {
        let own = local.publicKey.rawRepresentation
        guard peer != own else { throw PushError.invalid }
        let shared = try local.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: peer))
        func derive(_ label: String, _ recipient: Data) -> SymmetricKey {
            shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: recipient,
                sharedInfo: Data("flashpaper/peer-push/v1/\(label)".utf8), outputByteCount: 32)
        }
        let inbound = derive("route", own).withUnsafeBytes { Data($0) }
        incoming = inbound.pushBase64
        destination = derive("route", peer).withUnsafeBytes { Data($0).pushBase64 }
        mediaSend = derive("media", peer)
        mediaReceive = derive("media", own)
        sendingKey = derive("box", peer)
        receivingKey = derive("box", own)
        owner = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: local.rawRepresentation),
            salt: inbound, info: Data("flashpaper/peer-push/v1/owner".utf8), outputByteCount: 32)
            .withUnsafeBytes { Data($0).pushBase64 }
    }

    func seal(_ notice: PeerNotice) throws -> String {
        try sealBytes(JSONEncoder().encode(notice))
    }

    func sealBytes(_ data: Data) throws -> String {
        let box = try ChaChaPoly.seal(data, using: sendingKey).combined.pushBase64
        guard box.count <= 256 else { throw PushError.invalid }
        return box
    }

    func open(_ box: String, now: Int = Int(Date().timeIntervalSince1970)) throws -> PeerNotice {
        try parseTap(decrypt(box), now: now)
    }

    func decrypt(_ box: String) throws -> Data {
        guard (64...256).contains(box.utf8.count), let bytes = Data(pushBase64: box) else { throw PushError.invalid }
        return try ChaChaPoly.open(.init(combined: bytes), using: receivingKey)
    }

    func parseTap(_ data: Data, now: Int) throws -> PeerNotice {
        let notice = try JSONDecoder().decode(PeerNotice.self, from: data)
        guard notice.v == 1, (now - 86400...now + 300).contains(notice.sentAt) else { throw PushError.invalid }
        return notice
    }
}

nonisolated struct PeerNotice: Codable, Equatable {
    enum Kind: String, Codable { case tap }
    var v = 1
    var id = UUID()
    var sentAt = Int(Date().timeIntervalSince1970)
    var kind: Kind = .tap
}

nonisolated enum PushError: Error { case invalid, unavailable, rejected(Int) }

@MainActor
final class PeerPush: NSObject, MessagingDelegate {
    static let shared = PeerPush()
    let profiles = PhoneProfileCache()
    let groupChanges = PassthroughSubject<Void, Never>()
    let defaults: UserDefaults
    private let endpoint = URL(string: "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush")!
    private(set) var token: String?
    private var registration: Task<Void, Never>?
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "PeerPush")

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        super.init()
    }

    func configure() {
        if FirebaseApp.app() == nil {
            AppCheck.setAppCheckProviderFactory(AppAttestProviderFactory())
            FirebaseApp.configure()
        }
        Messaging.messaging().delegate = self
    }

    func registerAPNS(_ data: Data) {
        let messaging = Messaging.messaging()
        // The backend targets registration tokens through the Admin SDK. Firebase
        // installation IDs use a different addressing API and aren't interchangeable.
        messaging.apnsToken = data
        messaging.isAutoInitEnabled = true
        Task {
            do { registered(try await messaging.token()) }
            catch { log.error("FCM token unavailable") }
        }
    }

    nonisolated func messaging(_: Messaging, didReceiveRegistrationToken fcmToken: String?) {
        guard let fcmToken, !fcmToken.isEmpty else { return }
        Task { @MainActor in self.registered(fcmToken) }
    }

    private func registered(_ value: String) {
        guard Messaging.messaging().apnsToken != nil else { return }
        guard token != value else { return }
        token = value
        refresh()
    }

    func identity() -> Curve25519.KeyAgreement.PrivateKey? {
        guard Current.cloudKitUserSubject.value != nil else { return nil }
        return try? GenericPasswordStore().readKey(account: Constant.privateEncryptionKey)
    }

    func peers(_ key: Curve25519.KeyAgreement.PrivateKey) -> [Data] {
        let prefix = "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "."
        return defaults.dictionaryRepresentation().compactMap { name, value in
            guard name.hasPrefix(prefix), (value as? Bool) == true,
                  let peer = Data(base64Encoded: String(name.dropFirst(prefix.count))), peer.count == 32 else { return nil }
            return peer
        }
    }

    func post(_ body: [String: String]) async throws {
        let proof = try await AppCheck.appCheck().token(forcingRefresh: false)
        var request = URLRequest(url: endpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(proof.token, forHTTPHeaderField: "X-Firebase-AppCheck")
        request.httpBody = try JSONEncoder().encode(body)
        let (_, response) = try await URLSession.shared.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard status == 204 else { throw PushError.rejected(status) }
    }


    // Phone labels and notification lists stay within the active user's local preferences.
    struct Contacts {
        var phones: [Data] = []
        var lists: [String: [Data]] = [:]
        var names: [Data: String] = [:]
    }

    private func scope(_ key: Curve25519.KeyAgreement.PrivateKey) -> String {
        "peerPush." + key.publicKey.rawRepresentation.pushBase64 + "."
    }

    func customLabel(_ peer: Data) -> String? {
        guard let key = identity() else { return nil }
        return ProfileName.usable(defaults.string(forKey: scope(key) + peer.pushBase64))
    }

    func contacts() -> Contacts {
        guard let key = identity() else { return Contacts() }
        let prefix = scope(key)
        let phones = peers(key).sorted { $0.lexicographicallyPrecedes($1) }
        let saved = defaults.dictionary(forKey: prefix + "lists") as? [String: [Data]] ?? [:]
        let lists = saved.mapValues { $0.filter(phones.contains) }.filter { !$0.value.isEmpty }
        var names = [Data: String]()
        for peer in phones {
            let suffix = SHA256.hash(data: peer).prefix(4).map { String(format: "%02X", $0) }.joined()
            names[peer] = defaults.string(forKey: prefix + peer.pushBase64) ?? "Phone \(suffix)"
        }
        return Contacts(phones: phones, lists: lists, names: names)
    }

    func saveList(_ name: String, selection: Set<Data>) {
        guard let key = identity() else { return }
        let items = contacts()
        var lists = items.lists
        let members = items.phones.filter(selection.contains)
        lists[name] = members.isEmpty ? nil : members
        defaults.set(lists, forKey: scope(key) + "lists")
    }

    func rename(_ peer: Data, to name: String) {
        guard let key = identity(), peers(key).contains(peer) else { return }
        defaults.set(name, forKey: scope(key) + peer.pushBase64)
        groupChanges.send()
    }

    func unpair(_ peer: Data) {
        guard let key = identity(), peers(key).contains(peer) else { return }
        registration?.cancel()
        discardGroups(with: peer, key: key)
        defaults.removeObject(forKey: "pairedPhones." + key.publicKey.rawRepresentation.base64EncodedString() + "." + peer.base64EncodedString())
        defaults.removeObject(forKey: scope(key) + peer.pushBase64)
        defaults.set(contacts().lists, forKey: scope(key) + "lists")
        guard let channel = try? PeerChannel(local: key, peer: peer) else { return }
        if let token { defaults.removeObject(forKey: stamp(token, channel)) }
        Task {
            do { try await post(["action": "revoke", "route": channel.incoming, "owner": channel.owner]) }
            catch { log.error("Unpaired locally. The remote registration will expire.") }
        }
    }

    private func stamp(_ token: String, _ channel: PeerChannel) -> String {
        "peer.registration." + Data(SHA256.hash(data: Data((token + channel.incoming).utf8))).pushBase64
    }

    func refresh() {
        PhoneMedia.shared.refresh()
        registration?.cancel()
        guard let token, let key = identity() else { return }
        registration = Task {
            for peer in deliveryPeers(key) {
                guard !Task.isCancelled, self.token == token, identity()?.publicKey.rawRepresentation == key.publicKey.rawRepresentation else { return }
                do {
                    let channel = try PeerChannel(local: key, peer: peer)
                    let stamp = stamp(token, channel)
                    guard defaults.double(forKey: stamp) < Date().timeIntervalSince1970 - 86400 else { continue }
                    try await post(["action": "register", "token": token, "route": channel.incoming, "owner": channel.owner])
                    defaults.set(Date().timeIntervalSince1970, forKey: stamp)
                    log.info("Peer push route registered")
                } catch is CancellationError { return }
                catch { log.error("Peer push registration deferred") }
            }
        }
    }

    func send(_ notice: PeerNotice, to peer: Data) async throws {
        guard let key = identity(), peers(key).contains(peer) else { throw PushError.unavailable }
        let channel = try PeerChannel(local: key, peer: peer)
        try await post(["action": "notify", "route": channel.destination, "box": try channel.seal(notice)])
    }

    // iOS can defer background callbacks. When the user opens the app, process
    // delivered group alerts too. All paths share the authenticated replay check.
    func checkDeliveredGroups() async {
        guard identity() != nil else { return }
        await retryLinkRequests()
        let center = UNUserNotificationCenter.current()
        for notification in await center.deliveredNotifications() {
            let payload = notification.request.content.userInfo
            guard notification.request.trigger is UNPushNotificationTrigger,
                  payload["type"] as? String == "peer_sync_v1" else { continue }
            _ = await receive(payload, systemAlert: true)
        }
    }

    func receiveAlert(route: String, box: String) async -> Bool {
        await receive(["route": route, "box": box], systemAlert: true) == .newData
    }

    func receive(_ data: [AnyHashable: Any], systemAlert: Bool = false) async -> UIBackgroundFetchResult {
        guard let route = data["route"] as? String, let box = data["box"] as? String, let key = identity() else { return .noData }
        if let result = await redeemLink(route: route, box: box, key: key) { return result }
        for peer in deliveryPeers(key) {
            guard let channel = try? PeerChannel(local: key, peer: peer), route == channel.incoming,
                  let bytes = try? channel.decrypt(box) else { continue }
            let now = Int(Date().timeIntervalSince1970)
            let signal: GroupSignal?
            let id: String
            if bytes.first == 0x46 {
                guard let decoded = try? GroupSignal.decode(bytes, now: Int64(now)) else { return .noData }
                guard decoded.action != .invite || peers(key).contains(peer) else { return .noData }
                signal = decoded
                id = decoded.id.uuidString
            } else {
                guard peers(key).contains(peer), let notice = try? channel.parseTap(bytes, now: now) else { return .noData }
                signal = nil
                id = notice.id.uuidString
            }
            let history = "peer.received." + Data(SHA256.hash(data: Data(route.utf8))).pushBase64
            let ids = defaults.stringArray(forKey: history) ?? []
            guard !ids.contains(id) else { return .noData }
            let effect: GroupEffect?
            if let signal {
                guard let update = applyGroup(signal, peer: peer, key: key) else { return .noData }
                effect = update
            } else {
                effect = nil
            }
            defaults.set(Array((ids + [id]).suffix(256)), forKey: history)
            if let effect { await sendReplies(effect, key: key) }
            guard !systemAlert, UIApplication.shared.applicationState == .background else { return .newData }
            if signal?.action.isMedia == true,
               defaults.stringArray(forKey: "media.seen." + route)?.contains(id) == true { return .newData }

            let label = contacts().names[peer] ?? "A paired phone"
            let content = UNMutableNotificationContent()
            if let effect {
                guard let body = effect.notificationBody(peerLabel: label) else { return .newData }
                content.title = effect.entry.title.isEmpty ? "Flashpaper" : effect.entry.title
                content.body = body
                content.threadIdentifier = effect.entry.group.uuidString
            } else {
                content.title = "Flashpaper"
                content.body = label + " sent you a tap."
            }
            content.sound = .default
            try? await UNUserNotificationCenter.current().add(.init(identifier: id, content: content, trigger: nil))
            log.info("Received authenticated peer push")
            return .newData
        }
        return .noData
    }
}
