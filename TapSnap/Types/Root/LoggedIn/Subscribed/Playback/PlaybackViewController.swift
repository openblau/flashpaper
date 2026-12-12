// PlaybackViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import CloudKit
import Combine
import Contacts
import CoreLocation
import MapKit
import os
import UIKit

final class PlaybackViewController: UIViewController {
    var cancellables = Set<AnyCancellable>()
    private let mediaCapture: MediaCapture
    private var playbackMetadata: PlaybackMetadata?
    private var photoImageData: Data?
    var senderImage: UIImage?

    private lazy var backButton: UIBarButtonItem = {
        let b = UIBarButtonItem(image: UIImage(systemName: "chevron.down"),
                                style: .plain,
                                target: self,
                                action: #selector(dismissAction))
        b.tintColor = .label
        return b
    }()

    private lazy var nextButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "forward.end"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(nextAction))
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var saveButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "square.and.arrow.down"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(saveTapAction))
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var heartButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "heart"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(heartTapAction))
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var currentSongView = CurrentSongView()

    private lazy var currentSongButton: UIBarButtonItem = {
        let item = UIBarButtonItem(customView: currentSongView)
        item.hidesSharedBackground = true
        return item
    }()

    private var songWidth: NSLayoutConstraint?

    var isHearted: Bool = false {
        didSet {
            if isHearted {
                heartButton.image = UIImage(systemName: "heart.fill")
                heartButton.tintColor = .systemPink
            } else {
                heartButton.image = UIImage(systemName: "heart")
                heartButton.tintColor = .label
            }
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

    private lazy var mapCamera = MKMapCamera()

    private lazy var mapViewContainer: UIImageView = {
        let v = UIImageView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isUserInteractionEnabled = true
        v.contentMode = .scaleAspectFill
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

    private lazy var mapOverlayView = MapViewOverlay()

    var looper: PlayerLooper?
    private var didDeleteAfterViewing = false

    // MARK: - Lifecycle

    init(messageURL: URL) {
        if let data = try? Data(contentsOf: messageURL), CKContainer.isImageData(data) {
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
        navigationController?.navigationBar.layer.shadowColor = UIColor.black.cgColor
        navigationController?.navigationBar.layer.shadowOffset = .zero
        navigationController?.navigationBar.layer.shadowRadius = 3
        navigationController?.navigationBar.layer.shadowOpacity = 1

        view.backgroundColor = .systemBackground

        switch mediaCapture {
        case let .photo(url):
            if let data = photoImageData ?? (try? Data(contentsOf: url)) {
                playerView.image = UIImage(data: data)
            }
            applyPlaybackMetadata(playbackMetadata)
        case let .movie(url):
            updateToolbar()
            looper = PlayerLooper(videoURL: url, loopCount: 0)
            Task { [weak self] in
                let asset = AVURLAsset(url: url)
                let fallbackDate = (try? url.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? Date()
                let items = (try? await asset.load(.metadata)) ?? []
                let loaded = await items.loadPlaybackMetadata(fallbackDate: fallbackDate)
                guard let self else { return }
                self.playbackMetadata = loaded
                self.applyPlaybackMetadata(loaded)
                self.refreshMapCamera(for: Current.mapDimensionSubject.value)

                // Show a still while the next video is behind the active card.
                if self.navigationController?.topViewController !== self {
                    let generator = AVAssetImageGenerator(asset: asset)
                    generator.appliesPreferredTrackTransform = true
                    generator.maximumSize = CGSize(width: 1024, height: 1024)
                    if let frame = try? await generator.image(at: .zero) {
                        self.playerView.image = UIImage(cgImage: frame.image)
                    }
                }
            }
        }

        bootstrap()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        let next = navigationController?.viewControllers.dropLast().last as? PlaybackViewController
        next?.loadViewIfNeeded()
        cardStack.show(card, over: next?.card)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        looper?.updateFrame(playerView.bounds)
        updateSongWidth()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if case .movie = mediaCapture {
            looper?.start(in: playerView.layer)
        }
        refreshMapCamera(for: Current.mapDimensionSubject.value)
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)

        looper?.stop()

        let isClosing = isBeingDismissed || isMovingFromParent || (navigationController?.isBeingDismissed ?? false)
        if isClosing {
            removeViewedTap()
            mapView.removeOverlays(mapView.overlays)
            mapView.removeAnnotations(mapView.annotations)
            cancellables.forEach { $0.cancel() }
        }
    }

    private func removeViewedTap() {
        guard !didDeleteAfterViewing else { return }
        didDeleteAfterViewing = true
        switch mediaCapture {
        case let .photo(url), let .movie(url):
            try? FileManager.default.removeItem(at: url)
        }
        CKContainer.tapsnap.loadInbox()
    }

    // MARK: - Actions

    @objc func dismissAction() {
        guard !cardStack.isAdvancing else { return }
        Haptics.play(.cancel)
        removeViewedTap()
        Current.presentViewContollersSubject.send(.camera)
    }

    @objc func nextAction() {
        cardStack.advance()
    }

    private func advanceToNextTap() {
        guard let navigationController, navigationController.topViewController === self,
              !navigationController.isBeingDismissed else { return }
        if navigationController.viewControllers.count > 1 {
            navigationController.popViewController(animated: false)
        } else {
            removeViewedTap()
            Current.presentViewContollersSubject.send(.camera)
        }
    }

    @objc func saveTapAction() {
        guard saveButton.isEnabled, !cardStack.isAdvancing else { return }
        Haptics.play(.tap)
        saveButton.isEnabled = false
        Task {
            do {
                guard try await saveToPhotos() else {
                    showSaveError("Allow Tapsnap to add photos and videos in Settings, then try again.")
                    return
                }
                saveButton.image = UIImage(systemName: "checkmark.circle.fill")?.withTintColor(.systemGreen, renderingMode: .alwaysOriginal)
                saveButton.accessibilityLabel = "Saved to Photos"
                Haptics.play(.success)
            } catch {
                AppLogger.photoLibrary.error("Failed saving received tap to Photos: \(error.localizedDescription, privacy: .public)")
                showSaveError(error.localizedDescription)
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

    private func saveToPhotos() async throws -> Bool {
        switch mediaCapture {
        case let .photo(url):
            let data = try photoImageData ?? Data(contentsOf: url)
            return try await PhotoLibraryAsset.photo(data).save()
        case let .movie(url):
            // Keep the video available to Photos if the user advances during the save.
            let temporaryURL = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
            try FileManager.default.linkItem(at: url, to: temporaryURL)
            defer { try? FileManager.default.removeItem(at: temporaryURL) }
            return try await PhotoLibraryAsset.video(temporaryURL).save()
        }
    }

    @objc func heartTapAction() {
        Haptics.play(.selection)
        isHearted.toggle()
    }

    private func updateSongWidth() {
        guard let songWidth else { return }
        // Leave room for both 48-point controls, the toolbar margins and a gap on either side.
        let available = view.safeAreaLayoutGuide.layoutFrame.width - 2 * (48 + 28 + 10)
        songWidth.constant = max(80, available)
    }

    private func updateToolbar() {
        guard let title = playbackMetadata?.title?.trimmingCharacters(in: .whitespacesAndNewlines),
              !title.isEmpty else {
            toolbarItems = [saveButton, .flexibleSpace(), heartButton]
            return
        }
        currentSongView.configure(image: playbackMetadata?.coverArt, artist: playbackMetadata?.artist, title: title)
        if songWidth == nil {
            songWidth = currentSongView.widthAnchor.constraint(equalToConstant: 0)
        }
        updateSongWidth()
        songWidth?.isActive = true
        toolbarItems = [saveButton, .flexibleSpace(), currentSongButton, .flexibleSpace(), heartButton]
    }

    private func applyPlaybackMetadata(_ metadata: PlaybackMetadata?) {
        senderImage = metadata?.thumbnail

        title = [metadata?.author, metadata?.group].compactMap { $0 }
            .filter { !$0.isEmpty && $0 != "-" }
            .joined(separator: " · ")

        updateToolbar()

        mapView.removeAnnotations(mapView.annotations.filter { !($0 is MKUserLocation) })
        if let theirCoordinate = metadata?.location?.coordinate {
            let annotation = MKPointAnnotation()
            annotation.coordinate = theirCoordinate
            annotation.title = metadata?.author
            mapView.addAnnotation(annotation)
        }

        mapOverlayView.configure(playbackMetadata: metadata)
    }

    private func refreshMapCamera(for dimension: MapDimension) {
        guard let coordinate = mapView.annotations
            .first(where: { !($0 is MKUserLocation) })?
            .coordinate ?? Current.currentLocationSubject.value?.coordinate else {
            return
        }

        mapCamera.centerCoordinate = coordinate

        switch dimension {
        case .two:
            mapView.mapType = .mutedStandard
            mapCamera.pitch = 0
            mapCamera.centerCoordinateDistance = 1000
            mapCamera.heading = 0
        case .three:
            mapView.mapType = .satelliteFlyover
            mapCamera.pitch = 45
            mapCamera.centerCoordinateDistance = 1000
            mapCamera.heading = 45
        }

        updateMapSnapshot()
    }

    private func updateMapSnapshot() {
        UIView.animate(withDuration: 0.5, animations: {
            self.mapView.camera = self.mapCamera
        }) { [weak self] completed in
            guard completed, let self else { return }
            let size = self.mapView.frame.size
            guard size.width > 0, size.height > 0 else { return }

            let options = MKMapSnapshotter.Options()
            options.camera = self.mapCamera
            options.scale = max(1.0, self.traitCollection.displayScale)
            options.size = size

            let snapshotter = MKMapSnapshotter(options: options)
            snapshotter.start { [weak self] snapshot, _ in
                self?.mapViewContainer.image = snapshot?.image
            }
        }
    }
}

extension PlaybackViewController: ViewBootstrappable {
    func configureViews() {
        navigationItem.leftBarButtonItem = backButton
        navigationItem.rightBarButtonItem = nextButton

        backButton.accessibilityLabel = "Close taps"
        nextButton.accessibilityLabel = "Next tap"
        saveButton.accessibilityLabel = "Save to Photos"
        heartButton.accessibilityLabel = "Favorite"

        cardStack.onAdvance = { [weak self] in self?.advanceToNextTap() }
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

        mapViewContainer.addSubview(mapView)
        mapView.topAnchor.constraint(equalTo: mapViewContainer.topAnchor).isActive = true
        mapView.bottomAnchor.constraint(equalTo: mapViewContainer.bottomAnchor).isActive = true
        mapView.leadingAnchor.constraint(equalTo: mapViewContainer.leadingAnchor).isActive = true
        mapView.trailingAnchor.constraint(equalTo: mapViewContainer.trailingAnchor).isActive = true

        mapViewContainer.addSubview(mapOverlayView)
        mapOverlayView.topAnchor.constraint(equalTo: mapViewContainer.topAnchor).isActive = true
        mapOverlayView.bottomAnchor.constraint(equalTo: mapViewContainer.bottomAnchor).isActive = true
        mapOverlayView.leadingAnchor.constraint(equalTo: mapViewContainer.leadingAnchor).isActive = true
        mapOverlayView.trailingAnchor.constraint(equalTo: mapViewContainer.trailingAnchor).isActive = true
    }

    func configureStreams() {
        Current.mapDimensionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] dimension in
                self?.refreshMapCamera(for: dimension)
            }
            .store(in: &cancellables)

        Current.mapAnnotationsSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] annotationsGroup in
                guard let self else { return }
                switch annotationsGroup {
                case .them:
                    self.refreshMapCamera(for: .two)
                case .all:
                    if !self.mapView.annotations.isEmpty {
                        self.mapView.showAnnotations(self.mapView.annotations, animated: true)
                    }
                }
            }
            .store(in: &cancellables)
    }
}
