// CameraPreviewView.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import UIKit

private final class VideoPreviewHostView: UIView {
    override class var layerClass: AnyClass {
        AVCaptureVideoPreviewLayer.self
    }

    var previewLayer: AVCaptureVideoPreviewLayer? {
        layer as? AVCaptureVideoPreviewLayer
    }
}

final class CameraPreviewView: UIView {
    private let cameraOverlay = CameraOverlayView()

    private let previewHostView: VideoPreviewHostView = {
        let v = VideoPreviewHostView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.backgroundColor = .black
        return v
    }()

    private let flipBlurView: UIVisualEffectView = {
        let v = UIVisualEffectView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isUserInteractionEnabled = false
        return v
    }()

    private lazy var flashView: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isUserInteractionEnabled = false
        v.alpha = 0
        v.backgroundColor = .white
        return v
    }()

    private let flipHaptic = UIImpactFeedbackGenerator(style: .light)
    private var activeFlipTask: Task<Void, Never>?
    var onWindowChange: (() -> Void)?

    var previewLayer: AVCaptureVideoPreviewLayer? {
        previewHostView.previewLayer
    }

    init(session: AVCaptureSession) {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .black
        clipsToBounds = true

        previewHostView.previewLayer?.session = session
        previewHostView.previewLayer?.videoGravity = .resizeAspectFill
        bootstrap()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil {
            onWindowChange?()
        }
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override var intrinsicContentSize: CGSize {
        CGSize(width: UIView.noIntrinsicMetric, height: previewHostView.bounds.height)
    }

    var isFlipBlurVisible: Bool {
        flipBlurView.effect != nil
    }

    var previewLayerTransform: CATransform3D {
        previewHostView.layer.transform
    }

    func prepareCapture(for group: CKRecord?) -> (sensors: CaptureSensors, watermark: UIImage?) {
        cameraOverlay.prepareCapture(for: group)
    }

    var sensorControls: GroupSensorControls { cameraOverlay.sensors }

    func setSensorsActive(_ active: Bool) {
        cameraOverlay.sensors.setActive(active)
    }

    func clearEdits() {
        cameraOverlay.clearEdits()
    }

    func flash() {
        flashView.alpha = 1
        UIView.animate(withDuration: 0.25,
                       delay: 0,
                       options: .curveEaseOut) {
            self.flashView.alpha = 0
        }
    }

    /// Leave the live preview full-size. The blur overlaps the hardware switch.
    func animateCameraFlip(reduceMotion: Bool = UIAccessibility.isReduceMotionEnabled,
                           performSwitch: @escaping @MainActor () async -> Void) {
        activeFlipTask?.cancel()
        flipHaptic.impactOccurred()
        UIView.animate(withDuration: reduceMotion ? 0 : 0.055, delay: 0,
                       options: [.beginFromCurrentState, .allowUserInteraction, .curveEaseOut]) {
            self.flipBlurView.effect = UIBlurEffect(style: reduceMotion ? .systemUltraThinMaterialDark : .systemThinMaterialDark)
        }
        activeFlipTask = Task { [weak self] in
            guard !Task.isCancelled else { return }
            await performSwitch()
            guard let self, !Task.isCancelled else { return }
            UIView.animate(withDuration: reduceMotion ? 0 : 0.09, delay: 0,
                           options: [.beginFromCurrentState, .allowUserInteraction, .curveEaseOut]) {
                self.flipBlurView.effect = nil
            }
            self.activeFlipTask = nil
            self.flipHaptic.prepare()
        }
    }
}

// MARK: - ViewBootstrappable

extension CameraPreviewView: ViewBootstrappable {
    func configureViews() {
        addSubview(previewHostView)
        previewHostView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        previewHostView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        previewHostView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        previewHostView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true

        addSubview(flipBlurView)
        flipBlurView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        flipBlurView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        flipBlurView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        flipBlurView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true

        addSubview(cameraOverlay)
        cameraOverlay.topAnchor.constraint(equalTo: topAnchor).isActive = true
        cameraOverlay.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        cameraOverlay.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        cameraOverlay.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true

        addSubview(flashView)
        flashView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        flashView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        flashView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        flashView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true
    }
}
