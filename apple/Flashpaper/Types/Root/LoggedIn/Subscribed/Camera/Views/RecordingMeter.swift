// RecordingMeter.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

/// Both meters cover the status and navigation bars behind the camera controls.
enum CameraProgressLayout {
    static func installMicrophoneStatus(in container: UIView, camera: CameraSessionController) {
        var config = UIButton.Configuration.glass()
        config.buttonSize = .small
        config.image = UIImage(systemName: "mic.slash.fill")
        config.imagePadding = 5
        config.title = "Mic off"
        let badge = UIButton(configuration: config)
        badge.accessibilityTraits = .staticText
        badge.accessibilityLabel = "Videos will record without microphone audio"
        badge.isUserInteractionEnabled = false
        badge.isHidden = !camera.isVideoOnly
        badge.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(badge)
        NSLayoutConstraint.activate([
            badge.centerXAnchor.constraint(equalTo: container.centerXAnchor),
            badge.topAnchor.constraint(equalTo: container.safeAreaLayoutGuide.topAnchor, constant: 18)
        ])
        camera.onVideoOnlyChange = { [weak badge] silent in badge?.isHidden = !silent }
    }

    static func install(_ meter: UIView, in container: UIView) {
        container.addSubview(meter)
        NSLayoutConstraint.activate([
            meter.topAnchor.constraint(equalTo: container.topAnchor),
            meter.bottomAnchor.constraint(equalTo: container.safeAreaLayoutGuide.topAnchor, constant: 12),
            meter.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            meter.trailingAnchor.constraint(equalTo: container.trailingAnchor),
        ])
    }
}

/// Shared by the camera and the Messages extension. Scale the fill from its
/// leading edge so a change in drawer size never changes the elapsed fraction.
class RecordingMeter: UIView {
    private let fill = UIView()

    override init(frame: CGRect) {
        super.init(frame: frame)
        translatesAutoresizingMaskIntoConstraints = false
        isUserInteractionEnabled = false
        fill.layer.anchorPoint = CGPoint(x: 0, y: 0.5)
        fill.isHidden = true
        addSubview(fill)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func layoutSubviews() {
        super.layoutSubviews()
        fill.bounds = bounds
        fill.center = CGPoint(x: bounds.minX, y: bounds.midY)
    }

    func start(remaining: TimeInterval, completion: @escaping () -> Void) {
        stop()
        let fraction = max(0, 1 - remaining / MovieRecording.maximumDuration.seconds)
        fill.transform = CGAffineTransform(scaleX: fraction, y: 1)
        fill.backgroundColor = .systemRed
        fill.isHidden = false
        UIView.animate(withDuration: remaining, delay: 0, options: [.curveLinear, .beginFromCurrentState]) {
            self.fill.transform = .identity
        } completion: { finished in
            if finished { completion() }
        }
        guard !UIAccessibility.isReduceMotionEnabled else { return }
        UIView.animate(withDuration: 1, delay: 0, options: [.repeat, .autoreverse]) {
            self.fill.backgroundColor = UIColor(displayP3Red: 0.500, green: 0.134, blue: 0.115, alpha: 1)
        }
    }

    func stop() {
        fill.layer.removeAllAnimations()
        fill.isHidden = true
    }
}
