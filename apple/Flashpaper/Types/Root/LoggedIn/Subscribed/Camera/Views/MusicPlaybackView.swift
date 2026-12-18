// MusicPlaybackView.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
import MediaPlayer
import UIKit

@MainActor
protocol MusicPlaybackControlling: AnyObject {
    var nowPlayingItem: MPMediaItem? { get }
    var playbackState: MPMusicPlaybackState { get }
    var currentPlaybackTime: TimeInterval { get set }
    func play()
    func pause()
    func beginGeneratingPlaybackNotifications()
    func endGeneratingPlaybackNotifications()
}

extension MPMusicPlayerController: MusicPlaybackControlling {}

final class MusicPlaybackView: MusicCardPanel {
    private let player: any MusicPlaybackControlling
    private var subscriptions = Set<AnyCancellable>()
    private var songDuration: TimeInterval?
    private var isScrubbing = false
    private var isPreviewing = false

    init(keyboardHeight: CGFloat, player: any MusicPlaybackControlling = MPMusicPlayerController.systemMusicPlayer) {
        self.player = player
        super.init(keyboardHeight: keyboardHeight, provider: .appleMusic)
        options.menu = UIMenu(children: [importAction()])
        toggle.addTarget(self, action: #selector(changedSwitch), for: .valueChanged)
        rewind.addTarget(self, action: #selector(rewindFiveSeconds), for: .touchUpInside)
        playPause.addTarget(self, action: #selector(togglePlayback), for: .touchUpInside)
        scrubber.addTarget(self, action: #selector(beginScrub), for: .touchDown)
        scrubber.addTarget(self, action: #selector(movePlayhead), for: .valueChanged)
        scrubber.addTarget(self, action: #selector(endScrub), for: [.touchUpInside, .touchUpOutside])
        scrubber.addTarget(self, action: #selector(cancelScrub), for: .touchCancel)
        setSync(Current.musicSyncSubject.value, animated: false)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window == nil { finishPreview() }
        if !subscriptions.isEmpty {
            subscriptions.removeAll()
            player.endGeneratingPlaybackNotifications()
        }
        guard window != nil else { return }

        // Streamed items can crash inside MPMediaItem.isEqual. Read a fresh
        // snapshot on track changes and keep only the duration for clock ticks.
        NotificationCenter.default.publisher(for: .MPMusicPlayerControllerNowPlayingItemDidChange, object: player)
            .merge(with: NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification))
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.showCurrentSong() }
            .store(in: &subscriptions)
        NotificationCenter.default.publisher(for: .MPMusicPlayerControllerPlaybackStateDidChange, object: player)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.refreshPlayback() }
            .store(in: &subscriptions)
        player.beginGeneratingPlaybackNotifications()
        showCurrentSong()

        Timer.publish(every: 0.5, on: .main, in: .common)
            .autoconnect()
            .sink { [weak self] _ in self?.refreshPlayback() }
            .store(in: &subscriptions)
    }

    private func showCurrentSong() {
        let item = player.nowPlayingItem
        let position = player.currentPlaybackTime
        if let item {
            setSharingDetail(item.musicClip(at: position) == nil ? "Song details only" : "Audio in video")
        } else {
            setSharingDetail("Add a file with …")
        }
        configure(artwork: item?.artwork?.image(at: CGSize(width: 320, height: 320)),
                  title: item?.title, artist: item?.artist ?? item?.albumArtist,
                  position: position, duration: item?.playbackDuration)
    }

    // The recorder uses this same player's playhead for both sync and export.
    // Leave music that was already playing alone unless the user adjusted it.
    func finishPreview() {
        guard isPreviewing else { return }
        isPreviewing = false
        player.pause()
    }

    private func refreshPlayback() {
        guard !transport.isHidden else { return }
        setPlaying(player.playbackState == .playing)
        guard !isScrubbing else { return }
        updateTime(player.currentPlaybackTime)
    }

    @objc private func togglePlayback() {
        Haptics.play(.tap)
        let playing = !playPause.isSelected
        isPreviewing = playing
        if playing { player.play() } else { player.pause() }
        setPlaying(playing)
    }

    @objc private func rewindFiveSeconds() {
        let position = player.currentPlaybackTime
        guard position.isFinite else { return }
        seek(to: position - 5)
    }

    @objc private func beginScrub() {
        isScrubbing = true
    }

    @objc private func movePlayhead() {
        if isScrubbing {
            updateTime(scrubberPosition)
        } else {
            // VoiceOver adjusts the slider without a touch sequence.
            seek(to: scrubberPosition)
        }
    }

    @objc private func endScrub() {
        guard isScrubbing else { return }
        isScrubbing = false
        seek(to: scrubberPosition)
    }

    @objc private func cancelScrub() {
        isScrubbing = false
        refreshPlayback()
    }

    private func seek(to position: TimeInterval) {
        guard let songDuration, position.isFinite else { return }
        let time = min(max(position, 0), songDuration)
        if player.playbackState == .playing { isPreviewing = true }
        player.currentPlaybackTime = time
        updateTime(time)
        Haptics.play(.selection)
    }

    func configure(artwork: UIImage?, title: String?, artist: String?, position: TimeInterval, duration: TimeInterval?) {
        backdrop.image = artwork
        cover.contentMode = artwork == nil ? .center : .scaleAspectFill
        cover.image = artwork ?? UIImage(systemName: "music.note", withConfiguration: UIImage.SymbolConfiguration(pointSize: 38))
        self.title.text = title ?? "Not Playing"
        self.artist.text = artist ?? (title == nil ? "Start a song in Apple Music to sync" : nil)
        self.title.superview?.accessibilityLabel = [self.title.text, self.artist.text].compactMap { $0 }.joined(separator: ", ")
        if isScrubbing {
            scrubber.cancelTracking(with: nil)
            isScrubbing = false
        }
        songDuration = duration.flatMap { $0.isFinite && $0 > 0 && $0 < Double(Int.max) ? $0 : nil }
        transport.isHidden = title == nil && songDuration == nil
        setPlaying(!transport.isHidden && player.playbackState == .playing)
        if let songDuration {
            scrubber.maximumValue = Float(songDuration)
            self.duration.text = Duration.seconds(songDuration.rounded(.down)).formatted(.time(pattern: .minuteSecond))
        }
        updateTime(position)
    }

    private func updateTime(_ position: TimeInterval) {
        let canSeek = songDuration != nil && position.isFinite && position >= 0
        timeline.isHidden = !canSeek
        rewind.isEnabled = canSeek
        guard canSeek, let songDuration else { return }
        let time = min(position, songDuration)
        elapsed.text = Duration.seconds(time.rounded(.down)).formatted(.time(pattern: .minuteSecond))
        scrubber.accessibilityValue = [elapsed.text, duration.text].compactMap { $0 }.joined(separator: " of ")
        if !isScrubbing { scrubber.value = Float(time) }
    }

    @objc private func changedSwitch() {
        Haptics.play(.selection)
        setSync(toggle.isOn, animated: true)
        Current.musicSyncSubject.send(toggle.isOn)
    }
}

/// The two providers share the same keyboard layout and touch targets.
/// Each provider owns its playback and sharing behavior.
class MusicCardPanel: CameraInputPanel {
    private let card = MusicSyncCard()
    var onChooseAudioFile: (() -> Void)?
    let options = UIButton(configuration: .plain())
    let sharingDetail = UILabel()
    let toggle = UISwitch()
    let backdrop = UIImageView()
    private let tint = CAGradientLayer()
    let cover = UIImageView()
    let title = UILabel()
    let artist = UILabel()
    let elapsed = UILabel()
    let duration = UILabel()
    let playPause = UIButton(configuration: .glass())
    let rewind = UIButton(configuration: .glass())
    let transport = UIStackView()
    let scrubber = UISlider()
    let timeline = UIStackView()
    let header = UIStackView()
    let heading = UILabel()
    let headingStack = UIStackView()
    let labels = UIStackView()

    init(keyboardHeight: CGFloat, provider: MusicProvider) {
        super.init(frame: CGRect(x: 0, y: 0, width: 0, height: keyboardHeight))
        configureCard(provider: provider)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    // UISlider converts through a normalized Float. Round to milliseconds so
    // a whole-second cue such as 3.0 doesn't display as 0:02 after seeking.
    var scrubberPosition: TimeInterval {
        (TimeInterval(scrubber.value) * 1000).rounded() / 1000
    }

    func importAction() -> UIAction {
        UIAction(title: "Add Audio File", image: UIImage(systemName: "waveform.badge.plus")) { [weak self] _ in
            self?.onChooseAudioFile?()
        }
    }

    func setSharingDetail(_ text: String) {
        sharingDetail.text = text
        sharingDetail.isHidden = false
        toggle.accessibilityHint = text
    }

    func setPlaying(_ playing: Bool) {
        guard playPause.isSelected != playing || playPause.configuration?.image == nil else { return }
        playPause.isSelected = playing
        playPause.configuration?.image = UIImage(systemName: playing ? "pause.fill" : "play.fill")
        playPause.accessibilityLabel = playing ? "Pause" : "Play"
    }

    @objc private func tappedCard() {
        guard toggle.isEnabled else { return }
        toggle.setOn(!toggle.isOn, animated: !UIAccessibility.isReduceMotionEnabled)
        toggle.sendActions(for: .valueChanged)
    }

    func setSync(_ enabled: Bool, animated: Bool) {
        let animate = animated && !UIAccessibility.isReduceMotionEnabled
        if toggle.isOn != enabled { toggle.setOn(enabled, animated: animate) }
        UIView.animate(withDuration: animate ? 0.22 : 0, delay: 0, options: [.beginFromCurrentState, .allowUserInteraction]) {
            self.tint.opacity = enabled ? 1 : 0.32
            self.backdrop.alpha = enabled ? 1 : 0.35
            self.timeline.alpha = enabled ? 1 : 0.65
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        backdrop.frame = card.bounds
        tint.frame = card.bounds
    }

    private func configureCard(provider: MusicProvider) {
        card.translatesAutoresizingMaskIntoConstraints = false
        card.clipsToBounds = true
        card.layer.cornerCurve = .continuous
        card.layer.cornerRadius = 26
        card.backgroundColor = UIColor(white: 0.17, alpha: 1)
        card.addTarget(self, action: #selector(tappedCard), for: .touchUpInside)
        addSubview(card)

        backdrop.contentMode = .scaleAspectFill
        card.addSubview(backdrop)
        let blur = UIVisualEffectView(effect: UIBlurEffect(style: .systemUltraThinMaterialDark))
        blur.frame = card.bounds
        blur.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        blur.isUserInteractionEnabled = false
        card.addSubview(blur)
        tint.startPoint = .zero
        tint.endPoint = CGPoint(x: 1, y: 1)
        let colors: [UIColor] = provider == .spotify
            ? [UIColor(red: 0.03, green: 0.59, blue: 0.33, alpha: 0.74),
               UIColor(red: 0.02, green: 0.28, blue: 0.27, alpha: 0.64),
               UIColor(red: 0.10, green: 0.19, blue: 0.35, alpha: 0.78)]
            : [.systemPink.withAlphaComponent(0.65),
               UIColor(red: 0.34, green: 0.07, blue: 0.39, alpha: 0.53),
               .systemIndigo.withAlphaComponent(0.66)]
        tint.colors = colors.map(\.cgColor)
        card.layer.addSublayer(tint)

        let note = UIImageView(image: provider.icon)
        note.layer.cornerRadius = 7
        note.layer.cornerCurve = .continuous
        note.clipsToBounds = true
        note.widthAnchor.constraint(equalToConstant: 30).isActive = true
        note.heightAnchor.constraint(equalTo: note.widthAnchor).isActive = true
        note.contentMode = .scaleAspectFit
        note.setContentHuggingPriority(.required, for: .horizontal)
        heading.text = L10n.titleMusicSync
        heading.font = .preferredFont(forTextStyle: .headline)
        header.addArrangedSubview(note)
        sharingDetail.font = .preferredFont(forTextStyle: .caption1)
        sharingDetail.textColor = .white.withAlphaComponent(0.9)
        sharingDetail.isHidden = true
        sharingDetail.adjustsFontSizeToFitWidth = true
        sharingDetail.minimumScaleFactor = 0.75
        headingStack.axis = .vertical
        headingStack.addArrangedSubview(heading)
        headingStack.addArrangedSubview(sharingDetail)
        header.addArrangedSubview(headingStack)
        options.configuration?.image = UIImage(systemName: "ellipsis")
        options.configuration?.baseForegroundColor = .white
        options.configuration?.contentInsets = .zero
        options.accessibilityLabel = provider == .spotify ? "Spotify options" : "Music options"
        options.showsMenuAsPrimaryAction = true
        header.addArrangedSubview(options)
        options.widthAnchor.constraint(equalToConstant: 44).isActive = true
        options.heightAnchor.constraint(equalToConstant: 44).isActive = true
        header.spacing = 8
        header.alignment = .center
        toggle.accessibilityLabel = L10n.titleMusicSync
        toggle.accessibilityHint = L10n.subtitleMusicPlayback
        toggle.translatesAutoresizingMaskIntoConstraints = false
        card.addSubview(toggle)

        cover.clipsToBounds = true
        cover.layer.cornerRadius = 14
        cover.layer.cornerCurve = .continuous
        cover.layer.borderWidth = 0.5
        cover.layer.borderColor = UIColor.white.withAlphaComponent(0.2).cgColor
        cover.tintColor = .white
        cover.backgroundColor = .white.withAlphaComponent(0.14)
        cover.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        cover.setContentCompressionResistancePriority(.defaultLow, for: .vertical)

        title.font = UIFontMetrics(forTextStyle: .title2).scaledFont(for: .systemFont(ofSize: 22, weight: .bold))
        artist.font = .preferredFont(forTextStyle: .subheadline)
        artist.numberOfLines = 2
        for label in [heading, title, artist] {
            label.textColor = .white
            label.adjustsFontForContentSizeCategory = true
            label.minimumScaleFactor = 0.8
            label.adjustsFontSizeToFitWidth = true
        }
        artist.textColor = .white.withAlphaComponent(0.85)
        labels.addArrangedSubview(title)
        labels.addArrangedSubview(artist)
        labels.axis = .vertical
        labels.isAccessibilityElement = true
        labels.spacing = 4

        rewind.configuration?.image = UIImage(systemName: "gobackward.5")
        rewind.accessibilityLabel = "Rewind 5 seconds"
        transport.spacing = 12
        for button in [rewind, playPause] {
            button.configuration?.cornerStyle = .capsule
            button.configuration?.baseForegroundColor = .white
            button.configuration?.contentInsets = .zero
            button.configuration?.preferredSymbolConfigurationForImage = .init(pointSize: 18, weight: .semibold)
            button.widthAnchor.constraint(equalToConstant: 44).isActive = true
            button.heightAnchor.constraint(equalToConstant: 44).isActive = true
            transport.addArrangedSubview(button)
        }
        let details = UIStackView(arrangedSubviews: [labels, transport])
        details.axis = .vertical
        details.alignment = .leading
        details.spacing = 12
        let song = UIStackView(arrangedSubviews: [cover, details])
        song.alignment = .center
        song.spacing = 16

        for time in [elapsed, duration] {
            time.font = .monospacedDigitSystemFont(ofSize: 13, weight: .semibold)
            time.textColor = .white.withAlphaComponent(0.9)
            time.setContentHuggingPriority(.required, for: .horizontal)
            time.isAccessibilityElement = false
        }
        scrubber.minimumTrackTintColor = .white
        scrubber.maximumTrackTintColor = .white.withAlphaComponent(0.28)
        scrubber.accessibilityLabel = "Song position"
        timeline.alignment = .center
        timeline.spacing = 10
        [elapsed, scrubber, duration].forEach(timeline.addArrangedSubview)

        for row in [header, song, timeline] {
            row.translatesAutoresizingMaskIntoConstraints = false
            card.addSubview(row)
        }
        let guide = safeAreaLayoutGuide
        let width = card.widthAnchor.constraint(equalTo: guide.widthAnchor, constant: -32)
        let height = card.heightAnchor.constraint(equalTo: guide.heightAnchor, constant: -40)
        let artSize = cover.widthAnchor.constraint(equalTo: card.heightAnchor, multiplier: 0.42)
        for constraint in [width, height, artSize] { constraint.priority = .init(999) }
        NSLayoutConstraint.activate([
            width, height, artSize,
            card.widthAnchor.constraint(lessThanOrEqualToConstant: 448),
            card.heightAnchor.constraint(lessThanOrEqualToConstant: 278),
            card.centerXAnchor.constraint(equalTo: guide.centerXAnchor),
            card.centerYAnchor.constraint(equalTo: guide.centerYAnchor),
            toggle.topAnchor.constraint(equalTo: card.topAnchor, constant: 18),
            toggle.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20),
            header.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
            header.trailingAnchor.constraint(equalTo: toggle.leadingAnchor, constant: -8),
            header.centerYAnchor.constraint(equalTo: toggle.centerYAnchor),
            song.leadingAnchor.constraint(equalTo: header.leadingAnchor),
            song.trailingAnchor.constraint(equalTo: toggle.trailingAnchor),
            song.centerYAnchor.constraint(equalTo: card.centerYAnchor),
            song.topAnchor.constraint(greaterThanOrEqualTo: toggle.bottomAnchor, constant: 4),
            song.bottomAnchor.constraint(lessThanOrEqualTo: timeline.topAnchor, constant: -4),
            cover.heightAnchor.constraint(equalTo: cover.widthAnchor),
            cover.widthAnchor.constraint(lessThanOrEqualTo: song.widthAnchor, multiplier: 0.36),
            timeline.leadingAnchor.constraint(equalTo: header.leadingAnchor),
            timeline.trailingAnchor.constraint(equalTo: toggle.trailingAnchor),
            scrubber.heightAnchor.constraint(equalToConstant: 44),
            timeline.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -6),
        ])
    }
}

/// Only taps on the card background, artwork or text toggle sync. Embedded
/// controls own their entire touch sequence, including drags outside the card.
private final class MusicSyncCard: UIControl {
    private var start = CGPoint.zero

    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit is UIStackView ? self : hit
    }

    override func beginTracking(_ touch: UITouch, with event: UIEvent?) -> Bool {
        start = touch.location(in: self)
        return super.beginTracking(touch, with: event)
    }

    override func continueTracking(_ touch: UITouch, with event: UIEvent?) -> Bool {
        let point = touch.location(in: self)
        return hypot(point.x - start.x, point.y - start.y) < 12 && super.continueTracking(touch, with: event)
    }
}
