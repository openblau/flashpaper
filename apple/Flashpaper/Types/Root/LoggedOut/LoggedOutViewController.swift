// LoggedOutViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import os
import UIKit

final class LoggedOutViewController: UIViewController {
    private lazy var iconView: UIImageView = {
        let iv = UIImageView(image: UIImage(systemName: "icloud.slash.fill"))
        iv.translatesAutoresizingMaskIntoConstraints = false
        iv.contentMode = .scaleAspectFit
        iv.tintColor = .secondaryLabel
        iv.preferredSymbolConfiguration = UIImage.SymbolConfiguration(pointSize: 56, weight: .semibold)
        return iv
    }()

    private lazy var statusLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.numberOfLines = 0
        l.textAlignment = .center
        l.font = UIFont.preferredFont(forTextStyle: .body)
        l.textColor = .secondaryLabel
        l.text = L10n.bodyIcloudUse
        return l
    }()

    lazy var loginButton: UIButton = {
        var config = UIButton.Configuration.filled()
        config.title = L10n.titleLogin
        config.baseBackgroundColor = .systemBlue
        config.baseForegroundColor = .white
        config.cornerStyle = .large
        let b = UIButton(configuration: config)
        b.translatesAutoresizingMaskIntoConstraints = false
        b.addTarget(self, action: #selector(handleLogin), for: .touchUpInside)
        return b
    }()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        title = L10n.titleLoggedOut
        bootstrap()
    }

    @objc func handleLogin() {
        Haptics.play(.tap)
        var config = loginButton.configuration ?? .filled()
        config.showsActivityIndicator = true
        config.title = nil
        loginButton.configuration = config
        loginButton.isEnabled = false

        Task {
            defer {
                var resetConfig = self.loginButton.configuration ?? .filled()
                resetConfig.showsActivityIndicator = false
                resetConfig.title = L10n.titleLogin
                self.loginButton.configuration = resetConfig
                self.loginButton.isEnabled = true
            }
            do {
                _ = try await CKContainer.flashpaper.signIn()
                Haptics.play(.success)
            } catch {
                AppLogger.cloudKit.error("iCloud login check failed: \(error.localizedDescription, privacy: .private)")
                Haptics.play(.error)
                self.statusLabel.text = CKContainer.signInMessage(for: error)
            }
        }
    }
}

extension LoggedOutViewController: ViewBootstrappable {
    func configureViews() {
        let stack = UIStackView(arrangedSubviews: [iconView, statusLabel, loginButton])
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.axis = .vertical
        stack.spacing = 24
        stack.alignment = .fill

        view.addSubview(stack)
        NSLayoutConstraint.activate([
            iconView.heightAnchor.constraint(equalToConstant: 72),
            loginButton.heightAnchor.constraint(equalToConstant: 50),
            stack.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            stack.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 32),
            stack.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -32),
        ])
    }
}
