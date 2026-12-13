// MyGroupCollectionViewCell.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

final class MyGroupCollectionViewCell: UICollectionViewListCell {
    private(set) var record: CKRecord?
    var onDetails: ((CKRecord) -> Void)?

    private let avatar = GroupAvatarView()
    private let name = UILabel()
    private let role = UILabel()
    private let details = UIButton(type: .system)

    override init(frame: CGRect) {
        super.init(frame: frame)
        avatar.isThumbnail = true
        avatar.backgroundColor = .tertiarySystemFill
        avatar.tintColor = .secondaryLabel
        avatar.clipsToBounds = true
        avatar.layer.cornerCurve = .continuous
        avatar.layer.cornerRadius = 12
        avatar.isAccessibilityElement = false
        name.font = .preferredFont(forTextStyle: .headline)
        name.adjustsFontForContentSizeCategory = true
        name.numberOfLines = 2
        role.font = .preferredFont(forTextStyle: .subheadline)
        role.adjustsFontForContentSizeCategory = true
        role.textColor = .secondaryLabel
        let labels = UIStackView(arrangedSubviews: [name, role])
        labels.axis = .vertical
        labels.spacing = 2

        details.addAction(UIAction { [weak self] _ in
            guard let self, let record else { return }
            onDetails?(record)
        }, for: .touchUpInside)
        for item in [avatar, labels, details] as [UIView] {
            item.translatesAutoresizingMaskIntoConstraints = false
            contentView.addSubview(item)
        }
        let centerY = contentView.centerYAnchor
        NSLayoutConstraint.activate([
            avatar.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 14),
            avatar.widthAnchor.constraint(equalToConstant: 48),
            avatar.heightAnchor.constraint(equalTo: avatar.widthAnchor),
            avatar.centerYAnchor.constraint(equalTo: centerY),
            avatar.topAnchor.constraint(greaterThanOrEqualTo: contentView.topAnchor, constant: 10),
            labels.leadingAnchor.constraint(equalTo: avatar.trailingAnchor, constant: 12),
            labels.centerYAnchor.constraint(equalTo: centerY),
            labels.topAnchor.constraint(greaterThanOrEqualTo: contentView.topAnchor, constant: 10),
            labels.trailingAnchor.constraint(equalTo: details.leadingAnchor, constant: -4),
            details.widthAnchor.constraint(equalToConstant: 44),
            details.heightAnchor.constraint(equalTo: details.widthAnchor),
            details.centerYAnchor.constraint(equalTo: centerY),
            details.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            separatorLayoutGuide.leadingAnchor.constraint(equalTo: labels.leadingAnchor)
        ])
        accessories = [.reorder(displayed: .always)]
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func prepareForReuse() {
        super.prepareForReuse()
        avatar.reset()
        record = nil
        onDetails = nil
    }

    func configure(record: CKRecord) {
        self.record = record
        avatar.configure(record: record, fallbackSize: 19)
        let owned = record.isOwnedByCurrentUser
        let title = record[GroupKey.name] as? String ?? L10n.titleGroupName
        name.text = title
        role.text = owned ? "Owner" : L10n.memberGroups
        details.setImage(UIImage(systemName: owned ? "pencil" : "info.circle"), for: .normal)
        details.accessibilityLabel = owned ? "Edit \(title)" : "\(title) group details"
    }
}
