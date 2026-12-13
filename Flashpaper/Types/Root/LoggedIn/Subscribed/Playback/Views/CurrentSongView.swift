// CurrentSongView.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

nonisolated struct PlaybackSong: Equatable, Sendable {
    let title: String
    let artist: String?
    let catalogID: UInt64?
    let spotifyID: SpotifyTrackID?

    init?(title: String?, artist: String?, songID: String?) {
        guard let title = title?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty else { return nil }
        spotifyID = songID.flatMap(SpotifyTrackID.init(link:))
        if songID?.hasPrefix("spotify:") == true && spotifyID == nil { return nil }
        self.title = title
        let artist = artist?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.artist = artist?.isEmpty == false ? artist : nil
        // A library-only track can have playbackStoreID "0".
        let id = songID.flatMap { UInt64($0.trimmingCharacters(in: .whitespacesAndNewlines)) }
        catalogID = id == 0 ? nil : id
    }

    var musicURL: URL? {
        if let spotifyID { return spotifyID.url }
        if let catalogID { return URL(string: "https://music.apple.com/song/\(catalogID)") }
        var url = URLComponents(string: "https://music.apple.com/search")
        let query = [title, artist].compactMap { $0 }.joined(separator: " ")
        url?.queryItems = [URLQueryItem(name: "term", value: query)]
        let escaped = url?.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        url?.percentEncodedQuery = escaped
        return url?.url
    }
}

final class CurrentSongView: UIButton {
    private let artworkView = UIImageView()
    private let nameLabel = UILabel()
    private let artistLabel = UILabel()
    private let inset: CGFloat = 8
    private let radius: CGFloat = 20

    init() {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        var config = UIButton.Configuration.glass()
        config.cornerStyle = .fixed
        config.background.backgroundColor = UIColor.black.withAlphaComponent(0.32)
        config.background.cornerRadius = radius
        config.contentInsets = .zero
        configuration = config
        isHidden = true
        isAccessibilityElement = true

        artworkView.translatesAutoresizingMaskIntoConstraints = false
        artworkView.layer.cornerCurve = .continuous
        artworkView.layer.cornerRadius = radius - inset
        artworkView.clipsToBounds = true
        artworkView.backgroundColor = UIColor.black.withAlphaComponent(0.22)
        addSubview(artworkView)

        nameLabel.font = UIFontMetrics(forTextStyle: .headline)
            .scaledFont(for: .systemFont(ofSize: 16, weight: .semibold), maximumPointSize: 20)
        artistLabel.font = UIFontMetrics(forTextStyle: .subheadline)
            .scaledFont(for: .systemFont(ofSize: 14), maximumPointSize: 17)
        artistLabel.textColor = .label.withAlphaComponent(0.85)
        let labels = UIStackView(arrangedSubviews: [nameLabel, artistLabel])
        labels.translatesAutoresizingMaskIntoConstraints = false
        labels.axis = .vertical
        labels.isUserInteractionEnabled = false
        for label in [nameLabel, artistLabel] {
            label.adjustsFontForContentSizeCategory = true
            label.lineBreakMode = .byTruncatingTail
            label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        }
        addSubview(labels)

        let link = UIImageView(image: UIImage(systemName: "arrow.up.right"))
        link.translatesAutoresizingMaskIntoConstraints = false
        link.preferredSymbolConfiguration = .init(pointSize: 15, weight: .semibold)
        link.contentMode = .center
        link.setContentHuggingPriority(.required, for: .horizontal)
        link.setContentCompressionResistancePriority(.required, for: .horizontal)
        link.tintColor = .label.withAlphaComponent(0.85)
        addSubview(link)

        NSLayoutConstraint.activate([
            artworkView.leadingAnchor.constraint(equalTo: leadingAnchor, constant: inset),
            artworkView.topAnchor.constraint(equalTo: topAnchor, constant: inset),
            artworkView.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -inset),
            artworkView.widthAnchor.constraint(equalTo: artworkView.heightAnchor),
            labels.leadingAnchor.constraint(equalTo: artworkView.trailingAnchor, constant: 12),
            labels.trailingAnchor.constraint(equalTo: link.leadingAnchor, constant: -12),
            labels.centerYAnchor.constraint(equalTo: centerYAnchor),
            link.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -18),
            link.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(image: UIImage?, song: PlaybackSong) {
        let spotify = song.spotifyID != nil
        artworkView.contentMode = spotify ? .scaleAspectFit : (image == nil ? .center : .scaleAspectFill)
        artworkView.backgroundColor = spotify ? .clear : UIColor.black.withAlphaComponent(0.22)
        artworkView.image = spotify ? MusicProvider.spotify.icon
            : image ?? UIImage(systemName: "music.note")?.withTintColor(.white, renderingMode: .alwaysOriginal)
        nameLabel.text = song.title
        artistLabel.text = song.artist
        artistLabel.isHidden = song.artist == nil
        accessibilityLabel = [song.title, song.artist].compactMap { $0 }.joined(separator: ", ")
        accessibilityHint = spotify ? "Opens the song in Spotify"
            : (song.catalogID == nil ? "Searches Apple Music" : "Opens the song in Apple Music")
        isHidden = false
    }
}
