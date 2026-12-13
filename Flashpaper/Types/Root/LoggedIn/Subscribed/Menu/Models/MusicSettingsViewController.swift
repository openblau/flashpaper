// MusicSettingsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import AuthenticationServices
import UIKit

final class MusicSettingsViewController: UITableViewController {
    private let client = SpotifyClient.shared
    private var isConnecting = false
    private var status: String?

    init() { super.init(style: .insetGrouped) }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Music"
        tableView.rowHeight = UITableView.automaticDimension
        tableView.estimatedRowHeight = 60
        tableView.register(UITableViewCell.self, forCellReuseIdentifier: "music")
    }

    override func numberOfSections(in tableView: UITableView) -> Int { 2 }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        section == 0 ? MusicProvider.allCases.count : 1
    }

    override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
        section == 0 ? "Music app" : "Spotify account"
    }

    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        if section == 0 {
            return "Automatic checks Apple Music and connected Spotify playback when you open the music panel. Choose an app to always use it."
        }
        let info = client.isConnected
            ? "Flashpaper can read your current track and control Spotify playback. Only songs you select are shared as links."
            : "Connect to show what’s playing and control playback. On iPhone, Spotify asks for permission using the account in its app."
        return [status, info].compactMap { $0 }.joined(separator: "\n\n")
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "music", for: indexPath)
        var content = UIListContentConfiguration.subtitleCell()
        cell.accessoryType = .none
        cell.accessibilityTraits = .button
        if indexPath.section == 0 {
            let provider = MusicProvider.allCases[indexPath.row]
            content.image = provider.icon
            content.imageProperties.maximumSize = CGSize(width: 32, height: 32)
            content.imageProperties.reservedLayoutSize = CGSize(width: 32, height: 32)
            content.imageProperties.cornerRadius = provider == .appleMusic ? 7 : 0
            content.text = provider.title
            if provider == .automatic, MusicProvider.preference == .automatic {
                content.secondaryText = "Using " + MusicProvider.current.title
            }
            if provider == MusicProvider.preference {
                cell.accessoryType = .checkmark
                cell.accessibilityTraits.insert(.selected)
            }
        } else {
            content.text = isConnecting ? "Connecting…" : (client.isConnected ? "Disconnect Spotify" : "Connect Spotify")
            content.textProperties.color = client.isConnected ? .systemRed : .tintColor
        }
        cell.contentConfiguration = content
        cell.isUserInteractionEnabled = !isConnecting
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        Haptics.play(.selection)
        if indexPath.section == 0 {
            MusicProvider.preference = MusicProvider.allCases[indexPath.row]
            tableView.reloadData()
            return
        }
        guard !isConnecting, let window = view.window else { return }
        status = nil
        if client.isConnected {
            do {
                try client.disconnect()
                Haptics.play(.success)
            } catch { status = "Couldn’t remove the Spotify connection. Try again." }
            tableView.reloadData()
            return
        }
        isConnecting = true
        tableView.reloadData()
        Task {
            defer {
                isConnecting = false
                tableView.reloadData()
            }
            do {
                try await client.connect(from: window)
                if !MusicProvider.spotifyInstalled { _ = try await client.playback() }
                Haptics.play(.success)
            } catch ASWebAuthenticationSessionError.canceledLogin {
                return
            } catch {
                status = (error as? SpotifyError)?.errorDescription ?? "Couldn’t connect to Spotify. Try again."
                Haptics.play(.error)
            }
        }
    }
}
