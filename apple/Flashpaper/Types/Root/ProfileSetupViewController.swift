// ProfileSetupViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Contacts
import ContactsUI
import PhotosUI
import UIKit

/// A private draft until the person explicitly confirms what friends will see.
final class ProfileSetupViewController: UIViewController {
    enum Mode { case setup, edit }

    private let profile: CKRecord
    private let mode: Mode
    private let onFinish: @MainActor () -> Void
    private let savedName: String?
    private let savedPhoto: UIImage?
    private var selectedPhoto: Data?
    private var editedName = false
    private var saving = false
    private var dismissalPending = false
    private var loadingPhoto = false
    private var busy: Bool { saving || loadingPhoto }
    private let photoButton = UIButton(type: .custom)
    private let photoLabel = UIButton(configuration: .plain())
    private let initials = UILabel()
    private let gradient = CAGradientLayer()
    private let status = UILabel()
    private let skipButton = UIButton(configuration: .plain())
    private let contactButton = UIButton(configuration: .plain())
    let nameField = UITextField()
    let continueButton = UIButton(configuration: .prominentGlass())

    static func shouldPresent(for profile: CKRecord, duringOnboarding: Bool, defaults: UserDefaults = .standard) -> Bool {
        let key = Constant.profileSetupKey(for: profile.stableAccountIdentifier)
        let legacyKey = Constant.profileSetupKey(for: profile.recordID.recordName)
        if defaults.bool(forKey: key) || defaults.bool(forKey: legacyKey) {
            defaults.set(true, forKey: key)
            return false
        }
        let missingName = ProfileName.usable(profile[UserAliasKey.name] as? String) == nil
        return missingName || (duringOnboarding && profile[UserAliasKey.avatar] == nil)
    }

    init(profile: CKRecord, mode: Mode = .setup, onFinish: @escaping @MainActor () -> Void = {}) {
        self.profile = profile
        self.mode = mode
        self.onFinish = onFinish
        savedName = ProfileName.usable(profile[UserAliasKey.name] as? String)
        if profile[UserAliasKey.avatar] != nil, Current.cloudKitUserSubject.value?.recordID == profile.recordID,
           let data = UserDefaults.standard.data(forKey: Constant.currentUserAvatar)
        {
            savedPhoto = UIImage(data: data)
        } else {
            savedPhoto = nil
        }
        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .pageSheet
        isModalInPresentation = true
        let compact = UISheetPresentationController.Detent.custom { min(556, $0.maximumDetentValue) }
        if #available(iOS 26.1, *) {
            compact.backgroundEffect = UIBlurEffect(style: .systemThickMaterial)
        }
        sheetPresentationController?.detents = [compact, .large()]
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        let heading = UILabel()
        heading.font = UIFontMetrics(forTextStyle: .title1).scaledFont(for: .systemFont(ofSize: 30, weight: .bold))
        heading.accessibilityTraits = .header
        heading.text = "Your profile"
        let detail = UILabel()
        detail.font = .preferredFont(forTextStyle: .body)
        detail.textColor = .secondaryLabel
        detail.text = "Choose a name and an optional photo for friends to see on your taps."
        status.font = .preferredFont(forTextStyle: .footnote)
        status.textColor = .systemRed
        status.isHidden = true
        for label in [heading, detail, status] {
            label.adjustsFontForContentSizeCategory = true
            label.textAlignment = .center
            label.numberOfLines = 0
        }

        let photo = makePhotoControl()
        nameField.text = savedName
        nameField.placeholder = "Display name"
        nameField.accessibilityLabel = nameField.placeholder
        nameField.textContentType = .name
        nameField.autocapitalizationType = .words
        nameField.autocorrectionType = .no
        nameField.returnKeyType = .done
        nameField.clearButtonMode = .whileEditing
        nameField.textAlignment = .center
        nameField.font = .preferredFont(forTextStyle: .title3)
        nameField.adjustsFontForContentSizeCategory = true
        nameField.backgroundColor = .tertiarySystemFill
        nameField.layer.cornerRadius = 16
        nameField.layer.cornerCurve = .continuous
        nameField.addTarget(self, action: #selector(nameChanged), for: .editingChanged)
        nameField.addTarget(self, action: #selector(endEditing), for: .editingDidEndOnExit)

        contactButton.configuration?.title = "Choose My Contact Card"
        contactButton.configuration?.image = UIImage(systemName: "person.crop.rectangle")
        contactButton.configuration?.imagePadding = 8
        contactButton.configuration?.baseForegroundColor = .systemBlue
        contactButton.configuration?.titleLineBreakMode = .byWordWrapping
        contactButton.accessibilityHint = "Fills in the name and photo from a contact you select."
        contactButton.addTarget(self, action: #selector(chooseContact), for: .touchUpInside)

        continueButton.configuration?.title = mode == .setup ? "Continue" : "Save"
        continueButton.configuration?.buttonSize = .large
        continueButton.configuration?.cornerStyle = .capsule
        continueButton.configuration?.baseBackgroundColor = .systemBlue
        continueButton.configuration?.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var attributes = incoming
            attributes.font = UIFont.preferredFont(forTextStyle: .headline)
            return attributes
        }
        continueButton.addTarget(self, action: #selector(save), for: .touchUpInside)
        skipButton.configuration?.title = mode == .setup ? L10n.onboardingNotNow : L10n.titleCancel
        skipButton.addTarget(self, action: #selector(skip), for: .touchUpInside)

        let scroll = UIScrollView()
        scroll.translatesAutoresizingMaskIntoConstraints = false
        scroll.keyboardDismissMode = .interactive
        scroll.contentInsetAdjustmentBehavior = .never
        view.addSubview(scroll)
        let stack = UIStackView(arrangedSubviews: [
            heading, detail, photo, photoLabel, nameField, contactButton, status, continueButton, skipButton,
        ])
        stack.translatesAutoresizingMaskIntoConstraints = false
        stack.axis = .vertical
        stack.spacing = 8
        stack.setCustomSpacing(22, after: detail)
        stack.setCustomSpacing(0, after: photo)
        stack.setCustomSpacing(4, after: nameField)
        stack.setCustomSpacing(14, after: contactButton)
        scroll.addSubview(stack)
        let content = scroll.contentLayoutGuide
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            stack.topAnchor.constraint(equalTo: content.topAnchor, constant: 32),
            stack.bottomAnchor.constraint(equalTo: content.bottomAnchor, constant: -16),
            stack.leadingAnchor.constraint(equalTo: content.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(equalTo: content.trailingAnchor, constant: -24),
            stack.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor, constant: -48),
            nameField.heightAnchor.constraint(greaterThanOrEqualToConstant: 54),
            contactButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            continueButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 54),
            skipButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            photoLabel.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
        ])
        updatePhoto()
        refresh()
        if savedName == nil {
            Task { [weak self, profile] in
                let suggestion = await CKContainer.flashpaper.suggestedProfileName(for: profile)
                self?.applySuggestedName(suggestion)
            }
        }
    }

    override func viewIsAppearing(_ animated: Bool) {
        super.viewIsAppearing(animated)
        if let scene = view.window?.windowScene {
            overrideUserInterfaceStyle = scene.traitCollection.userInterfaceStyle
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard dismissalPending else { return }
        dismissalPending = false
        saving = false
        continueButton.configuration?.showsActivityIndicator = false
        refresh()
    }

    private func makePhotoControl() -> UIView {
        let container = UIView()
        let side: CGFloat = 112
        photoButton.translatesAutoresizingMaskIntoConstraints = false
        photoButton.imageView?.contentMode = .scaleAspectFill
        photoButton.contentHorizontalAlignment = .fill
        photoButton.contentVerticalAlignment = .fill
        gradient.frame = CGRect(x: 0, y: 0, width: side, height: side)
        gradient.colors = [UIColor.systemCyan.cgColor, UIColor.systemIndigo.cgColor]
        gradient.startPoint = CGPoint(x: 0.2, y: 0)
        gradient.endPoint = CGPoint(x: 0.8, y: 1)
        photoButton.layer.insertSublayer(gradient, at: 0)
        initials.frame = gradient.frame
        initials.textColor = .white
        initials.textAlignment = .center
        initials.font = .systemFont(ofSize: 40, weight: .medium)
        initials.adjustsFontSizeToFitWidth = true
        initials.isAccessibilityElement = false
        photoButton.addSubview(initials)
        photoButton.addTarget(self, action: #selector(choosePhoto), for: .touchUpInside)
        photoLabel.addTarget(self, action: #selector(choosePhoto), for: .touchUpInside)
        photoLabel.configuration?.baseForegroundColor = .systemBlue
        photoLabel.isAccessibilityElement = false
        container.addSubview(photoButton)
        let badge = UIImageView(image: UIImage(systemName: "camera.fill"))
        badge.tintColor = .white
        badge.backgroundColor = .systemBlue
        badge.contentMode = .center
        badge.layer.cornerRadius = 18
        badge.layer.borderWidth = 2
        badge.layer.borderColor = UIColor.white.withAlphaComponent(0.75).cgColor
        badge.isAccessibilityElement = false
        badge.translatesAutoresizingMaskIntoConstraints = false
        photoButton.layer.cornerRadius = side / 2
        photoButton.clipsToBounds = true
        container.addSubview(badge)
        NSLayoutConstraint.activate([
            badge.widthAnchor.constraint(equalToConstant: 36),
            badge.heightAnchor.constraint(equalTo: badge.widthAnchor),
            badge.trailingAnchor.constraint(equalTo: photoButton.trailingAnchor),
            badge.bottomAnchor.constraint(equalTo: photoButton.bottomAnchor),
            photoButton.centerXAnchor.constraint(equalTo: container.centerXAnchor),
            photoButton.topAnchor.constraint(equalTo: container.topAnchor),
            photoButton.bottomAnchor.constraint(equalTo: container.bottomAnchor),
            photoButton.heightAnchor.constraint(equalToConstant: side),
            photoButton.widthAnchor.constraint(equalToConstant: side),
        ])
        return container
    }

    func applySuggestedName(_ name: String?) {
        guard !saving, !editedName, nameField.text?.isEmpty != false, let name = ProfileName.usable(name) else { return }
        nameField.text = name
        refresh()
    }

    @objc private func nameChanged() {
        editedName = true
        refresh()
    }

    @objc private func endEditing() {
        nameField.resignFirstResponder()
    }

    private func refresh() {
        let name = ProfileName.usable(nameField.text)
        let letters = name?.split(whereSeparator: { $0.isWhitespace }).prefix(2).compactMap(\.first) ?? []
        if letters.isEmpty {
            let person = NSTextAttachment()
            person.image = UIImage(systemName: "person.fill", withConfiguration: UIImage.SymbolConfiguration(pointSize: 50))?
                .withTintColor(.white, renderingMode: .alwaysOriginal)
            initials.attributedText = NSAttributedString(attachment: person)
        } else {
            initials.text = String(letters).localizedUppercase
        }
        nameField.isEnabled = !busy
        contactButton.isEnabled = !busy
        photoButton.isEnabled = !busy
        photoLabel.isEnabled = !busy
        skipButton.isEnabled = !saving
        continueButton.isEnabled = !busy && name != nil
    }

    private func updatePhoto() {
        let image = selectedPhoto.flatMap { UIImage(data: $0) } ?? savedPhoto
        photoButton.setImage(image, for: .normal)
        gradient.isHidden = image != nil
        initials.isHidden = image != nil
        let title = image == nil ? "Add Photo" : "Change Photo"
        photoButton.accessibilityLabel = title
        photoLabel.configuration?.title = title
    }

    @objc private func choosePhoto() {
        Haptics.play(.tap)
        endEditing()
        guard selectedPhoto != nil else { return openPicker() }
        let actions = UIAlertController(title: nil, message: nil, preferredStyle: .actionSheet)
        actions.popoverPresentationController?.sourceView = photoButton
        actions.addAction(UIAlertAction(title: "Choose Photo", style: .default) { [weak self] _ in self?.openPicker() })
        actions.addAction(UIAlertAction(title: "Undo Selection", style: .default) { [weak self] _ in
            self?.selectedPhoto = nil
            self?.updatePhoto()
        })
        actions.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        present(actions, animated: true)
    }

    private func openPicker() {
        var configuration = PHPickerConfiguration()
        configuration.filter = .images
        configuration.selectionLimit = 1
        let picker = PHPickerViewController(configuration: configuration)
        picker.delegate = self
        present(picker, animated: true)
    }

    @objc private func save() {
        guard !busy, let name = ProfileName.usable(nameField.text) else { return }
        endEditing()
        guard name != savedName || selectedPhoto != nil else { return finish() }
        Haptics.play(.tap)
        saving = true
        status.isHidden = true
        continueButton.configuration?.showsActivityIndicator = true
        refresh()
        Task {
            let saved = await CKContainer.flashpaper.updateUser(name: name == savedName ? nil : name,
                                                                avatarData: selectedPhoto, for: profile.recordID)
            if saved {
                Haptics.play(.success)
                finish()
            } else {
                continueButton.configuration?.showsActivityIndicator = false
                showError("Couldn’t save your profile. Please try again.")
            }
        }
    }

    private func showError(_ message: String) {
        saving = false
        loadingPhoto = false
        refresh()
        Haptics.play(.error)
        status.text = message
        status.isHidden = false
        UIAccessibility.post(notification: .announcement, argument: message)
    }

    @objc private func skip() {
        guard !saving else { return }
        Haptics.play(.cancel)
        if mode == .edit {
            dismiss(animated: true)
            return
        }
        finish()
    }

    private func finish() {
        saving = true
        dismissalPending = true
        refresh()
        UserDefaults.standard.set(true, forKey: Constant.profileSetupKey(for: profile.stableAccountIdentifier))
        dismiss(animated: true, completion: onFinish)
    }
}

extension ProfileSetupViewController: CNContactPickerDelegate {
    @objc private func chooseContact() {
        guard !busy else { return }
        Haptics.play(.tap)
        endEditing()
        let picker = CNContactPickerViewController()
        picker.delegate = self
        picker.predicateForSelectionOfContact = NSPredicate(value: true)
        present(picker, animated: true)
    }

    func contactPicker(_: CNContactPickerViewController, didSelect contact: CNContact) {
        guard !busy else { return }
        // The picker can return a partial contact. Reading an unfetched key raises an exception.
        var parts = PersonNameComponents()
        if contact.isKeyAvailable(CNContactGivenNameKey) { parts.givenName = contact.givenName }
        if contact.isKeyAvailable(CNContactMiddleNameKey) { parts.middleName = contact.middleName }
        if contact.isKeyAvailable(CNContactFamilyNameKey) { parts.familyName = contact.familyName }
        let name = ProfileName.usable(Current.formatter.personName.string(from: parts))
            ?? (contact.isKeyAvailable(CNContactNicknameKey) ? ProfileName.usable(contact.nickname) : nil)

        let fullImage = contact.isKeyAvailable(CNContactImageDataKey) ? contact.imageData : nil
        let image = fullImage ?? (contact.isKeyAvailable(CNContactThumbnailImageDataKey) ? contact.thumbnailImageData : nil)
        let photo = image.flatMap { UIImage(data: $0)?.profilePhotoData() }
        guard name != nil || photo != nil else {
            showError("This card has no name or photo. Choose another card or enter your name.")
            return
        }
        if let name {
            nameField.text = name
            editedName = true
        }
        if let photo {
            selectedPhoto = photo
            updatePhoto()
        }
        status.isHidden = true
        refresh()
        Haptics.play(.selection)
    }
}

extension ProfileSetupViewController: PHPickerViewControllerDelegate {
    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else { return }
        loadingPhoto = true
        status.isHidden = true
        photoLabel.configuration?.showsActivityIndicator = true
        refresh()
        provider.loadObject(ofClass: UIImage.self) { [weak self] object, _ in
            let image = object as? UIImage
            Task { @MainActor in
                guard let self, !self.saving else { return }
                self.photoLabel.configuration?.showsActivityIndicator = false
                guard let data = image?.profilePhotoData() else {
                    return self.showError("Couldn’t open that photo. Choose another one.")
                }
                self.selectedPhoto = data
                self.loadingPhoto = false
                self.updatePhoto()
                self.refresh()
                Haptics.play(.selection)
            }
        }
    }
}
