// FlashMessageTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import Combine
import Messages
import PencilKit
import Synchronization
import Testing
import UIKit
@testable import Flashpaper

@MainActor
@Suite("Flashpaper in Messages", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct FlashMessageTests {
    @Test func embeddedExtension() throws {
        let plugins = try #require(Bundle.main.builtInPlugInsURL)
        let messages = try #require(Bundle(url: plugins.appending(path: "FlashpaperMessages.appex")))
        #expect(messages.bundleIdentifier == "com.joeblau.flashpaper.MessagesExtension")
        for key in ["CFBundleShortVersionString", "CFBundleVersion"] {
            let value = try #require(messages.infoDictionary?[key] as? String)
            #expect(value == Bundle.main.infoDictionary?[key] as? String)
        }
        let entry = try #require(messages.infoDictionary?["NSExtension"] as? [String: String])
        #expect(entry["NSExtensionPointIdentifier"] == "com.apple.message-payload-provider")
        #expect(entry["NSExtensionPrincipalClass"] == "FlashpaperMessages.MessagesViewController")
    }

    // The simulator has no camera, so the photo output never has a ready
    // connection. Starting a capture anyway raises inside AVFoundation.
    @Test func shutterReportsAnUnreadyCameraWithoutCapturing() throws {
        let camera = FlashCamera()
        camera.frame = CGRect(x: 0, y: 0, width: 402, height: 810)
        camera.observePreview(Just(true))
        camera.layoutIfNeeded()
        var errors = [String]()
        var captures = 0
        camera.onError = { errors.append($0) }
        camera.onCapture = { _ in captures += 1 }
        let shutter = try #require(camera.descendant(UIButton.self, label: "Take a photo"))
        #expect(!shutter.isHidden)
        shutter.sendActions(for: .touchDown)
        shutter.sendActions(for: .touchUpInside)
        #expect(errors == ["The camera is temporarily unavailable."])
        #expect(captures == 0)
        // No photo is in flight, so the editor stays usable and a retry reports again.
        #expect(camera.editor.isUserInteractionEnabled)
        shutter.sendActions(for: .touchDown)
        shutter.sendActions(for: .touchUpInside)
        #expect(errors.count == 2)
    }

    @Test func interruptedPreviewRecoversWithoutReopeningMessages() throws {
        let camera = FlashCamera()
        camera.frame = CGRect(x: 0, y: 0, width: 404, height: 330)
        let available = CurrentValueSubject<Bool, Never>(false)
        camera.observePreview(available)
        camera.layoutIfNeeded()
        let shutter = try #require(camera.descendant(UIButton.self, label: "Take a photo"))
        let resize = try #require(camera.descendant(UIButton.self, label: "Expand camera"))
        #expect(shutter.isHidden && resize.isHidden)
        #expect(camera.descendant(UIButton.self, label: "Choose Photo or Video") == nil)
        available.send(true)
        #expect(!shutter.isHidden && shutter.isEnabled)
        #expect(camera.gestureRecognizers?.contains { $0 is UITapGestureRecognizer } == false)
        let drag = try #require(camera.gestureRecognizers?.compactMap { $0 as? UIPanGestureRecognizer }.first)
        #expect(drag.maximumNumberOfTouches == 1)
        #expect(!drag.cancelsTouchesInView && !drag.delaysTouchesEnded)
        let meter = try #require(camera.subviews.compactMap { $0 as? RecordingMeter }.first)
        for height in [330, 820] {
            camera.frame.size.height = CGFloat(height)
            camera.layoutIfNeeded()
            #expect(camera.subviews.compactMap { $0 as? UIButton }.filter { !$0.isHidden } == [shutter, resize])
            #expect(resize.bounds.size == CGSize(width: 48, height: 48))
            #expect(resize.frame.maxX == camera.bounds.maxX - 12)
            #expect(resize.frame.minY == meter.frame.maxY)
            #expect(meter.frame.origin == .zero && meter.frame.width == camera.bounds.width)
            #expect(!meter.isUserInteractionEnabled)
            #expect(shutter.center.x == camera.bounds.midX)
        }
        available.send(false)
        #expect(shutter.isHidden)
        camera.stop()
        available.send(true)
        #expect(shutter.isHidden)
    }

    @Test func cameraModeChangeWaitsForActiveRecording() {
        var transition = RecordingModeTransition()
        let immediate = transition.request(isRecording: false)
        #expect(immediate)
        let firstDeferred = transition.request(isRecording: true)
        #expect(!firstDeferred)
        let secondDeferred = transition.request(isRecording: true)
        #expect(!secondDeferred)
        let resolved = transition.recordingResolved()
        #expect(resolved)
        let duplicate = transition.recordingResolved()
        #expect(!duplicate)
        let cancelledRequest = transition.request(isRecording: true)
        #expect(!cancelledRequest)
        transition.cancel()
        let cancelled = transition.recordingResolved()
        #expect(!cancelled)
    }

    @Test func cameraReadinessRechecksPermissionAndConfigurationChanges() {
        #expect(FlashCamera.shouldReconfigure(authorization: .denied, configured: true))
        #expect(FlashCamera.shouldReconfigure(authorization: .restricted, configured: true))
        #expect(FlashCamera.shouldReconfigure(authorization: .notDetermined, configured: false))
        #expect(FlashCamera.shouldReconfigure(authorization: .authorized, configured: false))
        #expect(!FlashCamera.shouldReconfigure(authorization: .authorized, configured: true))
    }

    @Test func activeCameraReconfiguresWhenPermissionChanges() async throws {
        let camera = FlashCamera()
        camera.frame = CGRect(x: 0, y: 0, width: 404, height: 330)
        var status = AVAuthorizationStatus.denied
        camera.videoAuthorization = { status }
        camera.hasVideoDevice = { true }
        defer { camera.stop() }
        camera.start()
        #expect(camera.isStarted && !camera.configured)
        #expect(flashLabelTexts(in: camera).contains { $0.hasPrefix("Allow Flashpaper to use the camera") })
        #expect(camera.descendant(UIButton.self, label: "Starting Camera…") == nil)
        status = .authorized
        // Messages calls start() again on reactivation without stopping first.
        camera.start()
        #expect(camera.isStarted && camera.configured)
        try await flashEventually { camera.descendant(UIButton.self, label: "Starting Camera…")?.isHidden == false }
        #expect(!flashLabelTexts(in: camera).contains { $0.hasPrefix("Allow Flashpaper to use the camera") })
    }

    @Test func permissionAnswerAppliesAfterMessagesRestartsTheCamera() async throws {
        let camera = FlashCamera()
        camera.frame = CGRect(x: 0, y: 0, width: 404, height: 330)
        var status = AVAuthorizationStatus.notDetermined
        var answer: CheckedContinuation<Bool, Never>?
        camera.videoAuthorization = { status }
        camera.hasVideoDevice = { true }
        camera.requestAccess = { await withCheckedContinuation { answer = $0 } }
        defer { camera.stop() }
        camera.start()
        let enable = try #require(camera.descendant(UIButton.self, label: "Enable Camera"))
        enable.sendActions(for: .touchUpInside)
        try await flashEventually { answer != nil }
        // Messages reactivates the extension while the permission prompt is open.
        camera.start()
        #expect(camera.isStarted && !camera.configured)
        status = .authorized
        answer?.resume(returning: true)
        try await flashEventually { camera.configured }
        #expect(camera.isStarted)
    }

    @Test func flashCameraRecoversAMissingPhotoProcessingCallbackOnce() async throws {
        let camera = FlashCamera()
        var errors: [String] = []
        var captures = 0
        camera.onError = { errors.append($0) }
        camera.onCapture = { _ in captures += 1 }
        camera.photoID = 41
        camera.photoCaptureFinished(41)
        try await flashEventually { !errors.isEmpty }
        #expect(errors == ["Couldn’t take this photo. Try again."])
        #expect(camera.photoID == nil)

        errors.removeAll()
        camera.photoID = 42
        let photo = makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemRed)
        camera.photoProcessed(42, data: try #require(photo.jpegData(compressionQuality: 0.8)))
        camera.photoCaptureFinished(42)
        try await flashEventually { captures == 1 }
        try await Task.sleep(for: .milliseconds(100))
        #expect(errors.isEmpty)
        #expect(captures == 1)
    }

    @Test func sizeControlFollowsMessagesAndNeverInsertsACapture() throws {
        let host = MessageHost()
        let camera = try host.openCamera()
        camera.observePreview(Just(true))
        #expect(host.presentationStyle == .expanded)
        #expect(host.expansions == 1)
        let button = try #require(camera.descendant(UIButton.self, label: "Collapse camera"))
        #expect(button.currentImage != nil)
        button.sendActions(for: .touchUpInside)
        #expect(host.presentationStyle == .compact)
        #expect(button.accessibilityLabel == "Expand camera")
        #expect(button.currentImage != nil)
        host.didBecomeActive(with: host.chat)
        #expect(host.presentationStyle == .compact)
        #expect(host.expansions == 1)
        button.sendActions(for: .touchUpInside)
        #expect(host.presentationStyle == .expanded)
        #expect(button.accessibilityLabel == "Collapse camera")
        #expect(host.chat.drafts.withLock { $0.isEmpty })
    }

    @Test func expandedCameraReopensWithoutResizingOtherPresentations() throws {
        let host = MessageHost()
        host.style = .expanded
        _ = try host.openCamera()
        #expect(host.expansions == 0)
        host.willResignActive(with: host.chat)
        host.didResignActive(with: host.chat)

        host.style = .compact
        _ = try host.openCamera()
        #expect(host.expansions == 1)
        host.willResignActive(with: host.chat)
        host.didResignActive(with: host.chat)

        host.style = .transcript
        _ = try host.openCamera()
        #expect(host.presentationStyle == .transcript)
        #expect(host.expansions == 1)
    }

    @Test func reopeningCanChangeToCompactBeforeAppearance() throws {
        let host = MessageHost()
        host.style = .expanded
        _ = try host.openCamera()
        host.style = .compact
        host.didTransition(to: .compact)
        host.viewDidAppear(false)
        #expect(host.expansions == 1)
        host.requestPresentationStyle(.compact)
        host.viewDidAppear(false)
        #expect(host.presentationStyle == .compact)
    }

    @Test func toolsShareOneDraftAndClearWhenTheConversationChanges() throws {
        let host = MessageHost()
        let camera = try host.openCamera()
        camera.frame = CGRect(x: 0, y: 0, width: 402, height: 810)
        camera.layoutIfNeeded()
        let editor = camera.editor
        let text = try #require(editor.descendant(UIButton.self, label: "Text"))
        text.sendActions(for: .touchUpInside)
        let caption = try #require(editor.descendant(TextOverlayView.self))
        #expect(caption.isEditable && caption.inputView == nil)
        caption.text = "Only here"
        editor.show(.drawing)
        #expect(caption.inputView is DrawingToolsView)
        let canvas = try #require(editor.descendant(PKCanvasView.self))
        #expect(canvas.isDrawingEnabled)
        editor.show(.music)
        #expect(!canvas.isDrawingEnabled)
        let music = try #require(caption.inputView as? FlashMusicPanel)
        music.select("Song · Artist")
        editor.show(.none)
        #expect(!caption.isEditable && caption.inputView == nil)
        #expect(editor.watermark != nil)
        host.requestPresentationStyle(.compact)
        #expect(editor.watermark != nil)
        #expect(text.superview?.isHidden == true)
        #expect(host.chat.drafts.withLock { $0.isEmpty })
        host.chat = TestConversation()
        host.willBecomeActive(with: host.chat)
        #expect(editor.watermark == nil)
        #expect(caption.text.isEmpty && music.selection == nil)
    }

    @Test func conversationIdentityUsesStableParticipants() {
        let local = UUID()
        let first = UUID()
        let second = UUID()
        let forward = TestConversation(local: local, remote: [first, second])
        let reordered = TestConversation(local: local, remote: [second, first])
        #expect(FlashThread(forward) == FlashThread(reordered))
        #expect(FlashThread(forward) != FlashThread(TestConversation(local: UUID(), remote: [second, first])))
        #expect(FlashThread(forward) != FlashThread(TestConversation(local: local, remote: [first])))
    }

    @Test func captionAllowsFourWrappedLinesAndRejectsFifthNewline() throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = FlashCamera()
        window.addSubview(camera)
        defer { window.isHidden = true }
        camera.frame = CGRect(x: 0, y: 0, width: 402, height: 810)
        camera.setExpanded(true)
        camera.observePreview(Just(true))
        camera.layoutIfNeeded()

        let editor = camera.editor
        editor.show(.keyboard)
        camera.layoutIfNeeded()
        let caption = try #require(editor.descendant(TextOverlayView.self))
        caption.text = "Line 1\nLine 2\nLine 3"
        let fourth = editor.textView(caption, shouldChangeTextIn: NSRange(location: (caption.text as NSString).length, length: 0), replacementText: "\n")
        #expect(fourth)
        caption.text = "Line 1\nLine 2\nLine 3\nLine 4"
        let fifth = editor.textView(caption, shouldChangeTextIn: NSRange(location: (caption.text as NSString).length, length: 0), replacementText: "\n")
        #expect(!fifth)
        #expect(caption.contentOffset == .zero)
    }

    @Test func expandedShutterFillsTheInputArea() throws {
        let size = CGSize(width: 402, height: 810)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = FlashCamera()
        window.addSubview(camera)
        defer { window.isHidden = true }
        camera.frame.size = size
        camera.setExpanded(true)
        camera.observePreview(Just(true))
        camera.layoutIfNeeded()
        let card = try #require(camera.descendant(UIButton.self, label: "Take a photo"))
        let preview = try #require(camera.layer.sublayers?.compactMap { $0 as? AVCaptureVideoPreviewLayer }.first)
        let image = camera.editor.frame
        #expect(preview.frame == image)
        #expect(card.frame.minY == image.maxY && card.frame.maxY == size.height)
        #expect(card.frame.height >= CameraEditorBar.panelHeight(in: size, measuredKeyboard: nil))
        for x in [CGFloat(3), card.frame.midX, card.frame.maxX - 3] {
            for y in [card.frame.minY + 3, card.frame.midY, card.frame.maxY - 3] {
                #expect(camera.hitTest(CGPoint(x: x, y: y), with: nil) === card)
            }
        }
        camera.editor.show(.drawing)
        camera.layoutIfNeeded()
        let canvas = try #require(camera.editor.descendant(PKCanvasView.self))
        #expect(card.isHidden && canvas.isDrawingEnabled)
        #expect(canvas.convert(canvas.bounds, to: camera) == image)
        #expect(camera.editor.bar.frame.minY >= image.maxY)
        camera.editor.show(.none)
        camera.layoutIfNeeded()
        #expect(!card.isHidden && camera.editor.frame == image)
        camera.setExpanded(false)
        camera.layoutIfNeeded()
        #expect(card.bounds.size == CGSize(width: 58, height: 58))
        #expect(preview.frame == camera.bounds)
    }

    @Test func songSitsAtOppositeEdgesOfEditedPhotosAndMovies() async throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let camera = FlashCamera()
        window.addSubview(camera)
        defer { window.isHidden = true }
        camera.frame = CGRect(x: 0, y: window.bounds.height - 810, width: 402, height: 810)
        camera.setExpanded(true)
        camera.observePreview(Just(true))
        camera.layoutIfNeeded()
        let editor = camera.editor
        editor.show(.music)
        let caption = try #require(editor.descendant(TextOverlayView.self))
        let music = try #require(caption.inputView as? FlashMusicPanel)
        music.select("Signal Fire · North")
        camera.layoutIfNeeded()
        let label = try #require(editor.subviews.compactMap { $0 as? UILabel }.first)
        #expect(!label.bounds.isEmpty)
        #expect(label.text?.contains("Signal Fire") == true)
        editor.show(.none)
        camera.layoutIfNeeded()
        editor.recording = true
        let preview = try #require(editor.subviews.compactMap { $0 as? UIImageView }.first)
        #expect(preview.image === editor.videoWatermark)
        editor.recording = false
        #expect(preview.image === editor.watermark)
        let source = makeSolidImage(size: CGSize(width: 180, height: 320), color: .black)
        guard case let .photo(photo) = try await FlashMedia.photo(source).applying(editor.watermark) else {
            Issue.record("Missing edited photo")
            return
        }
        let files = try FlashFiles()
        try await writeSyntheticPortraitMovie(to: files.recording, metadata: [])
        guard case let .video(edited) = try await FlashMedia.video(files).applying(editor.videoWatermark) else {
            Issue.record("Missing edited video")
            return
        }
        let generator = AVAssetImageGenerator(asset: AVURLAsset(url: edited.recording))
        generator.appliesPreferredTrackTransform = true
        let frame = try await generator.image(at: .zero).image
        for (isVideo, image) in [(false, try #require(photo.cgImage)), (true, frame)] {
            #expect(image.width == 180 && image.height == 188)
            let context = try #require(CGContext(data: nil, width: image.width, height: image.height, bitsPerComponent: 8,
                                                bytesPerRow: image.width, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0))
            context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
            let pixels = try #require(context.data?.assumingMemoryBound(to: UInt8.self))
            var box = CGRect.null
            for y in 0 ..< image.height {
                for x in 0 ..< image.width where pixels[y * image.width + x] > 170 {
                    box = box.union(CGRect(x: x, y: y, width: 1, height: 1))
                }
            }
            try #require(!box.isNull)
            #expect(abs(box.midX - CGFloat(image.width) / 2) < 3)
            if isVideo { #expect(box.minY > CGFloat(image.height) * 0.8) }
            else { #expect(box.maxY < CGFloat(image.height) * 0.2) }
        }
    }

    @Test func editedMediaKeepsOrientationAndBurnsInOnlyTheOverlay() async throws {
        let size = CGSize(width: 180, height: 320)
        let overlay = makeSolidImage(size: size, color: .red)
        let original = makeSolidImage(size: size, color: .blue)
        guard case let .photo(photo) = try await FlashMedia.photo(original).applying(overlay) else {
            Issue.record("Expected an edited photo")
            return
        }
        #expect(photo.size == size)
        let source = try FlashFiles()
        try await writeSyntheticPortraitMovie(to: source.recording, metadata: [])
        guard case let .video(files) = try await FlashMedia.video(source).applying(overlay) else {
            Issue.record("Expected an edited movie")
            return
        }
        #expect(files.recording != source.recording)
        let generator = AVAssetImageGenerator(asset: AVURLAsset(url: files.recording))
        generator.appliesPreferredTrackTransform = true
        let frame = try await generator.image(at: .zero).image
        for image in [try #require(photo.cgImage), frame] {
            #expect(image.width == 180 && image.height == 320)
            let context = try #require(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                                 space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
            context.draw(image, in: CGRect(x: 0, y: 0, width: 1, height: 1))
            let rgb = try #require(context.data?.assumingMemoryBound(to: UInt8.self))
            #expect(rgb[0] > 200 && rgb[1] < 45 && rgb[2] < 45)
        }
    }

    #if !targetEnvironment(simulator)
    @Test("Messages shows its shutter when the camera starts and resumes",
          .enabled(if: AVCaptureDevice.authorizationStatus(for: .video) == .authorized))
    func cameraPreviewOnDevice() async throws {
        let controller = CameraSessionController()
        let camera = FlashCamera(camera: controller)
        let shutter = try #require(camera.descendant(UIButton.self, label: "Take a photo"))
        func waitForPreview(_ visible: Bool) async throws {
            for _ in 0..<200 where shutter.isHidden == visible {
                try await Task.sleep(for: .milliseconds(25))
            }
            try #require(shutter.isHidden != visible)
            #expect(controller.session.isRunning == visible)
        }

        // Exercise the real capture session without taking a photo or recording.
        camera.start()
        defer { camera.stop() }
        try await waitForPreview(true)
        controller.stopRunning()
        try await waitForPreview(false)
        controller.startRunningIfNeeded()
        try await waitForPreview(true)

        let inputs = controller.session.inputs.compactMap { $0 as? AVCaptureDeviceInput }
        let device = try #require(inputs.first { $0.device.hasMediaType(.video) }?.device)
        let baseline = device.videoZoomFactor
        controller.handleZoomCommand(.verticalDrag(deltaY: -90))
        for _ in 0..<100 where device.videoZoomFactor <= baseline {
            try await Task.sleep(for: .milliseconds(10))
        }
        try #require(device.videoZoomFactor > baseline)
        controller.handleZoomCommand(.verticalDrag(deltaY: 90))
        for _ in 0..<100 where abs(device.videoZoomFactor - baseline) > 0.05 {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(abs(device.videoZoomFactor - baseline) <= 0.05)

        controller.stopRunning()
        try await waitForPreview(false)
        for _ in 0..<160 {
            if camera.descendant(UIButton.self, label: "Try Camera Again") != nil { break }
            try await Task.sleep(for: .milliseconds(25))
        }
        let retry = try #require(camera.descendant(UIButton.self, label: "Try Camera Again"))
        try #require(retry.isEnabled && !retry.isHidden)
        retry.sendActions(for: .touchUpInside)
        try await waitForPreview(true)
    }
    #endif

    @Test func photoGoesStraightToDraftOnce() async throws {
        let host = MessageHost()
        let camera = try host.openCamera()
        let photo = makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemRed)
        camera.onCapture?(.photo(photo))
        camera.onCapture?(.photo(photo))
        try await host.waitForDraft()
        let drafts = host.chat.drafts.withLock { $0 }
        try #require(drafts.count == 1)
        #expect(drafts.first?.hasImage == true)
        #expect(drafts.first?.file == nil)
        #expect(host.expansions == 1)
        #expect(host.view.descendant(FlashViewer.self) == nil)
        #expect(host.view.descendant(UIButton.self, label: "Add to message") == nil)
    }

    @Test func viewerAndCameraPresentationRemainSerialized() async throws {
        let host = MessageHost()
        let camera = try host.openCamera()
        #expect(camera.isStarted)
        let image = makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemBlue)
        let message = FlashMessage.make(.photo(image))
        host.didSelect(message, conversation: host.chat)
        let viewer = try #require(host.view.descendant(FlashViewer.self))
        #expect(!camera.isStarted)
        let expansions = host.expansions
        host.didBecomeActive(with: host.chat)
        #expect(!camera.isStarted)
        #expect(host.view.descendant(FlashViewer.self) === viewer)
        #expect(host.expansions == expansions)
        #expect(camera.editor.watermark == nil)
        host.didSelect(message, conversation: host.chat)
        #expect(host.view.descendant(FlashViewer.self) === viewer)
        #expect(!camera.isStarted)
        // A capture that lands behind the viewer is not inserted.
        camera.onCapture?(.photo(makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemRed)))
        try await Task.sleep(for: .milliseconds(500))
        #expect(host.chat.drafts.withLock { $0.isEmpty })
        #expect(!host.dismissed)
        #expect(host.view.descendant(FlashViewer.self) === viewer)
    }

    @Test func extensionErrorsRequireAVisiblePresentationContext() throws {
        let host = MessageHost()
        let camera = try host.openCamera()
        camera.onError?("Fixture error")
        #expect(host.presentations == 0)
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        camera.onError?("Fixture error")
        #expect(host.presentations == 1)
    }

    @Test func videoDraftKeepsOriginalRecordingUntilDiscarded() async throws {
        let host = MessageHost()
        let camera = try host.openCamera()
        var files: FlashFiles? = try FlashFiles()
        let url = try #require(files?.recording)
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        camera.onCapture?(.video(try #require(files)))
        files = nil
        try await host.waitForDraft()
        let drafts = host.chat.drafts.withLock { $0 }
        try #require(drafts.count == 1)
        let draft = try #require(drafts.first)
        #expect(draft.file == url)
        #expect(!draft.hasImage)
        #expect(host.expansions == 1)
        #expect(FileManager.default.fileExists(atPath: url.path))
        let message = MSMessage()
        message.url = draft.url
        host.didStartSending(message, conversation: host.chat)
        #expect(FileManager.default.fileExists(atPath: url.path))
        host.didCancelSending(message, conversation: host.chat)
        #expect(!FileManager.default.fileExists(atPath: url.path))
    }

    @Test func changingConversationsCancelsPendingInsert() async throws {
        let host = MessageHost()
        let first = host.chat
        let camera = try host.openCamera()
        camera.onCapture?(.photo(makeSolidImage(size: CGSize(width: 240, height: 320), color: .systemRed)))
        host.chat = TestConversation()
        host.willBecomeActive(with: host.chat)
        await Task.yield()
        #expect(first.drafts.withLock { $0.isEmpty })
        #expect(host.chat.drafts.withLock { $0.isEmpty })
    }

    @Test func photoRoundTrip() async throws {
        let original = makeSolidImage(size: CGSize(width: 480, height: 640), color: .systemIndigo)
        let media = try await FlashMedia.photoData(#require(original.jpegData(compressionQuality: 0.9)))
        let id = UUID()
        let message = FlashMessage.make(media, id: id)
        #expect(message.shouldExpire)
        #expect(message.session == nil)
        #expect(FlashMessage.identifier(message) == id)
        #expect(message.url?.absoluteString == "https://flashpaper.joeblau.com/#flash/1/\(id.uuidString)")
        #expect(message.summaryText == "Photo flash")
        let layout = try #require(message.layout as? MSMessageTemplateLayout)
        let image = try #require(layout.image)
        #expect(layout.mediaFileURL == nil)
        #expect(image.size == original.size)
        let reply = FlashViewer(image: image)
        var startedReply = false
        reply.onReply = { startedReply = true }
        let back = try #require(reply.descendant(UIButton.self, label: "Flash back"))
        back.sendActions(for: .touchUpInside)
        #expect(startedReply)
        #expect(FlashMessage.identifier(FlashMessage.make(media)) != id)
    }

    @Test func videoRoundTrip() async throws {
        let files = try FlashFiles()
        try await writeSyntheticPortraitMovie(to: files.recording, metadata: [])
        let message = FlashMessage.make(.video(files))
        #expect(message.shouldExpire && message.summaryText == "Video flash")
        let layout = try #require(message.layout as? MSMessageTemplateLayout)
        #expect(layout.image == nil)
        let url = try #require(layout.mediaFileURL)
        let received = await FlashViewer.video(at: url)
        let panel = try #require(received)
        #expect(panel.descendant(UIButton.self, label: "Play video") != nil)
        #expect(panel.descendant(UIButton.self, label: "Flash back") != nil)
    }

    @Test func rejectsUnexpectedMediaAndDestinations() async throws {
        let message = MSMessage()
        let id = UUID()
        for url in ["https://example.com/#flash/1/\(id)", "file:///private/video.mov",
                    "https://flashpaper.joeblau.com/#flash/1/bad", "http://flashpaper.joeblau.com/#flash/1/\(id)",
                    "https://flashpaper.joeblau.com/?next=1#flash/1/\(id)",
                    "https://flashpaper.joeblau.com/other#flash/1/\(id)",
                    "https://flashpaper.joeblau.com/#flash/1/\(id)/extra",
                    "https://flashpaper.joeblau.com/#flash/2/\(id)",
                    "https://user@flashpaper.joeblau.com/#flash/1/\(id)",
                    "https://flashpaper.joeblau.com:443/#flash/1/\(id)"] {
            message.url = URL(string: url)
            #expect(FlashMessage.identifier(message) == nil)
        }
        let remote = try #require(URL(string: "https://example.com/video.mp4"))
        #expect(await FlashViewer.video(at: remote) == nil)
        await #expect(throws: FlashMedia.Failure.unreadable) { try await FlashMedia.photoData(Data()) }
    }

    @Test func isolatedDraftFiles() throws {
        var draft: FlashFiles? = try FlashFiles()
        let original = try FlashFiles()
        let url = try #require(draft?.recording)
        let other = original.recording
        try Data([1, 2, 3]).write(to: url)
        try Data([4]).write(to: other)
        draft = nil
        #expect(!FileManager.default.fileExists(atPath: url.path))
        #expect(FileManager.default.fileExists(atPath: other.path))
    }

    @Test("Committed video draft survives concurrent reset and controller deallocation, and sweeps after sending (F109)")
    func committedVideoDraftLifecycleAndProtection() async throws {
        let root = FileManager.default.temporaryDirectory
            .appending(path: "FlashDraftRegistryTest-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: root) }
        let registry = FlashDraftRegistry(root: root, sendingGrace: 0.2, staleGrace: 86_400)

        var files: FlashFiles? = try FlashFiles(root: root)
        let directory = try #require(files?.directory)
        let url = try #require(files?.recording)
        try await writeSyntheticPortraitMovie(to: url, metadata: [])

        // Verify directory protection allows background upload across screen lock.
        let attrs = try FileManager.default.attributesOfItem(atPath: directory.path)
        if let protection = attrs[.protectionKey] as? FileProtectionType {
            #expect(protection == .completeUntilFirstUserAuthentication)
        }

        // Suspend conversation.insert while a concurrent conversation switch triggers clearDraft() (mutating requestID).
        let insertStarted = Mutex<CheckedContinuation<Void, Never>?>(nil)
        let releaseInsert = Mutex<CheckedContinuation<Void, Never>?>(nil)
        let conversation = TestConversation()
        conversation.onInsert.withLock {
            $0 = {
                if let started = insertStarted.withLock({ let c = $0; $0 = nil; return c }) {
                    started.resume()
                }
                await withCheckedContinuation { continuation in
                    releaseInsert.withLock { $0 = continuation }
                }
            }
        }

        var draftURL: URL?
        do {
            let host = MessageHost()
            host.draftRegistry = registry
            host.chat = conversation
            let camera = try host.openCamera()

            let waitInsert = Task {
                await withCheckedContinuation { continuation in
                    insertStarted.withLock { $0 = continuation }
                }
            }
            camera.onCapture?(.video(try #require(files)))
            files = nil
            await waitInsert.value

            // Mutate requestID via clearDraft() BEFORE conversation.insert completes.
            host.chat = TestConversation()
            host.willBecomeActive(with: host.chat)

            let resume = try #require(releaseInsert.withLock { let c = $0; $0 = nil; return c })
            resume.resume()
            try await flashEventually { !conversation.drafts.withLock { $0.isEmpty } }
            // Give the Task a turn to finish committing after insert returns.
            try await Task.sleep(for: .milliseconds(50))
            draftURL = conversation.drafts.withLock { $0.first?.url }
        }
        // Even after clearDraft() mutated requestID AND MessageHost deallocated, the committed draft remains on disk.
        #expect(FileManager.default.fileExists(atPath: url.path))
        let message = MSMessage()
        message.url = draftURL
        let id = try #require(FlashMessage.identifier(message))
        #expect(registry.contains(messageID: id))

        // After didStartSending, file stays readable immediately then cleans up once the grace window elapses.
        let sender = MessageHost()
        sender.draftRegistry = registry
        sender.didStartSending(message, conversation: conversation)
        #expect(FileManager.default.fileExists(atPath: url.path))
        registry.sweep(now: Date().addingTimeInterval(1.0))
        #expect(!FileManager.default.fileExists(atPath: url.path))
        #expect(!registry.contains(messageID: id))
    }

    @Test("FlashCamera reconciles microphone capture after Settings grant and prompt-reactivation race (F110)")
    func microphoneAuthorizationTransitionsEnableMicrophone() async throws {
        // Path 1: video authorized, audio initially denied -> Settings grant -> start() reactivation.
        let controller1 = CameraSessionController()
        let camera1 = FlashCamera(camera: controller1)
        camera1.frame = CGRect(x: 0, y: 0, width: 404, height: 330)
        var audioStatus1 = AVAuthorizationStatus.denied
        camera1.videoAuthorization = { .authorized }
        camera1.audioAuthorization = { audioStatus1 }
        camera1.hasVideoDevice = { true }
        defer { camera1.stop() }

        camera1.start()
        #expect(camera1.configured)
        #expect(!controller1.isMicrophoneEnabled)

        audioStatus1 = .authorized
        camera1.start()
        #expect(controller1.isMicrophoneEnabled)

        // Also verify stop() -> start() path reconciles newly granted audio permission.
        let controller2 = CameraSessionController()
        let camera2 = FlashCamera(camera: controller2)
        camera2.frame = CGRect(x: 0, y: 0, width: 404, height: 330)
        var audioStatus2 = AVAuthorizationStatus.denied
        camera2.videoAuthorization = { .authorized }
        camera2.audioAuthorization = { audioStatus2 }
        camera2.hasVideoDevice = { true }
        defer { camera2.stop() }
        camera2.start()
        #expect(camera2.configured && !controller2.isMicrophoneEnabled)
        camera2.stop()
        audioStatus2 = .authorized
        camera2.start()
        #expect(controller2.isMicrophoneEnabled)

        // Path 2: First-run two-prompt race where Messages reactivates extension while audio prompt is open.
        let controller3 = CameraSessionController()
        let camera3 = FlashCamera(camera: controller3)
        camera3.frame = CGRect(x: 0, y: 0, width: 404, height: 330)
        var videoStatus3 = AVAuthorizationStatus.notDetermined
        var audioStatus3 = AVAuthorizationStatus.notDetermined
        var answer: CheckedContinuation<Bool, Never>?
        camera3.videoAuthorization = { videoStatus3 }
        camera3.audioAuthorization = { audioStatus3 }
        camera3.hasVideoDevice = { true }
        camera3.requestAccess = { await withCheckedContinuation { answer = $0 } }
        defer { camera3.stop() }

        camera3.start()
        let enable = try #require(camera3.descendant(UIButton.self, label: "Enable Camera"))
        enable.sendActions(for: .touchUpInside)
        try await flashEventually { answer != nil }

        // User grants video; Messages reactivates camera while audio prompt is still open.
        videoStatus3 = .authorized
        camera3.start()
        #expect(camera3.configured && !controller3.isMicrophoneEnabled)

        // User grants audio and requestAccess resolves -> start() reconciles microphone!
        audioStatus3 = .authorized
        answer?.resume(returning: true)
        try await flashEventually { controller3.isMicrophoneEnabled }
        #expect(controller3.isMicrophoneEnabled)
    }
}

private func flashLabelTexts(in view: UIView) -> [String] {
    ((view as? UILabel)?.text.map { [$0] } ?? []) + view.subviews.flatMap(flashLabelTexts(in:))
}

private func flashEventually(_ condition: () -> Bool) async throws {
    let deadline = ContinuousClock.now + .seconds(5)
    while !condition(), ContinuousClock.now < deadline {
        try await Task.sleep(for: .milliseconds(10))
    }
    try #require(condition())
}

nonisolated private final class TestConversation: MSConversation, @unchecked Sendable {
    private let local: UUID
    private let remote: [UUID]
    struct Draft: Sendable {
        let hasImage: Bool
        let file: URL?
        let url: URL?
    }

    let drafts = Mutex<[Draft]>([])
    let onInsert = Mutex<(@Sendable () async -> Void)?>(nil)

    init(local: UUID = UUID(), remote: [UUID] = [UUID()]) {
        self.local = local
        self.remote = remote
        super.init()
    }

    override var localParticipantIdentifier: UUID { local }
    override var remoteParticipantIdentifiers: [UUID] { remote }

    override func insert(_ message: MSMessage, completionHandler: (@Sendable (Error?) -> Void)?) {
        let layout = message.layout as? MSMessageTemplateLayout
        let draft = Draft(hasImage: layout?.image != nil, file: layout?.mediaFileURL, url: message.url)
        if let hook = onInsert.withLock({ $0 }) {
            Task {
                await hook()
                self.drafts.withLock { $0.append(draft) }
                completionHandler?(nil)
            }
            return
        }
        drafts.withLock { $0.append(draft) }
        completionHandler?(nil)
    }
}

private final class MessageHost: MessagesViewController {
    var chat = TestConversation()
    var dismissed = false
    var expansions = 0
    var presentations = 0
    var style: MSMessagesAppPresentationStyle = .compact

    override var presentationStyle: MSMessagesAppPresentationStyle { style }
    override var activeConversation: MSConversation? { chat }
    override func present(_ viewControllerToPresent: UIViewController, animated flag: Bool, completion: (() -> Void)? = nil) {
        presentations += 1
        completion?()
    }
    override func requestPresentationStyle(_ style: MSMessagesAppPresentationStyle) {
        if style == .expanded { expansions += 1 }
        self.style = style
        didTransition(to: style)
    }
    override func dismiss() { dismissed = true }

    func openCamera() throws -> FlashCamera {
        willBecomeActive(with: chat)
        didBecomeActive(with: chat)
        return try #require(view.descendant(FlashCamera.self))
    }

    func waitForDraft() async throws {
        let deadline = ContinuousClock.now + .seconds(15)
        while !dismissed, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        try #require(dismissed)
    }
}
