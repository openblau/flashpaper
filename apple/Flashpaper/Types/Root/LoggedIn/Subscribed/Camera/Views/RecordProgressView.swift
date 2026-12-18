// RecordProgressView.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
import CoreMedia
import MediaPlayer
import UIKit

final class RecordProgressView: RecordingMeter {
    private var pressedAt: CMTime?
    private var endingCue: Task<Void, Never>?

    private var cancellables = Set<AnyCancellable>()

    override init(frame: CGRect) {
        super.init(frame: frame)
        configureStreams()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    private func configureStreams() {
        Current.mediaActionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] action in
                guard let self else { return }
                switch action {
                case let .primeVideo(time):
                    self.pressedAt = time
                case .captureVideoStart:
                    let now = CMClock.hostTimeClock.time
                    let syncsMusic = MusicProvider.syncsAppleMusic && MPMusicPlayerController.systemMusicPlayer.nowPlayingItem?.exportableMusicURL != nil
                    let anchor = syncsMusic ? now : (self.pressedAt ?? now)
                    let deadline = anchor + MovieRecording.maximumDuration
                    let remaining = max(0, (deadline - now).seconds)
                    self.endingCue?.cancel()
                    self.endingCue = Task { [weak self] in
                        try? await Task.sleep(for: .seconds(max(0, remaining - 1)))
                        guard !Task.isCancelled, self?.window != nil,
                              Current.mediaActionSubject.value == .captureVideoStart else { return }
                        Haptics.play(.recordingEnding)
                    }
                    self.start(remaining: remaining) {
                        guard Current.mediaActionSubject.value == .captureVideoStart else { return }
                        Current.mediaActionSubject.send(.captureVideoEnd(at: deadline))
                    }
                case .none, .captureVideoEnd, .capturePhoto:
                    self.pressedAt = nil
                    self.endingCue?.cancel()
                    self.endingCue = nil
                    self.stop()
                }
            }
            .store(in: &cancellables)
    }
}

final class CancelSendButton: UIButton {
    private var isShowing = false

    override init(frame: CGRect) {
        super.init(frame: frame)
        var config = UIButton.Configuration.clearGlass()
        config.title = L10n.titleCancelSend
        config.image = UIImage(systemName: "xmark", withConfiguration: UIImage.SymbolConfiguration(scale: .small))
        config.imagePadding = 6
        config.baseForegroundColor = .white
        config.cornerStyle = .capsule
        config.titleLineBreakMode = .byTruncatingTail
        config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var outgoing = incoming
            outgoing.font = UIFont.preferredFont(forTextStyle: .headline)
            return outgoing
        }
        configuration = config
        translatesAutoresizingMaskIntoConstraints = false
        accessibilityLabel = L10n.titleCancelSend
        accessibilityHint = "Cancels the most recent pending send."
        isHidden = true
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func setVisible(_ visible: Bool, reduceMotion: Bool = UIAccessibility.isReduceMotionEnabled) {
        // A newer send can take over an existing countdown, even during the exit.
        guard visible != isShowing else { return }
        isShowing = visible
        isUserInteractionEnabled = visible
        isAccessibilityElement = visible

        let small = reduceMotion ? CGAffineTransform.identity : CGAffineTransform(scaleX: 0.74, y: 0.74)
        if visible {
            if isHidden {
                alpha = 0
                transform = small
                isHidden = false
            }
            UIView.animate(springDuration: reduceMotion ? 0.16 : 0.3, bounce: reduceMotion ? 0 : 0.38,
                           options: [.beginFromCurrentState, .allowUserInteraction]) {
                self.transform = .identity
                self.alpha = 1
            }
        } else {
            let recoil = reduceMotion ? 0.0 : 0.3
            UIView.animateKeyframes(withDuration: 0.18, delay: 0, options: [.beginFromCurrentState, .allowUserInteraction]) {
                if !reduceMotion {
                    UIView.addKeyframe(withRelativeStartTime: 0, relativeDuration: recoil) {
                        self.transform = CGAffineTransform(scaleX: 1.04, y: 1.04)
                    }
                }
                UIView.addKeyframe(withRelativeStartTime: recoil, relativeDuration: 1 - recoil) {
                    self.transform = small
                    self.alpha = 0
                }
            } completion: { finished in
                Task { @MainActor in
                    guard finished, !self.isShowing else { return }
                    self.isHidden = true
                    self.transform = .identity
                }
            }
        }
    }
}

/// The blue fill recedes behind the clear Cancel Send button as its deadline approaches.
final class CancelSendProgressView: UIView {
    private let fill = CAShapeLayer()
    private var windowToDisplay: CancelSendWindow?

    override init(frame: CGRect) {
        super.init(frame: frame)
        translatesAutoresizingMaskIntoConstraints = false
        isUserInteractionEnabled = false
        isHidden = true
        backgroundColor = .clear
        fill.strokeEnd = 0
        layer.addSublayer(fill)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func layoutSubviews() {
        super.layoutSubviews()
        let line = UIBezierPath()
        line.move(to: CGPoint(x: bounds.minX, y: bounds.midY))
        line.addLine(to: CGPoint(x: bounds.maxX, y: bounds.midY))
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        fill.frame = bounds
        fill.strokeColor = UIColor.systemBlue.cgColor
        fill.lineWidth = bounds.height
        fill.path = line.cgPath
        CATransaction.commit()
    }

    func display(_ countdown: CancelSendWindow?) {
        guard countdown != windowToDisplay else { return }
        windowToDisplay = countdown
        fill.removeAnimation(forKey: "countdown")
        isHidden = countdown == nil
        guard let countdown else { return }
        let now = ContinuousClock.now
        let animation = CABasicAnimation(keyPath: "strokeEnd")
        animation.fromValue = countdown.fractionRemaining(at: now)
        animation.toValue = 0
        animation.duration = max(0, (countdown.deadline - now) / .seconds(1))
        animation.timingFunction = CAMediaTimingFunction(name: .linear)
        fill.add(animation, forKey: "countdown")
    }
}
