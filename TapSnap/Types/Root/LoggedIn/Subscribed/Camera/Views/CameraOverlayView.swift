// CameraOverlayView.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import Combine
import CoreLocation
import PencilKit
import UIKit

final class CameraOverlayView: UIView {
    var cancellables = Set<AnyCancellable>()

    private let kButtonSize: CGFloat = 56
    private let kButtonPadding: CGFloat = 8
    private let kHackForKeyboardHeight: CGFloat = 55

    // Dedicated transparent container so only drawings + text are ever rendered into watermarks (never buttons/progress).
    private lazy var watermarkContainerView: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isOpaque = false
        v.backgroundColor = .clear
        v.clipsToBounds = true
        return v
    }()

    // Bottom right controls
    private lazy var musicButton: UIButton = {
        let b = UIButton(type: .custom)
        b.setImage(UIImage(systemName: "music.note"), for: .normal)
        b.accessibilityLabel = L10n.titleMusicSync
        b.floatButton()
        return b
    }()

    private let persistButton: UIButton = {
        let b = UIButton(type: .custom)
        b.setImage(UIImage(systemName: "lock.slash"), for: .normal)
        b.setImage(UIImage(systemName: "lock"), for: .selected)
        b.floatButton()
        return b
    }()

    private lazy var locationButton: UIButton = {
        let b = UIButton(type: .custom)
        b.setImage(UIImage(systemName: "location.slash"), for: .normal)
        b.setImage(UIImage(systemName: "location.fill"), for: .selected)
        b.floatButton()
        return b
    }()

    private lazy var textboxButton: UIButton = {
        let b = UIButton(type: .custom)
        b.setImage(UIImage(systemName: "keyboard"), for: .normal)
        b.floatButton()
        return b
    }()

    private lazy var flipButton: UIButton = {
        let b = UIButton(type: .custom)
        b.setImage(UIImage(systemName: "arrow.trianglehead.2.clockwise.rotate.90.camera"), for: .normal)
        b.floatButton()
        return b
    }()

    private lazy var canvasView: PKCanvasView = {
        let cv = PKCanvasView(frame: .zero)
        cv.translatesAutoresizingMaskIntoConstraints = false
        cv.isOpaque = false
        cv.backgroundColor = .clear
        cv.overrideUserInterfaceStyle = .light
        cv.drawingPolicy = .anyInput
        cv.delegate = self
        return cv
    }()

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

    private lazy var indeterminateProgressView: IndeterminateProgressView = {
        IndeterminateProgressView()
    }()

    private let annotationTextView = TextOverlayView()
    private var annotationTextViewWidth: NSLayoutConstraint!
    private var annotationTextViewHeight: NSLayoutConstraint!
    private let recordingProgressView = RecordProgressView()
    private var drawingToolsViewHeight: CGFloat = 340

    private lazy var bottomRightStackView: UIStackView = {
        let sv = UIStackView(arrangedSubviews: [musicButton, persistButton, locationButton, textboxButton, flipButton])
        sv.translatesAutoresizingMaskIntoConstraints = false
        sv.distribution = .fillEqually
        sv.spacing = UIStackView.spacingUseSystem
        return sv
    }()

    override init(frame _: CGRect) {
        super.init(frame: .zero)
        isOpaque = false
        translatesAutoresizingMaskIntoConstraints = false
        updateLocationButtonAppearance()
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if annotationTextView.text.isEmpty, bounds.width > 0 {
            annotationTextViewWidth.constant = max(120, bounds.width - 32)
        }
    }

    // MARK: - Watermark Snapshot

    func captureWatermarkImage() -> UIImage? {
        guard !isWatermarkClean() else { return nil }
        let wasFirstResponder = annotationTextView.isFirstResponder
        if wasFirstResponder {
            annotationTextView.resignFirstResponder()
        }
        watermarkContainerView.layoutIfNeeded()
        return watermarkContainerView.toImage
    }

    // MARK: - Actions

    @objc private func showMusicAction() {
        openEditor(in: .music)
    }

    @objc private func showTextbox() {
        openEditor(in: .keyboard)
    }

    private func openEditor(in state: EditState) {
        Haptics.play(.tap)
        if annotationTextView.inputAccessoryView == nil {
            annotationTextView.inputAccessoryView = KeyboardAccessoryView()
        }
        annotationTextView.delegate = self
        Current.editingSubject.value = state
        if !annotationTextView.isFirstResponder {
            annotationTextView.becomeFirstResponder()
        }
    }

    @objc private func togglePersistAction() {
        Haptics.play(.selection)
        persistButton.isSelected.toggle()
        Current.lockMeidaBetweenSendSubject.send(persistButton.isSelected)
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
        annotationTextView.resignFirstResponder()
        Haptics.play(.tap)
        Current.editingSubject.value = .none
    }

    @objc private func flipCameraAction() {
        guard Current.editingSubject.value == .none,
              !AVCaptureSession.movieFileOutput.isRecording else { return }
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

    private func updateLocationButtonAppearance() {
        let status = Current.locationManager.authorizationStatus
        let authorized = (status == .authorizedWhenInUse || status == .authorizedAlways)
        let enabled = authorized && Current.locationTaggingEnabledSubject.value
        locationButton.isSelected = enabled
        locationButton.tintColor = enabled ? .systemBlue : .label
    }

    func updateOverlay() {
        guard Current.editingSubject.value != .none else { return }
        Current.topLeftNavBarSubject.value = isWatermarkClean() ? .none : .clear
    }

    func isWatermarkClean() -> Bool {
        canvasView.drawing.bounds.isEmpty && annotationTextView.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    func updateGestureStack(for editState: EditState) {
        let enableTextTransforms = (editState == .keyboard)
        zoomTextRecognizer.isEnabled = enableTextTransforms
        rotateTextRecognizer.isEnabled = enableTextTransforms
        panTextRecognizer.isEnabled = enableTextTransforms
    }

    func resetWatermark() {
        annotationTextView.transform = .identity
        annotationTextView.text = ""
        annotationTextViewHeight.constant = 60
        if bounds.width > 0 {
            annotationTextViewWidth.constant = max(120, bounds.width - 32)
        }
        canvasView.drawing = PKDrawing()
    }
}

extension CameraOverlayView: UIGestureRecognizerDelegate {
    func gestureRecognizer(_: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith _: UIGestureRecognizer) -> Bool {
        true
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        if gestureRecognizer === dismissSingleTap || gestureRecognizer === flipCameraDoubleTap {
            if let touchedView = touch.view, touchedView is UIControl || touchedView.isDescendant(of: bottomRightStackView) {
                return false
            }
        }
        return true
    }
}

// MARK: - ViewBootstrappable

extension CameraOverlayView: ViewBootstrappable {
    func configureButtonTargets() {
        musicButton.addTarget(self, action: #selector(showMusicAction), for: .touchUpInside)
        persistButton.addTarget(self, action: #selector(togglePersistAction), for: .touchUpInside)
        locationButton.addTarget(self, action: #selector(toggleLocationAction), for: .touchUpInside)
        textboxButton.addTarget(self, action: #selector(showTextbox), for: .touchUpInside)
        flipButton.addTarget(self, action: #selector(flipCameraAction), for: .touchUpInside)
    }

    func configureViews() {
        [musicButton, persistButton, locationButton, textboxButton, flipButton].forEach { button in
            button.widthAnchor.constraint(equalToConstant: kButtonSize).isActive = true
            button.heightAnchor.constraint(equalToConstant: kButtonSize).isActive = true
        }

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

        addSubview(recordingProgressView)
        recordingProgressView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        recordingProgressView.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 12).isActive = true
        recordingProgressView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        recordingProgressView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true

        addSubview(bottomRightStackView)
        bottomRightStackView.widthAnchor.constraint(greaterThanOrEqualToConstant: kButtonSize).isActive = true
        bottomRightStackView.heightAnchor.constraint(equalToConstant: kButtonSize).isActive = true
        bottomRightStackView.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -kButtonPadding).isActive = true
        bottomRightStackView.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -kButtonPadding).isActive = true

        addSubview(indeterminateProgressView)
        indeterminateProgressView.heightAnchor.constraint(equalToConstant: 4).isActive = true
        indeterminateProgressView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        indeterminateProgressView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        indeterminateProgressView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true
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
            .publisher(for: UIResponder.keyboardWillShowNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] notification in
                guard let self,
                      let keyboardFrame = notification.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue else {
                    return
                }
                let height = keyboardFrame.cgRectValue.height
                if UIDevice.current.userInterfaceIdiom == .pad {
                    self.drawingToolsViewHeight = max(240, height - self.kHackForKeyboardHeight)
                } else {
                    self.drawingToolsViewHeight = max(240, height)
                }
            }
            .store(in: &cancellables)

        Current.editingSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] editState in
                guard let self else { return }
                switch editState {
                case .none:
                    Current.topLeftNavBarSubject.value = .menu
                    self.updateGestureStack(for: editState)
                    self.annotationTextView.resignFirstResponder()

                    Current.currentWatermarkSubject.send(self.captureWatermarkImage())

                    self.recordingProgressView.isHidden = false
                    self.indeterminateProgressView.isHidden = false
                    self.bottomRightStackView.isHidden = false

                    self.canvasView.isUserInteractionEnabled = false
                    self.annotationTextView.inputView = nil
                case .keyboard:
                    self.updateOverlay()
                    self.updateGestureStack(for: editState)

                    self.recordingProgressView.isHidden = true
                    self.indeterminateProgressView.isHidden = true
                    self.bottomRightStackView.isHidden = true

                    self.canvasView.isUserInteractionEnabled = false
                    self.annotationTextView.inputView = nil
                    self.annotationTextView.reloadInputViews()
                case .drawing:
                    self.updateOverlay()
                    self.updateGestureStack(for: editState)

                    self.recordingProgressView.isHidden = true
                    self.indeterminateProgressView.isHidden = true
                    self.bottomRightStackView.isHidden = true

                    self.canvasView.isUserInteractionEnabled = true
                    self.annotationTextView.inputView = DrawingToolsView(height: self.drawingToolsViewHeight)
                    self.annotationTextView.reloadInputViews()
                case .music:
                    self.updateGestureStack(for: editState)

                    self.recordingProgressView.isHidden = true
                    self.indeterminateProgressView.isHidden = true
                    self.bottomRightStackView.isHidden = true

                    self.canvasView.isUserInteractionEnabled = false
                    self.annotationTextView.inputView = MusicPlaybackView(height: self.drawingToolsViewHeight)
                    self.annotationTextView.reloadInputViews()
                case .clear:
                    Current.currentWatermarkSubject.send(nil)
                    self.resetWatermark()
                    self.updateOverlay()
                }
            }
            .store(in: &cancellables)

        Current.activeCameraSubject
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] position in
                guard let self, !UIAccessibility.isReduceMotionEnabled else { return }
                if position == .front {
                    self.flipButton.imageView?.addSymbolEffect(.rotate.clockwise.byLayer, options: .nonRepeating)
                } else {
                    self.flipButton.imageView?.addSymbolEffect(.rotate.counterClockwise.byLayer, options: .nonRepeating)
                }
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

        Current.drawingColorSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] color in
                self?.canvasView.tool = PKInkingTool(.pen, color: color.withAlphaComponent(0.8), width: 16)
            }
            .store(in: &cancellables)

        Current.mediaActionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] action in
                guard let self else { return }
                switch action {
                case .capturePhoto, .captureVideoEnd:
                    self.indeterminateProgressView.startAnimating()
                    AVCaptureSession.resetZoomToDefault()
                    if !Current.lockMeidaBetweenSendSubject.value {
                        self.resetWatermark()
                        self.updateOverlay()
                    }
                case .cancelMediaStart:
                    self.indeterminateProgressView.stopAnimating(withExitTransition: true, completion: nil)
                default:
                    break
                }
            }
            .store(in: &cancellables)

        Current.musicSyncSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] shouldSync in
                self?.musicButton.isSelected = shouldSync
                self?.musicButton.tintColor = shouldSync ? .systemPink : .label
            }
            .store(in: &cancellables)

        Current.cleanupSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] cleanup in
                guard let self else { return }
                switch cleanup {
                case .watermarked:
                    if !Current.lockMeidaBetweenSendSubject.value {
                        Current.currentWatermarkSubject.send(nil)
                    }
                case .cleanUp:
                    self.indeterminateProgressView.stopAnimating(withExitTransition: true, completion: nil)
                case .none:
                    break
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
