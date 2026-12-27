// PlaybackCardTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CloudKit
import Contacts
import ContactsUI
import CoreHaptics
import CoreImage
import CoreLocation
import CryptoKit
import Foundation
import ImageIO
import MapKit
import MediaPlayer
import Metal
import PencilKit
import Synchronization
import Testing
import UIKit
@testable import Flashpaper

@Suite("Playback cards", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct PlaybackCardTests {
    private let size = CGSize(width: 370, height: 660)

    @Test("The heart keeps the original movie and metadata after an immediate inbox swipe")
    @MainActor
    func savedMovie() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = SavedTapStore(directory: root.appending(path: "gallery", directoryHint: .isDirectory))
        #expect(try store.items().isEmpty)
        let url = root.appending(component: "0001-first.mov")
        let metadata = [AVMetadataItem].movieMetadata(group: "Friends", author: "Alex", address: nil, location: nil, date: Date())
        try await writeSyntheticPortraitMovie(to: url, metadata: metadata)
        let bytes = try Data(contentsOf: url)
        let tap = PlaybackViewController(messageURL: url, savedTaps: store)
        tap.loadViewIfNeeded()
        let heart = try #require(tap.view.descendant(UIButton.self, label: "Favorite"))
        heart.sendActions(for: .touchUpInside)
        #expect(heart.accessibilityLabel == "Remove from Saved Taps")
        #expect(tap.view.descendant(UIButton.self, label: "Save to Photos")?.isEnabled == true)
        #expect(try store.directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        try store.save(url)
        #expect(try store.items().count == 1)
        heart.sendActions(for: .touchUpInside)
        #expect(try store.items().isEmpty)
        #expect(try Data(contentsOf: url) == bytes)
        heart.sendActions(for: .touchUpInside)
        try FileManager.default.removeItem(at: url)
        let reopened = SavedTapStore(directory: store.directory)
        let saved = try #require(try reopened.items().first)
        #expect(try Data(contentsOf: saved) == bytes)
        let asset = AVURLAsset(url: saved)
        let received = try await asset.load(.metadata).loadPlaybackMetadata()
        #expect(received.author == "Alex")
        #expect(received.group == "Friends")
        #expect(try await asset.load(.isPlayable))
        try reopened.remove(saved)
        #expect(try reopened.items().isEmpty)
    }

    @Test("Edit selects only the open Saved Taps tab and Done clears the selection")
    @MainActor
    func savedGalleryEditing() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = SavedTapStore(directory: root.appending(path: "gallery", directoryHint: .isDirectory))
        let video = root.appending(component: "0001.mov")
        try await writeSyntheticPortraitMovie(to: video, metadata: [])
        try store.save(video)
        let image = try #require(makeSolidImage(size: size, color: .systemMint).pngData())
        let photos = ["0002.png", "0003.png"].map { root.appending(component: $0) }
        for photo in photos {
            try image.write(to: photo)
            try store.save(photo)
        }

        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let gallery = SavedTapsViewController(store: store)
        let nav = UINavigationController(rootViewController: gallery)
        window.rootViewController = nav
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        let grid = try #require(gallery.collectionView)
        let types = try #require(gallery.navigationItem.titleView as? UISegmentedControl)
        #expect(gallery.navigationItem.rightBarButtonItem === gallery.editButtonItem)
        #expect(grid.numberOfItems(inSection: 0) == 1)
        types.selectedSegmentIndex = 1
        types.sendActions(for: .valueChanged)
        #expect(grid.numberOfItems(inSection: 0) == 2)
        let first = IndexPath(item: 0, section: 0)
        #expect(gallery.collectionView(grid, contextMenuConfigurationForItemsAt: [first], point: .zero) != nil)
        gallery.setEditing(true, animated: false)
        #expect(grid.isEditing && grid.allowsMultipleSelectionDuringEditing)
        #expect(gallery.navigationItem.titleView == nil && !nav.isToolbarHidden)
        #expect(gallery.collectionView(grid, contextMenuConfigurationForItemsAt: [first], point: .zero) == nil)
        let all = try #require(gallery.toolbarItems?.first)
        let trash = try #require(gallery.toolbarItems?.last)
        #expect(!trash.isEnabled)
        grid.selectItem(at: first, animated: false, scrollPosition: [])
        gallery.collectionView(grid, didSelectItemAt: first)
        #expect(gallery.presentedViewController == nil && trash.isEnabled)
        #expect(grid.indexPathsForSelectedItems == [first])
        let action = try #require(all.action)
        UIApplication.shared.sendAction(action, to: all.target, from: all, for: nil)
        #expect(grid.indexPathsForSelectedItems?.count == 2 && all.title == "Deselect All")
        UIApplication.shared.sendAction(action, to: all.target, from: all, for: nil)
        #expect(grid.indexPathsForSelectedItems?.isEmpty == true && !trash.isEnabled)
        UIApplication.shared.sendAction(action, to: all.target, from: all, for: nil)
        gallery.setEditing(false, animated: false)
        #expect(grid.indexPathsForSelectedItems?.isEmpty == true && nav.isToolbarHidden)
        #expect(gallery.navigationItem.titleView === types)
        #expect(try store.items().count == 3)

        gallery.setEditing(true, animated: false)
        await gallery.deleteTaps(photos)
        #expect(!gallery.isEditing && nav.isToolbarHidden)
        #expect(gallery.navigationItem.titleView == nil && grid.numberOfItems(inSection: 0) == 1)
        #expect(store.contains(video))
        for photo in photos {
            #expect(!store.contains(photo))
            #expect(try Data(contentsOf: photo) == image)
        }
        await gallery.deleteTaps([video])
        #expect(try store.items().isEmpty)
        #expect(gallery.contentUnavailableConfiguration != nil && gallery.navigationItem.rightBarButtonItem == nil)
        #expect(FileManager.default.fileExists(atPath: video.path))
    }

    @Test("Gallery playback moves in both directions without consuming saved taps")
    @MainActor
    func savedPages() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = SavedTapStore(directory: root.appending(path: "gallery", directoryHint: .isDirectory))
        let first = root.appending(component: "0001-first.mov")
        let second = root.appending(component: "0002-second.mov")
        try await writeSyntheticPortraitMovie(to: first, metadata: [])
        try FileManager.default.copyItem(at: first, to: second)
        try store.save(first)
        try store.save(second)
        let items = try store.items()
        #expect(items.map(\.lastPathComponent) == [second.lastPathComponent, first.lastPathComponent])
        let pager = try #require(SavedTapPager(items: items, startingAt: 1, store: store))
        #expect(pager.navigationOrientation == .vertical)
        let current = try #require(pager.viewControllers?.first as? PlaybackViewController)
        #expect(current.messageURL == items[1])
        #expect(current.view.descendant(UIButton.self, label: "Remove from Saved Taps") != nil)
        #expect(current.view.descendant(UIButton.self, label: "Save to Photos") != nil)
        #expect(current.view.descendant(PlaybackCardStack.self) == nil)
        #expect(current.view.descendant(UIButton.self, label: "Next tap") == nil)
        #expect(pager.pageViewController(pager, viewControllerAfter: current) == nil)
        let previous = try #require(pager.pageViewController(pager, viewControllerBefore: current) as? PlaybackViewController)
        #expect(previous.messageURL == items[0])
        #expect(pager.pageViewController(pager, viewControllerBefore: previous) == nil)
        let next = pager.pageViewController(pager, viewControllerAfter: previous) as? PlaybackViewController
        #expect(next?.messageURL == items[1])
        current.dismissAction()
        #expect(try store.items() == items)
    }

    @Test("Saved media requires its account and rejects empty or out-of-range pages")
    @MainActor
    func savedStorageResolutionAndPageBounds() throws {
        let previous = Current.cloudKitUserSubject.value
        defer { Current.cloudKitUserSubject.send(previous) }
        Current.cloudKitUserSubject.send(nil)
        let source = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        try Data([1]).write(to: source)
        defer { try? FileManager.default.removeItem(at: source) }
        let unresolved = SavedTapStore.current
        #expect(!unresolved.contains(source))
        #expect(throws: SavedTapStore.ResolutionError.accountUnavailable) { try unresolved.save(source) }
        #expect(throws: SavedTapStore.ResolutionError.accountUnavailable) { try unresolved.items() }

        let firstID = CKRecord.ID(recordName: "fixture-a-" + UUID().uuidString)
        Current.cloudKitUserSubject.send(CKRecord(recordType: "User", recordID: firstID))
        let first = SavedTapStore.current
        let secondID = CKRecord.ID(recordName: "fixture-b-" + UUID().uuidString)
        Current.cloudKitUserSubject.send(CKRecord(recordType: "User", recordID: secondID))
        #expect(first.directory != SavedTapStore.current.directory)
        #expect(first.directory.lastPathComponent != "local")

        let store = SavedTapStore(directory: source.deletingLastPathComponent())
        #expect(SavedTapPager(items: [], startingAt: 0, store: store) == nil)
        #expect(SavedTapPager(items: [source], startingAt: -1, store: store) == nil)
        #expect(SavedTapPager(items: [source], startingAt: 1, store: store) == nil)
        #expect(SavedTapPager(items: [source], startingAt: 0, store: store) != nil)
    }

    @Test("Saved media labels accept only finite, representable positive durations")
    func savedMediaDurationLabels() {
        #expect(MediaDuration.label(65.2, rounded: .up) == "1:06")
        #expect(MediaDuration.label(65.2, rounded: .down) == "1:05")
        for invalid in [0, -1, .nan, .infinity, -.infinity, .greatestFiniteMagnitude, Double(Int.max)] {
            #expect(MediaDuration.valid(invalid) == nil)
            #expect(MediaDuration.label(invalid, rounded: .up) == nil)
        }
    }

    @Test("New arrivals join the end of the active movie queue without replacing the player or preview")
    @MainActor
    func livePlayback() async throws {
        let files = (0 ..< 4).map { _ in URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov") }
        defer { for url in files { try? FileManager.default.removeItem(at: url) } }
        try await writeSyntheticPortraitMovie(to: files[0], metadata: [])
        for url in files.dropFirst() { try FileManager.default.copyItem(at: files[0], to: url) }
        let deck = PlaybackNavigationController()
        deck.enqueue([files[0]])
        let first = try #require(deck.topViewController as? PlaybackViewController)
        first.loadViewIfNeeded()
        let player = try #require(first.looper)
        #expect(deck.preview == nil)
        deck.enqueue([files[2], files[1], files[0]])
        let second = try #require(deck.preview)
        #expect(second.messageURL == files[1])
        deck.enqueue([files[2], files[3], files[1], files[0], files[3]])
        #expect(deck.topViewController === first)
        #expect(first.looper === player)
        #expect(deck.preview === second)
        for expected in files.dropFirst() {
            #expect(deck.advance())
            #expect((deck.topViewController as? PlaybackViewController)?.messageURL == expected)
            deck.enqueue(files)
        }
        #expect(!deck.advance())
    }

    @Test("Next advances a photo and movie once each and returns to the camera after the last tap")
    @MainActor
    func nextButton() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let deck = PlaybackNavigationController()
        deck.isNavigationBarHidden = true
        let previous = Current.presentViewContollersSubject.value
        Current.presentViewContollersSubject.send(.none)
        let photo = URL.randomURL.appendingPathExtension("jpg")
        let movie = URL.randomURL.appendingPathExtension("mov")
        defer {
            window.isHidden = true
            Current.presentViewContollersSubject.send(previous)
            for url in [photo, movie] { try? FileManager.default.removeItem(at: url) }
        }
        try #require(makeSolidImage(size: size, color: .red).jpegData(compressionQuality: 1)).write(to: photo)
        try await writeSyntheticPortraitMovie(to: movie, metadata: [])
        deck.enqueue([movie, photo])
        window.rootViewController = deck
        window.isHidden = false
        for url in [photo, movie] {
            let active = try #require(deck.topViewController as? PlaybackViewController)
            try #require(active.messageURL == url)
            window.layoutIfNeeded()
            let card = try #require(active.view)
            let safe = card.safeAreaLayoutGuide.layoutFrame
            let point = CGPoint(x: safe.maxX - 44, y: safe.minY + 28)
            let next = try #require(card.hitTest(point, with: nil) as? UIButton)
            try #require(next.accessibilityLabel == "Next tap")
            next.sendActions(for: .touchUpInside)
            next.sendActions(for: .touchUpInside)
            let deadline = ContinuousClock.now + .seconds(10)
            while FileManager.default.fileExists(atPath: url.path), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(10))
            }
            #expect(!FileManager.default.fileExists(atPath: url.path))
            if url == photo { #expect(FileManager.default.fileExists(atPath: movie.path)) }
        }
        #expect(Current.presentViewContollersSubject.value == .camera)
    }

    @Test("Back dissolves the whole stack once, silences playback, and leaves queued taps unread")
    @MainActor
    func backToCamera() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = UIViewController()
        window.rootViewController = camera
        window.isHidden = false
        let previous = Current.presentViewContollersSubject.value
        Current.presentViewContollersSubject.send(.none)
        defer {
            window.isHidden = true
            Current.presentViewContollersSubject.send(previous)
        }
        let files = (0 ..< 3).map { _ in URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov") }
        defer { for url in files { try? FileManager.default.removeItem(at: url) } }
        try await writeSyntheticPortraitMovie(to: files[0], metadata: [])
        for url in files.dropFirst() { try FileManager.default.copyItem(at: files[0], to: url) }

        let deck = PlaybackNavigationController()
        deck.modalPresentationStyle = .overCurrentContext
        deck.isNavigationBarHidden = true
        deck.enqueue([files[1], files[0]]) // Inbox snapshots arrive newest first.
        camera.present(deck, animated: false)
        defer { camera.dismiss(animated: false) }
        let tap = try #require(deck.topViewController as? PlaybackViewController)
        try #require(tap.messageURL == files[0])
        let stack = try #require(tap.view.descendant(PlaybackCardStack.self))
        let back = try #require(stack.descendant(UIButton.self, label: "Back to camera"))
        #expect(back.configuration?.image == UIImage(systemName: "chevron.backward"))
        try await Task.sleep(for: .milliseconds(300))
        back.sendActions(for: .touchUpInside)
        back.sendActions(for: .touchUpInside)
        deck.enqueue([files[2]])
        #expect(deck.isReturningToCamera && !stack.isUserInteractionEnabled)
        #expect(tap.looper?.isPaused == true)
        #expect(!deck.advance())
        #expect(deck.topViewController === tap)
        #expect(deck.preview?.messageURL == files[1])
        // Navigation and the card dissolve can finish on different main-actor turns.
        let deadline = ContinuousClock.now + .seconds(10)
        while (Current.presentViewContollersSubject.value != .camera || (!stack.isHidden && stack.alpha != 0)),
              ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(Current.presentViewContollersSubject.value == .camera)
        #expect(stack.isHidden || stack.alpha == 0)
        #expect(stack.layer.mask == nil)
        #expect(tap.view.layer.sublayers?.contains(where: { $0 is CAMetalLayer }) != true)
        #expect(!FileManager.default.fileExists(atPath: files[0].path))
        #expect(files.dropFirst().allSatisfy { FileManager.default.fileExists(atPath: $0.path) })
    }

    @Test("Metal dissolve pauses in the background and resumes without a time jump")
    @MainActor
    func suspendDissolve() async throws {
        guard !UIAccessibility.isReduceMotionEnabled else { return }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let controller = UIViewController()
        window.rootViewController = controller
        window.isHidden = false
        defer { window.isHidden = true }
        let stack = UIView(frame: CGRect(origin: .zero, size: size))
        controller.view.addSubview(stack)
        let effect = FlashpaperCardDissolve()
        let rendererDeadline = ContinuousClock.now + .seconds(10)
        while !effect.hasPreparedRenderer, ContinuousClock.now < rendererDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        try #require(effect.hasPreparedRenderer)
        var completed = false
        effect.run(on: stack) { completed = true }
        let preparedDeadline = ContinuousClock.now + .seconds(10)
        while effect.isDisplayLinkPaused == nil, !completed, ContinuousClock.now < preparedDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        try #require(!completed)
        NotificationCenter.default.post(name: UIApplication.willResignActiveNotification, object: UIApplication.shared)
        #expect(effect.isRenderingSuspended && effect.isDisplayLinkPaused == true)
        try await Task.sleep(for: .milliseconds(100))
        #expect(!completed)
        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: UIApplication.shared)
        #expect(!effect.isRenderingSuspended && effect.isDisplayLinkPaused == false)
        let finishDeadline = ContinuousClock.now + .seconds(10)
        while !completed, ContinuousClock.now < finishDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(completed && stack.isHidden && stack.layer.mask == nil)
    }

    @Test("A preview arriving under a moving card leaves the gesture intact")
    @MainActor
    func arrivalDuringDrag() throws {
        let stack = PlaybackCardStack(frame: CGRect(origin: .zero, size: size))
        let visible = UIView()
        let incoming = UIView()
        stack.show(visible, over: nil)
        stack.track(CGPoint(x: -126, y: 25))
        let front = try #require(visible.superview)
        let moving = front.layer.transform
        #expect(!CATransform3DIsIdentity(moving))
        stack.setPreview(incoming)
        #expect(incoming.superview?.isHidden == false)
        #expect(CATransform3DEqualToTransform(moving, front.layer.transform))
    }

    @Test("A deliberate lift plucks once, then slide pulses grow until the threshold")
    func dragFeedback() {
        var feedback = PlaybackDragFeedback()
        let threshold = PlaybackFlick.distanceThreshold(in: size)
        var pulses: [CGFloat] = []
        for step in 0 ..< 4 {
            let distance = (CGFloat(step) + 0.5) * threshold / 4
            let time = TimeInterval(step)
            let cue = feedback.update(distance: distance, in: size, now: time)
            if step == 0 { #expect(cue == .pluck) }
            if case let .drag(strength) = cue { pulses.append(strength) }
            let held = feedback.update(distance: distance, in: size, now: time + 0.5)
            #expect(held == nil)
        }
        #expect(pulses.count == 3)
        #expect(zip(pulses, pulses.dropFirst()).allSatisfy { $0 < $1 })
        let cues = [1.01, 1.03, 0.99, 1.02, 0.6, 1.1].compactMap { (progress: CGFloat) in
            feedback.update(distance: threshold * progress, in: size, now: 5)
        }
        #expect(cues == [.threshold, .selection, .threshold])
    }

    @Test("Fast movement skips intermediate pulses without delaying the threshold")
    func rapidDragFeedback() {
        var feedback = PlaybackDragFeedback()
        let cues = [10, 65, 105, 140, 170].compactMap { distance in
            feedback.update(distance: CGFloat(distance), in: size, now: 0)
        }
        #expect(cues == [.pluck, .threshold])
    }

    @Test("Jitter stays quiet and dragging the card home by hand rearms pickup exactly once")
    func manualSnapBack() {
        var feedback = PlaybackDragFeedback()
        let cues = [0, 2, 5, 7, 15, 15, 4, 1, 0, 2, 7, 0].enumerated().compactMap { step, distance in
            feedback.update(distance: CGFloat(distance), in: size, now: Double(step) / 10)
        }
        #expect(cues == [.pluck, .settle, .pluck, .settle])
        #expect(!feedback.didMove)
    }

    @Test("The return impact follows the displayed card home, with no extra tap on interruption")
    @MainActor
    func snapBackFeedback() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIViewController()
        window.isHidden = false
        defer { window.isHidden = true }
        let stack = PlaybackCardStack(frame: CGRect(origin: .zero, size: size))
        let card = UIView()
        window.rootViewController?.view.addSubview(stack)
        stack.show(card, over: UIView())
        stack.layoutIfNeeded()
        let front = try #require(card.superview?.layer)
        var cues: [Haptics.Cue] = []
        var landingOffsets: [CGFloat] = []
        stack.onFeedback = { cue in
            cues.append(cue)
            if cue == .settle {
                let offset = front.presentation()?.transform.m42 ?? front.transform.m42
                landingOffsets.append(offset)
            }
        }
        stack.track(CGPoint(x: 0, y: -90))
        try await Task.sleep(for: .milliseconds(80))
        #expect(cues == [.pluck])
        stack.release(velocity: CGPoint(x: 0, y: 220))
        #expect(cues == [.pluck])
        // A busy simulator may resume the test before it delivers the next
        // display link callback. Check the actual landing, including its offset.
        let deadline = ContinuousClock.now + .seconds(10)
        while landingOffsets.isEmpty && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(16))
        }
        #expect(cues == [.pluck, .settle])
        let landing = try #require(landingOffsets.first)
        #expect(abs(landing) < 20)

        stack.track(CGPoint(x: 0, y: 72))
        stack.release(velocity: .zero)
        stack.track(CGPoint(x: 0, y: 60))
        try await Task.sleep(for: .milliseconds(450))
        #expect(cues == [.pluck, .settle, .pluck])
        stack.release(velocity: CGPoint(x: 0, y: 1000))
        try await Task.sleep(for: .milliseconds(550))
        #expect(cues == [.pluck, .settle, .pluck, .flick])
    }

    @Test("Playback fills the screen behind the bars and reveals a full-size tap during a drag")
    @MainActor
    func fullBleedPlayback() throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("jpg")
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        try #require(image.jpegData(compressionQuality: 1)).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }

        let controller = PlaybackViewController(messageURL: url)
        controller.additionalSafeAreaInsets = UIEdgeInsets(top: 110, left: 0, bottom: 90, right: 0)
        controller.view.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        controller.view.layoutIfNeeded()
        #expect(controller.view.descendant(CurrentSongView.self)?.isHidden == true)
        let stack = try #require(controller.view.subviews.compactMap { $0 as? PlaybackCardStack }.first)
        let card = UIView()
        let preview = UIView()
        stack.show(card, over: preview)
        #expect(card.convert(card.bounds, to: controller.view) == controller.view.bounds)
        #expect(card.superview?.layer.cornerRadius == 0)
        stack.track(CGPoint(x: -120, y: 30))
        #expect(preview.convert(preview.bounds, to: controller.view) == controller.view.bounds)
        #expect(preview.superview?.layer.cornerRadius == 0)
    }

    @Test("Legacy photos ignore song info and omit it when saved", arguments: ["public.jpeg", "public.heic"])
    @MainActor
    func legacyPhoto(_ type: String) throws {
        let fields = ["group": "Weekend", "author": "Jane", "songTitle": "Title", "songArtist": "Artist",
                      "songId": "12345", "songCoverArt": "Y292ZXI="]
        let comment = try JSONEncoder().encode(fields).base64EncodedString()
        let metadata = [kCGImagePropertyExifDictionary: [kCGImagePropertyExifUserComment: comment]]
        let image = makeSolidImage(size: CGSize(width: 64, height: 64), color: .blue)
        let bytes = NSMutableData()
        let dest = try #require(CGImageDestinationCreateWithData(bytes, type as CFString, 1, nil))
        CGImageDestinationAddImage(dest, try #require(image.cgImage), metadata as CFDictionary)
        try #require(CGImageDestinationFinalize(dest))
        let photo = bytes as Data
        #expect(photo.playbackMetadata?.group == "Weekend")
        #expect(photo.playbackMetadata?.title == nil)
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try photo.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let controller = PlaybackViewController(messageURL: url)
        controller.loadViewIfNeeded()
        #expect(controller.view.descendant(CurrentSongView.self)?.isHidden == true)

        let saved = try photo.removingLegacyPhotoMusic()
        let source = try #require(CGImageSourceCreateWithData(saved as CFData, nil))
        let props = try #require(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any])
        let exif = try #require(props[kCGImagePropertyExifDictionary as String] as? [String: Any])
        let clean = try #require(exif[kCGImagePropertyExifUserComment as String] as? String)
        let data = try #require(Data(base64Encoded: clean))
        let result = try JSONDecoder().decode([String: String].self, from: data)
        #expect(result == ["group": "Weekend", "author": "Jane"])
    }

    @Test("The video row keeps music between Download and Favorite above a full-width footer",
          arguments: [false, true])
    @MainActor
    func songWithoutArtwork(gallery: Bool) async throws {
        let title = "A very long song title that needs to truncate"
        let music = MusicMetadataSnapshot(coverArtData: nil, title: title, artist: nil, songId: nil)
        // Encoding a movie on a busy simulator can outlast the "Just now" window.
        let recordedAt = Date(timeIntervalSince1970: 1_577_836_800)
        let metadata = [AVMetadataItem].movieMetadata(group: nil, author: nil, address: "Stale address",
                                                      location: nil, date: recordedAt, music: music)
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        try await writeSyntheticPortraitMovie(to: url, metadata: metadata)
        defer { try? FileManager.default.removeItem(at: url) }

        let controller = PlaybackViewController(messageURL: url, source: gallery ? .gallery : .inbox)
        controller.view.frame = CGRect(x: 0, y: 0, width: 320, height: 568)
        controller.view.layoutIfNeeded()
        let deadline = ContinuousClock.now + .seconds(15)
        let song = try #require(controller.view.descendant(CurrentSongView.self))
        while song.isHidden, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(!song.isHidden)
        #expect(song.accessibilityLabel == title)
        controller.view.layoutIfNeeded()
        let save = try #require(controller.view.descendant(UIButton.self, label: "Save to Photos"))
        let heart = try #require(controller.view.descendant(UIButton.self, label: "Favorite"))
        let location = try #require(controller.view.descendant(PlaybackLocationView.self))
        #expect(song.frame.minX == save.frame.maxX + 12)
        #expect(song.frame.maxX == heart.frame.minX - 12)
        #expect(song.frame.midX == controller.view.bounds.midX)
        #expect(song.frame.height == save.frame.height && song.frame.height == heart.frame.height)
        #expect(song.frame.midY == save.frame.midY && song.frame.midY == heart.frame.midY)
        #expect(location.frame.minX == save.frame.minX)
        #expect(location.frame.maxX == heart.frame.maxX)
        #expect(location.effect is UIGlassEffect)
        #expect(song.allTargets.count == 1)
        #expect(location.accessibilityLabel == recordedAt.formatted(.relative(presentation: .numeric, unitsStyle: .abbreviated)))
        #expect(controller.view.descendant(MKMapView.self) == nil)
        #expect(controller.view.descendant(MapViewOverlay.self) == nil)
        let mosaic = song.superview?.subviews.compactMap { $0 as? UIImageView }
            .first { $0.image === MapViewOverlay.privacyMosaic }
        if gallery {
            #expect(mosaic == nil)
            #expect(song.frame.maxY == location.frame.minY - 16)
        } else {
            let map = try #require(mosaic)
            #expect(map.layer.magnificationFilter == .nearest)
            #expect(song.frame.maxY == map.frame.minY - 16)
            #expect(map.frame.contains(location.frame))
        }
    }

    @Test("A sender pin uses the embedded portrait, never the song cover or the viewer's location",
          arguments: [true, false])
    @MainActor
    func senderMapPin(hasPortrait: Bool) async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let portrait = makeSolidImage(size: CGSize(width: 70, height: 42), color: .green)
        let album = makeSolidImage(size: CGSize(width: 42, height: 42), color: .red)
        let song = MusicMetadataSnapshot(coverArtData: album.pngData(), title: "Song", artist: "Artist", songId: nil)
        let metadata = [AVMetadataItem].movieMetadata(group: "Friends", author: "Alex", address: nil,
                                                      location: CLLocation(latitude: 37.8, longitude: -122.45),
                                                      date: Date(timeIntervalSince1970: 1_577_836_800),
                                                      avatarData: hasPortrait ? portrait.pngData() : nil, music: song)
        try await writeSyntheticPortraitMovie(to: url, metadata: metadata)
        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: 420, height: 912)
        controller.view.layoutIfNeeded()
        let deadline = ContinuousClock.now + .seconds(15)
        while controller.view.descendant(MKMapView.self) == nil, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let map = try #require(controller.view.descendant(MKMapView.self))
        controller.view.layoutIfNeeded()
        let songView = try #require(controller.view.descendant(CurrentSongView.self))
        #expect(songView.accessibilityLabel == "Song, Artist")
        #expect(songView.frame.maxY == map.convert(map.bounds, to: songView.superview).minY - 16)
        let link = try #require(songView.subviews.compactMap { $0 as? UIImageView }
            .first { $0.image == UIImage(systemName: "arrow.up.right") })
        #expect(link.bounds.width > 0 && link.bounds.width == link.intrinsicContentSize.width)
        let sender = try #require(map.annotations.compactMap { $0 as? MKPointAnnotation }.first)
        let marker = try #require(controller.mapView(map, viewFor: sender))
        #expect(controller.mapView(map, viewFor: map.userLocation) == nil)
        #expect(controller.view.descendant(UIButton.self, label: "Next tap")?.configuration?.image == UIImage(systemName: "chevron.right"))
        if hasPortrait {
            let pin = try #require(marker as? SenderPhotoPin)
            let image = try #require(pin.image)
            #expect(pin.accessibilityLabel == "Alex")
            #expect(pin.centerOffset.y == -image.size.height / 2)
            let ci = try #require(CIImage(image: image))
            let context = CIContext()
            func pixel(_ y: CGFloat) -> [UInt8] {
                var rgba = [UInt8](repeating: 0, count: 4)
                context.render(ci, toBitmap: &rgba, rowBytes: 4,
                               bounds: CGRect(x: ci.extent.midX, y: y * image.scale, width: 1, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
                return rgba
            }
            let center = pixel(30)
            #expect(center[1] > 220 && center[0] < 60)
            #expect(pixel(7)[3] == 255, "There should be no seam between the tip and portrait")
        } else {
            #expect((marker as? MKMarkerAnnotationView)?.markerTintColor == .systemYellow)
        }
    }

    @Test("The footer omits stale addresses and distances without a valid shared location")
    @MainActor
    func locationPrivacy() {
        let panel = PlaybackLocationView()
        var metadata = PlaybackMetadata(group: "Friends", author: "Alex", thumbnail: UIImage(), date: .now,
                                        location: CLLocation(latitude: 37.8, longitude: -122.45),
                                        address: "San Francisco, California, United States")
        panel.configure(playbackMetadata: metadata)
        #expect(panel.accessibilityLabel?.contains("San Francisco") == true)
        metadata.location = CLLocation(latitude: 100, longitude: 0)
        panel.configure(playbackMetadata: metadata)
        #expect(panel.accessibilityLabel == "Just now")
        metadata.location = nil
        panel.configure(playbackMetadata: metadata)
        #expect(panel.accessibilityLabel == "Just now")
        panel.configure(playbackMetadata: nil)
        #expect(panel.isHidden)
        #expect(panel.accessibilityLabel == nil)
    }

    @Test("Header, map and footer buttons line up on both edges", arguments: [320, 420])
    @MainActor
    func playbackControlAlignment(width: Int) throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("jpg")
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        let photo = try #require(image.jpegData(compressionQuality: 1))
        let shared = try #require(photo.updateMetadata(group: "Test", author: "Alex",
                                                        address: "San Francisco, California, United States",
                                                        location: CLLocation(latitude: 37.8, longitude: -122.45),
                                                        date: .now))
        try shared.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: width, height: 800)
        controller.view.layoutIfNeeded()
        let root = try #require(controller.view)
        func frame(_ name: String) throws -> CGRect {
            let control = try #require(root.descendant(UIButton.self, label: name))
            return control.convert(control.bounds, to: root)
        }
        let close = try frame("Back to camera")
        let next = try frame("Next tap")
        #expect(next.size == close.size && next.midY == close.midY)
        let dismiss = try #require(root.descendant(UIButton.self, label: "Back to camera"))
        #expect(dismiss.configuration?.image == UIImage(systemName: "flame.fill"))
        #expect(dismiss.accessibilityCustomActions?.contains { $0.name == "Next tap" } == true)
        #expect(close.size == CGSize(width: 48, height: 48))
        let save = try frame("Save to Photos")
        let heart = try frame("Favorite")
        let panel = try #require(root.descendant(PlaybackLocationView.self))
        let footer = panel.convert(panel.bounds, to: root)
        #expect(!panel.isHidden)
        #expect(panel.accessibilityLabel?.contains("San Francisco") == true)
        #expect(footer.midX == root.bounds.midX)
        #expect(footer.minX == save.minX && footer.maxX == heart.maxX)
        #expect(footer.height == save.height && footer.maxY == root.bounds.maxY - 8)
        #expect(save.midY == heart.midY && save.maxY == 0.66 * root.bounds.height - 16)
        #expect(save.midX == close.midX)
        #expect(root.descendant(CurrentSongView.self)?.isHidden == true)
        let layer = try frame("Show satellite map")
        let dimension = try frame("Show 3D map")
        let plus = try frame("Zoom in")
        let minus = try frame("Zoom out")
        let both = try frame("Show both locations")
        #expect(layer.midX == close.midX && dimension.midX == close.midX)
        #expect(heart.midX == CGFloat(width) - close.midX)
        #expect(next.midX == heart.midX)
        #expect(plus.midX == heart.midX && minus.midX == heart.midX && both.midX == heart.midX)
        #expect(layer.midY == both.midY && dimension.midY == plus.midY)
        #expect(both.maxY < plus.minY && plus.maxY == minus.minY)
        #expect(heart.maxY < both.minY && minus.maxY < footer.minY)
        #expect(save.maxY < layer.minY && layer.maxY < dimension.minY && dimension.maxY < footer.minY)
        for control in [layer, dimension, plus, minus, both, heart] {
            #expect(control.size == close.size)
        }
    }

    @Test("Playback maps zoom in and out from street level and support live camera tilt")
    @MainActor
    func playbackMapZoom() throws {
        let url = URL.randomURL.appendingPathExtension("jpg")
        let image = makeSolidImage(size: CGSize(width: 32, height: 48), color: .blue)
        let photo = try #require(image.jpegData(compressionQuality: 1))
        let sender = CLLocation(latitude: 37.8, longitude: -122.45)
        let shared = try #require(photo.updateMetadata(group: "Test", author: "Alex", address: "San Francisco",
                                                      location: sender, date: .now))
        try shared.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let oldTilt = Current.mapDimensionSubject.value
        let oldGroup = Current.mapAnnotationsSubject.value
        let oldLayer = Current.mapSatelliteSubject.value
        defer {
            Current.mapDimensionSubject.send(oldTilt)
            Current.mapAnnotationsSubject.send(oldGroup)
            Current.mapSatelliteSubject.send(oldLayer)
        }
        Current.mapDimensionSubject.send(.two)
        Current.mapAnnotationsSubject.send(.them)
        Current.mapSatelliteSubject.send(false)
        let controller = PlaybackViewController(messageURL: url)
        controller.view.frame = CGRect(x: 0, y: 0, width: 402, height: 874)
        controller.view.layoutIfNeeded()
        let overlay = try #require(controller.view.descendant(MapViewOverlay.self))
        let map = try #require(controller.view.descendant(MKMapView.self))
        let zoomIn = try #require(overlay.descendant(UIButton.self, label: "Zoom in"))
        let zoomOut = try #require(overlay.descendant(UIButton.self, label: "Zoom out"))
        #expect(zoomIn.configuration?.image == UIImage(systemName: "plus"))
        #expect(zoomOut.configuration?.image == UIImage(systemName: "minus"))
        let ancestors = sequence(first: zoomIn as UIView, next: { $0.superview })
        let glass = try #require(ancestors.compactMap { $0 as? UIVisualEffectView }.first)
        #expect(glass.effect is UIGlassEffect)
        #expect(zoomOut.isDescendant(of: glass.contentView))
        #expect(glass.bounds.size == CGSize(width: 48, height: 96))
        let layer = try #require(overlay.descendant(UIButton.self, label: "Show satellite map"))
        let tilt = try #require(overlay.descendant(UIButton.self, label: "Show 3D map"))
        let both = try #require(overlay.descendant(UIButton.self, label: "Show both locations"))
        #expect(zoomIn.isEnabled && zoomOut.isEnabled)
        #expect(overlay.zoom.distance == 1000)
        let slider = try #require(overlay.descendant(UISlider.self, label: "Map angle"))
        #expect(slider.isHidden)
        tilt.sendActions(for: .touchUpInside)
        controller.view.layoutIfNeeded()
        #expect(!slider.isHidden && slider.isContinuous)
        #expect(tilt.accessibilityLabel == "Show 2D map")
        let track = slider.convert(slider.bounds, to: overlay)
        let button = tilt.convert(tilt.bounds, to: overlay)
        #expect(track.midX == button.midX && track.minY == button.maxY)
        #expect(track.width >= 44 && track.height > track.width)
        #expect(track.maxY < overlay.bounds.height - 56)
        let hit = try #require(overlay.hitTest(CGPoint(x: track.midX, y: track.midY), with: nil))
        #expect(hit === slider || hit.isDescendant(of: slider))
        let heading = map.camera.heading
        for angle: Float in [10, 25, 0, 30] {
            slider.value = angle
            slider.sendActions(for: .valueChanged)
            #expect(abs(map.camera.pitch - CGFloat(angle)) < 1)
            #expect(abs(map.camera.heading - heading) < 1)
            #expect(abs(map.camera.centerCoordinateDistance - 1000) < 5)
            #expect(slider.accessibilityValue == "\(Int(angle))°")
        }
        tilt.sendActions(for: .touchUpInside)
        #expect(slider.isHidden && map.camera.pitch == 0)
        #expect(tilt.accessibilityLabel == "Show 3D map")

        for direction in [zoomIn, zoomOut] {
            let inward = direction === zoomIn
            let reverse = inward ? zoomOut : zoomIn
            var steps = 0
            while direction.isEnabled && steps < 24 {
                let before = map.camera.centerCoordinateDistance
                direction.sendActions(for: .touchUpInside)
                let after = map.camera.centerCoordinateDistance
                #expect(inward ? after < before : after > before)
                steps += 1
                if !inward && steps == 3 {
                    #expect(zoomIn.accessibilityValue == "City")
                    #expect(overlay.zoom.distance == 15000 && zoomOut.isEnabled)
                }
                if direction.isEnabled {
                    #expect(abs(map.camera.centerCoordinate.latitude - sender.coordinate.latitude) < 0.001)
                    #expect(abs(map.camera.centerCoordinate.longitude - sender.coordinate.longitude) < 0.001)
                }
            }
            #expect(!direction.isEnabled && reverse.isEnabled)
            let limit = map.camera.centerCoordinateDistance
            #expect(inward ? limit < 50 : limit > 10_000_000)
            direction.sendActions(for: .touchUpInside)
            #expect(map.camera.centerCoordinateDistance == limit)
            for _ in 0 ..< steps {
                reverse.sendActions(for: .touchUpInside)
            }
            #expect(overlay.zoom.distance == 1000)
            #expect(zoomIn.isEnabled && zoomOut.isEnabled)
        }
        zoomOut.sendActions(for: .touchUpInside)
        #expect(overlay.zoom.distance == 2500)
        let next = MapViewOverlay()
        #expect(next.zoom.distance == 1000)
        layer.sendActions(for: .touchUpInside)
        #expect(map.mapType == .hybridFlyover)
        #expect(layer.accessibilityLabel == "Show street map")
        tilt.sendActions(for: .touchUpInside)
        #expect(map.mapType == .hybridFlyover)
        #expect(tilt.accessibilityLabel == "Show 2D map")
        #expect(abs(map.camera.pitch - 30) < 1)
        layer.sendActions(for: .touchUpInside)
        #expect(map.mapType == .mutedStandard)
        #expect(tilt.accessibilityLabel == "Show 2D map")
        both.sendActions(for: .touchUpInside)
        #expect(!zoomIn.isEnabled && !zoomOut.isEnabled && !tilt.isEnabled && slider.isHidden)
        zoomIn.sendActions(for: .touchUpInside)
        #expect(overlay.zoom.distance == 2500)
        #expect(both.accessibilityLabel == "Zoom to sender")
        both.sendActions(for: .touchUpInside)
        #expect(zoomIn.isEnabled && zoomOut.isEnabled && tilt.isEnabled && !slider.isHidden)
        zoomIn.sendActions(for: .touchUpInside)
        #expect(zoomOut.accessibilityValue == "Street")
        #expect(abs(map.camera.pitch - 30) < 1)
        slider.value = 60
        slider.sendActions(for: .valueChanged)
        let streetAngle = map.camera.pitch
        zoomOut.sendActions(for: .touchUpInside)
        #expect(abs(CGFloat(slider.value) - map.camera.pitch) < 1)
        zoomIn.sendActions(for: .touchUpInside)
        #expect(abs(map.camera.pitch - streetAngle) < 1)
    }

    @Test("Apple Music links use a positive catalog ID or an escaped title and artist search")
    func songDestinations() throws {
        let song = try #require(PlaybackSong(title: "  Midnight City ", artist: "M83", songID: "1674217008"))
        #expect(song.musicURL?.absoluteString == "https://music.apple.com/song/1674217008")
        for id in [nil, "0", "invalid/track", "-1"] as [String?] {
            let track = try #require(PlaybackSong(title: "A+B & C", artist: "X #2", songID: id))
            #expect(track.musicURL?.absoluteString == "https://music.apple.com/search?term=A%2BB%20%26%20C%20X%20%232")
        }
        #expect(PlaybackSong(title: "  ", artist: "M83", songID: nil) == nil)
    }

    private func project(_ p: CGPoint, through t: CATransform3D) -> CGPoint {
        let w = t.m14 * p.x + t.m24 * p.y + t.m44
        return CGPoint(x: (t.m11 * p.x + t.m21 * p.y + t.m41) / w,
                       y: (t.m12 * p.x + t.m22 * p.y + t.m42) / w)
    }

    @Test("The grabbed point stays under the finger as the card tilts in 3D")
    func gripTracking() {
        for grip in [CGPoint.zero, CGPoint(x: 85, y: -220), CGPoint(x: -96, y: 192)] {
            let motion = PlaybackCardMotion(size: size, grip: grip)
            #expect(CATransform3DIsIdentity(motion.drag(.zero)))
            for delta in [CGPoint(x: 150, y: 35), CGPoint(x: 0, y: -195), CGPoint(x: -60, y: 130)] {
                let pose = motion.drag(delta)
                let position = project(grip, through: pose)
                #expect(abs(position.x - grip.x - delta.x) < 0.001)
                #expect(abs(position.y - grip.y - delta.y) < 0.001)
                #expect(!CATransform3DIsAffine(pose))
            }
        }
    }

    @Test("Opposite grips spin in opposite directions for both horizontal and vertical swipes")
    func gripChangesRoll() {
        let right = CGPoint(x: 165, y: 0)
        let up = CGPoint(x: 0, y: -165)
        let top = PlaybackCardMotion(size: size, grip: CGPoint(x: 0, y: -120))
        let bottom = PlaybackCardMotion(size: size, grip: CGPoint(x: 0, y: 120))
        let left = PlaybackCardMotion(size: size, grip: CGPoint(x: -120, y: 0))
        let rightHand = PlaybackCardMotion(size: size, grip: CGPoint(x: 120, y: 0))
        #expect(top.drag(right).m12 > 0.1)
        #expect(bottom.drag(right).m12 < -0.1)
        #expect(left.drag(up).m21 < -0.1)
        #expect(rightHand.drag(up).m21 > 0.1)
        let end = PlaybackFlick.exitPoint(along: right, in: size)
        let slow = top.flight(to: end, speed: 0)
        let fast = top.flight(to: end, speed: 2200)
        #expect(abs(atan2(fast.m12, fast.m11)) > abs(atan2(slow.m12, slow.m11)))
    }

    @Test("Every rotated corner clears the screen even on a tall phone")
    func flightClearsScreen() {
        for viewport in [CGSize(width: 420, height: 912), CGSize(width: 1024, height: 768)] {
            let halfX = viewport.width / 2
            let halfY = viewport.height / 2
            let corners = [CGPoint(x: halfX, y: halfY), CGPoint(x: -halfX, y: halfY),
                           CGPoint(x: -halfX, y: -halfY), CGPoint(x: halfX, y: -halfY)]
            let motion = PlaybackCardMotion(size: viewport, grip: CGPoint(x: 60, y: -120))
            for angle in stride(from: 0.0, to: 2 * Double.pi, by: Double.pi / 8) {
                let direction = CGPoint(x: cos(angle), y: sin(angle))
                let destination = PlaybackFlick.exitPoint(along: direction, in: viewport)
                let pose = motion.flight(to: destination, speed: 2200)
                let points = corners.map { project($0, through: pose) }
                let clearsX = points.allSatisfy { $0.x > halfX } || points.allSatisfy { $0.x < -halfX }
                let clearsY = points.allSatisfy { $0.y > halfY } || points.allSatisfy { $0.y < -halfY }
                #expect(clearsX || clearsY)
            }
        }
    }

    @Test("A short drag or a pull back toward the center keeps the current tap")
    func returnsToCenter() {
        let short = PlaybackFlick(translation: CGPoint(x: 65, y: 20), velocity: .zero)
        let reverse = PlaybackFlick(translation: CGPoint(x: -190, y: 20), velocity: CGPoint(x: 500, y: 0))
        let jitter = PlaybackFlick(translation: CGPoint(x: 3, y: 5), velocity: CGPoint(x: 800, y: 900))
        #expect(short.destination(in: size) == nil)
        #expect(reverse.destination(in: size) == nil)
        #expect(jitter.destination(in: size) == nil)
    }

    @Test("Flicks carry momentum and long drags work equally in either axis")
    func directionalFlicks() throws {
        let quick = PlaybackFlick(translation: CGPoint(x: 31, y: 0), velocity: CGPoint(x: 950, y: -500))
        let destination = try #require(quick.destination(in: size))
        #expect(destination.x > size.width)
        #expect(destination.y < 0)
        for offset in [CGPoint(x: -180, y: 0), CGPoint(x: 0, y: -180), CGPoint(x: 0, y: 180)] {
            let drag = PlaybackFlick(translation: offset, velocity: .zero)
            let end = try #require(drag.destination(in: size))
            #expect(abs(end.x) > size.width || abs(end.y) > size.height)
            #expect(end.x * offset.x + end.y * offset.y > 0)
        }
    }

    @Test("Cancelling a drag preserves the card and repeated releases advance only once")
    @MainActor
    func cancelAndAdvance() async throws {
        let stack = PlaybackCardStack(frame: CGRect(origin: .zero, size: size))
        let card = UIView()
        stack.show(card, over: UIView())
        stack.layoutIfNeeded()
        var advances = 0
        var cues = [Haptics.Cue]()
        stack.onFeedback = { cues.append($0) }
        stack.onAdvance = { advances += 1 }
        stack.track(CGPoint(x: 210, y: 30))
        let movingLayer = try #require(card.superview?.layer)
        let position = project(.zero, through: movingLayer.transform)
        #expect(position == CGPoint(x: 210, y: 30))
        stack.release(velocity: .zero, cancelled: true)
        #expect(!stack.isAdvancing)
        #expect(CATransform3DIsIdentity(movingLayer.transform))
        #expect(advances == 0)
        #expect(!cues.contains(.flick))

        stack.track(CGPoint(x: -32, y: 0))
        stack.release(velocity: CGPoint(x: -1100, y: 0))
        stack.release(velocity: CGPoint(x: -1100, y: 0))
        #expect(stack.isAdvancing)
        let deadline = ContinuousClock.now + .seconds(10)
        while advances == 0, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(advances == 1)
        #expect(cues.filter { $0 == .flick }.count == 1)
    }

    @Test("Save to Photos stages an independent video snapshot synchronously before immediate dismissal (F030)")
    @MainActor
    func saveStagesSnapshotBeforeImmediateDismissal() async throws {
        let root = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let inboxMovie = root.appending(component: "ephemeral.mov")
        try await writeSyntheticPortraitMovie(to: inboxMovie, metadata: [])
        let originalBytes = try Data(contentsOf: inboxMovie)
        let store = SavedTapStore(directory: root.appending(path: "saved", directoryHint: .isDirectory))

        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let deck = PlaybackNavigationController()
        let tap = PlaybackViewController(messageURL: inboxMovie, source: .inbox, savedTaps: store)
        deck.setViewControllers([tap], animated: false)
        window.rootViewController = deck
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()

        let stagedURL = Mutex<URL?>(nil)
        let gate = Mutex<CheckedContinuation<Void, Never>?>(nil)
        let observedBytes = Mutex<Data?>(nil)
        tap.savePhotoLibraryAsset = { asset in
            guard case let .video(url, _) = asset else { return false }
            stagedURL.withLock { $0 = url }
            await withCheckedContinuation { continuation in
                gate.withLock { $0 = continuation }
            }
            observedBytes.withLock { $0 = try? Data(contentsOf: url) }
            return true
        }

        // Tap Save and immediately dismiss on the exact same main-actor turn before Task runs.
        tap.saveTapAction()
        tap.dismissAction()

        #expect(!FileManager.default.fileExists(atPath: inboxMovie.path))
        let waitGate = ContinuousClock.now + .seconds(5)
        while gate.withLock({ $0 }) == nil, ContinuousClock.now < waitGate {
            try await Task.sleep(for: .milliseconds(10))
        }
        let continuation = try #require(gate.withLock { let c = $0; $0 = nil; return c })
        let tempURL = try #require(stagedURL.withLock { $0 })
        #expect(tempURL != inboxMovie)
        #expect(FileManager.default.fileExists(atPath: tempURL.path))
        continuation.resume()

        let waitCleanup = ContinuousClock.now + .seconds(5)
        while FileManager.default.fileExists(atPath: tempURL.path), ContinuousClock.now < waitCleanup {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(observedBytes.withLock { $0 } == originalBytes)
        #expect(!FileManager.default.fileExists(atPath: tempURL.path))
    }

    @Test("PlayerLooper resumes on foreground activation and audio interruption end unless user paused (F111)")
    @MainActor
    func playerLooperResumesOnLifecycleNotifications() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent("looper-\(UUID().uuidString).mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])

        let center = NotificationCenter()
        let audioPrepCalls = Mutex<Int>(0)
        let looper = PlayerLooper(
            videoURL: url,
            notificationCenter: center,
            prepareAudio: {
                audioPrepCalls.withLock { $0 += 1 }
                return true
            }
        )
        let host = CALayer()
        host.frame = CGRect(x: 0, y: 0, width: 180, height: 320)
        looper.start(in: host)
        defer { looper.stop() }

        let player = try #require(looper.activePlayer)

        // play() can set rate before the item is ready. Don't simulate another pause
        // until this resume has prepared audio and the playback clock has advanced.
        func playbackAdvances(after previousCalls: Int) async throws -> Bool {
            let deadline = ContinuousClock.now + .seconds(5)
            var playingSince: CMTime?
            while ContinuousClock.now < deadline {
                if audioPrepCalls.withLock({ $0 }) > previousCalls, player.currentItem?.status == .readyToPlay,
                   player.timeControlStatus == .playing, player.rate > 0 {
                    let time = player.currentTime()
                    if let playingSince, time > playingSince { return true }
                    playingSince = time
                } else {
                    playingSince = nil
                }
                try await Task.sleep(for: .milliseconds(20))
            }
            return false
        }
        try #require(await playbackAdvances(after: 0))

        // Simulate iOS pausing AVQueuePlayer on backgrounding while !looper.isPaused.
        player.pause()
        #expect(player.rate == 0 && !looper.isPaused)
        let beforeForeground = audioPrepCalls.withLock { $0 }
        center.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        try #require(await playbackAdvances(after: beforeForeground))

        // Simulate audio interruption ending while !looper.isPaused.
        player.pause()
        #expect(player.rate == 0)
        let beforeInterruption = audioPrepCalls.withLock { $0 }
        center.post(
            name: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            userInfo: [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.ended.rawValue]
        )
        try #require(await playbackAdvances(after: beforeInterruption))

        // Single-tap togglePlayback resumes an externally paused player instead of requiring two taps.
        player.pause()
        #expect(player.rate == 0 && !looper.isPaused)
        let beforeTap = audioPrepCalls.withLock { $0 }
        let pausedAfterTap = looper.togglePlayback()
        #expect(!pausedAfterTap && !looper.isPaused)
        try #require(await playbackAdvances(after: beforeTap))

        // User-initiated pause must NOT auto-resume on foreground or interruption end.
        looper.isPaused = true
        #expect(player.rate == 0)
        let whilePaused = audioPrepCalls.withLock { $0 }
        center.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        center.post(
            name: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            userInfo: [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.ended.rawValue]
        )
        try await Task.sleep(for: .milliseconds(150))
        #expect(player.rate == 0 && looper.isPaused)
        #expect(audioPrepCalls.withLock { $0 } == whilePaused)
    }

    @Test("Card dissolve started while already suspended completes promptly upon resume (F196)")
    @MainActor
    func cardDissolveStartedWhileSuspendedResumesWithoutDelay() async throws {
        guard !UIAccessibility.isReduceMotionEnabled else { return }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let controller = UIViewController()
        window.rootViewController = controller
        window.isHidden = false
        defer { window.isHidden = true }
        let stack = UIView(frame: CGRect(origin: .zero, size: size))
        controller.view.addSubview(stack)

        // Simulate suspending 30 seconds BEFORE run(on:completion:) is called.
        var clockOffset: CFTimeInterval = -30.0
        let effect = FlashpaperCardDissolve(now: { CACurrentMediaTime() + clockOffset })
        let rendererDeadline = ContinuousClock.now + .seconds(10)
        while !effect.hasPreparedRenderer, ContinuousClock.now < rendererDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        try #require(effect.hasPreparedRenderer)

        effect.suspendForBackground()
        #expect(effect.isRenderingSuspended)

        clockOffset = 0
        var completed = false
        effect.run(on: stack) { completed = true }
        #expect(effect.isRenderingSuspended && effect.isDisplayLinkPaused == true)

        effect.resumeFromBackground()
        #expect(!effect.isRenderingSuspended && effect.isDisplayLinkPaused == false)

        // Must complete in ~0.52s, never hanging for the 30s pre-run suspension window.
        let finishDeadline = ContinuousClock.now + .seconds(4)
        while !completed, ContinuousClock.now < finishDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(completed && stack.isHidden && stack.layer.mask == nil)
    }
}
