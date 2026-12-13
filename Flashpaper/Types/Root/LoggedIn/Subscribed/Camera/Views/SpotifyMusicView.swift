// SpotifyMusicView.swift
// Copyright (c) 2026 Flashpaper, LLC

import Combine
import UIKit
import UniformTypeIdentifiers

/// Spotify playback is controlled only by the transport buttons. The camera
/// shares a link to the selected track and never starts or pauses Spotify.
final class SpotifyMusicView: CameraInputPanel {
    var onNoTrack: (() -> Void)?
    var resumeAfterLogin: (() -> Void)?
    private var phone: SpotifyPhonePlayer?
    private var connectionObserver: AnyCancellable?
    private let connectedLabel = UILabel()
    private let rewind = UIButton(configuration: .glass())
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
        connectionObserver = client.connectionChanged.sink { [weak self] in
            guard let self else { return }
            updateAccount()
            guard !client.isConnecting else { return }
            if !client.isConnected { stopObserving() }
            display(MusicProvider.attachedSpotify)
            if window != nil { checkPlayback() }
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        let center = NotificationCenter.default
        center.removeObserver(self, name: UIApplication.didBecomeActiveNotification, object: nil)
        center.removeObserver(self, name: UIApplication.didEnterBackgroundNotification, object: nil)
        if window == nil {
            stopObserving()
        } else {
            center.addObserver(self, selector: #selector(stopObserving), name: UIApplication.didEnterBackgroundNotification, object: nil)
            center.addObserver(self, selector: #selector(checkPlayback), name: UIApplication.didBecomeActiveNotification, object: nil)
            checkPlayback()
        }
    }

    @objc private func stopObserving() {
        loading?.cancel()
        imageLoad?.cancel()
        clock?.invalidate()
        clock = nil
        phone?.stop()
        phone = nil
    }

    @objc private func checkPlayback() {
        guard client.isConnected, !client.isConnecting, !seek.isTracking, phone == nil else { return }
        loading?.cancel()
        if track == nil { title.text = "Checking Spotify…" }
        loading = Task { [weak self, client] in
            do {
                let player = try await client.phonePlayer()
                guard let self, !Task.isCancelled else { return }
                guard let player else { self.refresh(); return }
                self.phone = player
                player.start { [weak self] event in self?.receive(event) }
            } catch {
                guard !Task.isCancelled else { return }
                self?.display(MusicProvider.attachedSpotify)
                self?.artist.text = (error as? SpotifyError)?.errorDescription ?? SpotifyError.unavailable.errorDescription
            }
        }
    }

    func receive(_ event: SpotifyPhonePlayer.Event) {
        switch event {
        case let .state(state, canSeek):
            showNowPlaying(state, canSeek: canSeek)
        case let .artwork(id, image):
            guard track?.id == id else { return }
            artwork.contentMode = .scaleAspectFit
            artwork.image = image
        case .unavailable:
            phone = nil
            refresh()
        case .restricted:
            Haptics.play(.warning)
            artist.text = SpotifyError.restricted.errorDescription
        }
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
        connectedLabel.text = "Connected"
        connectedLabel.textColor = .systemGreen
        connectedLabel.font = .preferredFont(forTextStyle: .caption1)
        connectedLabel.adjustsFontForContentSizeCategory = true
        connectedLabel.accessibilityLabel = "Spotify connected"
        let account = UIStackView(arrangedSubviews: [heading, connectedLabel])
        account.axis = .vertical
        account.spacing = 1
        let header = UIStackView(arrangedSubviews: [logo, account, toggle])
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

        openButton.addTarget(self, action: #selector(performAction), for: .touchUpInside)
        openButton.titleLabel?.adjustsFontSizeToFitWidth = true
        openButton.titleLabel?.minimumScaleFactor = 0.75
        openButton.configuration?.imagePadding = 6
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

    private enum Action: String {
        case connect = "Connect Spotify"
        case connecting = "Connecting…"
        case play = "Play in Spotify"
        case open = "Open Spotify"
    }

    private var action: Action {
        if client.isConnecting { return .connecting }
        if track != nil {
            return client.isConnected || (client.isConfigured && MusicProvider.spotifyInstalled) ? .play : .open
        }
        return !client.isConnected && client.isConfigured ? .connect : .open
    }

    private func updateAccount() {
        connectedLabel.isHidden = !client.isConnected
        let action = action
        openButton.isEnabled = action != .connecting
        openButton.configuration?.title = action.rawValue
        openButton.configuration?.image = UIImage(systemName: action == .play ? "play.fill" : "arrow.up.right")
        openButton.configuration?.imagePlacement = action == .play ? .leading : .trailing
        openButton.accessibilityLabel = action.rawValue
    }

    @objc private func performAction() {
        switch action {
        case .connecting: return
        case .open: open()
        case .connect: authorize(starting: nil)
        case .play:
            guard let track else { return }
            if client.isConnected {
                Haptics.play(.tap)
                refresh(.start(track.id))
            } else {
                authorize(starting: track.id)
            }
        }
    }

    private func authorize(starting id: SpotifyTrackID?) {
        guard let window else { return }
        Haptics.play(.tap)
        // The Spotify app switch can dismiss our custom keyboard.
        Task { [weak self, client, resumeAfterLogin] in
            do {
                try await client.connect(from: window, starting: id)
                if self?.window == nil { resumeAfterLogin?() }
            } catch {
                self?.artist.text = id == nil ? "Couldn’t connect. Try again or paste a song link."
                    : "Tap the cover to open this song in Spotify."
            }
        }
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
            MusicProvider.attach(track, pasted: transport.isHidden)
        } else {
            MusicProvider.clearAttachment()
            if transport.isHidden {
                phone?.stop()
                phone = nil
                checkPlayback()
            }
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
        // Retain the player so Play can start this exact track on the current device.
        loading?.cancel()
        // Keep the canonical link even if the user immediately closes the panel
        // or the preview service is offline.
        let link = SpotifyTrack(id: id, title: "Spotify track", artist: nil, artworkURL: nil)
        MusicProvider.attach(link, pasted: true)
        display(link)
        Haptics.play(.selection)
        loading = Task { [weak self, client] in
            guard let song = try? await client.preview(id), !Task.isCancelled, let self else { return }
            guard self.transport.isHidden, self.track?.id == id else { return }
            if MusicProvider.attachedSpotify?.id == id { MusicProvider.attach(song, pasted: true) }
            self.display(song)
            if self.window != nil { self.checkPlayback() }
        }
    }

    private func refresh(_ command: SpotifyClient.Command? = nil) {
        if let phone {
            if let command { phone.send(command) }
            return
        }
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
                self.showNowPlaying(state, canSeek: true)
            } catch {
                guard !Task.isCancelled else { return }
                if case let .start(id) = command, self?.track?.id == id, self?.window != nil {
                    // Spotify Connect needs an active device. A suspended app
                    // can still open the exact song for manual playback.
                    self?.open()
                    return
                }
                if self?.track == nil { self?.display(nil) }
                if command == nil, MusicProvider.attachedSpotify != nil { return }
                self?.artist.text = (error as? SpotifyError)?.errorDescription ?? SpotifyError.unavailable.errorDescription
            }
        }
    }

    private func showNowPlaying(_ state: SpotifyPlayback?, canSeek: Bool) {
        let song = state?.track
        if let attached = MusicProvider.attachedSpotify {
            // A pasted link stays pinned. Only an explicitly enabled Now Playing
            // selection follows track changes while the panel is open.
            if MusicProvider.pastedLink && attached.id != song?.id {
                display(attached)
                return
            }
            if let song {
                MusicProvider.attach(song, pasted: MusicProvider.pastedLink)
            } else {
                MusicProvider.clearAttachment()
            }
        }
        display(song, playback: state)
        rewind.isEnabled = canSeek
        seek.isEnabled = canSeek
        if song == nil { onNoTrack?() }
    }

    private func display(_ song: SpotifyTrack?, playback: SpotifyPlayback? = nil) {
        clock?.invalidate()
        clock = nil
        let changed = track?.id != song?.id
        if changed && seek.isTracking { seek.cancelTracking(with: nil) }
        track = song
        toggle.isEnabled = song != nil
        toggle.isOn = song != nil && MusicProvider.attachedSpotify?.id == song?.id
        updateAccount()
        let connect = action == .connect
        title.text = song?.title ?? (connect ? "Now Playing" : "Not Playing")
        let hint = connect ? "Connect to see and control your current song." : "Play a song in Spotify or paste a song link."
        artist.text = song?.artist ?? (song == nil ? hint : "Start the song before recording.")
        if changed || artwork.image == nil {
            imageLoad?.cancel()
            artwork.image = UIImage(systemName: "music.note", withConfiguration: UIImage.SymbolConfiguration(pointSize: 34))
            artwork.contentMode = .center
            artwork.backgroundColor = .white.withAlphaComponent(0.1)
        }
        if let song, song.artworkURL != nil, changed || artwork.contentMode == .center {
            imageLoad?.cancel()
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
        if !seek.isTracking { seek.value = Float(position) }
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
