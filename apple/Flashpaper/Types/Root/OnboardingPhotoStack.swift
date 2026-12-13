// OnboardingPhotoStack.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

enum OnboardingStep: Int, CaseIterable {
    case iCloud, camera, microphone, notifications, location, motion, weather

    var photo: UIImage {
        switch self {
        case .iCloud: UIImage(resource: .flashpaperCloud)
        case .camera: UIImage(resource: .flashpaperCamera)
        case .microphone: UIImage(resource: .flashpaperMicrophone)
        case .notifications: UIImage(resource: .flashpaperNotification)
        case .location: UIImage(resource: .flashpaperBridge)
        case .motion: UIImage(resource: .flashpaperDrive)
        case .weather: UIImage(resource: .flashpaperStorm)
        }
    }

    var light: UIColor {
        switch self {
        case .iCloud, .camera: .systemBlue
        case .microphone: .systemIndigo
        case .notifications: .systemPink
        case .location: .systemOrange
        case .motion: .systemGreen
        case .weather: .systemPurple
        }
    }
}

/// Each image keeps its identity as it moves between the foreground and the four outer positions.
final class OnboardingPhotoStack: UIView {
    static let transitionDuration = 0.52

    private struct Pose {
        let offsetX, offsetY, scale, roll, yaw: CGFloat
    }

    private static let poses = [
        Pose(offsetX: 0, offsetY: -0.035, scale: 1, roll: -0.042, yaw: 0.08),
        Pose(offsetX: 0.385, offsetY: -0.125, scale: 0.55, roll: 0.15, yaw: -0.34),
        Pose(offsetX: 0.345, offsetY: 0.238, scale: 0.43, roll: -0.10, yaw: -0.20),
        Pose(offsetX: -0.372, offsetY: 0.165, scale: 0.54, roll: 0.13, yaw: 0.24),
        Pose(offsetX: -0.363, offsetY: -0.226, scale: 0.46, roll: -0.17, yaw: 0.30)
    ]

    private let step: OnboardingStep
    private let tiles = OnboardingStep.allCases.map { Photo(image: $0.photo) }
    private let badge = UIVisualEffectView(effect: UIGlassEffect(style: .regular))
    private let symbolView: UIImageView

    init(step: OnboardingStep, symbol: UIImage?) {
        self.step = step
        symbolView = UIImageView(image: symbol)
        super.init(frame: .zero)
        isUserInteractionEnabled = false
        accessibilityElementsHidden = true
        tiles.forEach(addSubview)
        // Keep the glass and the center photo clear of the tilted planes behind them.
        tiles[step.rawValue].layer.zPosition = 48
        badge.layer.zPosition = 96

        badge.cornerConfiguration = .capsule()
        symbolView.contentMode = .center
        symbolView.tintColor = step.light
        badge.contentView.addSubview(symbolView)
        addSubview(badge)
        NotificationCenter.default.addObserver(
            self, selector: #selector(updateMotion),
            name: UIAccessibility.reduceMotionStatusDidChangeNotification, object: nil
        )
    }

    required init?(coder _: NSCoder) { nil }

    private var unit: CGFloat { min(bounds.width, bounds.height / 0.84) }

    override func layoutSubviews() {
        super.layoutSubviews()
        let size = unit
        for tile in tiles {
            tile.bounds.size = CGSize(width: size * 0.44, height: size * 0.55)
        }
        arrange(around: step)
        badge.bounds.size = CGSize(width: size * 0.205, height: size * 0.205)
        badge.center = CGPoint(x: bounds.midX, y: bounds.midY + size * 0.26)
        symbolView.frame = badge.bounds
        symbolView.preferredSymbolConfiguration = .init(pointSize: size * 0.094, weight: .medium)
    }

    private func arrange(around focus: OnboardingStep) {
        for (index, tile) in tiles.enumerated() {
            // Keep two neighbors on either side. The rest wait behind the center card.
            let offset = (index - focus.rawValue + tiles.count) % tiles.count
            let distance = min(offset, tiles.count - offset)
            let visible = distance <= Self.poses.count / 2
            let slot = !visible ? 0 : (offset == distance ? distance : Self.poses.count - distance)
            tile.alpha = visible ? 1 : 0
            let pose = Self.poses[slot]
            tile.center = CGPoint(x: bounds.midX + unit * pose.offsetX, y: bounds.midY + unit * pose.offsetY)
            var transform = CATransform3DIdentity
            transform.m34 = -1 / max(unit * 1.9, 1)
            transform = CATransform3DRotate(transform, pose.roll, 0, 0, 1)
            transform = CATransform3DRotate(transform, pose.yaw, 0, 1, 0)
            tile.layer.transform = CATransform3DScale(transform, pose.scale, pose.scale, 1)
        }
    }

    func animateIn(from previous: OnboardingStep?, completion: @escaping () -> Void) {
        if let previous {
            arrange(around: previous)
        } else {
            for tile in tiles {
                tile.center = CGPoint(x: bounds.midX, y: bounds.midY)
                tile.layer.transform = CATransform3DMakeScale(0.65, 0.65, 1)
                tile.alpha = 0
            }
        }
        UIView.animate(springDuration: Self.transitionDuration, bounce: 0.1) {
            self.arrange(around: self.step)
        } completion: { _ in
            completion()
        }
        badge.transform = CGAffineTransform(scaleX: 0.82, y: 0.82)
        UIView.animate(springDuration: 0.5, bounce: 0.2, delay: 0.12, options: .allowUserInteraction) {
            self.badge.transform = .identity
        }
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        updateMotion()
    }

    @objc private func updateMotion() {
        for (index, tile) in tiles.enumerated() {
            tile.layer.removeAnimation(forKey: "drift")
            tile.motionEffects = []
            guard window != nil, !UIAccessibility.isReduceMotionEnabled else { continue }
            let foreground = index == step.rawValue
            let drift = CABasicAnimation(keyPath: "position.y")
            drift.isAdditive = true
            drift.fromValue = foreground ? -2 : -5
            drift.toValue = foreground ? 2 : 5
            drift.autoreverses = true
            drift.repeatCount = .infinity
            drift.duration = 2.6 + Double(index) * 0.27
            // Keep the same phase when a new controller takes over the scene.
            let phase = CACurrentMediaTime() + Double(index) * 1.65
            drift.timeOffset = phase.truncatingRemainder(dividingBy: 2 * drift.duration)
            drift.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)
            tile.layer.add(drift, forKey: "drift")

            let tilt = UIInterpolatingMotionEffect(keyPath: "center.x", type: .tiltAlongHorizontalAxis)
            let depth = foreground ? 6 : -4
            tilt.minimumRelativeValue = -depth
            tilt.maximumRelativeValue = depth
            tile.addMotionEffect(tilt)
        }
    }
}

private final class Photo: UIView {
    private let imageView: UIImageView

    init(image: UIImage) {
        imageView = UIImageView(image: image)
        super.init(frame: .zero)
        layer.shadowOpacity = 0.17
        layer.shadowRadius = 14
        layer.shadowOffset = CGSize(width: 0, height: 8)
        imageView.clipsToBounds = true
        imageView.contentMode = .scaleAspectFill
        imageView.layer.cornerCurve = .continuous
        imageView.layer.borderWidth = 1
        imageView.layer.borderColor = UIColor.white.withAlphaComponent(0.36).cgColor
        addSubview(imageView)
    }

    required init?(coder _: NSCoder) { nil }

    override func layoutSubviews() {
        super.layoutSubviews()
        imageView.frame = bounds
        imageView.layer.cornerRadius = bounds.width * 0.16
        layer.shadowPath = UIBezierPath(roundedRect: bounds, cornerRadius: imageView.layer.cornerRadius).cgPath
    }
}
