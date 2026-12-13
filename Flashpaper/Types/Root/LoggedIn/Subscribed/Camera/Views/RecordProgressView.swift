// RecordProgressView.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
import CoreMedia
import MediaPlayer
import UIKit

/// Both meters cover the status and navigation bars behind the camera controls.
enum CameraProgressLayout {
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

final class RecordProgressView: UIView {
    private var pressedAt: CMTime?
    private var endingCue: Task<Void, Never>?

    lazy var progressView: UIView = {
        let v = UIView()
        v.backgroundColor = .systemRed
        v.translatesAutoresizingMaskIntoConstraints = false
        return v
    }()

    var widthConstraint: NSLayoutConstraint?
    var cancellables = Set<AnyCancellable>()

    override init(frame _: CGRect) {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        isUserInteractionEnabled = false
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }
}

// MARK: - ViewBootstrappable

extension RecordProgressView: ViewBootstrappable {
    func configureViews() {
        addSubview(progressView)
        progressView.topAnchor.constraint(equalTo: topAnchor).isActive = true
        progressView.bottomAnchor.constraint(equalTo: bottomAnchor).isActive = true
        progressView.leadingAnchor.constraint(equalTo: leadingAnchor).isActive = true
        widthConstraint = progressView.widthAnchor.constraint(equalToConstant: 0)
        widthConstraint?.isActive = true
    }

    func configureStreams() {
        Current.mediaActionSubject
            .receive(on: DispatchQueue.main)
            .sink { [weak self] action in
                guard let self else { return }
                switch action {
                case let .primeVideo(time):
                    self.pressedAt = time
                case .captureVideoStart:
                    let now = CMClock.hostTimeClock.time
                    let syncsMusic = Current.musicSyncSubject.value && MPMusicPlayerController.systemMusicPlayer.nowPlayingItem != nil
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
                    self.progressView.layer.removeAllAnimations()
                    let targetWidth = self.bounds.width > 0 ? self.bounds.width : (self.superview?.bounds.width ?? 390)
                    self.widthConstraint?.constant = targetWidth * max(0, 1 - remaining / MovieRecording.maximumDuration.seconds)
                    self.layoutIfNeeded()

                    self.widthConstraint?.constant = targetWidth

                    UIView.animate(withDuration: remaining,
                                   delay: 0.0,
                                   options: .curveLinear,
                                   animations: {
                                       self.layoutIfNeeded()
                                   },
                                   completion: { finished in
                                       guard finished, Current.mediaActionSubject.value == .captureVideoStart else { return }
                                       Current.mediaActionSubject.send(.captureVideoEnd(at: deadline))
                                   })

                    UIView.animate(withDuration: 1.0,
                                   delay: 0.0,
                                   options: [.repeat, .autoreverse],
                                   animations: {
                                       self.progressView.backgroundColor = UIColor(displayP3Red: 0.500,
                                                                                   green: 0.134,
                                                                                   blue: 0.115,
                                                                                   alpha: 1.0)
                                   })
                case .none, .captureVideoEnd, .capturePhoto:
                    self.pressedAt = nil
                    self.endingCue?.cancel()
                    self.endingCue = nil
                    self.progressView.layer.removeAllAnimations()
                    self.progressView.backgroundColor = .systemRed
                    self.widthConstraint?.constant = 0
                    self.layoutIfNeeded()
                }
            }
            .store(in: &cancellables)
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
