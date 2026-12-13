// SpotifyMusicView.swift
// Copyright (c) 2026 Flashpaper, LLC

import Combine
import UIKit
import UniformTypeIdentifiers

/// Manual playback is independent of whether the song link is shared.
final class SpotifyMusicView: MusicCardPanel {
    var onNoTrack: (() -> Void)?
    var resumeAfterLogin: (() -> Void)?
    private var phone: SpotifyPhonePlayer?
    private var connectionObserver: AnyCancellable?
    private let connectedLabel = UILabel()
    private let client: SpotifyClient
    private let openButton = UIButton(configuration: .glass())
    private let options = UIButton(configuration: .plain())
    private var nextCheck: Task<Void, Never>?
    private var latestPlayer: (state: SpotifyPlayback, canSeek: Bool)?
    private var latestCover: UIImage?
    private let hint = UILabel()
    private var loading: Task<Void, Never>?
    private var webCommand: Task<Void, Error>?
    private var lookup: Task<Void, Never>?
    private var requestedCredits: SpotifyTrackID?
    private var imageLoad: Task<Void, Never>?
    private var clock: Timer?
    private var track: SpotifyTrack?
    private var playback: SpotifyPlayback?
    private var isScrubbing = false
    private var position: TimeInterval = 0
    private var lastUpdate = ContinuousClock.now
    private var pendingStart: SpotifyClient.Command?

    init(keyboardHeight: CGFloat, client: SpotifyClient = .shared) {
        self.client = client
        super.init(keyboardHeight: keyboardHeight, provider: .spotify)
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
        nextCheck?.cancel()
        latestPlayer = nil
        latestCover = nil
        if client.previewID == nil { loading?.cancel() }
        imageLoad?.cancel()
        clock?.invalidate()
        clock = nil
        if let phone { client.detachPlayer(phone) }
        phone = nil
        requestedCredits = nil
    }

    @objc private func checkPlayback() {
        guard client.isConnected, !client.isConnecting, !isScrubbing, phone == nil else { return }
        nextCheck?.cancel()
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
                self?.showError(error)
            }
        }
    }

    func receive(_ event: SpotifyPhonePlayer.Event) {
        switch event {
        case let .state(state, canSeek):
            showNowPlaying(state, canSeek: canSeek)
        case let .artwork(id, image):
            if latestPlayer?.state.track?.id == id { latestCover = image }
            if track?.id == id { showArtwork(image) }
        case .unavailable:
            phone = nil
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
        connectedLabel.text = "Connected"
        connectedLabel.textColor = .white.withAlphaComponent(0.9)
        connectedLabel.font = .preferredFont(forTextStyle: .caption1)
        connectedLabel.adjustsFontForContentSizeCategory = true
        connectedLabel.accessibilityLabel = "Spotify connected"
        let account = UIStackView(arrangedSubviews: [heading, connectedLabel])
        account.axis = .vertical
        header.addArrangedSubview(account)
        options.configuration?.image = UIImage(systemName: "ellipsis")
        options.configuration?.baseForegroundColor = .white
        options.configuration?.contentInsets = .zero
        options.accessibilityLabel = "Spotify options"
        options.showsMenuAsPrimaryAction = true
        header.addArrangedSubview(options)
        options.widthAnchor.constraint(equalToConstant: 44).isActive = true
        options.heightAnchor.constraint(equalToConstant: 44).isActive = true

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
        let pinned = MusicProvider.pastedLink
        var items: [UIMenuElement] = []
        if pinned || client.isConnected {
            let title = pinned ? "Use Now Playing" : "Refresh Now Playing"
            items.append(UIAction(title: title, image: UIImage(systemName: "waveform")) { [weak self] _ in
                self?.useNowPlaying()
            })
        }
        // Access the pasteboard only when the user explicitly picks Paste.
        items.append(UIAction(title: "Paste Song Link", image: UIImage(systemName: "doc.on.clipboard"),
                              identifier: .paste) { [weak self] _ in
            self?.paste(itemProviders: UIPasteboard.general.itemProviders)
        })
        options.menu = UIMenu(children: items)
    }

    func useNowPlaying() {
        Haptics.play(.selection)
        if MusicProvider.pastedLink { unpinSong(keepSharing: true) }
        if let phone { phone.refreshState() }
        else if window != nil { checkPlayback() }
    }

    private func unpinSong(keepSharing: Bool) {
        lookup?.cancel()
        lookup = nil
        requestedCredits = nil
        pendingStart = nil
        if keepSharing, let song = latestPlayer?.state.track {
            MusicProvider.attach(song)
        } else {
            MusicProvider.clearAttachment()
        }
        display(latestPlayer?.state.track, playback: latestPlayer?.state, canSeek: latestPlayer?.canSeek ?? false)
        if let latestCover { showArtwork(latestCover) }
    }

    private func updateAccount() {
        updateOptions()
        connectedLabel.isHidden = !client.isConnected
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

    @objc private func selectTrack() {
        Haptics.play(.selection)
        setSync(toggle.isOn, animated: true)
        if toggle.isOn, let track {
            MusicProvider.attach(track, pasted: playback == nil)
        } else if MusicProvider.pastedLink {
            unpinSong(keepSharing: false)
        } else {
            MusicProvider.clearAttachment()
        }
        updateOptions()
    }

    override func paste(itemProviders: [NSItemProvider]) {
        guard let provider = itemProviders.first(where: {
            $0.canLoadObject(ofClass: NSURL.self) || $0.canLoadObject(ofClass: NSString.self)
        }) else {
            showError(SpotifyError.invalidLink)
            Haptics.play(.warning)
            return
        }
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
            showError(SpotifyError.invalidLink)
            Haptics.play(.warning)
            return
        }
        lookup?.cancel()
        requestedCredits = nil
        pendingStart = nil
        if let current = playback?.track, current.id == id {
            MusicProvider.attach(current, pasted: true)
            updateOptions()
            setSync(true, animated: true)
            return
        }
        // Keep the canonical link even if the user immediately closes the panel
        // or the preview service is offline.
        let link = SpotifyTrack(id: id, title: "Spotify track", artist: nil, artworkURL: nil)
        MusicProvider.attach(link, pasted: true)
        display(link)
        Haptics.play(.selection)
        // This lookup is independent of playback requests and keyboard lifetime.
        // Closing the editor immediately must still enrich the selected link.
        lookup = Task { [weak self, client] in
            let song = try? await client.preview(id)
            guard !Task.isCancelled else { return }
            self?.lookup = nil
            if let song { Self.updateSelection(with: song, panel: self) }
            self?.loadMissingCredits()
        }
    }

    private func loadMissingCredits() {
        guard lookup == nil, let track, track.artist == nil, let phone, phone.isConnected,
              requestedCredits != track.id else { return }
        requestedCredits = track.id
        phone.fetchCredits(for: track.id) { [weak self] title, artist in
            let credited = SpotifyTrack(id: track.id, title: title, artist: artist,
                                        artworkURL: track.artworkURL, durationMS: track.durationMS)
            Self.updateSelection(with: credited, panel: self)
        }
    }

    private static func updateSelection(with song: SpotifyTrack, panel: SpotifyMusicView?) {
        if let selected = MusicProvider.attachedSpotify, selected.id == song.id,
           MusicProvider.pastedLink, selected.artist == nil {
            MusicProvider.attach(song, pasted: true)
        }
        guard let panel, panel.track?.id == song.id, panel.playback == nil else { return }
        panel.display(song)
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

    private func showNowPlaying(_ state: SpotifyPlayback?, canSeek: Bool) {
        let song = state?.track
        if song?.id != latestPlayer?.state.track?.id { latestCover = nil }
        latestPlayer = state.map { ($0, canSeek) }
        if case let .start(id, _) = pendingStart, song?.id == id { pendingStart = nil }
        if pendingStart == nil { client.observePreview(state) }
        if let attached = MusicProvider.attachedSpotify {
            // A pasted link stays pinned. Only an explicitly enabled Now Playing
            // selection follows track changes while the panel is open.
            if MusicProvider.pastedLink && attached.id != song?.id {
                display(attached)
                loadMissingCredits()
                return
            }
            if let song {
                MusicProvider.attach(song, pasted: MusicProvider.pastedLink)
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
        toggle.isEnabled = song != nil
        setSync(song != nil && MusicProvider.attachedSpotify?.id == song?.id, animated: false)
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
            refresh()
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
        // A pasted song may not be the current song. Stage its start position
        // locally until Play so editing never moves another track's playhead.
        guard let playback else { return }
        if playback.is_playing { client.beginPreview(track.id, device: playback.device?.id) }
        refresh(.seek(Int((position * 1000).rounded())))
    }
}
