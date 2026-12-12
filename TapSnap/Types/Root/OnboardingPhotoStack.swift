// OnboardingPhotoStack.swift
// Copyright (c) 2026 Tapsnap, LLC

import UIKit

enum OnboardingStep: Int, CaseIterable {
    case iCloud, camera, microphone, notifications, location

    var photo: UIImage {
        switch self {
        case .iCloud: UIImage(resource: .tapDog)
        case .camera: UIImage(resource: .tapLake)
        case .microphone: UIImage(resource: .tapConcert)
        case .notifications: UIImage(resource: .tapFriends)
        case .location: UIImage(resource: .tapSunset)
        }
    }
}

enum OnboardingStyle {
    static let background = UIColor(red: 0.038, green: 0.043, blue: 0.05, alpha: 1)
    static let mint = UIColor(red: 0.43, green: 0.98, blue: 0.62, alpha: 1)
    static let secondary = UIColor(white: 0.74, alpha: 1)

    @MainActor static func animate(springDuration duration: TimeInterval, bounce: CGFloat = 0,
                                   delay: TimeInterval = 0, options: UIView.AnimationOptions,
                                   animations: @escaping () -> Void) {
        if #available(iOS 17, *) {
            UIView.animate(springDuration: duration, bounce: bounce, delay: delay, options: options, animations: animations)
        } else {
            UIView.animate(withDuration: duration, delay: delay, usingSpringWithDamping: 1 - bounce,
                           initialSpringVelocity: 0, options: options, animations: animations)
        }
    }
}

/// The next photo peeks out on the right and moves to the front on the following step.
final class OnboardingPhotoStack: UIView {
    private let left = Photo()
    private let right = Photo()
    private let front = Photo()
    private let badge = UIImageView()
    private let rays = CAShapeLayer()
    private let glow = CAGradientLayer()

    init(step: OnboardingStep, symbol: UIImage?) {
        super.init(frame: .zero)
        isUserInteractionEnabled = false
        accessibilityElementsHidden = true
        let steps = OnboardingStep.allCases
        left.image = steps[(step.rawValue + steps.count - 1) % steps.count].photo
        front.image = step.photo
        right.image = steps[(step.rawValue + 1) % steps.count].photo

        glow.type = .radial
        glow.colors = [OnboardingStyle.mint.withAlphaComponent(0.16).cgColor,
                       OnboardingStyle.mint.withAlphaComponent(0).cgColor]
        glow.startPoint = CGPoint(x: 0.5, y: 0.5)
        glow.endPoint = CGPoint(x: 1, y: 1)
        layer.addSublayer(glow)

        badge.backgroundColor = OnboardingStyle.mint
        badge.tintColor = OnboardingStyle.background
        badge.contentMode = .center
        badge.image = symbol
        badge.layer.cornerCurve = .continuous
        badge.layer.shadowOpacity = 0.28
        badge.layer.shadowRadius = 12
        badge.layer.shadowOffset = CGSize(width: 0, height: 5)

        [left, right, front, badge].forEach { addSubview($0) }
        rays.strokeColor = OnboardingStyle.mint.cgColor
        rays.lineCap = .round
        layer.addSublayer(rays)
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private var unit: CGFloat { min(bounds.width, bounds.height / 0.86) }

    private func sidePose(_ direction: CGFloat) -> CGAffineTransform {
        CGAffineTransform(translationX: direction * unit * 0.21, y: unit * 0.055)
            .rotated(by: direction * 0.26)
            .scaledBy(x: 0.84, y: 0.84)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let size = unit
        let origin = CGPoint(x: bounds.midX, y: bounds.midY - size * 0.015)
        glow.frame = CGRect(x: origin.x - size * 0.82, y: origin.y - size * 0.76,
                            width: size * 1.64, height: size * 1.52)
        for photo in [left, right, front] {
            photo.bounds.size = CGSize(width: size * 0.58, height: size * 0.725)
            photo.center = origin
        }
        left.transform = sidePose(-1)
        right.transform = sidePose(1)
        front.transform = CGAffineTransform(rotationAngle: -0.055)
        badge.bounds.size = CGSize(width: size * 0.226, height: size * 0.226)
        badge.center = CGPoint(x: origin.x + size * 0.257, y: origin.y + size * 0.29)
        badge.layer.cornerRadius = badge.bounds.width * 0.32
        badge.preferredSymbolConfiguration = .init(pointSize: size * 0.102, weight: .bold)
        badge.transform = CGAffineTransform(rotationAngle: 0.15)

        let path = UIBezierPath()
        let center = CGPoint(x: origin.x - size * 0.30, y: origin.y - size * 0.31)
        for angle: CGFloat in [0.22, 0.82, 1.42] {
            path.move(to: CGPoint(x: center.x - cos(angle) * size * 0.05, y: center.y - sin(angle) * size * 0.05))
            path.addLine(to: CGPoint(x: center.x - cos(angle) * size * 0.11, y: center.y - sin(angle) * size * 0.11))
        }
        rays.path = path.cgPath
        rays.lineWidth = size * 0.015
    }

    func animateIn(first: Bool) {
        let stacked = CGAffineTransform(scaleX: 0.92, y: 0.92)
        // On subsequent pages the navigation transition already fades the whole deck.
        // Start with the outgoing photo in front and fan the new photo out behind it.
        if first {
            [left, right, front].forEach { $0.alpha = 0 }
        }
        badge.alpha = 0
        spring(left, from: first ? stacked : front.transform)
        spring(right, from: stacked, delay: 0.05)
        spring(front, from: first ? stacked : sidePose(1), delay: 0.05)
        spring(badge, from: stacked.rotated(by: -0.16), delay: 0.1)
    }

    private func spring(_ item: UIView, from transform: CGAffineTransform, delay: TimeInterval = 0) {
        let destination = item.transform
        item.transform = transform
        OnboardingStyle.animate(springDuration: 0.5, bounce: 0.2, delay: delay,
                       options: [.allowUserInteraction, .beginFromCurrentState]) {
            item.transform = destination
            item.alpha = 1
        }
    }
}

private final class Photo: UIView {
    private let imageView = UIImageView()

    var image: UIImage? {
        get { imageView.image }
        set { imageView.image = newValue }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        layer.shadowOpacity = 0.48
        layer.shadowRadius = 16
        layer.shadowOffset = CGSize(width: 0, height: 8)
        imageView.clipsToBounds = true
        imageView.contentMode = .scaleAspectFill
        imageView.layer.cornerCurve = .continuous
        imageView.layer.borderWidth = 1.5
        imageView.layer.borderColor = UIColor.white.withAlphaComponent(0.42).cgColor
        addSubview(imageView)
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        imageView.frame = bounds
        imageView.layer.cornerRadius = bounds.width * 0.13
        layer.shadowPath = UIBezierPath(roundedRect: bounds, cornerRadius: imageView.layer.cornerRadius).cgPath
    }
}
