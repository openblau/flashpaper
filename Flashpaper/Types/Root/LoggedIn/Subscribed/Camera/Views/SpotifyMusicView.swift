// SpotifyMusicView.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit
import UniformTypeIdentifiers

/// Spotify playback is controlled only by the transport buttons. The camera
/// shares a link to the selected track and never starts or pauses Spotify.
final class SpotifyMusicView: CameraInputPanel {
    var onNoTrack: (() -> Void)?
    private let client: SpotifyClient
    private let gradient = CAGradientLayer()
    private let artwork = UIImageView()
    private let title = UILabel()
    private let artist = UILabel()
    private let toggle = UISwitch()
    private let transport = UIStackView()
    private let play = UIButton(configuration: .glass())
    private let seek = UISlider()
    private let elapsed = UILabel()
    private let remaining = UILabel()
    private let timeline = UIStackView()
    private let actions = UIStackView()
    private let openButton = UIButton(configuration: .glass())
    private var loading: Task<Void, Never>?
    private var imageLoad: Task<Void, Never>?
    private var clock: Timer?
    private var track: SpotifyTrack?
    private var playing = false
    private var position: TimeInterval = 0
    private var lastUpdate = ContinuousClock.now

    init(keyboardHeight: CGFloat, client: SpotifyClient = .shared) {
        self.client = client
        super.init(frame: CGRect(x: 0, y: 0, width: 0, height: keyboardHeight))
        pasteConfiguration = UIPasteConfiguration(acceptableTypeIdentifiers: [UTType.url.identifier, UTType.plainText.identifier])
        configure()
        display(MusicProvider.attachedSpotify)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        NotificationCenter.default.removeObserver(self, name: UIApplication.didBecomeActiveNotification, object: nil)
        if window == nil {
            loading?.cancel()
            imageLoad?.cancel()
            clock?.invalidate()
            clock = nil
        } else if client.isConnected {
            NotificationCenter.default.addObserver(self, selector: #selector(checkPlayback),
                                                   name: UIApplication.didBecomeActiveNotification, object: nil)
            checkPlayback()
        }
    }

    @objc private func checkPlayback() {
        guard client.isConnected, !seek.isTracking else { return }
        refresh()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        gradient.frame = gradient.superlayer?.bounds ?? .zero
    }

    private func configure() {
        let card = UIView()
        card.translatesAutoresizingMaskIntoConstraints = false
        card.layer.cornerCurve = .continuous
        card.layer.cornerRadius = 26
        card.clipsToBounds = true
        card.overrideUserInterfaceStyle = .dark
        addSubview(card)
        gradient.colors = [UIColor(red: 0.04, green: 0.31, blue: 0.24, alpha: 1).cgColor,
                           UIColor(red: 0.03, green: 0.15, blue: 0.16, alpha: 1).cgColor,
                           UIColor(red: 0.05, green: 0.08, blue: 0.12, alpha: 1).cgColor]
        gradient.startPoint = .zero
        gradient.endPoint = CGPoint(x: 1, y: 1)
        card.layer.addSublayer(gradient)
        let tap = UITapGestureRecognizer(target: self, action: #selector(toggleCard))
        tap.delegate = self
        card.addGestureRecognizer(tap)

        let logo = UIImageView(image: MusicProvider.spotify.icon)
        logo.contentMode = .scaleAspectFit
        let heading = UILabel()
        heading.text = "Share Song"
        heading.font = .preferredFont(forTextStyle: .headline)
        toggle.accessibilityLabel = "Share Spotify song"
        toggle.accessibilityHint = "Attaches a Spotify link to videos."
        toggle.addTarget(self, action: #selector(selectTrack), for: .valueChanged)
        let header = UIStackView(arrangedSubviews: [logo, heading, toggle])
        header.spacing = 10
        header.alignment = .center

        artwork.contentMode = .scaleAspectFit
        artwork.tintColor = .white
        artwork.layer.cornerCurve = .continuous
        artwork.layer.cornerRadius = 10
        artwork.clipsToBounds = true
        artwork.setContentCompressionResistancePriority(.defaultLow, for: .vertical)
        artwork.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        let artButton = UIButton()
        artButton.accessibilityLabel = "Open in Spotify"
        artButton.addTarget(self, action: #selector(open), for: .touchUpInside)
        artButton.addSubview(artwork)
        artwork.frame = artButton.bounds
        artwork.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        title.font = UIFontMetrics(forTextStyle: .title2).scaledFont(for: .systemFont(ofSize: 22, weight: .bold))
        artist.font = .preferredFont(forTextStyle: .subheadline)
        artist.textColor = .white.withAlphaComponent(0.8)
        artist.numberOfLines = 2
        for label in [heading, title, artist] {
            label.adjustsFontForContentSizeCategory = true
            label.adjustsFontSizeToFitWidth = true
            label.minimumScaleFactor = 0.75
            label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        }

        let rewind = UIButton(configuration: .glass())
        rewind.configuration?.image = UIImage(systemName: "gobackward.5")
        rewind.accessibilityLabel = "Rewind 5 seconds"
        rewind.addTarget(self, action: #selector(rewindTrack), for: .touchUpInside)
        play.addTarget(self, action: #selector(togglePlayback), for: .touchUpInside)
        for button in [rewind, play] {
            button.configuration?.cornerStyle = .capsule
            button.configuration?.contentInsets = .zero
            button.widthAnchor.constraint(equalToConstant: 44).isActive = true
            button.heightAnchor.constraint(equalToConstant: 44).isActive = true
            transport.addArrangedSubview(button)
        }
        transport.spacing = 10
        let details = UIStackView(arrangedSubviews: [title, artist, transport])
        details.axis = .vertical
        details.alignment = .leading
        details.spacing = 4
        let song = UIStackView(arrangedSubviews: [artButton, details])
        song.spacing = 16
        song.alignment = .center

        seek.tintColor = .white
        seek.accessibilityLabel = "Spotify song position"
        seek.addTarget(self, action: #selector(moveSlider), for: .valueChanged)
        seek.addTarget(self, action: #selector(commitSlider), for: [.touchUpInside, .touchUpOutside])
        for label in [elapsed, remaining] {
            label.font = .monospacedDigitSystemFont(ofSize: 13, weight: .medium)
            label.setContentHuggingPriority(.required, for: .horizontal)
        }
        [elapsed, seek, remaining].forEach(timeline.addArrangedSubview)
        timeline.spacing = 10
        timeline.alignment = .center

        openButton.addTarget(self, action: #selector(open), for: .touchUpInside)
        openButton.configuration?.image = UIImage(systemName: "arrow.up.right")
        openButton.configuration?.imagePlacement = .trailing
        openButton.configuration?.imagePadding = 6
        openButton.configuration?.title = "Open Spotify"
        let pasteStyle = UIPasteControl.Configuration()
        pasteStyle.baseForegroundColor = .black
        pasteStyle.baseBackgroundColor = .white
        pasteStyle.displayMode = .iconAndLabel
        pasteStyle.cornerStyle = .capsule
        let paste = UIPasteControl(configuration: pasteStyle)
        paste.target = self
        actions.spacing = 10
        actions.addArrangedSubview(openButton)
        actions.addArrangedSubview(paste)

        let rows = UIStackView(arrangedSubviews: [header, song, actions, timeline])
        rows.translatesAutoresizingMaskIntoConstraints = false
        rows.axis = .vertical
        rows.spacing = 6
        card.addSubview(rows)
        let guide = safeAreaLayoutGuide
        let width = card.widthAnchor.constraint(equalTo: guide.widthAnchor, constant: -32)
        let height = card.heightAnchor.constraint(equalTo: guide.heightAnchor, constant: -40)
        let art = artButton.widthAnchor.constraint(equalTo: card.heightAnchor, multiplier: 0.4)
        for constraint in [width, height, art] { constraint.priority = .init(999) }
        for row in [actions, timeline] {
            let size = row.heightAnchor.constraint(equalToConstant: 44)
            size.priority = .defaultHigh
            size.isActive = true
        }
        NSLayoutConstraint.activate([
            width, height, art,
            card.widthAnchor.constraint(lessThanOrEqualToConstant: 448),
            card.heightAnchor.constraint(lessThanOrEqualToConstant: 278),
            card.centerXAnchor.constraint(equalTo: guide.centerXAnchor),
            card.centerYAnchor.constraint(equalTo: guide.centerYAnchor),
            rows.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
            rows.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20),
            rows.topAnchor.constraint(equalTo: card.topAnchor, constant: 18),
            rows.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -16),
            logo.widthAnchor.constraint(equalToConstant: 30),
            logo.heightAnchor.constraint(equalTo: logo.widthAnchor),
            artButton.heightAnchor.constraint(equalTo: artButton.widthAnchor),
            artButton.widthAnchor.constraint(lessThanOrEqualTo: song.widthAnchor, multiplier: 0.36),
        ])
    }

    @objc private func open() {
        Haptics.play(.tap)
        if let url = track?.id.url ?? URL(string: "https://open.spotify.com/") {
            UIApplication.shared.open(url)
        }
    }

    @objc private func toggleCard() {
        guard toggle.isEnabled else { return }
        toggle.setOn(!toggle.isOn, animated: !UIAccessibility.isReduceMotionEnabled)
        selectTrack()
    }

    @objc private func selectTrack() {
        Haptics.play(.selection)
        if toggle.isOn, let track {
            MusicProvider.attach(track)
        } else {
            MusicProvider.clearAttachment()
            if transport.isHidden { checkPlayback() }
        }
    }

    override func paste(itemProviders: [NSItemProvider]) {
        guard let provider = itemProviders.first else { return }
        if provider.canLoadObject(ofClass: NSURL.self) {
            provider.loadObject(ofClass: NSURL.self) { [weak self] value, _ in
                let link = (value as? URL)?.absoluteString ?? ""
                Task { @MainActor in self?.pasteLink(link) }
            }
        } else {
            provider.loadObject(ofClass: NSString.self) { [weak self] value, _ in
                let link = value as? String ?? ""
                Task { @MainActor in self?.pasteLink(link) }
            }
        }
    }

    func pasteLink(_ text: String) {
        guard let id = SpotifyTrackID(link: text) else {
            artist.text = SpotifyError.invalidLink.errorDescription
            Haptics.play(.warning)
            return
        }
        loading?.cancel()
        // Keep the canonical link even if the user immediately closes the panel
        // or the preview service is offline.
        let link = SpotifyTrack(id: id, title: "Spotify track", artist: nil, artworkURL: nil)
        MusicProvider.attach(link)
        display(link)
        Haptics.play(.selection)
        loading = Task { [weak self, client] in
            guard let song = try? await client.preview(id), !Task.isCancelled, let self else { return }
            if MusicProvider.attachedSpotify?.id == id { MusicProvider.attach(song) }
            self.display(song)
        }
    }

    private func refresh(_ command: SpotifyClient.Command? = nil) {
        loading?.cancel()
        if track == nil { title.text = "Checking Spotify…" }
        loading = Task { [weak self, client] in
            do {
                if let command {
                    try await client.send(command)
                    try await Task.sleep(for: .milliseconds(350))
                }
                let state = try await client.playback()
                guard !Task.isCancelled, let self else { return }
                // Transport commands operate on the active device. Never show
                // controls for a different song than the one attached.
                if let attached = MusicProvider.attachedSpotify {
                    if attached.id != state?.track?.id {
                        self.display(attached)
                        return
                    }
                    if let song = state?.track { MusicProvider.attach(song) }
                }
                self.display(state?.track, playback: state)
                if state?.track == nil { self.onNoTrack?() }
            } catch {
                guard !Task.isCancelled else { return }
                if self?.track == nil { self?.display(nil) }
                if command == nil, MusicProvider.attachedSpotify != nil { return }
                self?.artist.text = (error as? SpotifyError)?.errorDescription ?? SpotifyError.unavailable.errorDescription
            }
        }
    }

    private func display(_ song: SpotifyTrack?, playback: SpotifyPlayback? = nil) {
        clock?.invalidate()
        clock = nil
        imageLoad?.cancel()
        track = song
        toggle.isEnabled = song != nil
        toggle.isOn = song != nil && MusicProvider.attachedSpotify?.id == song?.id
        title.text = song?.title ?? "Add a song"
        artist.text = song?.artist ?? (song == nil ? "Copy a song link in Spotify, then tap Paste." : "Spotify")
        artwork.image = UIImage(systemName: "music.note", withConfiguration: UIImage.SymbolConfiguration(pointSize: 34))
        artwork.contentMode = .center
        artwork.backgroundColor = .white.withAlphaComponent(0.1)
        if let song {
            imageLoad = Task { [weak self, client] in
                guard let image = await client.artwork(for: song), !Task.isCancelled else { return }
                self?.artwork.contentMode = .scaleAspectFit
                self?.artwork.image = image
            }
        }
        let live = song != nil && playback?.device?.is_restricted == false && (playback?.item?.duration_ms ?? 0) > 0
        transport.isHidden = !live
        timeline.isHidden = !live
        actions.isHidden = live
        guard live, let playback, let item = playback.item else { return }
        playing = playback.is_playing
        play.configuration?.image = UIImage(systemName: playing ? "pause.fill" : "play.fill")
        play.accessibilityLabel = playing ? "Pause" : "Play"
        seek.maximumValue = Float(item.duration_ms) / 1000
        position = Double(playback.progress_ms ?? 0) / 1000
        lastUpdate = .now
        seek.value = Float(position)
        updateLabels()
        if playing {
            clock = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
                Task { @MainActor in self?.tick() }
            }
        }
    }

    private func tick() {
        guard !seek.isTracking else { return }
        let delta = lastUpdate.duration(to: .now).components
        let seconds = Double(delta.seconds) + Double(delta.attoseconds) / 1e18
        seek.value = Float(position + (playing ? seconds : 0))
        updateLabels()
        if playing && seek.value >= seek.maximumValue {
            clock?.invalidate()
            clock = nil
            refresh()
        }
    }

    private func updateLabels() {
        elapsed.text = Duration.seconds(Double(seek.value)).formatted(.time(pattern: .minuteSecond))
        remaining.text = Duration.seconds(Double(seek.maximumValue)).formatted(.time(pattern: .minuteSecond))
    }

    @objc private func togglePlayback() {
        Haptics.play(.tap)
        refresh(playing ? .pause : .play)
    }

    @objc private func rewindTrack() {
        seek.value = max(0, seek.value - 5)
        commitSlider()
    }

    @objc private func moveSlider() {
        updateLabels()
        if !seek.isTracking { commitSlider() }
    }

    @objc private func commitSlider() {
        Haptics.play(.selection)
        refresh(.seek(Int(seek.value * 1000)))
    }
}

extension SpotifyMusicView: UIGestureRecognizerDelegate {
    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        var view = touch.view
        while let current = view, current !== gestureRecognizer.view {
            if current is UIControl { return false }
            view = current.superview
        }
        return true
    }
}
