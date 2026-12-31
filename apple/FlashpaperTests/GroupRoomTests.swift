// GroupRoomTests.swift

import CloudKit
import CryptoKit
@testable import Flashpaper
import Foundation
import Testing
import UIKit

/// The rules of `google/cloud/functions/src/room.ts` and `peer.ts`, in memory.
@MainActor
private final class Relay {
    struct Route { let owner: String, token: String }
    struct Card { let owner: String; var box: String; let at: Int64; var grant: String? }
    struct Room { let admin: String; var version = 1, epoch = 0; var cards: [String: Card] }
    struct Invite { let room: String; var grant: String; var epoch: Int; let route: String?; var claimed: String? }

    var phones = [Phone]()
    var routes = [String: Route]()
    var rooms = [String: Room]()
    var invites = [String: Invite]()
    var blobs = [String: Data]()
    var uploads = 0
    /// Runs before a room request is handled. A thrown error is what the phone sees.
    var beforeRoom: (RoomRequest) throws -> Void = { _ in }
    /// Runs after it was handled, so a thrown error is a lost reply.
    var afterRoom: (RoomRequest) throws -> Void = { _ in }
    private var queue = [(token: String, route: String, box: String)]()
    private var activity = 0

    func push(_ body: [String: String], from phone: Phone) throws {
        activity += 1
        guard phone.isOnline else { throw URLError(.notConnectedToInternet) }
        func isKey(_ text: String?) -> Bool { text.flatMap { Data(pushBase64: $0) }?.count == 32 }
        guard let route = body["route"], isKey(route) else { throw PushError.rejected(400) }
        if let box = body["box"] {
            guard body.count == 3, (64...512).contains(box.count) else { throw PushError.rejected(400) }
            guard let token = routes[route]?.token else { throw PushError.rejected(404) }
            return queue.append((token, route, box))
        }
        guard let owner = body["owner"], isKey(owner), owner != route else { throw PushError.rejected(400) }
        if let old = routes[route], old.owner != owner { throw PushError.rejected(403) }
        routes[route] = body["action"] == "register" ? Route(owner: owner, token: body["token"]!) : nil
    }

    func room(_ request: RoomRequest, from phone: Phone) throws -> RoomReply? {
        activity += 1
        guard phone.isOnline else { throw URLError(.notConnectedToInternet) }
        try beforeRoom(request)
        let reply = try handle(request)
        try afterRoom(request)
        return reply
    }

    private func reply(_ id: String, _ card: String?, grant: String? = nil) -> RoomReply {
        let room = rooms[id]!
        return RoomReply(version: room.version, cards: room.cards.mapValues { .init(box: $0.box, at: $0.at) },
                         grant: grant ?? card.flatMap { room.cards[$0]?.grant })
    }

    private func handle(_ request: RoomRequest) throws -> RoomReply? {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        if let box = request.box, !(64...512).contains(box.count) { throw PushError.rejected(400) }
        func administered() throws -> Room {
            guard let room = rooms[request.room!] else { throw PushError.rejected(404) }
            guard room.admin == request.admin else { throw PushError.rejected(403) }
            return room
        }
        func held() throws -> Room {
            guard let room = rooms[request.room!] else { throw PushError.rejected(404) }
            guard let card = room.cards[request.card!] else { throw PushError.rejected(410) }
            guard card.owner == request.owner else { throw PushError.rejected(403) }
            return room
        }
        switch request.action {
        case "open":
            let id = request.room!, card = request.card!
            if rooms[id] == nil {
                rooms[id] = Room(admin: request.admin!, cards: [card: Card(owner: request.owner!, box: request.box!, at: now)])
            } else {
                var room = try administered()
                room.cards[card] = Card(owner: request.owner!, box: request.box!, at: room.cards[card]?.at ?? now)
                room.version += 1
                rooms[id] = room
            }
            return reply(id, card)
        case "invite":
            let room = try administered(), id = request.invite!
            invites[id] = Invite(room: request.room!, grant: request.box!, epoch: room.epoch, route: request.route,
                                 claimed: request.route == nil ? nil : invites[id]?.claimed)
            return nil
        case "revoke":
            _ = try administered()
            invites[request.invite!] = nil
            return nil
        case "join":
            let card = request.card!, claimant = card + request.owner!
            guard var invite = invites[request.invite!] else { throw PushError.rejected(404) }
            let isStanding = invite.route == nil
            if !isStanding, let claimed = invite.claimed, claimed != claimant { throw PushError.rejected(410) }
            guard var room = rooms[invite.room] else { throw PushError.rejected(410) }
            let old = room.cards[card]
            if invite.epoch != room.epoch, old == nil { throw PushError.rejected(409) }
            if let old, old.owner != request.owner { throw PushError.rejected(403) }
            if old == nil, invite.claimed == claimant { throw PushError.rejected(410) }
            let grant = old?.grant ?? invite.grant
            if old?.box != request.box {
                room.cards[card] = Card(owner: request.owner!, box: request.box!, at: old?.at ?? now, grant: old?.grant)
                room.version += 1
                rooms[invite.room] = room
            }
            if let route = invite.route {
                routes[route] = nil
                invite.claimed = claimant
                invites[request.invite!] = invite
            }
            return reply(invite.room, card, grant: grant)
        case "read":
            let room = try held()
            return room.version == request.version ? nil : reply(request.room!, request.card)
        case "write":
            var room = try held()
            if room.cards[request.card!]!.box != request.box {
                room.cards[request.card!]!.box = request.box!
                room.version += 1
                rooms[request.room!] = room
            }
            return reply(request.room!, request.card)
        case "leave":
            var room = try held()
            room.cards[request.card!] = nil
            room.version += 1
            rooms[request.room!] = room
            return nil
        case "rekey":
            var room = try administered()
            guard room.version == request.version else { throw PushError.rejected(409) }
            for id in request.drop! { room.cards[id] = nil }
            for id in room.cards.keys {
                guard let grant = request.grants![id] else { throw PushError.rejected(409) }
                room.cards[id]!.grant = grant
            }
            room.version += 1
            room.epoch += 1
            rooms[request.room!] = room
            return reply(request.room!, nil)
        case "close":
            _ = try administered()
            rooms[request.room!] = nil
            return nil
        default: throw PushError.rejected(400)
        }
    }

    /// Delivers pushes to phones that are on, until nobody has anything left to do.
    func settle() async {
        var quiet = 0, seen = -1
        while quiet < 8 {
            if let index = queue.firstIndex(where: { item in phones.contains { $0.isOnline && !$0.waitsForPushes && $0.token == item.token } }) {
                let item = queue.remove(at: index)
                await phones.first { $0.token == item.token }?.receive(route: item.route, box: item.box)
                quiet = 0
                continue
            }
            for phone in phones where phone.isOnline { await phone.finishWork() }
            quiet = seen == activity ? quiet + 1 : 0
            seen = activity
            try? await Task.sleep(for: .milliseconds(5))
        }
    }

    func losePushes(to phone: Phone) { queue.removeAll { $0.token == phone.token } }

    func cleanUp() { phones.forEach { $0.cleanUp() } }
}

@MainActor
private final class Phone {
    let name: String
    let relay: Relay
    let hasRooms: Bool
    let token = UUID().uuidString
    var key = Curve25519.KeyAgreement.PrivateKey()
    var oldKey: Curve25519.KeyAgreement.PrivateKey?
    var isOnline = true
    /// Pushes to this phone stay on their way, while it can still send.
    var waitsForPushes = false
    /// How far this phone's clock for memberships and rooms has moved.
    var laterBy: TimeInterval = 0
    var owned = [(group: UUID, title: String, isShared: Bool)]()
    var cloudInvites = [UUID: Data]()
    var bridged = [(text: String, reached: Set<Data>)]()
    private(set) var lastResult: UIBackgroundFetchResult?
    private(set) var push: PeerPush!
    private(set) var media: PhoneMedia!
    /// `GroupRooms` does not retain its `PeerPush`, which lives as long as the app.
    private var earlier = [(PeerPush, PhoneMedia)]()
    private var lastGeneration: Int64 = 0
    private let suite = "rooms.\(UUID().uuidString)"
    private let defaults: UserDefaults
    private let scratch = FileManager.default.temporaryDirectory.appendingPathComponent("rooms-\(UUID().uuidString)")
    private var inbox: URL { scratch.appendingPathComponent("inbox") }

    var peer: Data { key.publicKey.rawRepresentation }

    init(_ name: String, _ relay: Relay, hasRooms: Bool = true) throws {
        self.name = name
        self.relay = relay
        self.hasRooms = hasRooms
        defaults = try #require(UserDefaults(suiteName: suite))
        defaults.set("_" + name, forKey: Constant.currentUserRecordName)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        relay.phones.append(self)
        launch()
    }

    /// Starts the app again with what it stored.
    func launch() {
        if let push, let media {
            media.stop()
            earlier.append((push, media))
        }
        var roomTransport: GroupRooms.Transport?
        if hasRooms { roomTransport = { [unowned self] in try relay.room($0, from: self) } }
        let push = PeerPush(
            defaults: defaults,
            credentials: PeerCredentialStore(directory: scratch.appendingPathComponent("credentials")),
            transport: { [unowned self] in try relay.push($0, from: self) },
            roomTransport: roomTransport,
            identity: { [unowned self] in key },
            legacyIdentity: { [unowned self] in oldKey },
            token: token,
            applicationState: { .active },
            removeDelivered: { _ in }
        )
        push.profiles = PhoneProfileCache(directory: scratch.appendingPathComponent("profiles"))
        push.requestBudget = 10_000
        push.membershipClock = { [unowned self] in Date(timeIntervalSinceNow: laterBy) }
        push.joinRetryDelays = []
        push.rooms.name = { [unowned self] in name }
        push.rooms.ownedGroups = { [unowned self] in owned }
        push.rooms.saveCloudInvite = { [unowned self] in cloudInvites[$0] = $1 }
        push.rooms.patience = Duration.milliseconds(500)
        self.push = push
        let quiet = NotificationCenterBridge(add: { _ in }, setBadgeCount: { _ in }, deliveredRequests: { [] }, removeDelivered: { _ in })
        media = PhoneMedia(
            push: push,
            transport: PeerDeliveryTransport(
                upload: { [weak self] data in try await self?.upload(data) ?? "" },
                download: { [weak self] id, _ in try await self?.download(id) ?? Data() },
                delete: { [weak self] id, _ in await self?.delete(id) },
                sweepExpired: { _, _, _ in 0 },
                purgeAll: { _ in }
            ),
            notifications: InboxNotificationReconciler(defaults: defaults, bridge: quiet, account: "_" + name),
            account: "_" + name,
            applicationState: { .active },
            inboxDirectory: inbox,
            loadInbox: {},
            cloudBridge: { [unowned self] _, data, _, _, reached in bridged.append((String(decoding: data, as: UTF8.self), reached)) },
            rosterSnapshot: { _ in nil },
            pictureSnapshot: { _ in nil },
            profilePayload: { nil }
        )
        push.refresh()
    }

    private func upload(_ data: Data) throws -> String {
        guard isOnline else { throw URLError(.notConnectedToInternet) }
        let id = "cks_\(UUID().uuidString)_room"
        relay.blobs[id] = data
        relay.uploads += 1
        return id
    }

    private func download(_ id: String) throws -> Data {
        guard isOnline else { throw URLError(.notConnectedToInternet) }
        guard let data = relay.blobs[id] else { throw PeerStorage.Failure.notFound }
        return data
    }

    private func delete(_ id: String) { relay.blobs[id] = nil }

    func receive(route: String, box: String) async { lastResult = await push.receive(["route": route, "box": box]) }

    func finishWork() async {
        await push.registration?.value
        await push.rooms.waitForTesting()
        await media.waitForSyncForTesting()
    }

    /// Takes the phone off the network until `turnOn`.
    func turnOff() { isOnline = false }

    func turnOn() {
        isOnline = true
        launch()
    }

    func own(_ title: String, isShared: Bool = false) -> UUID {
        let group = UUID()
        owned.append((group, title, isShared))
        return group
    }

    /// What `createLink` does once it has found the group in iCloud.
    func link(_ group: UUID) async throws -> PhoneGroupLink {
        lastGeneration = max(lastGeneration + 1, Int64(Date().timeIntervalSince1970 * 1000))
        let title = try #require(owned.first { $0.group == group }).title
        let link = try PhoneGroupLink(owner: peer, offer: GroupSignal(action: .invite, group: group, generation: lastGeneration,
                                                                      title: title, sentAt: lastGeneration / 1000))
        let credential = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0).pushBase64 }
        try await push.post(["action": "register", "token": token, "route": link.route, "owner": credential])
        try push.saveLink(link, credential: credential, now: Int64(Date().timeIntervalSince1970))
        await push.rooms.prepare(link)
        return link
    }

    func join(_ link: PhoneGroupLink) async throws { try await push.joinLink(link.url.absoluteString) }

    func row(_ group: UUID) -> PhoneMembership? { push.memberships().first { $0.group == group && $0.state == .member } }
    /// The names of everybody this phone sends to.
    func members(_ group: UUID) -> Set<String> {
        Set(push.mediaRows().filter { $0.group == group && $0.state == .member }.map { row in
            relay.phones.first { $0.peer == row.peer }?.name ?? "somebody unknown"
        })
    }

    func cloudRecord(_ group: UUID) -> CKRecord {
        CKRecord(recordType: .group, recordID: .init(recordName: group.uuidString, zoneID: .init(zoneName: "Groups", ownerName: "_somebody")))
    }

    /// Joins through iCloud, where the owner's record holds the room invitation.
    func loadCloudGroup(_ group: UUID, of owner: Phone) async {
        await push.rooms.groupsLoaded([cloudRecord(group)], userRecordName: "_" + name) { _ in owner.cloudInvites[group] }
    }

    func flash(_ text: String, _ group: UUID, isCloud: Bool = false) async throws {
        let record = if isCloud { cloudRecord(group) }
        else if owned.contains(where: { $0.group == group }) { CKRecord(recordType: .group, recordID: .init(recordName: group.uuidString)) }
        else { CKRecord(recordType: "PhoneGroup", recordID: .init(recordName: try #require(row(group)).cameraID)) }
        try await media.enqueue(PhonePayload(bytes: Data(text.utf8), type: 1, targets: push.sendTargets(for: record),
                                             sender: name, toEveryone: true))
    }

    /// Every flash this phone shows, so a duplicate appears twice.
    var flashes: [String] {
        let files = FileManager.default.enumerator(at: inbox, includingPropertiesForKeys: [.isRegularFileKey])?.compactMap { $0 as? URL } ?? []
        return files.compactMap { try? Data(contentsOf: $0) }.map { String(decoding: $0, as: UTF8.self) }.sorted()
    }

    func cleanUp() {
        media.stop()
        defaults.removePersistentDomain(forName: suite)
        try? FileManager.default.removeItem(at: scratch)
    }
}

@MainActor
@Suite("Group rooms", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
struct GroupRoomTests {
    @Test("Derived values and sealed formats match the vector shared with Android and the relay")
    func formatsMatchFixture() throws {
        struct Vector: Decodable {
            let group: UUID
            let ownerPrivate, ownerPublic, memberPrivate, memberPublic: String
            let epoch: UInt32
            let room, admin, roomKey, standing, selfKey, card, cardOwner, inbox, inboxOwner, invite, grantKey: String
            let userRecordName, iCloudTag, grantBox, cardName: String
            let cardFlags: UInt8
            let cardGeneration: Int64
            let cardBox, packet, envelope: String
            let packetID: UUID
            let sent: Int64
            let offer, hello, cloudInvite: String
        }
        func hex(_ text: String) -> Data {
            Data(stride(from: 0, to: text.count, by: 2).map { offset in
                let start = text.index(text.startIndex, offsetBy: offset)
                return UInt8(text[start ..< text.index(start, offsetBy: 2)], radix: 16)!
            })
        }
        let repository = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let v = try JSONDecoder().decode(Vector.self, from: Data(contentsOf: repository.appendingPathComponent("fixtures/group-room.json")))
        let ownerPublic = hex(v.ownerPublic), memberPublic = hex(v.memberPublic)
        let owner = GroupRoom.Secrets(secret: hex(v.ownerPrivate), group: v.group, owner: ownerPublic)
        let member = GroupRoom.Secrets(secret: hex(v.memberPrivate), group: v.group, owner: ownerPublic)
        #expect(owner.room.pushBase64 == v.room)
        #expect(owner.admin == v.admin)
        #expect(owner.roomKey(v.epoch) == hex(v.roomKey))
        #expect(owner.standing(v.epoch) == hex(v.standing))
        #expect(owner.selfGrantKey == hex(v.selfKey))
        #expect(member.card == v.card)
        #expect(member.credential == v.cardOwner)
        #expect(member.inbox(v.epoch).pushBase64 == v.inbox)
        #expect(member.inboxCredential(v.epoch) == v.inboxOwner)
        let invitation = GroupRoom.Invitation(secret: hex(v.standing))
        #expect(invitation.id == v.invite)
        #expect(invitation.grantKey == hex(v.grantKey))
        #expect(GroupRoom.iCloudTag(v.userRecordName, room: owner.room) == hex(v.iCloudTag))

        let grant = GroupRoom.Grant(room: owner.room, epoch: v.epoch, key: hex(v.roomKey))
        #expect(try GroupRoom.Grant.open(v.grantBox, key: invitation.grantKey) == grant)
        #expect(try GroupRoom.Grant.open(grant.seal(invitation.grantKey), key: invitation.grantKey) == grant)

        let card = try GroupRoom.Card.open(v.cardBox, key: hex(v.roomKey), id: v.card)
        #expect(card == GroupRoom.Card(epoch: v.epoch, isOwner: v.cardFlags & 1 != 0, isCloud: v.cardFlags & 2 != 0, peer: memberPublic,
                                       inbox: member.inbox(v.epoch), generation: v.cardGeneration, iCloudTag: hex(v.iCloudTag), name: v.cardName))
        #expect(try GroupRoom.Card.open(card.seal(hex(v.roomKey), id: v.card), key: hex(v.roomKey), id: v.card) == card)
        #expect(throws: (any Error).self) { try GroupRoom.Card.open(v.cardBox, key: hex(v.roomKey), id: v.room) }

        let inbox = member.inbox(v.epoch)
        let envelope = try GroupRoom.Envelope.open(v.envelope, key: hex(v.roomKey), inbox: inbox)
        #expect(envelope.box == hex(v.packet).pushBase64)
        #expect(try GroupRoom.Envelope.open(envelope.seal(hex(v.roomKey), inbox: inbox), key: hex(v.roomKey), inbox: inbox) == envelope)

        let offer = GroupRoom.Offer(group: v.group, generation: v.cardGeneration, secret: hex(v.standing), id: v.packetID, sent: v.sent)
        #expect(offer.encoded == hex(v.offer))
        #expect(try GroupRoom.Offer.decode(hex(v.offer), now: v.sent) == offer)
        let hello = GroupRoom.Hello(kind: .joined, group: v.group, id: v.packetID, sent: v.sent)
        #expect(hello.encoded == hex(v.hello))
        #expect(try GroupRoom.Hello.decode(hex(v.hello), now: v.sent) == hello)
        let cloud = GroupRoom.CloudInvite(secret: hex(v.standing), owner: ownerPublic)
        #expect(cloud.encoded == hex(v.cloudInvite))
        #expect(try GroupRoom.CloudInvite(decoding: hex(v.cloudInvite)) == cloud)
    }

    @Test("The largest flash pointer and the longest name still fit in one push")
    func largestPacketsFit() throws {
        let key = Curve25519.KeyAgreement.PrivateKey(), peer = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let pointer = PeerDriveMedia(type: 4, group: UUID(), generation: PhoneMembership.directGeneration, toOwner: false, id: UUID(),
                                     sent: PeerDriveMedia.nowMS, size: PeerDriveMedia.maximum, contentKey: Data(repeating: 7, count: 32),
                                     fileID: "cks_" + String(repeating: "a", count: 124), senderName: String(repeating: "n", count: 64))
        let box = try GroupRoom.Envelope(sender: key.publicKey.rawRepresentation, box: PeerChannel(local: key, peer: peer).sealBytes(pointer.encode()))
            .seal(Data(repeating: 1, count: 32), inbox: Data(repeating: 2, count: 32))
        #expect(box.utf8.count <= 512)
        let card = GroupRoom.Card(epoch: .max, peer: peer, inbox: Data(repeating: 2, count: 32), generation: PhoneMembership.maxGeneration,
                                  name: String(repeating: "👋", count: 40))
        let id = Data(repeating: 3, count: 32).pushBase64
        let opened = try GroupRoom.Card.open(card.seal(Data(repeating: 1, count: 32), id: id), key: Data(repeating: 1, count: 32), id: id)
        #expect(opened.name.utf8.count <= 64 && !opened.name.isEmpty)
    }

    /// An owner, a first member and a second one who joins while the owner's phone is off.
    private func groupOfThree(_ relay: Relay) async throws -> (owner: Phone, anna: Phone, ben: Phone, group: UUID) {
        let owner = try Phone("Owner", relay), anna = try Phone("Anna", relay), ben = try Phone("Ben", relay)
        let group = owner.own("Trip")
        try await anna.join(owner.link(group))
        await relay.settle()
        let link = try await owner.link(group)
        await relay.settle()
        owner.turnOff()
        try await ben.join(link)
        return (owner, anna, ben, group)
    }

    @Test("Somebody who joins while the owner's phone is off exchanges flashes with everyone at once")
    func joinWhileOwnerIsOff() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        // Joining is complete when the call returns, and the owner has not done anything.
        #expect(ben.row(group)?.state == .member)
        #expect(ben.members(group) == ["Owner", "Anna"])
        // Ben sends before Anna has heard of Ben.
        try await ben.flash("from Ben", group)
        await relay.settle()
        #expect(anna.flashes == ["from Ben"])
        #expect(anna.members(group) == ["Owner", "Ben"])
        try await anna.flash("from Anna", group)
        await relay.settle()
        #expect(ben.flashes == ["from Anna"])

        // The owner's phone gets both later, and does not send them to anybody a second time.
        #expect(owner.flashes.isEmpty)
        owner.turnOn()
        await relay.settle()
        #expect(owner.flashes == ["from Anna", "from Ben"])
        #expect(owner.members(group) == ["Anna", "Ben"])
        try await owner.flash("from Owner", group)
        await relay.settle()
        #expect(anna.flashes == ["from Ben", "from Owner"])
        #expect(ben.flashes == ["from Anna", "from Owner"])
        #expect(relay.uploads == 3)
        // Everybody confirmed, so the uploads are gone.
        #expect(relay.blobs.isEmpty)
    }

    @Test("A sender reaches somebody who joined after the sender last looked")
    func senderFindsNewMember() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (_, anna, ben, group) = try await groupOfThree(relay)
        // Nothing has been delivered to Anna yet, so only reading the room again shows Ben.
        #expect(!anna.members(group).contains("Ben"))
        try await anna.flash("hello Ben", group)
        await relay.settle()
        #expect(ben.flashes == ["hello Ben"])
    }

    @Test("A link admits one phone, also while the owner's phone is off")
    func linkWorksOnce() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let owner = try Phone("Owner", relay), ben = try Phone("Ben", relay), eve = try Phone("Eve", relay)
        let group = owner.own("Trip")
        let link = try await owner.link(group)
        await relay.settle()
        owner.turnOff()
        try await ben.join(link)
        await #expect(throws: PushError.self) { try await eve.join(link) }
        await relay.settle()
        owner.turnOn()
        await relay.settle()
        #expect(eve.row(group) == nil)
        #expect(owner.members(group) == ["Ben"])
        #expect(owner.push.storedLinks(for: group).isEmpty)
        // Opening it again on the same phone changes nothing.
        try await ben.join(link)
        #expect(ben.row(group)?.state == .member)
    }

    @Test("A lost reply does not use up the link")
    func lostJoinReply() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let owner = try Phone("Owner", relay), ben = try Phone("Ben", relay)
        let group = owner.own("Trip")
        let link = try await owner.link(group)
        await relay.settle()
        owner.turnOff()
        var losses = 1
        relay.afterRoom = { request in
            guard request.action == "join", losses > 0 else { return }
            losses -= 1
            throw URLError(.networkConnectionLost)
        }
        try await ben.join(link)
        #expect(losses == 0)
        #expect(ben.row(group)?.state == .member)
        #expect(relay.rooms.values.first?.cards.count == 2)
    }

    @Test("A flash from an unknown member waits until the room can be read")
    func unknownSenderIsHeld() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (_, anna, ben, group) = try await groupOfThree(relay)
        try await ben.flash("early", group)
        relay.beforeRoom = { _ in throw URLError(.timedOut) }
        await relay.settle()
        #expect(anna.flashes.isEmpty)
        relay.beforeRoom = { _ in }
        anna.launch()
        await relay.settle()
        #expect(anna.flashes == ["early"])
    }

    @Test("Somebody who joined while the room could not be read gets the flash later")
    func missedMember() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (_, anna, ben, group) = try await groupOfThree(relay)
        relay.beforeRoom = { _ in throw URLError(.timedOut) }
        try await anna.flash("for everyone", group)
        #expect(relay.uploads == 1 && ben.flashes.isEmpty)
        relay.beforeRoom = { _ in }
        anna.media.refresh()
        await relay.settle()
        #expect(ben.flashes == ["for everyone"])
        #expect(relay.uploads == 1)
    }

    @Test("An expired room is opened again with a new key, and nobody loses the group")
    func expiredRoom() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        let oldKeys = try #require(owner.push.rooms.state(group)).keys
        relay.rooms = [:]
        relay.invites = [:]
        for phone in relay.phones { phone.laterBy = 61 * 86400 }
        for phone in relay.phones {
            phone.launch()
            await relay.settle()
        }
        let state = try #require(owner.push.rooms.state(group))
        #expect(relay.rooms.count == 1 && state.keys.allSatisfy { key in !oldKeys.contains { $0.value == key.value } })
        #expect(anna.row(group)?.state == .member && ben.row(group)?.state == .member)
        owner.turnOff()
        try await anna.flash("still together", group)
        await relay.settle()
        #expect(ben.flashes == ["still together"])
    }

    @Test("A phone that leaves without a connection takes its card back later")
    func leavingOffline() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (_, anna, ben, group) = try await groupOfThree(relay)
        await relay.settle()
        ben.turnOff()
        try? await ben.push.endMembership(#require(ben.row(group)))
        await ben.finishWork()
        #expect(relay.rooms.values.first?.cards.count == 3)
        ben.turnOn()
        await relay.settle()
        #expect(relay.rooms.values.first?.cards.count == 2)
        #expect(ben.push.rooms.state(group) == nil && ben.members(group).isEmpty)
        await anna.push.rooms.sync(group)
        #expect(anna.members(group) == ["Owner"])
    }

    @Test("A link that an older app used is closed for everyone else, even if the relay was away")
    func olderAppUsesLink() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let owner = try Phone("Owner", relay), old = try Phone("Old", relay, hasRooms: false), eve = try Phone("Eve", relay)
        let group = owner.own("Trip")
        Current.cloudKitGroupsSubject.send([CKRecord(recordType: .group, recordID: .init(recordName: group.uuidString))])
        defer { Current.cloudKitGroupsSubject.send(nil) }
        let link = try await owner.link(group)
        relay.beforeRoom = { if $0.action == "revoke" { throw URLError(.timedOut) } }
        try await old.join(link)
        await relay.settle()
        #expect(owner.members(group) == ["Old"])
        relay.beforeRoom = { _ in }
        owner.launch()
        await relay.settle()
        await #expect(throws: PushError.self) { try await eve.join(link) }
        #expect(eve.row(group) == nil && owner.members(group) == ["Old"])
    }

    @Test("A removed member can neither read nor reach the group, and the others keep working")
    func removal() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        let staleRooms = ben.push.rooms
        let staleState = try #require(staleRooms.state(group))
        ben.turnOff()
        let row = try #require(owner.push.memberships().first { $0.group == group && $0.peer == ben.peer })
        try await owner.push.endMembership(row)
        await relay.settle()
        let room = try #require(relay.rooms.values.first)
        #expect(room.epoch == 1 && room.cards.count == 2)
        #expect(anna.members(group) == ["Owner"])
        #expect(anna.push.rooms.state(group)?.keys.first?.epoch == 1)
        // The inbox routes that Ben knew are gone.
        let known = staleState.cards.values.map(\.inbox.pushBase64)
        #expect(known.count == 2 && known.allSatisfy { relay.routes[$0] == nil })

        ben.turnOn()
        await relay.settle()
        #expect(ben.row(group) == nil && ben.push.rooms.state(group) == nil && ben.members(group).isEmpty)

        try await anna.flash("still here", group)
        await relay.settle()
        #expect(owner.flashes == ["still here"] && ben.flashes.isEmpty)

        // The same person can come back with a new link.
        let link = try await owner.link(group)
        try await ben.join(link)
        await relay.settle()
        try await ben.flash("back", group)
        await relay.settle()
        #expect(anna.flashes == ["back"])
        #expect(owner.members(group) == ["Anna", "Ben"])
    }

    @Test("Leaving takes effect for everybody without the owner's phone")
    func leaving() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        await relay.settle()
        #expect(anna.members(group).contains("Ben"))
        try? await ben.push.endMembership(#require(ben.row(group)))
        await relay.settle()
        #expect(ben.push.rooms.state(group) == nil)
        try await anna.flash("without Ben", group)
        await relay.settle()
        #expect(ben.flashes.isEmpty)
        #expect(!anna.members(group).contains("Ben"))
        owner.turnOn()
        await relay.settle()
        #expect(owner.members(group) == ["Anna"])
        #expect(owner.flashes == ["without Ben"])

        // The owner knew Anna, so the key changes when Anna leaves.
        try? await anna.push.endMembership(#require(anna.row(group)))
        await relay.settle()
        #expect(owner.members(group).isEmpty)
        #expect(relay.rooms.values.first?.epoch == 1)
    }

    @Test("Other members cannot act as the owner")
    func membersCannotGiveOrders() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (_, anna, ben, group) = try await groupOfThree(relay)
        await relay.settle()
        let row = try #require(anna.row(group))
        for action in [GroupSignal.Action.remove, .confirm] {
            let order = GroupSignal(action: action, group: group, generation: row.generation)
            #expect(try await ben.push.rooms.send(order.encode(), to: anna.peer, group: group, action: "group"))
        }
        await relay.settle()
        #expect(anna.row(group) == row)
        #expect(anna.push.rooms.state(group) != nil)
    }

    @Test("Phones without rooms still get everything through the owner's phone, once")
    func olderMember() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let owner = try Phone("Owner", relay), old = try Phone("Old", relay, hasRooms: false)
        let anna = try Phone("Anna", relay), ben = try Phone("Ben", relay)
        let group = owner.own("Trip")
        Current.cloudKitGroupsSubject.send([CKRecord(recordType: .group, recordID: .init(recordName: group.uuidString))])
        defer { Current.cloudKitGroupsSubject.send(nil) }
        for phone in [old, anna, ben] {
            try await phone.join(owner.link(group))
            await relay.settle()
        }
        #expect(owner.members(group) == ["Old", "Anna", "Ben"])
        #expect(old.row(group)?.state == .member)
        try await old.flash("old phone", group)
        await relay.settle()
        for phone in [owner, anna, ben] { #expect(phone.flashes == ["old phone"]) }
        try await ben.flash("new phone", group)
        await relay.settle()
        for phone in [owner, anna] { #expect(phone.flashes == ["new phone", "old phone"]) }
        #expect(old.flashes == ["new phone"])
    }

    @Test("A group from before rooms existed gets one, and then works without the owner's phone")
    func upgrade() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        relay.beforeRoom = { _ in throw PushError.rejected(404) }
        let owner = try Phone("Owner", relay), anna = try Phone("Anna", relay), ben = try Phone("Ben", relay)
        let group = owner.own("Trip")
        Current.cloudKitGroupsSubject.send([CKRecord(recordType: .group, recordID: .init(recordName: group.uuidString))])
        defer { Current.cloudKitGroupsSubject.send(nil) }
        for phone in [anna, ben] {
            try await phone.join(owner.link(group))
            await relay.settle()
            #expect(phone.row(group)?.state == .member)
        }
        #expect(anna.members(group) == ["Owner"])
        try await anna.flash("through the owner", group)
        await relay.settle()
        #expect(ben.flashes == ["through the owner"])

        relay.beforeRoom = { _ in }
        owner.launch()
        await relay.settle()
        owner.turnOff()
        #expect(anna.members(group) == ["Owner", "Ben"])
        try await ben.flash("direct", group)
        await relay.settle()
        #expect(anna.flashes == ["direct"])
    }

    @Test("A mixed group connects iCloud members and link members without the owner's phone")
    func mixedGroup() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let owner = try Phone("Owner", relay), cloe = try Phone("Cloe", relay), ben = try Phone("Ben", relay)
        let group = owner.own("Trip", isShared: true)
        owner.push.refresh()
        await relay.settle()
        await cloe.loadCloudGroup(group, of: owner)
        let link = try await owner.link(group)
        await relay.settle()
        owner.turnOff()
        try await ben.join(link)
        await relay.settle()
        // iCloud already connects Cloe and the owner, so only Ben is new for Cloe.
        #expect(cloe.members(group) == ["Ben"])
        #expect(ben.members(group) == ["Owner", "Cloe"])
        try await ben.flash("from Ben", group)
        try await cloe.flash("from Cloe", group, isCloud: true)
        await relay.settle()
        #expect(cloe.flashes == ["from Ben"] && ben.flashes == ["from Cloe"])

        owner.turnOn()
        await relay.settle()
        // The owner is told to leave Cloe out when it copies the flash to iCloud.
        let tag = GroupRoom.iCloudTag("_Cloe", room: try #require(owner.push.rooms.state(group)).room)
        #expect(owner.bridged.map(\.text) == ["from Ben"] && owner.bridged.first?.reached == [tag])
        #expect(owner.push.rooms.reachesCloudMember("_Cloe", group: group))
        #expect(!owner.push.rooms.reachesCloudMember("_Dan", group: group))
        #expect(owner.members(group) == ["Ben"])

        // Leaving the iCloud group ends the direct connection too.
        owner.push.rooms.cloudParticipantsChanged(group, userRecordNames: ["_Dan"])
        await cloe.push.rooms.groupsLoaded([], userRecordName: "_Cloe") { _ in nil }
        await relay.settle()
        #expect(ben.members(group) == ["Owner"])
        #expect(cloe.push.rooms.state(group) == nil && cloe.members(group).isEmpty)
    }

    @Test("Deleting a group closes its room")
    func deletedGroup() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, _, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        owner.owned = []
        owner.push.rooms.groupDeleted(group)
        await relay.settle()
        #expect(relay.rooms.isEmpty && owner.push.rooms.state(group) == nil)
        await anna.push.rooms.sync(group)
        #expect(anna.push.rooms.state(group) == nil && anna.members(group) == ["Owner"])
    }

    @Test("A new identity key keeps the member reachable for everyone")
    func keyRotation() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        for phone in [ben, owner] {
            phone.oldKey = phone.key
            phone.key = Curve25519.KeyAgreement.PrivateKey()
            // Nobody knows the new key yet, and the card still names the old one.
            try await phone.flash("early " + phone.name, group)
            await relay.settle()
            phone.launch()
            await relay.settle()
        }
        #expect(anna.flashes == ["early Ben", "early Owner"])
        #expect(ben.flashes == ["early Owner"] && owner.flashes == ["early Ben"])
        #expect(relay.rooms.count == 1)
        #expect(anna.members(group) == ["Owner", "Ben"])
        #expect(ben.members(group) == ["Owner", "Anna"])
        try await ben.flash("new key", group)
        await relay.settle()
        #expect(anna.flashes == ["early Ben", "early Owner", "new key"] && owner.flashes == ["early Ben", "new key"])
        try await anna.flash("answer", group)
        await relay.settle()
        #expect(ben.flashes == ["answer", "early Owner"] && owner.flashes == ["answer", "early Ben", "new key"])
    }

    @Test("A member whose new identity key the owner only knows from the room misses nothing")
    func ownerMissesKeyRotation() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        // Also somebody who joined through the room can reach the owner directly.
        let direct = try PeerChannel(local: owner.key, peer: ben.peer).incoming
        #expect(relay.routes[direct] != nil)
        relay.routes[direct] = nil
        ben.oldKey = ben.key
        ben.key = Curve25519.KeyAgreement.PrivateKey()
        ben.launch()
        await relay.settle()
        anna.turnOff()
        let row = try #require(owner.push.memberships().first { $0.group == group && $0.peer == anna.peer })
        ben.waitsForPushes = true
        try await owner.push.endMembership(row)
        await relay.settle()
        // Ben moves to a new inbox while this flash is on its way to the old one.
        try await owner.flash("on its way", group)
        await relay.settle()
        ben.waitsForPushes = false
        await relay.settle()
        #expect(ben.push.rooms.state(group)?.keys.first?.epoch == 1)
        #expect(ben.flashes == ["on its way"])
        try await owner.flash("after removal", group)
        await relay.settle()
        try await ben.flash("reply", group)
        await relay.settle()
        #expect(ben.flashes == ["after removal", "on its way"] && owner.flashes == ["reply"])
        try await owner.push.tapGroup(#require(owner.push.memberships().first { $0.group == group && $0.state == .member }))
        await relay.settle()
        #expect(ben.lastResult == .newData)
    }

    @Test("A member whose key change was never confirmed misses nothing")
    func unconfirmedKeyRotation() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, _, ben, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        ben.waitsForPushes = true
        ben.oldKey = ben.key
        ben.key = Curve25519.KeyAgreement.PrivateKey()
        ben.launch()
        await relay.settle()
        // The owner has moved to the new key, but its confirmation is lost.
        relay.losePushes(to: ben)
        ben.waitsForPushes = false
        try await owner.flash("to the new key", group)
        await relay.settle()
        #expect(ben.flashes == ["to the new key"])
        try await owner.push.tapGroup(#require(owner.push.memberships().first { $0.group == group && $0.peer == ben.peer }))
        await relay.settle()
        #expect(ben.lastResult == .newData)
        try await ben.flash("reply", group)
        await relay.settle()
        #expect(owner.flashes == ["reply"])
    }

    @Test("Flashes sent halfway through a key change arrive, although some members only know the new key")
    func halfwayThroughKeyRotation() async throws {
        let relay = Relay()
        defer { relay.cleanUp() }
        let (owner, anna, ben, group) = try await groupOfThree(relay)
        owner.turnOn()
        await relay.settle()
        for phone in [ben, owner] {
            phone.oldKey = phone.key
            phone.key = Curve25519.KeyAgreement.PrivateKey()
            // The others learn the new key, but their confirmation does not get through yet.
            phone.waitsForPushes = true
            phone.launch()
            await relay.settle()
            try await phone.flash("halfway " + phone.name, group)
            await relay.settle()
        }
        #expect(anna.flashes == ["halfway Ben", "halfway Owner"])
        #expect(owner.flashes == ["halfway Ben"])
        for phone in [ben, owner] { phone.waitsForPushes = false }
        await relay.settle()
        #expect(ben.flashes == ["halfway Owner"] && owner.flashes == ["halfway Ben"])
        try await anna.flash("answer", group)
        await relay.settle()
        #expect(ben.flashes == ["answer", "halfway Owner"] && owner.flashes == ["answer", "halfway Ben"])
    }
}
