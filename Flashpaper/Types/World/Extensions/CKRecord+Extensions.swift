// CKRecord+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit

nonisolated extension CKRecord {
    subscript(key: UserAliasKey) -> Any? {
        get { self[key.rawValue] }
        set { self[key.rawValue] = newValue as? CKRecordValue }
    }

    subscript(key: GroupKey) -> Any? {
        get { self[key.rawValue] }
        set { self[key.rawValue] = newValue as? CKRecordValue }
    }

    subscript(key: MessageKey) -> Any? {
        get { self[key.rawValue] }
        set { self[key.rawValue] = newValue as? CKRecordValue }
    }

    subscript(key: CryptoKey) -> Any? {
        get { self[key.rawValue] }
        set { self[key.rawValue] = newValue as? CKRecordValue }
    }

    var isOwnedByCurrentUser: Bool {
        recordID.zoneID.ownerName == CKCurrentUserDefaultName
    }

    static func archive(record: CKRecord) throws -> Data {
        try NSKeyedArchiver.archivedData(withRootObject: record, requiringSecureCoding: true)
    }

    static func unarchive(data: Data) throws -> CKRecord? {
        try NSKeyedUnarchiver.unarchivedObject(ofClass: CKRecord.self, from: data)
    }
}

nonisolated extension CKRecord.RecordType {
    static let message = "Message"
    static let videoEnvelope = "VideoEnvelope"
    static let videoReceipt = "VideoReceipt"
    static let group = "Group"
    static let userAlias = "UserAlias"
    static let inbox = "Inbox"
    static let privateKey = "PrivateKey"
    static let publicKey = "PublicKey"
}
