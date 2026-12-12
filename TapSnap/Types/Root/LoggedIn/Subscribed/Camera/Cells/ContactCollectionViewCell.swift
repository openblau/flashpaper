// ContactCollectionViewCell.swift
// Copyright (c) 2020 Tapsnap, LLC

import CloudKit
import UIKit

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
        contactImageView.image = nil
        contactTitleLabel.text = nil
        isRecordingFromCell = false
    }

    // MARK: - Actions

    @objc func handleVideoAction(_ recognizer: UILongPressGestureRecognizer) {
        switch recognizer.state {
        case .began:
            guard let record else { return }
            isRecordingFromCell = true
            Current.cloudKitSelectedGroupSubject.send(record)
            Current.mediaActionSubject.send(.captureVideoStart)
        case .ended, .cancelled, .failed:
            guard isRecordingFromCell else { return }
            isRecordingFromCell = false
            guard Current.mediaActionSubject.value == .captureVideoStart else { return }
            Current.mediaActionSubject.send(.captureVideoEnd)
        default:
            break
        }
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

    @objc private func zoomCameraAction(_ recognizer: UIPanGestureRecognizer) {
        guard isRecordingFromCell, recognizer.state == .changed else { return }
        let velocity = recognizer.velocity(in: contentView)
        if abs(velocity.y) > abs(velocity.x) {
            Current.zoomVeloictySubject.send(velocity)
        }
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
        let longPress = UILongPressGestureRecognizer(target: self, action: #selector(handleVideoAction(_:)))
        longPress.minimumPressDuration = 0.35
        longPress.delegate = self
        contentView.addGestureRecognizer(longPress)

        let tap = UITapGestureRecognizer(target: self, action: #selector(handlePhotoAction(_:)))
        tap.delegate = self
        contentView.addGestureRecognizer(tap)

        let zoom = UIPanGestureRecognizer(target: self, action: #selector(zoomCameraAction(_:)))
        zoom.delegate = self
        contentView.addGestureRecognizer(zoom)
    }
}

// MARK: - UIGestureRecognizerDelegate

extension ContactCollectionViewCell: UIGestureRecognizerDelegate {
    func gestureRecognizer(_: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith _: UIGestureRecognizer) -> Bool {
        true
    }
}
