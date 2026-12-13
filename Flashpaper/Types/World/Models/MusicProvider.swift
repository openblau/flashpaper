// MusicProvider.swift
// Copyright (c) 2026 Flashpaper, LLC

import MediaPlayer
import UIKit

enum MusicProvider: String, CaseIterable {
    case automatic, appleMusic, spotify

    var title: String {
        switch self {
        case .automatic: "Automatic"
        case .appleMusic: "Apple Music"
        case .spotify: "Spotify"
        }
    }

    var icon: UIImage? {
        switch self {
        case .automatic: UIImage(systemName: "waveform")
        case .appleMusic: UIImage(named: "AppleMusic")
        case .spotify: UIImage(named: "Spotify")
        }
    }

    static var preference: Self {
        get { Self(rawValue: UserDefaults.standard.string(forKey: "musicProvider") ?? "") ?? .automatic }
        set {
            guard preference != newValue else { return }
            clearAttachment()
            UserDefaults.standard.set(newValue.rawValue, forKey: "musicProvider")
        }
    }

    // Freeze the choice the sender actually saw. Never switch to another app's
    // song between closing the music panel and pressing record.
    private(set) static var attachedSpotify: SpotifyTrack?

    static func attach(_ track: SpotifyTrack) {
        attachedSpotify = track
        if !Current.musicSyncSubject.value { Current.musicSyncSubject.send(true) }
    }

    static func clearAttachment() {
        attachedSpotify = nil
        Current.musicSyncSubject.send(false)
    }

    static var syncsAppleMusic: Bool {
        Current.musicSyncSubject.value && attachedSpotify == nil && preference != .spotify
    }

    func resolve(applePlaying: Bool, spotifyConnected: Bool,
                 appleInstalled: Bool, spotifyInstalled: Bool) -> Self {
        guard self == .automatic else { return self }
        if applePlaying { return .appleMusic }
        if spotifyConnected || (spotifyInstalled && !appleInstalled) { return .spotify }
        return .appleMusic
    }

    static var hasAppleTrack: Bool {
        MPMediaLibrary.authorizationStatus() == .authorized && MPMusicPlayerController.systemMusicPlayer.nowPlayingItem != nil
    }

    static var current: Self {
        guard preference == .automatic else { return preference }
        if Current.musicSyncSubject.value { return attachedSpotify == nil ? .appleMusic : .spotify }
        let applePlaying = MPMediaLibrary.authorizationStatus() == .authorized
            && MPMusicPlayerController.systemMusicPlayer.playbackState == .playing
        func installed(_ scheme: String) -> Bool {
            guard let url = URL(string: scheme + "://") else { return false }
            return UIApplication.shared.canOpenURL(url)
        }
        return preference.resolve(applePlaying: applePlaying,
                                  spotifyConnected: SpotifyClient.shared.isConnected,
                                  appleInstalled: installed("music"), spotifyInstalled: installed("spotify"))
    }
}

/// Only canonical track IDs go into a tap. Never launch arbitrary incoming URLs.
nonisolated struct SpotifyTrackID: Equatable, Sendable {
    let value: String

    init?(_ value: String) {
        guard value.utf8.count == 22, value.utf8.allSatisfy({
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
        }) else { return nil }
        self.value = value
    }

    init?(link: String) {
        let text = link.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("spotify:track:") {
            self.init(String(text.dropFirst("spotify:track:".count)))
            return
        }
        guard let url = URL(string: text), url.scheme == "https", url.host == "open.spotify.com",
              url.user == nil, url.password == nil, url.port == nil else { return nil }
        var parts = url.path.split(separator: "/")
        if parts.first?.hasPrefix("intl-") == true { parts.removeFirst() }
        guard parts.count == 2, parts[0] == "track" else { return nil }
        self.init(String(parts[1]))
    }

    var uri: String { "spotify:track:" + value }
    var url: URL { URL(string: "https://open.spotify.com/track/" + value)! }
}

nonisolated struct SpotifyTrack: Sendable {
    let id: SpotifyTrackID
    let title: String
    let artist: String?
    let artworkURL: URL?

    // The cover is for the local preview only. A recipient gets the track link,
    // never the sender's tokens, streaming audio, or a remote playback command.
    var metadata: MusicMetadataSnapshot {
        MusicMetadataSnapshot(coverArtData: nil, title: title, artist: artist, songId: id.uri)
    }
}
