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
        return [id.zoneID.ownerName, id.zoneID.zoneName, id.recordName, record.isOwnedByCurrentUser ? "private" : "shared"]
    }

    static func uniqueRecords(_ records: [CKRecord]) -> [CKRecord] {
        var seen = Set<CKRecord.ID>()
        return records.filter { seen.insert($0.recordID).inserted }
    }

    private func orderKey(_ account: String) -> String { "camera.groupOrder.\(account)" }

    func save(_ records: [CKRecord], account: String, legacyAccount: String? = nil) {
        defaults.set(Self.uniqueRecords(records).map(identity), forKey: orderKey(account))
        if let legacyAccount, legacyAccount != account {
            defaults.removeObject(forKey: orderKey(legacyAccount))
        }
        changes.send(())
    }

    /// Renames tiles in `account`'s saved order (#85 C0123). A tile already saved under its new id
    /// keeps its place and the old entry is dropped; running it again changes nothing.
    func renameTiles(_ renames: [String: String], account: String) {
        guard let ids = defaults.array(forKey: orderKey(account)) as? [[String]] else { return }
        let present = Set(ids.compactMap { $0.count > 2 ? $0[2] : nil })
        var seen = Set<[String]>()
        let updated = ids.compactMap { saved -> [String]? in
            guard saved.count > 2, let target = renames[saved[2]] else { return saved }
            if present.contains(target) { return nil }
            var renamed = saved
            renamed[2] = target
            return renamed
        }.filter { seen.insert($0).inserted }
        guard updated != ids else { return }
        defaults.set(updated, forKey: orderKey(account))
        changes.send(())
    }

    func ordered(_ input: [CKRecord], account: String?, legacyAccount: String? = nil) -> [CKRecord] {
        let records = Self.uniqueRecords(input)
        guard let account else { return records }
        if defaults.array(forKey: orderKey(account)) == nil,
           let legacyAccount, legacyAccount != account,
           let legacyIDs = defaults.array(forKey: orderKey(legacyAccount)) as? [[String]] {
            defaults.set(legacyIDs, forKey: orderKey(account))
            defaults.removeObject(forKey: orderKey(legacyAccount))
        }
        guard let ids = defaults.array(forKey: orderKey(account)) as? [[String]] else { return records }
        var remaining: [[String]: CKRecord] = [:]
        for record in records where remaining[identity(record)] == nil {
            remaining[identity(record)] = record
        }
        var ordered = ids.compactMap { saved in
            remaining.removeValue(forKey: saved)
                ?? remaining.removeValue(forKey: saved + ["private"])
                ?? remaining.removeValue(forKey: saved + ["shared"])
        }
        // Append new groups in the existing creation order. A partial fetch
        // must never erase the saved positions of temporarily missing groups.
        ordered += records.filter { remaining[identity($0)] != nil }
        return ordered
    }

    static func snapshot(_ input: [CKRecord]) -> NSDiffableDataSourceSnapshot<Int, GroupValue> {
        let records = uniqueRecords(input)
        var snapshot = NSDiffableDataSourceSnapshot<Int, GroupValue>()
        for start in stride(from: 0, to: records.count, by: capacity) {
            snapshot.appendSections([start / capacity])
            snapshot.appendItems(records[start...].prefix(capacity).map { GroupValue(record: $0) })
        }
        return snapshot
    }

    static func reordered(from initial: NSDiffableDataSourceSnapshot<Int, GroupValue>,
                          to final: NSDiffableDataSourceSnapshot<Int, GroupValue>) -> [CKRecord]? {
        guard initial.sectionIdentifiers.allSatisfy({ $0 >= 0 }),
              final.sectionIdentifiers.allSatisfy({ $0 >= 0 }) else { return nil }
        let initialValues = initial.itemIdentifiers
        let finalValues = final.itemIdentifiers
        let initialIDs = initialValues.map(\.recordID)
        let finalIDs = finalValues.map(\.recordID)
        guard initialValues.allSatisfy({ $0.record != nil }), finalValues.allSatisfy({ $0.record != nil }),
              !initialIDs.contains(where: { $0 == nil }), !finalIDs.contains(where: { $0 == nil }),
              initialIDs.count == finalIDs.count,
              Set(initialIDs.compactMap { $0 }).count == initialIDs.count,
              Set(finalIDs.compactMap { $0 }).count == finalIDs.count,
              Set(initialIDs.compactMap { $0 }) == Set(finalIDs.compactMap { $0 }) else { return nil }

        guard !finalValues.isEmpty else { return [] }

        // UIKit leaves the source page short and the destination overfull.
        // Pin the dragged tile to the requested page before packing the others.
        var values = finalValues
        for section in final.sectionIdentifiers where section >= 0 {
            let items = final.itemIdentifiers(inSection: section)
            guard items.count > initial.numberOfItems(inSection: section),
                  let row = items.firstIndex(where: { initial.sectionIdentifier(containingItem: $0) != section }),
                  let index = values.firstIndex(of: items[row]) else { continue }
            let destination = max(0, min(section * capacity + min(row, capacity - 1), values.count - 1))
            let moved = values.remove(at: index)
            values.insert(moved, at: destination)
            break
        }
        return values.compactMap(\.record)
    }
}
