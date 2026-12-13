// ProximityPairingSession.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import Foundation
@preconcurrency import MultipeerConnectivity
import NearbyInteraction
import os
import Synchronization
import UIKit

nonisolated enum PairingRole: Equatable, Sendable {
    case join
    case host
}

nonisolated enum PairingJoinResult: Codable, Equatable, Sendable {
    case joined
    case alreadyMember
    case failed(String)
}

nonisolated enum PairingWireMessage: Codable, Equatable, Sendable {
    case discoveryToken(tokenData: Data, displayName: String)
    case uwbUnavailable(displayName: String)
    case tapDetected
    case groupInvite(shareURL: URL, groupName: String, hostName: String, containerIdentifier: String)
    case joinResult(displayName: String, outcome: PairingJoinResult)
}

nonisolated struct ProximityReading: Equatable, Sendable {
    let distanceMeters: Float
    let closeness: CGFloat
    let didTriggerTap: Bool
}

/// Pure, deterministic proximity state machine translating UWB distance samples into
/// continuous closeness (0...1) and a debounced phone-to-phone tap trigger.
nonisolated struct ProximityTapDetector: Sendable {
    static let nearRangeMeters: Float = 0.65
    static let tapThresholdMeters: Float = 0.18
    static let instantTapMeters: Float = 0.13
    static let maxConsecutiveGap: TimeInterval = 1.2
    static let requiredConsecutiveReadings: Int = 2

    private(set) var hasTriggered = false
    private var consecutiveNearCount = 0
    private var lastNearTimestamp: Date?

    mutating func record(distance: Float, at timestamp: Date = Date()) -> ProximityReading {
        guard distance.isFinite, distance > 0 else {
            return ProximityReading(distanceMeters: 0, closeness: 0, didTriggerTap: false)
        }

        let span = max(0.01, Self.nearRangeMeters - Self.tapThresholdMeters)
        let rawCloseness = (Self.nearRangeMeters - distance) / span
        let closeness = CGFloat(min(max(rawCloseness, 0), 1))

        guard !hasTriggered else {
            return ProximityReading(distanceMeters: distance, closeness: closeness, didTriggerTap: false)
        }

        if distance <= Self.instantTapMeters {
            hasTriggered = true
            consecutiveNearCount = Self.requiredConsecutiveReadings
            lastNearTimestamp = timestamp
            return ProximityReading(distanceMeters: distance, closeness: 1.0, didTriggerTap: true)
        }

        if distance <= Self.tapThresholdMeters {
            if let last = lastNearTimestamp, timestamp.timeIntervalSince(last) <= Self.maxConsecutiveGap {
                consecutiveNearCount += 1
            } else {
                consecutiveNearCount = 1
            }
            lastNearTimestamp = timestamp

            if consecutiveNearCount >= Self.requiredConsecutiveReadings {
                hasTriggered = true
                return ProximityReading(distanceMeters: distance, closeness: 1.0, didTriggerTap: true)
            }
        } else {
            consecutiveNearCount = 0
            lastNearTimestamp = nil
        }

        return ProximityReading(distanceMeters: distance, closeness: closeness, didTriggerTap: false)
    }

    mutating func reset() {
        hasTriggered = false
        consecutiveNearCount = 0
        lastNearTimestamp = nil
    }
}

nonisolated struct PairingPeerSummary: Equatable, Sendable {
    let peerKey: String
    let displayName: String
    let distanceMeters: Float?
    let closeness: CGFloat
    let uwbAvailable: Bool
}

nonisolated struct PairedMemberEvent: Equatable, Sendable {
    let displayName: String
    let outcome: PairingJoinResult
    let timestamp: Date
}

nonisolated enum PairingState: Equatable, Sendable {
    case idle
    case preparingShare(groupName: String)
    case searching(role: PairingRole, groupName: String?)
    case peerDiscovered(role: PairingRole, peerName: String, groupName: String?)
    case connected(role: PairingRole, peer: PairingPeerSummary, groupName: String?)
    case sendingInvite(peerName: String, groupName: String)
    case acceptingInvite(groupName: String, hostName: String)
    case joined(groupName: String, hostName: String, alreadyMember: Bool)
    case error(String)
}

// MARK: - Encrypted Multipeer Transport

nonisolated private final class MultipeerTransport: NSObject, @unchecked Sendable {
    static let serviceType = "flashpaper-pair"

    private let localPeerID: MCPeerID
    private let session: MCSession
    private var advertiser: MCNearbyServiceAdvertiser?
    private var browser: MCNearbyServiceBrowser?

    private let peersByKey = Mutex<[String: MCPeerID]>([:])
    private let invitedKeys = Mutex<Set<String>>([])

    var onFoundHost: (@Sendable (_ peerKey: String, _ hostName: String?, _ groupName: String?) -> Void)?
    var onPeerConnected: (@Sendable (_ peerKey: String) -> Void)?
    var onPeerDisconnected: (@Sendable (_ peerKey: String) -> Void)?
    var onReceiveMessage: (@Sendable (_ message: PairingWireMessage, _ peerKey: String) -> Void)?
    var onTransportError: (@Sendable (_ message: String) -> Void)?

    override init() {
        // Unique short ASCII peer name avoids MultipeerConnectivity's stale peer-ID reconnect cache.
        let suffix = UUID().uuidString.prefix(8)
        let peerID = MCPeerID(displayName: "TS-\(suffix)")
        localPeerID = peerID
        session = MCSession(peer: peerID, securityIdentity: nil, encryptionPreference: .required)
        super.init()
        session.delegate = self
    }

    func startAdvertising(hostName: String, groupName: String) {
        stopDiscovery()
        let info: [String: String] = [
            "h": String(hostName.prefix(40)),
            "g": String(groupName.prefix(40)),
        ]
        let adv = MCNearbyServiceAdvertiser(peer: localPeerID, discoveryInfo: info, serviceType: Self.serviceType)
        adv.delegate = self
        advertiser = adv
        adv.startAdvertisingPeer()
    }

    func startBrowsing() {
        stopDiscovery()
        let br = MCNearbyServiceBrowser(peer: localPeerID, serviceType: Self.serviceType)
        br.delegate = self
        browser = br
        br.startBrowsingForPeers()
    }

    func send(_ message: PairingWireMessage, to peerKey: String) {
        guard let peer = peersByKey.withLock({ $0[peerKey] }) else { return }
        do {
            let data = try JSONEncoder().encode(message)
            try session.send(data, toPeers: [peer], with: .reliable)
        } catch {
            AppLogger.pairing.error("Failed sending pairing message to \(peerKey, privacy: .public): \(error.localizedDescription, privacy: .public)")
        }
    }

    func stop() {
        stopDiscovery()
        session.disconnect()
        peersByKey.withLock { $0.removeAll() }
        invitedKeys.withLock { $0.removeAll() }
    }

    private func stopDiscovery() {
        advertiser?.stopAdvertisingPeer()
        advertiser?.delegate = nil
        advertiser = nil

        browser?.stopBrowsingForPeers()
        browser?.delegate = nil
        browser = nil
    }
}

nonisolated extension MultipeerTransport: MCSessionDelegate {
    func session(_: MCSession, peer peerID: MCPeerID, didChange state: MCSessionState) {
        let key = peerID.displayName
        switch state {
        case .connected:
            peersByKey.withLock { $0[key] = peerID }
            onPeerConnected?(key)
        case .notConnected:
            _ = peersByKey.withLock { $0.removeValue(forKey: key) }
            _ = invitedKeys.withLock { $0.remove(key) }
            onPeerDisconnected?(key)
        case .connecting:
            peersByKey.withLock { $0[key] = peerID }
        @unknown default:
            break
        }
    }

    func session(_: MCSession, didReceive data: Data, fromPeer peerID: MCPeerID) {
        do {
            let message = try JSONDecoder().decode(PairingWireMessage.self, from: data)
            onReceiveMessage?(message, peerID.displayName)
        } catch {
            AppLogger.pairing.error("Failed decoding pairing wire message: \(error.localizedDescription, privacy: .public)")
        }
    }

    func session(_: MCSession, didReceive _: InputStream, withName _: String, fromPeer _: MCPeerID) {}
    func session(_: MCSession, didStartReceivingResourceWithName _: String, fromPeer _: MCPeerID, with _: Progress) {}
    func session(_: MCSession, didFinishReceivingResourceWithName _: String, fromPeer _: MCPeerID, at _: URL?, withError _: Error?) {}
}

nonisolated extension MultipeerTransport: MCNearbyServiceAdvertiserDelegate {
    func advertiser(_: MCNearbyServiceAdvertiser,
                    didReceiveInvitationFromPeer peerID: MCPeerID,
                    withContext _: Data?,
                    invitationHandler: @escaping (Bool, MCSession?) -> Void) {
        peersByKey.withLock { $0[peerID.displayName] = peerID }
        // Accept encrypted transport connection immediately; group share URL is only sent on UWB tap or explicit confirmation.
        invitationHandler(true, session)
    }

    func advertiser(_: MCNearbyServiceAdvertiser, didNotStartAdvertisingPeer error: Error) {
        AppLogger.pairing.error("Failed starting pairing advertiser: \(error.localizedDescription, privacy: .public)")
        onTransportError?("Could not advertise nearby pairing: \(error.localizedDescription)")
    }
}

nonisolated extension MultipeerTransport: MCNearbyServiceBrowserDelegate {
    func browser(_ browser: MCNearbyServiceBrowser, foundPeer peerID: MCPeerID, withDiscoveryInfo info: [String: String]?) {
        let key = peerID.displayName
        let shouldInvite = invitedKeys.withLock { set in
            set.insert(key).inserted
        }
        peersByKey.withLock { $0[key] = peerID }
        onFoundHost?(key, info?["h"], info?["g"])
        if shouldInvite {
            browser.invitePeer(peerID, to: session, withContext: nil, timeout: 15)
        }
    }

    func browser(_: MCNearbyServiceBrowser, lostPeer peerID: MCPeerID) {
        _ = invitedKeys.withLock { $0.remove(peerID.displayName) }
    }

    func browser(_: MCNearbyServiceBrowser, didNotStartBrowsingForPeers error: Error) {
        AppLogger.pairing.error("Failed starting pairing browser: \(error.localizedDescription, privacy: .public)")
        onTransportError?("Could not search for nearby iPhones: \(error.localizedDescription)")
    }
}

// MARK: - Pairing Coordinator

@MainActor
final class ProximityPairingCoordinator: NSObject {
    let stateSubject = CurrentValueSubject<PairingState, Never>(.idle)
    let pairedMembersSubject = CurrentValueSubject<[PairedMemberEvent], Never>([])

    private(set) var role: PairingRole = .join
    private var activeGroupName: String?
    private var activeShareURL: URL?

    private var transport: MultipeerTransport?
    private var prepareTask: Task<Void, Never>?
    private var acceptTask: Task<Void, Never>?

    // Per-peer UWB and display state (supports hosting multiple friends sequentially in one session).
    private var niSessionsByPeer = [String: NISession]()
    private var peerKeyBySessionID = [ObjectIdentifier: String]()
    private var peerTokensByPeer = [String: NIDiscoveryToken]()
    private var detectorsByPeer = [String: ProximityTapDetector]()
    private var peerNames = [String: String]()
    private var peerGroups = [String: String]()
    private var peerUWBAvailable = [String: Bool]()
    private var peerDistances = [String: Float]()
    private var peerCloseness = [String: CGFloat]()
    private var sentInvitePeers = Set<String>()
    private var primaryConnectedPeerKey: String?

    private var localDisplayName: String {
        if let saved = UserDefaults.standard.string(forKey: Constant.currentUserName),
           !saved.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return saved
        }
        let device = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return device.isEmpty ? "Flashpaper User" : device
    }

    var currentConnectedPeerKey: String? {
        primaryConnectedPeerKey
    }

    func startHosting(group: CKRecord) {
        stop()
        role = .host
        let groupName = (group[GroupKey.name] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Flashpaper Group"
        activeGroupName = groupName
        stateSubject.send(.preparingShare(groupName: groupName))

        prepareTask = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                await CKContainer.flashpaper.bootstrapKeys()
                let shareURL = try await CKContainer.flashpaper.ensureShareURL(for: group)
                guard !Task.isCancelled else { return }
                self.activeShareURL = shareURL

                let transport = self.makeTransport()
                self.transport = transport
                transport.startAdvertising(hostName: self.localDisplayName, groupName: groupName)
                self.stateSubject.send(.searching(role: .host, groupName: groupName))
            } catch {
                guard !Task.isCancelled else { return }
                AppLogger.pairing.error("Failed preparing share URL for pairing: \(error.localizedDescription, privacy: .public)")
                self.stateSubject.send(.error(error.localizedDescription))
            }
        }
    }

    func startJoining() {
        stop()
        role = .join
        activeGroupName = nil
        activeShareURL = nil

        let transport = makeTransport()
        self.transport = transport
        transport.startBrowsing()
        stateSubject.send(.searching(role: .join, groupName: nil))
    }

    /// Manual fallback when UWB is unavailable, denied, or the user prefers tapping a button instead of touching phones.
    func sendInviteManually(to peerKey: String? = nil) {
        guard role == .host else { return }
        let targetKey = peerKey ?? primaryConnectedPeerKey
        guard let targetKey else { return }
        deliverInvite(to: targetKey)
    }

    func stop() {
        prepareTask?.cancel()
        prepareTask = nil
        acceptTask?.cancel()
        acceptTask = nil

        transport?.stop()
        transport = nil

        for session in niSessionsByPeer.values {
            session.delegate = nil
            session.invalidate()
        }
        niSessionsByPeer.removeAll()
        peerKeyBySessionID.removeAll()
        peerTokensByPeer.removeAll()
        detectorsByPeer.removeAll()
        peerNames.removeAll()
        peerGroups.removeAll()
        peerUWBAvailable.removeAll()
        peerDistances.removeAll()
        peerCloseness.removeAll()
        sentInvitePeers.removeAll()
        primaryConnectedPeerKey = nil
        activeShareURL = nil
        activeGroupName = nil
        stateSubject.send(.idle)
    }

    // MARK: - Transport Wiring

    private func makeTransport() -> MultipeerTransport {
        let transport = MultipeerTransport()

        transport.onFoundHost = { [weak self] peerKey, hostName, groupName in
            Task { @MainActor [weak self] in
                guard let self, self.transport === transport else { return }
                if let hostName, !hostName.isEmpty {
                    self.peerNames[peerKey] = hostName
                }
                if let groupName, !groupName.isEmpty {
                    self.peerGroups[peerKey] = groupName
                }
                if case .searching = self.stateSubject.value {
                    self.stateSubject.send(.peerDiscovered(
                        role: self.role,
                        peerName: hostName ?? "Nearby iPhone",
                        groupName: groupName
                    ))
                }
            }
        }

        transport.onPeerConnected = { [weak self] peerKey in
            Task { @MainActor [weak self] in
                guard let self, self.transport === transport else { return }
                self.handlePeerConnected(peerKey)
            }
        }

        transport.onPeerDisconnected = { [weak self] peerKey in
            Task { @MainActor [weak self] in
                guard let self, self.transport === transport else { return }
                self.handlePeerDisconnected(peerKey)
            }
        }

        transport.onReceiveMessage = { [weak self] message, peerKey in
            Task { @MainActor [weak self] in
                guard let self, self.transport === transport else { return }
                self.handleMessage(message, from: peerKey)
            }
        }

        transport.onTransportError = { [weak self] errorMessage in
            Task { @MainActor [weak self] in
                guard let self, self.transport === transport else { return }
                self.stateSubject.send(.error(errorMessage))
            }
        }

        return transport
    }

    private func handlePeerConnected(_ peerKey: String) {
        primaryConnectedPeerKey = peerKey
        detectorsByPeer[peerKey] = ProximityTapDetector()

        let supportsUWB = NISession.deviceCapabilities.supportsPreciseDistanceMeasurement
        peerUWBAvailable[peerKey] = supportsUWB

        if supportsUWB {
            let niSession = NISession()
            niSession.delegate = self
            niSession.delegateQueue = .main
            niSessionsByPeer[peerKey] = niSession
            peerKeyBySessionID[ObjectIdentifier(niSession)] = peerKey

            if let token = niSession.discoveryToken,
               let tokenData = try? NSKeyedArchiver.archivedData(withRootObject: token, requiringSecureCoding: true) {
                transport?.send(.discoveryToken(tokenData: tokenData, displayName: localDisplayName), to: peerKey)
            } else {
                peerUWBAvailable[peerKey] = false
                transport?.send(.uwbUnavailable(displayName: localDisplayName), to: peerKey)
            }
        } else {
            transport?.send(.uwbUnavailable(displayName: localDisplayName), to: peerKey)
        }

        emitConnectedState(for: peerKey)
    }

    private func handlePeerDisconnected(_ peerKey: String) {
        if let niSession = niSessionsByPeer.removeValue(forKey: peerKey) {
            peerKeyBySessionID.removeValue(forKey: ObjectIdentifier(niSession))
            niSession.delegate = nil
            niSession.invalidate()
        }
        peerTokensByPeer.removeValue(forKey: peerKey)
        detectorsByPeer.removeValue(forKey: peerKey)
        peerDistances.removeValue(forKey: peerKey)
        peerCloseness.removeValue(forKey: peerKey)
        peerUWBAvailable.removeValue(forKey: peerKey)

        if primaryConnectedPeerKey == peerKey {
            primaryConnectedPeerKey = niSessionsByPeer.keys.first
        }

        switch stateSubject.value {
        case .joined, .acceptingInvite, .idle:
            break
        default:
            if let remainingPeer = primaryConnectedPeerKey {
                emitConnectedState(for: remainingPeer)
            } else {
                stateSubject.send(.searching(role: role, groupName: activeGroupName))
            }
        }
    }

    private func handleMessage(_ message: PairingWireMessage, from peerKey: String) {
        switch message {
        case let .discoveryToken(tokenData, displayName):
            if !displayName.isEmpty {
                peerNames[peerKey] = displayName
            }
            guard let peerToken = try? NSKeyedUnarchiver.unarchivedObject(ofClass: NIDiscoveryToken.self, from: tokenData),
                  let niSession = niSessionsByPeer[peerKey] else {
                peerUWBAvailable[peerKey] = false
                emitConnectedState(for: peerKey)
                return
            }
            peerTokensByPeer[peerKey] = peerToken
            let config = NINearbyPeerConfiguration(peerToken: peerToken)
            niSession.run(config)
            emitConnectedState(for: peerKey)

        case let .uwbUnavailable(displayName):
            if !displayName.isEmpty {
                peerNames[peerKey] = displayName
            }
            peerUWBAvailable[peerKey] = false
            emitConnectedState(for: peerKey)

        case .tapDetected:
            guard role == .host else { return }
            // Peer's UWB detected a tap; accept if our UWB also confirms close proximity (< 0.35m) or UWB isn't available locally.
            let localDistance = peerDistances[peerKey]
            let localUWB = peerUWBAvailable[peerKey] ?? false
            if !localUWB || (localDistance ?? 1.0) <= 0.35 {
                deliverInvite(to: peerKey)
            }

        case let .groupInvite(shareURL, groupName, hostName, containerIdentifier):
            guard role == .join else { return }
            acceptIncomingInvite(
                shareURL: shareURL,
                groupName: groupName,
                hostName: hostName,
                containerIdentifier: containerIdentifier,
                from: peerKey
            )

        case let .joinResult(displayName, outcome):
            guard role == .host else { return }
            let event = PairedMemberEvent(displayName: displayName, outcome: outcome, timestamp: Date())
            var members = pairedMembersSubject.value
            members.insert(event, at: 0)
            pairedMembersSubject.send(members)

            if case .joined = outcome {
                Task {
                    await CKContainer.flashpaper.fetchAllGroups()
                    await CKContainer.flashpaper.fetchAllFriendsWithApp()
                }
            }
            // Return to ready/searching so Host can immediately tap another friend's phone too.
            if let groupName = activeGroupName {
                stateSubject.send(.searching(role: .host, groupName: groupName))
            }
        }
    }

    private func deliverInvite(to peerKey: String) {
        guard role == .host,
              !sentInvitePeers.contains(peerKey),
              let shareURL = activeShareURL,
              let groupName = activeGroupName else {
            return
        }
        sentInvitePeers.insert(peerKey)
        let peerName = peerNames[peerKey] ?? "Friend"
        stateSubject.send(.sendingInvite(peerName: peerName, groupName: groupName))

        transport?.send(
            .groupInvite(
                shareURL: shareURL,
                groupName: groupName,
                hostName: localDisplayName,
                containerIdentifier: CKContainer.flashpaperContainerIdentifier
            ),
            to: peerKey
        )
    }

    private func acceptIncomingInvite(shareURL: URL,
                                      groupName: String,
                                      hostName: String,
                                      containerIdentifier: String,
                                      from peerKey: String) {
        acceptTask?.cancel()
        stateSubject.send(.acceptingInvite(groupName: groupName, hostName: hostName))

        acceptTask = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                let outcome = try await CKContainer.flashpaper.acceptGroupShare(
                    from: shareURL,
                    expectedContainerIdentifier: containerIdentifier
                )
                guard !Task.isCancelled else { return }

                switch outcome {
                case let .joined(resolvedName):
                    let finalName = resolvedName ?? groupName
                    self.transport?.send(.joinResult(displayName: self.localDisplayName, outcome: .joined), to: peerKey)
                    self.stateSubject.send(.joined(groupName: finalName, hostName: hostName, alreadyMember: false))
                case let .alreadyMember(resolvedName):
                    let finalName = resolvedName ?? groupName
                    self.transport?.send(.joinResult(displayName: self.localDisplayName, outcome: .alreadyMember), to: peerKey)
                    self.stateSubject.send(.joined(groupName: finalName, hostName: hostName, alreadyMember: true))
                }
            } catch {
                guard !Task.isCancelled else { return }
                AppLogger.pairing.error("Failed accepting paired group share: \(error.localizedDescription, privacy: .public)")
                self.transport?.send(.joinResult(displayName: self.localDisplayName, outcome: .failed(error.localizedDescription)), to: peerKey)
                self.stateSubject.send(.error(error.localizedDescription))
            }
        }
    }

    private func emitConnectedState(for peerKey: String) {
        switch stateSubject.value {
        case .sendingInvite, .acceptingInvite, .joined:
            return
        default:
            break
        }

        let summary = PairingPeerSummary(
            peerKey: peerKey,
            displayName: peerNames[peerKey] ?? "Nearby iPhone",
            distanceMeters: peerDistances[peerKey],
            closeness: peerCloseness[peerKey] ?? 0,
            uwbAvailable: peerUWBAvailable[peerKey] ?? false
        )
        let groupName = activeGroupName ?? peerGroups[peerKey]
        stateSubject.send(.connected(role: role, peer: summary, groupName: groupName))
    }
}

// MARK: - NISessionDelegate

extension ProximityPairingCoordinator: NISessionDelegate {
    nonisolated func session(_ session: NISession, didUpdate nearbyObjects: [NINearbyObject]) {
        let sessionID = ObjectIdentifier(session)
        let closestDistance = nearbyObjects.compactMap(\.distance).min()
        Task { @MainActor [weak self] in
            guard let self,
                  let peerKey = self.peerKeyBySessionID[sessionID],
                  let distance = closestDistance else {
                return
            }

            var detector = self.detectorsByPeer[peerKey] ?? ProximityTapDetector()
            let reading = detector.record(distance: distance)
            self.detectorsByPeer[peerKey] = detector

            self.peerDistances[peerKey] = reading.distanceMeters
            self.peerCloseness[peerKey] = reading.closeness
            self.primaryConnectedPeerKey = peerKey
            self.emitConnectedState(for: peerKey)

            if reading.didTriggerTap {
                switch self.role {
                case .host:
                    self.deliverInvite(to: peerKey)
                case .join:
                    self.transport?.send(.tapDetected, to: peerKey)
                }
            }
        }
    }

    nonisolated func session(_ session: NISession, didRemove nearbyObjects: [NINearbyObject], reason: NINearbyObject.RemovalReason) {
        let sessionID = ObjectIdentifier(session)
        Task { @MainActor [weak self] in
            guard let self, let peerKey = self.peerKeyBySessionID[sessionID] else { return }
            if reason == .peerEnded {
                self.peerDistances.removeValue(forKey: peerKey)
                self.peerCloseness[peerKey] = 0
                self.emitConnectedState(for: peerKey)
            }
        }
    }

    nonisolated func sessionWasSuspended(_ session: NISession) {
        let sessionID = ObjectIdentifier(session)
        Task { @MainActor [weak self] in
            guard let self, let peerKey = self.peerKeyBySessionID[sessionID] else { return }
            AppLogger.pairing.notice("NearbyInteraction suspended for peer \(peerKey, privacy: .public)")
        }
    }

    nonisolated func sessionSuspensionEnded(_ session: NISession) {
        let sessionID = ObjectIdentifier(session)
        Task { @MainActor [weak self] in
            guard let self,
                  let peerKey = self.peerKeyBySessionID[sessionID],
                  let peerToken = self.peerTokensByPeer[peerKey],
                  let niSession = self.niSessionsByPeer[peerKey] else {
                return
            }
            niSession.run(NINearbyPeerConfiguration(peerToken: peerToken))
        }
    }

    nonisolated func session(_ session: NISession, didInvalidateWith error: Error) {
        let sessionID = ObjectIdentifier(session)
        let message = error.localizedDescription
        Task { @MainActor [weak self] in
            guard let self, let peerKey = self.peerKeyBySessionID.removeValue(forKey: sessionID) else { return }
            self.niSessionsByPeer.removeValue(forKey: peerKey)
            self.peerUWBAvailable[peerKey] = false
            AppLogger.pairing.notice("NearbyInteraction invalidated (falling back to manual send): \(message, privacy: .public)")
            self.emitConnectedState(for: peerKey)
        }
    }
}
