// World.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import CloudKit
import Combine
import Contacts
import CoreLocation
import MapKit
import PencilKit
import UIKit

nonisolated enum EditState: Equatable, Sendable {
    case none
    case keyboard
    case drawing
    case music
    case clear
}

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
    case captureVideoStart
    case captureVideoEnd
    case cancelMediaStart
    case cancelMediaEnd
}

nonisolated enum MediaCapture: Sendable {
    case photo(URL)
    case movie(URL)
}

nonisolated enum FileExtension: String, Sendable {
    case mov
    case heic
    case dat
}

nonisolated enum CleanupAction: Sendable {
    case watermarked
    case cleanUp(URL)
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
    let mapDimensionSubject = CurrentValueSubject<MapDimension, Never>(.two)
    let mapAnnotationsSubject = CurrentValueSubject<AnnotationGroup, Never>(.them)
    let drawingColorSubject = CurrentValueSubject<UIColor, Never>(.white)
    let topLeftNavBarSubject = CurrentValueSubject<LeftNavBarItem, Never>(.menu)
    let mediaActionSubject = CurrentValueSubject<MediaAction, Never>(.none)
    let zoomVeloictySubject = CurrentValueSubject<CGPoint, Never>(.zero)
    let cleanupSubject = CurrentValueSubject<CleanupAction?, Never>(nil)

    let currentLocationSubject = CurrentValueSubject<CLLocation?, Never>(nil)
    let currentAddressSubject = CurrentValueSubject<String?, Never>(nil)
    let currentWatermarkSubject = CurrentValueSubject<UIImage?, Never>(nil)

    let musicSyncSubject = CurrentValueSubject<Bool, Never>(false)
    let lockMeidaBetweenSendSubject = CurrentValueSubject<Bool, Never>(false)
    let locationTaggingEnabledSubject = CurrentValueSubject<Bool, Never>(
        UserDefaults.standard.object(forKey: Constant.locationTaggingEnabled) as? Bool ?? true
    )

    let inboxURLsSubject = CurrentValueSubject<InboxRequestState, Never>(.idle)
    let outboxRecordsSubject = CurrentValueSubject<[CKRecord]?, Never>(nil)

    let showTouchVisuzlierSubject = CurrentValueSubject<Bool, Never>(UserDefaults.standard.bool(forKey: Constant.showVisualizer))

    let currentLocationAuthorizationSubject = CurrentValueSubject<CLAuthorizationStatus, Never>(.notDetermined)

    // CloudKit
    let cloudKitUserSubject = CurrentValueSubject<CKRecord?, Never>(nil)
    let cloudKitGroupsSubject = CurrentValueSubject<[CKRecord]?, Never>(nil)
    let cloudKitFriendsSubject = CurrentValueSubject<[FriendContact]?, Never>(nil)
    let cloudKitSelectedGroupSubject = CurrentValueSubject<CKRecord?, Never>(nil)
}

let Current = World()
