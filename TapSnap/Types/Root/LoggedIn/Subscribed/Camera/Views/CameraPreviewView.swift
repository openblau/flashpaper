// CameraPreviewView.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import UIKit

/// Pure 3D transform math for front/back camera flip transitions.
nonisolated enum CameraFlipGeometry {
    static let perspectiveDepth: CGFloat = -1.0 / 900.0
    static let midpointScale: CGFloat = 0.92
    static let turnOutDuration: TimeInterval = 0.12
    static let revealDuration: TimeInterval = 0.22
    static let reducedMotionFadeOutDuration: TimeInterval = 0.12
    static let reducedMotionFadeInDuration: TimeInterval = 0.20

    /// Symmetric flip direction: back → front flips right-to-left (`+1`), front → back flips back (`-1`).
    static func directionSign(for targetPosition: AVCaptureDevice.Position) -> CGFloat {
        targetPosition == .front ? 1.0 : -1.0
    }

    static func transform(angle: CGFloat, scale: CGFloat) -> CATransform3D {
        var t = CATransform3DIdentity
        t.m34 = perspectiveDepth
        t = CATransform3DRotate(t, angle, 0, 1, 0)
        t = CATransform3DScale(t, scale, scale, 1)
        return t
    }
}

/// Hosts `AVCaptureVideoPreviewLayer` directly as its backing layer so 3D flip transforms stay locked to bounds.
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

    /// Clips the 3D flipping preview so perspective edges never bleed over the contacts grid below.
    private let previewStageView: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.backgroundColor = .black
        v.clipsToBounds = true
        return v
    }()

    private let previewHostView: VideoPreviewHostView = {
        let v = VideoPreviewHostView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.backgroundColor = .black
        return v
    }()

    private let flipBlurView: UIVisualEffectView = {
        let v = UIVisualEffectView(effect: UIBlurEffect(style: .systemThinMaterialDark))
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isUserInteractionEnabled = false
        v.alpha = 0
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
    private var activeFlipAnimator: UIViewPropertyAnimator?
    private var activeAnimatorContinuation: CheckedContinuation<Void, Never>?
    private var activeFlipTask: Task<Void, Never>?
    private var flipGeneration: UInt64 = 0

    init(session: AVCaptureSession) {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .black
        clipsToBounds = true

        previewHostView.previewLayer?.session = session
        previewHostView.previewLayer?.videoGravity = .resizeAspectFill
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override var intrinsicContentSize: CGSize {
        CGSize(width: UIView.noIntrinsicMetric, height: previewHostView.bounds.height)
    }

    var isFlipBlurVisible: Bool {
        flipBlurView.alpha > 0.01
    }

    var previewLayerTransform: CATransform3D {
        previewHostView.layer.transform
    }

    func captureCurrentWatermarkImage() -> UIImage? {
        cameraOverlay.captureWatermarkImage()
    }

    func flash() {
        flashView.alpha = 1
        UIView.animate(withDuration: 0.25,
                       delay: 0,
                       options: .curveEaseOut) {
            self.flashView.alpha = 0
        }
    }

    /// Flips only the camera preview layer between front and back cameras while keeping overlays anchored.
    /// Runs `performSwitch` concurrently with the first half of the flip so hardware reconfiguration is bridged seamlessly.
    func animateCameraFlip(to targetPosition: AVCaptureDevice.Position,
                           reduceMotion: Bool = UIAccessibility.isReduceMotionEnabled,
                           performSwitch: @escaping @Sendable () async -> Void) {
        flipGeneration &+= 1
        let currentGeneration = flipGeneration

        interruptActiveFlip()

        flipHaptic.prepare()
        flipHaptic.impactOccurred()

        activeFlipTask = Task { @MainActor [weak self] in
            guard let self else { return }
            if reduceMotion {
                await self.runReducedMotionFlip(generation: currentGeneration, performSwitch: performSwitch)
            } else {
                await self.run3DFlip(to: targetPosition, generation: currentGeneration, performSwitch: performSwitch)
            }
        }
    }

    // MARK: - Private Flip Choreography

    private func interruptActiveFlip() {
        // Capture live presentation state before stopping so re-targeted flips animate continuously.
        if let liveTransform = previewHostView.layer.presentation()?.transform {
            previewHostView.layer.transform = liveTransform
        }
        if let liveBlurOpacity = flipBlurView.layer.presentation()?.opacity {
            flipBlurView.alpha = CGFloat(liveBlurOpacity)
        }

        activeFlipTask?.cancel()
        activeFlipTask = nil

        if let animator = activeFlipAnimator {
            activeFlipAnimator = nil
            animator.stopAnimation(true)
        }
        if let continuation = activeAnimatorContinuation {
            activeAnimatorContinuation = nil
            continuation.resume()
        }
    }

    private func run3DFlip(to targetPosition: AVCaptureDevice.Position,
                           generation: UInt64,
                           performSwitch: @escaping @Sendable () async -> Void) async {
        let sign = CameraFlipGeometry.directionSign(for: targetPosition)
        let halfTurn = sign * (.pi / 2)

        // Start hardware camera switch immediately on frame 0 in parallel with turning edge-on.
        async let hardwareSwitch: Void = performSwitch()

        // Phase 1: Turn preview edge-on (0 → ±90°) with subtle depth pull-back and blur veil.
        let turnOutAnimator = UIViewPropertyAnimator(
            duration: CameraFlipGeometry.turnOutDuration,
            curve: .linear
        ) { [weak self] in
            guard let self else { return }
            self.previewHostView.layer.transform = CameraFlipGeometry.transform(
                angle: halfTurn,
                scale: CameraFlipGeometry.midpointScale
            )
            self.flipBlurView.alpha = 1
        }
        await runAnimator(turnOutAnimator)

        // Wait for the camera hardware switch to finish committing before revealing the new lens.
        await hardwareSwitch
        guard generation == flipGeneration, !Task.isCancelled else { return }

        // Crossing edge-on (invisible): flip to the opposite side so the incoming feed rotates right-side-up.
        UIView.performWithoutAnimation {
            self.previewHostView.layer.transform = CameraFlipGeometry.transform(
                angle: -halfTurn,
                scale: CameraFlipGeometry.midpointScale
            )
        }

        // Phase 2: Reveal new camera (-90° → 0°) with strong ease-out cubic-bezier(0.23, 1, 0.32, 1).
        let revealTiming = UICubicTimingParameters(
            controlPoint1: CGPoint(x: 0.23, y: 1.0),
            controlPoint2: CGPoint(x: 0.32, y: 1.0)
        )
        let revealAnimator = UIViewPropertyAnimator(
            duration: CameraFlipGeometry.revealDuration,
            timingParameters: revealTiming
        )
        revealAnimator.addAnimations { [weak self] in
            guard let self else { return }
            self.previewHostView.layer.transform = CATransform3DIdentity
            self.flipBlurView.alpha = 0
        }
        await runAnimator(revealAnimator)

        guard generation == flipGeneration else { return }
        previewHostView.layer.transform = CATransform3DIdentity
        flipBlurView.alpha = 0
        activeFlipAnimator = nil
    }

    private func runReducedMotionFlip(generation: UInt64,
                                      performSwitch: @escaping @Sendable () async -> Void) async {
        previewHostView.layer.transform = CATransform3DIdentity
        async let hardwareSwitch: Void = performSwitch()

        let fadeOut = UIViewPropertyAnimator(
            duration: CameraFlipGeometry.reducedMotionFadeOutDuration,
            curve: .easeOut
        ) { [weak self] in
            self?.flipBlurView.alpha = 1
        }
        await runAnimator(fadeOut)

        await hardwareSwitch
        guard generation == flipGeneration, !Task.isCancelled else { return }

        let fadeIn = UIViewPropertyAnimator(
            duration: CameraFlipGeometry.reducedMotionFadeInDuration,
            curve: .easeOut
        ) { [weak self] in
            self?.flipBlurView.alpha = 0
        }
        await runAnimator(fadeIn)

        guard generation == flipGeneration else { return }
        flipBlurView.alpha = 0
        activeFlipAnimator = nil
    }

    private func runAnimator(_ animator: UIViewPropertyAnimator) async {
        activeFlipAnimator = animator
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            activeAnimatorContinuation = continuation
            animator.addCompletion { [weak self] _ in
                guard let self,
                      self.activeFlipAnimator === animator,
                      let pending = self.activeAnimatorContinuation else {
                    return
                }
                self.activeFlipAnimator = nil
                self.activeAnimatorContinuation = nil
                pending.resume()
            }
            animator.startAnimation()
        }
    }
}

// MARK: - ViewBootstrappable

extension CameraPreviewView: ViewBootstrappable {
    func configureViews() {
        addSubview(previewStageView)
        previewStageView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        previewStageView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        previewStageView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        previewStageView.trailingAnchor.constraint(equalTo: trailingAnchor).isActive = true

        previewStageView.addSubview(previewHostView)
        previewHostView.topAnchor.constraint(equalTo: previewStageView.topAnchor).isActive = true
        previewHostView.bottomAnchor.constraint(equalTo: previewStageView.bottomAnchor).isActive = true
        previewHostView.leadingAnchor.constraint(equalTo: previewStageView.leadingAnchor).isActive = true
        previewHostView.trailingAnchor.constraint(equalTo: previewStageView.trailingAnchor).isActive = true

        previewHostView.addSubview(flipBlurView)
        flipBlurView.topAnchor.constraint(equalTo: previewHostView.topAnchor).isActive = true
        flipBlurView.bottomAnchor.constraint(equalTo: previewHostView.bottomAnchor).isActive = true
        flipBlurView.leadingAnchor.constraint(equalTo: previewHostView.leadingAnchor).isActive = true
        flipBlurView.trailingAnchor.constraint(equalTo: previewHostView.trailingAnchor).isActive = true

        // Keep overlay and shutter flash strictly in front of the 3D-rotating preview plane.
        cameraOverlay.layer.zPosition = 1000
        flashView.layer.zPosition = 1100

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
