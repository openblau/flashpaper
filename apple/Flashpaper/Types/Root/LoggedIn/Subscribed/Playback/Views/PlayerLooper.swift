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
    private var prepareTask: Task<PreparedPlayback?, Never>?
    private var startTask: Task<Void, Never>?
    private let videoURL: URL

    var isPaused = false {
        didSet {
            if isPaused { player?.pause() } else { player?.play() }
        }
    }

    nonisolated struct PreparedPlayback: @unchecked Sendable {
        let asset: AVAsset
        let loopRange: CMTimeRange
    }

    init(videoURL: URL, loopCount _: Int = 0) {
        self.videoURL = videoURL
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
                try audioTrack.insertTimeRange(alignedRange, of: sourceAudio, at: cursor)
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

    func start(in parentLayer: CALayer) {
        stopPlaybackOnly()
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

        let pendingPrepare = prepareTask
        startTask = Task { [weak self] in
            let prepared = await pendingPrepare?.value
            guard !Task.isCancelled, let prepared else { return }
            let audioAvailable = await CameraAudio.preparePlayback()
            guard !Task.isCancelled, let self, let activePlayer = self.player else { return }
            activePlayer.isMuted = !audioAvailable
            let templateItem = AVPlayerItem(asset: prepared.asset)
            templateItem.preferredForwardBufferDuration = 2.0
            self.playerLooper = AVPlayerLooper(
                player: activePlayer,
                templateItem: templateItem,
                timeRange: prepared.loopRange
            )
            if !self.isPaused {
                activePlayer.play()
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

    private func stopPlaybackOnly() {
        startTask?.cancel()
        startTask = nil

        player?.pause()
        playerLooper?.disableLooping()
        playerLooper = nil

        playerLayer?.removeFromSuperlayer()
        playerLayer = nil

        player = nil
    }
}
