// Reachability.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
import Foundation
import Network

nonisolated enum ReachabilityType: Equatable, Sendable {
    case wwan
    case wifi
}

nonisolated enum ReachabilityStatus: Equatable, Sendable {
    case offline
    case online(ReachabilityType)
    case unknown
}

final class Reachability {
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "app.flashpaper.reachability")
    let reachabilitySubject = CurrentValueSubject<ReachabilityStatus, Never>(.unknown)

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let status: ReachabilityStatus
            if path.status == .satisfied {
                if path.usesInterfaceType(.cellular) {
                    status = .online(.wwan)
                } else {
                    status = .online(.wifi)
                }
            } else {
                status = .offline
            }

            Task { @MainActor [weak self] in
                guard let self, self.reachabilitySubject.value != status else { return }
                self.reachabilitySubject.send(status)
            }
        }
        monitor.start(queue: monitorQueue)
    }

    deinit {
        monitor.cancel()
    }
}
