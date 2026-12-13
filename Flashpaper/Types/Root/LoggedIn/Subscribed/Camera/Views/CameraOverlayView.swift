// CameraOverlayView.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import Combine
import CoreLocation
import PencilKit
import UIKit

private final class NonFocusingCanvasView: PKCanvasView {
    override var canBecomeFirstResponder: Bool { false }
    override var canBecomeFocused: Bool { false }
}

final class CameraOverlayView: UIView {
    var cancellables = Set<AnyCancellable>()

    private let kButtonSize: CGFloat = 56
    private let kButtonPadding: CGFloat = 8

    // Dedicated transparent container so only drawings + text are ever rendered into watermarks (never buttons/progress).
    private lazy var watermarkContainerView: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isOpaque = false
        v.backgroundColor = .clear
        v.clipsToBounds = true
        return v
    }()

    // Camera controls
    private let controlShade: CAGradientLayer = {
        let shade = CAGradientLayer()
        shade.colors = [CGFloat(0), 0.05, 0.35, 0.46].map { UIColor.black.withAlphaComponent($0).cgColor }
        shade.locations = [0, 0.22, 0.57, 1]
        shade.actions = ["bounds": NSNull(), "position": NSNull(), "hidden": NSNull()]
        return shade
    }()

    private lazy var editorButtons = CameraEditorTool.all.map { tool in
        let button = UIButton(type: .custom)
        button.floatButton()
        button.setImage(UIImage(systemName: tool.symbol), for: .normal)
        button.accessibilityLabel = tool.label
        button.addAction(UIAction { [weak self] _ in self?.openEditor(in: tool.mode) }, for: .touchUpInside)
        return button
    }

    private let persistButton: UIButton = {
        let b = UIButton(type: .custom)
        b.accessibilityLabel = "Keep edits between sends"
        b.setImage(UIImage(systemName: "lock.slash.fill"), for: .normal)
        b.setImage(UIImage(systemName: "lock.fill"), for: .selected)
        b.floatButton()
        return b
    }()

    private lazy var locationButton: UIButton = {
        let b = UIButton(type: .custom)
        b.accessibilityLabel = "Include location"
        b.setImage(UIImage(systemName: "location.slash.fill"), for: .normal)
        b.setImage(UIImage(systemName: "location.fill"), for: .selected)
        b.floatButton()
        return b
    }()

    private lazy var canvasView: PKCanvasView = {
        let cv = NonFocusingCanvasView(frame: .zero)
        cv.translatesAutoresizingMaskIntoConstraints = false
        cv.isOpaque = false
        cv.backgroundColor = .clear
        cv.overrideUserInterfaceStyle = .light
        cv.drawingPolicy = .anyInput
        cv.pencilKitResponderState.activeToolPicker = nil
        cv.pencilKitResponderState.toolPickerVisibility = .inactive
        cv.isDrawingEnabled = false
        cv.isUserInteractionEnabled = false
        cv.isScrollEnabled = false
        cv.delegate = self
        return cv
    }()

    private lazy var drawingTools = DrawingToolsView { [weak self] pen in
        self?.canvasView.tool = pen
    }

    private lazy var zoomTextRecognizer: UIPinchGestureRecognizer = {
        UIPinchGestureRecognizer(target: self, action: #selector(zoomTextAction(_:)))
    }()

    private lazy var rotateTextRecognizer: UIRotationGestureRecognizer = {
        UIRotationGestureRecognizer(target: self, action: #selector(rotateTextAction(_:)))
    }()

    private lazy var panTextRecognizer: UIPanGestureRecognizer = {
        UIPanGestureRecognizer(target: self, action: #selector(panTextAction(_:)))
    }()

    private lazy var dismissSingleTap: UITapGestureRecognizer = {
        let r = UITapGestureRecognizer(target: self, action: #selector(dismissKeyboardAction))
        r.numberOfTapsRequired = 1
        r.cancelsTouchesInView = false
        r.delegate = self
        return r
    }()

    private lazy var flipCameraDoubleTap: UITapGestureRecognizer = {
        let r = UITapGestureRecognizer(target: self, action: #selector(flipCameraAction))
        r.numberOfTapsRequired = 2
        r.cancelsTouchesInView = false
        r.delegate = self
        return r
    }()

    private let annotationTextView = TextOverlayView()
    private var annotationTextViewWidth: NSLayoutConstraint!
    private var annotationTextViewHeight: NSLayoutConstraint!
    private let recordingProgressView = RecordProgressView()
    private var measuredKeyboard: CGSize?

    private lazy var settingsStack = controlStack([locationButton, persistButton])
    private lazy var editorStack = controlStack(editorButtons)

    private func controlStack(_ buttons: [UIButton]) -> UIStackView {
        let stack = UIStackView(arrangedSubviews: buttons)
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.distribution = .fillEqually
        stack.spacing = kButtonPadding
        for button in buttons {
            let width = button.widthAnchor.constraint(equalToConstant: kButtonSize)
            width.priority = .defaultHigh
            NSLayoutConstraint.activate([
                width,
                button.widthAnchor.constraint(greaterThanOrEqualToConstant: 44),
                button.heightAnchor.constraint(equalToConstant: kButtonSize)
            ])
        }
        return stack
    }

    override init(frame _: CGRect) {
        super.init(frame: .zero)
        isOpaque = false
        translatesAutoresizingMaskIntoConstraints = false
        pencilKitResponderState.activeToolPicker = nil
        pencilKitResponderState.toolPickerVisibility = .inactive
        updateLocationButtonAppearance()
        updateLockButtonAppearance()
        updateEditorButtons()
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        controlShade.frame = bounds.divided(atDistance: 80, from: .maxYEdge).slice
        if annotationTextView.text.isEmpty, bounds.width > 0 {
            annotationTextViewWidth.constant = max(120, bounds.width - 32)
        }
    }

    // MARK: - Watermark Snapshot

    func captureWatermarkImage() -> UIImage? {
        guard !isWatermarkClean() else { return nil }
        watermarkContainerView.layoutIfNeeded()
        let bounds = watermarkContainerView.bounds
        guard !bounds.isEmpty else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = traitCollection.displayScale > 0 ? traitCollection.displayScale : 2
        return UIGraphicsImageRenderer(size: bounds.size, format: format).image { context in
            if !canvasView.drawing.bounds.isEmpty {
                canvasView.traitCollection.performAsCurrent {
                    canvasView.drawing.image(from: bounds, scale: format.scale).draw(in: bounds)
                }
            }
            if !annotationTextView.text.isEmpty {
                context.cgContext.translateBy(x: annotationTextView.center.x, y: annotationTextView.center.y)
                context.cgContext.concatenate(annotationTextView.transform)
                context.cgContext.translateBy(x: -annotationTextView.bounds.midX, y: -annotationTextView.bounds.midY)
                annotationTextView.layer.render(in: context.cgContext)
            }
        }
    }

    // MARK: - Actions

    private func openEditor(in state: EditState) {
        Haptics.play(.tap)
        annotationTextView.delegate = self
        Current.editingSubject.value = state
    }

    @objc private func togglePersistAction() {
        Haptics.play(.selection)
        Current.lockMeidaBetweenSendSubject.value.toggle()
        updateLockButtonAppearance()
    }

    @objc private func toggleLocationAction() {
        Haptics.play(.selection)
        let status = Current.locationManager.authorizationStatus
        switch status {
        case .notDetermined:
            Current.locationManager.requestWhenInUseAuthorization()
        case .authorizedWhenInUse, .authorizedAlways:
            let next = !Current.locationTaggingEnabledSubject.value
            UserDefaults.standard.set(next, forKey: Constant.locationTaggingEnabled)
            Current.locationTaggingEnabledSubject.send(next)
            if next {
                Current.locationManager.requestLocation()
            }
        case .denied, .restricted:
            if let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                UIApplication.shared.open(settingsURL)
            }
        @unknown default:
            break
        }
    }

    // MARK: - Gesture Recognizers

    @objc private func dismissKeyboardAction() {
        guard Current.editingSubject.value != .none else { return }
        Haptics.play(.tap)
        Current.editingSubject.value = .none
    }

    @objc private func flipCameraAction() {
        guard Current.editingSubject.value == .none else { return }
        Current.activeCameraSubject.value = (Current.activeCameraSubject.value == .back) ? .front : .back
    }

    @objc func zoomTextAction(_ gesture: UIPinchGestureRecognizer) {
        switch gesture.state {
        case .began, .changed:
            annotationTextView.transform = annotationTextView.transform.scaledBy(x: gesture.scale, y: gesture.scale)
            gesture.scale = 1.0
        default:
            break
        }
    }

    @objc func rotateTextAction(_ gesture: UIRotationGestureRecognizer) {
        switch gesture.state {
        case .began, .changed:
            annotationTextView.transform = annotationTextView.transform.rotated(by: gesture.rotation)
            gesture.rotation = 0
        default:
            break
        }
    }

    @objc func panTextAction(_ gesture: UIPanGestureRecognizer) {
        switch gesture.state {
        case .began, .changed:
            let point = gesture.translation(in: annotationTextView)
            annotationTextView.transform = annotationTextView.transform.translatedBy(x: point.x, y: point.y)
            gesture.setTranslation(.zero, in: annotationTextView)
        default:
            break
        }
    }

    // MARK: - Helpers

    private func setActive(_ active: Bool, on button: UIButton, color: UIColor) {
        guard button.isSelected != active else { return }
        button.isSelected = active
        button.tintColor = active ? color : .label
        guard button.window != nil, UIView.areAnimationsEnabled, !UIAccessibility.isReduceMotionEnabled else { return }
        button.imageView?.addSymbolEffect(active ? .bounce.up : .bounce.down, options: .speed(1.5))
    }

    private func updateLockButtonAppearance() {
        setActive(Current.lockMeidaBetweenSendSubject.value, on: persistButton, color: .systemYellow)
    }

    private func updateLocationButtonAppearance() {
        let status = Current.locationManager.authorizationStatus
        let authorized = (status == .authorizedWhenInUse || status == .authorizedAlways)
        let enabled = authorized && Current.locationTaggingEnabledSubject.value
        setActive(enabled, on: locationButton, color: .systemBlue)
    }

    private func updateEditorButtons() {
        // Apply changes once the shortcuts are visible again after editing.
        guard !editorStack.isHidden else { return }
        for (tool, button) in zip(CameraEditorTool.all, editorButtons) {
            let active: Bool
            switch tool.mode {
            case .drawing: active = !canvasView.drawing.bounds.isEmpty
            case .music: active = Current.musicSyncSubject.value
            case .keyboard: active = !annotationTextView.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            case .none: continue
            }
            setActive(active, on: button, color: tool.color)
        }
    }

    private func applyEditState(_ state: EditState) {
        guard state == Current.editingSubject.value else { return }
        (annotationTextView.inputView as? MusicPlaybackView)?.finishPreview()
        updateGestureStack(for: state)
        recordingProgressView.isHidden = state != .none
        controlShade.isHidden = state != .none
        settingsStack.isHidden = state != .none
        editorStack.isHidden = state != .none
        watermarkContainerView.isAccessibilityElement = state == .none

        canvasView.isDrawingEnabled = state == .drawing
        canvasView.isUserInteractionEnabled = state == .drawing
        annotationTextView.tintColor = state == .keyboard ? .white : .clear
        guard state != .none else {
            Current.topLeftNavBarSubject.send(.menu)
            if annotationTextView.isFirstResponder { annotationTextView.resignFirstResponder() }
            annotationTextView.inputView = nil
            annotationTextView.isEditable = false
            annotationTextView.isSelectable = false
            updateEditorButtons()
            Current.currentWatermarkSubject.send(captureWatermarkImage())
            return
        }

        // Keep one responder so switching panels never dismisses the keyboard guide.
        annotationTextView.isEditable = true
        annotationTextView.isSelectable = true
        updateOverlay()
        let height = CameraEditorBar.panelHeight(in: window?.bounds.size ?? bounds.size,
                                                 measuredKeyboard: measuredKeyboard)
        switch state {
        case .drawing:
            drawingTools.frame.size.height = height
            canvasView.tool = drawingTools.pen
            annotationTextView.inputView = drawingTools
        case .music:
            if MusicProvider.current == .spotify {
                let panel = SpotifyMusicView(keyboardHeight: height)
                panel.resumeAfterLogin = { [weak self] in
                    guard self?.window != nil, Current.editingSubject.value == .none,
                          MusicProvider.preference != .appleMusic else { return }
                    Current.editingSubject.send(.music)
                }
                panel.onNoTrack = { [weak self, weak panel] in
                    guard let self, let panel, self.annotationTextView.inputView === panel,
                          MusicProvider.preference == .automatic, MusicProvider.hasAppleTrack else { return }
                    self.annotationTextView.inputView = MusicPlaybackView(keyboardHeight: height)
                    self.annotationTextView.reloadInputViews()
                }
                annotationTextView.inputView = panel
            } else {
                annotationTextView.inputView = MusicPlaybackView(keyboardHeight: height)
            }
        case .keyboard, .none:
            annotationTextView.inputView = nil
        }
        if annotationTextView.isFirstResponder {
            annotationTextView.reloadInputViews()
        } else {
            annotationTextView.becomeFirstResponder()
        }
    }

    func updateOverlay() {
        guard Current.editingSubject.value != .none else { return }
        Current.topLeftNavBarSubject.value = isWatermarkClean() ? .none : .clear
    }

    func isWatermarkClean() -> Bool {
        canvasView.drawing.bounds.isEmpty && annotationTextView.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    func updateGestureStack(for editState: EditState) {
        dismissSingleTap.isEnabled = editState == .keyboard || editState == .music
        flipCameraDoubleTap.isEnabled = editState == .none
        let enableTextTransforms = (editState == .keyboard)
        zoomTextRecognizer.isEnabled = enableTextTransforms
        rotateTextRecognizer.isEnabled = enableTextTransforms
        panTextRecognizer.isEnabled = enableTextTransforms
    }

    func clearEdits() {
        Current.currentWatermarkSubject.send(nil)
        resetWatermark()
        updateOverlay()
    }

    private func resetWatermark() {
        annotationTextView.transform = .identity
        annotationTextView.text = ""
        annotationTextViewHeight.constant = 60
        if bounds.width > 0 {
            annotationTextViewWidth.constant = max(120, bounds.width - 32)
        }
        canvasView.drawing = PKDrawing()
        canvasView.undoManager?.removeAllActions(withTarget: canvasView)
        updateEditorButtons()
    }
}

extension CameraOverlayView: UIGestureRecognizerDelegate {
    func gestureRecognizer(_: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith _: UIGestureRecognizer) -> Bool {
        true
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        if gestureRecognizer === dismissSingleTap || gestureRecognizer === flipCameraDoubleTap {
            if let touchedView = touch.view, touchedView is UIControl || touchedView.isDescendant(of: settingsStack) || touchedView.isDescendant(of: editorStack) {
                return false
            }
        }
        return true
    }
}

// MARK: - ViewBootstrappable

extension CameraOverlayView: ViewBootstrappable {
    func configureButtonTargets() {
        persistButton.addTarget(self, action: #selector(togglePersistAction), for: .touchUpInside)
        locationButton.addTarget(self, action: #selector(toggleLocationAction), for: .touchUpInside)
    }

    func configureViews() {
        watermarkContainerView.isAccessibilityElement = Current.editingSubject.value == .none
        watermarkContainerView.accessibilityLabel = "Camera preview"
        watermarkContainerView.accessibilityCustomActions = [
            UIAccessibilityCustomAction(name: "Flip camera") { [weak self] _ in
                guard let self, Current.editingSubject.value == .none else { return false }
                self.flipCameraAction()
                return true
            },
            UIAccessibilityCustomAction(name: "Cycle camera zoom") { _ in
                guard Current.editingSubject.value == .none else { return false }
                Current.zoomCommandSubject.send(.cyclePreset)
                return true
            },
        ]
        addSubview(watermarkContainerView)
        watermarkContainerView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        watermarkContainerView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        watermarkContainerView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        watermarkContainerView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true

        watermarkContainerView.addSubview(canvasView)
        canvasView.topAnchor.constraint(equalTo: watermarkContainerView.topAnchor).isActive = true
        canvasView.bottomAnchor.constraint(equalTo: watermarkContainerView.bottomAnchor).isActive = true
        canvasView.leadingAnchor.constraint(equalTo: watermarkContainerView.leadingAnchor).isActive = true
        canvasView.trailingAnchor.constraint(equalTo: watermarkContainerView.trailingAnchor).isActive = true

        watermarkContainerView.addSubview(annotationTextView)
        annotationTextView.centerXAnchor.constraint(equalTo: watermarkContainerView.centerXAnchor).isActive = true
        annotationTextView.centerYAnchor.constraint(equalTo: watermarkContainerView.centerYAnchor).isActive = true
        annotationTextViewWidth = annotationTextView.widthAnchor.constraint(equalToConstant: 320)
        annotationTextViewWidth.isActive = true
        annotationTextViewHeight = annotationTextView.heightAnchor.constraint(equalToConstant: 60)
        annotationTextViewHeight.isActive = true

        CameraProgressLayout.install(recordingProgressView, in: self)

        layer.addSublayer(controlShade)
        addSubview(settingsStack)
        addSubview(editorStack)
        NSLayoutConstraint.activate([
            settingsStack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: kButtonPadding),
            settingsStack.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -kButtonPadding),
            editorStack.leadingAnchor.constraint(greaterThanOrEqualTo: settingsStack.trailingAnchor, constant: 24),
            editorStack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -kButtonPadding),
            editorStack.bottomAnchor.constraint(equalTo: settingsStack.bottomAnchor),
        ])
    }

    func configureGestureRecoginzers() {
        dismissSingleTap.require(toFail: flipCameraDoubleTap)
        addGestureRecognizer(dismissSingleTap)
        addGestureRecognizer(flipCameraDoubleTap)

        zoomTextRecognizer.delegate = self
        addGestureRecognizer(zoomTextRecognizer)

        rotateTextRecognizer.delegate = self
        addGestureRecognizer(rotateTextRecognizer)

        panTextRecognizer.delegate = self
        addGestureRecognizer(panTextRecognizer)
    }

    func configureStreams() {
        NotificationCenter.default
            .publisher(for: UIResponder.keyboardWillChangeFrameNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] notification in
                guard let self, let window = self.window, self.annotationTextView.isFirstResponder,
                      self.annotationTextView.inputView == nil,
                      let frame = notification.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect else { return }
                let keyboard = window.convert(frame, from: window.screen.coordinateSpace)
                let overlap = window.bounds.intersection(keyboard)
                guard overlap.maxY == window.bounds.maxY, overlap.height > window.safeAreaInsets.bottom,
                      overlap.width >= window.bounds.width - 1 else { return }
                self.measuredKeyboard = overlap.size
            }
            .store(in: &cancellables)

        Current.editingSubject
            .removeDuplicates()
            .sink { [weak self] editState in
                self?.applyEditState(editState)
            }
            .store(in: &cancellables)

        Current.currentLocationAuthorizationSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.updateLocationButtonAppearance()
            }
            .store(in: &cancellables)

        Current.locationTaggingEnabledSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.updateLocationButtonAppearance()
            }
            .store(in: &cancellables)

        Current.mediaActionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] action in
                guard let self else { return }
                switch action {
                case .capturePhoto, .captureVideoEnd:
                    if !Current.lockMeidaBetweenSendSubject.value {
                        self.resetWatermark()
                        self.updateOverlay()
                    }
                default:
                    break
                }
            }
            .store(in: &cancellables)

        Current.musicSyncSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.updateEditorButtons() }
            .store(in: &cancellables)

        Current.cleanupSubject
            .receive(on: DispatchQueue.main)
            .sink { cleanup in
                if case .watermarked = cleanup, !Current.lockMeidaBetweenSendSubject.value {
                    Current.currentWatermarkSubject.send(nil)
                }
            }
            .store(in: &cancellables)
    }
}

extension CameraOverlayView: PKCanvasViewDelegate {
    func canvasViewDidBeginUsingTool(_: PKCanvasView) {
        Current.topLeftNavBarSubject.value = .clear
    }

    func canvasViewDrawingDidChange(_: PKCanvasView) {
        updateOverlay()
    }
}

extension CameraOverlayView: UITextViewDelegate {
    func textViewDidChange(_ textView: UITextView) {
        let maxWidth = max(160, bounds.width - 32)
        let fittingSize = textView.sizeThatFits(CGSize(width: maxWidth, height: .greatestFiniteMagnitude))
        annotationTextViewWidth.constant = max(120, min(maxWidth, fittingSize.width + 16))
        annotationTextViewHeight.constant = max(60, fittingSize.height + 8)
        updateOverlay()
    }

    func textViewDidEndEditing(_: UITextView) {
        if Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }
    }
}
