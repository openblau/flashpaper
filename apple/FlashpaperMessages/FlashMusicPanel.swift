// FlashMusicPanel.swift
// Copyright (c) 2026 Flashpaper, LLC

import MediaPlayer
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

/// A track is attached only after an explicit tap. Keep its label stable if playback changes.
final class FlashMusicPanel: CameraInputPanel {
    private let artwork = UIImageView()
    private let title = UILabel()
    private let detail = UILabel()
    private let action = UIButton(configuration: .prominentGlass())
    private var candidate: String?
    private(set) var selection: String?
    var onChange: ((String?) -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        artwork.contentMode = .scaleAspectFill
        artwork.clipsToBounds = true
        artwork.layer.cornerRadius = 12
        artwork.tintColor = .systemRed
        title.font = .preferredFont(forTextStyle: .headline)
        detail.font = .preferredFont(forTextStyle: .subheadline)
        detail.textColor = .secondaryLabel
        for label in [title, detail] {
            label.numberOfLines = 2
            label.textAlignment = .center
        }
        action.configuration?.baseBackgroundColor = .systemRed
        action.addAction(UIAction { [weak self] _ in self?.choose() }, for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [artwork, title, detail, action])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 8
        stack.setCustomSpacing(16, after: detail)
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        let height = artwork.heightAnchor.constraint(equalToConstant: 64)
        height.priority = .defaultHigh
        NSLayoutConstraint.activate([
            height, artwork.widthAnchor.constraint(equalTo: artwork.heightAnchor),
            stack.centerXAnchor.constraint(equalTo: safeAreaLayoutGuide.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: safeAreaLayoutGuide.centerYAnchor),
            stack.widthAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.widthAnchor, constant: -40),
            stack.heightAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.heightAnchor, constant: -12),
            action.heightAnchor.constraint(greaterThanOrEqualToConstant: 44)
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func refresh() {
        candidate = nil
        artwork.image = UIImage(systemName: "music.note")
        artwork.contentMode = .scaleAspectFit
        action.isHidden = false
        action.isEnabled = true
        if let selection {
            title.text = selection
            detail.text = "Title and artist will appear on your flash."
            action.configuration?.title = "Remove Song"
            return
        }
        title.text = "Apple Music"
        switch MPMediaLibrary.authorizationStatus() {
        case .notDetermined:
            detail.text = "Show what’s playing and choose whether to include the title and artist."
            action.configuration?.title = "Allow Music Access"
        case .authorized:
            let item = MPMusicPlayerController.systemMusicPlayer.nowPlayingItem
            guard let song = item?.title, !song.isEmpty else {
                detail.text = "Play a song in Apple Music, then refresh."
                action.configuration?.title = "Refresh"
                return
            }
            let artist = item?.artist ?? item?.albumArtist
            if let image = item?.artwork?.image(at: CGSize(width: 160, height: 160)) {
                artwork.image = image
                artwork.contentMode = .scaleAspectFill
            }
            title.text = song
            detail.text = artist
            candidate = [song, artist].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
            action.configuration?.title = "Add Song Info"
        default:
            detail.text = "Allow music access in Settings to see what’s playing."
            action.isHidden = true
        }
    }

    private func choose() {
        Haptics.play(.tap)
        if selection != nil || candidate != nil {
            select(candidate)
        } else if MPMediaLibrary.authorizationStatus() == .notDetermined {
            action.isEnabled = false
            MPMediaLibrary.requestAuthorization { [weak self] _ in
                Task { @MainActor in self?.refresh() }
            }
        } else {
            refresh()
        }
    }

    func select(_ song: String?) {
        selection = song
        onChange?(song)
        if window != nil { refresh() }
    }
}
