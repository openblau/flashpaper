// GroupEditorViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import PhotosUI
import UIKit
import UniformTypeIdentifiers

private final class GroupEmojiField: UITextField {
    override var textInputContextIdentifier: String? { "group-emoji" }
    override var textInputMode: UITextInputMode? {
        UITextInputMode.activeInputModes.first { $0.primaryLanguage == "emoji" } ?? super.textInputMode
    }
}

private final class SymbolOptionButton: UIButton {
    private let explicitLabel: String
    override var accessibilityLabel: String? {
        get { explicitLabel }
        set {}
    }

    init(label: String) {
        explicitLabel = label
        super.init(frame: .zero)
        super.accessibilityLabel = label
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) { fatalError("init(coder:) has not been implemented") }
}

final class GroupEditorViewController: UIViewController, UITextFieldDelegate, PHPickerViewControllerDelegate {
    private let group: CKRecord?
    private var recordID: CKRecord.ID? { group?.recordID }
    private let originalName: String
    private let originalIcon: GroupIcon?
    private let onCreated: ((CKRecord) -> Void)?
    var onDismiss: (() -> Void)?
    private let availableSymbols: [(String, String)]
    private var icon: GroupIcon?
    private var photo: UIImage?
    private var changedPhoto = false
    private var selectedTint: GroupIcon.Tint = .blue
    private var photoSelection: UUID?
    private var loadingPhoto = false
    private var saving = false
    private var deleting = false
    private var inviteInFlight = false
    var loadGroupPhoto: (NSItemProvider, @escaping (UIImage?, Error?) -> Void) -> Void = { provider, completion in
        provider.loadObject(ofClass: UIImage.self) { object, error in
            completion(object as? UIImage, error)
        }
    }

    private let preview = GroupAvatarView()
    private let previewName = UILabel()
    private let nameField = UITextField()
    private let inviteButton = UIButton()
    private let phoneLinkButton = UIButton()
    private let deleteButton = UIButton()
    private var inviteCrossPlatform = false
    var loadInviteURL: (CKRecord) async throws -> URL = { try await CKContainer.flashpaper.createOrReuseInvitationURL(for: $0) }
    var upgradeInviteURL: (CKRecord) async throws -> URL = { try await CKContainer.flashpaper.createOrReuseInvitationURL(for: $0, allowPublicUpgrade: true) }
    var loadCrossPlatformInviteURL: (CKRecord) async throws -> URL = { try await PeerPush.shared.createLink(for: $0) }
    var deleteGroup: (CKRecord.ID) async -> Bool = { await CKContainer.flashpaper.removeGroup(recordID: $0) }
    /// Pairing starts from `onCreated`, so it must see a group the save already finished writing.
    var saveGroup: (CKRecord.ID?, String, Data?) async throws -> CKRecord = {
        try await CKContainer.flashpaper.saveGroup(recordID: $0, name: $1, avatar: $2)
    }
    private let emojiField = GroupEmojiField()
    private let emojiButton = UIButton()
    private let photoButton = UIButton()
    private let membersButton = UIButton()
    private let membersHint = UILabel()
    private let backgroundOptions = UIStackView()
    private var symbolButtons = [UIButton]()
    private var colorButtons = [UIButton]()
    private lazy var saveButton = UIBarButtonItem(title: recordID == nil ? L10n.titleCreate : "Save",
                                                  style: .prominent, target: self, action: #selector(save))
    private var name: String {
        nameField.text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    }

    static func presentNewGroup(from presenter: MyGroupsViewController) {
        Haptics.play(.tap)
        let editor = GroupEditorViewController { [weak presenter] group in
            guard let presenter else { return }
            presenter.showMembers(.owned(group.recordID))
        }
        presenter.present(UINavigationController(rootViewController: editor), animated: true)
    }

    init(group: CKRecord? = nil, symbols: [(String, String)] = GroupIcon.symbols,
         onCreated: ((CKRecord) -> Void)? = nil)
    {
        self.group = group
        originalName = group?[GroupKey.name] as? String ?? ""
        self.onCreated = onCreated
        availableSymbols = symbols
        if let group, let data = GroupAvatarCache.avatarData(for: group) {
            icon = GroupIcon.read(from: data)
            if icon == nil { photo = UIImage(data: data) }
        }
        if photo == nil, icon == nil { icon = GroupIcon() }
        originalIcon = group == nil ? nil : icon
        selectedTint = icon?.tint ?? .blue
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = recordID == nil ? L10n.titleNewGroup : "Edit Group"
        navigationItem.leftBarButtonItem = UIBarButtonItem(systemItem: .cancel, primaryAction: UIAction { [weak self] _ in
            Haptics.play(.cancel)
            self?.dismiss(animated: true)
        })
        navigationItem.rightBarButtonItem = saveButton
        view.backgroundColor = .systemGroupedBackground

        let scroll = UIScrollView()
        scroll.keyboardDismissMode = .interactive
        scroll.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroll)
        let stack = UIStackView()
        stack.axis = .vertical
        stack.spacing = 14
        stack.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(stack)
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 18),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24),
            stack.centerXAnchor.constraint(equalTo: scroll.frameLayoutGuide.centerXAnchor),
            stack.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor, constant: -40),
        ])

        preview.contentMode = .scaleAspectFill
        preview.clipsToBounds = true
        preview.layer.cornerRadius = 32
        preview.layer.cornerCurve = .continuous
        let tile = UIView()
        preview.translatesAutoresizingMaskIntoConstraints = false
        tile.addSubview(preview)
        previewName.font = .systemFont(ofSize: 16, weight: .semibold)
        previewName.textAlignment = .center
        previewName.textColor = .white
        previewName.adjustsFontSizeToFitWidth = true
        previewName.minimumScaleFactor = 0.7
        previewName.layer.shadowOpacity = 0.6
        previewName.layer.shadowRadius = 3
        previewName.layer.shadowOffset = .zero
        previewName.translatesAutoresizingMaskIntoConstraints = false
        preview.addSubview(previewName)
        NSLayoutConstraint.activate([
            preview.centerXAnchor.constraint(equalTo: tile.centerXAnchor),
            preview.topAnchor.constraint(equalTo: tile.topAnchor),
            preview.bottomAnchor.constraint(equalTo: tile.bottomAnchor),
            preview.heightAnchor.constraint(equalToConstant: 136),
            preview.widthAnchor.constraint(equalTo: preview.heightAnchor),
            previewName.bottomAnchor.constraint(equalTo: preview.bottomAnchor, constant: -7),
            previewName.leadingAnchor.constraint(equalTo: preview.leadingAnchor, constant: 10),
            previewName.trailingAnchor.constraint(equalTo: preview.trailingAnchor, constant: -10),
        ])
        stack.addArrangedSubview(tile)
        stack.setCustomSpacing(22, after: tile)

        nameField.text = originalName
        nameField.placeholder = L10n.titleGroupName
        nameField.accessibilityLabel = L10n.titleGroupName
        nameField.font = .preferredFont(forTextStyle: .headline)
        nameField.adjustsFontForContentSizeCategory = true
        nameField.textAlignment = .center
        nameField.autocapitalizationType = .words
        nameField.returnKeyType = .done
        nameField.clearButtonMode = .whileEditing
        nameField.backgroundColor = .secondarySystemGroupedBackground
        nameField.layer.cornerRadius = 17
        nameField.layer.cornerCurve = .continuous
        nameField.delegate = self
        nameField.heightAnchor.constraint(greaterThanOrEqualToConstant: 54).isActive = true
        nameField.addTarget(self, action: #selector(updateName), for: .editingChanged)
        stack.addArrangedSubview(nameField)

        if let group, group.recordType == .group, group.isOwnedByCurrentUser {
            var config = UIButton.Configuration.glass()
            config.title = "Invite iPhone (iCloud)"
            config.subtitle = "Native iCloud sharing. No Google account needed."
            config.image = UIImage(systemName: "person.icloud")
            config.imagePadding = 12
            config.cornerStyle = .large
            config.contentInsets = .init(top: 10, leading: 14, bottom: 10, trailing: 14)
            inviteButton.configuration = config
            inviteButton.accessibilityLabel = config.title
            inviteButton.accessibilityHint = config.subtitle
            inviteButton.addAction(UIAction { [weak self] _ in self?.invite(to: group, crossPlatform: false) }, for: .touchUpInside)
            stack.addArrangedSubview(inviteButton)

            config.title = "Invite Android"
            config.subtitle = "One person per link. Uses iCloud."
            config.image = UIImage(systemName: "link.badge.plus")
            phoneLinkButton.configuration = config
            phoneLinkButton.accessibilityLabel = config.title
            phoneLinkButton.accessibilityHint = config.subtitle
            phoneLinkButton.addAction(UIAction { [weak self] _ in self?.invite(to: group, crossPlatform: true) }, for: .touchUpInside)
            stack.addArrangedSubview(phoneLinkButton)
        }

        emojiButton.accessibilityLabel = "Choose group emoji"
        emojiField.returnKeyType = .done
        emojiField.autocorrectionType = .no
        emojiField.delegate = self
        emojiField.addTarget(self, action: #selector(emojiChanged), for: .editingChanged)
        // The button is the visible entry point. Keep the keyboard responder inside its bounds.
        emojiField.isAccessibilityElement = false
        emojiField.tintColor = .clear
        emojiField.textColor = .clear
        emojiField.frame = CGRect(x: 0, y: 0, width: 1, height: 1)
        emojiButton.addSubview(emojiField)
        emojiButton.addAction(UIAction { [weak self] _ in
            Haptics.play(.tap)
            self?.emojiField.becomeFirstResponder()
        }, for: .touchUpInside)
        photoButton.addAction(UIAction { [weak self] _ in self?.pickPhoto() }, for: .touchUpInside)
        membersButton.accessibilityLabel = "Members"
        membersButton.accessibilityHint = "Show up to 16 other members using their profile photos or initials."
        membersButton.addAction(UIAction { [weak self] _ in self?.choose(.members) }, for: .touchUpInside)
        let sources = row([emojiButton, photoButton, membersButton], spacing: 8)
        stack.addArrangedSubview(sources)
        membersHint.font = .preferredFont(forTextStyle: .footnote)
        membersHint.adjustsFontForContentSizeCategory = true
        membersHint.textColor = .secondaryLabel
        membersHint.textAlignment = .center
        membersHint.numberOfLines = 0
        membersHint.text = "Each person sees the other members’ photos or initials."
        stack.addArrangedSubview(membersHint)
        stack.setCustomSpacing(24, after: membersHint)

        stack.addArrangedSubview(heading("Symbols"))
        for (symbol, label) in availableSymbols {
            let button = SymbolOptionButton(label: label)
            button.setImage(UIImage(systemName: symbol), for: .normal)
            button.setPreferredSymbolConfiguration(.init(pointSize: 21, weight: .semibold), forImageIn: .normal)
            button.layer.cornerRadius = 16
            button.layer.cornerCurve = .continuous
            button.addAction(UIAction { [weak self] _ in self?.choose(.symbol(symbol)) }, for: .touchUpInside)
            symbolButtons.append(button)
        }
        let symbolRows = symbolButtons.chunked(into: 5).map { row($0, spacing: 10) }
        for symbolRow in symbolRows {
            stack.addArrangedSubview(symbolRow)
        }
        if let lastSymbolRow = symbolRows.last { stack.setCustomSpacing(28, after: lastSymbolRow) }

        backgroundOptions.axis = .vertical
        backgroundOptions.spacing = 14
        backgroundOptions.addArrangedSubview(heading("Background"))
        for tint in GroupIcon.Tint.allCases {
            let button = UIButton()
            button.tintColor = tint.color
            button.accessibilityLabel = tint.rawValue.capitalized
            button.setImage(UIImage(systemName: "circle.fill"), for: .normal)
            button.setImage(UIImage(systemName: "circle.inset.filled"), for: .selected)
            button.setPreferredSymbolConfiguration(.init(pointSize: 32, weight: .medium), forImageIn: .normal)
            button.addAction(UIAction { [weak self] _ in
                guard let self, let mark = self.icon?.mark else { return }
                self.selectedTint = tint
                self.choose(mark)
            }, for: .touchUpInside)
            colorButtons.append(button)
        }
        backgroundOptions.addArrangedSubview(row(colorButtons, spacing: 0))
        stack.addArrangedSubview(backgroundOptions)

        if let group, group.recordType == .group, group.isOwnedByCurrentUser {
            var deleteConfig = UIButton.Configuration.tinted()
            deleteConfig.title = L10n.titleDeleteGroup
            deleteConfig.subtitle = "Removes everybody from this group."
            deleteConfig.image = UIImage(systemName: "trash")
            deleteConfig.imagePadding = 10
            deleteConfig.cornerStyle = .large
            deleteConfig.baseForegroundColor = .systemRed
            deleteConfig.baseBackgroundColor = .systemRed
            deleteConfig.contentInsets = .init(top: 12, leading: 14, bottom: 12, trailing: 14)
            deleteButton.configuration = deleteConfig
            deleteButton.accessibilityLabel = L10n.titleDeleteGroup
            deleteButton.accessibilityHint = deleteConfig.subtitle
            deleteButton.addAction(UIAction { [weak self] _ in self?.confirmDelete(group) }, for: .touchUpInside)
            stack.setCustomSpacing(28, after: backgroundOptions)
            stack.addArrangedSubview(deleteButton)
        }

        refresh()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed || navigationController?.isBeingDismissed == true {
            onDismiss?()
        }
    }

    private func row(_ buttons: [UIButton], spacing: CGFloat) -> UIStackView {
        let stack = UIStackView(arrangedSubviews: buttons)
        stack.spacing = spacing
        stack.distribution = .fillEqually
        stack.heightAnchor.constraint(greaterThanOrEqualToConstant: 52).isActive = true
        return stack
    }

    private func heading(_ text: String) -> UILabel {
        let label = UILabel()
        label.font = .preferredFont(forTextStyle: .headline)
        label.adjustsFontForContentSizeCategory = true
        label.accessibilityTraits.insert(.header)
        label.text = text
        return label
    }

    @objc private func updateName() {
        previewName.text = name.isEmpty ? L10n.titleGroupName : name
        saveButton.isEnabled = !loadingPhoto && !saving && !deleting && inviteButton.isEnabled && !name.isEmpty &&
            (name != originalName || icon != originalIcon || changedPhoto)
    }

    private func confirmDelete(_ group: CKRecord) {
        guard !saving, !deleting, !inviteInFlight, presentedViewController == nil else { return }
        view.endEditing(true)
        Haptics.play(.tap)
        let alert = DeleteGroupAlertFactory.makeAlert(
            record: group,
            onStart: { [weak self] in
                guard let self else { return }
                self.deleting = true
                self.navigationItem.leftBarButtonItem?.isEnabled = false
                self.navigationController?.isModalInPresentation = true
                self.refresh()
            },
            onComplete: { [weak self] deleted in
                guard let self else { return }
                if deleted {
                    self.dismiss(animated: true)
                } else {
                    self.deleting = false
                    self.navigationItem.leftBarButtonItem?.isEnabled = true
                    self.navigationController?.isModalInPresentation = false
                    self.refresh()
                    self.showError("Couldn’t delete this group. Check your connection and try again.")
                }
            },
            deleteHandler: deleteGroup
        )
        present(alert, animated: true)
    }

    private func invite(to group: CKRecord, crossPlatform: Bool, allowPublicUpgrade: Bool = false) {
        guard inviteButton.isEnabled, phoneLinkButton.isEnabled else { return }
        view.endEditing(true)
        Haptics.play(.tap)
        inviteInFlight = true
        inviteCrossPlatform = crossPlatform
        let source = crossPlatform ? phoneLinkButton : inviteButton
        refresh()
        Task { [weak self, loadInviteURL, upgradeInviteURL, loadCrossPlatformInviteURL] in
            defer {
                self?.inviteInFlight = false
                self?.inviteCrossPlatform = false
                self?.refresh()
            }
            do {
                let url: URL
                if crossPlatform {
                    url = try await loadCrossPlatformInviteURL(group)
                } else if allowPublicUpgrade {
                    url = try await upgradeInviteURL(group)
                } else {
                    url = try await loadInviteURL(group)
                }
                guard let self, canPresentGroupShare else { return }
                let detail: String
                if crossPlatform {
                    detail = "This link works once on iPhone or Android and expires in 24 hours. Create a separate link for each person. " + PeerStorage.disclosure
                } else {
                    detail = "Anyone on iPhone with this link can join directly through your iCloud share."
                }
                let options = UIAlertController(
                    title: crossPlatform ? "Android / Cross-Platform Link" : "iCloud Invite Link",
                    message: detail,
                    preferredStyle: .actionSheet
                )
                options.addAction(UIAlertAction(title: "Copy Link", style: .default) { _ in
                    UIPasteboard.general.setItems(
                        [[UTType.url.identifier: url, UTType.utf8PlainText.identifier: url.absoluteString]],
                        options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(300)]
                    )
                    Haptics.play(.success)
                })
                options.addAction(UIAlertAction(title: "Share Link", style: .default) { [weak self] _ in
                    guard let self else { return }
                    let invitation = GroupInvitation(group: (GroupInvitation.name(of: group), url))
                    let sheet = UIActivityViewController(activityItems: [invitation.message], applicationActivities: nil)
                    sheet.popoverPresentationController?.sourceView = source
                    present(sheet, animated: true)
                })
                options.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel))
                options.popoverPresentationController?.sourceView = source
                present(options, animated: true)
            } catch CloudKitSyncError.shareLinkNotPublic where !crossPlatform && !allowPublicUpgrade {
                guard let self, canPresentGroupShare else { return }
                let confirm = UIAlertController(
                    title: "Enable Public Invite Link?",
                    message: "“\(GroupInvitation.name(of: group))” is currently shared privately. Enabling an iCloud invite link lets anyone on iPhone with the link join and send taps.",
                    preferredStyle: .alert
                )
                confirm.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel))
                confirm.addAction(UIAlertAction(title: "Enable Link", style: .default) { [weak self] _ in
                    self?.invite(to: group, crossPlatform: false, allowPublicUpgrade: true)
                })
                present(confirm, animated: true)
            } catch {
                guard let self, canPresentGroupShare else { return }
                showError(crossPlatform
                          ? "Couldn’t create the link. Check your connection and notification settings, then try again."
                          : error.localizedDescription)
            }
        }
    }

    private func refresh() {
        let interactive = !loadingPhoto && !saving && !deleting
        nameField.isEnabled = interactive
        emojiField.isEnabled = interactive
        inviteButton.isEnabled = interactive && !inviteInFlight
        inviteButton.configuration?.showsActivityIndicator = inviteInFlight && !inviteCrossPlatform
        phoneLinkButton.isEnabled = interactive && !inviteInFlight
        phoneLinkButton.configuration?.showsActivityIndicator = inviteInFlight && inviteCrossPlatform
        deleteButton.isEnabled = interactive && !inviteInFlight
        deleteButton.configuration?.showsActivityIndicator = deleting
        for button in [emojiButton, photoButton, membersButton] + symbolButtons {
            button.isEnabled = interactive
        }
        updateName()
        let showsMembers = icon?.mark == .members
        membersHint.isHidden = !showsMembers
        if showsMembers {
            preview.showMembers(of: group)
        } else {
            preview.reset()
            preview.image = icon?.image() ?? photo
        }
        backgroundOptions.isHidden = showsMembers || icon == nil
        for (button, symbol) in zip(symbolButtons, availableSymbols) {
            button.isSelected = icon?.mark == .symbol(symbol.0)
            button.backgroundColor = button.isSelected ? selectedTint.color : .secondarySystemGroupedBackground
            button.tintColor = button.isSelected ? .white : .label
        }
        for (button, tint) in zip(colorButtons, GroupIcon.Tint.allCases) {
            button.isEnabled = interactive && !backgroundOptions.isHidden
            button.isSelected = icon?.tint == tint
        }
        func configure(_ button: UIButton, _ title: String, _ symbol: String, _ selected: Bool) {
            var config: UIButton.Configuration = selected ? .prominentGlass() : .glass()
            config.title = title
            config.image = UIImage(systemName: symbol)
            config.imagePlacement = .top
            config.imagePadding = 5
            config.cornerStyle = .large
            config.contentInsets = .init(top: 10, leading: 4, bottom: 10, trailing: 4)
            config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { attributes in
                var attributes = attributes
                attributes.font = .preferredFont(forTextStyle: .subheadline)
                return attributes
            }
            config.baseForegroundColor = selected ? .white : .label
            if selected { config.baseBackgroundColor = button === membersButton ? .systemBlue : selectedTint.color }
            button.configuration = config
            button.isSelected = selected
        }
        if case let .emoji(value) = icon?.mark {
            configure(emojiButton, "Emoji", "face.smiling", true)
            emojiButton.accessibilityValue = value
        } else {
            configure(emojiButton, "Emoji", "face.smiling", false)
            emojiButton.accessibilityValue = nil
        }
        configure(photoButton, "Photo", "photo", icon == nil)
        configure(membersButton, "Members", "person.3.fill", showsMembers)
        photoButton.configuration?.showsActivityIndicator = loadingPhoto
    }

    private func choose(_ mark: GroupIcon.Mark) {
        view.endEditing(true)
        Haptics.play(.selection)
        icon = GroupIcon(mark: mark, tint: mark == .members ? .blue : selectedTint)
        changedPhoto = false
        if UIAccessibility.isReduceMotionEnabled {
            refresh()
        } else {
            UIView.transition(with: preview, duration: 0.18, options: [.transitionCrossDissolve, .beginFromCurrentState]) {
                self.refresh()
            }
        }
    }

    @objc private func emojiChanged() {
        guard emojiField.markedTextRange == nil else { return }
        let emoji = emojiField.text?.last(where: GroupIcon.isEmoji)
        emojiField.text = nil
        guard let emoji else {
            Haptics.play(.warning)
            return
        }
        choose(.emoji(String(emoji)))
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        textField.resignFirstResponder()
        return true
    }

    private func pickPhoto() {
        guard !loadingPhoto, !saving, presentedViewController == nil else { return }
        Haptics.play(.tap)
        view.endEditing(true)
        var config = PHPickerConfiguration(photoLibrary: .shared())
        config.filter = .images
        config.selectionLimit = 1
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = self
        present(picker, animated: true)
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else {
            photoSelection = nil
            loadingPhoto = false
            refresh()
            return
        }
        loadPhoto(from: provider)
    }

    func loadPhoto(from provider: NSItemProvider) {
        guard !saving else { return }
        let selection = UUID()
        photoSelection = selection
        loadingPhoto = true
        refresh()
        loadGroupPhoto(provider) { [weak self] image, error in
            Task { @MainActor in
                guard let self, self.photoSelection == selection else { return }
                self.photoSelection = nil
                self.loadingPhoto = false
                guard let thumbnail = image?.groupPhoto() else {
                    self.refresh()
                    self.showError(error?.localizedDescription ?? "Unable to open this photo.")
                    return
                }
                self.photo = thumbnail
                self.changedPhoto = true
                self.icon = nil
                self.refresh()
                Haptics.play(.selection)
            }
        }
    }

    @objc private func save() {
        guard saveButton.isEnabled else { return }
        view.endEditing(true)
        Haptics.play(.tap)
        saving = true
        refresh()
        let spinner = UIActivityIndicatorView(style: .medium)
        spinner.startAnimating()
        navigationItem.rightBarButtonItem = UIBarButtonItem(customView: spinner)
        navigationItem.leftBarButtonItem?.isEnabled = false
        navigationController?.isModalInPresentation = true
        view.isUserInteractionEnabled = false
        Task { [saveGroup] in
            do {
                var avatar: Data?
                if changedPhoto {
                    guard let png = photo?.pngData() else { throw CocoaError(.fileWriteUnknown) }
                    avatar = png
                } else if icon != originalIcon {
                    avatar = try icon?.pngData()
                }
                let saved = try await saveGroup(recordID, name, avatar)
                Haptics.play(.success)
                dismiss(animated: true) { [onCreated] in onCreated?(saved) }
            } catch {
                saving = false
                view.isUserInteractionEnabled = true
                navigationController?.isModalInPresentation = false
                navigationItem.leftBarButtonItem?.isEnabled = true
                navigationItem.rightBarButtonItem = saveButton
                refresh()
                showError(error.localizedDescription)
            }
        }
    }

    private func showError(_ message: String) {
        Haptics.play(.error)
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: L10n.titleDone, style: .default))
        present(alert, animated: true)
    }
}
