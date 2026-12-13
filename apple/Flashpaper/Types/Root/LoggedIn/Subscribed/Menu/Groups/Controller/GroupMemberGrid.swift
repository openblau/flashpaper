// GroupMemberGrid.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import UIKit

enum GroupMemberGrid {
    static let capacity = 16

    struct Portrait {
        let name: String?
        let photo: UIImage?

        init(name: String? = nil, photo: UIImage? = nil) {
            self.name = name
            self.photo = photo
        }

        init(alias: CKRecord?, fallback: String? = nil) {
            name = ProfileName.usable(alias?[UserAliasKey.name] as? String) ?? fallback
            let url = (alias?[UserAliasKey.avatar] as? CKAsset)?.fileURL
            photo = url.flatMap { UIImage(contentsOfFile: $0.path) }
        }
    }

    struct Member {
        let id: CKRecord.ID?
        let isOwner: Bool
        let accepted: Bool
        let name: String?
    }

    // The order of CloudKit participants can vary between devices and refreshes.
    static func roster(_ participants: [Member], excluding viewer: CKRecord.ID) -> [Member] {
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
        }.prefix(capacity))
    }

    static func portraits(for group: CKRecord) async -> [Portrait]? {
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
            let name = identity.nameComponents.map { Current.formatter.personName.string(from: $0) }
            return Member(id: identity.userRecordID, isOwner: participant.role == .owner,
                          accepted: participant.acceptanceStatus == .accepted, name: name)
        }
        let people = roster(participants, excluding: viewer)
        let aliases = await container.userAliases(for: Set(people.compactMap(\.id)))
        guard !Task.isCancelled else { return nil }
        return people.map { member in
            Portrait(alias: member.id.flatMap { aliases[$0] }, fallback: member.name)
        }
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
        // Reserve the group label area so the last row of portraits stays visible.
        let height = thumbnail || columns == 1 ? width : (width * 0.77).rounded()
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
        if columns == 1, !thumbnail, let shade = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
            colors: [UIColor.black.withAlphaComponent(0).cgColor, UIColor.black.withAlphaComponent(0.72).cgColor] as CFArray,
            locations: nil) {
            cg.drawLinearGradient(shade, start: CGPoint(x: 0, y: bounds.height * 0.58),
                                  end: CGPoint(x: 0, y: bounds.height), options: [])
        }
    }
}

// Share a single roster fetch across the camera, My Groups and the editor.
private final class GroupMemberImage {
    struct Images {
        let tile: UIImage
        let thumbnail: UIImage

        init(_ people: [GroupMemberGrid.Portrait]) {
            let icon = GroupIcon(mark: .members)
            tile = icon.image(members: people)
            thumbnail = icon.image(members: people, thumbnail: true)
        }
    }

    private static let active = NSMapTable<CKRecord.ID, GroupMemberImage>.strongToWeakObjects()
    static let placeholder = Images([])
    @Published private(set) var images = placeholder
    private var updates: AnyCancellable?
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
        updates = Current.cloudKitGroupsSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] groups in
                guard let self else { return }
                self.load?.cancel()
                guard let latest = groups?.first(where: { $0.recordID == groupID }) else {
                    self.images = Self.placeholder
                    return
                }
                self.load = Task { [weak self] in
                    guard let people = await GroupMemberGrid.portraits(for: latest),
                          !Task.isCancelled else { return }
                    self?.images = Images(people)
                }
            }
    }

    deinit { load?.cancel() }
}

final class GroupAvatarView: UIImageView {
    var isThumbnail = false
    private var source: GroupMemberImage?
    private var subscription: AnyCancellable?

    func reset() {
        subscription = nil
        source = nil
        image = nil
    }

    func showMembers(of group: CKRecord?) {
        contentMode = .scaleAspectFill
        guard let group, group.share != nil else {
            reset()
            image = isThumbnail ? GroupMemberImage.placeholder.thumbnail : GroupMemberImage.placeholder.tile
            return
        }
        let live = GroupMemberImage.source(for: group)
        guard source !== live else { return }
        source = live
        subscription = live.$images.sink { [weak self] images in
            guard let self else { return }
            image = isThumbnail ? images.thumbnail : images.tile
        }
    }

    @discardableResult
    func configure(record: CKRecord, fallbackSize: CGFloat) -> Bool {
        if let url = (record[GroupKey.avatar] as? CKAsset)?.fileURL, let data = try? Data(contentsOf: url) {
            contentMode = .scaleAspectFill
            if let icon = GroupIcon.read(from: data) {
                if icon.mark == .members {
                    showMembers(of: record)
                    return true
                }
                if isThumbnail {
                    reset()
                    image = icon.image(thumbnail: true)
                    return false
                }
            }
            if let photo = UIImage(data: data) {
                reset()
                image = photo
                return false
            }
        }
        reset()
        contentMode = .center
        image = UIImage(systemName: "person.2.fill", withConfiguration: UIImage.SymbolConfiguration(pointSize: fallbackSize))
        return false
    }
}
