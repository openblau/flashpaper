// SyncTableViewCell.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

final class SyncTableViewCell: UITableViewCell {
    private lazy var playSwitch: UISwitch = {
        let s = UISwitch()
        s.addTarget(self, action: #selector(toggleAudioSyncAction(_:)), for: .valueChanged)
        s.isOn = Current.musicSyncSubject.value
        return s
    }()

    override init(style _: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: .subtitle, reuseIdentifier: reuseIdentifier)
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(playbackTime: TimeInterval) {
        playSwitch.isOn = Current.musicSyncSubject.value
        imageView?.image = UIImage(systemName: "music.note")
        imageView?.tintColor = .label
        textLabel?.text = L10n.titleMusicSync

        if playbackTime.isFinite, playbackTime >= 0,
           let formattedPlayback = Current.formatter.progress.string(from: playbackTime) {
            let attributedMetadataString = NSMutableAttributedString()
            let imageAttachment = NSTextAttachment()
            imageAttachment.image = UIImage(systemName: "play.fill",
                                            withConfiguration: UIImage.SymbolConfiguration(scale: .small))?
                .withTintColor(.white, renderingMode: .alwaysOriginal)

            attributedMetadataString.append(NSAttributedString(attachment: imageAttachment))
            attributedMetadataString.append(NSAttributedString(string: " \(formattedPlayback)"))
            detailTextLabel?.attributedText = attributedMetadataString
        } else {
            detailTextLabel?.text = nil
        }

        accessoryView = playSwitch
    }

    @objc func toggleAudioSyncAction(_ sender: UISwitch) {
        Current.musicSyncSubject.send(sender.isOn)
    }
}
