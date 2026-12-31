// PhoneGroups.swift

import CloudKit
import CryptoKit
import Foundation

nonisolated let phoneClockSkewSeconds: Int64 = 86_400

/// Single shared timestamp-window policy for every cross-platform peer protocol packet
/// (`FPG1`, `FPK1`, `FPK2`, `PeerNotice`, `FPD0`, `FPD1`, `FPD2`, `FPD3`) (F174).
nonisolated enum PeerPacketClock {
    static let pastWindowSeconds: Int64 = 86_400
    static let futureSkewSeconds: Int64 = phoneClockSkewSeconds
    static let pastWindowMS: Int64 = pastWindowSeconds * 1_000
    static let futureSkewMS: Int64 = futureSkewSeconds * 1_000

    static func isValidSeconds(_ sentAt: Int64, now: Int64) -> Bool {
        let lower = now >= Int64.min + pastWindowSeconds ? now - pastWindowSeconds : Int64.min
        let upper = now <= Int64.max - futureSkewSeconds ? now + futureSkewSeconds : Int64.max
        return (lower...upper).contains(sentAt)
    }

    static func isValidMilliseconds(_ sentMS: Int64, now: Int64) -> Bool {
        let lower = now >= Int64.min + pastWindowMS ? now - pastWindowMS : Int64.min
        let upper = now <= Int64.max - futureSkewMS ? now + futureSkewMS : Int64.max
        return (lower...upper).contains(sentMS)
    }
}

/// Drops only Cc controls and bidi overrides/isolates. Cf joiners such as ZWJ stay, exactly like Kotlin's
/// `isISOControl` filter, so titles round-trip byte-for-byte between platforms (#85 G1_089).
nonisolated func isFilteredTitleScalar(_ scalar: Unicode.Scalar) -> Bool {
    scalar.properties.generalCategory == .control || (0x202a...0x202e).contains(scalar.value)
        || (0x2066...0x2069).contains(scalar.value)
}

/// Explicit cross-platform edge-trim predicate matching Android `PhoneGroups.kt` and web `open.js` (F177).
/// Trims all Unicode whitespace (`Zs`/`Zl`/`Zp` and ASCII whitespace) plus `U+200B` (ZERO WIDTH SPACE)
/// and `U+FEFF` (BOM) so leading/trailing boundaries normalize identically across platforms.
nonisolated func isTitleTrimScalar(_ scalar: Unicode.Scalar) -> Bool {
    scalar.properties.isWhitespace || scalar.value == 0x200B || scalar.value == 0xFEFF
}

nonisolated func trimTitleEdges(_ value: String) -> String {
    let scalars = value.unicodeScalars
    guard let start = scalars.firstIndex(where: { !isTitleTrimScalar($0) }) else { return "" }
    var end = scalars.endIndex
    while end > start {
        let prev = scalars.index(before: end)
        if !isTitleTrimScalar(scalars[prev]) { break }
        end = prev
    }
    return String(scalars[start..<end])
}

/// Maximum normalized group title byte length: `32 (owner) + 53 (FPG1 header) + 109 = 194` raw bytes
/// (`<= 259` unpadded base64url chars), matching `invites/index.js` `?group=` and `PhoneGroupLink` limits (F082).
nonisolated let maxNormalizedGroupTitleBytes = 109

nonisolated func normalizeGroupTitle(_ value: String?) -> String {
    let filtered = (value ?? "").unicodeScalars.filter { !isFilteredTitleScalar($0) }
    let name = trimTitleEdges(String(String.UnicodeScalarView(filtered)))
    var prefix = name.utf8.prefix(maxNormalizedGroupTitleBytes)
    while String(bytes: prefix, encoding: .utf8) == nil { prefix = prefix.dropLast() }
    let short = trimTitleEdges(String(decoding: prefix, as: UTF8.self))
    return short.isEmpty ? "Group" : short
}

/// Shared with Android mergeMembershipHistory (#85 C0131): the newer generation wins; at equal
/// generations closed > member > joining > invited, and the later row wins a full tie.
nonisolated func mergeMembershipHistory(_ rows: [PhoneMembership]) -> [PhoneMembership] {
    func rank(_ state: PhoneMembership.State) -> Int {
        switch state {
        case .invited: 0
        case .joining: 1
        case .member: 2
        case .closed: 3
        }
    }
    var merged = [PhoneMembership.ID: PhoneMembership]()
    var order = [PhoneMembership.ID]()
    for row in rows {
        if merged[row.id] == nil { order.append(row.id) }
        guard let old = merged[row.id] else {
            merged[row.id] = row
            continue
        }
        if row.generation > old.generation || row.generation == old.generation && rank(row.state) >= rank(old.state) {
            merged[row.id] = row
        }
    }
    return order.compactMap { merged[$0] }
}

nonisolated struct PhoneMembership: Codable, Equatable, Identifiable {
    enum State: String, Codable { case invited, joining, member, closed }
    struct ID: Hashable {
        let group: UUID
        let peer: Data
        let owned: Bool
    }
    let group: UUID
    var title: String
    let peer: Data
    let owned: Bool
    let generation: Int64
    var state: State
    // Link access authorizes just this row. It never adds a trusted nearby contact.
    var viaLink: Bool? = nil
    /// Local bookkeeping, never sent (#83 C0088). The local time this phone first stored this
    /// generation, capped by the generation itself so an honest invite keeps the sender's window.
    /// `generation` stays the row's identity and ordering stamp; expiry runs from here, so a
    /// future-stamped generation still lapses one window after this phone first saw it.
    /// Rows saved before this field existed decode as nil and read as `min(generation, now)`.
    var firstSeen: Int64? = nil
    /// Latched once a pending row is seen expired, so a later backwards clock jump cannot revive it.
    var lapsed: Bool? = nil
    /// Local bookkeeping, never sent (F079): the newest `.update` signal `sentAt` applied to `title`,
    /// so out-of-order older title updates never regress a newer group name.
    var titleSentAt: Int64? = nil
    /// An edge to another member, made from the group's room and never stored.
    var isDirect: Bool? = nil
    var id: ID { .init(group: group, peer: peer, owned: owned) }

    static let pendingWindowMS: Int64 = 86_400_000
    /// Strict upper bound so `generation + pendingWindowMS` and `generation + 1` never overflow Int64 (F204).
    static let maxGeneration: Int64 = Int64.max - pendingWindowMS - 1

    /// Rows compare by what the two phones share. The local expiry bookkeeping is left out, so a
    /// row captured before `rows(_:)` clamped or latched it still matches the stored copy.
    static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.group == rhs.group && lhs.title == rhs.title && lhs.peer == rhs.peer && lhs.owned == rhs.owned
            && lhs.generation == rhs.generation && lhs.state == rhs.state && lhs.viaLink == rhs.viaLink
            && lhs.isDirect == rhs.isDirect
    }

    /// Both ends of a direct edge use this generation. Memberships use a time in milliseconds.
    static let directGeneration: Int64 = 1

    var sendsToOwner: Bool { !owned && isDirect != true }

    /// Whether a packet with these fields belongs to this edge.
    func matches(group: UUID, generation: Int64, toOwner: Bool, inbound: Bool) -> Bool {
        self.group == group && self.generation == generation && state == .member
            && (isDirect == true || (owned == toOwner) == inbound)
    }

    var cameraID: String { "phone.\(peer.pushBase64).\(group.uuidString)" }

    // View model for the existing camera grid. Never inserted into the CloudKit group store.
    @MainActor var displayRecord: CKRecord {
        let record = CKRecord(recordType: "PhoneGroup", recordID: .init(recordName: cameraID))
        record[GroupKey.name] = title
        return record
    }

    /// The persisted first-seen time pulled back to `now`, the clamp-to-now rule the other #83
    /// timers use: a stamp written while the clock ran ahead counts from the correction instead.
    func seen(_ now: Int64) -> Int64 { min(firstSeen ?? generation, now) }

    /// Local elapsed time since `seen`, never negative. Once latched, a pending row stays expired.
    /// Closed tombstones keep expiring by generation so they still block stale signals for as long as before.
    func expired(_ now: Int64) -> Bool {
        switch state {
        case .member: return false
        case .closed: return now >= Self.pendingWindowMS && generation < now - Self.pendingWindowMS
        case .invited, .joining:
            if lapsed == true { return true }
            let (elapsed, overflow) = now.subtractingReportingOverflow(seen(now))
            return overflow || elapsed > Self.pendingWindowMS
        }
    }

    /// The row as `rows(_:)` persists it at `now`: first-seen filled in and clamped, expiry latched.
    func settled(_ now: Int64) -> Self {
        var row = self
        row.firstSeen = seen(now)
        if expired(now) { row.lapsed = true }
        return row
    }

    func sameClock(_ other: Self) -> Bool { firstSeen == other.firstSeen && lapsed == other.lapsed }

    func signal(_ action: GroupSignal.Action) -> GroupSignal {
        GroupSignal(action: action, group: group, generation: generation,
                    title: action == .invite || action == .update ? title : "")
    }
}

nonisolated extension PhoneMembership {
    init(direct peer: Data, group: UUID, title: String) {
        self.init(group: group, title: title, peer: peer, owned: false, generation: Self.directGeneration,
                  state: .member, viaLink: true, isDirect: true)
    }
}

/// The encrypted hint uses one byte for the kind, leaving 109 bytes for the sender.
nonisolated struct FlashPreview: Codable, Equatable, Sendable {
    let sender: String
    let video: Bool

    /// Default profile and device labels never name a sender, in any letter case.
    static let defaultNames: Set<String> = ["-", "flashpaper", "flashpaper user", "flashpaper member", "iphone", "ipad", "android"]

    init(sender: String?, type: UInt8) {
        self.sender = Self.normalizedSender(sender)
        video = type == 3 || type == 4
    }

    /// Matches FlashPreview.from in PhoneGroups.kt; both run fixtures/sender-names.json.
    /// Drop every Cc and Cf scalar except the ZWNJ/ZWJ joiners that emoji and scripts need,
    /// trim, keep at most 109 UTF-8 bytes, trim again, then reject default names. Long names
    /// are shortened, never discarded.
    static func normalizedSender(_ name: String?) -> String {
        let short = truncated(senderFiltered(name))
        return defaultNames.contains(short.lowercased()) ? "" : short
    }

    /// Cc and Cf scalars are invisible in a notification and only ever spoof a name. ZWNJ (U+200C)
    /// and ZWJ (U+200D) stay so joined emoji and scripts render as typed (#84 C0097, #85 G1_089).
    nonisolated static func isFilteredSenderScalar(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.properties.generalCategory {
        case .control: true
        case .format: scalar.value != 0x200C && scalar.value != 0x200D
        default: false
        }
    }

    private static func senderFiltered(_ name: String?) -> String {
        let filtered = (name ?? "").unicodeScalars.filter { !isFilteredSenderScalar($0) }
        return String(String.UnicodeScalarView(filtered)).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func groupTitle(_ title: String?) -> String {
        let filtered = filtered(title)
        return truncated(filtered == "-" || filtered == "Flashpaper" ? "" : filtered)
    }

    private static func filtered(_ name: String?) -> String {
        let filtered = (name ?? "").unicodeScalars.filter { !isFilteredTitleScalar($0) }
        return String(String.UnicodeScalarView(filtered)).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func truncated(_ name: String) -> String {
        var prefix = name.utf8.prefix(109)
        while String(bytes: prefix, encoding: .utf8) == nil { prefix = prefix.dropLast() }
        return String(decoding: prefix, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var encoded: String { (video ? "V" : "P") + sender }
}

/// FPG1 is inside the same authenticated box as a tap. The 53-byte header and up
/// to 110 UTF-8 bytes fit the relay's existing 256-character ciphertext limit.
nonisolated struct GroupSignal: Codable, Equatable {
    enum Action: UInt8, Codable {
        case invite = 1, join, confirm, leave, remove, sendTap, groupTap, sendMedia, groupMedia, update
        var toOwner: Bool { self == .join || self == .leave || self == .sendTap || self == .sendMedia }
        var isMedia: Bool { self == .sendMedia || self == .groupMedia }
        var delivery: String { isMedia || self == .sendTap || self == .groupTap ? "notify" : "group" }
    }

    let action: Action
    let group: UUID
    let generation: Int64
    var title = ""
    var sentAt = Int64(Date().timeIntervalSince1970)
    var id = UUID()
    var preview: FlashPreview?

    func encode() throws -> Data {
        let payload = preview?.encoded ?? title
        guard (1...PhoneMembership.maxGeneration).contains(generation),
              title.utf8.count <= 110, payload.utf8.count <= 110, preview == nil || action.isMedia,
              action == .invite || action == .update ? !trimTitleEdges(title).isEmpty : title.isEmpty
        else { throw PushError.invalid }
        var data = Data("FPG1".utf8)
        data.append(action.rawValue)
        withUnsafeBytes(of: sentAt.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: id.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: group.uuid) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: generation.bigEndian) { data.append(contentsOf: $0) }
        data.append(contentsOf: payload.utf8)
        return data
    }

    static func decode(_ data: Data, now: Int64) throws -> Self {
        guard (53...163).contains(data.count), data.prefix(4) == Data("FPG1".utf8),
              let action = Action(rawValue: data[data.startIndex + 4]),
              let name = String(data: data.dropFirst(53), encoding: .utf8)
        else { throw PushError.invalid }
        var preview: FlashPreview?
        if action.isMedia && !name.isEmpty {
            guard name.first == "P" || name.first == "V" else { throw PushError.invalid }
            preview = FlashPreview(sender: String(name.dropFirst()), type: name.first == "V" ? 3 : 1)
        } else if action == .invite || action == .update ?
            trimTitleEdges(name).isEmpty : !name.isEmpty {
            throw PushError.invalid
        }
        // Pre-#85 clients sent titles without control/bidi filtering or a re-trim after the 110-byte cut.
        // Accept them and normalize on receive (#85 C0140); raw text is never stored.
        let title = action == .invite || action == .update ? normalizeGroupTitle(name) : ""
        return try data.withUnsafeBytes { bytes in
            let sent = Int64(bigEndian: bytes.loadUnaligned(fromByteOffset: 5, as: Int64.self))
            let generation = Int64(bigEndian: bytes.loadUnaligned(fromByteOffset: 45, as: Int64.self))
            guard PeerPacketClock.isValidSeconds(sent, now: now),
                  (1...PhoneMembership.maxGeneration).contains(generation)
            else { throw PushError.invalid }
            return Self(action: action, group: UUID(uuid: bytes.loadUnaligned(fromByteOffset: 29, as: uuid_t.self)),
                        generation: generation, title: title, sentAt: sent,
                        id: UUID(uuid: bytes.loadUnaligned(fromByteOffset: 13, as: uuid_t.self)), preview: preview)
        }
    }
}

nonisolated struct PendingDeparture: Codable, Equatable {
    let row: PhoneMembership
    let signal: GroupSignal
    var createdAt: Int64? = nil
    var firstNotFoundAt: Int64? = nil

    init(row: PhoneMembership, signal: GroupSignal, createdAt: Int64? = nil, firstNotFoundAt: Int64? = nil) {
        self.row = row
        self.signal = signal
        self.createdAt = createdAt
        self.firstNotFoundAt = firstNotFoundAt
    }

    func effectiveCreatedAt(now: Int64) -> Int64 {
        min(createdAt ?? signal.sentAt, now)
    }
}

nonisolated struct GroupEffect {
    var entry: PhoneMembership
    var replies: [(PhoneMembership, GroupSignal.Action)] = []
    var message: String?
    var preview: FlashPreview?

    func notificationBody(peerLabel: String) -> String? {
        guard let message else { return nil }
        let sender = preview.map { $0.sender.isEmpty ? "Someone" : $0.sender } ?? peerLabel
        return sender + " " + message
    }

    /// An invite creates a pending row only. Join and confirm must match the original
    /// invitation. Only the owner's phone fans out taps to its confirmed members.
    static func apply(_ signal: GroupSignal, from peer: Data, rows: [PhoneMembership], now: Int64,
                      allowPreemptiveRemove: Bool = true) -> Self? {
        guard (1...PhoneMembership.maxGeneration).contains(signal.generation) else { return nil }
        let cutoff = now >= PhoneMembership.pendingWindowMS ? now - PhoneMembership.pendingWindowMS : 0
        let match = rows.first { $0.group == signal.group && $0.owned == signal.action.toOwner && $0.peer == peer }
        // A cancellation can overtake the original offer on a sleeping phone (only from trusted paired phones).
        if signal.action == .remove, allowPreemptiveRemove, signal.generation >= cutoff,
           match == nil || (match?.generation ?? 0) < signal.generation {
            return Self(entry: PhoneMembership(group: signal.group, title: "", peer: peer, owned: false,
                                               generation: signal.generation, state: .closed))
        }
        if signal.action == .invite {
            guard signal.generation >= cutoff else { return nil }
            if let match, match.state == .member || match.generation >= signal.generation { return nil }
            let invite = PhoneMembership(group: signal.group, title: signal.title, peer: peer,
                                         owned: false, generation: signal.generation, state: .invited)
            return Self(entry: invite, message: "invited you to join.")
        }
        guard var row = match, row.generation == signal.generation, row.state != .closed else { return nil }
        switch signal.action {
        case .invite: return nil
        case .join:
            guard !row.expired(now), row.state == .invited || row.state == .member else { return nil }
            let message = row.state == .invited ? "joined your group." : nil
            row.state = .member
            return Self(entry: row, replies: [(row, .confirm)], message: message)
        case .confirm:
            guard row.state == .joining else { return nil }
            row.state = .member
            return Self(entry: row, message: "confirmed your membership.")
        case .remove, .leave:
            row.state = .closed
            return Self(entry: row)
        case .update:
            // Pending invitations follow renames too, so a later confirm never restores a stale title (#85 C0125).
            guard row.state == .member || row.state == .invited || row.state == .joining else { return nil }
            if let previousTitleSentAt = row.titleSentAt, signal.sentAt < previousTitleSentAt { return nil }
            row.title = signal.title
            row.titleSentAt = max(row.titleSentAt ?? Int64.min, signal.sentAt)
            return Self(entry: row)
        case .sendMedia, .groupMedia:
            guard row.state == .member else { return nil }
            let media = signal.preview.map { $0.video ? "video" : "photo" } ?? "flash"
            return Self(entry: row, message: "sent a \(media).", preview: signal.preview)
        case .sendTap, .groupTap:
            guard row.state == .member else { return nil }
            let others = row.owned ? rows.filter {
                $0.owned && $0.group == row.group && $0.state == .member && $0.peer != peer
            } : []
            return Self(entry: row, replies: others.map { ($0, .groupTap) },
                        message: "sent a tap.")
        }
    }
}

extension PeerPush {
    private var nowMS: Int64 { Int64(membershipClock().timeIntervalSince1970 * 1000) }

    private func storageKey(_ key: Curve25519.KeyAgreement.PrivateKey) -> String {
        "peer.groups." + key.publicKey.rawRepresentation.pushBase64
    }

    private func departureStorageKey(_ key: Curve25519.KeyAgreement.PrivateKey) -> String {
        "peer.departures." + key.publicKey.rawRepresentation.pushBase64
    }

    func pendingDepartures(_ key: Curve25519.KeyAgreement.PrivateKey) -> [PendingDeparture] {
        guard let data = defaults.data(forKey: departureStorageKey(key)) else { return [] }
        return (try? JSONDecoder().decode([PendingDeparture].self, from: data)) ?? []
    }

    func saveDepartures(_ departures: [PendingDeparture], key: Curve25519.KeyAgreement.PrivateKey) {
        if departures.isEmpty {
            defaults.removeObject(forKey: departureStorageKey(key))
        } else if let data = try? JSONEncoder().encode(departures) {
            defaults.set(data, forKey: departureStorageKey(key))
        }
    }

    nonisolated static let departureMaxAgeSeconds: Int64 = 30 * 86_400
    nonisolated static let departureNotFoundMaxAgeSeconds: Int64 = 86_400
    nonisolated static let maxPendingDepartures = 256

    @discardableResult
    private func queueDeparture(for row: PhoneMembership, key: Curve25519.KeyAgreement.PrivateKey) -> PendingDeparture {
        let nowSec = nowMS / 1000
        let departure = PendingDeparture(row: row, signal: row.signal(row.owned ? .remove : .leave), createdAt: nowSec)
        var pending = pendingDepartures(key).filter { $0.row.id != row.id }
        pending.append(departure)
        if pending.count > Self.maxPendingDepartures {
            pending = Array(pending.suffix(Self.maxPendingDepartures))
        }
        saveDepartures(pending, key: key)
        return departure
    }

    private func updateDeparture(_ signalID: UUID, key: Curve25519.KeyAgreement.PrivateKey,
                                 mutate: (inout PendingDeparture) -> Void) {
        var list = pendingDepartures(key)
        guard let index = list.firstIndex(where: { $0.signal.id == signalID }) else { return }
        mutate(&list[index])
        saveDepartures(list, key: key)
    }

    private func completeDeparture(_ departure: PendingDeparture, key: Curve25519.KeyAgreement.PrivateKey) {
        let remaining = pendingDepartures(key).filter { $0.signal.id != departure.signal.id }
        saveDepartures(remaining, key: key)
        let now = nowMS
        let hasActiveMembership = rows(key).contains {
            $0.peer == departure.row.peer && $0.state != .closed && !$0.expired(now)
        }
        let hasPendingDeparture = remaining.contains { $0.row.peer == departure.row.peer }
        if departure.row.owned, !hasActiveMembership, !hasPendingDeparture {
            cleanupPairingMetadata(for: departure.row.peer, key: key)
            groupChanges.send()
        }
        revokeRouteIfUnused(for: departure.row.peer, key: key)
    }

    func retryDepartures() async {
        let nowSec = nowMS / 1000
        for key in activeIdentities() {
            for departure in pendingDepartures(key) {
                guard !Task.isCancelled,
                      activeIdentities().contains(where: { $0.publicKey.rawRepresentation == key.publicKey.rawRepresentation }) else { return }
                let created = departure.effectiveCreatedAt(now: nowSec)
                if departure.createdAt == nil || (departure.createdAt ?? 0) > nowSec {
                    updateDeparture(departure.signal.id, key: key) { $0.createdAt = created }
                }
                if nowSec - created >= Self.departureMaxAgeSeconds {
                    completeDeparture(departure, key: key)
                    continue
                }
                do {
                    var signal = departure.signal
                    signal.sentAt = max(signal.sentAt, nowSec)
                    try await transmit(departure.row, signal, key: key)
                    completeDeparture(departure, key: key)
                } catch is CancellationError {
                    return
                } catch PushError.unavailable, PushError.invalid {
                    completeDeparture(departure, key: key)
                } catch PushError.rejected(429) {
                    return
                } catch PushError.rejected(404) {
                    let first404 = min(departure.firstNotFoundAt ?? nowSec, nowSec)
                    if departure.firstNotFoundAt != first404 {
                        updateDeparture(departure.signal.id, key: key) { $0.firstNotFoundAt = first404 }
                    }
                    if nowSec - first404 >= Self.departureNotFoundMaxAgeSeconds {
                        completeDeparture(departure, key: key)
                    }
                } catch {
                    continue
                }
            }
        }
    }

    func rows(_ key: Curve25519.KeyAgreement.PrivateKey) -> [PhoneMembership] {
        guard let data = defaults.data(forKey: storageKey(key)),
              let stored = try? JSONDecoder().decode([PhoneMembership].self, from: data) else { return [] }
        // Persist the clamp and the expiry latch as soon as they are observed (#83 C0088). This is
        // bookkeeping only, so it is written without announcing a group change.
        let now = nowMS
        let settled = stored.map { $0.settled(now) }
        if !settled.elementsEqual(stored, by: { $0.sameClock($1) }), let next = try? JSONEncoder().encode(settled) {
            defaults.set(next, forKey: storageKey(key))
        }
        return settled
    }

    @discardableResult
    private func store(_ rows: [PhoneMembership], key: Curve25519.KeyAgreement.PrivateKey, consumedInvite: String? = nil) -> Bool {
        guard let data = try? JSONEncoder().encode(rows) else { return false }
        let previous = self.rows(key)
        let localPub = key.publicKey.rawRepresentation
        let survivingCacheKeys = Set(
            rows.filter { $0.state == .member }.map { ProfileCacheKey(row: $0, local: localPub) }
        )
        for old in previous where old.state == .member
            && !survivingCacheKeys.contains(ProfileCacheKey(row: old, local: localPub)) {
            profiles.remove(old, local: localPub)
        }
        // Clear pending link join payloads once a viaLink joining row confirms, closes, or is removed (F084).
        for row in rows where !row.owned && row.viaLink == true && row.state != .joining {
            clearPendingLinkJoin(for: row, key: key)
        }
        for old in previous where !old.owned && old.viaLink == true && old.state == .joining
            && !rows.contains(where: { $0.id == old.id && $0.generation == old.generation && $0.state == .joining }) {
            clearPendingLinkJoin(for: old, key: key)
        }
        defaults.set(data, forKey: storageKey(key))
        if let consumedInvite { removeCredential(for: consumedInvite) }
        for old in previous where old.state == .member
            && !rows.contains(where: { $0.id == old.id && $0.state == .member }) {
            rooms.ended(old)
        }
        groupChanges.send()
        resolvedMedia?.refresh()
        return true
    }

    @discardableResult
    func put(_ entry: PhoneMembership, key: Curve25519.KeyAgreement.PrivateKey, consumedInvite: String? = nil) -> Bool {
        let stored = rows(key)
        var entry = entry
        // The same generation keeps the clock this phone already holds for it; a new generation
        // (or a first store) starts its own (#83 C0088).
        if let old = stored.first(where: { $0.id == entry.id && $0.generation == entry.generation }) {
            entry.firstSeen = old.firstSeen
            entry.lapsed = old.lapsed
            if let oldTitleSent = old.titleSentAt {
                entry.titleSentAt = max(oldTitleSent, entry.titleSentAt ?? Int64.min)
            }
        } else {
            entry = entry.settled(nowMS)
        }
        let active = stored.filter { $0.id != entry.id && $0.state != .closed }
        var closed = stored.filter { $0.id != entry.id && $0.state == .closed && !$0.expired(nowMS) }
        if entry.state == .closed { closed.append(entry) }
        // Cap closed tombstones per peer to prevent unbounded UserDefaults bloat.
        var closedByPeer = [Data: [PhoneMembership]]()
        for row in closed { closedByPeer[row.peer, default: []].append(row) }
        let boundedClosed = closedByPeer.values.flatMap { list in
            list.sorted { $0.generation > $1.generation }.prefix(32)
        }
        let next = entry.state == .closed ? active + boundedClosed : active + [entry] + boundedClosed
        return store(next, key: key, consumedInvite: consumedInvite)
    }

    func replaceRows(_ rows: [PhoneMembership], key: Curve25519.KeyAgreement.PrivateKey) {
        _ = store(rows, key: key)
    }

    func discardGroups(with peer: Data, key: Curve25519.KeyAgreement.PrivateKey) {
        store(rows(key).filter { $0.peer != peer }, key: key)
    }

    func deliveryPeers(_ key: Curve25519.KeyAgreement.PrivateKey) -> Set<Data> {
        let now = nowMS
        return Set(peers(key)).union(
            rows(key).filter { $0.viaLink == true && $0.state != .closed && !$0.expired(now) }.map(\.peer)
        )
    }

    func memberships() -> [PhoneMembership] {
        let now = nowMS
        let keys = activeIdentities()
        let paired = keys.reduce(into: Set<Data>()) { $0.formUnion(peers($1)) }
        // Collect all raw rows (including .closed tombstones) across active identities BEFORE merging
        // history so a newer-or-equal-generation .closed tombstone under current suppresses an older
        // active legacy row even after current's pairedPhones entry is removed (F019).
        let all = keys.flatMap { rows($0) }
        return mergeMembershipHistory(all).filter {
            ($0.viaLink == true || paired.contains($0.peer)) && $0.state != .closed && !$0.expired(now)
        }
    }

    /// Reads every stored row so `rows(_:)` persists its first-seen clamp and expiry latch (#83 C0088).
    /// Runs on refresh, after a launch or a clock change, so the bookkeeping lands even if nothing else reads.
    func clampMembershipClock() {
        for key in activeIdentities() { _ = rows(key) }
    }

    func invitePhone(to group: UUID, peer: Data) async throws {
        let invite = try makeOffer(group: group, peer: peer)
        guard let key = pairedLocalKey(for: peer) else { throw PushError.unavailable }
        try await transmit(invite, .invite, key: key)
    }

    func nextInvitationGeneration(for group: UUID, key: Curve25519.KeyAgreement.PrivateKey, now: Int64) -> Int64 {
        let slot = "peer.invite.generation." + key.publicKey.rawRepresentation.pushBase64 + "." + group.uuidString
        let stored = (defaults.object(forKey: slot) as? NSNumber)?.int64Value ?? 0
        let ownedMax = rows(key).filter { $0.owned && $0.group == group }.map(\.generation).max() ?? 0
        let previous = min(max(stored, ownedMax), PhoneMembership.maxGeneration)
        let incremented = previous < PhoneMembership.maxGeneration ? previous + 1 : PhoneMembership.maxGeneration
        let clampedNow = min(now, PhoneMembership.maxGeneration)
        let next = min(PhoneMembership.maxGeneration, max(clampedNow, incremented))
        defaults.set(NSNumber(value: next), forKey: slot)
        return next
    }

    func syncGroupTitles(_ groups: [CKRecord]) {
        // Duplicate record names must never trap; the first owned record wins (#85 C0125).
        let owned = Dictionary(groups.filter(\.isOwnedByCurrentUser).compactMap { record in
            UUID(uuidString: record.recordID.recordName).map { ($0, record) }
        }, uniquingKeysWith: { first, _ in first })
        for key in activeIdentities() {
            var changed = [PhoneMembership]()
            let updated = rows(key).map { row -> PhoneMembership in
                guard row.owned, row.state == .member || row.state == .invited, let group = owned[row.group] else { return row }
                var next = row
                next.title = normalizeGroupTitle(group[GroupKey.name] as? String)
                if next != row { changed.append(next) }
                return next
            }
            guard !changed.isEmpty else { continue }
            replaceRows(updated, key: key)
            for row in changed {
                Task { try? await self.transmit(row, .update, key: key) }
            }
        }
    }

    func makeOffer(group: UUID, peer: Data) throws -> PhoneMembership {
        try makeOfferResult(group: group, peer: peer).membership
    }

    func makeOfferResult(group: UUID, peer: Data) throws -> (membership: PhoneMembership, newlyCreated: Bool) {
        guard let key = pairedLocalKey(for: peer),
              let record = Current.cloudKitGroupsSubject.value?.first(where: {
                  $0.isOwnedByCurrentUser && UUID(uuidString: $0.recordID.recordName) == group
              }) else { throw PushError.unavailable }
        let old = rows(key).first { $0.owned && $0.group == group && $0.peer == peer }
        if let old, old.state == .member { return (old, false) }
        if let old, old.state == .invited, !old.expired(nowMS) {
            // A re-sent invitation always carries the current normalized title (#85 G1_088)
            // without marking a pre-existing invitation as newly created (F092).
            var refreshed = old
            refreshed.title = normalizeGroupTitle(record[GroupKey.name] as? String)
            if refreshed != old { put(refreshed, key: key) }
            return (refreshed, false)
        }
        let title = normalizeGroupTitle(record[GroupKey.name] as? String)
        let invite = PhoneMembership(group: group, title: title, peer: peer, owned: true,
                                     generation: nextInvitationGeneration(for: group, key: key, now: nowMS), state: .invited)
        put(invite, key: key)
        return (invite, true)
    }

    /// Removes a newly created provisional invitation row if the pairing session is cancelled or times out.
    func discardProvisional(_ row: PhoneMembership) {
        guard row.state == .invited else { return }
        for key in activeIdentities() {
            let current = rows(key)
            guard current.contains(where: { $0.id == row.id && $0.generation == row.generation && $0.state == .invited }) else { continue }
            replaceRows(current.filter { !($0.id == row.id && $0.generation == row.generation && $0.state == .invited) }, key: key)
        }
    }

    func receiveOffer(_ data: Data, peer: Data) throws -> PhoneMembership {
        try receiveOfferResult(data, peer: peer).membership
    }

    func receiveOfferResult(_ data: Data, peer: Data) throws -> (membership: PhoneMembership, newlyCreated: Bool) {
        let signal = try GroupSignal.decode(data, now: nowMS / 1000)
        guard signal.action == .invite, let key = identity(), peers(key).contains(peer) else { throw PushError.invalid }
        let priorRows = rows(key)
        _ = applyGroup(signal, peer: peer, key: key)
        let active = memberships()
        if let row = active.first(where: {
            !$0.owned && $0.peer == peer && $0.group == signal.group && $0.generation == signal.generation
        }) {
            let newlyCreated = row.state == .invited && !priorRows.contains {
                $0.id == row.id && $0.generation == row.generation
            }
            return (row, newlyCreated)
        }
        guard let existing = active.first(where: {
            !$0.owned && $0.peer == peer && $0.group == signal.group && $0.state == .member
        }) else { throw PushError.invalid }
        return (existing, false)
    }

    func joinGroup(_ row: PhoneMembership, tryPendingLink: Bool = true) async throws {
        // Judge expiry by the stored copy, which carries this phone's first-seen clock.
        guard let key = localKey(for: row), !row.owned, let stored = rows(key).first(where: { $0 == row }),
              row.state == .joining || row.state == .invited, !stored.expired(nowMS) else { throw PushError.invalid }
        var waiting = stored
        waiting.state = .joining
        put(waiting, key: key)
        // For a viaLink retry, attempt the single-use link.route first before falling back to
        // the owner's direct route on HTTP 404 (owner already redeemed link.route) (F084).
        if tryPendingLink, waiting.viaLink == true,
           let pending = pendingLinkJoin(for: waiting, key: key) {
            if let link = pendingLink(for: waiting, key: key), await rooms.join(link) { return }
            do {
                try await post(["action": "group", "route": pending.route, "box": pending.box])
                return
            } catch PushError.rejected(404) {
                clearPendingLinkJoin(for: waiting, key: key)
            }
        }
        let delays = joinRetryDelays
        for attempt in 0...delays.count {
            let current = rows(key).first { $0.id == waiting.id && $0.generation == waiting.generation }
            guard let current, current.state != .member, current.state != .closed else { return }
            do {
                try await transmit(waiting, .join, key: key)
                return
            } catch PushError.rejected(404) where attempt < delays.count {
                try await Task.sleep(for: delays[attempt])
            }
        }
    }

    func endMembership(_ row: PhoneMembership) async throws {
        let keys = activeIdentities()
        guard keys.contains(where: { rows($0).contains(row) }) else { throw PushError.invalid }
        var targets = [(key: Curve25519.KeyAgreement.PrivateKey, row: PhoneMembership)]()
        for key in keys {
            for stored in rows(key) where stored.id == row.id && stored.state != .closed {
                targets.append((key, stored))
            }
        }
        guard !targets.isEmpty else { throw PushError.invalid }
        var departures = [(key: Curve25519.KeyAgreement.PrivateKey, departure: PendingDeparture)]()
        for (key, stored) in targets {
            var closed = stored
            closed.state = .closed
            let departure = queueDeparture(for: closed, key: key)
            put(closed, key: key)
            rooms.dropNow(closed)
            departures.append((key, departure))
        }
        var firstError: Error?
        for (key, departure) in departures {
            do {
                try await transmit(departure.row, departure.signal, key: key)
                completeDeparture(departure, key: key)
            } catch {
                if firstError == nil { firstError = error }
            }
        }
        if let firstError { throw firstError }
    }

    func deletedGroup(_ id: String) {
        queueGroupDeletionDepartures(id)
        _ = scheduleDepartureRetry()
    }

    func deletedGroupAndNotify(_ id: String) async {
        queueGroupDeletionDepartures(id)
        await scheduleDepartureRetry().value
    }

    private func queueGroupDeletionDepartures(_ id: String) {
        guard let group = UUID(uuidString: id) else { return }
        rooms.groupDeleted(group)
        for key in activeIdentities() {
            revokeLinks(for: group, owner: key.publicKey.rawRepresentation)
            for var row in rows(key) where row.owned && row.group == group && row.state != .closed {
                row.state = .closed
                _ = queueDeparture(for: row, key: key)
                put(row, key: key)
            }
        }
    }

    /// Closes owned memberships and revokes stored invite links whose cloud group is gone (F046).
    /// `present` must come from a complete read of the owned group zone, never from a partial or failed one.
    func reconcileOwnedGroups(present: Set<UUID>) {
        var missing = Set<UUID>()
        for key in activeIdentities() {
            for row in rows(key) where row.owned && row.state != .closed && !present.contains(row.group) {
                missing.insert(row.group)
            }
            for group in storedLinkGroupIDs(for: key.publicKey.rawRepresentation) where !present.contains(group) {
                missing.insert(group)
            }
        }
        for group in missing { deletedGroup(group.uuidString) }
    }

    func tapGroup(_ row: PhoneMembership) async throws {
        await rooms.freshen(row.group)
        let active = memberships()
        guard active.contains(row), row.state == .member, let key = localKey(for: row) else { throw PushError.invalid }
        if !row.owned {
            let tap = try GroupSignal(action: .groupTap, group: row.group, generation: PhoneMembership.directGeneration).encode()
            for target in rooms.directRows(row.group) where !rooms.isCloudMember(target.peer, group: row.group) {
                _ = try? await rooms.send(tap, to: target.peer, group: row.group, action: "notify")
            }
            return try await transmit(row, .sendTap, key: key)
        }
        var failed = false
        for target in active where target.group == row.group && target.owned && target.state == .member {
            guard let idKey = localKey(for: target) else { failed = true; continue }
            do { try await transmit(target, .groupTap, key: idKey) }
            catch { failed = true }
        }
        if failed { throw PushError.unavailable }
    }

    func mediaPending(_ row: PhoneMembership, id: UUID, preview: FlashPreview) async {
        guard let key = localKey(for: row) else { return }
        var signal = row.signal(row.owned ? .groupMedia : .sendMedia)
        signal.id = id
        signal.preview = preview
        try? await transmit(row, signal, key: key)
    }

    private func transmit(_ row: PhoneMembership, _ action: GroupSignal.Action,
                          key: Curve25519.KeyAgreement.PrivateKey) async throws {
        try await transmit(row, row.signal(action), key: key)
    }

    private func transmit(_ row: PhoneMembership, _ signal: GroupSignal,
                          key: Curve25519.KeyAgreement.PrivateKey) async throws {
        let allowed = activeIdentities().contains { $0.publicKey.rawRepresentation == key.publicKey.rawRepresentation }
        guard allowed,
              row.viaLink == true || peers(key).contains(row.peer), row.state == .closed || rows(key).contains(row) else { throw PushError.unavailable }
        let packet = try signal.encode()
        if try await rooms.send(packet, to: row.peer, group: row.group, action: signal.action.delivery) { return }
        let channel = try PeerChannel(local: key, peer: row.peer)
        let box = try channel.sealBytes(packet)
        try await post(["action": signal.action.delivery, "route": channel.destination, "box": box])
    }

    func applyGroup(_ signal: GroupSignal, peer: Data, key: Curve25519.KeyAgreement.PrivateKey,
                    allowPreemptiveRemove: Bool = true) -> GroupEffect? {
        if signal.action == .groupTap, signal.generation == PhoneMembership.directGeneration,
           let row = rooms.directRows(signal.group).first(where: { $0.peer == peer }) {
            return GroupEffect(entry: row, message: "sent a tap.")
        }
        let list = rows(key)
        guard var effect = GroupEffect.apply(signal, from: peer, rows: list, now: nowMS,
                                             allowPreemptiveRemove: allowPreemptiveRemove) else { return nil }
        if rooms.reaches(peer, group: signal.group) {
            // This member already belongs to the group and tapped the others itself.
            effect.replies.removeAll { target, _ in rooms.reaches(target.peer, group: target.group) }
        }
        if !list.contains(where: { $0 == effect.entry && $0.titleSentAt == effect.entry.titleSentAt }) {
            put(effect.entry, key: key)
        }
        if effect.entry.state == .closed {
            // Close matching older-or-equal-generation rows on other active identities (e.g. legacy grace key)
            // so a removed/departed member can never resurrect once the tombstone ages out (F019).
            let keyPub = key.publicKey.rawRepresentation
            for otherKey in activeIdentities() where otherKey.publicKey.rawRepresentation != keyPub {
                let matching = rows(otherKey).filter {
                    $0.id == effect.entry.id && $0.state != .closed && $0.generation <= effect.entry.generation
                }
                for var older in matching {
                    older.state = .closed
                    put(older, key: otherKey)
                }
                if !matching.isEmpty {
                    revokeRouteIfUnused(for: peer, key: otherKey)
                }
            }
            revokeRouteIfUnused(for: peer, key: key)
            rooms.dropNow(effect.entry)
        }
        // Group media coming from the owner may have been forwarded for another member.
        if signal.action == .sendMedia, let preview = effect.preview {
            remember(.hint(name: preview.sender), for: effect.entry, local: key.publicKey.rawRepresentation)
        }
        return effect
    }

    func sendReplies(_ effect: GroupEffect, key: Curve25519.KeyAgreement.PrivateKey) async {
        for (target, action) in effect.replies {
            try? await transmit(target, action, key: key)
        }
    }
}
