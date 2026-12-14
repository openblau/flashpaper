// FlashViewer.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

/// Received flashes open here. Outgoing captures go directly into the draft.
final class FlashViewer: UIView {
    var onClose: (() -> Void)?
    var onReply: (() -> Void)?

    private let picture = UIImageView()
    private let movie = AVPlayerLayer()
    private let controls = UIStackView()
    private let pauseButton = UIButton(configuration: .glass())
    private var playbackObserver: NSObjectProtocol?
    private var playTask: Task<Void, Never>?

    init(image: UIImage) {
        super.init(frame: .zero)
        picture.image = image
        picture.contentMode = .scaleAspectFit
        addSubview(picture)
        configureControls()
    }

    static func video(at url: URL) async -> FlashViewer? {
        guard url.isFileURL, FileManager.default.isReadableFile(atPath: url.path) else { return nil }
        let asset = AVURLAsset(url: url)
        guard (try? await asset.load(.isPlayable)) == true,
              let tracks = try? await asset.loadTracks(withMediaType: .video), !tracks.isEmpty,
              !Task.isCancelled else { return nil }
        return FlashViewer(item: AVPlayerItem(asset: asset))
    }

    private init(item: AVPlayerItem) {
        super.init(frame: .zero)
        item.forwardPlaybackEndTime = MovieRecording.maximumDuration
        movie.player = AVPlayer(playerItem: item)
        movie.videoGravity = .resizeAspect
        layer.addSublayer(movie)
        configureControls()
        playbackObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime, object: item, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                self?.pause()
                self?.movie.player?.seek(to: .zero)
            }
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    isolated deinit {
        playTask?.cancel()
        if let playbackObserver { NotificationCenter.default.removeObserver(playbackObserver) }
    }

    private func configureControls() {
        backgroundColor = .black
        overrideUserInterfaceStyle = .dark
        controls.alignment = .center
        controls.spacing = 8
        addSubview(controls)
        button(UIButton(configuration: .glass()), "xmark", "Close") { [weak self] in self?.onClose?() }
        let leftSpace = UIView()
        controls.addArrangedSubview(leftSpace)
        if movie.player != nil {
            button(pauseButton, "play.fill", "Play video") { [weak self] in self?.togglePlayback() }
        }
        let rightSpace = UIView()
        controls.addArrangedSubview(rightSpace)
        leftSpace.widthAnchor.constraint(equalTo: rightSpace.widthAnchor).isActive = true
        let reply = UIButton(configuration: .prominentGlass())
        reply.configuration?.title = "Flash back"
        reply.configuration?.imagePadding = 6
        reply.configuration?.cornerStyle = .capsule
        reply.configuration?.imagePlacement = .trailing
        button(reply, "camera.fill", "Flash back") { [weak self] in
            self?.pause()
            self?.onReply?()
        }
        reply.titleLabel?.numberOfLines = 1
    }

    private func button(_ button: UIButton, _ icon: String, _ label: String, action: @escaping () -> Void) {
        button.configuration?.image = UIImage(systemName: icon)
        button.accessibilityLabel = label
        button.addAction(UIAction { _ in
            Haptics.play(.tap)
            action()
        }, for: .touchUpInside)
        controls.addArrangedSubview(button)
        button.heightAnchor.constraint(equalToConstant: 44).isActive = true
        if button.configuration?.title == nil {
            button.configuration?.contentInsets = .zero
            button.widthAnchor.constraint(equalToConstant: 44).isActive = true
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let safe = bounds.inset(by: safeAreaInsets)
        let inset: CGFloat = safe.width < 360 ? 8 : 16
        controls.frame = CGRect(x: safe.minX + inset, y: safe.maxY - 54, width: max(0, safe.width - inset * 2), height: 44)
        let box = CGRect(x: safe.minX, y: safe.minY, width: safe.width, height: max(0, controls.frame.minY - 8 - safe.minY))
        picture.frame = box
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        movie.frame = box
        CATransaction.commit()
    }

    private func togglePlayback() {
        guard let player = movie.player else { return }
        if playTask != nil || player.rate != 0 { pause(); return }
        playTask = Task { [weak self] in
            let audioAvailable = await CameraAudio.preparePlayback()
            guard !Task.isCancelled, let self else { return }
            playTask = nil
            player.isMuted = !audioAvailable
            player.play()
        }
        pauseButton.configuration?.image = UIImage(systemName: "pause.fill")
        pauseButton.accessibilityLabel = "Pause video"
    }

    func pause() {
        playTask?.cancel()
        playTask = nil
        movie.player?.pause()
        pauseButton.configuration?.image = UIImage(systemName: "play.fill")
        pauseButton.accessibilityLabel = "Play video"
    }
}
