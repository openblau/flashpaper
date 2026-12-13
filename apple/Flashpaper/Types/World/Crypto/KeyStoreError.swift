// KeyStoreError.swift
// Copyright (c) 2020 Flashpaper, LLC

import Foundation

/// An error thrown when Keychain storage operations fail.
nonisolated struct KeyStoreError: Error, LocalizedError, CustomStringConvertible, Sendable {
    let message: String

    init(_ message: String) {
        self.message = message
    }

    var description: String {
        message
    }

    var errorDescription: String? {
        message
    }
}

nonisolated extension OSStatus {
    /// A human readable message for the status.
    var message: String {
        (SecCopyErrorMessageString(self, nil) as String?) ?? String(self)
    }
}
