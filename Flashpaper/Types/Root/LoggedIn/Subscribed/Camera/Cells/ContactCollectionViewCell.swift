// ContactCollectionViewCell.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import CoreMedia
import UIKit

/// Observe the physical touch without claiming the collection view's pan or the photo tap.
private final class VideoHoldGesture: UILongPressGestureRecognizer {
    private(set) var pressedAt: CMTime?
    private(set) var releasedAt: CMTime?

    private func hostTime(for touch: UITouch) -> CMTime {
        let delay = max(0, ProcessInfo.processInfo.systemUptime - touch.timestamp)
        return CMClock.hostTimeClock.time - CMTime(seconds: delay, preferredTimescale: 1_000_000)
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        if pressedAt == nil, let touch = touches.first {
            switch Current.mediaActionSubject.value {
            case .primeVideo, .captureVideoStart:
                state = .failed
                return
            default:
                let time = hostTime(for: touch)
                pressedAt = time
                Current.mediaActionSubject.send(.primeVideo(at: time))
            }
        }
        super.touchesBegan(touches, with: event)
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch = touches.first { releasedAt = hostTime(for: touch) }
        super.touchesEnded(touches, with: event)
    }

    override func reset() {
        if let pressedAt, Current.mediaActionSubject.value == .primeVideo(at: pressedAt) {
            Current.mediaActionSubject.send(.none)
        }
        pressedAt = nil
        releasedAt = nil
        super.reset()
    }
}

final class ContactCollectionViewCell: UICollectionViewCell {
    private lazy var contactImageView: UIImageView = {
        let v = UIImageView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.contentMode = .scaleAspectFill
        v.tintColor = .systemOrange
        v.clipsToBounds = true
        return v
    }()

    private lazy var contactTitleLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.adjustsFontSizeToFitWidth = true
        l.minimumScaleFactor = 0.5
        l.font = UIFont.systemFont(ofSize: 13, weight: .semibold)
        l.textColor = .white
        l.layer.shadowColor = UIColor.black.cgColor
        l.layer.shadowOffset = .zero
        l.layer.shadowRadius = 2
        l.layer.shadowOpacity = 1.0
        l.textAlignment = .center
        l.lineBreakMode = .byTruncatingTail
        return l
    }()

    private var record: CKRecord?
    private var isRecordingFromCell = false
    private var lastRecordingTouchY: CGFloat?

    // MARK: - Lifecycle

    override init(frame _: CGRect) {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        contentView.backgroundColor = .secondarySystemBackground
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(record: CKRecord) {
        self.record = record

        if let avatarAsset = record[GroupKey.avatar] as? CKAsset,
           let avatarURL = avatarAsset.fileURL,
           let avatarData = try? Data(contentsOf: avatarURL),
           let image = UIImage(data: avatarData) {
            contactImageView.contentMode = .scaleAspectFill
            contactImageView.image = image
        } else {
            contactImageView.contentMode = .center
            contactImageView.image = UIImage(
                systemName: "person.2.fill",
                withConfiguration: UIImage.SymbolConfiguration(pointSize: 28, weight: .regular)
            )
        }

        contactTitleLabel.text = record[GroupKey.name] as? String
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        endHold(at: CMClock.hostTimeClock.time)
        record = nil
        contactImageView.image = nil
        contactTitleLabel.text = nil
    }

    // MARK: - Actions

    @objc private func handleVideoAction(_ recognizer: VideoHoldGesture) {
        let coordinateSpace = window ?? contentView
        switch recognizer.state {
        case .began:
            guard let record, let pressedAt = recognizer.pressedAt,
                  Current.mediaActionSubject.value == .primeVideo(at: pressedAt) else { return }
            isRecordingFromCell = true
            lastRecordingTouchY = recognizer.location(in: coordinateSpace).y
            Current.cloudKitSelectedGroupSubject.send(record)
            Current.mediaActionSubject.send(.captureVideoStart)
        case .changed:
            guard isRecordingFromCell else { return }
            let currentY = recognizer.location(in: coordinateSpace).y
            let deltaY = currentY - (lastRecordingTouchY ?? currentY)
            lastRecordingTouchY = currentY
            if deltaY != 0 {
                Current.zoomCommandSubject.send(.verticalDrag(deltaY: deltaY))
            }
        case .ended, .cancelled, .failed:
            endHold(at: recognizer.releasedAt ?? CMClock.hostTimeClock.time)
        default:
            break
        }
    }

    private func endHold(at time: CMTime) {
        guard isRecordingFromCell else { return }
        isRecordingFromCell = false
        lastRecordingTouchY = nil
        guard Current.mediaActionSubject.value == .captureVideoStart else { return }
        Current.mediaActionSubject.send(.captureVideoEnd(at: time))
    }

    @objc func handlePhotoAction(_ recognizer: UITapGestureRecognizer) {
        guard recognizer.state == .ended,
              let record,
              Current.mediaActionSubject.value != .captureVideoStart else {
            return
        }
        Current.cloudKitSelectedGroupSubject.send(record)
        Current.mediaActionSubject.send(.capturePhoto)
    }
}

// MARK: - ViewBootstrappable

extension ContactCollectionViewCell: ViewBootstrappable {
    func configureViews() {
        contentView.addSubview(contactImageView)
        contactImageView.topAnchor.constraint(equalTo: contentView.topAnchor).isActive = true
        contactImageView.bottomAnchor.constraint(equalTo: contentView.bottomAnchor).isActive = true
        contactImageView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor).isActive = true
        contactImageView.trailingAnchor.constraint(equalTo: contentView.trailingAnchor).isActive = true

        contentView.addSubview(contactTitleLabel)
        contactTitleLabel.heightAnchor.constraint(equalToConstant: 18).isActive = true
        contactTitleLabel.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -4).isActive = true
        contactTitleLabel.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 4).isActive = true
        contactTitleLabel.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -4).isActive = true
    }

    func configureGestureRecoginzers() {
        let longPress = VideoHoldGesture(target: self, action: #selector(handleVideoAction(_:)))
        longPress.minimumPressDuration = 0.35
        longPress.delegate = self
        contentView.addGestureRecognizer(longPress)

        let tap = UITapGestureRecognizer(target: self, action: #selector(handlePhotoAction(_:)))
        tap.require(toFail: longPress)
        tap.delegate = self
        contentView.addGestureRecognizer(tap)
    }
}

// MARK: - UIGestureRecognizerDelegate

extension ContactCollectionViewCell: UIGestureRecognizerDelegate {
    func gestureRecognizer(_: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith _: UIGestureRecognizer) -> Bool {
        true
    }
}
