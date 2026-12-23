// AVCaptureSession+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CallKit
import os
import Synchronization
import UIKit

// MARK: - Smooth Multi-Lens Zoom Model

/// Pure value-type zoom geometry for any single- or multi-lens camera device.
/// Handles logarithmic 1:1 finger tracking, optical switchovers, and lens presets.
nonisolated struct CameraZoomProfile: Equatable, Sendable {
    static let defaultPointsPerDoubling: CGFloat = 180
    static let defaultMaxDisplayZoom: CGFloat = 15.0
    static let maxAllowedDisplayZoom: CGFloat = 24.0

    /// Minimum raw `videoZoomFactor` (e.g., 1.0 = 0.5x on Ultra Wide virtual devices).
    let minZoomFactor: CGFloat
    /// Maximum usable raw `videoZoomFactor` (covers all physical lenses + clean digital ceiling).
    let maxZoomFactor: CGFloat
    /// Canonical 1x Wide raw `videoZoomFactor` (e.g., 2.0 on DualWide/Triple, 1.0 on single Wide).
    let defaultZoomFactor: CGFloat
    /// Multiplier mapping raw `videoZoomFactor` -> user-facing magnification (e.g., 0.5 on Triple/DualWide).
    let displayMultiplier: CGFloat
    /// Sorted raw zoom factors for native optical stops (e.g., 0.5x, 1x, 2x, 4x/5x).
    let opticalPresetFactors: [CGFloat]
    /// Sorted raw zoom factors where constituent hardware lenses switch over.
    let switchOverFactors: [CGFloat]

    static let identity = CameraZoomProfile(
        minZoomFactor: 1,
        maxZoomFactor: 1,
        defaultZoomFactor: 1,
        displayMultiplier: 1,
        opticalPresetFactors: [1],
        switchOverFactors: []
    )

    var supportsZoom: Bool {
        maxZoomFactor > minZoomFactor + 0.05
    }

    init(minZoomFactor: CGFloat,
         maxZoomFactor: CGFloat,
         defaultZoomFactor: CGFloat,
         displayMultiplier: CGFloat,
         opticalPresetFactors: [CGFloat],
         switchOverFactors: [CGFloat]) {
        let safeMin = max(1.0, minZoomFactor.isFinite ? minZoomFactor : 1.0)
        let safeMax = max(safeMin, maxZoomFactor.isFinite ? maxZoomFactor : safeMin)
        let safeMultiplier = (displayMultiplier.isFinite && displayMultiplier > 0) ? displayMultiplier : 1.0
        self.minZoomFactor = safeMin
        self.maxZoomFactor = safeMax
        self.defaultZoomFactor = min(safeMax, max(safeMin, defaultZoomFactor.isFinite ? defaultZoomFactor : safeMin))
        self.displayMultiplier = safeMultiplier
        self.opticalPresetFactors = opticalPresetFactors
        self.switchOverFactors = switchOverFactors
    }

    /// Builds a profile from raw camera hardware parameters (pure & testable without physical hardware).
    static func make(minAvailableZoomFactor: CGFloat,
                     maxAvailableZoomFactor: CGFloat,
                     formatMaxZoomFactor: CGFloat,
                     displayMultiplier rawMultiplier: CGFloat,
                     switchOverFactors rawSwitchOvers: [CGFloat],
                     hasUltraWideConstituent: Bool) -> CameraZoomProfile {
        let hardwareMin = max(1.0, minAvailableZoomFactor.isFinite ? minAvailableZoomFactor : 1.0)
        let combinedMax = min(
            maxAvailableZoomFactor.isFinite ? maxAvailableZoomFactor : hardwareMin,
            formatMaxZoomFactor.isFinite ? formatMaxZoomFactor : hardwareMin
        )
        let hardwareMax = max(hardwareMin, combinedMax)

        let sortedSwitchOvers = rawSwitchOvers
            .filter { $0.isFinite && $0 > hardwareMin && $0 <= hardwareMax }
            .sorted()

        let displayMultiplier: CGFloat
        if rawMultiplier.isFinite && rawMultiplier > 0 && rawMultiplier != 1.0 {
            displayMultiplier = rawMultiplier
        } else if hasUltraWideConstituent, let wideSwitchOver = sortedSwitchOvers.first, wideSwitchOver > 1.0 {
            displayMultiplier = 1.0 / wideSwitchOver
        } else {
            displayMultiplier = (rawMultiplier.isFinite && rawMultiplier > 0) ? rawMultiplier : 1.0
        }

        let wideDefaultRaw: CGFloat
        if displayMultiplier < 0.99 {
            wideDefaultRaw = 1.0 / displayMultiplier
        } else {
            wideDefaultRaw = hardwareMin
        }
        let defaultZoom = min(hardwareMax, max(hardwareMin, wideDefaultRaw))

        // Ensure all physical telephoto lenses + 3x digital headroom remain reachable without 180x pixel mush.
        let highestOpticalDisplay = (sortedSwitchOvers.last ?? defaultZoom) * displayMultiplier
        let targetMaxDisplay = min(
            maxAllowedDisplayZoom,
            max(defaultMaxDisplayZoom, highestOpticalDisplay * 3.0)
        )
        let usableMaxRaw = targetMaxDisplay / displayMultiplier
        let maxZoom = min(hardwareMax, max(defaultZoom, usableMaxRaw))

        // Build clean optical preset stops: min (0.5x on Ultra Wide), 1x, 2x optical crop, and each telephoto switchover.
        var candidates: [CGFloat] = [hardwareMin, defaultZoom]
        let twoXRaw = 2.0 / displayMultiplier
        if twoXRaw <= maxZoom {
            candidates.append(twoXRaw)
        }
        for factor in sortedSwitchOvers where factor <= maxZoom {
            candidates.append(factor)
        }

        var presets: [CGFloat] = []
        for candidate in candidates.sorted() {
            let clamped = min(maxZoom, max(hardwareMin, candidate))
            let candidateDisplay = clamped * displayMultiplier
            if let last = presets.last, abs((last * displayMultiplier) - candidateDisplay) < 0.12 {
                continue
            }
            presets.append(clamped)
        }
        if presets.isEmpty {
            presets = [defaultZoom]
        }

        return CameraZoomProfile(
            minZoomFactor: hardwareMin,
            maxZoomFactor: maxZoom,
            defaultZoomFactor: defaultZoom,
            displayMultiplier: displayMultiplier,
            opticalPresetFactors: presets,
            switchOverFactors: sortedSwitchOvers.filter { $0 <= maxZoom }
        )
    }

    static func from(device: AVCaptureDevice) -> CameraZoomProfile {
        let hasUltraWide = device.constituentDevices.contains {
            $0.deviceType == .builtInUltraWideCamera
        }
        let switchOvers = device.virtualDeviceSwitchOverVideoZoomFactors.map { CGFloat($0.doubleValue) }
        return make(
            minAvailableZoomFactor: device.minAvailableVideoZoomFactor,
            maxAvailableZoomFactor: device.maxAvailableVideoZoomFactor,
            formatMaxZoomFactor: device.activeFormat.videoMaxZoomFactor,
            displayMultiplier: device.displayVideoZoomFactorMultiplier,
            switchOverFactors: switchOvers,
            hasUltraWideConstituent: hasUltraWide
        )
    }

    func clamp(_ rawFactor: CGFloat) -> CGFloat {
        guard rawFactor.isFinite else { return defaultZoomFactor }
        return min(maxZoomFactor, max(minZoomFactor, rawFactor))
    }

    /// Maps an incremental vertical finger drag (`deltaY < 0` zooms IN, `deltaY > 0` zooms OUT)
    /// to a perceptually constant-speed logarithmic zoom factor with zero switchover jumps.
    func zoomFactor(from currentZoom: CGFloat,
                    verticalDelta: CGFloat,
                    pointsPerDoubling: CGFloat = defaultPointsPerDoubling) -> CGFloat {
        guard pointsPerDoubling > 0, verticalDelta.isFinite else { return clamp(currentZoom) }
        let base = clamp(currentZoom)
        let exponent = -verticalDelta / pointsPerDoubling
        return clamp(base * pow(2.0, exponent))
    }

    /// Maps an incremental pinch scale delta (`> 1` zooms IN) to a clamped zoom factor.
    func zoomFactor(from currentZoom: CGFloat, pinchScaleDelta: CGFloat) -> CGFloat {
        guard pinchScaleDelta > 0, pinchScaleDelta.isFinite else { return clamp(currentZoom) }
        return clamp(clamp(currentZoom) * pinchScaleDelta)
    }

    func displayZoom(for rawFactor: CGFloat) -> CGFloat {
        clamp(rawFactor) * displayMultiplier
    }

    /// Returns the next optical preset stop after `currentZoom`, wrapping cleanly to the widest lens.
    func nextOpticalPreset(after currentZoom: CGFloat) -> CGFloat {
        guard opticalPresetFactors.count > 1 else { return defaultZoomFactor }
        let currentDisplay = displayZoom(for: currentZoom)
        if let next = opticalPresetFactors.first(where: { displayZoom(for: $0) > currentDisplay + 0.12 }) {
            return next
        }
        return opticalPresetFactors.first ?? defaultZoomFactor
    }

    /// Returns true when moving from `previous` to `next` crosses a constituent lens switchover threshold.
    func didCrossSwitchOver(from previous: CGFloat, to next: CGFloat) -> Bool {
        guard previous != next else { return false }
        let low = min(previous, next)
        let high = max(previous, next)
        return switchOverFactors.contains { threshold in
            low < threshold && high >= threshold
        }
    }
}

nonisolated enum CameraZoomCommand: Equatable, Sendable {
    case verticalDrag(deltaY: CGFloat)
    case pinch(scaleDelta: CGFloat)
    case cyclePreset
    case rampTo(rawFactor: CGFloat)
    case reset(animated: Bool)
}

// MARK: - Rotation Coordinator Bridge

/// Preview observation belongs to the connected camera only. Capture uses a fixed
/// portrait angle for each input and never follows gravity changes mid-clip.
@MainActor
private final class CameraRotationBridge {
    weak var previewLayer: AVCaptureVideoPreviewLayer?
    private var coordinator: AVCaptureDevice.RotationCoordinator?
    private var previewObservation: NSKeyValueObservation?

    private var previewInput: AVCaptureDeviceInput? {
        previewLayer?.connection?.inputPorts.first?.input as? AVCaptureDeviceInput
    }

    /// Measuring the next sensor must not mutate the still-visible preview.
    func portraitAngle(for device: AVCaptureDevice) -> CGFloat {
        let raw: CGFloat
        if #available(iOS 27.0, *) {
            let rotation = AVCaptureDevice.RotationCoordinator(device: device, previewLayer: previewLayer)
            raw = rotation.videoRotationAngleRelative(toDeviceOrientation: .portrait)
        } else if let previewLayer {
            let rotation = AVCaptureDevice.RotationCoordinator(device: device, previewLayer: previewLayer)
            let orientation = Self.interfaceOrientation(for: previewLayer)
            raw = CameraOrientationPolicy.portraitAngle(
                fromPreviewAngle: rotation.videoRotationAngleForHorizonLevelPreview,
                interfaceOrientation: orientation,
                position: device.position
            )
        } else {
            raw = 90
        }
        let dimensions = CMVideoFormatDescriptionGetDimensions(device.activeFormat.formatDescription)
        return CameraOrientationPolicy.resolvedPortraitAngle(
            candidateAngle: raw,
            sensorWidth: Int(dimensions.width),
            sensorHeight: Int(dimensions.height)
        )
    }

    private static func interfaceOrientation(for previewLayer: AVCaptureVideoPreviewLayer) -> UIInterfaceOrientation {
        var cursor: CALayer? = previewLayer
        while let layer = cursor {
            if let view = layer.delegate as? UIView, let scene = view.window?.windowScene {
                return scene.effectiveGeometry.interfaceOrientation
            }
            cursor = layer.superlayer
        }
        return .portrait
    }

    /// Bind after commit, including when a rejected switch restored the original input.
    func refresh() {
        previewObservation?.invalidate()
        coordinator = nil
        guard let device = previewInput?.device, let previewLayer else { return }
        let rotation = AVCaptureDevice.RotationCoordinator(device: device, previewLayer: previewLayer)
        coordinator = rotation
        applyPreviewRotation()
        previewObservation = rotation.observe(\.videoRotationAngleForHorizonLevelPreview, options: [.new]) { [weak self] _, _ in
            Task { @MainActor [weak self] in self?.applyPreviewRotation() }
        }
    }

    private func applyPreviewRotation() {
        guard let coordinator, let device = coordinator.device, previewInput?.device === device,
              let connection = previewLayer?.connection else { return }
        let raw: CGFloat
        if #available(iOS 27.0, *), UIDevice.current.userInterfaceIdiom == .phone {
            raw = coordinator.videoRotationAngleRelative(toDeviceOrientation: .portrait)
        } else {
            raw = coordinator.videoRotationAngleForHorizonLevelPreview
        }
        let angle = CameraOrientationPolicy.normalizedAngle(raw)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        if connection.isVideoRotationAngleSupported(angle), connection.videoRotationAngle != angle {
            connection.videoRotationAngle = angle
        }
        if connection.isVideoMirroringSupported {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.isVideoMirrored = device.position == .front
        }
    }
}

// MARK: - Zoomable Device

/// The zoom path reads limits from the device's current lens and format on every
/// change, and drives the zoom factor only through this surface.
nonisolated protocol ZoomableCaptureDevice: AnyObject {
    var videoZoomFactor: CGFloat { get }
    var zoomProfile: CameraZoomProfile { get }
    func setZoomFactor(_ factor: CGFloat, animated: Bool) throws
}

nonisolated extension AVCaptureDevice: ZoomableCaptureDevice {
    var zoomProfile: CameraZoomProfile { CameraZoomProfile.from(device: self) }

    func setZoomFactor(_ factor: CGFloat, animated: Bool) throws {
        try lockForConfiguration()
        defer { unlockForConfiguration() }
        if animated {
            // Exponential hardware ramp gives buttery, jump-free optical lens transitions.
            ramp(toVideoZoomFactor: factor, withRate: 8.0)
        } else {
            if isRampingVideoZoom {
                cancelVideoZoomRamp()
            }
            videoZoomFactor = factor
        }
    }
}

// MARK: - Camera Session Controller

/// Session configuration, lens switching, orientation syncing, and smooth zoom are coordinated safely
/// across the serial capture queue and the `@MainActor` rotation bridge.
nonisolated final class CameraSessionController: NSObject, CXCallObserverDelegate, @unchecked Sendable {
    struct PhotoCaptureOptions: Sendable {
        let preferHEVC: Bool
        let prioritizeSpeed: Bool
        let includePreviewFormat: Bool
        let applyMaxDimensions: Bool

        static let camera = Self(preferHEVC: true, prioritizeSpeed: true, includePreviewFormat: true, applyMaxDimensions: true)
        static let messages = Self(preferHEVC: false, prioritizeSpeed: false, includePreviewFormat: false, applyMaxDimensions: true)
    }

    let session = AVCaptureSession()
    // Rebuilding video connections must never suspend or renegotiate the microphone.
    let microphoneSession = AVCaptureSession()
    private let photoOutput = AVCapturePhotoOutput()
    private let recorder = CameraMovieRecorder()
    private let photoConnectionReady = Mutex<Bool>(false)
    private let photoVideoConnectionPresent = Mutex<Bool>(false)
    private let microphoneDesired = Mutex<Bool>(false)

    var hasPhotoVideoConnection: Bool {
        photoVideoConnectionPresent.withLock { $0 }
    }

    var hasActivePhotoConnection: Bool {
        !session.isInterrupted && photoConnectionReady.withLock { $0 }
    }

    var isMicrophoneEnabled: Bool {
        microphoneDesired.withLock { $0 }
    }

    /// `capturePhoto(with:delegate:)` raises unless the video connection exists,
    /// is enabled and is active, and an interrupted session never delivers a photo.
    static func isPhotoConnectionReady(interrupted: Bool, enabled: Bool?, active: Bool?) -> Bool {
        !interrupted && enabled == true && active == true
    }

    /// Clamps requested photo dimensions to both `photoOutput.maxPhotoDimensions` and the
    /// active format's supported dimensions so lens switches never trigger `NSInvalidArgumentException` (F104).
    static func clampedPhotoDimensions(
        outputMax: CMVideoDimensions,
        formatSupported: [CMVideoDimensions]
    ) -> CMVideoDimensions {
        let validSupported = formatSupported.filter { $0.width > 0 && $0.height > 0 }
        guard !validSupported.isEmpty else { return outputMax }
        if outputMax.width > 0, outputMax.height > 0 {
            let fitting = validSupported.filter {
                $0.width <= outputMax.width && $0.height <= outputMax.height
            }
            if let best = fitting.max(by: { Int($0.width) * Int($0.height) < Int($1.width) * Int($1.height) }) {
                return best
            }
        }
        return validSupported.min(by: { Int($0.width) * Int($0.height) < Int($1.width) * Int($1.height) }) ?? outputMax
    }

    private let queue = DispatchQueue(label: "app.flashpaper.camera.session", qos: .userInitiated)
    private let requestedPosition = Mutex<AVCaptureDevice.Position>(.back)
    private let rotationBridge: CameraRotationBridge
    private let calls = CXCallObserver()
    private let hasActiveCall: @Sendable (CXCallObserver) -> Bool
    private var wantsRunning = false
    private var wantsMicrophone = false
    private var silentRecording: URL?
    private let videoOnly = Mutex(false)
    var isVideoOnly: Bool { videoOnly.withLock { $0 } }
    @MainActor var onVideoOnlyChange: ((Bool) -> Void)?

    private struct PendingZoomDelta {
        var verticalDelta: CGFloat = 0
        var pinchScale: CGFloat = 1
        var isScheduled: Bool = false
    }

    private let pendingZoom = Mutex<PendingZoomDelta>(PendingZoomDelta())
    private var inputs: [AVCaptureDevice.Position: AVCaptureDeviceInput] = [:]
    private var current: AVCaptureDeviceInput?
    private var activePortraitAngle: CGFloat = 90
    private var activeZoomProfile: CameraZoomProfile = .identity
    /// Test seam: drives zoom on this device instead of the active input's.
    var zoomDeviceOverride: (any ZoomableCaptureDevice)?
    private var zoomDevice: (any ZoomableCaptureDevice)? { zoomDeviceOverride ?? current?.device }

    @MainActor
    init(hasActiveCall: @escaping @Sendable (CXCallObserver) -> Bool = { $0.calls.contains { !$0.hasEnded } }) {
        self.hasActiveCall = hasActiveCall
        rotationBridge = CameraRotationBridge()
        super.init()
        calls.setDelegate(self, queue: queue)
        NotificationCenter.default.addObserver(self, selector: #selector(captureInterrupted),
                                               name: AVCaptureSession.wasInterruptedNotification, object: microphoneSession)
        NotificationCenter.default.addObserver(self, selector: #selector(audioInterrupted),
                                               name: AVAudioSession.interruptionNotification, object: AVAudioSession.sharedInstance())
    }

    func suspend() { queue.suspend() }
    func resume() { queue.resume() }

    @MainActor
    func attachPreviewLayer(_ previewLayer: AVCaptureVideoPreviewLayer?) {
        rotationBridge.previewLayer = previewLayer
    }

    @MainActor
    func refreshOrientation() {
        rotationBridge.refresh()
        if #available(iOS 27.0, *) { return }
        queue.async { [weak self] in
            guard let self, let current = self.current else { return }
            self.reconcilePortraitAngle(for: current)
        }
    }

    func bootstrap(includeMicrophone: Bool = true) {
        microphoneDesired.withLock { $0 = includeMicrophone }
        #if targetEnvironment(simulator)
        queue.async { [self] in wantsMicrophone = includeMicrophone }
        return
        #else
        queue.async { [self] in
            wantsMicrophone = includeMicrophone
            photoConnectionReady.withLock { $0 = false }
            for capture in [session, microphoneSession] {
                capture.automaticallyConfiguresApplicationAudioSession = false
                capture.configuresApplicationAudioSessionToMixWithOthers = true
            }
            microphoneSession.beginConfiguration()
            session.beginConfiguration()
            if session.canSetSessionPreset(.hd1920x1080) {
                session.sessionPreset = .hd1920x1080
            }
            installVideoInput(preferred: .back)
            configureAudio()
            if session.canAddOutput(photoOutput) { session.addOutput(photoOutput) }
            recorder.attach(to: session, microphone: microphoneSession)
            microphoneSession.commitConfiguration()
            configureConnections(for: current?.device, captureAngle: activePortraitAngle)
            session.commitConfiguration()
            if isVideoOnly { CameraAudio.activatePlayback() }

            if let current {
                configureActiveInput(current)
                refreshZoomProfile(for: current.device)
                reconcilePortraitAngle(for: current)
                Task { @MainActor [weak self] in self?.refreshOrientation() }
            }
            updatePhotoConnectionState()
        }
        #endif
    }

    func stopRunning() {
        photoConnectionReady.withLock { $0 = false }
        // An interrupted start can resume automatically even while isRunning is false.
        queue.async { [self] in
            wantsRunning = false
            photoConnectionReady.withLock { $0 = false }
            microphoneSession.stopRunning()
            session.stopRunning()
            updatePhotoConnectionState()
        }
    }

    func startRunningIfNeeded(repairPreview: Bool = false) {
        #if targetEnvironment(simulator)
        return
        #else
        queue.async { [self] in
            wantsRunning = true
            if hasCall != isVideoOnly { refreshAudio() }
            if repairPreview {
                guard !session.isInterrupted else { return }
                // A running session can still have a stale camera connection after
                // switching apps. Reconnect only video, preserving the mic and outputs.
                let position = current?.device.position ?? requestedPosition.withLock { $0 }
                photoConnectionReady.withLock { $0 = false }
                if session.isRunning { session.stopRunning() }
                recorder.suspendVideo()
                session.beginConfiguration()
                if let current, session.inputs.contains(current) { session.removeInput(current) }
                current = nil
                inputs.removeAll()
                installVideoInput(preferred: position)
                configureConnections(for: current?.device, captureAngle: activePortraitAngle)
                session.commitConfiguration()
                if let current {
                    configureActiveInput(current)
                    refreshZoomProfile(for: current.device)
                    reconcilePortraitAngle(for: current)
                }
            }
            if session.isRunning {
                updateMicrophoneCapture()
                updatePhotoConnectionState()
                return
            }
            session.startRunning()
            updateMicrophoneCapture()
            updatePhotoConnectionState()
            resetZoom(animated: false)
            Task { @MainActor [weak self] in self?.refreshOrientation() }
            // Pre-warm the opposite lens off the critical startup path.
            let other: AVCaptureDevice.Position = (current?.device.position == .front) ? .back : .front
            _ = prepareInput(other)
        }
        #endif
    }

    /// Serializes photo connection readiness checks, `AVCapturePhotoSettings` construction,
    /// capture ID registration, and `capturePhoto(with:delegate:)` on `queue` (F104).
    @discardableResult
    func capturePhoto(
        options: PhotoCaptureOptions = .camera,
        delegate: any AVCapturePhotoCaptureDelegate,
        onAccepted: @escaping @Sendable (Int64) -> Void,
        onUnavailable: @escaping @MainActor @Sendable () -> Void
    ) -> Bool {
        guard hasActivePhotoConnection else { return false }
        nonisolated(unsafe) let captureDelegate = delegate
        queue.async { [self] in
            recorder.discardPreroll()
            configurePhotoDimensions()
            updatePhotoConnectionState()
            guard current != nil, hasActivePhotoConnection else {
                Task { @MainActor in onUnavailable() }
                return
            }
            let settings = makePhotoSettingsOnQueue(options: options)
            onAccepted(settings.uniqueID)
            photoOutput.capturePhoto(with: settings, delegate: captureDelegate)
        }
        return true
    }

    private func makePhotoSettingsOnQueue(options: PhotoCaptureOptions) -> AVCapturePhotoSettings {
        let settings: AVCapturePhotoSettings
        if options.preferHEVC, photoOutput.availablePhotoCodecTypes.contains(.hevc) {
            settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.hevc])
        } else {
            settings = AVCapturePhotoSettings()
        }
        if options.applyMaxDimensions {
            let formatSupported = current?.device.activeFormat.supportedMaxPhotoDimensions ?? []
            let clamped = Self.clampedPhotoDimensions(
                outputMax: photoOutput.maxPhotoDimensions,
                formatSupported: formatSupported
            )
            if clamped.width > 0, clamped.height > 0 {
                let outputMax = photoOutput.maxPhotoDimensions
                if clamped.width > outputMax.width || clamped.height > outputMax.height {
                    photoOutput.maxPhotoDimensions = clamped
                }
                settings.maxPhotoDimensions = clamped
            }
        }
        if options.prioritizeSpeed {
            settings.photoQualityPrioritization = .speed
        }
        if options.includePreviewFormat,
           let firstPreviewPixelFormat = settings.availablePreviewPhotoPixelFormatTypes.first {
            settings.previewPhotoFormat = [
                kCVPixelBufferPixelFormatTypeKey as String: firstPreviewPixelFormat,
            ]
        }
        return settings
    }

    private func updatePhotoConnectionState() {
        let connection = photoOutput.connection(with: .video)
        photoVideoConnectionPresent.withLock { $0 = connection != nil }
        let ready = current != nil && Self.isPhotoConnectionReady(
            interrupted: session.isInterrupted,
            enabled: connection?.isEnabled,
            active: connection?.isActive
        )
        photoConnectionReady.withLock { $0 = ready }
    }

    // The movie, touch boundaries and microphone samples all use the video clock.
    private func updateMicrophoneCapture() {
        let shouldRun = wantsRunning && wantsMicrophone && !isVideoOnly && microphoneSession.currentAudioInputDevice != nil
        if shouldRun && !microphoneSession.isRunning { microphoneSession.startRunning() }
        if !shouldRun && microphoneSession.isRunning { microphoneSession.stopRunning() }
        recorder.synchronizeAudio(from: microphoneSession.synchronizationClock, to: session.synchronizationClock)
    }

    private func sampleTime(for hostTime: CMTime) -> CMTime {
        guard let clock = session.synchronizationClock else { return hostTime }
        return CMSyncConvertTime(hostTime, from: CMClock.hostTimeClock, to: clock)
    }

    func primeRecording(at hostTime: CMTime) {
        queue.async { [self] in recorder.prime(at: sampleTime(for: hostTime)) }
    }

    func discardPrimedRecording() {
        queue.async { [self] in recorder.discardPreroll() }
    }

    /// Serialize startup with lens changes before reading the output settings.
    func startRecording(url: URL,
                        metadata: @escaping @Sendable () -> [AVMetadataItem] = { [] },
                        startAtHostTime: CMTime? = nil,
                        watermark: CGImage? = nil,
                        onLastFrame: MovieRecording.LastFrameHandler? = nil,
                        completion: @escaping @MainActor @Sendable (Result<RecordedMovie, Error>) -> Void) {
        queue.async { [self] in
            // A new call takes precedence. If the camera already says "Mic off",
            // wait until the movie finishes before trying to reclaim the microphone.
            if !isVideoOnly { prepareMicrophoneForRecording() }
            if wantsRunning, !session.isRunning, !session.isInterrupted { session.startRunning() }
            guard !session.isInterrupted else {
                recorder.discardPreroll()
                Task { @MainActor in completion(.failure(RecordingError.unavailable)) }
                return
            }
            // A microphone that still can't start costs the sound, never the video. The caller reports it.
            let silent = isVideoOnly || !microphoneReady
            if silent && !isVideoOnly {
                AppLogger.avFoundation.error("Microphone unavailable, recording without sound: authorization \(AVCaptureDevice.authorizationStatus(for: .audio).rawValue, privacy: .public), input \(self.microphoneSession.currentAudioInputDevice != nil, privacy: .public), running \(self.microphoneSession.isRunning, privacy: .public), interrupted \(self.microphoneSession.isInterrupted, privacy: .public)")
            }
            let audioSettings = silent ? nil : recorder.recommendedAudioSettings()
            if silent { silentRecording = url }
            var videoSettings = recorder.recommendedVideoSettings()
            if session.sessionPreset == .hd1920x1080 {
                videoSettings?[AVVideoWidthKey] = 1080
                videoSettings?[AVVideoHeightKey] = 1920
            }
            let overrideStart = startAtHostTime.map { sampleTime(for: $0) }
            recorder.start(
                url: url,
                videoSettings: videoSettings,
                audioSettings: audioSettings,
                startAt: overrideStart,
                metadata: metadata(),
                watermark: watermark,
                onLastFrame: onLastFrame
            ) { [weak self] result in
                if silent { self?.finishedSilentRecording(url) }
                completion(result)
            }
        }
    }

    private var microphoneReady: Bool {
        recorder.recommendedAudioSettings() != nil && microphoneSession.isRunning && !microphoneSession.isInterrupted
    }

    /// The microphone is off during the launch sound and playback, and stops after an interruption.
    /// A press can arrive before it is restored, so reclaim it here. The preroll keeps the opening frames.
    private func prepareMicrophoneForRecording() {
        guard hasCall || !microphoneReady else { return }
        if AVCaptureDevice.authorizationStatus(for: .audio) == .authorized {
            microphoneDesired.withLock { $0 = true }
            wantsMicrophone = true
        }
        refreshAudio()
        guard wantsMicrophone, !isVideoOnly, !microphoneReady else { return }
        // An interrupted session can still say that it is running. Restart it.
        microphoneSession.stopRunning()
        updateMicrophoneCapture()
    }

    private func finishedSilentRecording(_ url: URL) {
        queue.async { [self] in
            guard silentRecording == url else { return }
            silentRecording = nil
            if wantsRunning && !hasCall { refreshAudio() }
        }
    }

    func stopRecording(at hostTime: CMTime) {
        // A release during a pending start/flip must be ordered after the start.
        queue.async { [self] in recorder.stop(at: sampleTime(for: hostTime)) }
    }

    func setCamera(to position: AVCaptureDevice.Position) async -> AVCaptureDevice.Position {
        requestedPosition.withLock { $0 = position }
        let targetInput: AVCaptureDeviceInput? = await withCheckedContinuation { continuation in
            queue.async { [self] in
                guard requestedPosition.withLock({ $0 }) == position,
                      current?.device.position != position else {
                    continuation.resume(returning: nil)
                    return
                }
                nonisolated(unsafe) let prepared = prepareInput(position)
                continuation.resume(returning: prepared)
            }
        }
        guard let nextInput = targetInput else { return await currentPosition() }

        nonisolated(unsafe) let nextDevice = nextInput.device
        let angle = await rotationBridge.portraitAngle(for: nextDevice)
        let (frames, ready) = AsyncStream<Void>.makeStream()
        nonisolated(unsafe) let commitInput = nextInput
        let actual: AVCaptureDevice.Position = await withCheckedContinuation { continuation in
            queue.async { [self] in
                guard requestedPosition.withLock({ $0 }) == position,
                      current?.device.position != position else {
                    ready.finish()
                    continuation.resume(returning: current?.device.position ?? .unspecified)
                    return
                }

                photoConnectionReady.withLock { $0 = false }
                recorder.suspendVideo()
                session.beginConfiguration()
                let previous = current
                if let previous { session.removeInput(previous) }
                if session.canAddInput(commitInput) {
                    session.addInput(commitInput)
                    current = commitInput
                    activePortraitAngle = angle
                } else if let previous, session.canAddInput(previous) {
                    session.addInput(previous)
                    current = previous
                } else {
                    current = nil
                }
                configureConnections(for: current?.device, captureAngle: activePortraitAngle)
                session.commitConfiguration()

                // The session preset can select a new active format at commit.
                if let current {
                    configureActiveInput(current, firstFrame: ready)
                    resetZoom(animated: false)
                } else {
                    ready.finish()
                }
                updatePhotoConnectionState()
                continuation.resume(returning: current?.device.position ?? .unspecified)
            }
        }

        await rotationBridge.refresh()
        // Reveal the live preview on the first valid buffer. Bound the wait if
        // capture is interrupted or the app goes into the background.
        queue.asyncAfter(deadline: .now() + .milliseconds(300)) { ready.finish() }
        for await _ in frames {}
        return actual
    }

    private func currentPosition() async -> AVCaptureDevice.Position {
        await withCheckedContinuation { continuation in
            queue.async { [self] in
                continuation.resume(returning: current?.device.position ?? .unspecified)
            }
        }
    }

    // MARK: - Device & Connection Configuration

    private func installVideoInput(preferred: AVCaptureDevice.Position) {
        let alternative: AVCaptureDevice.Position = preferred == .front ? .back : .front
        for position in [preferred, alternative] {
            guard let input = prepareInput(position), session.canAddInput(input) else { continue }
            session.addInput(input)
            current = input
            let dimensions = CMVideoFormatDescriptionGetDimensions(input.device.activeFormat.formatDescription)
            if #available(iOS 27.0, *) {
                let rotation = AVCaptureDevice.RotationCoordinator(device: input.device, previewLayer: nil)
                let candidate = rotation.videoRotationAngleRelative(toDeviceOrientation: .portrait)
                activePortraitAngle = CameraOrientationPolicy.resolvedPortraitAngle(
                    candidateAngle: candidate,
                    sensorWidth: Int(dimensions.width),
                    sensorHeight: Int(dimensions.height)
                )
            } else {
                // Immediately guarantee a portrait-producing angle for the installed sensor on iOS 26;
                // `reconcilePortraitAngle(for:)` refines exact upright orientation via the preview scene.
                activePortraitAngle = CameraOrientationPolicy.resolvedPortraitAngle(
                    candidateAngle: activePortraitAngle,
                    sensorWidth: Int(dimensions.width),
                    sensorHeight: Int(dimensions.height)
                )
            }
            return
        }
    }

    private func reconcilePortraitAngle(for input: AVCaptureDeviceInput) {
        if #available(iOS 27.0, *) { return }
        nonisolated(unsafe) let targetInput = input
        nonisolated(unsafe) let targetDevice = input.device
        Task { @MainActor [weak self] in
            guard let self else { return }
            let measured = self.rotationBridge.portraitAngle(for: targetDevice)
            self.queue.async { [weak self] in
                guard let self, self.current === targetInput else { return }
                let dimensions = CMVideoFormatDescriptionGetDimensions(targetDevice.activeFormat.formatDescription)
                let validated = CameraOrientationPolicy.resolvedPortraitAngle(
                    candidateAngle: measured,
                    sensorWidth: Int(dimensions.width),
                    sensorHeight: Int(dimensions.height)
                )
                guard validated != self.activePortraitAngle else { return }
                self.activePortraitAngle = validated
                self.configureActiveInput(targetInput)
            }
        }
    }

    private func prepareInput(_ position: AVCaptureDevice.Position) -> AVCaptureDeviceInput? {
        if let cached = inputs[position] { return cached }
        // Prefer standard wide/Center Stage sensor on front (avoids TrueDepth depth-delivery format limits).
        let types: [AVCaptureDevice.DeviceType] = position == .front
            ? [.builtInWideAngleCamera, .builtInUltraWideCamera, .builtInTrueDepthCamera]
            : [.builtInTripleCamera, .builtInDualWideCamera, .builtInDualCamera, .builtInWideAngleCamera]

        for type in types {
            guard let device = AVCaptureDevice.default(type, for: .video, position: position) else { continue }
            do {
                let input = try AVCaptureDeviceInput(device: device)
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }

                if device.isFocusModeSupported(.continuousAutoFocus) {
                    device.focusMode = .continuousAutoFocus
                }
                if device.isExposureModeSupported(.continuousAutoExposure) {
                    device.exposureMode = .continuousAutoExposure
                }
                if device.isGeometricDistortionCorrectionSupported {
                    device.isGeometricDistortionCorrectionEnabled = true
                }
                if device.isLowLightBoostSupported {
                    device.automaticallyEnablesLowLightBoostWhenAvailable = true
                }
                if device.isVirtualDevice, device.activePrimaryConstituentDeviceSwitchingBehavior != .unsupported {
                    device.setPrimaryConstituentDeviceSwitchingBehavior(.auto, restrictedSwitchingBehaviorConditions: [])
                }

                inputs[position] = input
                return input
            } catch {
                AppLogger.avFoundation.error("Failed preparing camera: \(error.localizedDescription, privacy: .public)")
            }
        }
        return nil
    }

    private func configureDynamicAspectRatio(for device: AVCaptureDevice, portraitAngle: CGFloat) {
        let supported = device.activeFormat.supportedDynamicAspectRatios
        guard let desired = CameraOrientationPolicy.preferredDynamicAspectRatio(
            supported: supported,
            portraitRotationAngle: portraitAngle
        ), device.dynamicAspectRatio != desired else { return }

        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }
            device.setDynamicAspectRatio(desired, completionHandler: nil)
        } catch {
            AppLogger.avFoundation.error("Failed setting dynamic aspect ratio: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func configureConnections(for device: AVCaptureDevice?, captureAngle: CGFloat) {
        let normalizedAngle = CameraOrientationPolicy.normalizedAngle(captureAngle)
        let mirrorFront = (device?.position == .front)

        for output in [photoOutput, recorder.video] as [AVCaptureOutput] {
            guard let connection = output.connection(with: .video) else { continue }
            if connection.isVideoRotationAngleSupported(normalizedAngle),
               connection.videoRotationAngle != normalizedAngle {
                connection.videoRotationAngle = normalizedAngle
            }
            if connection.isVideoMirroringSupported {
                if connection.automaticallyAdjustsVideoMirroring {
                    connection.automaticallyAdjustsVideoMirroring = false
                }
                if connection.isVideoMirrored != mirrorFront {
                    connection.isVideoMirrored = mirrorFront
                }
            }
            if output === recorder.video, connection.isVideoStabilizationSupported {
                connection.preferredVideoStabilizationMode = .standard
            }
        }
    }

    private func configureActiveInput(_ input: AVCaptureDeviceInput,
                                      firstFrame: AsyncStream<Void>.Continuation? = nil) {
        let dimensions = CMVideoFormatDescriptionGetDimensions(input.device.activeFormat.formatDescription)
        activePortraitAngle = CameraOrientationPolicy.resolvedPortraitAngle(
            candidateAngle: activePortraitAngle,
            sensorWidth: Int(dimensions.width),
            sensorHeight: Int(dimensions.height)
        )
        configureDynamicAspectRatio(for: input.device, portraitAngle: activePortraitAngle)
        configureConnections(for: input.device, captureAngle: activePortraitAngle)
        configurePhotoDimensions()
        recorder.bindVideo(to: input, portraitAngle: activePortraitAngle, firstFrame: firstFrame)
    }

    private func configurePhotoDimensions() {
        guard photoOutput.connection(with: .video) != nil,
              let dimensions = current?.device.activeFormat.supportedMaxPhotoDimensions.max(by: {
                  Int($0.width) * Int($0.height) < Int($1.width) * Int($1.height)
              }) else { return }
        let currentSize = photoOutput.maxPhotoDimensions
        guard currentSize.width != dimensions.width || currentSize.height != dimensions.height else { return }
        photoOutput.maxPhotoDimensions = dimensions
    }

    // MARK: - Smooth Multi-Lens Zoom

    func handleZoomCommand(_ command: CameraZoomCommand) {
        switch command {
        case let .verticalDrag(deltaY):
            guard deltaY != 0, deltaY.isFinite else { return }
            let shouldSchedule = pendingZoom.withLock { state -> Bool in
                state.verticalDelta += deltaY
                if state.isScheduled { return false }
                state.isScheduled = true
                return true
            }
            if shouldSchedule {
                queue.async { [self] in drainPendingZoom() }
            }
        case let .pinch(scaleDelta):
            guard scaleDelta > 0, scaleDelta.isFinite, scaleDelta != 1 else { return }
            let shouldSchedule = pendingZoom.withLock { state -> Bool in
                state.pinchScale *= scaleDelta
                if state.isScheduled { return false }
                state.isScheduled = true
                return true
            }
            if shouldSchedule {
                queue.async { [self] in drainPendingZoom() }
            }
        case .cyclePreset:
            queue.async { [self] in
                guard let device = zoomDevice else { return }
                refreshZoomProfile(for: device)
                guard activeZoomProfile.supportsZoom else { return }
                let next = activeZoomProfile.nextOpticalPreset(after: device.videoZoomFactor)
                applyZoom(next, for: device, animated: true, interactive: false)
                Task { @MainActor in Haptics.play(.selection) }
            }
        case let .rampTo(rawFactor):
            queue.async { [self] in
                guard let device = zoomDevice else { return }
                refreshZoomProfile(for: device)
                applyZoom(rawFactor, for: device, animated: true, interactive: false)
            }
        case let .reset(animated):
            queue.async { [self] in
                resetZoom(animated: animated)
            }
        }
    }

    func resetZoomToDefault(animated: Bool = false) {
        queue.async { [self] in resetZoom(animated: animated) }
    }

    private func drainPendingZoom() {
        let (deltaY, pinchScale) = pendingZoom.withLock { state -> (CGFloat, CGFloat) in
            let captured = (state.verticalDelta, state.pinchScale)
            state.verticalDelta = 0
            state.pinchScale = 1
            state.isScheduled = false
            return captured
        }

        guard let device = zoomDevice else { return }
        refreshZoomProfile(for: device)
        guard activeZoomProfile.supportsZoom else { return }

        var nextZoom = device.videoZoomFactor
        if deltaY != 0 {
            nextZoom = activeZoomProfile.zoomFactor(from: nextZoom, verticalDelta: deltaY)
        }
        if pinchScale != 1 {
            nextZoom = activeZoomProfile.zoomFactor(from: nextZoom, pinchScaleDelta: pinchScale)
        }
        applyZoom(nextZoom, for: device, animated: false, interactive: true)
    }

    private func refreshZoomProfile(for device: any ZoomableCaptureDevice) {
        activeZoomProfile = device.zoomProfile
    }

    private func resetZoom(animated: Bool) {
        guard let device = zoomDevice else { return }
        refreshZoomProfile(for: device)
        applyZoom(activeZoomProfile.defaultZoomFactor, for: device, animated: animated, interactive: false)
    }

    private func applyZoom(_ rawTarget: CGFloat,
                           for device: any ZoomableCaptureDevice,
                           animated: Bool,
                           interactive: Bool) {
        let target = activeZoomProfile.clamp(rawTarget)
        let previous = device.videoZoomFactor
        let crossedSwitchOver = interactive && activeZoomProfile.didCrossSwitchOver(from: previous, to: target)

        guard abs(previous - target) > 0.0005 else { return }

        do {
            try device.setZoomFactor(target, animated: animated)
        } catch {
            AppLogger.avFoundation.error("Failed adjusting zoom: \(error.localizedDescription, privacy: .public)")
            return
        }

        if crossedSwitchOver {
            Task { @MainActor in Haptics.play(.selection) }
        }
    }

    // MARK: - Audio Session Lifecycle

    // CallKit's initial lookup can block. Read it only on the session queue.
    private var hasCall: Bool { hasActiveCall(calls) }

    func callObserver(_ callObserver: CXCallObserver, callChanged call: CXCall) {
        guard wantsRunning, hasCall != isVideoOnly else { return }
        refreshAudio()
    }

    @objc private func captureInterrupted(_ note: Notification) {
        guard let reason = note.userInfo?[AVCaptureSessionInterruptionReasonKey] as? NSNumber,
              reason.intValue == AVCaptureSession.InterruptionReason.audioDeviceInUseByAnotherClient.rawValue else { return }
        queue.async { [weak self] in
            guard let self, wantsRunning, microphoneSession.currentAudioInputDevice != nil else { return }
            refreshAudio(microphoneBusy: true)
        }
    }

    @objc private func audioInterrupted(_ note: Notification) {
        guard let type = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              type == AVAudioSession.InterruptionType.ended.rawValue else { return }
        queue.async { [weak self] in
            guard let self, wantsRunning, isVideoOnly, !hasCall else { return }
            refreshAudio()
        }
    }

    private func refreshAudio(microphoneBusy: Bool = false) {
        // A call ending must never open the microphone halfway through a silent clip.
        guard silentRecording == nil else { return }
        if !wantsMicrophone || microphoneBusy || hasCall {
            microphoneSession.stopRunning()
        }
        microphoneSession.beginConfiguration()
        configureAudio(microphoneBusy: microphoneBusy)
        microphoneSession.commitConfiguration()
        updateMicrophoneCapture()
        if isVideoOnly { CameraAudio.activatePlayback() }
    }

    private func configureAudio(microphoneBusy: Bool = false) {
        var silent = microphoneBusy || hasCall
        if wantsMicrophone && !silent {
            do {
                try microphoneSession.addAudioInput()
            } catch {
                silent = CameraAudio.isPriorityConflict(error)
                if !silent {
                    AppLogger.avFoundation.error("Failed adding audio input: \(error.localizedDescription, privacy: .public)")
                }
            }
        }
        if (silent || !wantsMicrophone), let input = microphoneSession.currentAudioInputDevice {
            microphoneSession.removeInput(input)
        }
        if silent != isVideoOnly {
            videoOnly.withLock { $0 = silent }
            publishVideoOnlyChange(silent)
        }
    }

    nonisolated func publishVideoOnlyChange(_ silent: Bool) {
        DispatchQueue.main.async { [weak self] in self?.onVideoOnlyChange?(silent) }
    }

    func detachMicrophoneForPlayback() {
        microphoneDesired.withLock { $0 = false }
        queue.async { [self] in
            wantsMicrophone = false
            refreshAudio()
        }
    }

    func restoreMicrophone() {
        microphoneDesired.withLock { $0 = true }
        queue.async { [self] in
            wantsMicrophone = true
            refreshAudio()
        }
    }

    /// Idempotently reconciles microphone capture when `.audio` authorization becomes `.authorized`
    /// after initial camera configuration (e.g. Settings grant or prompt reactivation) (F110).
    func enableMicrophoneIfNeeded() {
        microphoneDesired.withLock { $0 = true }
        queue.async { [self] in
            guard !wantsMicrophone || microphoneSession.currentAudioInputDevice == nil else {
                updateMicrophoneCapture()
                return
            }
            wantsMicrophone = true
            refreshAudio()
        }
    }
}

nonisolated enum CameraAudio {
    /// True when playback routes to an isolated output (headphones, AirPods,
    /// Bluetooth, USB, etc.) rather than the phone's built-in speaker/receiver,
    /// so monitoring music during recording cannot bleed into the microphone.
    static var hasIsolatedMonitoringOutput: Bool {
        hasIsolatedMonitoringOutput(for: AVAudioSession.sharedInstance().currentRoute.outputs.map(\.portType))
    }

    static func hasIsolatedMonitoringOutput(for portTypes: [AVAudioSession.Port]) -> Bool {
        !portTypes.isEmpty && portTypes.allSatisfy {
            $0 != .builtInSpeaker && $0 != .builtInReceiver
        }
    }

    static func isPriorityConflict(_ error: Error) -> Bool {
        let failure = error as NSError
        guard failure.domain == NSOSStatusErrorDomain else { return false }
        return failure.code == AVAudioSession.ErrorCode.insufficientPriority.rawValue ||
            failure.code == AVAudioSession.ErrorCode.cannotInterruptOthers.rawValue
    }

    /// The gallery and Messages viewer can open without a running camera.
    /// Reuse a working mixed camera route, otherwise request output only.
    @concurrent static func preparePlayback() async -> Bool {
        let audio = AVAudioSession.sharedInstance()
        if audio.category == .playAndRecord, audio.categoryOptions.contains(.mixWithOthers) {
            do {
                try audio.setActive(true)
                return true
            } catch {
                guard isPriorityConflict(error) else { return false }
            }
        }
        guard !Task.isCancelled else { return false }
        return activatePlayback()
    }

    /// Leave routing to the call. In particular, never force its audio onto the speaker.
    @discardableResult
    static func activatePlayback() -> Bool {
        let audio = AVAudioSession.sharedInstance()
        do {
            try audio.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try audio.setActive(true)
            return true
        } catch {
            AppLogger.avFoundation.notice("Playback audio unavailable: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }
}

nonisolated private extension AVCaptureSession {
    func addAudioInput() throws {
        let audioSession = AVAudioSession.sharedInstance()
        // Music Sync needs full speaker output and the route's normal mic gain.
        try audioSession.setCategory(
            .playAndRecord,
            mode: .default,
            options: [.mixWithOthers, .defaultToSpeaker, .allowBluetoothA2DP]
        )
        do {
            try audioSession.setAllowHapticsAndSystemSoundsDuringRecording(true)
        } catch {
            AppLogger.avFoundation.notice("Recording haptics unavailable: \(error.localizedDescription, privacy: .public)")
        }
        try audioSession.setActive(true)

        guard currentAudioInputDevice == nil else { return }
        guard let audioDevice = AVCaptureDevice.default(for: .audio) else { return }
        let audioDeviceInput = try AVCaptureDeviceInput(device: audioDevice)
        if audioDeviceInput.isMultichannelAudioModeSupported(.none) {
            audioDeviceInput.multichannelAudioMode = .none
        }
        if canAddInput(audioDeviceInput) { addInput(audioDeviceInput) }
    }

    var currentAudioInputDevice: AVCaptureDeviceInput? {
        inputs.first { ($0 as? AVCaptureDeviceInput)?.device.hasMediaType(.audio) ?? false } as? AVCaptureDeviceInput
    }
}
