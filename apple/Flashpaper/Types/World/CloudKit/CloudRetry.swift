// CloudRetry.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Foundation

/// Repeats a send step after a brief network or server failure. Anything else fails immediately.
nonisolated enum CloudRetry {
    static let maximumAttempts = 4
    /// A longer server backoff would outlast the background time a send gets.
    static let maximumDelay = 10.0

    static func run<T>(attempts: Int = maximumAttempts,
                       pause: @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
                       _ operation: () async throws -> T) async throws -> T {
        var attempt = 0
        while true {
            do {
                return try await operation()
            } catch {
                guard let delay = delay(for: error, attempt: attempt, attempts: attempts) else { throw error }
                try await pause(delay)
                attempt += 1
            }
        }
    }

    /// The wait before the attempt after `attempt`, or nil when trying again can't help.
    static func delay(for error: Error, attempt: Int, attempts: Int = maximumAttempts) -> Duration? {
        guard attempt + 1 < attempts, isTransient(error) else { return nil }
        let backoff = 0.5 * pow(2, Double(attempt))
        let requested = ((error as? CKError)?.userInfo[CKErrorRetryAfterKey] as? NSNumber)?.doubleValue ?? 0
        guard requested.isFinite, requested <= maximumDelay else { return nil }
        return .seconds(max(backoff, requested))
    }

    static func isTransient(_ error: Error) -> Bool {
        switch error {
        case let error as CKError:
            switch error.code {
            case .networkUnavailable, .networkFailure, .serviceUnavailable, .requestRateLimited, .zoneBusy,
                 .serverResponseLost, .accountTemporarilyUnavailable:
                return true
            case .partialFailure:
                // An atomic batch reports the real failure beside its siblings' batchRequestFailed.
                let partials = (error.partialErrorsByItemID ?? [:]).values
                    .filter { ($0 as? CKError)?.code != .batchRequestFailed }
                return !partials.isEmpty && partials.allSatisfy(isTransient)
            default:
                return false
            }
        case let error as URLError:
            return [.timedOut, .networkConnectionLost, .notConnectedToInternet, .cannotConnectToHost,
                    .cannotFindHost, .dnsLookupFailed].contains(error.code)
        case let PushError.rejected(status):
            return status >= 500
        default:
            return false
        }
    }
}
