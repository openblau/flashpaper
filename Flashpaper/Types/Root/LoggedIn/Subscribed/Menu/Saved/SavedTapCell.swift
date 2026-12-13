// SavedTapCell.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import UIKit

final class SavedTapCell: UICollectionViewCell {
    private let imageView = UIImageView()
    private let shade = CAGradientLayer()
    private let sender = UILabel()
    private let duration = UILabel()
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
        NSLayoutConstraint.activate([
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

    override func prepareForReuse() {
        super.prepareForReuse()
        loadTask?.cancel()
    }

    func configure(url: URL) {
        loadTask?.cancel()
        let movie = url.pathExtension.lowercased() == "mov"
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
                author = await metadata.loadPlaybackMetadata().author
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
