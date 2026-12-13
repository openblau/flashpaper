// GroupValue.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import Foundation

nonisolated struct GroupValue: Hashable, @unchecked Sendable {
    let record: CKRecord?
    let recordID: CKRecord.ID?
    let changeTag: String?
    let name: String?
    private let fallbackID: UUID

    init(record: CKRecord?) {
        self.record = record
        self.recordID = record?.recordID
        self.changeTag = record?.recordChangeTag
        self.name = record?[GroupKey.name] as? String
        self.fallbackID = UUID()
    }

    func hash(into hasher: inout Hasher) {
        if let recordID {
            hasher.combine(recordID)
            hasher.combine(changeTag)
            hasher.combine(name)
        } else {
            hasher.combine(fallbackID)
        }
    }

    static func == (lhs: GroupValue, rhs: GroupValue) -> Bool {
        if let lhsID = lhs.recordID, let rhsID = rhs.recordID {
            return lhsID == rhsID && lhs.changeTag == rhs.changeTag && lhs.name == rhs.name
        }
        return lhs.fallbackID == rhs.fallbackID
    }
}
