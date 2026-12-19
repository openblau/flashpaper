// GroupPages.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import UIKit

/// A personal ordering of the camera tiles. Only the order is local; the
/// current records (including changes to names and membership) come from CloudKit.
final class GroupPages {
    static let columns = 4
    static let rows = 2
    static let capacity = columns * rows

    private let defaults: UserDefaults
    let changes = CurrentValueSubject<Void, Never>(())

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    private func identity(_ record: CKRecord) -> [String] {
        let id = record.recordID
        return [id.zoneID.ownerName, id.zoneID.zoneName, id.recordName]
    }

    private func orderKey(_ account: String) -> String { "camera.groupOrder.\(account)" }

    func save(_ records: [CKRecord], account: String, legacyAccount: String? = nil) {
        defaults.set(records.map(identity), forKey: orderKey(account))
        if let legacyAccount, legacyAccount != account {
            defaults.removeObject(forKey: orderKey(legacyAccount))
        }
        changes.send(())
    }

    func ordered(_ records: [CKRecord], account: String?, legacyAccount: String? = nil) -> [CKRecord] {
        guard let account else { return records }
        if defaults.array(forKey: orderKey(account)) == nil,
           let legacyAccount, legacyAccount != account,
           let legacyIDs = defaults.array(forKey: orderKey(legacyAccount)) as? [[String]] {
            defaults.set(legacyIDs, forKey: orderKey(account))
            defaults.removeObject(forKey: orderKey(legacyAccount))
        }
        guard let ids = defaults.array(forKey: orderKey(account)) as? [[String]] else { return records }
        var remaining = Dictionary(uniqueKeysWithValues: records.map { (identity($0), $0) })
        var ordered = ids.compactMap { remaining.removeValue(forKey: $0) }
        // Append new groups in the existing creation order. A partial fetch
        // must never erase the saved positions of temporarily missing groups.
        ordered += records.filter { remaining[identity($0)] != nil }
        return ordered
    }

    static func snapshot(_ records: [CKRecord]) -> NSDiffableDataSourceSnapshot<Int, GroupValue> {
        var snapshot = NSDiffableDataSourceSnapshot<Int, GroupValue>()
        for start in stride(from: 0, to: records.count, by: capacity) {
            snapshot.appendSections([start / capacity])
            snapshot.appendItems(records[start...].prefix(capacity).map { GroupValue(record: $0) })
        }
        return snapshot
    }

    static func reordered(from initial: NSDiffableDataSourceSnapshot<Int, GroupValue>,
                          to final: NSDiffableDataSourceSnapshot<Int, GroupValue>) -> [CKRecord]
    {
        // UIKit leaves the source page short and the destination overfull.
        // Pin the dragged tile to the requested page before packing the others.
        var values = final.itemIdentifiers
        for section in final.sectionIdentifiers {
            let items = final.itemIdentifiers(inSection: section)
            guard items.count > initial.numberOfItems(inSection: section),
                  let row = items.firstIndex(where: { initial.sectionIdentifier(containingItem: $0) != section }),
                  let index = values.firstIndex(of: items[row]) else { continue }
            let destination = min(section * capacity + min(row, capacity - 1), values.count - 1)
            let moved = values.remove(at: index)
            values.insert(moved, at: destination)
            break
        }
        return values.compactMap(\.record)
    }
}
