// PlayerLooper.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import os
import UIKit

final class PlayerLooper {
    private var player: AVQueuePlayer?
    private var playerLayer: AVPlayerLayer?
    private var playerLooper: AVPlayerLooper?
    private var loadTask: Task<Void, Never>?
    private let videoURL: URL

    init(videoURL: URL, loopCount _: Int = 0) {
        self.videoURL = videoURL
    }

    func start(in parentLayer: CALayer) {
        stop()

        let queuePlayer = AVQueuePlayer()
        let layer = AVPlayerLayer(player: queuePlayer)
        layer.videoGravity = .resizeAspectFill
        layer.frame = parentLayer.bounds
        parentLayer.addSublayer(layer)

        player = queuePlayer
        playerLayer = layer

        let asset = AVURLAsset(url: videoURL)
        let templateItem = AVPlayerItem(asset: asset)

        loadTask = Task { [weak self] in
            do {
                _ = try await asset.load(.duration)
                guard !Task.isCancelled, let self, let activePlayer = self.player else { return }
                self.playerLooper = AVPlayerLooper(player: activePlayer, templateItem: templateItem)
                activePlayer.play()
            } catch {
                AppLogger.avFoundation.error("Failed loading video duration for playback: \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    func updateFrame(_ frame: CGRect) {
        playerLayer?.frame = frame
    }

    func stop() {
        loadTask?.cancel()
        loadTask = nil

        player?.pause()
        playerLooper?.disableLooping()
        playerLooper = nil

        playerLayer?.removeFromSuperlayer()
        playerLayer = nil

        player = nil
    }
}
