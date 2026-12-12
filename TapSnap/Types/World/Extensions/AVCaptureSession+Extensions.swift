// AVCaptureSession+Extensions.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import os
import Synchronization

nonisolated private final class CaptureDeviceBox: @unchecked Sendable {
    var device: AVCaptureDevice?
}

/// Serializes all `AVCaptureSession` mutations and lifecycle operations on a single dedicated queue.
nonisolated final class CameraSessionController: @unchecked Sendable {
    let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "app.tapsnap.camera.session")

    func suspend() {
        queue.suspend()
    }

    func resume() {
        queue.resume()
    }

    func bootstrap() {
        queue.async { [self] in
            session.bootstrap()
        }
    }

    func startRunningIfNeeded() {
        queue.async { [self] in
            guard !session.isRunning else { return }
            session.startRunning()
            session.initZoom()
        }
    }

    func setCamera(to position: AVCaptureDevice.Position) {
        queue.async { [self] in
            session.setCamera(to: position)
        }
    }

    func setCamera(to position: AVCaptureDevice.Position) async {
        await withCheckedContinuation { continuation in
            queue.async { [self] in
                session.setCamera(to: position)
                continuation.resume()
            }
        }
    }

    func zoom(with velocity: Float) {
        queue.async { [self] in
            session.zoom(with: velocity)
        }
    }

    func disableBackgroundAudio() {
        queue.async { [self] in
            session.disableBackgroundAudio()
        }
    }

    func enableBackgroundAudio() {
        queue.async { [self] in
            session.enableBackgroundAudio()
        }
    }
}

nonisolated extension AVCaptureSession {
    nonisolated(unsafe) static let photoOutput = AVCapturePhotoOutput()
    nonisolated(unsafe) static let movieFileOutput = AVCaptureMovieFileOutput()

    private static let videoCaptureDeviceBox = Mutex(CaptureDeviceBox())

    private static var videoCaptureDevice: AVCaptureDevice? {
        get { videoCaptureDeviceBox.withLock { $0.device } }
        set { videoCaptureDeviceBox.withLock { $0.device = newValue } }
    }

    // MARK: - Public functions

    func bootstrap() {
        beginConfiguration()
        inputs.forEach { removeInput($0) }

        addVideo(capture: backVideoDevice())
        addAudioInput()
        addPhotoOutput()
        addMovieOutput()

        commitConfiguration()
        configureOutputConnections()
    }

    func setCamera(to position: AVCaptureDevice.Position) {
        beginConfiguration()

        if let current = currentVideoCaptureDevice {
            removeInput(current)
        }

        switch position {
        case .front:
            addVideo(capture: frontVideoDevice())
        default:
            addVideo(capture: backVideoDevice())
        }

        commitConfiguration()
        configureOutputConnections()
        initZoom()
    }

    func initZoom() {
        Self.resetZoomToDefault()
    }

    static func resetZoomToDefault() {
        guard let device = videoCaptureDevice,
              device == AVCaptureDevice.default(.builtInTripleCamera, for: .video, position: .back),
              let switchOver = device.virtualDeviceSwitchOverVideoZoomFactors.first else {
            return
        }
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }
            device.videoZoomFactor = CGFloat(switchOver.doubleValue)
        } catch {
            AppLogger.avFoundation.error("Failed initializing camera zoom: \(error.localizedDescription, privacy: .public)")
        }
    }

    func zoom(with velocity: Float) {
        guard let device = AVCaptureSession.videoCaptureDevice else { return }
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }
            let desiredZoomFactor = device.videoZoomFactor + CGFloat(atan2f(-velocity, 1337))
            device.videoZoomFactor = max(1.0, min(desiredZoomFactor, device.activeFormat.videoMaxZoomFactor))
        } catch {
            AppLogger.avFoundation.error("Failed adjusting camera zoom: \(error.localizedDescription, privacy: .public)")
        }
    }

    func disableBackgroundAudio() {
        beginConfiguration()
        removeAudioInput()
        commitConfiguration()
    }

    func enableBackgroundAudio() {
        beginConfiguration()
        addAudioInput()
        commitConfiguration()
    }

    // MARK: - Cameras

    private func addVideo(capture device: AVCaptureDevice?) {
        guard let currentDevice = device else { return }
        do {
            try currentDevice.lockForConfiguration()
            defer { currentDevice.unlockForConfiguration() }

            if currentDevice.isFocusModeSupported(.continuousAutoFocus) {
                currentDevice.focusMode = .continuousAutoFocus
            }
            if currentDevice.isGeometricDistortionCorrectionSupported {
                currentDevice.isGeometricDistortionCorrectionEnabled = true
            }
            if currentDevice.isLowLightBoostSupported {
                currentDevice.automaticallyEnablesLowLightBoostWhenAvailable = true
            }
            addVideoInput(videoDevice: currentDevice)
        } catch {
            AppLogger.avFoundation.error("Failed configuring capture device: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func frontVideoDevice() -> AVCaptureDevice? {
        if let trueDepth = AVCaptureDevice.default(.builtInTrueDepthCamera, for: .video, position: .front) {
            AVCaptureSession.videoCaptureDevice = trueDepth
            return trueDepth
        } else if let wide = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front) {
            AVCaptureSession.videoCaptureDevice = wide
            return wide
        }
        return nil
    }

    private func backVideoDevice() -> AVCaptureDevice? {
        if let triple = AVCaptureDevice.default(.builtInTripleCamera, for: .video, position: .back) {
            AVCaptureSession.videoCaptureDevice = triple
            return triple
        } else if let dual = AVCaptureDevice.default(.builtInDualWideCamera, for: .video, position: .back) {
            AVCaptureSession.videoCaptureDevice = dual
            return dual
        } else if let dualTele = AVCaptureDevice.default(.builtInDualCamera, for: .video, position: .back) {
            AVCaptureSession.videoCaptureDevice = dualTele
            return dualTele
        } else if let wide = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) {
            AVCaptureSession.videoCaptureDevice = wide
            return wide
        }
        return nil
    }

    // MARK: - Add Input Devices

    private func addVideoInput(videoDevice: AVCaptureDevice) {
        do {
            let videoCaptureInput = try AVCaptureDeviceInput(device: videoDevice)
            if canAddInput(videoCaptureInput) {
                addInput(videoCaptureInput)
            }
        } catch {
            AppLogger.avFoundation.error("Failed adding video input: \(error.localizedDescription, privacy: .public)")
        }
    }

    private func addAudioInput() {
        automaticallyConfiguresApplicationAudioSession = false
        guard currentAudioInputDevice == nil else { return }
        do {
            guard let audioDevice = AVCaptureDevice.default(for: .audio) else { return }
            let audioDeviceInput = try AVCaptureDeviceInput(device: audioDevice)

            let audioSession = AVAudioSession.sharedInstance()
            try audioSession.setCategory(
                .playAndRecord,
                options: [.mixWithOthers, .allowBluetoothHFP, .defaultToSpeaker]
            )
            // The camera uses the microphone even while waiting for a capture.
            // A device that rejects feedback should still be able to record audio.
            do {
                try audioSession.setAllowHapticsAndSystemSoundsDuringRecording(true)
            } catch {
                AppLogger.avFoundation.notice("Recording haptics unavailable: \(error.localizedDescription, privacy: .public)")
            }
            try audioSession.setActive(true)

            if canAddInput(audioDeviceInput) {
                addInput(audioDeviceInput)
            }
        } catch {
            AppLogger.avFoundation.error("Failed adding audio input: \(error.localizedDescription, privacy: .public)")
        }
    }

    // MARK: - Add Output Devices

    private func addPhotoOutput() {
        guard !outputs.contains(AVCaptureSession.photoOutput) else { return }
        if canAddOutput(AVCaptureSession.photoOutput) {
            addOutput(AVCaptureSession.photoOutput)
        } else {
            AppLogger.avFoundation.error("Could not add photo output to the session")
        }
    }

    private func addMovieOutput() {
        guard !outputs.contains(AVCaptureSession.movieFileOutput) else { return }
        if canAddOutput(AVCaptureSession.movieFileOutput) {
            addOutput(AVCaptureSession.movieFileOutput)
        } else {
            AppLogger.avFoundation.error("Could not add movie output to the session")
        }
    }

    private func configureOutputConnections() {
        if let device = AVCaptureSession.videoCaptureDevice,
           let maxDimensions = device.activeFormat.supportedMaxPhotoDimensions.max(by: {
               Int($0.width) * Int($0.height) < Int($1.width) * Int($1.height)
           }) {
            AVCaptureSession.photoOutput.maxPhotoDimensions = maxDimensions
        }

        if let photoConnection = AVCaptureSession.photoOutput.connection(with: .video),
           photoConnection.isVideoRotationAngleSupported(90) {
            photoConnection.videoRotationAngle = 90
        }

        if let movieConnection = AVCaptureSession.movieFileOutput.connection(with: .video) {
            if movieConnection.isVideoStabilizationSupported {
                movieConnection.preferredVideoStabilizationMode = .auto
            }
            if movieConnection.isVideoRotationAngleSupported(90) {
                movieConnection.videoRotationAngle = 90
            }
        }
    }

    // MARK: - Remove Capture Devices

    private func removeAudioInput() {
        guard let audioInput = currentAudioInputDevice else { return }
        removeInput(audioInput)

        do {
            try AVAudioSession.sharedInstance().setCategory(.ambient)
            try AVAudioSession.sharedInstance().setActive(false)
        } catch {
            AppLogger.avFoundation.error("Failed deactivating audio session: \(error.localizedDescription, privacy: .public)")
        }
    }

    // MARK: - Helpers

    private var currentVideoCaptureDevice: AVCaptureDeviceInput? {
        inputs.first { ($0 as? AVCaptureDeviceInput)?.device.hasMediaType(.video) ?? false } as? AVCaptureDeviceInput
    }

    private var currentAudioInputDevice: AVCaptureDeviceInput? {
        inputs.first { ($0 as? AVCaptureDeviceInput)?.device.hasMediaType(.audio) ?? false } as? AVCaptureDeviceInput
    }
}
