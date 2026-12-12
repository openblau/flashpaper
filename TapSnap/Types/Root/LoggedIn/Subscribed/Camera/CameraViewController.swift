// CameraViewController.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import CloudKit
import Combine
import CoreLocation
import MediaPlayer
import os
import UIKit

/// Pure state machine coordinating the 3-second cancel window with asynchronous watermarking and encryption.
nonisolated struct PendingSendStateMachine<Payload> {
    private(set) var activeSendID: UUID?
    private(set) var readyPayload: Payload?
    private(set) var countdownElapsed = false

    var isCancellable: Bool {
        activeSendID != nil && !countdownElapsed
    }

    /// Starts a new capture send. Returns the new send ID and any prior ready payload that should be flushed immediately.
    mutating func beginCapture() -> (sendID: UUID, flushedPayload: Payload?) {
        let flushed = readyPayload
        let sendID = UUID()
        activeSendID = sendID
        readyPayload = nil
        countdownElapsed = false
        return (sendID, flushed)
    }

    /// Cancels the active send if one is in progress. Returns `true` if a send was cancelled.
    @discardableResult
    mutating func cancelActiveSend() -> Bool {
        guard activeSendID != nil else { return false }
        activeSendID = nil
        readyPayload = nil
        countdownElapsed = false
        return true
    }

    /// Registers an encrypted payload for `sendID`. Returns the payload to upload immediately if the cancel window already elapsed.
    mutating func markPayloadReady(_ payload: Payload, for sendID: UUID) -> Payload? {
        guard sendID == activeSendID else { return nil }
        if countdownElapsed {
            activeSendID = nil
            readyPayload = nil
            countdownElapsed = false
            return payload
        }
        readyPayload = payload
        return nil
    }

    /// Marks the 3-second cancel window complete for `sendID`. Returns the payload to upload immediately if already prepared.
    mutating func markCountdownElapsed(for sendID: UUID) -> Payload? {
        guard sendID == activeSendID else { return nil }
        countdownElapsed = true
        if let payload = readyPayload {
            activeSendID = nil
            readyPayload = nil
            countdownElapsed = false
            return payload
        }
        return nil
    }
}

final class CameraViewController: UIViewController {
    var cancellables = Set<AnyCancellable>()

    var sendCancellable: Bool = false {
        didSet {
            cancelSendButton.isHidden = !sendCancellable
            cancelBackground.isHidden = !sendCancellable
        }
    }

    var currentGroup: CKRecord?
    var activeCaptureSendID: UUID?
    var activeCaptureGroup: CKRecord?
    var activeCaptureWatermark: UIImage?
    var activeVideoMetadata: [AVMetadataItem] = []

    private var sendStateMachine = PendingSendStateMachine<OutgoingMessageBatch>()
    private var cancelCountdownTask: Task<Void, Never>?
    private var inboxSyncTask: Task<Void, Never>?
    private var statusToastTask: Task<Void, Never>?
    private var inboxMessageURLs: [URL]?

    // Photo & Video
    private let cameraSession = CameraSessionController()
    var backgroundRecordingID: UIBackgroundTaskIdentifier = .invalid
    var photoData: Data?
    var processedPhotoFileType: AVFileType?

    // Top left
    private lazy var menuButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "line.3.horizontal"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(showMenuAction))
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var clearButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "clear"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(clearEditingAction))
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var zoomInOutPan: UIPanGestureRecognizer = {
        let r = UIPanGestureRecognizer(target: self, action: #selector(zoomCameraAction(_:)))
        r.delegate = self
        return r
    }()

    // Top center
    private lazy var cancelSendButton: UIButton = {
        var config = UIButton.Configuration.filled()
        config.title = L10n.titleCancelSend
        config.image = UIImage(systemName: "xmark", withConfiguration: UIImage.SymbolConfiguration(scale: .small))
        config.imagePadding = 6
        config.baseBackgroundColor = .systemBlue
        config.baseForegroundColor = .white
        config.cornerStyle = .medium
        config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var outgoing = incoming
            outgoing.font = UIFont.preferredFont(forTextStyle: .headline)
            return outgoing
        }
        let b = UIButton(configuration: config)
        b.translatesAutoresizingMaskIntoConstraints = false
        b.addTarget(self, action: #selector(cancelSendAction), for: .touchUpInside)
        b.isHidden = true
        return b
    }()

    private lazy var cancelBackground: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.backgroundColor = UIColor.systemBlue.withAlphaComponent(0.3)
        v.isHidden = true
        return v
    }()

    // Top right
    private lazy var notificationButtonItem: UIBarButtonItem = {
        let item = UIBarButtonItem(title: nil, style: .prominent, target: self, action: #selector(showPlaybackAction))
        item.tintColor = .systemRed
        item.accessibilityLabel = "Unread taps"
        return item
    }()

    private lazy var statusToastLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.preferredFont(forTextStyle: .footnote)
        l.textColor = .white
        l.backgroundColor = UIColor.systemRed.withAlphaComponent(0.88)
        l.textAlignment = .center
        l.numberOfLines = 2
        l.layer.cornerRadius = 14
        l.clipsToBounds = true
        l.alpha = 0
        l.isUserInteractionEnabled = false
        return l
    }()

    lazy var previewView: CameraPreviewView = {
        CameraPreviewView(session: cameraSession.session)
    }()

    let contactPageControl = UIPageControl()

    private lazy var contactsCollectionView: ContactsCollectionView = {
        let cv = ContactsCollectionView()
        cv.delegate = self
        return cv
    }()

    private lazy var emptyPairButton: UIButton = {
        var config = UIButton.Configuration.tinted()
        config.title = "Tap Phones to Pair"
        config.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
        config.imagePadding = 8
        config.cornerStyle = .capsule
        config.baseBackgroundColor = .systemBlue
        config.baseForegroundColor = .white
        let b = UIButton(configuration: config)
        b.translatesAutoresizingMaskIntoConstraints = false
        b.isHidden = true
        b.addTarget(self, action: #selector(showProximityPairingAction), for: .touchUpInside)
        return b
    }()

    private lazy var menuViewController: UINavigationController = {
        UINavigationController(rootViewController: MenuViewController())
    }()

    private lazy var searchViewController: UINavigationController = {
        UINavigationController(rootViewController: SearchContactsViewController())
    }()

    private lazy var playbackViewController: UINavigationController = {
        let nc = UINavigationController(navigationBarClass: PassthroughNavigationBar.self, toolbarClass: nil)
        nc.modalPresentationStyle = .overCurrentContext
        nc.modalTransitionStyle = .crossDissolve
        nc.isToolbarHidden = false
        nc.interactivePopGestureRecognizer?.isEnabled = false
        nc.interactiveContentPopGestureRecognizer?.isEnabled = false
        return nc
    }()

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        navigationController?.navigationBar.layer.shadowColor = UIColor.black.cgColor
        navigationController?.navigationBar.layer.shadowOffset = .zero
        navigationController?.navigationBar.layer.shadowRadius = 3
        navigationController?.navigationBar.layer.shadowOpacity = 1

        view.backgroundColor = .systemBackground

        navigationItem.leftBarButtonItem = menuButton
        navigationItem.titleView = cancelSendButton

        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .notDetermined:
            cameraSession.suspend()
            let controller = cameraSession
            AVCaptureDevice.requestAccess(for: .video) { _ in
                controller.resume()
            }
        default:
            break
        }

        toolbarItems = [
            UIBarButtonItem(barButtonSystemItem: .flexibleSpace, target: nil, action: nil),
            UIBarButtonItem(customView: contactPageControl),
            UIBarButtonItem(barButtonSystemItem: .flexibleSpace, target: nil, action: nil),
        ]

        cameraSession.bootstrap()
        bootstrap()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        cameraSession.startRunningIfNeeded()
        startForegroundInboxSync()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        inboxSyncTask?.cancel()
        inboxSyncTask = nil
    }

    private func startForegroundInboxSync() {
        inboxSyncTask?.cancel()
        inboxSyncTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                if Current.reachability.reachabilitySubject.value != .offline {
                    await CKContainer.tapsnap.fetchUnreadMessages(silent: true)
                }
                try? await Task.sleep(for: .seconds(5))
                if self == nil { break }
            }
        }
    }

    private func showSendError(_ message: String, feedback: Haptics.Cue = .error) {
        Haptics.play(feedback)
        statusToastTask?.cancel()
        statusToastLabel.text = "  \(message)  "
        UIView.animate(withDuration: 0.2, delay: 0, options: [.beginFromCurrentState, .curveEaseOut]) {
            self.statusToastLabel.alpha = 1
        }
        statusToastTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(4))
            guard !Task.isCancelled, let self else { return }
            UIView.animate(withDuration: 0.25, delay: 0, options: [.beginFromCurrentState, .curveEaseOut]) {
                self.statusToastLabel.alpha = 0
            }
        }
    }

    // MARK: - Capture & Send Coordination

    func makePhotoSettings() -> AVCapturePhotoSettings {
        let settings: AVCapturePhotoSettings
        if AVCaptureSession.photoOutput.availablePhotoCodecTypes.contains(.hevc) {
            settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.hevc])
        } else {
            settings = AVCapturePhotoSettings()
        }
        settings.maxPhotoDimensions = AVCaptureSession.photoOutput.maxPhotoDimensions
        settings.photoQualityPrioritization = .speed
        if let firstPreviewPixelFormat = settings.availablePreviewPhotoPixelFormatTypes.first {
            settings.previewPhotoFormat = [
                kCVPixelBufferPixelFormatTypeKey as String: firstPreviewPixelFormat,
            ]
        }
        return settings
    }

    func startPendingSend() -> UUID {
        cancelCountdownTask?.cancel()
        let (sendID, flushedBatch) = sendStateMachine.beginCapture()
        activeCaptureSendID = sendID
        activeCaptureGroup = currentGroup
        activeCaptureWatermark = previewView.captureCurrentWatermarkImage()

        if let flushedBatch, !flushedBatch.records.isEmpty {
            Task { [weak self] in
                await self?.uploadBatch(flushedBatch)
            }
        }
        return sendID
    }

    func startCancelCountdown(for sendID: UUID) {
        sendCancellable = true
        cancelCountdownTask?.cancel()
        cancelCountdownTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(3))
            guard !Task.isCancelled, let self else { return }
            self.sendCancellable = false
            if let readyBatch = self.sendStateMachine.markCountdownElapsed(for: sendID) {
                await self.uploadBatch(readyBatch)
            }
        }
    }

    func handlePreparedMessages(_ result: SendPreparationResult, for sendID: UUID) {
        switch result {
        case let .ready(batch):
            if let readyBatch = sendStateMachine.markPayloadReady(batch, for: sendID) {
                Task { [weak self] in
                    await self?.uploadBatch(readyBatch)
                }
            } else if sendStateMachine.activeSendID != sendID {
                // Send was already cancelled before encryption finished; discard temp encrypted assets.
                CKContainer.tapsnap.cleanUpAssetFiles(for: batch.records)
            } else {
                Current.outboxRecordsSubject.send(batch.records)
            }

        case let .noOtherParticipants(groupName):
            cancelCountdownTask?.cancel()
            if sendStateMachine.activeSendID == sendID {
                sendStateMachine.cancelActiveSend()
                sendCancellable = false
            }
            showSendError("No other members in \"\(groupName)\" yet", feedback: .warning)

        case let .missingRecipientKeys(groupName, _):
            cancelCountdownTask?.cancel()
            if sendStateMachine.activeSendID == sendID {
                sendStateMachine.cancelActiveSend()
                sendCancellable = false
            }
            showSendError("Waiting for friend's key in \"\(groupName)\" — open TapSnap on their phone", feedback: .warning)

        case let .failed(message):
            cancelCountdownTask?.cancel()
            if sendStateMachine.activeSendID == sendID {
                sendStateMachine.cancelActiveSend()
                sendCancellable = false
            }
            showSendError("Send failed: \(message)")
        }
    }

    private func uploadBatch(_ batch: OutgoingMessageBatch) async {
        if !batch.records.isEmpty { Haptics.play(.send) }
        switch await CKContainer.tapsnap.sendMessages(batch) {
        case let .sent(count, _):
            guard count > 0 else { return }
            Haptics.play(count == batch.records.count ? .success : .warning)
        case let .failed(message):
            showSendError("Upload failed: \(message)")
        }
    }

    // MARK: - Actions

    @objc private func showPlaybackAction() {
        Haptics.play(.tap)
        Current.presentViewContollersSubject.value = .playback
    }

    @objc private func showMenuAction() {
        Haptics.play(.tap)
        Current.presentViewContollersSubject.value = .menu
        present(menuViewController, animated: true)
    }

    @objc private func clearEditingAction() {
        Haptics.play(.cancel)
        Current.editingSubject.value = .clear
    }

    @objc private func searchContactsAction() {
        Haptics.play(.tap)
        present(searchViewController, animated: true)
    }

    @objc private func showProximityPairingAction() {
        Haptics.play(.tap)
        let pairing = ProximityPairingViewController()
        let nav = UINavigationController(rootViewController: pairing)
        nav.modalPresentationStyle = .pageSheet
        present(nav, animated: true)
    }

    @objc private func zoomCameraAction(_ recognizer: UIPanGestureRecognizer) {
        switch recognizer.state {
        case .changed:
            let velocity = recognizer.velocity(in: previewView)
            Current.zoomVeloictySubject.send(velocity)
        default:
            break
        }
    }

    @objc private func cancelSendAction() {
        Current.mediaActionSubject.send(.cancelMediaStart)
    }

    func cleanUp(url: URL) {
        if backgroundRecordingID != .invalid {
            let taskID = backgroundRecordingID
            backgroundRecordingID = .invalid
            UIApplication.shared.endBackgroundTask(taskID)
        }

        guard FileManager.default.fileExists(atPath: url.path) else { return }
        do {
            try FileManager.default.removeItem(at: url)
        } catch {
            AppLogger.fileManager.error("Failed cleaning temporary file: \(error.localizedDescription, privacy: .public)")
        }
    }
}

// MARK: - UIGestureRecognizerDelegate

extension CameraViewController: UIGestureRecognizerDelegate {
    func gestureRecognizer(_: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith _: UIGestureRecognizer) -> Bool {
        true
    }
}

// MARK: - ViewBootstrappable

extension CameraViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(contactsCollectionView)
        contactsCollectionView.heightAnchor.constraint(equalTo: view.widthAnchor, multiplier: 0.5).isActive = true
        contactsCollectionView.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor).isActive = true
        contactsCollectionView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        contactsCollectionView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true

        view.addSubview(emptyPairButton)
        emptyPairButton.centerXAnchor.constraint(equalTo: contactsCollectionView.centerXAnchor).isActive = true
        emptyPairButton.centerYAnchor.constraint(equalTo: contactsCollectionView.centerYAnchor).isActive = true
        emptyPairButton.heightAnchor.constraint(equalToConstant: 44).isActive = true

        view.addSubview(previewView)
        previewView.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
        previewView.bottomAnchor.constraint(equalTo: contactsCollectionView.topAnchor).isActive = true
        previewView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        previewView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true

        view.addSubview(cancelBackground)
        cancelBackground.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
        cancelBackground.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12).isActive = true
        cancelBackground.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        cancelBackground.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true

        view.addSubview(statusToastLabel)
        statusToastLabel.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12).isActive = true
        statusToastLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        statusToastLabel.leadingAnchor.constraint(greaterThanOrEqualTo: view.leadingAnchor, constant: 24).isActive = true
        statusToastLabel.trailingAnchor.constraint(lessThanOrEqualTo: view.trailingAnchor, constant: -24).isActive = true
        statusToastLabel.heightAnchor.constraint(greaterThanOrEqualToConstant: 32).isActive = true

        cancelSendButton.heightAnchor.constraint(equalToConstant: 44).isActive = true
        cancelSendButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 160).isActive = true
    }

    func configureStreams() {
        Current.activeCameraSubject
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] position in
                guard let self else { return }
                let sessionController = self.cameraSession
                self.previewView.animateCameraFlip(to: position) {
                    await sessionController.setCamera(to: position)
                }
            }
            .store(in: &cancellables)

        Current.presentViewContollersSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] present in
                guard let self else { return }
                switch present {
                case .camera:
                    self.dismiss(animated: true) { [weak self] in
                        guard let self else { return }
                        self.playbackViewController.setViewControllers([], animated: false)
                        CKContainer.tapsnap.loadInbox()
                        self.cameraSession.enableBackgroundAudio()
                    }
                case .playback:
                    let urls = (self.inboxMessageURLs ?? []).filter { FileManager.default.fileExists(atPath: $0.path) }
                    guard !urls.isEmpty else {
                        Current.presentViewContollersSubject.send(.none)
                        CKContainer.tapsnap.loadInbox()
                        return
                    }
                    let controllers = urls.map { PlaybackViewController(messageURL: $0) }
                    self.playbackViewController.setViewControllers(controllers, animated: false)
                    self.present(self.playbackViewController, animated: true) { [weak self] in
                        self?.cameraSession.disableBackgroundAudio()
                    }
                case .none, .menu, .search:
                    break
                }
            }
            .store(in: &cancellables)

        Current.topLeftNavBarSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] leftNavBarItem in
                guard let self else { return }
                switch leftNavBarItem {
                case .none:
                    self.navigationItem.leftBarButtonItem = nil
                case .menu:
                    self.navigationItem.leftBarButtonItem = self.menuButton
                case .clear:
                    self.navigationItem.leftBarButtonItem = self.clearButton
                }
            }
            .store(in: &cancellables)

        Current.editingSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] editState in
                self?.zoomInOutPan.isEnabled = (editState == .none)
            }
            .store(in: &cancellables)

        Current.mediaActionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] action in
                guard let self else { return }
                switch action {
                case .none:
                    self.sendCancellable = false
                case .capturePhoto:
                    guard AVCaptureSession.photoOutput.connection(with: .video) != nil else {
                        Haptics.play(.error)
                        AppLogger.avFoundation.notice("No video camera connection available for photo capture")
                        return
                    }
                    let sendID = self.startPendingSend()
                    let settings = self.makePhotoSettings()
                    self.processedPhotoFileType = settings.processedFileType
                    AVCaptureSession.photoOutput.capturePhoto(with: settings, delegate: self)
                    Haptics.play(.shutter)
                    self.previewView.flash()
                    self.startCancelCountdown(for: sendID)
                case .captureVideoStart:
                    guard AVCaptureSession.movieFileOutput.connection(with: .video) != nil else {
                        Haptics.play(.error)
                        AppLogger.avFoundation.notice("No video camera connection available for video recording")
                        return
                    }
                    self.sendCancellable = false
                    _ = self.startPendingSend()

                    if Current.musicSyncSubject.value {
                        MPMusicPlayerController.systemMusicPlayer.prepareToPlay { _ in
                            MPMusicPlayerController.systemMusicPlayer.play()
                        }
                    }

                    self.backgroundRecordingID = UIApplication.shared.beginBackgroundTask { [weak self] in
                        guard let self, self.backgroundRecordingID != .invalid else { return }
                        UIApplication.shared.endBackgroundTask(self.backgroundRecordingID)
                        self.backgroundRecordingID = .invalid
                    }

                    if let movieConnection = AVCaptureSession.movieFileOutput.connection(with: .video) {
                        if movieConnection.isVideoRotationAngleSupported(90) {
                            movieConnection.videoRotationAngle = 90
                        }
                        if AVCaptureSession.movieFileOutput.availableVideoCodecTypes.contains(.hevc) {
                            AVCaptureSession.movieFileOutput.setOutputSettings(
                                [AVVideoCodecKey: AVVideoCodecType.hevc],
                                for: movieConnection
                            )
                        }
                    }

                    let videoMetadata = [AVMetadataItem].movieMetadata(group: self.activeCaptureGroup?[GroupKey.name] as? String)
                    self.activeVideoMetadata = videoMetadata
                    AVCaptureSession.movieFileOutput.metadata = videoMetadata
                    AVCaptureSession.movieFileOutput.startRecording(
                        to: URL.randomOutboxSaveURL(with: .mov),
                        recordingDelegate: self
                    )
                    Haptics.play(.recordingStarted)
                case .captureVideoEnd:
                    guard AVCaptureSession.movieFileOutput.isRecording else { return }
                    if Current.musicSyncSubject.value {
                        MPMusicPlayerController.systemMusicPlayer.stop()
                    }
                    AVCaptureSession.movieFileOutput.stopRecording()
                    Haptics.play(.recordingStopped)
                    self.previewView.flash()
                    if let sendID = self.activeCaptureSendID {
                        self.startCancelCountdown(for: sendID)
                    }
                case .cancelMediaStart:
                    self.cancelCountdownTask?.cancel()
                    if self.sendStateMachine.cancelActiveSend() { Haptics.play(.cancel) }
                    Current.outboxRecordsSubject.send(nil)
                    CKContainer.tapsnap.cleanUpEncryptedOutbox()
                    self.sendCancellable = false
                case .cancelMediaEnd:
                    self.sendCancellable = false
                }
            }
            .store(in: &cancellables)

        Current.zoomVeloictySubject
            .sink { [weak self] zoomVelocity in
                self?.cameraSession.zoom(with: Float(zoomVelocity.y))
            }
            .store(in: &cancellables)

        Current.cloudKitGroupsSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] groups in
                guard let self, let groups else { return }
                let items = groups.map { GroupValue(record: $0) }

                var snapshot = NSDiffableDataSourceSnapshot<GroupSection, GroupValue>()
                snapshot.appendSections([.ownedGroups])
                snapshot.appendItems(items, toSection: .ownedGroups)
                self.contactsCollectionView.diffableDataSource?.apply(snapshot, animatingDifferences: true)
                self.contactPageControl.numberOfPages = max(1, Int(ceil(Double(items.count) / 8.0)))
                self.emptyPairButton.isHidden = !items.isEmpty
            }
            .store(in: &cancellables)

        Current.cloudKitSelectedGroupSubject
            .sink { [weak self] currentGroup in
                self?.currentGroup = currentGroup
            }
            .store(in: &cancellables)

        Current.inboxURLsSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] inboxState in
                guard let self else { return }
                switch inboxState {
                case .idle:
                    break
                case .fetching:
                    guard self.navigationItem.rightBarButtonItem !== self.notificationButtonItem else { return }
                    let indicator = UIActivityIndicatorView(style: .medium)
                    indicator.startAnimating()
                    self.navigationItem.rightBarButtonItem = UIBarButtonItem(customView: indicator)
                case let .completedFetching(urls):
                    if let urls, !urls.isEmpty {
                        self.inboxMessageURLs = urls
                        self.notificationButtonItem.title = "\(urls.count)"
                        self.notificationButtonItem.accessibilityValue = "\(urls.count)"
                        self.navigationItem.rightBarButtonItem = self.notificationButtonItem
                    } else {
                        self.inboxMessageURLs = []
                        self.navigationItem.rightBarButtonItem = nil
                    }
                }
            }
            .store(in: &cancellables)

        Current.cleanupSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] cleanup in
                if case let .cleanUp(url) = cleanup {
                    self?.cleanUp(url: url)
                }
            }
            .store(in: &cancellables)

        Current.reachability
            .reachabilitySubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] status in
                switch status {
                case .offline:
                    self?.navigationItem.rightBarButtonItem = nil
                case .online, .unknown:
                    CKContainer.tapsnap.loadInbox()
                }
            }
            .store(in: &cancellables)
    }

    func configureGestureRecoginzers() {
        previewView.addGestureRecognizer(zoomInOutPan)
    }
}
