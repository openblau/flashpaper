// CameraViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import CoreLocation
import MediaPlayer
import os
import PencilKit
import UIKit

nonisolated struct CancelSendWindow: Equatable, Sendable {
    static let duration: Duration = .seconds(3)
    let sendID: UUID
    let deadline: ContinuousClock.Instant

    init(sendID: UUID, now: ContinuousClock.Instant = .now) {
        self.sendID = sendID
        deadline = now + Self.duration
    }

    func fractionRemaining(at now: ContinuousClock.Instant) -> Double {
        min(1, max(0, (deadline - now) / Self.duration))
    }
}

/// Each capture has its own deadline. Preparing another capture never releases an earlier one.
nonisolated struct PendingSendStateMachine<Payload> {
    private enum Stage {
        case countdown(CancelSendWindow, Payload?)
        case preparing
        case uploading
    }

    private var sends: [UUID: Stage] = [:]

    var latestWindow: CancelSendWindow? {
        sends.values.compactMap { stage -> CancelSendWindow? in
            guard case let .countdown(window, _) = stage else { return nil }
            return window
        }.max { $0.deadline < $1.deadline }
    }

    var isSending: Bool {
        sends.values.contains { stage in
            if case .countdown = stage { return false }
            return true
        }
    }

    func contains(_ id: UUID) -> Bool { sends[id] != nil }

    mutating func begin(_ window: CancelSendWindow) {
        sends[window.sendID] = .countdown(window, nil)
    }

    mutating func markPayloadReady(_ payload: Payload, for id: UUID) -> Payload? {
        switch sends[id] {
        case let .countdown(window, _):
            sends[id] = .countdown(window, payload)
            return nil
        case .preparing:
            sends[id] = .uploading
            return payload
        case .uploading, nil:
            return nil
        }
    }

    mutating func markCountdownElapsed(for id: UUID) -> Payload? {
        guard case let .countdown(_, payload) = sends[id] else { return nil }
        sends[id] = payload == nil ? .preparing : .uploading
        return payload
    }

    /// Return any unsent assets so cancellation only removes files for this capture.
    @discardableResult
    mutating func finish(_ id: UUID) -> Payload? {
        guard case let .countdown(_, payload) = sends.removeValue(forKey: id) else { return nil }
        return payload
    }
}

/// One native glass surface, with an arrival animation independent of navigation transitions.
final class UnreadTapsButton: UIButton {
    private static let notificationColor = UIColor.systemRed

    static func makeLoadingIndicator() -> UIActivityIndicatorView {
        let indicator = UIActivityIndicatorView(style: .medium)
        indicator.color = notificationColor
        indicator.startAnimating()
        return indicator
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        var config = UIButton.Configuration.prominentGlass()
        config.baseBackgroundColor = Self.notificationColor
        config.baseForegroundColor = .white
        config.cornerStyle = .capsule
        config.contentInsets = .init(top: 0, leading: 10, bottom: 0, trailing: 10)
        config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { attributes in
            var attributes = attributes
            attributes.font = .monospacedDigitSystemFont(ofSize: 17, weight: .semibold)
            return attributes
        }
        configuration = config
        accessibilityLabel = "Unread taps"
        translatesAutoresizingMaskIntoConstraints = false
    }

    override var intrinsicContentSize: CGSize {
        CGSize(width: max(44, super.intrinsicContentSize.width), height: 44)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func update(from previous: [URL], to urls: [URL], reduceMotion: Bool = UIAccessibility.isReduceMotionEnabled) {
        let count = String(urls.count)
        if configuration?.title != count {
            configuration?.title = count
            accessibilityValue = count
        }

        // A refresh can reorder files or replace a viewed tap without changing the count.
        let seen = Set(previous)
        guard urls.contains(where: { !seen.contains($0) }) else { return }
        if reduceMotion {
            let fade = CABasicAnimation(keyPath: "opacity")
            fade.fromValue = previous.isEmpty ? 0 : 0.65
            fade.toValue = 1
            fade.duration = 0.16
            layer.add(fade, forKey: "arrival")
            return
        }

        let pop = CAKeyframeAnimation(keyPath: "transform.scale")
        pop.values = [previous.isEmpty ? 0.48 : 0.94, 1.13, 0.98, 1]
        pop.keyTimes = [0, 0.43, 0.76, 1]
        pop.timingFunctions = [.init(name: .easeOut), .init(name: .easeInEaseOut), .init(name: .easeOut)]
        pop.duration = previous.isEmpty ? 0.36 : 0.3
        layer.add(pop, forKey: "arrival")
    }
}

final class CameraViewController: UIViewController {
    var cancellables = Set<AnyCancellable>()

    var currentGroup: CKRecord?
    var photoCaptures = [Int64: PhotoCapture]()
    private var recording: (sendID: UUID, syncMusic: Bool)?
    private let cancelProgressView = CancelSendProgressView(frame: .zero)
    private let sendProgressView = IndeterminateProgressView()
    private var sendStateMachine = PendingSendStateMachine<OutgoingMessageBatch>()
    private var inboxSyncTask: Task<Void, Never>?
    private var statusToastTask: Task<Void, Never>?
    private var inboxMessageURLs: [URL] = []

    // Photo & Video
    private let cameraSession = CameraSessionController()
    private var backgroundSends = [UUID: UIBackgroundTaskIdentifier]()

    isolated deinit {
        for task in backgroundSends.values { UIApplication.shared.endBackgroundTask(task) }
    }

    // Top left
    private lazy var menuButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "line.3.horizontal"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(showMenuAction))
        bbi.accessibilityLabel = "Menu"
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var clearButton: UIBarButtonItem = {
        let bbi = UIBarButtonItem(image: UIImage(systemName: "xmark"),
                                  style: .plain,
                                  target: self,
                                  action: #selector(clearEditingAction))
        bbi.accessibilityLabel = "Clear text and drawing"
        bbi.tintColor = .label
        return bbi
    }()

    private lazy var zoomInOutPan: UIPanGestureRecognizer = {
        let r = UIPanGestureRecognizer(target: self, action: #selector(zoomCameraAction(_:)))
        r.maximumNumberOfTouches = 1
        r.delegate = self
        return r
    }()

    private lazy var zoomPinch: UIPinchGestureRecognizer = {
        let r = UIPinchGestureRecognizer(target: self, action: #selector(pinchZoomCameraAction(_:)))
        r.delegate = self
        return r
    }()

    // Top center
    private lazy var cancelSendButton: UIButton = {
        var config = UIButton.Configuration.clearGlass()
        config.title = L10n.titleCancelSend
        config.image = UIImage(systemName: "xmark", withConfiguration: UIImage.SymbolConfiguration(scale: .small))
        config.imagePadding = 6
        config.baseForegroundColor = .white
        config.cornerStyle = .capsule
        config.titleLineBreakMode = .byTruncatingTail
        config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var outgoing = incoming
            outgoing.font = UIFont.preferredFont(forTextStyle: .headline)
            return outgoing
        }
        let b = UIButton(configuration: config)
        b.translatesAutoresizingMaskIntoConstraints = false
        b.accessibilityLabel = L10n.titleCancelSend
        b.accessibilityHint = "Cancels the most recent pending send."
        b.addTarget(self, action: #selector(cancelSendAction), for: .touchUpInside)
        b.isHidden = true
        return b
    }()

    // Top right
    private let unreadButton = UnreadTapsButton(frame: .zero)
    private lazy var notificationButtonItem: UIBarButtonItem = {
        unreadButton.addTarget(self, action: #selector(showPlaybackAction), for: .touchUpInside)
        // The bar sizes a direct UIButton to its title. A transparent stack
        // keeps the 44-point hit area and leaves the glass free to animate.
        let slot = UIStackView(arrangedSubviews: [unreadButton])
        slot.translatesAutoresizingMaskIntoConstraints = false
        slot.heightAnchor.constraint(equalToConstant: 44).isActive = true
        slot.widthAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        let item = UIBarButtonItem(customView: slot)
        item.hidesSharedBackground = true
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

    let contactPageControl: UIPageControl = {
        let control = UIPageControl()
        control.isHidden = true
        control.backgroundStyle = .automatic
        return control
    }()
    private let editorBar = CameraEditorBar(frame: .zero)
    private lazy var pageItem: UIBarButtonItem = {
        contactPageControl.addTarget(self, action: #selector(changeGroupPage), for: .valueChanged)
        let item = UIBarButtonItem(customView: contactPageControl)
        // Let the page control provide its own glass while scrubbing, without a second toolbar bezel.
        item.hidesSharedBackground = true
        return item
    }()

    private lazy var contactsCollectionView: ContactsCollectionView = {
        let cv = ContactsCollectionView()
        cv.delegate = self
        return cv
    }()

    private lazy var menuViewController: UINavigationController = {
        UINavigationController(rootViewController: MenuViewController())
    }()

    private lazy var searchViewController: UINavigationController = {
        UINavigationController(rootViewController: SearchContactsViewController())
    }()

    private weak var playbackViewController: PlaybackNavigationController?

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        pencilKitResponderState.activeToolPicker = nil
        pencilKitResponderState.toolPickerVisibility = .inactive
        if Current.editingSubject.value != .none {
            Current.editingSubject.value = .none
        }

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

        toolbarItems = [.flexibleSpace(), pageItem, .flexibleSpace()]

        cameraSession.attachPreviewLayer(previewView.previewLayer)
        previewView.onWindowChange = { [weak self] in
            self?.cameraSession.refreshOrientation()
        }
        cameraSession.bootstrap()
        bootstrap()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        cameraSession.refreshOrientation()
        cameraSession.startRunningIfNeeded()
        startForegroundInboxSync()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        guard playbackViewController == nil else { return }
        inboxSyncTask?.cancel()
        inboxSyncTask = nil
    }

    private func updatePageControlVisibility() {
        contactPageControl.isHidden = contactsCollectionView.isHidden || contactPageControl.numberOfPages == 0
    }

    @objc private func changeGroupPage() {
        let grid = contactsCollectionView
        guard grid.bounds.width > 0, contactPageControl.numberOfPages > 1 else { return }
        guard grid.isScrollEnabled else {
            contactPageControl.currentPage = Int((grid.contentOffset.x / grid.bounds.width).rounded())
            return
        }
        let x = CGFloat(contactPageControl.currentPage) * grid.bounds.width
        let animate = contactPageControl.interactionState != .continuous && !UIAccessibility.isReduceMotionEnabled
        grid.setContentOffset(CGPoint(x: x, y: grid.contentOffset.y), animated: animate)
        Haptics.play(.selection)
    }

    private func startForegroundInboxSync() {
        guard inboxSyncTask == nil else { return }
        inboxSyncTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                if Current.reachability.reachabilitySubject.value != .offline {
                    await CKContainer.flashpaper.fetchUnreadMessages(silent: true)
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
        if cameraSession.photoOutput.availablePhotoCodecTypes.contains(.hevc) {
            settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.hevc])
        } else {
            settings = AVCapturePhotoSettings()
        }
        settings.maxPhotoDimensions = cameraSession.photoOutput.maxPhotoDimensions
        settings.photoQualityPrioritization = .speed
        if let firstPreviewPixelFormat = settings.availablePreviewPhotoPixelFormatTypes.first {
            settings.previewPhotoFormat = [
                kCVPixelBufferPixelFormatTypeKey as String: firstPreviewPixelFormat,
            ]
        }
        return settings
    }

    // The temporary movie can be removed before the cancel window closes.
    // Keep background time tied to the send, including overlapping captures.
    private func beginBackgroundSend(_ id: UUID) {
        let task = UIApplication.shared.beginBackgroundTask(withName: "Send tap") { [weak self] in
            self?.endBackgroundSend(id)
        }
        if task != .invalid { backgroundSends[id] = task }
    }

    private func endBackgroundSend(_ id: UUID) {
        if let task = backgroundSends.removeValue(forKey: id) {
            UIApplication.shared.endBackgroundTask(task)
        }
    }

    private func finishSend(_ id: UUID) {
        if let unsent = sendStateMachine.finish(id) {
            CKContainer.flashpaper.cleanUpAssetFiles(for: unsent.records)
        }
        updateSendProgress()
        endBackgroundSend(id)
    }

    func startCancelCountdown(for sendID: UUID) {
        let window = CancelSendWindow(sendID: sendID)
        sendStateMachine.begin(window)
        updateSendProgress()
        Task { [weak self] in
            do { try await Task.sleep(until: window.deadline, clock: .continuous) }
            catch { return }
            guard let self, self.sendStateMachine.contains(sendID) else { return }
            let batch = self.sendStateMachine.markCountdownElapsed(for: sendID)
            self.updateSendProgress()
            if let batch { await self.uploadBatch(batch, for: sendID) }
        }
    }

    private func updateSendProgress() {
        let window = sendStateMachine.latestWindow
        cancelSendButton.isHidden = window == nil
        cancelProgressView.display(window)
        let sending = sendStateMachine.isSending
        if sending != sendProgressView.isAnimating {
            sendProgressView.isAnimating = sending
        }
    }

    func isSendPending(_ id: UUID) -> Bool {
        sendStateMachine.contains(id)
    }

    func handlePreparedMessages(_ result: SendPreparationResult, for sendID: UUID) {
        guard sendStateMachine.contains(sendID) else {
            if case let .ready(batch) = result { CKContainer.flashpaper.cleanUpAssetFiles(for: batch.records) }
            return
        }

        switch result {
        case let .ready(batch):
            if let ready = sendStateMachine.markPayloadReady(batch, for: sendID) {
                Task { await self.uploadBatch(ready, for: sendID) }
            }
            return
        case let .noOtherParticipants(groupName):
            showSendError("No other members in \"\(groupName)\" yet", feedback: .warning)
        case let .missingRecipientKeys(groupName, _):
            showSendError("Waiting for friend's key in \"\(groupName)\" — open Flashpaper on their phone", feedback: .warning)
        case let .failed(message):
            showSendError("Send failed: \(message)")
        }
        finishSend(sendID)
    }

    private func uploadBatch(_ batch: OutgoingMessageBatch, for sendID: UUID) async {
        defer { finishSend(sendID) }
        if !batch.records.isEmpty { Haptics.play(.send) }
        switch await CKContainer.flashpaper.sendMessages(batch) {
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
        if Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }
        Current.presentViewContollersSubject.value = .playback
    }

    @objc private func showMenuAction() {
        Haptics.play(.tap)
        if Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }
        Current.presentViewContollersSubject.value = .menu
        present(menuViewController, animated: true)
    }

    @objc private func clearEditingAction() {
        Haptics.play(.cancel)
        previewView.clearEdits()
    }

    @objc private func searchContactsAction() {
        Haptics.play(.tap)
        present(searchViewController, animated: true)
    }

    @objc private func zoomCameraAction(_ recognizer: UIPanGestureRecognizer) {
        switch recognizer.state {
        case .began:
            recognizer.setTranslation(.zero, in: previewView)
        case .changed:
            let translation = recognizer.translation(in: previewView)
            recognizer.setTranslation(.zero, in: previewView)
            if translation.y != 0 {
                Current.zoomCommandSubject.send(.verticalDrag(deltaY: translation.y))
            }
        default:
            break
        }
    }

    @objc private func pinchZoomCameraAction(_ recognizer: UIPinchGestureRecognizer) {
        switch recognizer.state {
        case .began:
            recognizer.scale = 1.0
        case .changed:
            let scaleDelta = recognizer.scale
            recognizer.scale = 1.0
            if scaleDelta > 0, scaleDelta != 1.0 {
                Current.zoomCommandSubject.send(.pinch(scaleDelta: scaleDelta))
            }
        default:
            break
        }
    }

    @objc private func cancelSendAction() {
        guard let countdown = sendStateMachine.latestWindow, countdown.deadline > .now else { return }
        finishSend(countdown.sendID)
        Haptics.play(.cancel)
    }

    func cleanUp(url: URL) {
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

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        if gestureRecognizer === zoomInOutPan || gestureRecognizer === zoomPinch {
            if let touchedView = touch.view, touchedView is UIControl {
                return false
            }
        }
        return true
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

        view.addSubview(previewView)
        previewView.topAnchor.constraint(equalTo: view.topAnchor).isActive = true
        previewView.bottomAnchor.constraint(equalTo: contactsCollectionView.topAnchor).isActive = true
        previewView.leadingAnchor.constraint(equalTo: view.leadingAnchor).isActive = true
        previewView.trailingAnchor.constraint(equalTo: view.trailingAnchor).isActive = true

        view.addSubview(editorBar)
        let aboveKeyboard = editorBar.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor, constant: -10)
        aboveKeyboard.priority = .defaultHigh
        NSLayoutConstraint.activate([
            editorBar.centerXAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerXAnchor),
            editorBar.heightAnchor.constraint(equalToConstant: 44),
            editorBar.widthAnchor.constraint(lessThanOrEqualToConstant: 460),
            editorBar.widthAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.widthAnchor, constant: -32),
            editorBar.topAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.topAnchor),
            editorBar.topAnchor.constraint(lessThanOrEqualTo: previewView.bottomAnchor, constant: 16),
            aboveKeyboard,
        ])
        let fillWidth = editorBar.widthAnchor.constraint(equalTo: view.safeAreaLayoutGuide.widthAnchor, constant: -32)
        fillWidth.priority = .defaultHigh
        fillWidth.isActive = true

        CameraProgressLayout.install(cancelProgressView, in: view)
        view.addSubview(sendProgressView)
        NSLayoutConstraint.activate([
            sendProgressView.bottomAnchor.constraint(equalTo: previewView.bottomAnchor),
            sendProgressView.leadingAnchor.constraint(equalTo: previewView.leadingAnchor),
            sendProgressView.trailingAnchor.constraint(equalTo: previewView.trailingAnchor),
            sendProgressView.heightAnchor.constraint(equalToConstant: 4),
        ])

        view.addSubview(statusToastLabel)
        statusToastLabel.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12).isActive = true
        statusToastLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor).isActive = true
        statusToastLabel.leadingAnchor.constraint(greaterThanOrEqualTo: view.leadingAnchor, constant: 24).isActive = true
        statusToastLabel.trailingAnchor.constraint(lessThanOrEqualTo: view.trailingAnchor, constant: -24).isActive = true
        statusToastLabel.heightAnchor.constraint(greaterThanOrEqualToConstant: 32).isActive = true

        cancelSendButton.heightAnchor.constraint(equalToConstant: 44).isActive = true
    }

    func configureStreams() {
        NotificationCenter.default.publisher(for: AVCaptureSession.wasInterruptedNotification, object: cameraSession.session)
            .merge(with: NotificationCenter.default.publisher(for: AVCaptureSession.runtimeErrorNotification, object: cameraSession.session))
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                guard self?.recording != nil else { return }
                Current.mediaActionSubject.send(.captureVideoEnd(at: CMClock.hostTimeClock.time))
            }
            .store(in: &cancellables)

        Current.activeCameraSubject
            .removeDuplicates()
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] position in
                guard let self else { return }
                let sessionController = self.cameraSession
                self.previewView.animateCameraFlip {
                    let actual = await sessionController.setCamera(to: position)
                    guard !Task.isCancelled, actual != position else { return }
                    Haptics.play(.warning)
                    if actual != .unspecified { Current.activeCameraSubject.send(actual) }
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
                    self.playbackViewController = nil
                    self.dismiss(animated: true) { [weak self] in
                        guard let self else { return }
                        CKContainer.flashpaper.loadInbox()
                        self.cameraSession.restoreMicrophone()
                    }
                case .playback:
                    let deck = PlaybackNavigationController(navigationBarClass: PassthroughNavigationBar.self, toolbarClass: nil)
                    deck.modalPresentationStyle = .overCurrentContext
                    deck.modalTransitionStyle = .crossDissolve
                    deck.isNavigationBarHidden = true
                    deck.isToolbarHidden = true
                    deck.interactivePopGestureRecognizer?.isEnabled = false
                    deck.interactiveContentPopGestureRecognizer?.isEnabled = false
                    deck.enqueue(self.inboxMessageURLs)
                    guard deck.topViewController != nil else {
                        Current.presentViewContollersSubject.send(.none)
                        CKContainer.flashpaper.loadInbox()
                        return
                    }
                    self.playbackViewController = deck
                    self.cameraSession.detachMicrophoneForPlayback()
                    self.present(deck, animated: true)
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
            .removeDuplicates()
            .sink { [weak self] editState in
                guard let self else { return }
                let allowCameraZoom = (editState == .none)
                self.zoomInOutPan.isEnabled = allowCameraZoom
                self.zoomPinch.isEnabled = allowCameraZoom
                self.editorBar.show(editState)
                self.contactsCollectionView.isHidden = editState != .none
                self.updatePageControlVisibility()
            }
            .store(in: &cancellables)

        Current.mediaActionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] action in
                guard let self else { return }
                switch action {
                case let .primeVideo(time):
                    self.cameraSession.primeRecording(at: time)
                case .none:
                    self.cameraSession.discardPrimedRecording()
                    self.contactsCollectionView.isScrollEnabled = true
                case .capturePhoto:
                    self.cameraSession.discardPrimedRecording()
                    guard self.cameraSession.photoOutput.connection(with: .video) != nil else {
                        Haptics.play(.error)
                        AppLogger.avFoundation.notice("No video camera connection available for photo capture")
                        return
                    }
                    let sendID = UUID()
                    self.beginBackgroundSend(sendID)
                    let settings = self.makePhotoSettings()
                    self.photoCaptures[settings.uniqueID] = PhotoCapture(
                        sendID: sendID, group: self.currentGroup, fileType: settings.processedFileType,
                        watermark: Current.currentWatermarkSubject.value ?? self.previewView.captureCurrentWatermarkImage()
                    )
                    self.cameraSession.photoOutput.capturePhoto(with: settings, delegate: self)
                    self.cameraSession.resetZoomToDefault(animated: !UIAccessibility.isReduceMotionEnabled)
                    Haptics.play(.shutter)
                    self.previewView.flash()
                    self.startCancelCountdown(for: sendID)
                case .captureVideoStart:
                    guard self.recording == nil else { return }
                    let sendID = UUID()
                    self.contactsCollectionView.isScrollEnabled = false

                    self.beginBackgroundSend(sendID)

                    let group = self.currentGroup
                    let metadata = MovieMetadataSnapshot.capture(group: group?[GroupKey.name] as? String)
                    let url = URL.randomOutboxSaveURL(with: .mov)
                    let watermark = Current.currentWatermarkSubject.value ?? self.previewView.captureCurrentWatermarkImage()
                    self.recording = (sendID, metadata.syncsAppleMusic)
                    let musicStartHostTime: CMTime?
                    if metadata.syncsAppleMusic {
                        // play() resumes the current queue. Anchor recording start right when music starts
                        // so preroll silence never desyncs video/mic from the overlaid song or creates a loop pause.
                        MPMusicPlayerController.systemMusicPlayer.play()
                        musicStartHostTime = CMClock.hostTimeClock.time
                    } else {
                        musicStartHostTime = nil
                    }
                    self.cameraSession.startRecording(url: url, metadata: metadata, startAtHostTime: musicStartHostTime) { [weak self] result in
                        guard let self else { return }
                        switch result {
                        case let .success(movie):
                            Task {
                                await self.finishRecording(movie, metadata: metadata, watermark: watermark,
                                                           group: group, sendID: sendID)
                            }
                        case let .failure(error):
                            AppLogger.avFoundation.error("Video recording failed: \(error.localizedDescription, privacy: .public)")
                            if self.recording?.sendID == sendID {
                                self.recording = nil
                                self.endBackgroundSend(sendID)
                                self.contactsCollectionView.isScrollEnabled = true
                                if metadata.syncsAppleMusic { MPMusicPlayerController.systemMusicPlayer.pause() }
                                SpotifyClient.shared.finishPreview()
                                Current.mediaActionSubject.send(.none)
                                self.showSendError("Couldn’t record video.")
                            } else {
                                self.handlePreparedMessages(.failed("Couldn’t record video."), for: sendID)
                            }
                            self.cleanUp(url: url)
                        }
                    }
                    Haptics.play(.recordingStarted)
                case let .captureVideoEnd(releasedAt):
                    self.contactsCollectionView.isScrollEnabled = true
                    guard let recording = self.recording else { return }
                    self.recording = nil
                    self.cameraSession.stopRecording(at: releasedAt)
                    SpotifyClient.shared.finishPreview()
                    if recording.syncMusic {
                        MPMusicPlayerController.systemMusicPlayer.pause()
                    }
                    self.cameraSession.resetZoomToDefault(animated: !UIAccessibility.isReduceMotionEnabled)
                    Haptics.play(.recordingStopped)
                    self.previewView.flash()
                    self.startCancelCountdown(for: recording.sendID)
                }
            }
            .store(in: &cancellables)

        Current.zoomCommandSubject
            .sink { [weak self] command in
                self?.cameraSession.handleZoomCommand(command)
            }
            .store(in: &cancellables)

        GroupInvitationInbox.shared.errorMessage
            .compactMap { $0 }
            .receive(on: DispatchQueue.main)
            .sink { [weak self] message in
                guard let self else { return }
                self.showSendError(message)
                GroupInvitationInbox.shared.errorMessage.send(nil)
            }
            .store(in: &cancellables)

        Current.cloudKitGroupsSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] groups in
                guard let self else { return }
                self.contactPageControl.numberOfPages = self.contactsCollectionView.showGroups(groups ?? [])
                self.updatePageControlVisibility()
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
                    let indicator = UnreadTapsButton.makeLoadingIndicator()
                    self.navigationItem.rightBarButtonItem = UIBarButtonItem(customView: indicator)
                case let .completedFetching(urls):
                    let previous = self.inboxMessageURLs
                    self.inboxMessageURLs = urls ?? []
                    guard let urls, !urls.isEmpty else {
                        self.navigationItem.rightBarButtonItem = nil
                        return
                    }
                    if self.navigationItem.rightBarButtonItem !== self.notificationButtonItem {
                        self.navigationItem.rightBarButtonItem = self.notificationButtonItem
                    }
                    self.playbackViewController?.enqueue(urls)
                    self.unreadButton.update(from: previous, to: urls)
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
                    CKContainer.flashpaper.loadInbox()
                }
            }
            .store(in: &cancellables)
    }

    func configureGestureRecoginzers() {
        previewView.addGestureRecognizer(zoomInOutPan)
        previewView.addGestureRecognizer(zoomPinch)
    }
}
