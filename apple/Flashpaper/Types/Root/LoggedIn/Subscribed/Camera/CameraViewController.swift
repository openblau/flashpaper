// CameraViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import CoreLocation
import MediaPlayer
import os
import PencilKit
import SwiftUI
import Synchronization
import UIKit

extension MovieMetadataSnapshot {
    @MainActor
    func startRecordingMusic(
        videoOnly: Bool,
        player: @autoclosure () -> any MusicPlaybackControlling,
        isolatedOutput: Bool = CameraAudio.hasIsolatedMonitoringOutput
    ) -> CMTime? {
        guard !videoOnly, syncsAppleMusic else { return nil }
        if music?.clip != nil && !isolatedOutput {
            // We have the clean internal asset to mix on export. Keep it off the
            // built-in speaker so speaker bleed doesn't double-track with the studio mix.
            let controller = player()
            if controller.playbackState == .playing { controller.pause() }
            return nil
        }
        player().play()
        // Omit the silent camera preroll while keeping the meter and video aligned.
        return CMClock.hostTimeClock.time
    }
}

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

struct CameraPresentationQueue {
    private(set) var pending: ShowViewController?

    mutating func request(_ request: ShowViewController) {
        switch request {
        case .menu, .search, .playback: pending = request
        case .none, .camera: pending = nil
        }
    }

    /// A repeated request for the controller already on screen is dropped, so
    /// it cannot replay after the user dismisses that controller.
    mutating func consume(ready: Bool, onScreen: ShowViewController? = nil) -> ShowViewController? {
        guard let pending else { return nil }
        guard pending != onScreen else {
            self.pending = nil
            return nil
        }
        guard ready else { return nil }
        self.pending = nil
        return pending
    }
}

/// Programmatic dismissals never reach `presentationControllerDidDismiss`.
/// Report every dismissal so a request queued meanwhile can be presented.
final class CameraSheetNavigationController: UINavigationController {
    var presentation: ShowViewController = .none
    var onDismiss: (() -> Void)?

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        guard isBeingDismissed || presentingViewController == nil else { return }
        onDismiss?()
    }
}

/// Keep the native glass stable while SwiftUI transitions the changing digits.
final class UnreadTapsButton: UIButton {
    private static let notificationColor = UIColor.systemRed
    private static let countFont = UIFont.monospacedDigitSystemFont(ofSize: 17, weight: .semibold)

    private final class Counter: ObservableObject {
        @Published var value = 0
    }

    private struct Digits: View {
        @ObservedObject var counter: Counter

        var body: some View {
            Text(verbatim: String(counter.value))
                .font(Font(UnreadTapsButton.countFont))
                .foregroundStyle(.white)
                .lineLimit(1)
                .contentTransition(.numericText(countsDown: false))
        }
    }

    private let counter = Counter()
    private lazy var digits = UIHostingConfiguration {
        Digits(counter: counter)
    }.margins(.all, 0).makeContentView()

    static func makeLoadingIndicator() -> UIActivityIndicatorView {
        let indicator = UIActivityIndicatorView(style: .medium)
        indicator.color = notificationColor
        indicator.isAccessibilityElement = true
        indicator.accessibilityLabel = "Downloading messages"
        indicator.isUserInteractionEnabled = false
        indicator.startAnimating()
        return indicator
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        var config = UIButton.Configuration.prominentGlass()
        config.baseBackgroundColor = Self.notificationColor
        config.cornerStyle = .capsule
        config.contentInsets = .zero
        configuration = config
        accessibilityLabel = "Unread taps"
        translatesAutoresizingMaskIntoConstraints = false

        digits.translatesAutoresizingMaskIntoConstraints = false
        digits.isUserInteractionEnabled = false
        digits.accessibilityElementsHidden = true
        digits.backgroundColor = .clear
        digits.clipsToBounds = true
        addSubview(digits)
        NSLayoutConstraint.activate([
            digits.leadingAnchor.constraint(equalTo: leadingAnchor),
            digits.trailingAnchor.constraint(equalTo: trailingAnchor),
            digits.centerYAnchor.constraint(equalTo: centerYAnchor),
            digits.heightAnchor.constraint(equalToConstant: ceil(Self.countFont.lineHeight) + 2),
        ])
    }

    override var intrinsicContentSize: CGSize {
        let width = (String(counter.value) as NSString).size(withAttributes: [.font: Self.countFont]).width
        return CGSize(width: max(44, ceil(width) + 20), height: 44)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func update(count: Int, reduceMotion: Bool = UIAccessibility.isReduceMotionEnabled) {
        let previous = counter.value
        guard previous != count else { return }
        accessibilityValue = String(count)
        let increase = count > previous && previous > 0
        if increase && !reduceMotion {
            withAnimation(.timingCurve(0.77, 0, 0.175, 1, duration: 0.25)) {
                counter.value = count
            }
        } else {
            counter.value = count
        }
        invalidateIntrinsicContentSize()

        if count == 0 {
            layer.removeAnimation(forKey: "arrival")
        } else if previous == 0 || (increase && reduceMotion) {
            let fade = CABasicAnimation(keyPath: "opacity")
            fade.fromValue = previous == 0 ? 0 : 0.55
            fade.toValue = 1
            fade.duration = 0.2
            fade.timingFunction = CAMediaTimingFunction(controlPoints: 0.23, 1, 0.32, 1)
            (previous == 0 ? layer : digits.layer).add(fade, forKey: "arrival")
        }
    }
}

/// Give AVFoundation time to resume before touching its connections. Only
/// attempt one automatic repair per activation, even if the camera stays busy.
enum CameraPreviewRecovery {
    static func check(after delay: Duration = .seconds(2),
                      needsRepair: () -> Bool,
                      repair: () -> Void,
                      showRetry: () -> Void) async {
        do {
            try await Task.sleep(for: delay)
            guard !Task.isCancelled, needsRepair() else { return }
            repair()
            try await Task.sleep(for: delay)
            guard !Task.isCancelled, needsRepair() else { return }
            showRetry()
        } catch { return }
    }
}

final class CameraViewController: UIViewController {
    var cancellables = Set<AnyCancellable>()

    var photoCaptures = [Int64: PhotoCapture]()
    let queuedPhotoCaptures = Mutex<[Int64: PhotoCaptureBox]>([:])
    var pendingPhotoSubmissions = 0
    var captureSendSteps = CaptureSendSteps.live
    private var recording: (sendID: UUID, syncMusic: Bool, monitorPlayer: AVAudioPlayer?)?
    private let cancelProgressView = CancelSendProgressView(frame: .zero)
    private let sendProgressView = IndeterminateProgressView()
    private var sendStateMachine = PendingSendStateMachine<OutgoingMessageBatch>()
    private var presentationQueue = CameraPresentationQueue()
    private var inboxSyncTask: Task<Void, Never>?
    private var previewCheck: Task<Void, Never>?
    private var retriedMediaServicesReset = false
    private var statusToastTask: Task<Void, Never>?
    private var inboxMessageURLs: [URL] = []

    // Photo & Video
    private let cameraSession = CameraSessionController()
    let captureFlight = CaptureFlight()
    private var backgroundSends = [UUID: UIBackgroundTaskIdentifier]()

    isolated deinit {
        inboxSyncTask?.cancel()
        previewCheck?.cancel()
        for task in backgroundSends.values { UIApplication.shared.endBackgroundTask(task) }
    }

    private lazy var retryCamera: UIButton = {
        var config = UIButton.Configuration.glass()
        config.title = "Try Camera Again"
        config.image = UIImage(systemName: "arrow.clockwise")
        config.imagePadding = 8
        let button = UIButton(configuration: config, primaryAction: UIAction { [weak self] _ in
            self?.resumeCamera(repairPreview: true)
        })
        button.translatesAutoresizingMaskIntoConstraints = false
        button.isHidden = true
        return button
    }()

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
    private lazy var cancelSendButton: CancelSendButton = {
        let button = CancelSendButton(frame: .zero)
        button.addTarget(self, action: #selector(cancelSendAction), for: .touchUpInside)
        return button
    }()

    // Top right
    private let unreadButton = UnreadTapsButton(frame: .zero)
    private let downloadIndicator = UnreadTapsButton.makeLoadingIndicator()
    private lazy var notificationButtonItem: UIBarButtonItem = {
        unreadButton.addTarget(self, action: #selector(showPlaybackAction), for: .touchUpInside)
        // The spinner and the badge share one position as downloads finish.
        let slot = UIStackView(arrangedSubviews: [unreadButton, downloadIndicator])
        slot.alignment = .center
        slot.translatesAutoresizingMaskIntoConstraints = false
        slot.heightAnchor.constraint(equalToConstant: 44).isActive = true
        slot.widthAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        let item = UIBarButtonItem(customView: slot)
        item.hidesSharedBackground = true
        return item
    }()

    private(set) lazy var statusToastLabel: UILabel = {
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
        let preview = CameraPreviewView(session: cameraSession.session)
        preview.cameraOverlay.onChooseAudioFile = { [weak self] in self?.chooseAudioFile() }
        return preview
    }()

    let contactPageControl: UIPageControl = {
        let control = UIPageControl()
        control.isHidden = true
        control.backgroundStyle = .automatic
        return control
    }()
    private let editorBar = CameraEditorBar { Current.editingSubject.send($0) }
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

    private lazy var menuViewController: UINavigationController = cameraSheet(MenuViewController(), as: .menu)

    private lazy var searchViewController: UINavigationController = cameraSheet(SearchContactsViewController(), as: .search)

    private func cameraSheet(_ root: UIViewController, as presentation: ShowViewController) -> UINavigationController {
        let sheet = CameraSheetNavigationController(rootViewController: root)
        sheet.presentation = presentation
        sheet.onDismiss = { [weak self] in
            DispatchQueue.main.async { self?.drainPendingPresentation() }
        }
        return sheet
    }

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
        previewView.sensorControls.sensorsButton.addAction(UIAction { [weak self] _ in
            guard let self, self.canDisplayCameraPresentation else { return }
            Haptics.play(.tap)
            let groups = GroupSensorsViewController(controls: previewView.sensorControls)
            let sheet = UINavigationController(rootViewController: groups)
            sheet.modalPresentationStyle = .pageSheet
            sheet.sheetPresentationController?.detents = [.medium(), .large()]
            sheet.sheetPresentationController?.prefersGrabberVisible = true
            present(sheet, animated: true)
            sheet.presentationController?.delegate = self
        }, for: .touchUpInside)
        previewView.onWindowChange = { [weak self] in
            self?.cameraSession.refreshOrientation()
        }
        let launchSound = FlashpaperLaunchSound.current
        cameraSession.bootstrap(includeMicrophone: launchSound == nil)
        launchSound?.onFinish = { [weak cameraSession] in cameraSession?.restoreMicrophone() }
        bootstrap()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        previewView.setSensorsActive(true)
        cameraSession.refreshOrientation()
        drainPendingPresentation()
        resumeCamera()
    }

    // Returning from Messages or an iCloud share need not trigger viewDidAppear.
    private func resumeCamera(repairPreview: Bool = false) {
        guard viewIfLoaded?.window?.windowScene?.activationState == .foregroundActive else { return }
        startForegroundInboxSync()
        guard playbackViewController == nil else { return }
        if repairPreview, !needsPreviewRepair { return }
        retryCamera.isHidden = true
        cameraSession.startRunningIfNeeded(repairPreview: repairPreview)
        previewCheck?.cancel()
        previewCheck = Task { [weak self] in
            await CameraPreviewRecovery.check {
                self?.needsPreviewRepair == true
            } repair: {
                guard !repairPreview else { return }
                AppLogger.avFoundation.notice("Camera preview did not resume, reconnecting video")
                self?.cameraSession.startRunningIfNeeded(repairPreview: true)
            } showRetry: {
                self?.retryCamera.isHidden = false
            }
        }
    }

    private var needsPreviewRepair: Bool {
        guard viewIfLoaded?.window?.windowScene?.activationState == .foregroundActive,
              playbackViewController == nil, recording == nil, photoCaptures.isEmpty, pendingPhotoSubmissions == 0,
              !previewView.isFlipBlurVisible, AVCaptureDevice.authorizationStatus(for: .video) == .authorized,
              let layer = previewView.previewLayer, !layer.isPreviewing else { return false }
        if case .primeVideo = Current.mediaActionSubject.value { return false }
        return true
    }

    private var canDisplayCameraPresentation: Bool {
        guard viewIfLoaded?.window != nil, presentedViewController == nil, !isBeingDismissed,
              transitionCoordinator == nil else { return false }
        guard let navigationController else { return true }
        return navigationController.visibleViewController === self && navigationController.presentedViewController == nil &&
            !navigationController.isBeingDismissed && navigationController.transitionCoordinator == nil
    }

    private var cameraPresentationOnScreen: ShowViewController? {
        if playbackViewController != nil { return .playback }
        guard let sheet = presentedViewController as? CameraSheetNavigationController, !sheet.isBeingDismissed else {
            return nil
        }
        return sheet.presentation
    }

    private func drainPendingPresentation() {
        guard let request = presentationQueue.consume(ready: canDisplayCameraPresentation,
                                                      onScreen: cameraPresentationOnScreen) else { return }
        switch request {
        case .menu:
            present(menuViewController, animated: true)
            menuViewController.presentationController?.delegate = self
        case .search:
            present(searchViewController, animated: true)
            searchViewController.presentationController?.delegate = self
        case .playback:
            let deck = PlaybackNavigationController(navigationBarClass: PassthroughNavigationBar.self, toolbarClass: nil)
            deck.modalPresentationStyle = .overCurrentContext
            deck.modalTransitionStyle = .crossDissolve
            deck.view.backgroundColor = .clear
            deck.isNavigationBarHidden = true
            deck.isToolbarHidden = true
            deck.interactivePopGestureRecognizer?.isEnabled = false
            deck.interactiveContentPopGestureRecognizer?.isEnabled = false
            deck.enqueue(inboxMessageURLs)
            guard deck.topViewController != nil else {
                Current.presentViewContollersSubject.send(.none)
                CKContainer.flashpaper.loadInbox()
                return
            }
            playbackViewController = deck
            cameraSession.detachMicrophoneForPlayback()
            present(deck, animated: true)
            deck.presentationController?.delegate = self
        case .none, .camera:
            break
        }
    }

    private func interruptCapture() {
        captureFlight.cancel()
        if recording != nil {
            Current.mediaActionSubject.send(.captureVideoEnd(at: CMClock.hostTimeClock.time))
        } else if case .primeVideo = Current.mediaActionSubject.value {
            Current.mediaActionSubject.send(.none)
        }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        previewCheck?.cancel()
        captureFlight.cancel()
        previewView.setSensorsActive(false)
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
        captureFlight.cancel()
        let x = CGFloat(contactPageControl.currentPage) * grid.bounds.width
        let animate = contactPageControl.interactionState != .continuous && !UIAccessibility.isReduceMotionEnabled
        grid.setContentOffset(CGPoint(x: x, y: grid.contentOffset.y), animated: animate)
        Haptics.play(.selection)
    }

    func updateInbox(_ state: InboxRequestState, downloading: Bool = false) {
        if case let .completedFetching(urls) = state {
            inboxMessageURLs = urls ?? []
            if !inboxMessageURLs.isEmpty { playbackViewController?.enqueue(inboxMessageURLs) }
            unreadButton.update(count: inboxMessageURLs.count)
        }

        let showSpinner = inboxMessageURLs.isEmpty && (state == .fetching || downloading)
        unreadButton.isHidden = inboxMessageURLs.isEmpty
        if showSpinner {
            downloadIndicator.startAnimating()
        } else {
            downloadIndicator.stopAnimating()
        }
        let item = showSpinner || !inboxMessageURLs.isEmpty ? notificationButtonItem : nil
        if navigationItem.rightBarButtonItem !== item { navigationItem.rightBarButtonItem = item }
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

    func showSendError(_ message: String, feedback: Haptics.Cue = .error) {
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
        captureFlight.cancel(id)
        if let unsent = sendStateMachine.finish(id) {
            CKContainer.flashpaper.cleanUpAssetFiles(for: unsent.records)
            unsent.autoSaveMedia?.cleanUp()
        }
        updateSendProgress()
        endBackgroundSend(id)
    }

    func animateCapture(_ still: CaptureStill, watermark: UIImage?, recipient: CKRecord.ID, sendID: UUID) {
        captureFlight.show(still, watermark: watermark, to: recipient, for: sendID,
                           from: previewView, in: contactsCollectionView)
    }

    func startCancelCountdown(for sendID: UUID) {
        captureFlight.begin(sendID)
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
        cancelSendButton.setVisible(window != nil)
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
            if case let .ready(batch) = result {
                CKContainer.flashpaper.cleanUpAssetFiles(for: batch.records)
                batch.autoSaveMedia?.cleanUp()
            }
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
        defer {
            batch.autoSaveMedia?.cleanUp()
            finishSend(sendID)
        }
        if !batch.records.isEmpty || batch.phonePayload != nil { Haptics.play(.send) }
        switch await captureSendSteps.sendMessages(batch) {
        case let .sent(count, _):
            guard count > 0 else { return }
            Haptics.play(.success)
            if let media = batch.autoSaveMedia {
                do {
                    try await captureSendSteps.saveAutoSavedMedia(media)
                } catch {
                    AppLogger.photoLibrary.error("Failed auto-saving media to Photos: \(error.localizedDescription, privacy: .public)")
                }
            }
        case let .partial(deliveredCount, expectedCount, _, message):
            Haptics.play(.warning)
            showSendError("Delivered to \(deliveredCount) of \(expectedCount) recipients. \(message)", feedback: .warning)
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
        presentationQueue.request(.playback)
        Current.presentViewContollersSubject.value = .playback
        drainPendingPresentation()
    }

    @objc private func showMenuAction() {
        Haptics.play(.tap)
        if Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }
        presentationQueue.request(.menu)
        Current.presentViewContollersSubject.value = .menu
        drainPendingPresentation()
    }

    @objc private func clearEditingAction() {
        Haptics.play(.cancel)
        previewView.clearEdits()
    }

    @objc private func searchContactsAction() {
        Haptics.play(.tap)
        presentationQueue.request(.search)
        Current.presentViewContollersSubject.value = .search
        drainPendingPresentation()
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

// MARK: - UIAdaptivePresentationControllerDelegate

extension CameraViewController: UIAdaptivePresentationControllerDelegate {
    func presentationControllerDidDismiss(_: UIPresentationController) {
        drainPendingPresentation()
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

        view.addSubview(retryCamera)
        retryCamera.centerXAnchor.constraint(equalTo: previewView.centerXAnchor).isActive = true
        retryCamera.centerYAnchor.constraint(equalTo: previewView.centerYAnchor).isActive = true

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
        CameraProgressLayout.installMicrophoneStatus(in: view, camera: cameraSession)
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
        previewView.previewLayer?.publisher(for: \.isPreviewing)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] previewing in
                if previewing { self?.retryCamera.isHidden = true }
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)
            .sink { [weak self] _ in
                self?.previewCheck?.cancel()
                self?.interruptCapture()
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
            .sink { [weak self] _ in
                self?.previewCheck?.cancel()
                self?.cameraSession.stopRunning()
                self?.inboxSyncTask?.cancel()
                self?.inboxSyncTask = nil
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)
            .merge(with: NotificationCenter.default.publisher(for: UIScene.didActivateNotification))
            .merge(with: NotificationCenter.default.publisher(for: AVCaptureSession.interruptionEndedNotification, object: cameraSession.session))
            .receive(on: DispatchQueue.main)
            .sink { [weak self] notification in
                guard let self else { return }
                if let scene = notification.object as? UIScene, scene !== self.viewIfLoaded?.window?.windowScene { return }
                self.retriedMediaServicesReset = false
                self.updateSendProgress()
                self.resumeCamera()
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: AVCaptureSession.wasInterruptedNotification, object: cameraSession.session)
            .merge(with: NotificationCenter.default.publisher(for: AVCaptureSession.runtimeErrorNotification, object: cameraSession.session))
            .receive(on: DispatchQueue.main)
            .sink { [weak self] note in
                guard let self else { return }
                self.interruptCapture()
                if note.name == AVCaptureSession.wasInterruptedNotification {
                    self.previewCheck?.cancel()
                    return
                }
                guard let error = note.userInfo?[AVCaptureSessionErrorKey] as? AVError else { return }
                AppLogger.avFoundation.error("Camera runtime error: \(error.code.rawValue, privacy: .public)")
                guard error.code == .mediaServicesWereReset, !self.retriedMediaServicesReset else { return }
                self.retriedMediaServicesReset = true
                self.resumeCamera()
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
                self.presentationQueue.request(present)
                switch present {
                case .camera:
                    // Back already dissolved the stack. A final swipe still uses UIKit's transition.
                    let animated = self.playbackViewController?.isReturningToCamera != true
                    self.playbackViewController = nil
                    self.dismiss(animated: animated) { [weak self] in
                        guard let self else { return }
                        CKContainer.flashpaper.loadInbox()
                        self.cameraSession.restoreMicrophone()
                        self.resumeCamera()
                        // A request made while the deck was leaving waits for this point.
                        self.drainPendingPresentation()
                    }
                case .none:
                    break
                case .menu, .search, .playback:
                    self.drainPendingPresentation()
                }
            }
            .store(in: &cancellables)

        Current.topLeftNavBarSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] item in
                guard let self else { return }
                self.navigationItem.leftBarButtonItem = switch item {
                case .none: nil
                case .menu: self.menuButton
                case .clear: self.clearButton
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
                if editState != .none { self.captureFlight.cancel() }
                self.contactsCollectionView.isHidden = editState != .none
                self.updatePageControlVisibility()
            }
            .store(in: &cancellables)

        // Tile actions are emitted synchronously on the main actor. Freeze the
        // exact recipient, sensor choices and ink before a second tile can fire.
        Current.mediaActionSubject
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
                    let sendID = UUID()
                    let group = Current.cloudKitSelectedGroupSubject.value
                    let capture = self.previewView.prepareCapture(for: group)
                    let pending = PhotoCaptureBox(PhotoCapture(
                        sendID: sendID, group: group, watermark: capture.watermark, sensors: capture.sensors
                    ))
                    let submitted = self.cameraSession.capturePhoto(
                        options: .camera,
                        delegate: self,
                        onAccepted: { [weak self] uniqueID in
                            self?.queuedPhotoCaptures.withLock { $0[uniqueID] = pending }
                            Task { @MainActor [weak self] in
                                self?.registerAcceptedPhoto(id: uniqueID)
                            }
                        },
                        onUnavailable: { [weak self] in
                            guard let self else { return }
                            self.pendingPhotoSubmissions = max(0, self.pendingPhotoSubmissions - 1)
                            self.handlePreparedMessages(.failed("Camera was busy. Try again."), for: sendID)
                        }
                    )
                    guard submitted else {
                        Haptics.play(.error)
                        AppLogger.avFoundation.notice("No active video camera connection available for photo capture")
                        return
                    }
                    self.pendingPhotoSubmissions += 1
                    self.beginBackgroundSend(sendID)
                    self.previewView.clearEdits()
                    self.cameraSession.resetZoomToDefault(animated: !UIAccessibility.isReduceMotionEnabled)
                    Haptics.play(.shutter)
                    self.previewView.flash()
                    self.startCancelCountdown(for: sendID)
                case .captureVideoStart:
                    guard self.recording == nil else { return }
                    self.captureFlight.cancel()
                    let sendID = UUID()
                    self.contactsCollectionView.isScrollEnabled = false

                    self.beginBackgroundSend(sendID)

                    let group = Current.cloudKitSelectedGroupSubject.value
                    let capture = self.previewView.prepareCapture(for: group)
                    let overlay = self.previewView.cameraOverlay
                    let soundtrackSelection = overlay.soundtrack
                    let metadata = MovieMetadataSnapshot.capture(group: group?[GroupKey.name] as? String,
                                                                 sensors: capture.sensors, soundtrack: soundtrackSelection?.clip)
                    overlay.soundtrack = nil
                    let url = URL.randomOutboxSaveURL(with: .mov)
                    let watermark = capture.watermark
                    let isolatedOutput = CameraAudio.hasIsolatedMonitoringOutput
                    var musicStartHostTime = metadata.startRecordingMusic(
                        videoOnly: self.cameraSession.isVideoOnly,
                        player: MPMusicPlayerController.systemMusicPlayer,
                        isolatedOutput: isolatedOutput
                    )
                    let syncMusic = musicStartHostTime != nil
                    var monitorPlayer: AVAudioPlayer?
                    if let soundtrackSelection {
                        // Monitor imported audio files only over isolated outputs (headphones/AirPods)
                        // so built-in speaker playback never bleeds back into the microphone.
                        soundtrackSelection.player.stop()
                        if !self.cameraSession.isVideoOnly && isolatedOutput {
                            soundtrackSelection.player.currentTime = soundtrackSelection.start
                            if soundtrackSelection.player.play() {
                                monitorPlayer = soundtrackSelection.player
                                musicStartHostTime = CMClock.hostTimeClock.time
                            }
                        }
                    }
                    self.recording = (sendID, syncMusic, monitorPlayer)
                    let expectedSilence = self.cameraSession.isVideoOnly
                    overlay.recordingProgressView.musicStartHostTime = musicStartHostTime
                    self.cameraSession.startRecording(
                        url: url, metadata: { metadata.items }, startAtHostTime: musicStartHostTime,
                        watermark: watermark?.cgImage,
                        onLastFrame: { [weak self, recipient = group?.recordID] frame in
                            guard let recipient else { return }
                            self?.animateCapture(.video(frame), watermark: watermark, recipient: recipient, sendID: sendID)
                        }
                    ) { [weak self] result in
                        guard let self else { return }
                        switch result {
                        case let .success(movie):
                            if movie.audioMode == .videoOnly, !expectedSilence, self.isSendPending(sendID) {
                                self.showSendError("Microphone unavailable. Recorded without sound.", feedback: .warning)
                            }
                            Task {
                                await self.finishRecording(movie, metadata: metadata, watermark: watermark,
                                                           group: group, sendID: sendID)
                            }
                        case let .failure(error):
                            AppLogger.avFoundation.error("Video recording failed: \(error.localizedDescription, privacy: .public)")
                            let reason = (error as? RecordingError)?.errorDescription.map { " " + $0 } ?? ""
                            if self.recording?.sendID == sendID {
                                self.recording?.monitorPlayer?.stop()
                                self.recording = nil
                                self.endBackgroundSend(sendID)
                                self.contactsCollectionView.isScrollEnabled = true
                                if syncMusic { MPMusicPlayerController.systemMusicPlayer.pause() }
                                SpotifyClient.shared.finishPreview()
                                Current.mediaActionSubject.send(.none)
                                self.showSendError("Couldn’t record video.\(reason)")
                            } else {
                                self.handlePreparedMessages(.failed("Couldn’t record video.\(reason)"), for: sendID)
                            }
                            self.cleanUp(url: url)
                        }
                    }
                    Haptics.play(.recordingStarted)
                case let .captureVideoEnd(releasedAt):
                    self.contactsCollectionView.isScrollEnabled = true
                    guard let recording = self.recording else { return }
                    self.recording = nil
                    recording.monitorPlayer?.stop()
                    self.cameraSession.stopRecording(at: releasedAt)
                    self.previewView.clearEdits()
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

        GroupInvitationInbox.errorMessage
            .compactMap { $0 }
            .receive(on: DispatchQueue.main)
            .sink { [weak self] message in
                guard let self else { return }
                self.showSendError(message)
                GroupInvitationInbox.errorMessage.send(nil)
            }
            .store(in: &cancellables)

        Current.loadingInitialGroups
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] loading in self?.contactsCollectionView.setLoading(loading) }
            .store(in: &cancellables)

        Current.cameraGroupsByPage
            .receive(on: DispatchQueue.main)
            .sink { [weak self] groups, _ in
                guard let self, let groups else { return }
                self.captureFlight.cancel()
                self.contactPageControl.numberOfPages = self.contactsCollectionView.showGroups(groups)
                self.updatePageControlVisibility()
            }
            .store(in: &cancellables)

        Current.inboxURLsSubject
            .removeDuplicates()
            .combineLatest(
                InboxNotificationReconciler.shared.$isDownloadingMedia,
                Current.isFetchingRemoteInboxSubject.removeDuplicates()
            )
            .receive(on: DispatchQueue.main)
            .sink { [weak self] state, downloading, fetchingRemote in
                self?.updateInbox(state, downloading: downloading || fetchingRemote)
            }
            .store(in: &cancellables)

        Current.reachability
            .reachabilitySubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] status in
                switch status {
                case .offline:
                    self?.updateInbox(.idle)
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
