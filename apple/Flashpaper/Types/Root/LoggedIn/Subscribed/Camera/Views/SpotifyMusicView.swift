// SpotifyMusicView.swift
// Copyright (c) 2026 Flashpaper, LLC

import Combine
import UIKit

/// Manual playback is independent of whether the song link is shared.
final class SpotifyMusicView: MusicCardPanel {
    var onNoTrack: (() -> Void)?
    var resumeAfterLogin: (() -> Void)?
    private var phone: SpotifyPhonePlayer?
    private var connectionObserver: AnyCancellable?
    private let connectedLabel = UILabel()
    private let client: SpotifyClient
    private let openButton = UIButton(configuration: .glass())
    private var nextCheck: Task<Void, Never>?
    private let hint = UILabel()
    private var loading: Task<Void, Never>?
    private var webCommand: Task<Void, Error>?
    private var imageLoad: Task<Void, Never>?
    private var clock: Timer?
    private var track: SpotifyTrack?
    private var playback: SpotifyPlayback?
    private var isScrubbing = false
    private var position: TimeInterval = 0
    private var lastUpdate = ContinuousClock.now
    private var pendingStart: SpotifyClient.Command?
    private var playbackRequest = SpotifyPlaybackRequest()
    private let makePhonePlayer: @MainActor () async throws -> SpotifyPhonePlayer?
    // App Remote doesn't report private sessions, so the Web API answers for each phone track.
    private var privacy: (id: SpotifyTrackID, isPrivate: Bool)?
    private var privacyCheck: (id: SpotifyTrackID, task: Task<Void, Never>)?
    private var phoneState: (state: SpotifyPlayback, canSeek: Bool)?

    init(keyboardHeight: CGFloat, client: SpotifyClient = .shared,
         phonePlayer: (@MainActor () async throws -> SpotifyPhonePlayer?)? = nil) {
        self.client = client
        makePhonePlayer = phonePlayer ?? { [client] in try await client.phonePlayer() }
        super.init(keyboardHeight: keyboardHeight, provider: .spotify)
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
        playbackRequest.invalidate()
        nextCheck?.cancel()
        if client.previewID == nil { loading?.cancel() }
        imageLoad?.cancel()
        clock?.invalidate()
        clock = nil
        if let phone { client.detachPlayer(phone) }
        phone = nil
        if let pending = privacyCheck, let attached = MusicProvider.attachedSpotify, attached.id != pending.id {
            MusicProvider.clearAttachment()
        }
        endPrivacyCheck()
    }

    @objc private func checkPlayback() {
        guard client.isConnected, !client.isConnecting, !isScrubbing, phone == nil else { return }
        let request = playbackRequest.begin()
        nextCheck?.cancel()
        loading?.cancel()
        if track == nil { title.text = "Checking Spotify…" }
        loading = Task { [weak self, makePhonePlayer] in
            do {
                let player = try await makePhonePlayer()
                guard let self, !Task.isCancelled, self.playbackRequest.isCurrent(request) else {
                    player?.stop()
                    return
                }
                guard let player else { self.refresh(); return }
                self.phone = player
                player.start { [weak self, weak player] event in
                    guard let self, self.phone === player else { return }
                    self.receive(event)
                }
            } catch {
                guard !Task.isCancelled, let self, self.playbackRequest.isCurrent(request) else { return }
                self.display(MusicProvider.attachedSpotify)
                self.showError(error)
            }
        }
    }

    func receive(_ event: SpotifyPhonePlayer.Event) {
        switch event {
        case let .state(state, canSeek):
            showNowPlaying(checkingPrivacy(state, canSeek: canSeek), canSeek: canSeek)
        case let .artwork(id, image):
            if track?.id == id { showArtwork(image) }
        case .unavailable:
            phone = nil
            endPrivacyCheck()
            let command = pendingStart
            pendingStart = nil
            refresh(command)
        case .restricted:
            Haptics.play(.warning)
            pendingStart = nil
            client.releasePreview()
            showError(SpotifyError.restricted)
        }
    }

    private func configure() {
        overrideUserInterfaceStyle = .dark
        toggle.accessibilityLabel = L10n.titleMusicSync
        toggle.accessibilityHint = "Attaches a Spotify link to videos."
        toggle.addTarget(self, action: #selector(selectTrack), for: .valueChanged)
        connectedLabel.text = "Connected · Link only"
        connectedLabel.adjustsFontSizeToFitWidth = true
        connectedLabel.minimumScaleFactor = 0.75
        connectedLabel.textColor = .white.withAlphaComponent(0.9)
        connectedLabel.font = .preferredFont(forTextStyle: .caption1)
        connectedLabel.adjustsFontForContentSizeCategory = true
        connectedLabel.accessibilityLabel = "Spotify connected"
        // The native connection and what gets sent are separate pieces of information.
        headingStack.addArrangedSubview(connectedLabel)
        setSharingDetail("Song link only")

        cover.isUserInteractionEnabled = true
        cover.isAccessibilityElement = true
        cover.accessibilityLabel = "Open in Spotify"
        cover.accessibilityTraits = .button
        cover.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(open)))
        rewind.addTarget(self, action: #selector(rewindTrack), for: .touchUpInside)
        playPause.addTarget(self, action: #selector(togglePlayback), for: .touchUpInside)
        scrubber.accessibilityLabel = "Spotify song position"
        scrubber.addTarget(self, action: #selector(beginScrub), for: .touchDown)
        scrubber.addTarget(self, action: #selector(moveSlider), for: .valueChanged)
        scrubber.addTarget(self, action: #selector(endScrub), for: [.touchUpInside, .touchUpOutside])
        scrubber.addTarget(self, action: #selector(cancelScrub), for: .touchCancel)

        openButton.addTarget(self, action: #selector(performAction), for: .touchUpInside)
        openButton.configuration?.imagePadding = 6
        hint.textAlignment = .center
        hint.textColor = .white.withAlphaComponent(0.85)
        hint.font = .preferredFont(forTextStyle: .footnote)
        hint.adjustsFontForContentSizeCategory = true
        hint.numberOfLines = 2
        for view in [openButton, hint] as [UIView] {
            view.translatesAutoresizingMaskIntoConstraints = false
            timeline.superview?.addSubview(view)
            NSLayoutConstraint.activate([
                view.leadingAnchor.constraint(equalTo: timeline.leadingAnchor),
                view.trailingAnchor.constraint(equalTo: timeline.trailingAnchor),
                view.centerYAnchor.constraint(equalTo: timeline.centerYAnchor),
                view.heightAnchor.constraint(equalToConstant: 44),
            ])
        }
    }

    private func showArtwork(_ image: UIImage) {
        cover.contentMode = .scaleAspectFit
        cover.image = image
        backdrop.image = image
    }

    private enum Action: String {
        case connect = "Connect Spotify"
        case connecting = "Connecting…"
        case open = "Open Spotify"
    }

    private var action: Action {
        if client.isConnecting { return .connecting }
        return !client.isConnected && client.isConfigured ? .connect : .open
    }

    private func updateOptions() {
        var items: [UIMenuElement] = []
        if client.isConnected {
            items.append(UIAction(title: "Refresh Now Playing", image: UIImage(systemName: "waveform")) { [weak self] _ in
                self?.useNowPlaying()
            })
        }
        items.append(importAction())
        options.menu = UIMenu(children: items)
    }

    func useNowPlaying() {
        Haptics.play(.selection)
        if let phone { phone.refreshState() }
        else if window != nil { checkPlayback() }
    }

    private func updateAccount() {
        updateOptions()
        connectedLabel.isHidden = !client.isConnected
        sharingDetail.isHidden = client.isConnected
        let action = action
        openButton.isEnabled = action != .connecting
        playPause.isEnabled = action != .connecting
        openButton.configuration?.title = action.rawValue
        openButton.configuration?.image = UIImage(systemName: "arrow.up.right")
        openButton.configuration?.imagePlacement = .trailing
        openButton.accessibilityLabel = action.rawValue
    }

    @objc private func performAction() {
        switch action {
        case .connecting: return
        case .open: open()
        case .connect: authorize(starting: nil)
        }
    }

    private func authorize(starting id: SpotifyTrackID?) {
        guard let window else { return }
        Haptics.play(.tap)
        // The Spotify app switch can dismiss our custom keyboard.
        Task { [weak self, client, resumeAfterLogin] in
            do {
                try await client.connect(from: window, starting: id)
                if let id { client.beginPreview(id, device: nil) }
                if self?.window == nil { resumeAfterLogin?() }
            } catch {
                self?.showError(SpotifyError.signIn)
            }
        }
    }

    @objc private func open() {
        Haptics.play(.tap)
        if let url = track?.id.url ?? URL(string: "https://open.spotify.com/") {
            UIApplication.shared.open(url)
        }
    }

    private var canShareDisplayedTrack: Bool {
        guard track != nil else { return false }
        return playback == nil || playback?.device?.is_private_session == false
    }

    @objc private func selectTrack() {
        guard !toggle.isOn || canShareDisplayedTrack else {
            setSync(false, animated: false)
            return
        }
        Haptics.play(.selection)
        setSync(toggle.isOn, animated: true)
        if toggle.isOn, let track {
            MusicProvider.attach(track)
        } else {
            MusicProvider.clearAttachment()
        }
        updateOptions()
    }

    // App Remote pushes changes. The Web API only returns a snapshot, so
    // recheck while the keyboard is visible, even if playback was initially idle.
    private func scheduleWebCheck() {
        nextCheck?.cancel()
        guard window != nil, client.isConnected, phone == nil else { return }
        nextCheck = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(8)) } catch { return }
            guard let self, window != nil, client.isConnected, phone == nil,
                  UIApplication.shared.applicationState != .background else { return }
            if isScrubbing { scheduleWebCheck() }
            else { refresh() }
        }
    }

    private func refresh(_ command: SpotifyClient.Command? = nil) {
        nextCheck?.cancel()
        if let phone {
            if case .start = command { pendingStart = command }
            if let command { phone.send(command) }
            return
        }
        // Cancel obsolete UI refreshes, never a seek immediately followed by Play.
        loading?.cancel()
        if let command {
            webCommand = Task { [client, webCommand] in
                _ = try? await webCommand?.value
                try await client.send(command)
            }
        }
        loading = Task { [weak self, client, webCommand] in
            do {
                if command != nil {
                    try await webCommand?.value
                    try await Task.sleep(for: .milliseconds(350))
                }
                let state = try await client.playback()
                guard !Task.isCancelled else { return }
                if let self {
                    self.showNowPlaying(state, canSeek: true)
                    self.scheduleWebCheck()
                } else if command != nil, client.previewID == state?.track?.id {
                    client.observePreview(state)
                }
            } catch {
                guard !Task.isCancelled else { return }
                if command != nil { client.releasePreview() }
                if case let .start(id, _) = command, self?.track?.id == id, self?.window != nil {
                    // Spotify Connect needs an active device. A suspended app
                    // can still open the exact song for manual playback.
                    self?.open()
                    return
                }
                if self?.track == nil { self?.display(nil) }
                if command == nil, MusicProvider.attachedSpotify != nil { return }
                self?.showError(error)
            }
        }
    }

    /// A phone state has no private-session flag. Hide a private song as the
    /// Web API does, and never share one before the Web API has answered.
    private func checkingPrivacy(_ state: SpotifyPlayback?, canSeek: Bool) -> SpotifyPlayback? {
        guard let state, state.device?.is_private_session == nil, let id = state.item?.track?.id else { return state }
        phoneState = (state, canSeek)
        guard let privacy, privacy.id == id else {
            checkPrivacy(of: id)
            return state
        }
        return SpotifyPlayback(device: .init(is_private_session: privacy.isPrivate, is_restricted: state.device?.is_restricted,
                                             id: state.device?.id),
                               item: state.item, progress_ms: state.progress_ms, is_playing: state.is_playing)
    }

    private func checkPrivacy(of id: SpotifyTrackID) {
        guard privacyCheck?.id != id else { return }
        privacyCheck?.task.cancel()
        let task = Task { [weak self, client] in
            let snapshot = try? await client.playback()
            guard let self, !Task.isCancelled else { return }
            privacyCheck = nil
            // Without confirmed non-private playback (e.g. HTTP 204/429 or network error), never leave
            // an unverified phone track attachable or a stale prior song silently attached.
            guard let isPrivate = snapshot?.device?.is_private_session else {
                if MusicProvider.attachedSpotify != nil {
                    MusicProvider.clearAttachment()
                }
                if phoneState?.state.item?.track?.id == id {
                    phoneState = nil
                    display(nil)
                }
                return
            }
            privacy = (id, isPrivate)
            if let phoneState, phoneState.state.item?.track?.id == id {
                receive(.state(phoneState.state, canSeek: phoneState.canSeek))
            }
        }
        privacyCheck = (id, task)
    }

    private func endPrivacyCheck() {
        privacyCheck?.task.cancel()
        privacyCheck = nil
        phoneState = nil
    }

    private func showNowPlaying(_ state: SpotifyPlayback?, canSeek: Bool) {
        let song = state?.track
        if case let .start(id, _) = pendingStart, song?.id == id { pendingStart = nil }
        if pendingStart == nil { client.observePreview(state) }
        if MusicProvider.attachedSpotify != nil {
            if let song {
                if state?.device?.is_private_session == false {
                    MusicProvider.attach(song)
                } else if privacyCheck?.id != song.id {
                    MusicProvider.clearAttachment()
                }
            } else {
                MusicProvider.clearAttachment()
            }
        }
        display(song, playback: state, canSeek: canSeek)
        if song == nil { onNoTrack?() }
    }

    private func showError(_ error: Error) {
        let text = (error as? SpotifyError)?.errorDescription ?? SpotifyError.unavailable.errorDescription
        if track == nil {
            artist.text = text
        } else {
            timeline.isHidden = true
            hint.isHidden = false
            hint.text = text
        }
    }

    private func display(_ song: SpotifyTrack?, playback: SpotifyPlayback? = nil, canSeek: Bool = true) {
        clock?.invalidate()
        clock = nil
        let changed = track?.id != song?.id
        if changed || !canSeek || (self.playback != nil && playback == nil) {
            if isScrubbing { scrubber.cancelTracking(with: nil) }
            isScrubbing = false
        }
        track = song
        self.playback = playback
        toggle.isEnabled = canShareDisplayedTrack
        setSync(canShareDisplayedTrack && MusicProvider.attachedSpotify?.id == song?.id, animated: false)
        updateAccount()
        let connect = action == .connect
        title.text = song?.title ?? (connect ? "Now Playing" : "Not Playing")
        let help = connect ? "Connect to see and control your current song." : "Start a song in Spotify to see it here."
        artist.text = song == nil ? help : song?.artist
        labels.accessibilityLabel = [title.text, artist.text].compactMap { $0 }.joined(separator: ", ")
        if changed || cover.image == nil {
            imageLoad?.cancel()
            backdrop.image = nil
            cover.image = UIImage(systemName: "music.note", withConfiguration: UIImage.SymbolConfiguration(pointSize: 38))
            cover.contentMode = .center
        }
        if let song, song.artworkURL != nil, cover.contentMode == .center {
            imageLoad?.cancel()
            imageLoad = Task { [weak self, client] in
                guard let image = await client.artwork(for: song), !Task.isCancelled,
                      self?.track?.id == song.id else { return }
                self?.showArtwork(image)
            }
        }

        let live = playback?.device?.is_restricted == false && song != nil
        let playing = live && playback?.is_playing == true
        transport.isHidden = song == nil
        openButton.isHidden = song != nil
        setPlaying(playing)
        playPause.accessibilityLabel = live ? (playing ? "Pause" : "Play") : "Play in Spotify"
        let length = song?.durationMS ?? 0
        let hasTime = length > 0 && length < 86_400_000
        timeline.isHidden = !hasTime
        hint.isHidden = song == nil || hasTime
        hint.text = "Play the song to load its timeline."
        let adjustable = hasTime && (live ? canSeek : playback == nil && client.isConnected)
        rewind.isEnabled = adjustable
        scrubber.isEnabled = adjustable
        if changed { position = 0 }
        guard hasTime else { return }
        scrubber.maximumValue = Float(length) / 1000
        if let ms = playback?.progress_ms { position = Double(max(0, min(ms, length))) / 1000 }
        lastUpdate = .now
        if !isScrubbing { scrubber.value = Float(position) }
        updateLabels()
        if playing {
            clock = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
                Task { @MainActor in self?.tick() }
            }
        }
    }

    private func tick() {
        guard !isScrubbing else { return }
        let delta = lastUpdate.duration(to: .now).components
        let seconds = Double(delta.seconds) + Double(delta.attoseconds) / 1e18
        scrubber.value = Float(position + (playPause.isSelected ? seconds : 0))
        updateLabels()
        if playPause.isSelected && scrubber.value >= scrubber.maximumValue {
            clock?.invalidate()
            clock = nil
            if window != nil { refresh() }
        }
    }

    private func updateLabels() {
        elapsed.text = Duration.seconds(scrubberPosition.rounded(.down)).formatted(.time(pattern: .minuteSecond))
        duration.text = Duration.seconds(Double(scrubber.maximumValue.rounded(.down))).formatted(.time(pattern: .minuteSecond))
        scrubber.accessibilityValue = [elapsed.text, duration.text].compactMap { $0 }.joined(separator: " of ")
    }

    @objc private func togglePlayback() {
        guard let track else { return }
        if playback == nil && !client.isConnected {
            if client.isConfigured && MusicProvider.spotifyInstalled { authorize(starting: track.id) }
            else { open() }
            return
        }
        if playback?.device?.is_restricted == true { open(); return }
        Haptics.play(.tap)
        if playPause.isSelected {
            client.releasePreview()
            refresh(.pause)
        } else {
            client.beginPreview(track.id, device: playback?.device?.id)
            if playback == nil {
                refresh(.start(track.id, positionMS: Int((position * 1000).rounded())))
            } else {
                refresh(.play)
            }
        }
    }

    @objc private func rewindTrack() {
        scrubber.value = max(0, scrubber.value - 5)
        commitSlider()
    }

    @objc private func beginScrub() { isScrubbing = true }

    @objc private func moveSlider() {
        if isScrubbing { updateLabels() } else { commitSlider() }
    }

    @objc private func endScrub() {
        guard isScrubbing else { return }
        isScrubbing = false
        commitSlider()
    }

    @objc private func cancelScrub() {
        isScrubbing = false
        tick()
    }

    private func commitSlider() {
        guard let track, scrubber.isEnabled, scrubberPosition.isFinite else { return }
        Haptics.play(.selection)
        position = min(scrubberPosition, max(0, Double(scrubber.maximumValue) - 0.001))
        lastUpdate = .now
        updateLabels()
        guard let playback else { return }
        if playback.is_playing { client.beginPreview(track.id, device: playback.device?.id) }
        refresh(.seek(Int((position * 1000).rounded())))
    }
}
