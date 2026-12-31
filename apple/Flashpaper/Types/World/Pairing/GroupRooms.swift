// GroupRooms.swift

import CloudKit
import CryptoKit
import FirebaseAppCheck
import Foundation
import os.log
import UIKit

/// Lets the phones of a group find and reach each other without the owner's phone.
/// See `google/docs/group-rooms.md`. Every room request may fail: the owner's phone then
/// confirms joins and forwards flashes as it did before rooms existed.
@MainActor
final class GroupRooms {
    typealias Transport = @MainActor (RoomRequest) async throws -> RoomReply?

    struct Key: Codable, Equatable {
        let epoch: UInt32
        let value: Data
    }

    struct Inbox: Codable, Equatable {
        let epoch: UInt32
        let route: String
        let credential: String
    }

    struct Issue: Codable, Equatable {
        let epoch: UInt32
        let at: Int64
    }

    struct State: Codable, Equatable {
        let group: UUID
        var title: String
        /// The owner's public key when this phone opened or joined the room. Derived values depend on it.
        let owner: Data
        let isOwner: Bool
        /// This phone is in the group through iCloud, so it has no stored membership.
        let isCloud: Bool
        let room: Data
        let admin: String?
        let card: String
        let credential: String
        let generation: Int64
        var iCloudTag = GroupRoom.Card.noTag
        /// The identity that this state is stored under.
        var local: Data
        /// Newest first. The previous one still opens cards and envelopes that were on their way.
        var keys: [Key]
        var inboxes: [Inbox]
        var version = 0
        var readAt: Int64 = 0
        var cards = [String: GroupRoom.Card]()
        var ownerCard: String?
        var published: GroupRoom.Card?

        /// This phone left the room or deleted the group. The relay is told until it answers.
        var closing = false

        // The rest is only used by the owner.
        /// The relay has forgotten the room, so it has to be opened again.
        var isLost = false
        /// Cards that no key opens, with the time they appeared.
        var unreadable = [String: Int64]()
        /// Removed cards by the newest generation that was removed. They never come back as members.
        var dropped = [String: Int64]()
        var needsNewKey = false
        var issued = [String: Issue]()
        /// Invitations of links that were used in the older way and must not admit a second phone.
        var used = [String]()
        var offers = [String: Int64]()
        var cloudEpoch: UInt32?
    }

    enum Outcome { case current, gone, removed, failed }

    static let slotPrefix = "peer.room."
    private static let heldSlot = "peer.rooms.held"
    private static let cloudTagPrefix = "peer.rooms.record."
    private static let endpoint = URL(string: "https://us-central1-flashpaper-app.cloudfunctions.net/peerRoom")!
    private static let dayMS: Int64 = 86_400_000
    private static let roomLifetimeMS = 60 * dayMS

    private unowned let push: PeerPush
    private let transport: Transport?
    private var loaded = [Data: [UUID: State]]()
    private var reads = [UUID: Task<Outcome, Never>]()
    private var lastRead = [UUID: ContinuousClock.Instant]()
    private var maintaining = Set<UUID>()
    private var maintainAgain = Set<UUID>()
    private var opening = [UUID: Task<State?, Never>]()
    private var openRetry = [UUID: ContinuousClock.Instant]()
    private var cloudRetry = [UUID: ContinuousClock.Instant]()
    private var closings = [UUID: Task<Void, Never>]()
    private var refreshing: Task<Void, Never>?
    private var refreshAgain = false
    private var recentRequests = [ContinuousClock.Instant]()
    private let log = Logger(subsystem: "com.joeblau.flashpaper", category: "GroupRooms")

    var name: @MainActor () -> String = {
        ProfileName.sender(Current.cloudKitUserSubject.value?[UserAliasKey.name] as? String) ?? ProfileName.cachedSender() ?? ""
    }
    /// Groups this phone owns that have, or may get, more than one phone.
    var ownedGroups: @MainActor () -> [(group: UUID, title: String, isShared: Bool)] = {
        (Current.cloudKitGroupsSubject.value ?? []).filter { $0.recordType == .group && $0.isOwnedByCurrentUser }.compactMap { record in
            UUID(uuidString: record.recordID.recordName).map {
                ($0, normalizeGroupTitle(record[GroupKey.name] as? String), record.share != nil)
            }
        }
    }
    var saveCloudInvite: @MainActor (UUID, Data) async throws -> Void = { try await CKContainer.flashpaper.saveRoomInvite($1, for: $0) }
    /// How long a sender or a new link waits for the room before going on without it.
    var patience: Duration = .seconds(5)

    init(push: PeerPush, transport: Transport?) {
        self.push = push
        self.transport = transport
    }

    private var nowMS: Int64 { Int64(push.membershipClock().timeIntervalSince1970 * 1000) }
    private var isAvailable: Bool { transport != nil || !push.usesInjectedTransport }

    // MARK: - Requests

    private func request(_ body: RoomRequest) async throws -> RoomReply? {
        guard isAvailable else { throw PushError.unavailable }
        let now = ContinuousClock.now
        recentRequests.removeAll { now - $0 >= .seconds(60) }
        // Below the relay's 90 a minute. A room request is never worth waiting for its turn.
        guard recentRequests.count < 80 else { throw PushError.rejected(429) }
        recentRequests.append(now)
        if let transport { return try await transport(body) }
        let proof = try await AppCheck.appCheck().token(forcingRefresh: false)
        var request = URLRequest(url: Self.endpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(proof.token, forHTTPHeaderField: "X-Firebase-AppCheck")
        request.httpBody = try JSONEncoder().encode(body)
        let (data, response) = try await URLSession.shared.data(for: request)
        switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
        case 200: return try JSONDecoder().decode(RoomReply.self, from: data)
        case 204: return nil
        // The relay's own errors are empty. A page means that the function does not exist.
        case 404 where !data.isEmpty: throw PushError.rejected(503)
        case let status: throw PushError.rejected(status)
        }
    }

    /// Repeats a request once when its reply was lost. The relay treats the repetition as the same request.
    private func persistentRequest(_ body: RoomRequest) async throws -> RoomReply? {
        do { return try await request(body) } catch let error as PushError {
            guard case let .rejected(status) = error, status >= 500 else { throw error }
        } catch is CancellationError { throw CancellationError() } catch {}
        return try await request(body)
    }

    /// Returns nil when the work takes too long. It still finishes in the background.
    private func patiently<Value: Sendable>(_ work: @escaping @MainActor () async -> Value) async -> Value? {
        let limit = patience
        return await withCheckedContinuation { (continuation: CheckedContinuation<Value?, Never>) in
            var isDone = false
            func finish(_ value: Value?) {
                guard !isDone else { return }
                isDone = true
                continuation.resume(returning: value)
            }
            Task { @MainActor in await finish(work()) }
            Task { @MainActor in try? await Task.sleep(for: limit); finish(nil) }
        }
    }

    // MARK: - Stored state

    private func slot(_ state: State) -> String { Self.slotPrefix + state.local.pushBase64 + "." + state.group.uuidString }

    private func states(under local: Data) -> [UUID: State] {
        if let states = loaded[local] { return states }
        let prefix = Self.slotPrefix + local.pushBase64 + "."
        var states = [UUID: State]()
        for slot in push.defaults.dictionaryRepresentation().keys where slot.hasPrefix(prefix) {
            guard let text = push.storedCredential(for: slot)?.first,
                  let state = try? JSONDecoder().decode(State.self, from: Data(text.utf8)) else { continue }
            states[state.group] = state
        }
        loaded[local] = states
        return states
    }

    private func states() -> [State] {
        var seen = Set<UUID>()
        return push.activeIdentities().flatMap { states(under: $0.publicKey.rawRepresentation).values }
            .filter { seen.insert($0.group).inserted }
    }

    func state(_ group: UUID) -> State? {
        for key in push.activeIdentities() {
            if let state = states(under: key.publicKey.rawRepresentation)[group] { return state.closing ? nil : state }
        }
        return nil
    }

    private func save(_ state: State) {
        _ = states(under: state.local)
        loaded[state.local]?[state.group] = state
        guard let data = try? JSONEncoder().encode(state) else { return }
        try? push.saveCredential([String(decoding: data, as: UTF8.self)], for: slot(state))
    }

    private func update(_ group: UUID, room: Data, _ change: (inout State) -> Void) {
        guard var state = state(group), state.room == room else { return }
        let old = state
        change(&state)
        if state != old { save(state) }
    }

    private func forget(_ state: State) {
        loaded[state.local]?[state.group] = nil
        push.removeCredential(for: slot(state))
        lastRead[state.group] = nil
    }

    /// Forgets the room and stops deliveries to this phone's inbox.
    private func retire(_ state: State) {
        forget(state)
        for inbox in state.inboxes { Task { await push.revokeInbox(inbox.route, owner: inbox.credential) } }
        push.groupChanges.send()
    }

    /// Routes that belong to `local`, so an account change can revoke them.
    func inboxes(under local: Data) -> [Inbox] { states(under: local).values.flatMap(\.inboxes) }

    func liveInboxRoutes(under local: Data) -> Set<String> {
        Set(states(under: local).values.filter { !$0.closing }.compactMap(\.inboxes.first?.route))
    }

    func accountChanged() {
        loaded = [:]
        lastRead = [:]
        openRetry = [:]
    }

    /// A key reset ends every membership, so the rooms go with it.
    func reset(under local: Data) async {
        for state in states(under: local).values {
            forget(state)
            for inbox in state.inboxes { await push.revokeInbox(inbox.route, owner: inbox.credential) }
            _ = state.isOwner
                ? try? await request(.init(action: "close", room: state.room.pushBase64, admin: state.admin))
                : try? await request(.init(action: "leave", room: state.room.pushBase64, card: state.card, owner: state.credential))
        }
        push.defaults.removeObject(forKey: Self.heldSlot)
    }

    // MARK: - Who is here

    private func membership(_ group: UUID) -> PhoneMembership? {
        push.memberships().first { !$0.owned && $0.group == group && $0.state == .member }
    }

    private func isDropped(_ id: String, _ card: GroupRoom.Card, in state: State) -> Bool {
        state.dropped[id].map { card.generation <= $0 } ?? false
    }

    /// Edges to the other members of groups that this phone joined. The owner has its own stored rows.
    func directRows(_ group: UUID? = nil) -> [PhoneMembership] {
        let own = Set(push.activeIdentities().map(\.publicKey.rawRepresentation))
        return states().filter { !$0.isOwner && !$0.closing && (group == nil || $0.group == group) }.flatMap { state -> [PhoneMembership] in
            let row = membership(state.group)
            guard state.isCloud || row != nil else { return [] }
            return state.cards.filter { id, card in
                card.isReachable && id != state.ownerCard && card.peer != state.owner && card.peer != row?.peer
                    && !own.contains(card.peer) && !(state.isCloud && card.isCloud)
            }
            .map { _, card in PhoneMembership(direct: card.peer, group: state.group, title: row?.title ?? state.title) }
            .sorted { $0.peer.lexicographicallyPrecedes($1.peer) }
        }
    }

    /// A card names its phone's newest key, which a stored membership only learns after the key rotation.
    private func card(for peer: Data, in state: State) -> GroupRoom.Card? {
        let reachable = state.cards.filter { id, card in card.isReachable && !isDropped(id, card, in: state) }
        if let card = reachable.values.first(where: { $0.peer == peer }) { return card }
        guard let row = push.memberships().first(where: {
            $0.group == state.group && $0.owned == state.isOwner && $0.peer == peer && $0.state == .member
        }) else { return nil }
        return state.isOwner ? reachable.values.first { $0.generation == row.generation && !$0.isCloud }
            : state.ownerCard.flatMap { reachable[$0] }
    }

    /// The key that the peer knows this phone by, which is not the newest one right after a rotation.
    private func identity(for peer: Data, in state: State) -> Curve25519.KeyAgreement.PrivateKey? {
        if push.activeIdentities().contains(where: { push.deliveryPeers($0).contains(peer) }) { return push.localKey(for: peer) }
        return push.activeIdentities().first { $0.publicKey.rawRepresentation == state.published?.peer } ?? push.identity()
    }

    func reaches(_ peer: Data, group: UUID) -> Bool { state(group).flatMap { card(for: peer, in: $0) } != nil }

    func memberName(_ peer: Data) -> String? {
        states().lazy.compactMap { $0.cards.values.first { $0.peer == peer }?.name }.first { !$0.isEmpty }
    }

    func isCloudMember(_ peer: Data, group: UUID) -> Bool { state(group).flatMap { card(for: peer, in: $0) }?.isCloud == true }

    /// iCloud members that other phones reach directly.
    func reachableCloudTags(_ group: UUID) -> Set<Data> {
        Set(state(group)?.cards.values.filter { $0.isCloud && $0.isReachable }.map(\.iCloudTag) ?? [])
    }

    func reachesCloudMember(_ userRecordName: String, group: UUID, among tags: Set<Data>? = nil) -> Bool {
        guard let state = state(group) else { return false }
        return (tags ?? reachableCloudTags(group)).contains(GroupRoom.iCloudTag(userRecordName, room: state.room))
    }

    func hasUnreadRoom(_ group: UUID) -> Bool { state(group) != nil && lastRead[group] == nil }

    // MARK: - Reading

    /// Reads the room again. A read that was already running may have missed what the caller is looking for.
    @discardableResult
    func sync(_ group: UUID) async -> Outcome {
        if let running = reads[group] { _ = await running.value }
        if let running = reads[group] { return await running.value }
        let task = Task { await read(group) }
        reads[group] = task
        let outcome = await task.value
        if reads[group] == task { reads[group] = nil }
        return outcome
    }

    /// Before sending: looks for people who joined since the last read, but never waits long. Returns nil without a room.
    @discardableResult
    func freshen(_ group: UUID, unlessReadWithin age: Duration = .zero) async -> Outcome? {
        guard state(group) != nil else { return nil }
        if let read = lastRead[group], ContinuousClock.now - read < age { return .current }
        return await patiently { await self.sync(group) } ?? .failed
    }

    private func read(_ group: UUID) async -> Outcome {
        guard let state = state(group), !state.isLost else { return .gone }
        do {
            let reply = try await request(.init(action: "read", room: state.room.pushBase64, card: state.card, owner: state.credential,
                                                version: state.version == 0 ? nil : state.version))
            guard var latest = self.state(group), latest.room == state.room else { return .gone }
            lastRead[group] = .now
            let old = latest
            if nowMS - latest.readAt > Self.dayMS { latest.readAt = nowMS }
            if let reply { absorb(reply, into: &latest) }
            if latest != old { save(latest) }
            if reply != nil { settle(from: old, to: latest) }
            return .current
        } catch PushError.rejected(410) where !state.isOwner && nowMS - state.readAt < Self.roomLifetimeMS - Self.dayMS {
            removed(state)
            return .removed
        } catch PushError.rejected(404), PushError.rejected(410) {
            // The room expired, and the owner may have opened a new one without this phone.
            lost(state)
            return .gone
        } catch {
            return .failed
        }
    }

    /// The owner's phone carries the group until the room is open again and it has offered it to everybody.
    private func lost(_ state: State) {
        guard state.isOwner else {
            push.defaults.removeObject(forKey: Self.cloudTagPrefix + state.group.uuidString)
            return retire(state)
        }
        update(state.group, room: state.room) {
            $0.version = 0
            $0.cards = [:]
            $0.unreadable = [:]
            $0.issued = [:]
            $0.offers = [:]
            $0.published = nil
            $0.cloudEpoch = nil
            $0.isLost = true
        }
        Task { await self.maintain(state.group) }
    }

    private func absorb(_ reply: RoomReply, into state: inout State) {
        guard reply.version >= state.version else { return }
        if let grant = reply.grant.flatMap({ openGrant($0, state) }), grant.room == state.room,
           grant.epoch > state.keys.first?.epoch ?? 0 {
            changeKey(to: grant, &state)
        }
        var cards = [String: GroupRoom.Card]()
        var unreadable = [String: Int64]()
        for (id, sealed) in reply.cards where id != state.card {
            if let card = openCard(sealed.box, id: id, state) { cards[id] = card }
            else if let known = state.cards[id] { cards[id] = known }
            else { unreadable[id] = sealed.at }
        }
        state.version = reply.version
        state.cards = cards
        state.unreadable = state.isOwner ? unreadable : [:]
        if state.ownerCard == nil { state.ownerCard = cards.first { $0.value.isOwner && $0.value.peer == state.owner }?.key }
    }

    private func openCard(_ box: String, id: String, _ state: State) -> GroupRoom.Card? {
        for key in state.keys {
            if let card = try? GroupRoom.Card.open(box, key: key.value, id: id) { return card }
        }
        guard state.isOwner else { return nil }
        // A phone that is still joining only knows its invitation.
        return invitations(state).lazy.compactMap { try? GroupRoom.Card.open(box, key: $0.grantKey, id: id) }.first
    }

    private func openGrant(_ box: String, _ state: State) -> GroupRoom.Grant? {
        if state.isOwner {
            return push.activeIdentities().lazy.compactMap {
                try? GroupRoom.Grant.open(box, key: GroupRoom.Secrets($0, group: state.group, owner: state.owner).selfGrantKey)
            }.first
        }
        let owners = [state.owner, state.ownerCard.flatMap { state.cards[$0]?.peer }, membership(state.group)?.peer].compactMap(\.self)
        for key in push.activeIdentities() {
            for owner in owners {
                if let channel = try? PeerChannel(local: key, peer: owner), let plain = try? channel.decrypt(box),
                   let grant = try? GroupRoom.Grant(decoding: plain) { return grant }
            }
        }
        return nil
    }

    private func changeKey(to grant: GroupRoom.Grant, _ state: inout State) {
        state.keys = [Key(epoch: grant.epoch, value: grant.key)] + state.keys.prefix(1)
        if let inbox = makeInbox(grant.epoch, group: state.group, owner: state.owner) {
            state.inboxes = [inbox] + state.inboxes.prefix(1)
        }
    }

    private func makeInbox(_ epoch: UInt32, group: UUID, owner: Data) -> Inbox? {
        push.identity().map {
            let secrets = GroupRoom.Secrets($0, group: group, owner: owner)
            return Inbox(epoch: epoch, route: secrets.inbox(epoch).pushBase64, credential: secrets.inboxCredential(epoch))
        }
    }

    /// The owner's rows follow the cards: a new card is a new member, and a missing one has left.
    private func settle(from old: State, to state: State) {
        defer {
            if state.cards != old.cards { push.groupChanges.send() }
            Task { await self.maintain(state.group) }
        }
        guard state.isOwner, let key = push.identity() else { return }
        var dropped = state.dropped
        var hasJoined = false
        for (id, card) in state.cards where !card.isCloud {
            if let generation = dropped[id], card.generation > generation { dropped[id] = nil }
            guard dropped[id] == nil else { continue }
            push.burnLink(group: state.group, generation: card.generation)
            let rows = push.activeIdentities().flatMap { push.rows($0) }.filter { $0.owned && $0.group == state.group }
            if rows.contains(where: { $0.state == .member && $0.generation == card.generation }) { continue }
            if rows.contains(where: { $0.peer == card.peer && $0.state == .closed && $0.generation >= card.generation }) {
                dropped[id] = card.generation
                continue
            }
            var row = PhoneMembership(group: state.group, title: state.title, peer: card.peer, owned: true,
                                      generation: card.generation, state: .member, viaLink: true)
            if let known = rows.first(where: { $0.peer == card.peer && $0.state != .closed }) {
                guard known.generation < card.generation || known.state != .member else { continue }
                row.title = known.title
                row.viaLink = push.peers(key).contains(card.peer) ? known.viaLink : true
            }
            push.put(row, key: key)
            hasJoined = true
        }
        // The new member also needs a pairwise route, for a key rotation and for when the room is unavailable.
        if hasJoined { push.refresh() }
        var hasLeft = false
        for (id, card) in old.cards where state.cards[id] == nil {
            hasLeft = true
            guard !card.isCloud else { continue }
            for key in push.activeIdentities() {
                for var row in push.rows(key) where row.owned && row.group == state.group && row.peer == card.peer
                    && row.state == .member && row.generation <= card.generation {
                    row.state = .closed
                    push.put(row, key: key)
                    push.revokeRouteIfUnused(for: row.peer, key: key)
                }
            }
        }
        update(state.group, room: state.room) {
            $0.dropped = dropped
            if hasLeft { $0.needsNewKey = true }
        }
    }

    private func removed(_ state: State) {
        retire(state)
        push.defaults.removeObject(forKey: Self.cloudTagPrefix + state.group.uuidString)
        for key in push.activeIdentities() {
            guard let row = push.rows(key).first(where: { !$0.owned && $0.group == state.group && $0.state == .member }) else { continue }
            _ = push.applyGroup(row.signal(.remove), peer: row.peer, key: key)
        }
    }

    // MARK: - Joining

    /// Returns false when the older request to the owner's phone has to be used instead.
    func join(_ link: PhoneGroupLink) async -> Bool {
        guard let key = push.identity(), link.owner != key.publicKey.rawRepresentation else { return false }
        guard let state = await join(secret: link.bytes, group: link.offer.group, title: link.offer.title, owner: link.owner,
                                     generation: link.offer.generation) else { return false }
        var row = link.membership(peer: link.owner, owned: false)
        row.state = .member
        push.put(row, key: key)
        await greet(state, row)
        return true
    }

    /// An owner that joined people before rooms existed sends them the room.
    func accept(_ offer: GroupRoom.Offer, from peer: Data) async {
        func row() -> PhoneMembership? {
            push.memberships().first {
                !$0.owned && $0.group == offer.group && $0.peer == peer && $0.state == .member && $0.generation == offer.generation
            }
        }
        guard let known = row() else { return }
        if state(offer.group) != nil {
            let outcome = await sync(offer.group)
            guard outcome == .gone, row() != nil else { return }
        }
        guard let state = await join(secret: offer.secret, group: offer.group, title: known.title, owner: peer,
                                     generation: offer.generation) else { return }
        guard row() != nil else { return leave(state) }
        await greet(state, nil)
    }

    private func acceptCloud(_ invite: GroupRoom.CloudInvite, group: UUID, title: String, userRecordName: String) async -> Bool {
        guard let state = await join(secret: invite.secret, group: group, title: title, owner: invite.owner,
                                     generation: max(1, nowMS), userRecordName: userRecordName) else { return false }
        await greet(state, nil)
        return true
    }

    private func join(secret: Data, group: UUID, title: String, owner: Data, generation: Int64,
                      userRecordName: String? = nil) async -> State? {
        // Leaving and joining again use the same card, so an earlier leave must not remove the new one.
        await closings[group]?.value
        guard isAvailable, let key = push.identity() else { return nil }
        let local = key.publicKey.rawRepresentation
        let secrets = GroupRoom.Secrets(key, group: group, owner: owner)
        let invitation = GroupRoom.Invitation(secret: secret)
        let card = GroupRoom.Card(epoch: 0, isCloud: userRecordName != nil, peer: local, inbox: GroupRoom.Card.noInbox,
                                  generation: generation, name: name())
        do {
            let box = try card.seal(invitation.grantKey, id: secrets.card)
            guard let reply = try await persistentRequest(.init(action: "join", card: secrets.card, owner: secrets.credential,
                                                                box: box, invite: invitation.id)),
                  let sealed = reply.grant, push.identity()?.publicKey.rawRepresentation == local else { return nil }
            let fromOwner = try? PeerChannel(local: key, peer: owner).decrypt(sealed)
            guard let grant = (try? GroupRoom.Grant.open(sealed, key: invitation.grantKey))
                ?? fromOwner.flatMap({ try? GroupRoom.Grant(decoding: $0) }),
                let inbox = makeInbox(grant.epoch, group: group, owner: owner) else { return nil }
            var state = State(group: group, title: title, owner: owner, isOwner: false, isCloud: userRecordName != nil,
                              room: grant.room, admin: nil, card: secrets.card, credential: secrets.credential,
                              generation: generation, local: local,
                              keys: [Key(epoch: grant.epoch, value: grant.key)], inboxes: [inbox])
            if let userRecordName { state.iCloudTag = GroupRoom.iCloudTag(userRecordName, room: grant.room) }
            state.readAt = nowMS
            absorb(reply, into: &state)
            save(state)
            lastRead[group] = .now
            return state
        } catch {
            log.info("Group room could not be joined")
            return nil
        }
    }

    /// Makes this phone reachable, then tells the others to look.
    private func greet(_ state: State, _ row: PhoneMembership?) async {
        try? await publish(state.group)
        push.groupChanges.send()
        Task {
            if let row, let packet = try? row.signal(.join).encode() {
                _ = try? await self.send(packet, to: row.peer, group: row.group, action: "group")
            }
            await self.tellEveryone(.joined, state.group)
            self.push.refresh()
        }
    }

    private func tellEveryone(_ kind: GroupRoom.Hello.Kind, _ group: UUID) async {
        guard let state = state(group) else { return }
        let hello = GroupRoom.Hello(kind: kind, group: group).encoded
        for (id, card) in state.cards where card.isReachable && !isDropped(id, card, in: state) {
            _ = try? await send(hello, to: card.peer, group: group, action: "silent")
        }
    }

    // MARK: - Leaving

    /// Called for every stored membership that stopped being active, whichever way it ended.
    func ended(_ row: PhoneMembership) {
        guard state(row.group) != nil else { return }
        // Key rotation moves rows between identities in two steps, so look again once it has finished.
        Task {
            let isStillActive = push.activeIdentities().contains { key in
                push.rows(key).contains {
                    $0.group == row.group && $0.owned == row.owned && $0.state == .member && $0.generation >= row.generation
                        && ($0.peer == row.peer || $0.generation == row.generation)
                }
            }
            guard !isStillActive, let state = state(row.group), state.isOwner == row.owned else { return }
            if row.owned { drop(row, in: state) } else if !state.isCloud { leave(state) }
        }
    }

    /// The owner removed this member, or heard that it left.
    func dropNow(_ row: PhoneMembership) {
        guard row.owned, let state = state(row.group), state.isOwner else { return }
        drop(row, in: state)
    }

    private func drop(_ row: PhoneMembership, in state: State) {
        update(state.group, room: state.room) {
            for (id, card) in $0.cards where !card.isCloud && card.peer == row.peer && card.generation <= row.generation {
                $0.dropped[id] = card.generation
            }
        }
        Task { await self.maintain(state.group) }
    }

    /// Drops the cards of people who are no longer in the iCloud group.
    func cloudParticipantsChanged(_ group: UUID, userRecordNames: Set<String>) {
        guard let state = state(group), state.isOwner else { return }
        let tags = Set(userRecordNames.map { GroupRoom.iCloudTag($0, room: state.room) })
        let gone = state.cards.filter { $0.value.isCloud && $0.value.isReachable && !tags.contains($0.value.iCloudTag) }
        guard !gone.isEmpty else { return }
        update(group, room: state.room) { for (id, card) in gone { $0.dropped[id] = card.generation } }
        Task { await self.maintain(group) }
    }

    func groupDeleted(_ group: UUID) {
        if let state = state(group), state.isOwner { leave(state) }
    }

    private func leave(_ state: State) {
        var state = state
        state.closing = true
        save(state)
        for inbox in state.inboxes { Task { await push.revokeInbox(inbox.route, owner: inbox.credential) } }
        push.groupChanges.send()
        _ = close(state)
    }

    /// Takes this phone's card out of the room, or closes the owner's room for everybody.
    private func close(_ state: State) -> Task<Void, Never> {
        if let running = closings[state.group] { return running }
        let task = Task {
            defer { closings[state.group] = nil }
            do {
                _ = try await persistentRequest(state.isOwner
                    ? .init(action: "close", room: state.room.pushBase64, admin: state.admin)
                    : .init(action: "leave", room: state.room.pushBase64, card: state.card, owner: state.credential))
            } catch PushError.rejected(403), PushError.rejected(404), PushError.rejected(410) {
            } catch { return }
            forget(state)
        }
        closings[state.group] = task
        return task
    }

    // MARK: - Sending

    /// Sends to the peer's inbox. Returns false when the room cannot reach this peer.
    func send(_ packet: Data, to peer: Data, group: UUID, action: String) async throws -> Bool {
        for isRetry in [false, true] {
            guard let state = state(group), let card = card(for: peer, in: state),
                  let key = state.keys.first(where: { $0.epoch == card.epoch }),
                  let local = identity(for: peer, in: state) else { return false }
            let channel = try PeerChannel(local: local, peer: peer)
            let box = try GroupRoom.Envelope(sender: local.publicKey.rawRepresentation, box: channel.sealBytes(packet))
                .seal(key.value, inbox: card.inbox)
            do {
                try await push.post(["action": action, "route": card.inbox.pushBase64, "box": box])
                return true
            } catch PushError.rejected(404) where !isRetry {
                // The phone may have moved to a new inbox after a key change.
                guard await sync(group) == .current,
                      self.state(group).flatMap({ self.card(for: peer, in: $0) })?.inbox != card.inbox else { return false }
            }
        }
        return false
    }

    // MARK: - Receiving

    /// Returns nil when the route is not one of this phone's inboxes.
    func receive(route: String, box: String, systemAlert: Bool, deliveredIdentifier: String?) async -> UIBackgroundFetchResult? {
        guard let state = states().first(where: { !$0.closing && $0.inboxes.contains { $0.route == route } }) else { return nil }
        guard let inbox = Data(pushBase64: route),
              let envelope = state.keys.lazy.compactMap({ try? GroupRoom.Envelope.open(box, key: $0.value, inbox: inbox) }).first
        else { return .noData }
        var sender = knownKey(of: envelope.sender, state.group)
        if sender == nil {
            let outcome = await sync(state.group)
            sender = knownKey(of: envelope.sender, state.group)
            if outcome == .failed, sender == nil {
                hold(route: route, box: box)
                return .noData
            }
        }
        guard let sender else { return .noData }
        let now = Int(Date().timeIntervalSince1970)
        for key in push.activeIdentities() {
            guard let channel = try? PeerChannel(local: key, peer: envelope.sender),
                  let bytes = try? channel.decrypt(envelope.box) else { continue }
            if bytes.prefix(4) == GroupRoom.Hello.magic {
                guard let hello = try? GroupRoom.Hello.decode(bytes, now: Int64(now) * 1000), hello.group == state.group else { return .noData }
                await sync(state.group)
                return .newData
            }
            guard hasRow(sender, state.group) || isAllowedFromMember(bytes, now: Int64(now)) else { return .noData }
            // Right after this phone changed its key, the older one still has the membership.
            let local = push.activeIdentities().first { identity in
                push.rows(identity).contains {
                    $0.group == state.group && $0.owned == state.isOwner && $0.state == .member && (!$0.owned || $0.peer == sender)
                }
            }
            return await push.processDecryptedPacket(
                bytes, route: channel.incoming, box: box, key: local ?? key, peer: sender, channel: channel, now: now,
                systemAlert: systemAlert, deliveredIdentifier: deliveredIdentifier, remoteRoute: route
            )
        }
        return .noData
    }

    private func hasRow(_ sender: Data, _ group: UUID) -> Bool {
        push.memberships().contains { $0.group == group && $0.peer == sender && $0.state == .member }
    }

    /// The key that this phone knows the sender by. After a key change the sender uses its old key until it hears back,
    /// while this phone's membership may already name the new one.
    private func knownKey(of sender: Data, _ group: UUID) -> Data? {
        [push.successor(of: sender), sender].compactMap(\.self).first { hasRow($0, group) || reaches($0, group: group) }
    }

    /// Other members cannot act as the owner: only flashes, their receipts and group taps count.
    private func isAllowedFromMember(_ bytes: Data, now: Int64) -> Bool {
        let magic = bytes.prefix(4)
        if magic == PeerDriveMedia.magic || magic == PeerDriveAck.magic { return true }
        return (try? GroupSignal.decode(bytes, now: now))?.action == .groupTap
    }

    private func held() -> [[String]] {
        let cutoff = nowMS - Self.dayMS
        return (push.defaults.array(forKey: Self.heldSlot) as? [[String]] ?? []).filter { $0.count == 3 && Int64($0[2]) ?? 0 > cutoff }
    }

    private func hold(route: String, box: String) {
        guard !held().contains(where: { $0[1] == box }) else { return }
        push.defaults.set(Array((held() + [[route, box, String(nowMS)]]).suffix(64)), forKey: Self.heldSlot)
    }

    private func retryHeld() async {
        let waiting = held()
        push.defaults.removeObject(forKey: Self.heldSlot)
        for item in waiting {
            _ = await receive(route: item[0], box: item[1], systemAlert: false, deliveredIdentifier: nil)
        }
    }

    // MARK: - Keeping rooms up to date

    func refresh() {
        guard isAvailable, push.token != nil, push.identity() != nil else { return }
        refreshAgain = true
        guard refreshing == nil else { return }
        refreshing = Task {
            while refreshAgain, !Task.isCancelled {
                refreshAgain = false
                await refreshOnce()
            }
            refreshing = nil
        }
    }

    func waitForTesting() async {
        while let task = refreshing { await task.value }
        while !maintaining.isEmpty || !reads.isEmpty || !closings.isEmpty { try? await Task.sleep(for: .milliseconds(2)) }
    }

    private func refreshOnce() async {
        for state in states() where state.closing { await close(state).value }
        for key in push.activeIdentities() {
            for row in push.rows(key) where !row.owned && row.state == .joining && row.viaLink == true && !row.expired(nowMS) {
                if let link = push.pendingLink(for: row, key: key) { _ = await join(link) }
            }
        }
        let rows = push.memberships().filter { $0.owned && $0.state == .member }
        let links = Set(push.activeIdentities().flatMap { push.storedLinkGroupIDs(for: $0.publicKey.rawRepresentation) })
        for owned in ownedGroups() where owned.isShared || links.contains(owned.group) || rows.contains(where: { $0.group == owned.group }) {
            _ = await ensure(owned.group, title: owned.title)
        }
        for state in states() where !state.closing {
            if lastRead[state.group].map({ ContinuousClock.now - $0 > .seconds(30) }) ?? true { await sync(state.group) }
            await maintain(state.group)
        }
        await retryHeld()
    }

    private func ensure(_ group: UUID, title: String) async -> State? {
        if let state = state(group) {
            if state.title != title { update(group, room: state.room) { $0.title = title } }
            return state
        }
        if let running = opening[group] { return await running.value }
        if let retry = openRetry[group], retry > .now { return nil }
        let task = Task { () -> State? in
            do {
                let state = try await open(group, title: title)
                openRetry[group] = nil
                return state
            } catch {
                openRetry[group] = .now + .seconds(300)
                log.info("Group room could not be opened")
                return nil
            }
        }
        opening[group] = task
        defer { opening[group] = nil }
        return await task.value
    }

    private func open(_ group: UUID, title: String) async throws -> State {
        guard isAvailable, push.token != nil, let key = push.identity(),
              let inbox = makeInbox(0, group: group, owner: key.publicKey.rawRepresentation) else { throw PushError.unavailable }
        let owner = key.publicKey.rawRepresentation
        let secrets = GroupRoom.Secrets(key, group: group, owner: owner)
        return try await open(State(
            group: group, title: title, owner: owner, isOwner: true, isCloud: false, room: secrets.room,
            admin: secrets.admin, card: secrets.card, credential: secrets.credential, generation: 1, local: owner,
            keys: [Key(epoch: 0, value: secrets.roomKey(0))], inboxes: [inbox]
        ))
    }

    /// The new room must not start with a key or a standing secret that removed phones know.
    private func reopen(_ state: State) async throws {
        let epoch = state.keys[0].epoch + 1
        guard let key = push.identity(), let inbox = makeInbox(epoch, group: state.group, owner: state.owner) else { return }
        let old = state
        var state = state
        state.local = key.publicKey.rawRepresentation
        state.keys = [Key(epoch: epoch, value: GroupRoom.Secrets(key, group: state.group, owner: state.owner).roomKey(epoch))]
        state.inboxes = [inbox] + state.inboxes.prefix(1)
        state.isLost = false
        // Changing the key once more leaves the owner's own copy of it with the relay.
        state.needsNewKey = true
        _ = try await open(state)
        if old.local != state.local { push.removeCredential(for: slot(old)) }
    }

    private func open(_ new: State) async throws -> State {
        var state = new
        let group = state.group, owner = state.local
        try await push.registerInbox(state.inboxes[0].route, owner: state.inboxes[0].credential)
        let card = ownCard(state, peer: owner)
        guard let reply = try await persistentRequest(.init(
            action: "open", room: state.room.pushBase64, admin: state.admin, card: state.card, owner: state.credential,
            box: card.seal(state.keys[0].value, id: state.card)
        )), push.identity()?.publicKey.rawRepresentation == owner else { throw PushError.unavailable }
        state.published = card
        state.readAt = nowMS
        let empty = state
        // After a reinstall the room already exists, possibly with a newer key.
        absorb(reply, into: &state)
        save(state)
        lastRead[group] = .now
        settle(from: empty, to: state)
        return state
    }

    private func ownCard(_ state: State, peer: Data) -> GroupRoom.Card {
        GroupRoom.Card(epoch: state.keys[0].epoch, isOwner: state.isOwner, isCloud: state.isCloud, peer: peer,
                       inbox: Data(pushBase64: state.inboxes[0].route) ?? GroupRoom.Card.noInbox,
                       generation: state.generation, iCloudTag: state.iCloudTag, name: name())
    }

    private func maintain(_ group: UUID) async {
        guard maintaining.insert(group).inserted else {
            maintainAgain.insert(group)
            return
        }
        repeat {
            maintainAgain.remove(group)
            do {
                if let state = state(group), state.isLost { try await reopen(state) }
                try await publish(group)
                try await changeKeyIfNeeded(group)
                try await issueInvitations(group)
                try await offerRoom(group)
            } catch {
                log.info("Group room upkeep deferred")
            }
        } while maintainAgain.contains(group)
        maintaining.remove(group)
    }

    /// Registers the inbox, then writes the card that points to it.
    private func publish(_ group: UUID) async throws {
        guard let state = state(group), let key = push.identity() else { return }
        try await push.registerInbox(state.inboxes[0].route, owner: state.inboxes[0].credential)
        let local = key.publicKey.rawRepresentation
        let card = ownCard(state, peer: local)
        guard card != state.published || state.local != local else { return }
        let reply = try await request(.init(action: "write", room: state.room.pushBase64, card: state.card, owner: state.credential,
                                            box: card.seal(state.keys[0].value, id: state.card)))
        guard var latest = self.state(group), latest.room == state.room else { return }
        let old = latest
        latest.published = card
        if let reply { absorb(reply, into: &latest) }
        let hasNewIdentity = latest.local != local
        if hasNewIdentity {
            // The identity was rotated. The room, the card and their credentials stay the same.
            forget(latest)
            latest.local = local
        }
        save(latest)
        settle(from: old, to: latest)
        if state.published?.epoch != card.epoch {
            for inbox in latest.inboxes where inbox.epoch < card.epoch { await push.revokeInbox(inbox.route, owner: inbox.credential) }
        }
        if hasNewIdentity { await tellEveryone(.changed, group) }
    }

    private func changeKeyIfNeeded(_ group: UUID) async throws {
        for _ in 0 ..< 3 {
            guard let state = state(group), state.isOwner, let key = push.identity() else { return }
            let gone = state.cards.filter { isDropped($0.key, $0.value, in: state) }.map(\.key)
            update(group, room: state.room) { latest in
                latest.dropped = latest.dropped.filter { latest.cards[$0.key] != nil || latest.unreadable[$0.key] != nil }
            }
            guard state.needsNewKey || !gone.isEmpty else { return }
            // Somebody is in the middle of joining. Wait for a card that can be given the new key.
            guard !state.unreadable.values.contains(where: { nowMS - $0 < Self.dayMS }) else { return }
            let epoch = state.keys[0].epoch + 1
            let secrets = GroupRoom.Secrets(key, group: group, owner: state.owner)
            let grant = GroupRoom.Grant(room: state.room, epoch: epoch, key: secrets.roomKey(epoch))
            var grants = try [state.card: grant.seal(secrets.selfGrantKey)]
            for (id, card) in state.cards where !gone.contains(id) {
                grants[id] = try PeerChannel(local: key, peer: card.peer).sealBytes(grant.encoded)
            }
            do {
                let reply = try await request(.init(action: "rekey", room: state.room.pushBase64, admin: state.admin,
                                                    version: state.version, drop: gone + state.unreadable.keys, grants: grants))
                guard var latest = self.state(group), latest.room == state.room else { return }
                changeKey(to: grant, &latest)
                latest.needsNewKey = false
                for id in gone where latest.dropped[id] == state.dropped[id] { latest.dropped[id] = nil }
                if let reply { absorb(reply, into: &latest) }
                save(latest)
                try await publish(group)
                try await issueInvitations(group)
                await tellEveryone(.changed, group)
                return
            } catch PushError.rejected(409) {
                guard await sync(group) == .current else { return }
            }
        }
    }

    private func standing(_ state: State, _ epoch: UInt32) -> Data? {
        push.activeIdentities().first { $0.publicKey.rawRepresentation == state.local }
            .map { GroupRoom.Secrets($0, group: state.group, owner: state.owner).standing(epoch) }
    }

    private func invitations(_ state: State) -> [GroupRoom.Invitation] {
        state.keys.compactMap { standing(state, $0.epoch) }.map(GroupRoom.Invitation.init(secret:))
            + push.storedLinks(for: state.group).map { GroupRoom.Invitation(secret: $0.bytes) }
    }

    private func issue(_ secret: Data, route: String?, _ state: State) async throws {
        let invitation = GroupRoom.Invitation(secret: secret)
        let key = state.keys[0]
        // Standing invitations expire on the relay when nobody renews them.
        if let issued = state.issued[invitation.id], issued.epoch == key.epoch,
           route != nil || nowMS - issued.at < 14 * Self.dayMS { return }
        _ = try await request(.init(action: "invite", room: state.room.pushBase64, admin: state.admin,
                                    box: GroupRoom.Grant(room: state.room, epoch: key.epoch, key: key.value).seal(invitation.grantKey),
                                    invite: invitation.id, route: route))
        update(state.group, room: state.room) { $0.issued[invitation.id] = Issue(epoch: key.epoch, at: nowMS) }
    }

    private func issueInvitations(_ group: UUID) async throws {
        guard let state = state(group), state.isOwner, let secret = standing(state, state.keys[0].epoch) else { return }
        for id in state.used {
            _ = try await request(.init(action: "revoke", room: state.room.pushBase64, admin: state.admin, invite: id))
            update(group, room: state.room) { $0.used.removeAll { $0 == id } }
        }
        try await issue(secret, route: nil, state)
        for link in push.storedLinks(for: group) { try await issue(link.bytes, route: link.route, state) }
        // People who were removed know the previous standing secret.
        for old in state.keys.dropFirst() {
            guard let secret = standing(state, old.epoch) else { continue }
            let id = GroupRoom.Invitation(secret: secret).id
            guard state.issued[id] != nil else { continue }
            _ = try await request(.init(action: "revoke", room: state.room.pushBase64, admin: state.admin, invite: id))
            update(group, room: state.room) { $0.issued[id] = nil }
        }
        guard state.cloudEpoch != state.keys[0].epoch, cloudRetry[group].map({ $0 < .now }) ?? true,
              ownedGroups().contains(where: { $0.group == group && $0.isShared }) else { return }
        do {
            try await saveCloudInvite(group, GroupRoom.CloudInvite(secret: secret, owner: state.owner).encoded)
            update(group, room: state.room) { $0.cloudEpoch = state.keys[0].epoch }
        } catch {
            // Members that cannot read it still get everything through this phone.
            cloudRetry[group] = .now + .seconds(3600)
            log.info("Group room invitation could not be saved to iCloud")
        }
    }

    /// Members who joined before this phone had rooms, or through the older request, get an offer once a day.
    private func offerRoom(_ group: UUID) async throws {
        guard let state = state(group), state.isOwner, let secret = standing(state, state.keys[0].epoch),
              state.issued[GroupRoom.Invitation(secret: secret).id]?.epoch == state.keys[0].epoch,
              // What they sent is still waiting to be forwarded, which stops as soon as they have a card.
              push.resolvedMedia?.isForwarding(group) != true else { return }
        for row in push.memberships() where row.owned && row.group == group && row.state == .member
            && !state.cards.values.contains(where: { $0.peer == row.peer || $0.generation == row.generation }) {
            let peer = row.peer.pushBase64
            guard nowMS - (state.offers[peer] ?? 0) > Self.dayMS else { continue }
            let offer = GroupRoom.Offer(group: group, generation: row.generation, secret: secret)
            do {
                try await push.sendSilentControl(to: row.peer, payload: offer.encoded)
                update(group, room: state.room) { $0.offers[peer] = nowMS }
            } catch PushError.rejected(429) {
                throw PushError.rejected(429)
            } catch {}
        }
    }

    // MARK: - Links

    /// Makes a new link usable while this phone is off. Without a room the link still works the older way.
    func prepare(_ link: PhoneGroupLink) async {
        _ = await patiently {
            guard let state = await self.ensure(link.offer.group, title: link.offer.title) else { return }
            try? await self.issue(link.bytes, route: link.route, state)
        }
    }

    /// The older request used this link, so nobody can use it through the room any more.
    func linkUsed(_ link: PhoneGroupLink) {
        guard let state = state(link.offer.group), state.isOwner else { return }
        let id = GroupRoom.Invitation(secret: link.bytes).id
        update(state.group, room: state.room) {
            $0.issued[id] = nil
            $0.used.append(id)
        }
        Task { await self.maintain(state.group) }
    }

    // MARK: - iCloud

    /// Joins the rooms of iCloud groups that belong to somebody else.
    func groupsLoaded(_ groups: [CKRecord], userRecordName: String?,
                      invite: @MainActor (CKRecord) async throws -> Data?) async {
        guard isAvailable, push.token != nil, push.identity() != nil, let userRecordName else { return }
        let present = Set(groups.compactMap { UUID(uuidString: $0.recordID.recordName) })
        for state in states() where state.isCloud && !state.closing && !present.contains(state.group) {
            push.defaults.removeObject(forKey: Self.cloudTagPrefix + state.group.uuidString)
            leave(state)
        }
        for record in groups where record.recordType == .group && !record.isOwnedByCurrentUser {
            guard let group = UUID(uuidString: record.recordID.recordName) else { continue }
            let title = normalizeGroupTitle(record[GroupKey.name] as? String)
            if let state = state(group) {
                if state.title != title { update(group, room: state.room) { $0.title = title } }
                continue
            }
            // Look again only when the owner has changed the record since the last look.
            let slot = Self.cloudTagPrefix + group.uuidString
            let tag = record.recordChangeTag ?? ""
            guard push.defaults.string(forKey: slot) != tag else { continue }
            let data: Data?
            do { data = try await invite(record) } catch { continue }
            guard let data, let decoded = try? GroupRoom.CloudInvite(decoding: data) else {
                push.defaults.set(tag, forKey: slot)
                continue
            }
            if await acceptCloud(decoded, group: group, title: title, userRecordName: userRecordName) {
                push.defaults.set(tag, forKey: slot)
            }
        }
    }
}
