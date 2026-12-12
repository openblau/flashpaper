// PlaybackCardStack.swift
// Copyright (c) 2026 Tapsnap, LLC

import UIKit

struct PlaybackFlick {
    let translation: CGPoint
    let velocity: CGPoint

    static func distanceThreshold(in size: CGSize) -> CGFloat {
        min(200, min(size.width, size.height) * 0.42)
    }

    func destination(in size: CGSize) -> CGPoint? {
        guard size.width > 0, size.height > 0 else { return nil }
        let distance = hypot(translation.x, translation.y)
        guard distance >= 14 else { return nil }

        // Pulling back toward the center cancels even a long drag.
        let outwardSpeed = (translation.x * velocity.x + translation.y * velocity.y) / distance
        let threshold = Self.distanceThreshold(in: size)
        let projectionTime = 0.2
        guard outwardSpeed > -250, distance + max(0, outwardSpeed) * projectionTime >= threshold else { return nil }

        let projected = CGPoint(x: translation.x + velocity.x * projectionTime, y: translation.y + velocity.y * projectionTime)
        let progress = max(abs(projected.x) / size.width, abs(projected.y) / size.height)
        guard progress > 0 else { return nil }
        // Clear the screen on the first axis the card crosses, including the rotated corners.
        return CGPoint(x: projected.x * 1.35 / progress, y: projected.y * 1.35 / progress)
    }
}

struct PlaybackDragFeedback {
    private var lastPulse: TimeInterval = -.infinity
    private var lastStep = 0
    private var crossedThreshold = false
    private(set) var didMove = false

    mutating func update(distance: CGFloat, in size: CGSize, now: TimeInterval) -> Haptics.Cue? {
        let threshold = PlaybackFlick.distanceThreshold(in: size)
        guard threshold > 0 else { return nil }
        let progress = distance / threshold
        // Require a deliberate pull back before rearming the threshold.
        if crossedThreshold {
            guard progress < 0.8 else { return nil }
            crossedThreshold = false
            lastPulse = now
            return .selection
        }
        guard distance >= 8 else { return nil }
        didMove = true
        if progress >= 1 {
            crossedThreshold = true
            lastPulse = now
            return .threshold
        }

        // Four increasingly firm steps, with no repeated pulses while held still.
        let step = 1 + Int(progress * 4)
        guard step > lastStep else { return nil }
        lastStep = step
        guard now - lastPulse >= 0.065 else { return nil }
        lastPulse = now
        return .drag(0.15 + CGFloat(step) * 0.1)
    }
}

final class PlaybackCardStack: UIView, UIGestureRecognizerDelegate {
    var onAdvance: (() -> Void)?
    var onFeedback: @MainActor (Haptics.Cue) -> Void = Haptics.play
    private(set) var isAdvancing = false
    private var dragFeedback = PlaybackDragFeedback()
    private let front = UIView()
    private let back = UIView()
    private var returnAnimator: UIViewPropertyAnimator?

    override init(frame: CGRect) {
        super.init(frame: frame)
        for container in [back, front] {
            container.translatesAutoresizingMaskIntoConstraints = false
            container.clipsToBounds = true
            container.backgroundColor = .secondarySystemBackground
            addSubview(container)
            NSLayoutConstraint.activate([
                container.topAnchor.constraint(equalTo: topAnchor),
                container.bottomAnchor.constraint(equalTo: bottomAnchor),
                container.leadingAnchor.constraint(equalTo: leadingAnchor),
                container.trailingAnchor.constraint(equalTo: trailingAnchor),
            ])
        }
        back.isUserInteractionEnabled = false
        back.accessibilityElementsHidden = true

        let pan = UIPanGestureRecognizer(target: self, action: #selector(handlePan))
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        addGestureRecognizer(pan)
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func show(_ card: UIView, over preview: UIView?) {
        // Only the content moves between stacks. The next controller hasn't appeared yet.
        front.addSubview(card)
        card.frame = front.bounds
        card.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        back.subviews.forEach { $0.removeFromSuperview() }
        back.isHidden = preview == nil
        if let preview {
            back.addSubview(preview)
            preview.frame = back.bounds
            preview.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        }
        revealNext(progress: 0)
    }

    func gestureRecognizer(_: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        var view = touch.view
        while let current = view, current !== self {
            if current is UIControl { return false }
            view = current.superview
        }
        return !isAdvancing
    }

    @objc private func handlePan(_ pan: UIPanGestureRecognizer) {
        switch pan.state {
        case .began:
            if let animator = returnAnimator {
                let position = front.layer.presentation()?.affineTransform() ?? front.transform
                animator.stopAnimation(true)
                returnAnimator = nil
                pan.setTranslation(CGPoint(x: position.tx, y: position.ty), in: self)
            }
            fallthrough
        case .changed:
            track(pan.translation(in: self))
        case .ended:
            track(pan.translation(in: self))
            release(velocity: pan.velocity(in: self))
        case .cancelled, .failed:
            release(velocity: .zero, cancelled: true)
        default:
            break
        }
    }

    func track(_ translation: CGPoint) {
        guard !isAdvancing else { return }
        front.transform = transform(for: translation)
        let distance = hypot(translation.x, translation.y)
        if let cue = dragFeedback.update(distance: distance, in: bounds.size, now: CACurrentMediaTime()) {
            onFeedback(cue)
        }
        revealNext(progress: min(1, distance / max(1, bounds.width * 0.75)))
    }

    func release(velocity: CGPoint, cancelled: Bool = false) {
        guard !isAdvancing else { return }
        let translation = CGPoint(x: front.transform.tx, y: front.transform.ty)
        let flick = PlaybackFlick(translation: translation, velocity: velocity)
        if !cancelled, let destination = flick.destination(in: bounds.size) {
            advance(toward: destination, speed: hypot(velocity.x, velocity.y))
            return
        }

        let shouldSettle = dragFeedback.didMove
        dragFeedback = PlaybackDragFeedback()
        let reduced = UIAccessibility.isReduceMotionEnabled
        let remaining = max(1, hypot(translation.x, translation.y))
        let speed = reduced ? 0 : -(translation.x * velocity.x + translation.y * velocity.y) / (remaining * remaining)
        let spring = UISpringTimingParameters(dampingRatio: reduced ? 1 : 0.84,
                                              initialVelocity: CGVector(dx: speed, dy: speed))
        let animator = UIViewPropertyAnimator(duration: reduced ? 0.18 : 0.38, timingParameters: spring)
        animator.addAnimations {
            self.front.transform = .identity
            self.revealNext(progress: 0)
        }
        animator.addCompletion { [weak self] position in
            guard let self else { return }
            self.returnAnimator = nil
            if position == .end, shouldSettle, !self.isAdvancing {
                self.onFeedback(.settle)
            }
        }
        returnAnimator = animator
        animator.startAnimation()
    }

    func advance() {
        advance(toward: CGPoint(x: -bounds.width * 1.35, y: 0), speed: 0)
    }

    private func advance(toward destination: CGPoint, speed: CGFloat) {
        guard !isAdvancing else { return }
        isAdvancing = true
        onFeedback(.flick)
        returnAnimator?.stopAnimation(true)
        returnAnimator = nil
        let reduced = UIAccessibility.isReduceMotionEnabled
        let duration = reduced ? 0.16 : max(0.16, 0.30 - speed / 16000)
        UIView.animate(withDuration: duration, delay: 0, options: [.beginFromCurrentState, .curveEaseOut]) {
            if reduced {
                self.front.alpha = 0
            } else {
                self.front.transform = self.transform(for: destination)
            }
            self.revealNext(progress: 1)
        } completion: { [weak self] _ in
            guard let self, !self.back.isHidden else { return }
            self.onAdvance?()
        }
        // Dissolve back to the camera as the last card leaves.
        if back.isHidden { onAdvance?() }
    }

    private func transform(for offset: CGPoint) -> CGAffineTransform {
        let tilt = UIAccessibility.isReduceMotionEnabled ? 0 : min(1, max(-1, offset.x / max(1, bounds.width))) * 0.16
        return CGAffineTransform(translationX: offset.x, y: offset.y).rotated(by: tilt)
    }

    private func revealNext(progress: CGFloat) {
        back.alpha = 0.58 + 0.42 * progress
    }
}
