// CameraOverlayView.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import Combine
import CloudKit
import PencilKit
import UIKit

final class CameraOverlayView: UIView {
    var cancellables = Set<AnyCancellable>()

    private let kButtonSize: CGFloat = 48
    private let kButtonPadding: CGFloat = 12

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
    private lazy var editorButtons = CameraEditorTool.all.map { tool in
        let button = UIButton(type: .custom)
        button.floatButton()
        button.setImage(UIImage(systemName: tool.symbol), for: .normal)
        button.accessibilityLabel = tool.label
        button.addAction(UIAction { [weak self] _ in self?.openEditor(in: tool.mode) }, for: .touchUpInside)
        return button
    }

    let sensors = GroupSensorControls()
    private struct Edits {
        let text: String
        let transform: CGAffineTransform
        let size: CGSize
        let drawing: PKDrawing
    }
    private var retained: [String: Edits] = [:]
    private var displayedKey: String?
    private var cachedWatermark: UIImage?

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

    private final class PassThroughTransformView: UIView {
        override func point(inside _: CGPoint, with _: UIEvent?) -> Bool {
            false
        }
    }

    private static let minTextScale: CGFloat = 0.4
    private static let maxTextScale: CGFloat = 4.0

    // Keep pinch/rotate/pan transforms off UITextView itself: UIKit sizes
    // TextKit 2's textContainer from frame.size, which shrinks or skews when
    // the text view has a non-identity transform.
    private let annotationTransformContainer: UIView = {
        let view = PassThroughTransformView()
        view.translatesAutoresizingMaskIntoConstraints = false
        view.isOpaque = false
        view.backgroundColor = .clear
        view.clipsToBounds = false
        return view
    }()
    private let annotationTextView = TextOverlayView()
    private var annotationTextViewWidth: NSLayoutConstraint!
    private var annotationTextViewHeight: NSLayoutConstraint!
    private var lastLayoutWidth: CGFloat = 0
    private let recordingProgressView = RecordProgressView()
    private var measuredKeyboard: CGSize?

    private lazy var settingsStack = controlStack([sensors.activity, sensors.weather, sensors.location])
    private lazy var editorStack = controlStack([sensors.lock] + editorButtons.reversed())

    private func controlStack(_ buttons: [UIButton]) -> UIStackView {
        let stack = UIStackView(arrangedSubviews: buttons)
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.axis = .vertical
        stack.spacing = 16
        stack.widthAnchor.constraint(equalToConstant: kButtonSize).isActive = true
        for button in buttons {
            button.heightAnchor.constraint(equalToConstant: kButtonSize).isActive = true
        }
        return stack
    }

    override init(frame _: CGRect) {
        super.init(frame: .zero)
        isOpaque = false
        translatesAutoresizingMaskIntoConstraints = false
        pencilKitResponderState.activeToolPicker = nil
        pencilKitResponderState.toolPickerVisibility = .inactive
        sensors.onUnlock = { [weak self] key in
            self?.retained[key] = nil
            if self?.displayedKey == key { self?.clearEdits() }
        }
        sensors.onTargetsChanged = { [weak self] keys in
            guard let self else { return }
            retained = retained.filter { keys.contains($0.key) }
            if let displayedKey, !keys.contains(displayedKey) { clearEdits() }
        }
        updateEditorButtons()
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.width > 0, bounds.width != lastLayoutWidth else { return }
        lastLayoutWidth = bounds.width
        updateAnnotationTextSize()
    }

    private func updateAnnotationTextSize() {
        let availableWidth = bounds.width > 0 ? bounds.width : 352
        let maxWidth = max(160, availableWidth - 32)
        if annotationTextView.text.isEmpty {
            annotationTextViewWidth.constant = max(120, availableWidth - 32)
            annotationTextViewHeight.constant = 60
            return
        }
        let fittingSize = annotationTextView.sizeThatFits(CGSize(width: maxWidth, height: .greatestFiniteMagnitude))
        annotationTextViewWidth.constant = max(120, min(maxWidth, ceil(fittingSize.width) + 16))
        annotationTextViewHeight.constant = max(60, ceil(fittingSize.height) + 8)
    }

    // MARK: - Watermark Snapshot

    func captureWatermarkImage() -> UIImage? {
        guard !isWatermarkClean() else { return nil }
        updateAnnotationTextSize()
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
                context.cgContext.saveGState()
                context.cgContext.translateBy(x: annotationTransformContainer.center.x, y: annotationTransformContainer.center.y)
                context.cgContext.concatenate(annotationTransformContainer.transform)
                context.cgContext.translateBy(x: -annotationTransformContainer.bounds.midX, y: -annotationTransformContainer.bounds.midY)
                annotationTransformContainer.layer.render(in: context.cgContext)
                context.cgContext.restoreGState()
            }
        }
    }

    // MARK: - Actions

    private func openEditor(in state: EditState) {
        Haptics.play(.tap)
        annotationTextView.delegate = self
        Current.editingSubject.value = state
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
            let currentScale = hypot(annotationTransformContainer.transform.a, annotationTransformContainer.transform.b)
            guard currentScale > 0, gesture.scale > 0 else { return }
            let targetScale = min(Self.maxTextScale, max(Self.minTextScale, currentScale * gesture.scale))
            let factor = targetScale / currentScale
            annotationTransformContainer.transform = annotationTransformContainer.transform.scaledBy(x: factor, y: factor)
            gesture.scale = 1.0
        default:
            break
        }
    }

    @objc func rotateTextAction(_ gesture: UIRotationGestureRecognizer) {
        switch gesture.state {
        case .began, .changed:
            annotationTransformContainer.transform = annotationTransformContainer.transform.rotated(by: gesture.rotation)
            gesture.rotation = 0
        default:
            break
        }
    }

    @objc func panTextAction(_ gesture: UIPanGestureRecognizer) {
        switch gesture.state {
        case .began, .changed:
            let point = gesture.translation(in: annotationTransformContainer)
            annotationTransformContainer.transform = annotationTransformContainer.transform.translatedBy(x: point.x, y: point.y)
            gesture.setTranslation(.zero, in: annotationTransformContainer)
        default:
            break
        }
    }

    // MARK: - Helpers

    static func setActive(_ active: Bool, on button: UIButton, color: UIColor) {
        guard button.isSelected != active else { return }
        button.isSelected = active
        button.tintColor = active ? color : .label
        guard button.window != nil, UIView.areAnimationsEnabled, !UIAccessibility.isReduceMotionEnabled else { return }
        button.imageView?.addSymbolEffect(active ? .bounce.up : .bounce.down, options: .speed(1.5))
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
            Self.setActive(active, on: button, color: tool.color)
        }
    }

    private func applyEditState(_ state: EditState) {
        guard state == Current.editingSubject.value else { return }
        (annotationTextView.inputView as? MusicPlaybackView)?.finishPreview()
        updateGestureStack(for: state)
        recordingProgressView.isHidden = state != .none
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
            cachedWatermark = captureWatermarkImage()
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

    /// Keep retained text and ink private to the group that locked them. New
    /// edits are a fresh composition until the user taps a recipient.
    func prepareCapture(for group: CKRecord?) -> (sensors: CaptureSensors, watermark: UIImage?) {
        let (key, snapshot) = sensors.snapshot(for: group)
        if let owner = displayedKey, owner != key, let previous = retained[owner],
           previous.text == annotationTextView.text, previous.transform == annotationTransformContainer.transform,
           previous.drawing == canvasView.drawing {
            resetWatermark()
        }
        displayedKey = nil
        if let key, snapshot.keepsEdits {
            if isWatermarkClean(), let edits = retained[key] {
                annotationTextView.text = edits.text
                annotationTransformContainer.transform = edits.transform
                annotationTextViewWidth.constant = edits.size.width
                annotationTextViewHeight.constant = edits.size.height
                updateAnnotationTextSize()
                canvasView.drawing = edits.drawing
                updateEditorButtons()
            }
            if !isWatermarkClean() {
                retained[key] = Edits(text: annotationTextView.text, transform: annotationTransformContainer.transform,
                                      size: CGSize(width: annotationTextViewWidth.constant, height: annotationTextViewHeight.constant),
                                      drawing: canvasView.drawing)
                displayedKey = key
            }
        }
        return (snapshot, cachedWatermark ?? captureWatermarkImage())
    }

    func clearEdits() {
        if let displayedKey { retained[displayedKey] = nil }
        displayedKey = nil
        resetWatermark()
        updateOverlay()
    }

    private func resetWatermark() {
        cachedWatermark = nil
        annotationTransformContainer.transform = .identity
        annotationTextView.text = ""
        updateAnnotationTextSize()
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

        watermarkContainerView.addSubview(annotationTransformContainer)
        annotationTransformContainer.centerXAnchor.constraint(equalTo: watermarkContainerView.centerXAnchor).isActive = true
        annotationTransformContainer.centerYAnchor.constraint(equalTo: watermarkContainerView.centerYAnchor).isActive = true
        annotationTextViewWidth = annotationTransformContainer.widthAnchor.constraint(equalToConstant: 320)
        annotationTextViewWidth.isActive = true
        annotationTextViewHeight = annotationTransformContainer.heightAnchor.constraint(equalToConstant: 60)
        annotationTextViewHeight.isActive = true

        annotationTransformContainer.addSubview(annotationTextView)
        NSLayoutConstraint.activate([
            annotationTextView.topAnchor.constraint(equalTo: annotationTransformContainer.topAnchor),
            annotationTextView.bottomAnchor.constraint(equalTo: annotationTransformContainer.bottomAnchor),
            annotationTextView.leadingAnchor.constraint(equalTo: annotationTransformContainer.leadingAnchor),
            annotationTextView.trailingAnchor.constraint(equalTo: annotationTransformContainer.trailingAnchor),
        ])

        CameraProgressLayout.install(recordingProgressView, in: self)

        addSubview(settingsStack)
        addSubview(editorStack)
        NSLayoutConstraint.activate([
            settingsStack.leftAnchor.constraint(equalTo: leftAnchor, constant: kButtonPadding),
            editorStack.rightAnchor.constraint(equalTo: rightAnchor, constant: -kButtonPadding),
            settingsStack.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -kButtonPadding),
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

        Current.musicSyncSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.updateEditorButtons() }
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
        updateAnnotationTextSize()
        updateOverlay()
    }

    func textViewDidEndEditing(_: UITextView) {
        if Current.editingSubject.value != .none {
            Current.editingSubject.send(.none)
        }
    }
}
