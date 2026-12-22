// PlayerLooper.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import os
import UIKit

final class PlayerLooper {
    nonisolated struct SeamlessLoopComposition {
        let composition: AVMutableComposition
        let singleLoopRange: CMTimeRange
        let repeatCount: Int
    }

    private var player: AVQueuePlayer?
    private var playerLayer: AVPlayerLayer?
    private var playerLooper: AVPlayerLooper?
    private weak var parentLayer: CALayer?
    private var prepareTask: Task<PreparedPlayback?, Never>?
    private var startTask: Task<Void, Never>?
    private var resumeTask: Task<Void, Never>?
    private var lifecycleObservers: [NSObjectProtocol] = []
    private var statusObservation: NSKeyValueObservation?
    private var hasStartedPlayback = false
    private let videoURL: URL
    private let notificationCenter: NotificationCenter
    private let prepareAudio: @Sendable () async -> Bool

    var activePlayer: AVQueuePlayer? { player }
    var onPausedStateChange: ((Bool) -> Void)?

    var isPaused = false {
        didSet {
            guard isPaused != oldValue else { return }
            if isPaused {
                resumeTask?.cancel()
                resumeTask = nil
                player?.pause()
                onPausedStateChange?(true)
            } else {
                onPausedStateChange?(false)
                resumePlaybackIfNeeded()
            }
        }
    }

    nonisolated struct PreparedPlayback: @unchecked Sendable {
        let asset: AVAsset
        let loopRange: CMTimeRange
    }

    init(videoURL: URL,
         loopCount _: Int = 0,
         notificationCenter: NotificationCenter = .default,
         prepareAudio: @escaping @Sendable () async -> Bool = { await CameraAudio.preparePlayback() }) {
        self.videoURL = videoURL
        self.notificationCenter = notificationCenter
        self.prepareAudio = prepareAudio
    }

    isolated deinit {
        stop()
    }

    /// Builds a zero-copy in-memory repeated composition of the exact video∩audio intersection
    /// so short clips loop continuously inside one decoder and audio renderer without per-loop pauses.
    nonisolated static func buildSeamlessLoopComposition(
        from asset: AVAsset,
        targetWindowSeconds: Double = 60
    ) async throws -> SeamlessLoopComposition? {
        let alignedRange = try await MovieTimelineAlignment.alignedTimeRange(for: asset)
        guard alignedRange.isValid, alignedRange.duration.isNumeric, alignedRange.duration > .zero else {
            return nil
        }
        guard let sourceVideo = try await asset.loadTracks(withMediaType: .video).first else {
            return nil
        }
        let sourceAudio = try await asset.loadTracks(withMediaType: .audio).first
        let preferredTransform = try await sourceVideo.load(.preferredTransform)

        let composition = AVMutableComposition()
        guard let videoTrack = composition.addMutableTrack(
            withMediaType: .video,
            preferredTrackID: kCMPersistentTrackID_Invalid
        ) else {
            return nil
        }
        videoTrack.preferredTransform = preferredTransform

        let audioTrack: AVMutableCompositionTrack?
        if sourceAudio != nil {
            audioTrack = composition.addMutableTrack(
                withMediaType: .audio,
                preferredTrackID: kCMPersistentTrackID_Invalid
            )
        } else {
            audioTrack = nil
        }

        let repeatCount = MovieTimelineAlignment.seamlessRepeatCount(
            for: alignedRange.duration,
            targetWindowSeconds: targetWindowSeconds
        )
        var cursor = CMTime.zero
        for _ in 0 ..< repeatCount {
            try videoTrack.insertTimeRange(alignedRange, of: sourceVideo, at: cursor)
            if let sourceAudio, let audioTrack {
                try await MovieTimelineAlignment.insertAudio(alignedRange, of: sourceAudio, into: audioTrack, at: cursor)
            }
            cursor = cursor + alignedRange.duration
        }

        return SeamlessLoopComposition(
            composition: composition,
            singleLoopRange: alignedRange,
            repeatCount: repeatCount
        )
    }

    nonisolated static func preparePlayback(
        from asset: AVAsset,
        buildLoop: (AVAsset) async throws -> SeamlessLoopComposition?
    ) async throws -> PreparedPlayback? {
        do {
            if let seamless = try await buildLoop(asset) {
                // The composition is already trimmed and repeated seamlessly, so loop its full range.
                return PreparedPlayback(asset: seamless.composition, loopRange: .invalid)
            }
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            AppLogger.avFoundation.error("Failed building video loop, using original asset: \(error.localizedDescription, privacy: .public)")
        }
        let duration = try await asset.load(.duration)
        guard duration.isNumeric, duration > .zero else { return nil }
        let aligned = (try? await MovieTimelineAlignment.alignedTimeRange(for: asset)) ?? .invalid
        let range = aligned.isValid ? aligned : .invalid
        return PreparedPlayback(asset: asset, loopRange: range)
    }

    /// Preloads asset timing and builds the seamless loop composition ahead of `viewDidAppear`.
    func prepare() {
        guard prepareTask == nil else { return }
        let url = videoURL
        prepareTask = Task {
            let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
            do {
                return try await Self.preparePlayback(from: asset) {
                    try await Self.buildSeamlessLoopComposition(from: $0)
                }
            } catch {
                AppLogger.avFoundation.error("Failed preparing video for playback: \(error.localizedDescription, privacy: .public)")
                return nil
            }
        }
    }

    /// Toggles user pause state; if the player is externally paused while `!isPaused`
    /// (for example after an audio interruption), resumes in one tap instead of flipping to user-paused (F111).
    @discardableResult
    func togglePlayback() -> Bool {
        if !isPaused, hasStartedPlayback, let player,
           player.timeControlStatus == .paused, player.rate == 0 {
            resumePlaybackIfNeeded()
            onPausedStateChange?(false)
            return false
        }
        isPaused.toggle()
        return isPaused
    }

    func start(in parentLayer: CALayer) {
        stopPlaybackOnly()
        self.parentLayer = parentLayer
        prepare()

        let queuePlayer = AVQueuePlayer()
        // Local file playback never needs HLS network stalling heuristics that add loop-seam pauses.
        queuePlayer.automaticallyWaitsToMinimizeStalling = false
        let layer = AVPlayerLayer(player: queuePlayer)
        layer.videoGravity = .resizeAspectFill
        layer.frame = parentLayer.bounds
        parentLayer.addSublayer(layer)

        player = queuePlayer
        playerLayer = layer
        observeLifecycle(for: queuePlayer)

        let pendingPrepare = prepareTask
        let prepareAudio = self.prepareAudio
        startTask = Task { [weak self, weak queuePlayer] in
            let prepared = await pendingPrepare?.value
            guard !Task.isCancelled, let prepared else { return }
            let audioAvailable = await prepareAudio()
            guard !Task.isCancelled, let self, let queuePlayer, self.player === queuePlayer else { return }
            queuePlayer.isMuted = !audioAvailable
            let templateItem = AVPlayerItem(asset: prepared.asset)
            templateItem.preferredForwardBufferDuration = 2.0
            self.playerLooper = AVPlayerLooper(
                player: queuePlayer,
                templateItem: templateItem,
                timeRange: prepared.loopRange
            )
            self.hasStartedPlayback = true
            if !self.isPaused {
                queuePlayer.play()
                self.onPausedStateChange?(false)
            } else {
                self.onPausedStateChange?(true)
            }
        }
    }

    func updateFrame(_ frame: CGRect) {
        playerLayer?.frame = frame
    }

    func stop() {
        stopPlaybackOnly()
        prepareTask?.cancel()
        prepareTask = nil
    }

    private func observeLifecycle(for queuePlayer: AVQueuePlayer) {
        statusObservation = queuePlayer.observe(\.timeControlStatus, options: [.new]) { [weak self, weak queuePlayer] _, _ in
            Task { @MainActor [weak self, weak queuePlayer] in
                guard let self, let queuePlayer, self.player === queuePlayer, self.hasStartedPlayback else { return }
                let effectivelyPaused = self.isPaused || (queuePlayer.timeControlStatus == .paused && queuePlayer.rate == 0)
                self.onPausedStateChange?(effectivelyPaused)
            }
        }

        let center = notificationCenter
        lifecycleObservers = [
            center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
                Task { @MainActor [weak self] in
                    self?.handleForegroundActivation(scene: nil)
                }
            },
            center.addObserver(forName: UIScene.didActivateNotification, object: nil, queue: .main) { [weak self] note in
                let scene = note.object as? UIScene
                Task { @MainActor [weak self] in
                    self?.handleForegroundActivation(scene: scene)
                }
            },
            center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
                let rawType = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
                Task { @MainActor [weak self] in
                    self?.handleAudioInterruption(rawType: rawType)
                }
            },
            center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main) { [weak self] _ in
                Task { @MainActor [weak self] in
                    self?.handleMediaServicesReset()
                }
            },
        ]
    }

    private func handleForegroundActivation(scene: UIScene?) {
        if let scene, let hostScene = hostWindowScene(), scene !== hostScene {
            return
        }
        guard !isPaused else { return }
        resumePlaybackIfNeeded()
    }

    private func handleAudioInterruption(rawType: UInt?) {
        guard let rawType, let type = AVAudioSession.InterruptionType(rawValue: rawType) else { return }
        switch type {
        case .began:
            if hasStartedPlayback, !isPaused {
                onPausedStateChange?(true)
            }
        case .ended:
            guard !isPaused else { return }
            resumePlaybackIfNeeded()
        @unknown default:
            break
        }
    }

    private func handleMediaServicesReset() {
        guard let layer = parentLayer else { return }
        start(in: layer)
    }

    private func hostWindowScene() -> UIWindowScene? {
        var cursor: CALayer? = parentLayer
        while let layer = cursor {
            if let view = layer.delegate as? UIView {
                return view.window?.windowScene
            }
            cursor = layer.superlayer
        }
        return nil
    }

    private func resumePlaybackIfNeeded() {
        guard !isPaused, let activePlayer = player, playerLooper != nil else { return }
        guard activePlayer.timeControlStatus != .playing || activePlayer.rate == 0 else { return }
        resumeTask?.cancel()
        let prepareAudio = self.prepareAudio
        resumeTask = Task { [weak self, weak activePlayer] in
            let audioAvailable = await prepareAudio()
            guard !Task.isCancelled, let self, let activePlayer,
                  self.player === activePlayer, !self.isPaused else { return }
            activePlayer.isMuted = !audioAvailable
            activePlayer.play()
            self.onPausedStateChange?(false)
        }
    }

    private func stopPlaybackOnly() {
        for observer in lifecycleObservers {
            notificationCenter.removeObserver(observer)
        }
        lifecycleObservers.removeAll()
        statusObservation?.invalidate()
        statusObservation = nil
        hasStartedPlayback = false
        parentLayer = nil

        startTask?.cancel()
        startTask = nil
        resumeTask?.cancel()
        resumeTask = nil

        player?.pause()
        playerLooper?.disableLooping()
        playerLooper = nil

        playerLayer?.removeFromSuperlayer()
        playerLayer = nil

        player = nil
    }
}
