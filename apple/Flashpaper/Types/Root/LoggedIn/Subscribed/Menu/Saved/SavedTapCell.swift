// SavedTapCell.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import UIKit

final class SavedTapCell: UICollectionViewCell {
    private let imageView = UIImageView()
    private let shade = CAGradientLayer()
    private let sender = UILabel()
    private let duration = UILabel()
    private let selectionMark = UIImageView(image: UIImage(systemName: "checkmark"))
    private var loadTask: Task<Void, Never>?

    override init(frame: CGRect) {
        super.init(frame: frame)
        isAccessibilityElement = true
        accessibilityTraits = .button
        contentView.clipsToBounds = true
        contentView.layer.cornerRadius = 12
        contentView.layer.cornerCurve = .continuous
        contentView.backgroundColor = .secondarySystemBackground
        imageView.contentMode = .scaleAspectFill
        imageView.frame = contentView.bounds
        imageView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        imageView.tintColor = .secondaryLabel
        contentView.addSubview(imageView)
        shade.colors = [UIColor.clear.cgColor, UIColor.black.withAlphaComponent(0.8).cgColor]
        contentView.layer.addSublayer(shade)

        sender.textColor = .white
        sender.font = UIFontMetrics(forTextStyle: .subheadline).scaledFont(for: .systemFont(ofSize: 15, weight: .semibold), maximumPointSize: 21)
        duration.textColor = .white.withAlphaComponent(0.92)
        duration.font = .monospacedDigitSystemFont(ofSize: 12, weight: .medium)
        let labels = UIStackView(arrangedSubviews: [sender, duration])
        labels.axis = .vertical
        labels.spacing = 3
        labels.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(labels)

        selectionMark.isHidden = true
        selectionMark.isAccessibilityElement = false
        selectionMark.contentMode = .center
        selectionMark.preferredSymbolConfiguration = .init(pointSize: 12, weight: .bold)
        selectionMark.layer.cornerRadius = 12
        selectionMark.layer.borderWidth = 1.5
        selectionMark.layer.borderColor = UIColor.white.cgColor
        selectionMark.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(selectionMark)
        NSLayoutConstraint.activate([
            selectionMark.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 8),
            selectionMark.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -8),
            selectionMark.widthAnchor.constraint(equalToConstant: 24),
            selectionMark.heightAnchor.constraint(equalToConstant: 24),
            labels.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 10),
            labels.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -10),
            labels.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -10),
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func layoutSubviews() {
        super.layoutSubviews()
        shade.frame = CGRect(x: 0, y: bounds.height * 0.52, width: bounds.width, height: bounds.height * 0.48)
    }

    override func updateConfiguration(using state: UICellConfigurationState) {
        super.updateConfiguration(using: state)
        let selected = state.isEditing && state.isSelected
        selectionMark.isHidden = !state.isEditing
        selectionMark.backgroundColor = selected ? .systemBlue : .black.withAlphaComponent(0.3)
        selectionMark.tintColor = selected ? .white : .clear
        imageView.alpha = selected ? 0.75 : 1
        accessibilityTraits = selected ? [.button, .selected] : .button
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        loadTask?.cancel()
    }

    func configure(url: URL) {
        loadTask?.cancel()
        let movie = ["mov", "mp4"].contains(url.pathExtension.lowercased())
        let kind = movie ? "Video" : "Photo"
        imageView.contentMode = .center
        imageView.image = UIImage(systemName: movie ? "video" : "photo")
        sender.text = nil
        duration.text = nil
        accessibilityLabel = kind
        loadTask = Task { [weak self] in
            let preview = await Self.preview(url: url, movie: movie)
            guard let self, !Task.isCancelled else { return }
            if let image = preview.image {
                imageView.contentMode = .scaleAspectFill
                imageView.image = image
            }
            sender.text = preview.author
            sender.isHidden = preview.author == nil
            duration.text = preview.duration
            duration.isHidden = preview.duration == nil
            accessibilityLabel = [kind, preview.author, preview.duration].compactMap { $0 }.joined(separator: ", ")
        }
    }

    @concurrent
    private static func preview(url: URL, movie: Bool) async -> (image: UIImage?, author: String?, duration: String?) {
        var author: String?
        var image: UIImage?
        var duration: String?
        if movie {
            let asset = AVURLAsset(url: url)
            let generator = AVAssetImageGenerator(asset: asset)
            generator.appliesPreferredTrackTransform = true
            generator.maximumSize = CGSize(width: 512, height: 640)
            if let frame = try? await generator.image(at: .zero) {
                image = UIImage(cgImage: frame.image)
            }
            if !Task.isCancelled, let (time, metadata) = try? await asset.load(.duration, .metadata) {
                author = await metadata.loadPlaybackMetadata(movieURL: url).author
                if time.seconds.isFinite, time.seconds > 0 {
                    duration = Duration.seconds(time.seconds.rounded(.up)).formatted(.time(pattern: .minuteSecond))
                }
            }
        } else if let data = try? Data(contentsOf: url, options: .mappedIfSafe) {
            author = data.playbackMetadata?.author
            image = await UIImage(data: data)?.byPreparingThumbnail(ofSize: CGSize(width: 512, height: 640))
        }
        return (image, author == "-" ? nil : author, duration)
    }
}
