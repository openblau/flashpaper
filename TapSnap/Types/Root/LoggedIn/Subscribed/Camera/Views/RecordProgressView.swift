// RecordProgressView.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import Combine
import UIKit

final class RecordProgressView: UIView {
    private let recordingDuration: TimeInterval = 10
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
                case .captureVideoStart:
                    self.endingCue?.cancel()
                    self.endingCue = Task { [weak self] in
                        guard let duration = self?.recordingDuration else { return }
                        try? await Task.sleep(for: .seconds(duration - 1))
                        guard !Task.isCancelled, self?.window != nil,
                              AVCaptureSession.movieFileOutput.isRecording,
                              Current.mediaActionSubject.value == .captureVideoStart else { return }
                        Haptics.play(.recordingEnding)
                    }
                    self.progressView.layer.removeAllAnimations()
                    self.widthConstraint?.constant = 0
                    self.layoutIfNeeded()

                    let targetWidth = self.bounds.width > 0 ? self.bounds.width : (self.superview?.bounds.width ?? 390)
                    self.widthConstraint?.constant = targetWidth

                    UIView.animate(withDuration: self.recordingDuration,
                                   delay: 0.0,
                                   options: .curveLinear,
                                   animations: {
                                       self.layoutIfNeeded()
                                   },
                                   completion: { finished in
                                       guard finished, Current.mediaActionSubject.value == .captureVideoStart else { return }
                                       Current.mediaActionSubject.send(.captureVideoEnd)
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
                case .none, .captureVideoEnd, .cancelMediaStart:
                    self.endingCue?.cancel()
                    self.endingCue = nil
                    self.progressView.layer.removeAllAnimations()
                    self.progressView.backgroundColor = .systemRed
                    self.widthConstraint?.constant = 0
                    self.layoutIfNeeded()
                default:
                    break
                }
            }
            .store(in: &cancellables)
    }
}
