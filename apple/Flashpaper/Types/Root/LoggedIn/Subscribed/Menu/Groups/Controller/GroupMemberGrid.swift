// GroupMemberGrid.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import UIKit

nonisolated enum GroupMemberGrid {
    static let capacity = 16

    struct Portrait {
        let name: String?
        let photo: UIImage?

        init(name: String? = nil, photo: UIImage? = nil) {
            self.name = name
            self.photo = photo
        }

        init(alias: CKRecord?, fallback: String? = nil) {
            name = ProfileName.sender(alias?[UserAliasKey.name] as? String) ?? ProfileName.sender(fallback)
            let url = (alias?[UserAliasKey.avatar] as? CKAsset)?.fileURL
            // Keep image bytes independent of CloudKit's temporary asset file.
            photo = url.flatMap { try? Data(contentsOf: $0) }.flatMap { UIImage(data: $0) }
        }
    }

    struct Member {
        let id: CKRecord.ID?
        let isOwner: Bool
        let accepted: Bool
        let name: String?

        // Both displays use the accepted participant's name from the share
        // when the Flashpaper alias is missing or still a placeholder.
        func portrait(aliases: [CKRecord.ID: CKRecord]) -> Portrait {
            Portrait(alias: id.flatMap { aliases[$0] }, fallback: name)
        }
    }

    // The order of CloudKit participants can vary between devices and refreshes.
    static func roster(_ participants: [Member], excluding viewer: CKRecord.ID, limit: Int = capacity) -> [Member] {
        var seen = Set<CKRecord.ID>()
        let members = participants.filter {
            ($0.isOwner || $0.accepted) && $0.id != viewer && $0.id?.recordName != CKCurrentUserDefaultName
        }.sorted { lhs, rhs in
            if lhs.isOwner != rhs.isOwner { return lhs.isOwner }
            return (lhs.id?.recordName ?? lhs.name ?? "") < (rhs.id?.recordName ?? rhs.name ?? "")
        }
        return Array(members.filter { member in
            guard let id = member.id else { return true }
            return seen.insert(id).inserted
        }.prefix(limit))
    }

    static func phoneMembers(in rows: [PhoneMembership], group: String, excluding recipient: Data? = nil) -> [PhoneMembership] {
        guard let id = UUID(uuidString: group) else { return [] }
        var seen = Set<Data>()
        return rows.filter {
            $0.owned && $0.group == id && $0.state == .member && $0.peer != recipient && seen.insert($0.peer).inserted
        }.sorted { $0.peer.lexicographicallyPrecedes($1.peer) }
    }

    static func participantID(_ identity: CKRecord.ID?, isOwner: Bool, zone: CKRecordZone.ID) -> CKRecord.ID? {
        if let identity, identity.recordName != CKCurrentUserDefaultName { return identity }
        // A shared zone identifies its owner even when CKShare omits the owner's user ID.
        guard isOwner, !zone.ownerName.isEmpty, zone.ownerName != CKCurrentUserDefaultName else { return identity }
        return CKRecord.ID(recordName: zone.ownerName)
    }

    @concurrent
    static func portraits(for group: CKRecord, limit: Int = capacity, includeAppleIDFallback: Bool = true) async -> [Portrait]? {
        guard let shareID = group.share?.recordID else { return [] }
        let container = CKContainer.flashpaper
        guard let viewer = try? await container.resolveUserRecordID(),
              !Task.isCancelled,
              let share = try? await container.database(for: group).record(for: shareID) as? CKShare,
              !Task.isCancelled else { return nil }
        let participants = share.participants.compactMap { participant -> Member? in
            // CloudKit may hide a participant's record ID, including our own.
            guard participant != share.currentUserParticipant,
                  !(group.isOwnedByCurrentUser && participant.role == .owner) else { return nil }
            let identity = participant.userIdentity
            let name = includeAppleIDFallback ? identity.nameComponents?.formatted() : nil
            let isOwner = participant.role == .owner
            let id = participantID(identity.userRecordID, isOwner: isOwner, zone: group.recordID.zoneID)
            return Member(id: id, isOwner: isOwner,
                          accepted: participant.acceptanceStatus == .accepted, name: name)
        }
        let people = roster(participants, excluding: viewer, limit: limit)
        let aliases = await container.userAliases(for: Set(people.compactMap(\.id)))
        guard !Task.isCancelled else { return nil }
        let portraits = people.map { $0.portrait(aliases: aliases) }
        let contacts = zip(people, portraits).compactMap { member, portrait -> FriendContact? in
            guard let id = member.id, let name = ProfileName.sender(portrait.name) else { return nil }
            return FriendContact(recordName: id.recordName, displayName: name)
        }
        await MovieSender.remember(contacts, viewer: viewer.recordName)
        return portraits
    }

    static func columns(for count: Int) -> Int {
        switch count {
        case ...1: 1
        case 2...4: 2
        case 5...9: 3
        default: 4
        }
    }

    static func draw(_ people: [Portrait], in context: UIGraphicsImageRendererContext, thumbnail: Bool) {
        let bounds = context.format.bounds
        let columns = columns(for: people.count)
        let width = bounds.width / CGFloat(columns)
        let height = bounds.height / CGFloat(columns)
        let cg = context.cgContext
        UIColor(white: 0.09, alpha: 1).setFill()
        context.fill(bounds)
        for index in 0..<(columns * columns) {
            let cell = CGRect(x: CGFloat(index % columns) * width, y: CGFloat(index / columns) * height,
                              width: width, height: height).integral
            let rect = columns == 1 ? cell : cell.insetBy(dx: 1.5, dy: 1.5)
            guard index < people.count || people.isEmpty else {
                UIColor(white: 0.16, alpha: 1).setFill()
                context.fill(rect)
                continue
            }
            let member = people.isEmpty ? Portrait() : people[index]
            cg.saveGState()
            cg.clip(to: rect)
            if let photo = member.photo, photo.size.width > 0, photo.size.height > 0 {
                let scale = max(rect.width / photo.size.width, rect.height / photo.size.height)
                let w = photo.size.width * scale, h = photo.size.height * scale
                photo.draw(in: CGRect(x: rect.midX - w / 2, y: rect.midY - h / 2, width: w, height: h))
            } else {
                UIColor(red: 0.28, green: 0.33, blue: 0.42, alpha: 1).setFill()
                context.fill(rect)
                let center = CGPoint(x: rect.midX, y: rect.midY * (columns == 1 && !thumbnail ? 0.83 : 1))
                let parts = member.name?.split(whereSeparator: \.isWhitespace) ?? []
                let initials = [parts.first, parts.count > 1 ? parts.last : nil].compactMap { $0?.first }
                if !initials.isEmpty {
                    let text = NSAttributedString(string: String(initials).uppercased(), attributes: [
                        .font: UIFont.systemFont(ofSize: height * 0.38, weight: .semibold),
                        .foregroundColor: UIColor.white
                    ])
                    text.draw(at: CGPoint(x: center.x - text.size().width / 2, y: center.y - text.size().height / 2))
                } else {
                    let symbol = people.isEmpty ? "person.3.fill" : "person.fill"
                    let config = UIImage.SymbolConfiguration(pointSize: height * (people.isEmpty ? 0.27 : 0.44))
                    if let icon = UIImage(systemName: symbol, withConfiguration: config) {
                        icon.withTintColor(.white, renderingMode: .alwaysOriginal)
                            .draw(at: CGPoint(x: center.x - icon.size.width / 2, y: center.y - icon.size.height / 2))
                    }
                }
            }
            cg.restoreGState()
        }
        if !thumbnail, let shade = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
            colors: [UIColor.black.withAlphaComponent(0).cgColor, UIColor.black.withAlphaComponent(0.72).cgColor] as CFArray,
            locations: nil) {
            cg.drawLinearGradient(shade, start: CGPoint(x: 0, y: bounds.height * 0.58),
                                  end: CGPoint(x: 0, y: bounds.height), options: [])
        }
    }
}

// Share a single roster fetch across the camera, My Groups and the editor.
private final class GroupMemberImage {
    nonisolated struct Images: Sendable {
        let tile: UIImage
        let thumbnail: UIImage

        init(_ people: [GroupMemberGrid.Portrait]) {
            let icon = GroupIcon(mark: .members)
            tile = icon.image(members: people)
            thumbnail = icon.image(members: people, thumbnail: true)
        }

        @concurrent
        static func render(_ people: [GroupMemberGrid.Portrait]) async -> Images {
            Images(Array(people.prefix(GroupMemberGrid.capacity)))
        }
    }

    private static let active = NSMapTable<CKRecord.ID, GroupMemberImage>.strongToWeakObjects()
    static let placeholder = Images([])
    @Published private(set) var images = placeholder
    private var updates: AnyCancellable?
    private var phoneUpdates: AnyCancellable?
    private var current: CKRecord?
    private var cloud = [GroupMemberGrid.Portrait]()
    private var render: Task<Void, Never>?
    private var load: Task<Void, Never>?

    static func source(for group: CKRecord) -> GroupMemberImage {
        let id = group.recordID
        if let source = active.object(forKey: id) { return source }
        let source = GroupMemberImage(group: group)
        active.setObject(source, forKey: id)
        return source
    }

    private init(group: CKRecord) {
        let groupID = group.recordID
        phoneUpdates = PeerPush.shared.groupChanges.sink { [weak self] in self?.redraw() }
        updates = Current.cloudKitGroupsSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] groups in
                guard let self else { return }
                self.load?.cancel()
                self.current = groups?.first(where: { $0.recordID == groupID })
                guard let latest = self.current else {
                    self.render?.cancel()
                    self.cloud = []
                    self.images = Self.placeholder
                    return
                }
                self.redraw()
                self.load = Task { [weak self] in
                    guard let people = await GroupMemberGrid.portraits(for: latest),
                          !Task.isCancelled else { return }
                    self?.cloud = people
                    self?.redraw()
                }
            }
    }

    private func redraw() {
        guard let current else { return }
        let people = cloud + PeerPush.shared.phonePortraits(for: current)
        render?.cancel()
        render = Task { [weak self] in
            let images = await Images.render(people)
            if !Task.isCancelled { self?.images = images }
        }
    }

    deinit {
        load?.cancel()
        render?.cancel()
    }
}

extension CALayer {
    func addGroupReveal() {
        let fade = CATransition()
        fade.type = .fade
        fade.duration = UIAccessibility.isReduceMotionEnabled ? 0.12 : 0.24
        fade.timingFunction = CAMediaTimingFunction(controlPoints: 0.23, 1, 0.32, 1)
        add(fade, forKey: kCATransition)
    }
}

final class GroupAvatarView: UIImageView {
    var isThumbnail = false
    var animatesUpdates = false
    private var source: GroupMemberImage?
    private var subscription: AnyCancellable?
    private var avatarTask: Task<Void, Never>?

    func reset() {
        layer.removeAnimation(forKey: kCATransition)
        avatarTask?.cancel()
        avatarTask = nil
        subscription = nil
        source = nil
        image = nil
    }

    private func display(_ next: UIImage) {
        if animatesUpdates, window != nil, image != nil, image !== next {
            layer.addGroupReveal()
        }
        image = next
    }

    func showMembers(of group: CKRecord?) {
        contentMode = .scaleAspectFill
        guard let group else {
            reset()
            image = isThumbnail ? GroupMemberImage.placeholder.thumbnail : GroupMemberImage.placeholder.tile
            return
        }
        let live = GroupMemberImage.source(for: group)
        guard source !== live else { return }
        source = live
        subscription = live.$images.sink { [weak self] images in
            guard let self else { return }
            display(isThumbnail ? images.thumbnail : images.tile)
        }
    }

    func configure(record: CKRecord, fallbackSize: CGFloat) {
        reset()
        contentMode = .center
        image = UIImage(systemName: "person.2.fill", withConfiguration: UIImage.SymbolConfiguration(pointSize: fallbackSize))
        if record.recordType == "PhoneGroup" {
            let push = PeerPush.shared
            guard let row = push.memberships().first(where: {
                !$0.owned && $0.state == .member && $0.cameraID == record.recordID.recordName
            }) else { return }
            guard let roster = push.roster(for: row), roster.showMembers else {
                if let picture = push.groupPicture(for: row) {
                    contentMode = .scaleAspectFill
                    display(picture)
                } else {
                    push.requestMissingGroupPicture(row)
                }
                return
            }
            avatarTask = Task { [weak self, isThumbnail] in
                let people = roster.people.prefix(GroupMemberGrid.capacity).map(\.portrait)
                let images = await GroupMemberImage.Images.render(people)
                guard !Task.isCancelled, let self else { return }
                self.contentMode = .scaleAspectFill
                self.display(isThumbnail ? images.thumbnail : images.tile)
            }
            return
        }
        guard record[GroupKey.avatar] is CKAsset else { return }
        avatarTask = Task { [weak self, isThumbnail] in
            guard let avatar = await Self.readAvatar(for: record, thumbnail: isThumbnail),
                  !Task.isCancelled, let self else { return }
            switch avatar {
            case .members: self.showMembers(of: record)
            case let .photo(photo):
                self.contentMode = .scaleAspectFill
                self.display(photo)
            }
        }
    }

    nonisolated private enum Avatar: Sendable {
        case members
        case photo(UIImage)
    }

    @concurrent
    private static func readAvatar(for record: CKRecord, thumbnail: Bool) async -> Avatar? {
        guard !Task.isCancelled, let data = GroupAvatarCache.avatarData(for: record) else { return nil }
        if let icon = GroupIcon.read(from: data) {
            if icon.mark == .members { return .members }
            if thumbnail { return .photo(icon.image(thumbnail: true)) }
        }
        guard let photo = UIImage(data: data) else { return nil }
        return .photo(photo.preparingForDisplay() ?? photo)
    }
}
