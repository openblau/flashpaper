// World.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import Contacts
import CoreLocation
import MapKit
import UIKit

nonisolated enum ShowViewController: Equatable, Sendable {
    case none
    case camera
    case playback
    case menu
    case search
}

nonisolated enum MapDimension: Equatable, Sendable {
    case two
    case three
}

nonisolated enum AnnotationGroup: Equatable, Sendable {
    case them
    case all
}

nonisolated enum LeftNavBarItem: Equatable, Sendable {
    case none
    case menu
    case clear
}

nonisolated enum MediaAction: Equatable, Sendable {
    case none
    case capturePhoto
    case primeVideo(at: CMTime)
    case captureVideoStart
    case captureVideoEnd(at: CMTime)
}

nonisolated enum MediaCapture: Sendable {
    case photo(URL)
    case movie(URL)
}

nonisolated enum FileExtension: String, Sendable {
    case mov
    case heic
    case jpg
    case png
    case dat
}

nonisolated enum InboxRequestState: Equatable, Sendable {
    case idle
    case fetching
    case completedFetching([URL]?)
}

nonisolated struct FriendContact: Hashable, Sendable {
    let recordName: String
    let displayName: String
}

nonisolated enum CameraGroupSnapshot {
    // A nil iCloud snapshot during a load keeps the current list. Once a load
    // finishes without one (offline, signed out), phone groups still appear.
    static func combining(native: [CKRecord]?, joined: [CKRecord], loading: Bool = true) -> [CKRecord]? {
        guard let native else { return loading || joined.isEmpty ? nil : joined }
        return native + joined
    }
}

struct World {
    let pki = PublicKeyCryptography()

    // Sensors
    let locationManager: CLLocationManager = {
        let m = CLLocationManager()
        m.pausesLocationUpdatesAutomatically = true
        m.desiredAccuracy = kCLLocationAccuracyBest
        return m
    }()

    // Reachability
    let reachability = Reachability()

    // Formatters
    let formatter = Formatter()

    // Reactive
    let editingSubject = CurrentValueSubject<EditState, Never>(.none)
    let activeCameraSubject = CurrentValueSubject<AVCaptureDevice.Position, Never>(.back)
    let presentViewContollersSubject = CurrentValueSubject<ShowViewController, Never>(.none)
    let mapSatelliteSubject = CurrentValueSubject<Bool, Never>(false)
    let mapDimensionSubject = CurrentValueSubject<MapDimension, Never>(.two)
    let mapAnnotationsSubject = CurrentValueSubject<AnnotationGroup, Never>(.them)
    let topLeftNavBarSubject = CurrentValueSubject<LeftNavBarItem, Never>(.menu)
    let mediaActionSubject = CurrentValueSubject<MediaAction, Never>(.none)
    let zoomCommandSubject = PassthroughSubject<CameraZoomCommand, Never>()

    let currentLocationSubject = CurrentValueSubject<CLLocation?, Never>(nil)
    let currentAddressSubject = CurrentValueSubject<String?, Never>(nil)
    let currentLocationSnapshotSubject = CurrentValueSubject<LocationSnapshot?, Never>(nil)

    let musicSyncSubject = CurrentValueSubject<Bool, Never>(false)
    let inboxURLsSubject = CurrentValueSubject<InboxRequestState, Never>(.idle)
    let isFetchingRemoteInboxSubject = CurrentValueSubject<Bool, Never>(false)
    let outboxRecordsSubject = CurrentValueSubject<[CKRecord]?, Never>(nil)

    let showTouchVisuzlierSubject = CurrentValueSubject<Bool, Never>(AccountPreferences.showVisualizer())

    let currentLocationAuthorizationSubject = CurrentValueSubject<CLAuthorizationStatus, Never>(.notDetermined)

    // CloudKit
    let cloudKitUserSubject = CurrentValueSubject<CKRecord?, Never>(nil)
    let cloudKitGroupsSubject = CurrentValueSubject<[CKRecord]?, Never>(nil)
    // The camera can appear while key sync is still preparing the first group read.
    let loadingInitialGroups = CurrentValueSubject<Bool, Never>(true)
    let groupPages = GroupPages()

    @MainActor var cameraGroupsByPage: AnyPublisher<(groups: [CKRecord]?, account: String?), Never> {
        cameraGroupsByPage(memberships: { PeerPush.shared.memberships() })
    }

    @MainActor func cameraGroupsByPage(memberships: @escaping () -> [PhoneMembership])
        -> AnyPublisher<(groups: [CKRecord]?, account: String?), Never>
    {
        groupsByPage.combineLatest(PeerPush.shared.groupChanges.prepend(()), loadingInitialGroups.removeDuplicates())
            .receive(on: DispatchQueue.main)
            .map { snapshot, _, loading in
                let joined = memberships().filter { !$0.owned && $0.state == .member }
                let combined = CameraGroupSnapshot.combining(native: snapshot.groups,
                                                             joined: joined.map { $0.displayRecord },
                                                             loading: loading)
                return (groups: combined, account: snapshot.account)
            }
            .eraseToAnyPublisher()
    }

    var groupsByPage: AnyPublisher<(groups: [CKRecord]?, account: String?), Never> {
        cloudKitGroupsSubject.combineLatest(cloudKitUserSubject, groupPages.changes)
            .map { [groupPages] records, user, _ in
                let account = user?.stableAccountIdentifier
                return (groups: records.map {
                    groupPages.ordered($0, account: account, legacyAccount: user?.recordID.recordName)
                }, account: account)
            }
            // An unchanged iCloud snapshot should not interrupt a camera gesture or
            // an in-progress reorder. Keep nil (loading) distinct from an empty page.
            .removeDuplicates { previous, next in
                previous.account == next.account &&
                    previous.groups?.map(GroupValue.init) == next.groups?.map(GroupValue.init)
            }
            .eraseToAnyPublisher()
    }

    let cloudKitFriendsSubject = CurrentValueSubject<[FriendContact]?, Never>(nil)
    /// True while another device holds this account's published identity and this one can't send.
    let identityConflictSubject = CurrentValueSubject<Bool, Never>(false)
    let identityConflictPromptRequested = PassthroughSubject<Void, Never>()
    let cloudKitSelectedGroupSubject = CurrentValueSubject<CKRecord?, Never>(nil)
}

let Current = World()
