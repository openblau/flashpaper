// CurrentSongView.swift
// Copyright (c) 2026 Tapsnap, LLC

import UIKit

final class CurrentSongView: UIVisualEffectView {
    private let artworkView = UIImageView()
    private let titleLabel = UILabel()
    private let inset: CGFloat = 6
    private let radius: CGFloat = 16

    init() {
        super.init(effect: UIGlassEffect())
        translatesAutoresizingMaskIntoConstraints = false
        layer.cornerCurve = .continuous
        layer.cornerRadius = radius
        clipsToBounds = true
        isAccessibilityElement = true
        accessibilityTraits = .staticText

        artworkView.translatesAutoresizingMaskIntoConstraints = false
        artworkView.layer.cornerCurve = .continuous
        artworkView.layer.cornerRadius = radius - inset
        artworkView.clipsToBounds = true
        artworkView.backgroundColor = UIColor.black.withAlphaComponent(0.22)
        contentView.addSubview(artworkView)

        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        titleLabel.font = .preferredFont(forTextStyle: .headline)
        titleLabel.adjustsFontForContentSizeCategory = true
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        contentView.addSubview(titleLabel)

        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 48),
            artworkView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: inset),
            artworkView.topAnchor.constraint(equalTo: contentView.topAnchor, constant: inset),
            artworkView.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -inset),
            artworkView.widthAnchor.constraint(equalTo: artworkView.heightAnchor),
            titleLabel.leadingAnchor.constraint(equalTo: artworkView.trailingAnchor, constant: 10),
            titleLabel.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -14),
            titleLabel.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(image: UIImage?, artist: String?, title: String) {
        artworkView.contentMode = image == nil ? .center : .scaleAspectFill
        artworkView.image = image ?? UIImage(systemName: "music.note")?.withTintColor(.white, renderingMode: .alwaysOriginal)
        titleLabel.text = title
        accessibilityLabel = [title, artist].compactMap { $0 }.joined(separator: ", ")
    }
}
