// PlaybackCardStack.swift
// Copyright (c) 2026 Flashpaper, LLC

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
        return Self.exitPoint(along: projected, in: size)
    }

    static func exitPoint(along direction: CGPoint, in size: CGSize) -> CGPoint {
        // A spun portrait card is much wider than the screen. Allow for the
        // half-diagonal and the shadow on whichever edge the card crosses first.
        let radius = hypot(size.width, size.height) / 2 + 36
        let x = (size.width / 2 + radius) / max(0.001, abs(direction.x))
        let y = (size.height / 2 + radius) / max(0.001, abs(direction.y))
        let distance = min(x, y)
        return CGPoint(x: direction.x * distance, y: direction.y * distance)
    }
}

/// Points are measured from the center of the deck. A drag rotates around
/// the finger. Once released the card spins freely about its own center.
struct PlaybackCardMotion {
    let size: CGSize
    let grip: CGPoint

    func lift(for drag: CGPoint) -> CGFloat {
        min(1, hypot(drag.x, drag.y) / max(1, min(size.width, size.height) * 0.55))
    }

    private func spin(along direction: CGPoint) -> CGFloat {
        // The signed lever arm is the cross product of the grip and travel.
        // Give a centered swipe a little leverage so it still rolls.
        func arm(_ value: CGFloat) -> CGFloat {
            let strength = 0.65 + 0.35 * min(1, abs(value))
            return value < 0 ? -strength : strength
        }
        let x = arm(grip.x / max(1, size.width / 2))
        let y = arm(-grip.y / max(1, size.height / 2))
        return max(-1, min(1, x * direction.y + y * direction.x))
    }

    private func rotation(along travel: CGPoint, roll: CGFloat, tilt: CGFloat, scale: CGFloat) -> CATransform3D {
        let distance = max(1, hypot(travel.x, travel.y))
        let direction = CGPoint(x: travel.x / distance, y: travel.y / distance)
        var pose = CATransform3DIdentity
        pose.m34 = -1 / max(1, max(size.width, size.height) * 2.5)
        // Tip the leading edge toward the viewer and turn the face in its plane.
        pose = CATransform3DRotate(pose, tilt, direction.y, -direction.x, 0)
        pose = CATransform3DRotate(pose, roll * spin(along: direction), 0, 0, 1)
        return CATransform3DScale(pose, scale, scale, 1)
    }

    func drag(_ offset: CGPoint) -> CATransform3D {
        let amount = lift(for: offset)
        guard amount > 0 else { return CATransform3DIdentity }
        let pose = rotation(along: offset, roll: 0.39 * amount, tilt: 0.31 * amount, scale: 1 - 0.055 * amount)
        let aroundGrip = CATransform3DTranslate(pose, -grip.x, -grip.y, 0)
        let move = CATransform3DMakeTranslation(grip.x + offset.x, grip.y + offset.y, 0)
        return CATransform3DConcat(aroundGrip, move)
    }

    func flight(to destination: CGPoint, speed: CGFloat) -> CATransform3D {
        let energy = min(1, speed / 2200)
        let pose = rotation(along: destination, roll: 1.02 + energy * 0.52,
                            tilt: 0.66 + energy * 0.26, scale: 0.82)
        return CATransform3DConcat(pose, CATransform3DMakeTranslation(destination.x, destination.y, 0))
    }
}

struct PlaybackDragFeedback {
    static let homeRadius: CGFloat = 1
    private var lastPulse: TimeInterval = -.infinity
    private var lastStep = 0
    private var crossedThreshold = false
    private(set) var didMove = false

    mutating func update(distance: CGFloat, in size: CGSize, now: TimeInterval) -> Haptics.Cue? {
        let threshold = PlaybackFlick.distanceThreshold(in: size)
        guard threshold > 0 else { return nil }
        // A slow reversal can put the card back before the finger lifts.
        if didMove, distance <= Self.homeRadius {
            self = PlaybackDragFeedback()
            return .settle
        }
        let progress = distance / threshold
        // Require a deliberate pull back before rearming the threshold.
        if crossedThreshold {
            guard progress < 0.8 else { return nil }
            crossedThreshold = false
            lastPulse = now
            return .selection
        }
        guard distance >= 6 else { return nil }
        let lifting = !didMove
        didMove = true
        if progress >= 1 {
            crossedThreshold = true
            lastPulse = now
            return .threshold
        }

        // One crisp pickup, then lighter ticks as the card slides away.
        let step = 1 + Int(progress * 4)
        guard step > lastStep else { return nil }
        lastStep = step
        guard now - lastPulse >= 0.065 else { return nil }
        lastPulse = now
        return lifting ? .pluck : .drag(0.08 + CGFloat(step) * 0.07)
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
    private var landingLink: CADisplayLink?
    private var grip: CGPoint = .zero
    private var translation: CGPoint = .zero

    override init(frame: CGRect) {
        super.init(frame: frame)
        for container in [back, front] {
            container.translatesAutoresizingMaskIntoConstraints = false
            addSubview(container)
            NSLayoutConstraint.activate([
                container.topAnchor.constraint(equalTo: topAnchor),
                container.bottomAnchor.constraint(equalTo: bottomAnchor),
                container.leadingAnchor.constraint(equalTo: leadingAnchor),
                container.trailingAnchor.constraint(equalTo: trailingAnchor),
            ])
        }
        front.layer.shadowColor = UIColor.black.cgColor
        front.layer.shadowRadius = 18
        front.layer.shadowOffset = CGSize(width: 0, height: 6)
        back.backgroundColor = .secondarySystemBackground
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
        front.subviews.filter { $0 !== card }.forEach { $0.removeFromSuperview() }
        front.addSubview(card)
        card.clipsToBounds = true
        card.layer.cornerCurve = .continuous
        card.layer.cornerRadius = 0
        card.frame = front.bounds
        card.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        setPreview(preview)
        revealNext(progress: 0)
    }

    // An arrival can fill the empty space behind a moving card. Leave its
    // transform, animation, and the current reveal progress untouched.
    func setPreview(_ preview: UIView?) {
        if let preview, preview.superview === back { return }
        back.subviews.forEach { $0.removeFromSuperview() }
        back.isHidden = preview == nil
        if let preview {
            back.addSubview(preview)
            preview.frame = back.bounds
            preview.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        }
    }

    func gestureRecognizer(_: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
        var view = touch.view
        while let current = view, current !== self {
            if current is UIControl { return false }
            view = current.superview
        }
        guard !isAdvancing else { return false }
        Haptics.prepareCardImpact()
        return true
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window == nil { endLandingWatch(landed: false) }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        // Keep even the receding edge in front of the next tap during the 3D turn.
        front.layer.zPosition = hypot(bounds.width, bounds.height)
        // A fixed outline avoids asking Core Animation to trace live video and maps.
        front.layer.shadowPath = UIBezierPath(roundedRect: front.bounds, cornerRadius: 22).cgPath
    }

    private var displayedTranslation: CGPoint? {
        guard let moving = front.layer.presentation(), let parent = layer.presentation() else { return nil }
        let point = CGPoint(x: bounds.midX + grip.x, y: bounds.midY + grip.y)
        let current = moving.convert(point, to: parent)
        return CGPoint(x: current.x - point.x, y: current.y - point.y)
    }

    @objc private func handlePan(_ pan: UIPanGestureRecognizer) {
        switch pan.state {
        case .began:
            let delta = pan.translation(in: self)
            if returnAnimator != nil {
                // Catch the returning card at its displayed position, including its tilt.
                if let offset = displayedTranslation {
                    pan.setTranslation(CGPoint(x: offset.x + delta.x, y: offset.y + delta.y), in: self)
                }
            } else {
                let touch = pan.location(in: self)
                grip = CGPoint(x: touch.x - delta.x - bounds.midX, y: touch.y - delta.y - bounds.midY)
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
        if returnAnimator != nil { interruptReturn() }
        self.translation = translation
        let motion = PlaybackCardMotion(size: bounds.size, grip: grip)
        let reduced = UIAccessibility.isReduceMotionEnabled
        front.layer.transform = reduced ? CATransform3DMakeTranslation(translation.x, translation.y, 0)
                                        : motion.drag(translation)
        let lift = motion.lift(for: translation)
        setLift(reduced ? 0 : min(1, lift * 2))
        let distance = hypot(translation.x, translation.y)
        if let cue = dragFeedback.update(distance: distance, in: bounds.size, now: CACurrentMediaTime()) {
            onFeedback(cue)
        }
        revealNext(progress: lift * 0.8)
    }

    func release(velocity: CGPoint, cancelled: Bool = false) {
        guard !isAdvancing, returnAnimator == nil else { return }
        let flick = PlaybackFlick(translation: translation, velocity: velocity)
        if !cancelled, let destination = flick.destination(in: bounds.size) {
            advance(toward: destination, velocity: velocity)
            return
        }

        let reduced = UIAccessibility.isReduceMotionEnabled
        let animator = spring(to: .zero, velocity: velocity, duration: reduced ? 0.16 : 0.34,
                              damping: reduced ? 1 : 0.76)
        animator.addAnimations {
            self.front.layer.transform = CATransform3DIdentity
            self.setLift(0)
            self.revealNext(progress: 0)
        }
        animator.addCompletion { [weak self] position in
            guard let self else { return }
            self.returnAnimator = nil
            self.translation = .zero
            self.grip = .zero
            self.dragFeedback = PlaybackDragFeedback()
            self.endLandingWatch(landed: position == .end)
        }
        returnAnimator = animator
        if dragFeedback.didMove, window != nil {
            Haptics.prepareCardImpact()
            let link = CADisplayLink(target: self, selector: #selector(checkLanding))
            landingLink = link
            link.add(to: .main, forMode: .common)
        }
        animator.startAnimation()
    }

    @objc private func checkLanding() {
        guard let offset = displayedTranslation else { return }
        // Detect the first contact, including a frame that skips past zero.
        let remaining = offset.x * translation.x + offset.y * translation.y
        if remaining <= PlaybackDragFeedback.homeRadius * hypot(translation.x, translation.y) {
            dragFeedback = PlaybackDragFeedback()
            endLandingWatch(landed: true)
        }
    }

    private func endLandingWatch(landed: Bool) {
        guard let landingLink else { return }
        landingLink.invalidate()
        self.landingLink = nil
        if landed { onFeedback(.settle) }
    }

    private func interruptReturn() {
        endLandingWatch(landed: false)
        returnAnimator?.stopAnimation(true)
        returnAnimator = nil
    }

    private func spring(to end: CGPoint, velocity: CGPoint, duration: TimeInterval,
                        damping: CGFloat) -> UIViewPropertyAnimator {
        let dx = end.x - translation.x
        let dy = end.y - translation.y
        let projected = (dx * velocity.x + dy * velocity.y) / max(1, dx * dx + dy * dy)
        let speed = UIAccessibility.isReduceMotionEnabled ? 0 : max(-4, min(12, projected))
        let timing = UISpringTimingParameters(dampingRatio: damping, initialVelocity: CGVector(dx: speed, dy: speed))
        return UIViewPropertyAnimator(duration: duration, timingParameters: timing)
    }

    func prepareForDismissal() {
        isAdvancing = true
        interruptReturn()
        isUserInteractionEnabled = false
        accessibilityElementsHidden = true
    }

    func advance() {
        let destination = PlaybackFlick.exitPoint(along: CGPoint(x: -1, y: -0.18), in: bounds.size)
        advance(toward: destination, velocity: .zero)
    }

    private func advance(toward destination: CGPoint, velocity: CGPoint) {
        guard !isAdvancing else { return }
        isAdvancing = true
        interruptReturn()
        onFeedback(.flick)
        let reduced = UIAccessibility.isReduceMotionEnabled
        let speed = hypot(velocity.x, velocity.y)
        let motion = PlaybackCardMotion(size: bounds.size, grip: grip)
        let duration = reduced ? 0.16 : max(0.34, 0.49 - speed / 16000)
        let animator = spring(to: destination, velocity: velocity, duration: duration, damping: 1)
        animator.addAnimations {
            if reduced {
                self.front.alpha = 0
            } else {
                self.front.layer.transform = motion.flight(to: destination, speed: speed)
                self.setLift(1)
            }
            self.revealNext(progress: 1)
        }
        // Decide whether the deck is empty only when the card has left the screen.
        animator.addCompletion { [weak self] _ in self?.onAdvance?() }
        animator.startAnimation()
    }

    private func setLift(_ amount: CGFloat) {
        front.subviews.first?.layer.cornerRadius = 22 * amount
        front.layer.shadowOpacity = Float(amount) * 0.42
    }

    private func revealNext(progress: CGFloat) {
        back.alpha = 0.58 + 0.42 * progress
    }
}
