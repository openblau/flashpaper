// MyGroupCollectionViewCell.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

final class MyGroupCollectionViewCell: UICollectionViewCell {
    public private(set) var record: CKRecord?

    var onEdit: ((CKRecord) -> Void)?

    private lazy var editButton: UIButton = {
        var config = UIButton.Configuration.glass()
        config.image = UIImage(systemName: "pencil")
        config.cornerStyle = .capsule
        config.baseForegroundColor = .white
        let button = UIButton(configuration: config, primaryAction: UIAction { [weak self] _ in
            guard let self, let record, record.isOwnedByCurrentUser else { return }
            onEdit?(record)
        })
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    private lazy var contactImageView: GroupAvatarView = {
        let v = GroupAvatarView()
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
        l.font = UIFont.systemFont(ofSize: 16, weight: .semibold)
        l.textColor = .white
        l.layer.shadowColor = UIColor.black.cgColor
        l.layer.shadowOffset = .zero
        l.layer.shadowRadius = 2
        l.layer.shadowOpacity = 1.0
        l.textAlignment = .center
        l.lineBreakMode = .byTruncatingTail
        return l
    }()

    private lazy var editTop = editButton.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 8)
    private lazy var editBottom = editButton.bottomAnchor.constraint(equalTo: contentView.bottomAnchor)
    private lazy var nameTrailing = contactTitleLabel.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -8)

    override init(frame _: CGRect) {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .secondarySystemBackground
        layer.cornerRadius = 16
        clipsToBounds = true
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        contactImageView.reset()
        contactTitleLabel.text = nil
        record = nil
        onEdit = nil
    }

    func configure(record: CKRecord) {
        self.record = record

        let members = contactImageView.configure(record: record, fallbackSize: 40)
        // Keep the edit control off the top-right member's face.
        (members ? editTop : editBottom).isActive = false
        (members ? editBottom : editTop).isActive = true
        nameTrailing.constant = members && record.isOwnedByCurrentUser ? -54 : -8
        contactTitleLabel.text = record[GroupKey.name] as? String
        editButton.isHidden = !record.isOwnedByCurrentUser
        editButton.accessibilityLabel = "Edit \(contactTitleLabel.text ?? L10n.titleGroupName)"
    }
}

extension MyGroupCollectionViewCell: ViewBootstrappable {
    func configureViews() {
        contentView.addSubview(contactImageView)
        contactImageView.topAnchor.constraint(equalTo: contentView.topAnchor).isActive = true
        contactImageView.bottomAnchor.constraint(equalTo: contentView.bottomAnchor).isActive = true
        contactImageView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor).isActive = true
        contactImageView.trailingAnchor.constraint(equalTo: contentView.trailingAnchor).isActive = true

        contentView.addSubview(editButton)
        NSLayoutConstraint.activate([
            editTop,
            editButton.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -8),
            editButton.widthAnchor.constraint(equalToConstant: 44),
            editButton.heightAnchor.constraint(equalTo: editButton.widthAnchor)
        ])

        contentView.addSubview(contactTitleLabel)
        contactTitleLabel.heightAnchor.constraint(equalToConstant: 28).isActive = true
        contactTitleLabel.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -8).isActive = true
        contactTitleLabel.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 8).isActive = true
        nameTrailing.isActive = true
    }
}
