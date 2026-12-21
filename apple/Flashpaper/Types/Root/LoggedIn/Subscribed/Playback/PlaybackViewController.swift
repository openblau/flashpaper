// PlaybackViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import Contacts
import CoreLocation
import MapKit
import os
import UIKit

/// One viewing session. Only the visible tap and its preview need players and maps.
final class PlaybackNavigationController: UINavigationController {
    private var seen = Set<URL>()
    private var pending: [URL] = []
    private(set) var preview: PlaybackViewController?
    private(set) var isReturningToCamera = false
    private let exitEffect = FlashpaperCardDissolve()

    func returnToCamera(from stack: PlaybackCardStack) {
        guard !isReturningToCamera, !isBeingDismissed else { return }
        isReturningToCamera = true
        stack.prepareForDismissal()
        exitEffect.run(on: stack) { [weak self] in
            guard let self, !self.isBeingDismissed else { return }
            Current.presentViewContollersSubject.send(.camera)
        }
    }

    func enqueue(_ inbox: [URL]) {
        guard !isBeingDismissed, !isReturningToCamera else { return }
        // Inbox snapshots are newest first. Pop from the end so each new batch
        // follows everything already queued, even if a late file has an older date.
        let arrivals = inbox.filter {
            !seen.contains($0) && FileManager.default.fileExists(atPath: $0.path) && seen.insert($0).inserted
        }
        guard !arrivals.isEmpty else { return }
        pending.insert(contentsOf: arrivals, at: 0)
        if topViewController == nil {
            guard let first = takeNext() else { return }
            preview = takeNext()
            setViewControllers([first], animated: false)
        } else if preview == nil {
            preview = takeNext()
            (topViewController as? PlaybackViewController)?.updatePreview()
        }
    }

    private func takeNext() -> PlaybackViewController? {
        while let url = pending.popLast() {
            if FileManager.default.fileExists(atPath: url.path) {
                return PlaybackViewController(messageURL: url)
            }
        }
        return nil
    }

    func advance() -> Bool {
        guard !isReturningToCamera, let next = preview else { return false }
        preview = takeNext()
        setViewControllers([next], animated: false)
        return true
    }
}

final class PlaybackViewController: UIViewController {
    enum Source { case inbox, gallery }
    private let source: Source
    private let savedTaps: SavedTapStore
    private let mediaCapture: MediaCapture
    var messageURL: URL {
        switch mediaCapture {
        case let .movie(url), let .photo(url): url
        }
    }

    private var playbackMetadata: PlaybackMetadata?
    private var photoImageData: Data?
    var senderImage: UIImage? { playbackMetadata?.thumbnail }

    private lazy var backButton: UIButton = {
        if source == .gallery {
            return PlaybackControls.button(symbol: "xmark", label: "Back to Saved Taps")
        }
        let symbol = if case .photo = mediaCapture { "flame.fill" } else { "chevron.backward" }
        return PlaybackControls.button(symbol: symbol, label: "Back to camera")
    }()

    private let saveButton = PlaybackControls.button(symbol: "square.and.arrow.down", label: "Save to Photos")
    private let heartButton = PlaybackControls.button(symbol: "heart", label: "Favorite")
    private let locationView = PlaybackLocationView()
    private let currentSongView = CurrentSongView()
    private var song: PlaybackSong?

    private let senderLabel: UILabel = {
        let label = UILabel()
        label.translatesAutoresizingMaskIntoConstraints = false
        label.textAlignment = .center
        label.font = .preferredFont(forTextStyle: .headline)
        label.adjustsFontForContentSizeCategory = true
        label.lineBreakMode = .byTruncatingTail
        label.accessibilityTraits = .header
        label.floatLabel()
        return label
    }()

    private var isHearted = false {
        didSet {
            heartButton.configuration?.image = isHearted
                ? UIImage(systemName: "heart.fill")?.withTintColor(.systemPink, renderingMode: .alwaysOriginal)
                : UIImage(systemName: "heart")
            heartButton.accessibilityLabel = isHearted ? "Remove from Saved Taps" : "Favorite"
            heartButton.accessibilityHint = isHearted ? nil : "Adds to Saved Taps on this iPhone"
        }
    }

    private let card = UIView()
    private let cardStack = PlaybackCardStack()

    private lazy var playerView: UIImageView = {
        let v = UIImageView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.contentMode = .scaleAspectFill
        v.clipsToBounds = true
        v.backgroundColor = .black
        return v
    }()

    private lazy var mapOverlayView = MapViewOverlay()

    private lazy var mapViewContainer: UIImageView = {
        let v = UIImageView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isUserInteractionEnabled = true
        v.contentMode = .scaleAspectFill
        v.layer.magnificationFilter = .nearest
        v.backgroundColor = .secondarySystemBackground
        v.clipsToBounds = true
        return v
    }()

    private lazy var mapView: MKMapView = {
        let v = MKMapView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isZoomEnabled = false
        v.isScrollEnabled = false
        v.isRotateEnabled = false
        v.isPitchEnabled = false
        v.showsCompass = false
        v.showsScale = false
        v.showsBuildings = true
        v.showsUserLocation = true
        v.delegate = self
        return v
    }()

    var looper: PlayerLooper?
    var savePhotoLibraryAsset: @Sendable (PhotoLibraryAsset) async throws -> Bool = { try await $0.save() }
    private weak var pauseButton: UIButton?
    private var didDeleteAfterViewing = false

    // MARK: - Lifecycle

    init(messageURL: URL, source: Source = .inbox, savedTaps: SavedTapStore = .current) {
        self.source = source
        self.savedTaps = savedTaps
        if !["mov", "mp4"].contains(messageURL.pathExtension.lowercased()),
           let data = try? Data(contentsOf: messageURL), CKContainer.isImageData(data) {
            mediaCapture = .photo(messageURL)
            photoImageData = data
            playbackMetadata = data.playbackMetadata
        } else {
            mediaCapture = .movie(messageURL)
            playbackMetadata = nil
        }

        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
        card.backgroundColor = .systemBackground
        isHearted = savedTaps.contains(messageURL)

        switch mediaCapture {
        case let .photo(url):
            if let data = photoImageData ?? (try? Data(contentsOf: url)) {
                playerView.image = UIImage(data: data)
            }
            applyPlaybackMetadata(playbackMetadata)
        case let .movie(url):
            let movieLooper = PlayerLooper(videoURL: url, loopCount: 0)
            movieLooper.onPausedStateChange = { [weak self] paused in
                self?.syncPauseButton(paused: paused)
            }
            movieLooper.prepare()
            looper = movieLooper
            Task { [weak self] in
                let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
                let fallbackDate = (try? url.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? Date()
                let items = (try? await asset.load(.metadata)) ?? []
                let loaded = await items.loadPlaybackMetadata(fallbackDate: fallbackDate, movieURL: url)
                guard let self else { return }
                self.playbackMetadata = loaded
                self.applyPlaybackMetadata(loaded)

                // Show the first frame immediately so neither the active card nor the next card flashes black.
                if self.playerView.image == nil {
                    let generator = AVAssetImageGenerator(asset: asset)
                    generator.appliesPreferredTrackTransform = true
                    generator.maximumSize = CGSize(width: 1024, height: 1024)
                    if let frame = try? await generator.image(at: .zero) {
                        self.playerView.image = UIImage(cgImage: frame.image)
                    }
                }
                if loaded.author == "-", let name = await MovieSender.resolveMissingName(for: url) {
                    self.playbackMetadata?.author = name
                    self.updateSenderTitle(self.playbackMetadata)
                }
            }
        }

        bootstrap()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        guard source == .inbox else { return }
        cardStack.show(card, over: nil)
        updatePreview()
    }

    fileprivate func updatePreview() {
        guard isViewLoaded, let deck = navigationController as? PlaybackNavigationController,
              deck.topViewController === self, let next = deck.preview else { return }
        next.loadViewIfNeeded()
        cardStack.setPreview(next.card)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        looper?.updateFrame(playerView.bounds)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if case .movie = mediaCapture {
            looper?.start(in: playerView.layer)
        }
        refreshMapCamera()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)

        looper?.stop()

        let isClosing = isBeingDismissed || isMovingFromParent || (navigationController?.isBeingDismissed ?? false)
        if source == .inbox, isClosing {
            removeViewedTap()
            if playbackMetadata?.sharedLocation != nil {
                mapView.removeOverlays(mapView.overlays)
                mapView.removeAnnotations(mapView.annotations)
            }
        }
    }

    private func removeViewedTap() {
        guard source == .inbox, !didDeleteAfterViewing else { return }
        didDeleteAfterViewing = true
        InboxNotificationReconciler.shared.removeDeliveredTap(fileName: messageURL.lastPathComponent)
        try? FileManager.default.removeItem(at: messageURL)
        CKContainer.flashpaper.loadInbox()
    }

    // MARK: - Actions

    @objc func dismissAction() {
        guard !cardStack.isAdvancing else { return }
        if source == .gallery {
            Haptics.play(.cancel)
            dismiss(animated: true)
            return
        }
        guard let deck = navigationController as? PlaybackNavigationController,
              deck.topViewController === self, !deck.isBeingDismissed else { return }
        Haptics.play(.tap)
        looper?.isPaused = true
        deck.returnToCamera(from: cardStack)
        removeViewedTap()
    }

    private func advanceToNextTap() {
        guard let navigationController, navigationController.topViewController === self,
              !navigationController.isBeingDismissed else { return }
        removeViewedTap()
        if let deck = navigationController as? PlaybackNavigationController, deck.advance() { return }
        Current.presentViewContollersSubject.send(.camera)
    }

    private struct StagedPhotoLibraryExport: Sendable {
        let asset: PhotoLibraryAsset
        let temporaryURL: URL?

        func cleanUp() {
            if let temporaryURL {
                try? FileManager.default.removeItem(at: temporaryURL)
            }
        }
    }

    @objc func saveTapAction() {
        guard saveButton.isEnabled, !cardStack.isAdvancing, !didDeleteAfterViewing else { return }
        Haptics.play(.tap)
        saveButton.isEnabled = false
        // Secure an independent hard-linked/copied snapshot synchronously BEFORE spawning
        // async work so an immediate Back/Next tap cannot unlink the ephemeral inbox file (F030).
        let staged: StagedPhotoLibraryExport
        do {
            staged = try stagePhotoLibraryExport()
        } catch {
            AppLogger.photoLibrary.error("Failed staging received tap for Photos: \(error.localizedDescription, privacy: .public)")
            showSaveError(error.localizedDescription)
            return
        }
        let saveAsset = savePhotoLibraryAsset
        Task { [weak self] in
            defer { staged.cleanUp() }
            do {
                let saved = try await saveAsset(staged.asset)
                guard let self else { return }
                guard saved else {
                    self.showSaveError("Allow Flashpaper to add photos and videos in Settings, then try again.")
                    return
                }
                self.saveButton.configuration?.image = UIImage(systemName: "checkmark.circle.fill")?.withTintColor(.systemGreen, renderingMode: .alwaysOriginal)
                self.saveButton.accessibilityLabel = "Saved to Photos"
                Haptics.play(.success)
            } catch {
                AppLogger.photoLibrary.error("Failed saving received tap to Photos: \(error.localizedDescription, privacy: .public)")
                self?.showSaveError(error.localizedDescription)
            }
        }
    }

    private func showSaveError(_ message: String) {
        Haptics.play(.error)
        saveButton.isEnabled = true
        guard viewIfLoaded?.window != nil, !didDeleteAfterViewing, !cardStack.isAdvancing else { return }
        let alert = UIAlertController(title: "Couldn’t Save to Photos", message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in Haptics.play(.tap) })
        present(alert, animated: true)
    }

    private func stagePhotoLibraryExport() throws -> StagedPhotoLibraryExport {
        switch mediaCapture {
        case let .photo(url):
            let data = try photoImageData ?? Data(contentsOf: url)
            return StagedPhotoLibraryExport(
                asset: .photo(try data.removingLegacyPhotoMusic()),
                temporaryURL: nil
            )
        case let .movie(url):
            // Keep the video available to Photos if the user advances during the save,
            // preserving the source container extension and explicit UTType (.mp4 vs .mov) (F108, F030).
            let format = PhotoLibraryAsset.videoContainerFormat(for: url)
            let temporaryURL = URL.temporaryDirectory
                .appendingPathComponent(UUID().uuidString)
                .appendingPathExtension(format.pathExtension)
            do {
                try FileManager.default.linkItem(at: url, to: temporaryURL)
            } catch {
                try FileManager.default.copyItem(at: url, to: temporaryURL)
            }
            return StagedPhotoLibraryExport(
                asset: .video(temporaryURL, uniformTypeIdentifier: format.uniformTypeIdentifier),
                temporaryURL: temporaryURL
            )
        }
    }

    @objc func heartTapAction() {
        guard !cardStack.isAdvancing, !didDeleteAfterViewing else { return }
        if source == .gallery {
            Haptics.play(.warning)
            let alert = UIAlertController(title: "Remove from Saved Taps?",
                                          message: "This removes the copy in Flashpaper. Anything saved to Photos stays there.",
                                          preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel) { _ in Haptics.play(.cancel) })
            alert.addAction(UIAlertAction(title: "Remove", style: .destructive) { [weak self] _ in
                self?.setFavorite(false)
            })
            present(alert, animated: true)
        } else {
            setFavorite(!isHearted)
        }
    }

    private func setFavorite(_ favorite: Bool) {
        do {
            if favorite {
                try savedTaps.save(messageURL)
            } else {
                try savedTaps.remove(messageURL)
            }
            isHearted = favorite
            Haptics.play(favorite ? .success : .selection)
            if source == .gallery { dismiss(animated: true) }
        } catch {
            Haptics.play(.error)
            let alert = UIAlertController(title: favorite ? "Couldn’t Save Tap" : "Couldn’t Remove Tap",
                                          message: error.localizedDescription, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            present(alert, animated: true)
        }
    }

    @objc private func toggleMovie(_ button: UIButton) {
        guard let looper else { return }
        Haptics.play(.tap)
        let paused = looper.togglePlayback()
        syncPauseButton(paused: paused)
    }

    private func syncPauseButton(paused: Bool) {
        pauseButton?.isSelected = paused
        pauseButton?.accessibilityLabel = paused ? "Play video" : "Pause video"
    }

    @objc private func openSong() {
        guard !cardStack.isAdvancing, let url = song?.musicURL else { return }
        Haptics.play(.tap)
        UIApplication.shared.open(url) { opened in
            if !opened { Haptics.play(.error) }
        }
    }

    private func updateSenderTitle(_ metadata: PlaybackMetadata?) {
        title = [ProfileName.sender(metadata?.author), metadata?.group].compactMap { $0 }
            .filter { !$0.isEmpty && $0 != "-" }
            .joined(separator: " · ")

        senderLabel.text = title
    }

    private func applyPlaybackMetadata(_ metadata: PlaybackMetadata?) {
        updateSenderTitle(metadata)
        locationView.configure(playbackMetadata: metadata)
        if case .movie = mediaCapture, let metadata,
           let track = PlaybackSong(title: metadata.title, artist: metadata.artist, songID: metadata.songId) {
            song = track
            currentSongView.configure(image: metadata.coverArt, song: track)
        }

        guard source == .inbox else { return }
        guard let location = metadata?.sharedLocation else {
            mapViewContainer.image = MapViewOverlay.privacyMosaic
            return
        }

        configureSharedMap()
        let annotation = MKPointAnnotation()
        annotation.coordinate = location.coordinate
        annotation.title = metadata?.author
        mapView.addAnnotation(annotation)
        refreshMapCamera()
    }

    private func refreshMapCamera(animated requestedAnimation: Bool = true) {
        guard source == .inbox, let coordinate = playbackMetadata?.sharedLocation?.coordinate else { return }
        let animated = requestedAnimation && mapView.window != nil && !UIAccessibility.isReduceMotionEnabled
        let mapType: MKMapType = Current.mapSatelliteSubject.value ? .hybridFlyover : .mutedStandard
        if mapView.mapType != mapType { mapView.mapType = mapType }

        if Current.mapAnnotationsSubject.value == .all {
            mapView.showAnnotations(mapView.annotations, animated: animated)
            return
        }
        let camera = MKMapCamera(lookingAtCenter: coordinate, fromDistance: mapOverlayView.zoom.distance,
                                 pitch: mapOverlayView.pitch, heading: mapOverlayView.heading)
        mapView.setCamera(camera, animated: animated)
        if !animated { reflectMapCamera() }
    }

    func mapView(_: MKMapView, regionDidChangeAnimated animated: Bool) {
        if animated { reflectMapCamera() }
    }

    private func reflectMapCamera() {
        let camera = mapView.camera
        mapOverlayView.reflectCamera(distance: camera.centerCoordinateDistance, pitch: camera.pitch)
    }
}

extension PlaybackViewController: ViewBootstrappable {
    func configureButtonTargets() {
        backButton.addTarget(self, action: #selector(dismissAction), for: .touchUpInside)
        saveButton.addTarget(self, action: #selector(saveTapAction), for: .touchUpInside)
        heartButton.addTarget(self, action: #selector(heartTapAction), for: .touchUpInside)
        currentSongView.addTarget(self, action: #selector(openSong), for: .touchUpInside)
    }

    func configureViews() {
        if source == .gallery {
            card.frame = view.bounds
            card.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            view.addSubview(card)
            playerView.frame = card.bounds
            playerView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            playerView.translatesAutoresizingMaskIntoConstraints = true
            playerView.clipsToBounds = true
            card.addSubview(playerView)
            if case .movie = mediaCapture {
                let pause = UIButton(type: .custom)
                pause.frame = card.bounds
                pause.autoresizingMask = [.flexibleWidth, .flexibleHeight]
                pause.accessibilityLabel = "Pause video"
                pause.tintColor = .white.withAlphaComponent(0.9)
                pause.setImage(UIImage(systemName: "play.circle.fill", withConfiguration:
                    UIImage.SymbolConfiguration(pointSize: 58)), for: .selected)
                pause.addTarget(self, action: #selector(toggleMovie), for: .touchUpInside)
                pauseButton = pause
                card.addSubview(pause)
            }
        } else {
            configureInboxCard()
        }
        configurePlaybackControls()
    }

    private func configureInboxCard() {
        cardStack.onAdvance = { [weak self] in self?.advanceToNextTap() }
        backButton.accessibilityCustomActions = [
            UIAccessibilityCustomAction(name: "Next tap") { [weak self] _ in
                guard let self, !self.cardStack.isAdvancing else { return false }
                self.cardStack.advance()
                return true
            },
        ]
        cardStack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(cardStack)
        card.addSubview(playerView)
        card.addSubview(mapViewContainer)
        NSLayoutConstraint.activate([
            cardStack.topAnchor.constraint(equalTo: view.topAnchor),
            cardStack.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            cardStack.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            cardStack.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            playerView.topAnchor.constraint(equalTo: card.topAnchor),
            playerView.heightAnchor.constraint(equalTo: card.heightAnchor, multiplier: 0.66),
            playerView.leadingAnchor.constraint(equalTo: card.leadingAnchor),
            playerView.trailingAnchor.constraint(equalTo: card.trailingAnchor),
            mapViewContainer.topAnchor.constraint(equalTo: playerView.bottomAnchor),
            mapViewContainer.bottomAnchor.constraint(equalTo: card.bottomAnchor),
            mapViewContainer.leadingAnchor.constraint(equalTo: card.leadingAnchor),
            mapViewContainer.trailingAnchor.constraint(equalTo: card.trailingAnchor),
        ])

        cardStack.show(card, over: nil)
    }

    private func configureSharedMap() {
        mapViewContainer.addSubview(mapView)
        mapView.layoutMargins.bottom = PlaybackControls.size + 16
        mapView.topAnchor.constraint(equalTo: mapViewContainer.topAnchor).isActive = true
        mapView.bottomAnchor.constraint(equalTo: mapViewContainer.bottomAnchor).isActive = true
        mapView.leadingAnchor.constraint(equalTo: mapViewContainer.leadingAnchor).isActive = true
        mapView.trailingAnchor.constraint(equalTo: mapViewContainer.trailingAnchor).isActive = true

        mapOverlayView.onChange = { [weak self] animated in self?.refreshMapCamera(animated: animated) }
        mapViewContainer.addSubview(mapOverlayView)
        mapOverlayView.topAnchor.constraint(equalTo: mapViewContainer.topAnchor).isActive = true
        mapOverlayView.bottomAnchor.constraint(equalTo: mapViewContainer.bottomAnchor).isActive = true
        mapOverlayView.leadingAnchor.constraint(equalTo: mapViewContainer.leadingAnchor).isActive = true
        mapOverlayView.trailingAnchor.constraint(equalTo: mapViewContainer.trailingAnchor).isActive = true
    }

    private func configurePlaybackControls() {
        // Keep all controls on the moving card and align their centers to the same two columns.
        for control in [backButton, senderLabel, saveButton, currentSongView, heartButton, locationView] {
            card.addSubview(control)
        }
        if source == .inbox {
            let nextButton = PlaybackControls.button(symbol: "chevron.right", label: "Next tap")
            nextButton.addAction(UIAction { [weak self] _ in
                self?.cardStack.advance()
            }, for: .touchUpInside)
            card.addSubview(nextButton)
            NSLayoutConstraint.activate([
                nextButton.centerYAnchor.constraint(equalTo: backButton.centerYAnchor),
                nextButton.centerXAnchor.constraint(equalTo: heartButton.centerXAnchor),
            ])
        }
        let safe = card.safeAreaLayoutGuide
        let gap: CGFloat = 12
        let videoBottom = source == .inbox ? playerView.bottomAnchor : locationView.topAnchor
        NSLayoutConstraint.activate([
            backButton.topAnchor.constraint(equalTo: safe.topAnchor, constant: 4),
            backButton.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: PlaybackControls.margin),
            senderLabel.leadingAnchor.constraint(equalTo: backButton.trailingAnchor, constant: gap),
            senderLabel.centerXAnchor.constraint(equalTo: safe.centerXAnchor),
            senderLabel.centerYAnchor.constraint(equalTo: backButton.centerYAnchor),

            saveButton.centerXAnchor.constraint(equalTo: backButton.centerXAnchor),
            saveButton.bottomAnchor.constraint(equalTo: videoBottom, constant: -16),
            heartButton.trailingAnchor.constraint(equalTo: safe.trailingAnchor, constant: -PlaybackControls.margin),
            heartButton.bottomAnchor.constraint(equalTo: saveButton.bottomAnchor),
            currentSongView.leadingAnchor.constraint(equalTo: saveButton.trailingAnchor, constant: gap),
            currentSongView.trailingAnchor.constraint(equalTo: heartButton.leadingAnchor, constant: -gap),
            currentSongView.topAnchor.constraint(equalTo: saveButton.topAnchor),
            currentSongView.bottomAnchor.constraint(equalTo: saveButton.bottomAnchor),

            locationView.leadingAnchor.constraint(equalTo: saveButton.leadingAnchor),
            locationView.trailingAnchor.constraint(equalTo: heartButton.trailingAnchor),
            locationView.heightAnchor.constraint(equalToConstant: PlaybackControls.size),
            locationView.bottomAnchor.constraint(equalTo: safe.bottomAnchor, constant: -8),
        ])
    }
}
