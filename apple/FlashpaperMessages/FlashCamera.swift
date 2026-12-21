// FlashCamera.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import Combine
import Synchronization
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

nonisolated struct RecordingModeTransition {
    private var pending = false

    mutating func request(isRecording: Bool) -> Bool {
        guard !isRecording else {
            pending = true
            return false
        }
        return true
    }

    mutating func recordingResolved() -> Bool {
        defer { pending = false }
        return pending
    }

    mutating func cancel() { pending = false }
}

private final class FlashShutter: UIButton {
    private let ring = CAShapeLayer()
    private let centerMark = CAShapeLayer()
    private let instruction = UILabel()

    var expanded = false { didSet { setNeedsLayout() } }
    var recording = false {
        didSet {
            accessibilityLabel = recording ? "Stop recording" : "Take a photo"
            setNeedsLayout()
        }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isAccessibilityElement = true
        layer.cornerCurve = .continuous
        ring.strokeColor = UIColor.white.cgColor
        ring.fillColor = nil
        ring.lineWidth = 4
        layer.addSublayer(ring)
        layer.addSublayer(centerMark)
        instruction.font = UIFontMetrics(forTextStyle: .subheadline).scaledFont(for: .systemFont(ofSize: 15, weight: .semibold))
        instruction.textAlignment = .center
        instruction.textColor = .secondaryLabel
        instruction.adjustsFontSizeToFitWidth = true
        addSubview(instruction)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override var isHighlighted: Bool { didSet { setNeedsLayout() } }

    override func layoutSubviews() {
        super.layoutSubviews()
        let region = bounds.inset(by: safeAreaInsets)
        let showLabel = expanded && region.height >= 170
        let diameter = expanded ? min(116, region.height * 0.46, region.width * 0.36) : bounds.width
        let center = CGPoint(x: region.midX, y: region.midY - (showLabel ? 18 : 0))
        backgroundColor = expanded ? (isHighlighted ? .tertiarySystemBackground : .secondarySystemBackground) : .clear
        layer.cornerRadius = expanded ? 34 : 0
        let circle = CGRect(x: center.x - diameter / 2, y: center.y - diameter / 2, width: diameter, height: diameter)
        let size = recording ? diameter * 0.39 : diameter * (expanded ? 0.81 : 1) * (isHighlighted ? 0.9 : 1)
        let mark = CGRect(x: center.x - size / 2, y: center.y - size / 2, width: size, height: size)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        ring.path = UIBezierPath(ovalIn: circle.insetBy(dx: 2, dy: 2)).cgPath
        centerMark.path = recording ? UIBezierPath(roundedRect: mark, cornerRadius: size * 0.24).cgPath
                                    : UIBezierPath(ovalIn: mark).cgPath
        centerMark.fillColor = expanded || recording ? UIColor.systemRed.cgColor : UIColor.white.cgColor
        CATransaction.commit()
        instruction.isHidden = !showLabel
        instruction.text = recording ? "Release to finish" : "Tap for photo · Hold for video"
        instruction.frame = CGRect(x: region.minX + 16, y: circle.maxY + 12,
                                   width: max(0, region.width - 32), height: 26)
    }

    override func accessibilityActivate() -> Bool {
        sendActions(for: .touchDown)
        sendActions(for: .touchUpInside)
        return true
    }
}

/// This view owns one capture session, independent of the containing app's
/// account, group, location, music player and autosave settings.
final class FlashCamera: UIView, AVCapturePhotoCaptureDelegate {
    var onCapture: ((FlashMedia) -> Void)?
    var onToggleSize: (() -> Void)?
    var onError: ((String) -> Void)?
    let editor = FlashEditor(frame: .zero)

    private let camera: CameraSessionController
    private let preview = AVCaptureVideoPreviewLayer()
    private let fade = CAGradientLayer()
    private let shutter = FlashShutter(type: .custom)
    private let zoomDrag = UIPanGestureRecognizer()
    private let resize = UIButton(type: .custom)
    private let progress = RecordingMeter()
    private let welcome = UIStackView()
    private let welcomePanel = UIView()
    private let welcomeTitle = UILabel()
    private let explanation = UILabel()
    private let enable = UIButton(configuration: .prominentGlass())
    private var previewObservation: AnyCancellable?
    private var retryDelay: Task<Void, Never>?
    private(set) var configured = false
    private var generation: UUID?
    var isStarted: Bool { generation != nil }
    // Messages can change camera and microphone permissions while the extension stays loaded.
    var videoAuthorization: () -> AVAuthorizationStatus = { AVCaptureDevice.authorizationStatus(for: .video) }
    var audioAuthorization: () -> AVAuthorizationStatus = { AVCaptureDevice.authorizationStatus(for: .audio) }
    var hasVideoDevice: () -> Bool = { AVCaptureDevice.default(for: .video) != nil }
    var requestAccess: () async -> Bool = {
        let authorized = await AVCaptureDevice.requestAccess(for: .video)
        if authorized && AVCaptureDevice.authorizationStatus(for: .audio) == .notDetermined {
            _ = await AVCaptureDevice.requestAccess(for: .audio)
        }
        return authorized
    }
    private var delay: Task<Void, Never>?
    private var modeTransition = RecordingModeTransition()
    private let processedPhotos = Mutex<Set<Int64>>([])
    private let activePhotoID = Mutex<Int64?>(nil)
    private var photoPending = false {
        didSet { editor.isUserInteractionEnabled = !pressed && photoID == nil && !photoPending }
    }
    var photoID: Int64? {
        didSet { editor.isUserInteractionEnabled = photoID == nil && !pressed && !photoPending }
    }
    private var ready = false
    private var recording = false {
        didSet {
            editor.recording = recording
            shutter.recording = recording
        }
    }
    private var pressed = false {
        didSet { editor.isUserInteractionEnabled = !pressed && photoID == nil && !photoPending }
    }

    init(camera: CameraSessionController = CameraSessionController()) {
        self.camera = camera
        super.init(frame: .zero)
        overrideUserInterfaceStyle = .dark
        backgroundColor = .black
        preview.videoGravity = .resizeAspectFill
        preview.masksToBounds = true
        layer.addSublayer(preview)
        fade.colors = [UIColor.clear.cgColor, UIColor.black.withAlphaComponent(0.4).cgColor]
        layer.addSublayer(fade)
        CameraProgressLayout.install(progress, in: self)
        welcomePanel.layer.cornerCurve = .continuous
        welcomePanel.addSubview(welcome)
        for item in [welcomePanel, shutter, resize] as [UIView] { addSubview(item) }
        addSubview(editor)
        CameraProgressLayout.installMicrophoneStatus(in: self, camera: camera)
        let bar = editor.bar
        addSubview(bar)
        let barWidth = bar.widthAnchor.constraint(equalTo: safeAreaLayoutGuide.widthAnchor, constant: -32)
        barWidth.priority = .defaultHigh
        NSLayoutConstraint.activate([
            bar.bottomAnchor.constraint(equalTo: keyboardLayoutGuide.topAnchor, constant: -10),
            bar.centerXAnchor.constraint(equalTo: safeAreaLayoutGuide.centerXAnchor),
            bar.widthAnchor.constraint(lessThanOrEqualToConstant: 460),
            bar.heightAnchor.constraint(equalToConstant: 44),
            barWidth
        ])
        editor.onEditing = { [weak self] editing in
            guard let self else { return }
            shutter.isHidden = editing || !ready
            resize.isHidden = editing || !ready
            welcomePanel.isHidden = editing || ready
            setNeedsLayout()
        }
        resize.floatButton()
        setExpanded(false)
        resize.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            Haptics.play(.tap)
            if self.modeTransition.request(isRecording: self.recording) {
                self.onToggleSize?()
            } else {
                self.endMovie()
            }
        }, for: .touchUpInside)
        NSLayoutConstraint.activate([
            resize.topAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 12),
            resize.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            resize.widthAnchor.constraint(equalToConstant: 48),
            resize.heightAnchor.constraint(equalToConstant: 48)
        ])

        shutter.accessibilityLabel = "Take a photo"
        shutter.accessibilityHint = "Hold to record up to 10 seconds. Slide up to zoom in or down to zoom out."
        shutter.addTarget(self, action: #selector(press), for: .touchDown)
        shutter.addTarget(self, action: #selector(releaseShutter), for: [.touchUpInside, .touchUpOutside])
        shutter.addTarget(self, action: #selector(cancelPress), for: .touchCancel)
        shutter.accessibilityCustomActions = [
            UIAccessibilityCustomAction(name: "Start or stop video") { [weak self] _ in
                guard let self, ready else { return false }
                if recording { endMovie() }
                else { press(); beginMovie() }
                return true
            }
        ]
        // Recognize the drag inside Messages while the shutter keeps tracking
        // the original touch, including its release outside the button.
        zoomDrag.addTarget(self, action: #selector(dragZoom(_:)))
        zoomDrag.maximumNumberOfTouches = 1
        zoomDrag.cancelsTouchesInView = false
        zoomDrag.delaysTouchesEnded = false
        addGestureRecognizer(zoomDrag)
        addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(zoom(_:))))

        welcome.axis = .vertical
        welcome.alignment = .center
        welcome.spacing = 8
        let flame = UIImageView(image: UIImage(systemName: "flame.fill", withConfiguration: UIImage.SymbolConfiguration(pointSize: 34)))
        flame.tintColor = .systemOrange
        welcomeTitle.font = .systemFont(ofSize: 24, weight: .bold)
        welcomeTitle.textAlignment = .center
        explanation.font = .preferredFont(forTextStyle: .subheadline)
        explanation.textColor = .secondaryLabel
        explanation.numberOfLines = 3
        explanation.textAlignment = .center
        enable.addTarget(self, action: #selector(requestCamera), for: .touchUpInside)
        for item in [flame, welcomeTitle, explanation, enable] as [UIView] { welcome.addArrangedSubview(item) }
        welcome.setCustomSpacing(16, after: explanation)
        let height = enable.heightAnchor.constraint(equalToConstant: 44)
        height.priority = .defaultHigh
        height.isActive = true
        enable.widthAnchor.constraint(equalTo: welcome.widthAnchor).isActive = true
        welcome.translatesAutoresizingMaskIntoConstraints = false
        let guide = welcomePanel.safeAreaLayoutGuide
        let welcomeWidth = welcome.widthAnchor.constraint(equalToConstant: 300)
        welcomeWidth.priority = .defaultHigh
        NSLayoutConstraint.activate([
            welcome.centerXAnchor.constraint(equalTo: guide.centerXAnchor),
            welcome.centerYAnchor.constraint(equalTo: guide.centerYAnchor),
            welcome.widthAnchor.constraint(lessThanOrEqualTo: guide.widthAnchor, constant: -32),
            welcomeWidth
        ])
        setReady(false)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    private var keyboardSize: CGSize?
    private var restingExpandedImage: (container: CGSize, height: CGFloat)?

    override func layoutSubviews() {
        super.layoutSubviews()
        let safe = bounds.inset(by: safeAreaInsets)
        var image = bounds
        if editor.expanded {
            // Reserve the same space before the keyboard appears so opening Draw
            // doesn't cover or reframe the bottom of the image.
            let screen = bounds.size
            let keyboard = keyboardLayoutGuide.layoutFrame
            if editor.mode != .none, keyboard.height > safeAreaInsets.bottom + 100, keyboard.width >= bounds.width - 1 {
                keyboardSize = CGSize(width: screen.width, height: keyboard.height)
            }
            let height = CameraEditorBar.panelHeight(in: screen, measuredKeyboard: keyboardSize)
            let controls = height + editor.bar.bounds.height + 18
            image.size.height = max(bounds.height * 0.35, bounds.height - controls)
            if editor.mode != .none {
                let currentHeight = editor.frame.height > 0 ? editor.frame.height : image.height
                image.size.height = min(currentHeight, image.height)
                if editor.bar.frame.minY > 8 {
                    image.size.height = min(image.height, editor.bar.frame.minY - 8)
                }
            }
        }
        if editor.mode == .none, let resting = restingExpandedImage, resting.container == bounds.size {
            image.size.height = resting.height
        }
        editor.frame = image
        if editor.mode == .none {
            restingExpandedImage = (bounds.size, image.height)
        }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        preview.frame = image
        fade.frame = CGRect(x: 0, y: image.maxY - 134, width: image.width, height: 134)
        CATransaction.commit()
        if editor.expanded {
            let card = CGRect(x: 0, y: image.maxY, width: bounds.width, height: bounds.maxY - image.maxY)
            shutter.frame = card
            welcomePanel.frame = card
        } else {
            shutter.frame = CGRect(x: safe.midX - 29, y: safe.maxY - 77, width: 58, height: 58)
            welcomePanel.frame = bounds
        }
        let space = welcomePanel.bounds.height - safeAreaInsets.bottom
        welcome.arrangedSubviews.first?.isHidden = space < 260
        explanation.isHidden = space < 197 && !enable.isHidden
    }

    func setExpanded(_ expanded: Bool) {
        if !expanded { restingExpandedImage = nil }
        editor.expanded = expanded
        shutter.expanded = expanded
        welcomePanel.backgroundColor = expanded ? .secondarySystemBackground : .clear
        welcomePanel.layer.cornerRadius = expanded ? 34 : 0
        setNeedsLayout()
        let icon = expanded ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right"
        resize.setImage(UIImage(systemName: icon), for: .normal)
        resize.accessibilityLabel = expanded ? "Collapse camera" : "Expand camera"
    }

    private func setReady(_ flag: Bool) {
        ready = flag
        shutter.isHidden = !flag || editor.mode != .none
        resize.isHidden = !flag || editor.mode != .none
        preview.isHidden = !flag
        welcomePanel.isHidden = true
        setNeedsLayout()
    }

    static func shouldReconfigure(authorization: AVAuthorizationStatus, configured: Bool) -> Bool {
        authorization != .authorized || !configured
    }

    func start() {
        let access = videoAuthorization()
        if generation != nil {
            if Self.shouldReconfigure(authorization: access, configured: configured) {
                stop()
                start()
            } else {
                if audioAuthorization() == .authorized {
                    camera.enableMicrophoneIfNeeded()
                }
                camera.startRunningIfNeeded()
            }
            return
        }
        generation = UUID()
        setReady(false)
        isUserInteractionEnabled = true
        guard hasVideoDevice() else {
            showOptions("This device needs a camera to create a flash.")
            return
        }
        guard access == .authorized else {
            let ask = access == .notDetermined
            showOptions(ask ? "Capture a photo or a 10-second video right here in Messages."
                            : "Allow Flashpaper to use the camera in Settings to take a photo or video.",
                        cameraTitle: ask ? "Enable Camera" : nil)
            return
        }
        if !configured {
            preview.session = camera.session
            camera.attachPreviewLayer(preview)
            camera.bootstrap(includeMicrophone: audioAuthorization() == .authorized)
            configured = true
        } else if audioAuthorization() == .authorized {
            camera.enableMicrophoneIfNeeded()
        }
        // Messages can activate us before iOS grants foreground camera access.
        // AVFoundation resumes that start itself when the drawer finishes opening.
        let session = camera.session
        let availability = session.publisher(for: \.isRunning)
            .combineLatest(session.publisher(for: \.isInterrupted))
            .receive(on: DispatchQueue.main)
            .map { [weak camera] running, interrupted in
                running && !interrupted && (camera?.hasPhotoVideoConnection == true)
            }
        observePreview(availability)
        camera.startRunningIfNeeded()
    }

    func observePreview(_ availability: some Publisher<Bool, Never>) {
        let id = generation
        previewObservation = availability.removeDuplicates().sink { [weak self] available in
            guard let self, generation == id else { return }
            retryDelay?.cancel()
            if !available, pressed { cancelPress() }
            setReady(available)
            guard !available else { return }
            showOptions("Tap for a photo or hold for a video.", cameraTitle: "Starting Camera…", loading: true)
            retryDelay = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(3)) } catch { return }
                guard let self, generation == id, !ready else { return }
                // Keep listening, even when the camera takes longer than expected.
                showOptions("The camera hasn’t started yet.", cameraTitle: "Try Camera Again")
            }
        }
    }

    private func showOptions(_ message: String, cameraTitle: String? = nil, loading: Bool = false) {
        welcomePanel.isHidden = editor.mode != .none
        welcomeTitle.text = "Create a flash"
        enable.isHidden = cameraTitle == nil
        enable.configuration?.title = cameraTitle
        enable.accessibilityLabel = cameraTitle
        enable.configuration?.showsActivityIndicator = loading
        enable.isEnabled = !loading
        explanation.text = message
    }

    func stop() {
        editor.show(.none)
        modeTransition.cancel()
        generation = nil
        previewObservation = nil
        retryDelay?.cancel()
        photoPending = false
        photoID = nil
        activePhotoID.withLock { $0 = nil }
        processedPhotos.withLock { $0.removeAll() }
        cancelPress()
        if configured { camera.stopRunning() }
        isUserInteractionEnabled = true
        setReady(false)
    }

    @objc private func requestCamera() {
        Haptics.play(.tap)
        if videoAuthorization() == .authorized {
            stop()
            start()
            return
        }
        guard generation != nil else { return }
        enable.isEnabled = false
        Task { [weak self] in
            guard let request = self?.requestAccess else { return }
            _ = await request()
            // Messages can restart the camera while the prompt is open. Apply the
            // answer to whichever start is current, unless the camera was stopped.
            guard let self, generation != nil else { return }
            start()
        }
    }

    override func gestureRecognizerShouldBegin(_ gesture: UIGestureRecognizer) -> Bool {
        guard editor.mode == .none else { return false }
        guard gesture === zoomDrag else { return super.gestureRecognizerShouldBegin(gesture) }
        guard ready, photoID == nil, !photoPending else { return false }
        if pressed { return true }
        // Leave drags originating at the drawer handle to Messages.
        let delta = zoomDrag.translation(in: self)
        let startY = zoomDrag.location(in: self).y - delta.y
        return startY >= safeAreaInsets.top + 44 && abs(delta.y) > abs(delta.x)
    }

    @objc private func dragZoom(_ gesture: UIPanGestureRecognizer) {
        guard ready, photoID == nil, !photoPending,
              gesture.state == .began || gesture.state == .changed || gesture.state == .ended else { return }
        let delta = gesture.translation(in: window).y
        gesture.setTranslation(.zero, in: window)
        camera.handleZoomCommand(.verticalDrag(deltaY: delta))
    }

    @objc private func zoom(_ gesture: UIPinchGestureRecognizer) {
        guard ready, gesture.state == .changed else { return }
        camera.handleZoomCommand(.pinch(scaleDelta: gesture.scale))
        gesture.scale = 1
    }

    @objc private func press() {
        guard ready, !pressed, photoID == nil, !photoPending, editor.mode == .none else { return }
        pressed = true
        camera.primeRecording(at: CMClock.hostTimeClock.time)
        let start = ContinuousClock.now
        delay = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
            self?.beginMovie(start: start)
        }
    }

    @objc private func cancelPress() {
        delay?.cancel()
        pressed = false
        if recording { endMovie() }
        else { camera.discardPrimedRecording() }
    }

    @objc private func releaseShutter() {
        let takePhoto = pressed && !recording && ready && photoID == nil && !photoPending
        cancelPress()
        guard takePhoto else { return }
        Haptics.play(.shutter)
        processedPhotos.withLock { $0.removeAll() }
        photoPending = true
        let accepted = camera.capturePhoto(
            options: .messages,
            delegate: self,
            onAccepted: { [weak self] id in
                self?.activePhotoID.withLock { $0 = id }
                Task { @MainActor [weak self] in
                    guard let self, self.photoPending else { return }
                    self.photoID = id
                    self.photoPending = false
                }
            },
            onUnavailable: { [weak self] in
                guard let self else { return }
                self.photoPending = false
                self.photoID = nil
                self.activePhotoID.withLock { $0 = nil }
                self.onError?("The camera is temporarily unavailable.")
            }
        )
        guard accepted else {
            photoPending = false
            onError?("The camera is temporarily unavailable.")
            return
        }
    }

    nonisolated func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        photoProcessed(photo.resolvedSettings.uniqueID, data: error == nil ? photo.fileDataRepresentation() : nil)
    }

    private func matchesActivePhoto(_ id: Int64) -> Bool {
        if let photoID { return photoID == id }
        return activePhotoID.withLock { $0 == id }
    }

    private func clearActivePhoto(_ id: Int64) {
        if photoID == id { photoID = nil }
        photoPending = false
        activePhotoID.withLock { if $0 == id { $0 = nil } }
    }

    nonisolated func photoProcessed(_ id: Int64, data: Data?) {
        _ = processedPhotos.withLock { $0.insert(id) }
        Task { @MainActor [weak self] in
            guard let self, matchesActivePhoto(id) else { return }
            photoID = id
            photoPending = false
            do {
                guard let data else { throw FlashMedia.Failure.unreadable }
                let media = try await FlashMedia.photoData(data)
                guard matchesActivePhoto(id) else { return }
                onCapture?(media)
            } catch {
                guard matchesActivePhoto(id) else { return }
                clearActivePhoto(id)
                onError?("Couldn’t take this photo. Try again.")
            }
        }
    }

    nonisolated func photoOutput(_ output: AVCapturePhotoOutput, didFinishCaptureFor settings: AVCaptureResolvedPhotoSettings,
                                 error: Error?) {
        photoCaptureFinished(settings.uniqueID)
    }

    /// Fails a capture that never received a processing callback.
    nonisolated func photoCaptureFinished(_ id: Int64) {
        guard processedPhotos.withLock({ !$0.contains(id) }) else { return }
        Task { @MainActor [weak self] in
            guard let self, matchesActivePhoto(id) else { return }
            clearActivePhoto(id)
            onError?("Couldn’t take this photo. Try again.")
        }
    }

    private func beginMovie(start: ContinuousClock.Instant = .now) {
        guard pressed, !recording, let id = generation else { return }
        delay?.cancel()
        let audio = audioAuthorization()
        guard camera.isVideoOnly || audio == .authorized else {
            cancelPress()
            if audio == .notDetermined {
                Task { [weak self] in
                    if await AVCaptureDevice.requestAccess(for: .audio) == true {
                        self?.camera.enableMicrophoneIfNeeded()
                    }
                }
            } else {
                onError?("Allow microphone access for Flashpaper in Settings to record video with sound.")
            }
            return
        }
        if audio == .authorized {
            camera.enableMicrophoneIfNeeded()
        }
        guard let files = try? FlashFiles() else {
            cancelPress()
            onError?("Free up some storage and try again.")
            return
        }
        recording = true
        Haptics.play(.recordingStarted)
        let elapsed = (ContinuousClock.now - start) / .seconds(1)
        progress.start(remaining: max(0, MovieRecording.maximumDuration.seconds - elapsed)) { [weak self] in
            self?.endMovie()
        }
        camera.startRecording(url: files.recording) { [weak self, files] result in
            guard let self, self.generation == id else { return }
            self.resetShutter()
            switch result {
            case .success:
                // The recorder has already finalized and capped this movie at ten seconds.
                self.onCapture?(.video(files))
            case .failure:
                self.onError?("Couldn’t record the video. Try again.")
            }
            if self.modeTransition.recordingResolved() {
                self.onToggleSize?()
            }
        }
    }

    private func resetShutter() {
        recording = false
        pressed = false
        progress.stop()
        isUserInteractionEnabled = true
    }

    private func endMovie() {
        guard recording else { return }
        camera.stopRecording(at: CMClock.hostTimeClock.time)
        resetShutter()
        if generation != nil { isUserInteractionEnabled = false }
        Haptics.play(.recordingStopped)
    }
}
