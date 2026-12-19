// AvatarNameTableViewCell.swift
// Copyright (c) 2020 Flashpaper, LLC

import CloudKit
import UIKit

final class AvatarNameTableViewCell: UITableViewCell {
    var fetchProfile: (CKRecord.ID) async -> (username: String, avatar: UIImage?)? = {
        await CKContainer.flashpaper.fetchUser(with: $0)
    }
    private var profileTask: Task<Void, Never>?
    private var representedRecordID: CKRecord.ID?

    lazy var avatarView: UIButton = {
        let v = UIButton(type: .custom)
        v.translatesAutoresizingMaskIntoConstraints = false
        v.backgroundColor = .tertiarySystemBackground
        v.imageView?.contentMode = .scaleAspectFill
        v.clipsToBounds = true
        v.layer.cornerRadius = 32
        v.tintColor = .secondaryLabel
        return v
    }()

    private lazy var nameView: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.preferredFont(forTextStyle: .headline)
        l.textColor = .label
        return l
    }()

    private lazy var subtitleView: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.preferredFont(forTextStyle: .caption1)
        l.textColor = .secondaryLabel
        l.text = "Edit profile or use your contact card"
        return l
    }()

    override init(style _: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: .default, reuseIdentifier: reuseIdentifier)
        selectionStyle = .none
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        profileTask?.cancel()
        profileTask = nil
        representedRecordID = nil
        nameView.text = "Flashpaper User"
        avatarView.setImage(UIImage(systemName: "person.crop.circle.fill"), for: .normal)
    }

    func configure() {
        profileTask?.cancel()
        representedRecordID = nil
        let cachedName = UserDefaults.standard.string(forKey: Constant.currentUserName)
        nameView.text = (cachedName?.isEmpty == false) ? cachedName : "Flashpaper User"

        if let avatarData = UserDefaults.standard.data(forKey: Constant.currentUserAvatar),
           let image = UIImage(data: avatarData) {
            avatarView.setImage(image, for: .normal)
        } else {
            avatarView.setImage(UIImage(systemName: "person.crop.circle.fill"), for: .normal)
        }

        guard let userRecord = Current.cloudKitUserSubject.value else { return }
        let recordID = userRecord.recordID
        representedRecordID = recordID
        let fetchProfile = self.fetchProfile
        profileTask = Task { [weak self] in
            guard let fetched = await fetchProfile(recordID),
                  !Task.isCancelled, let self,
                  self.representedRecordID == recordID,
                  Current.cloudKitUserSubject.value?.recordID == recordID else { return }
            self.nameView.text = fetched.username
            if let avatar = fetched.avatar {
                self.avatarView.setImage(avatar, for: .normal)
            } else {
                self.avatarView.setImage(UIImage(systemName: "person.crop.circle.fill"), for: .normal)
            }
        }
    }
}

extension AvatarNameTableViewCell: ViewBootstrappable {
    func configureViews() {
        contentView.heightAnchor.constraint(greaterThanOrEqualToConstant: 80).isActive = true

        contentView.addSubview(avatarView)
        avatarView.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 8).isActive = true
        avatarView.bottomAnchor.constraint(lessThanOrEqualTo: contentView.bottomAnchor, constant: -8).isActive = true
        avatarView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 16).isActive = true
        avatarView.widthAnchor.constraint(equalToConstant: 64).isActive = true
        avatarView.heightAnchor.constraint(equalToConstant: 64).isActive = true

        let textStack = UIStackView(arrangedSubviews: [nameView, subtitleView])
        textStack.translatesAutoresizingMaskIntoConstraints = false
        textStack.axis = .vertical
        textStack.spacing = 4

        contentView.addSubview(textStack)
        textStack.centerYAnchor.constraint(equalTo: contentView.centerYAnchor).isActive = true
        textStack.leadingAnchor.constraint(equalTo: avatarView.trailingAnchor, constant: 12).isActive = true
        textStack.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -16).isActive = true
    }
}
