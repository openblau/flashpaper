// MusicSettingsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import AuthenticationServices
import Combine
import UIKit

final class MusicSettingsViewController: UITableViewController {
    private let client: SpotifyClient
    private var connectionObserver: AnyCancellable?
    private var status: String?

    init(client: SpotifyClient = .shared) {
        self.client = client
        super.init(style: .insetGrouped)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Music"
        tableView.rowHeight = UITableView.automaticDimension
        tableView.estimatedRowHeight = 60
        tableView.register(UITableViewCell.self, forCellReuseIdentifier: "music")
        connectionObserver = client.connectionChanged.sink { [weak self] in
            self?.status = nil
            self?.tableView.reloadData()
        }
    }

    override func numberOfSections(in tableView: UITableView) -> Int { 2 }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        section == 0 ? MusicProvider.allCases.count : (client.isConnected ? 2 : 1)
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
        } else if client.isConnected, indexPath.row == 0 {
            content.text = "Connected"
            content.image = UIImage(systemName: "checkmark.circle.fill")
            content.imageProperties.tintColor = .systemGreen
            cell.accessibilityTraits = .staticText
        } else {
            content.text = client.isConnected ? "Disconnect" : (client.isConnecting ? "Connecting…" : "Connect Spotify")
            content.textProperties.color = client.isConnected ? .systemRed : .tintColor
        }
        cell.contentConfiguration = content
        cell.selectionStyle = cell.accessibilityTraits.contains(.staticText) ? .none : .default
        cell.isUserInteractionEnabled = !client.isConnecting
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        guard !client.isConnecting else { return }
        if indexPath.section == 1, client.isConnected, indexPath.row == 0 { return }
        Haptics.play(.selection)
        if indexPath.section == 0 {
            MusicProvider.preference = MusicProvider.allCases[indexPath.row]
            tableView.reloadData()
            return
        }
        guard let window = view.window else { return }
        status = nil
        if client.isConnected {
            do {
                try client.disconnect()
                Haptics.play(.success)
            } catch { status = "Couldn’t remove the Spotify connection. Try again." }
            tableView.reloadData()
            return
        }
        Task {
            do {
                try await client.connect(from: window)
                Haptics.play(.success)
            } catch ASWebAuthenticationSessionError.canceledLogin {
                return
            } catch {
                status = (error as? SpotifyError)?.errorDescription ?? "Couldn’t connect to Spotify. Try again."
                tableView.reloadData()
                Haptics.play(.error)
            }
        }
    }
}
