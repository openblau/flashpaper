// PhonePairingSession.swift

import CloudKit
import CryptoKit
import Foundation
@preconcurrency import NearbyConnections

/// The owner advertises a group. Keep BLE active through the final receipt because
/// stopping advertising early can close an established cross-platform connection.
nonisolated enum PhonePairingWire {
    static let service = "com.joeblau.flashpaper.device.v1"
    static let android = Data("FP-Android-1".utf8)
    static let ios = Data("FP-iOS-1".utf8)
    static func supports(_ context: Data) -> Bool { context == android || context == ios }
    static func identity(_ key: Data) -> Data { Data("FPD1".utf8) + key }
    static func receipt(_ key: Data) -> Data { Data("FPA1".utf8) + key }

    static func readIdentity(_ data: Data, own: Data) -> Data? {
        guard data.count == 36, data.prefix(4) == Data("FPD1".utf8) else { return nil }
        let key = Data(data.suffix(32))
        guard key != own, key.contains(where: { $0 != 0 }) else { return nil }
        return key
    }
}

@MainActor
final class PhonePairingSession {
    enum State: Equatable {
        case searching, verify(String), exchanging, paired(known: Bool), failed(String)
    }

    /// The Nearby calls this session makes. Tests substitute them to control delivery.
    struct Link {
        var send: @MainActor (Data, EndpointID, @escaping @Sendable (Error?) -> Void) -> Void
        var disconnect: @MainActor (EndpointID) -> Void
    }

    private let manager = ConnectionManager(serviceID: PhonePairingWire.service, strategy: .pointToPoint, queue: .main)
    private let group: UUID?
    private var advertising: Bool { group != nil }
    private(set) var offer: PhoneMembership?
    private lazy var host = Advertiser(connectionManager: manager)
    private lazy var browser = Discoverer(connectionManager: manager)
    private let mediums: Set<Medium> = [.ble, .wifiLAN]
    private let update: (State) -> Void
    private let defaults: UserDefaults
    private let push: PeerPush
    private var link: Link?
    private var verification: ((Bool) -> Void)?
    private var endpoint: EndpointID?
    private var ownKey: Data?
    private var confirmed = false
    private var connected = false
    private var finished = false
    private(set) var peerKey: Data?
    private var known: Bool?
    var pendingEntry: String?
    /// A newly created invitation row that this session must discard if pairing aborts or times out (F091, F092).
    private(set) var provisionalOffer: PhoneMembership?
    private var receivedReceipt = false
    private var incomingOffer: Data?
    private var completing = false
    private var task: Task<Void, Never>?

    init(group: UUID? = nil, defaults: UserDefaults = .standard, push: PeerPush = .shared, link: Link? = nil,
         update: @escaping (State) -> Void) {
        self.group = group
        self.defaults = defaults
        self.push = push
        self.link = link
        self.update = update
    }

    /// Test seam: the endpoint and local key that `start()` and discovery normally provide.
    func attach(endpoint: EndpointID, ownKey: Data) {
        self.endpoint = endpoint
        self.ownKey = ownKey
    }

    static func finishAfterReceipt(
        send: (@MainActor @escaping () -> Void) -> Void,
        completion: @MainActor @escaping () -> Void
    ) {
        send(completion)
    }

    // Unlike the delegates, Nearby completion handlers run on its internal worker threads.
    // @Sendable avoids inheriting this type's MainActor isolation on entry.
    func start() {
        update(.searching)
        manager.delegate = self
        task = Task { [weak self] in
            let key = await CKContainer.flashpaper.localEncryptionKey()?.publicKey.rawRepresentation
            guard let self, !Task.isCancelled else { return }
            guard let key else {
                fail("Unlock your account to load your encryption key, then try again.")
                return
            }
            ownKey = key
            let completion: @Sendable (Error?) -> Void = { [weak self] error in
                if error != nil { Task { @MainActor in self?.fail() } }
            }
            if advertising {
                host.delegate = self
                host.startAdvertising(using: PhonePairingWire.ios, mediums: mediums, completionHandler: completion)
            } else {
                browser.delegate = self
                browser.startDiscovery(mediums: mediums, completionHandler: completion)
            }
        }
    }

    func confirm() {
        guard !finished, let verification else { return }
        self.verification = nil
        confirmed = true
        update(.exchanging)
        verification(true)
    }

    func stop() {
        finished = true
        completing = false
        if let pendingEntry {
            defaults.removeObject(forKey: pendingEntry)
            self.pendingEntry = nil
        }
        if let provisionalOffer {
            push.discardProvisional(provisionalOffer)
            self.provisionalOffer = nil
        }
        task?.cancel()
        verification?(false)
        verification = nil
        manager.delegate = nil
        if advertising {
            host.delegate = nil
            host.stopAdvertising()
        } else {
            browser.delegate = nil
            browser.stopDiscovery()
        }
        if let endpoint {
            if let link { link.disconnect(endpoint) } else { manager.disconnect(from: endpoint) }
        }
        endpoint = nil
    }

    private func fail(_ message: String = "Check Bluetooth, Wi-Fi and local network access on both phones and try again.") {
        guard !finished else { return }
        stop()
        update(.failed(message))
    }

    private func send(_ data: Data, to endpoint: EndpointID, completion: (@MainActor @Sendable () -> Void)? = nil) {
        let done: @Sendable (Error?) -> Void = { [weak self] error in
            Task { @MainActor in
                guard let self, !self.finished else { return }
                if error != nil { self.fail() } else { completion?() }
            }
        }
        if let link { link.send(data, endpoint, done) } else { _ = manager.send(data, to: [endpoint], completionHandler: done) }
    }

    private func completeIfReady() {
        guard let known, receivedReceipt, !finished, !completing, let ownKey, let peerKey else { return }
        let entry = "pairedPhones." + ownKey.base64EncodedString() + "." + peerKey.base64EncodedString()
        if !advertising {
            // Persist pairing only after the full verified receipt + offer exchange succeeds.
            defaults.set(true, forKey: entry)
            if !known { pendingEntry = entry }
            guard let incomingOffer, let received = try? push.receiveOfferResult(incomingOffer, peer: peerKey) else {
                if !known {
                    defaults.removeObject(forKey: entry)
                    pendingEntry = nil
                }
                return fail("Couldn’t read the invitation. Check both apps are up to date and try again.")
            }
            offer = received.membership
            if received.newlyCreated { provisionalOffer = received.membership }
            // Only acknowledge after the invitation is available in My Groups. Stay connected
            // until Nearby reports that the final receipt was handed off successfully.
            guard let endpoint else { return fail() }
            completing = true
            Self.finishAfterReceipt { [weak self] done in
                self?.send(PhonePairingWire.receipt(peerKey), to: endpoint, completion: done)
            } completion: { [weak self] in
                self?.finish(known: known)
            }
            return
        }
        finish(known: known)
    }

    private func finish(known: Bool) {
        guard !finished else { return }
        pendingEntry = nil
        provisionalOffer = nil
        task?.cancel()
        completing = false
        finished = true
        push.refresh()
        update(.paired(known: known))
    }
}

// Nearby calls these delegates on the main queue supplied to ConnectionManager.
extension PhonePairingSession: @preconcurrency DiscovererDelegate, @preconcurrency AdvertiserDelegate, @preconcurrency ConnectionManagerDelegate {
    func advertiser(_ advertiser: Advertiser, didReceiveConnectionRequestFrom id: EndpointID,
                    with context: Data, connectionRequestHandler: @escaping (Bool) -> Void) {
        guard advertising, !finished, endpoint == nil, PhonePairingWire.supports(context) else {
            connectionRequestHandler(false)
            return
        }
        endpoint = id
        beginTimeout()
        // Advance only to the code comparison. The separate verification handler
        // remains pending until the person explicitly confirms a match.
        connectionRequestHandler(true)
    }

    func discoverer(_ discoverer: Discoverer, didFind id: EndpointID, with context: Data) {
        guard !advertising, !finished, endpoint == nil, PhonePairingWire.supports(context) else { return }
        endpoint = id
        discoverer.requestConnection(to: id, using: PhonePairingWire.ios, mediums: mediums) { @Sendable [weak self] error in
            if error != nil { Task { @MainActor in self?.fail() } }
        }
        beginTimeout()
    }

    private func beginTimeout() {
        task = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(60)) } catch { return }
            self?.fail()
        }
    }

    func discoverer(_: Discoverer, didLose _: EndpointID) {}

    func connectionManager(_: ConnectionManager, didReceive code: String, from id: EndpointID,
                           verificationHandler: @escaping (Bool) -> Void) {
        guard !finished, !confirmed, verification == nil, id == endpoint, !code.isEmpty else {
            verificationHandler(false)
            return
        }
        verification = verificationHandler
        update(.verify(code))
    }

    func connectionManager(_: ConnectionManager, didChangeTo state: ConnectionState, for id: EndpointID) {
        guard !finished, endpoint == id else { return }
        switch state {
        case .connecting: break
        case .connected:
            guard confirmed, let ownKey else { return fail() }
            connected = true
            send(PhonePairingWire.identity(ownKey), to: id)
        case .rejected, .disconnected:
            // The advertiser finishes and may disconnect as soon as it holds the final receipt,
            // which can be before Nearby reports the send complete here. The send completion
            // (or its error, or the timeout) decides the outcome instead.
            if completing { return }
            fail()
        @unknown default: fail()
        }
    }

    func connectionManager(_: ConnectionManager, didReceive data: Data, withID _: PayloadID, from id: EndpointID) {
        guard connected, confirmed, !finished, endpoint == id, let ownKey else { return }
        if data.starts(with: PhonePairingWire.receipt(ownKey)) {
            guard !receivedReceipt, advertising ? data.count == 36 : (90...199).contains(data.count) else { return fail() }
            incomingOffer = Data(data.dropFirst(36))
            receivedReceipt = true
        } else {
            guard known == nil, let key = PhonePairingWire.readIdentity(data, own: ownKey) else { return fail() }
            let entry = "pairedPhones." + ownKey.base64EncodedString() + "." + key.base64EncodedString()
            peerKey = key
            known = defaults.bool(forKey: entry)
            if let group {
                // Advertiser needs the peer persisted to create the offer; roll back if receipt fails.
                let wasKnown = known == true
                if !wasKnown { pendingEntry = entry }
                defaults.set(true, forKey: entry)
                var receipt = PhonePairingWire.receipt(key)
                do {
                    let created = try push.makeOfferResult(group: group, peer: key)
                    if created.newlyCreated { provisionalOffer = created.membership }
                    receipt.append(try created.membership.signal(.invite).encode())
                } catch {
                    if let provisionalOffer {
                        push.discardProvisional(provisionalOffer)
                        self.provisionalOffer = nil
                    }
                    if !wasKnown {
                        defaults.removeObject(forKey: entry)
                        pendingEntry = nil
                    }
                    return fail("Couldn’t share this group. Check that you own it and try again.")
                }
                send(receipt, to: id)
            }
        }
        completeIfReady()
    }

    func connectionManager(_: ConnectionManager, didReceive _: InputStream, withID _: PayloadID,
                           from _: EndpointID, cancellationToken token: CancellationToken) {
        token.cancel()
    }

    func connectionManager(_: ConnectionManager, didStartReceivingResourceWithID _: PayloadID,
                           from _: EndpointID, at _: URL, withName _: String, cancellationToken token: CancellationToken) {
        token.cancel()
    }

    func connectionManager(_: ConnectionManager, didReceiveTransferUpdate update: TransferUpdate,
                           from id: EndpointID, forPayload _: PayloadID) {
        guard id == endpoint else { return }
        if case .failure = update { fail() }
        if case .canceled = update { fail() }
    }
}
