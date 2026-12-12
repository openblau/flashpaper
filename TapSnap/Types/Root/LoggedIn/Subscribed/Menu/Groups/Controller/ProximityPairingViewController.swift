// ProximityPairingViewController.swift
// Copyright (c) 2026 Tapsnap, LLC

import CloudKit
import Combine
import UIKit

/// Dedicated Tap-to-Pair modal for joining or sharing TapSnap groups by bringing two iPhones top-to-top.
final class ProximityPairingViewController: UIViewController {
    private let coordinator = ProximityPairingCoordinator()
    private var cancellables = Set<AnyCancellable>()

    private let initialRole: PairingRole
    private var selectedGroup: CKRecord?
    private var availableGroups: [CKRecord] = []

    private let softHaptic = UIImpactFeedbackGenerator(style: .soft)
    private var lastHapticZone = 0
    private var isPulseAnimating = false

    // MARK: - Views

    private let topGlowView: TopProximityGlowView = {
        let v = TopProximityGlowView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.isUserInteractionEnabled = false
        v.alpha = 0.25
        return v
    }()

    private lazy var modeControl: UISegmentedControl = {
        let sc = UISegmentedControl(items: ["Join Group", "Share Group"])
        sc.translatesAutoresizingMaskIntoConstraints = false
        sc.selectedSegmentIndex = (initialRole == .host) ? 1 : 0
        sc.addTarget(self, action: #selector(modeChangedAction), for: .valueChanged)
        return sc
    }()

    private lazy var groupSelectorScrollView: UIScrollView = {
        let sv = UIScrollView()
        sv.translatesAutoresizingMaskIntoConstraints = false
        sv.showsHorizontalScrollIndicator = false
        sv.alwaysBounceHorizontal = true
        sv.isHidden = (initialRole != .host)
        return sv
    }()

    private lazy var groupSelectorStack: UIStackView = {
        let sv = UIStackView()
        sv.translatesAutoresizingMaskIntoConstraints = false
        sv.axis = .horizontal
        sv.spacing = 8
        sv.alignment = .center
        return sv
    }()

    private let radarStageView: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        return v
    }()

    private let outerPulseRing: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.layer.borderWidth = 2
        v.layer.borderColor = UIColor.systemBlue.withAlphaComponent(0.35).cgColor
        v.backgroundColor = UIColor.systemBlue.withAlphaComponent(0.06)
        return v
    }()

    private let innerPulseRing: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.layer.borderWidth = 2
        v.layer.borderColor = UIColor.systemBlue.withAlphaComponent(0.55).cgColor
        v.backgroundColor = UIColor.systemBlue.withAlphaComponent(0.12)
        return v
    }()

    private let iconBadgeView: UIView = {
        let v = UIView()
        v.translatesAutoresizingMaskIntoConstraints = false
        v.backgroundColor = UIColor.systemBlue.withAlphaComponent(0.18)
        v.layer.borderWidth = 1.5
        v.layer.borderColor = UIColor.systemBlue.withAlphaComponent(0.5).cgColor
        return v
    }()

    private let centerIconView: UIImageView = {
        let iv = UIImageView(image: UIImage(systemName: "iphone.gen3.radiowaves.left.and.right"))
        iv.translatesAutoresizingMaskIntoConstraints = false
        iv.contentMode = .scaleAspectFit
        iv.tintColor = .systemBlue
        iv.preferredSymbolConfiguration = UIImage.SymbolConfiguration(pointSize: 44, weight: .semibold)
        return iv
    }()

    private let spinnerView: UIActivityIndicatorView = {
        let v = UIActivityIndicatorView(style: .medium)
        v.translatesAutoresizingMaskIntoConstraints = false
        v.hidesWhenStopped = true
        return v
    }()

    private let distancePillLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.monospacedDigitSystemFont(ofSize: 13, weight: .semibold)
        l.textColor = .systemBlue
        l.textAlignment = .center
        l.backgroundColor = UIColor.systemBlue.withAlphaComponent(0.14)
        l.layer.cornerRadius = 13
        l.clipsToBounds = true
        l.isHidden = true
        return l
    }()

    let statusTitleLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.preferredFont(forTextStyle: .title2)
        l.textColor = .label
        l.textAlignment = .center
        l.numberOfLines = 0
        return l
    }()

    let statusSubtitleLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.preferredFont(forTextStyle: .body)
        l.textColor = .secondaryLabel
        l.textAlignment = .center
        l.numberOfLines = 0
        return l
    }()

    private let pairedSummaryLabel: UILabel = {
        let l = UILabel()
        l.translatesAutoresizingMaskIntoConstraints = false
        l.font = UIFont.preferredFont(forTextStyle: .footnote)
        l.textColor = .systemGreen
        l.textAlignment = .center
        l.numberOfLines = 0
        l.isHidden = true
        return l
    }()

    lazy var actionButton: UIButton = {
        var config = UIButton.Configuration.filled()
        config.baseBackgroundColor = .systemBlue
        config.baseForegroundColor = .white
        config.cornerStyle = .large
        config.contentInsets = NSDirectionalEdgeInsets(top: 14, leading: 24, bottom: 14, trailing: 24)
        let b = UIButton(configuration: config)
        b.translatesAutoresizingMaskIntoConstraints = false
        b.isHidden = true
        b.addTarget(self, action: #selector(primaryActionTapped), for: .touchUpInside)
        return b
    }()

    private enum PrimaryButtonMode {
        case none
        case sendInviteNow
        case createGroup
        case retry
        case done
    }

    private var buttonMode: PrimaryButtonMode = .none

    // MARK: - Init

    init(initialGroup: CKRecord? = nil) {
        selectedGroup = initialGroup
        initialRole = (initialGroup != nil) ? .host : .join
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Tap to Pair"
        view.backgroundColor = .systemBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .close,
            target: self,
            action: #selector(closeAction)
        )
        bootstrap()
        syncAvailableGroups(Current.cloudKitGroupsSubject.value ?? [])
        startActiveMode()

        Task {
            await CKContainer.tapsnap.fetchAllGroups()
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        outerPulseRing.layer.cornerRadius = outerPulseRing.bounds.width / 2
        innerPulseRing.layer.cornerRadius = innerPulseRing.bounds.width / 2
        iconBadgeView.layer.cornerRadius = iconBadgeView.bounds.width / 2
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        startIdlePulseIfAllowed()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if isBeingDismissed || navigationController?.isBeingDismissed == true {
            stopIdlePulse()
            coordinator.stop()
        }
    }

    deinit {
        // Coordinator cleans up on viewWillDisappear; MainActor-isolated stop handled there.
    }

    // MARK: - Mode Management

    private func startActiveMode() {
        lastHapticZone = 0
        if modeControl.selectedSegmentIndex == 1 {
            groupSelectorScrollView.isHidden = false
            if let group = selectedGroup ?? availableGroups.first {
                selectedGroup = group
                rebuildGroupPills()
                coordinator.startHosting(group: group)
            } else {
                coordinator.stop()
                applyEmptyHostState()
            }
        } else {
            groupSelectorScrollView.isHidden = true
            coordinator.startJoining()
        }
    }

    private func applyEmptyHostState() {
        updateAccentColor(.systemBlue)
        centerIconView.image = UIImage(systemName: "person.2.badge.plus")
        statusTitleLabel.text = "Create a Group to Share"
        statusSubtitleLabel.text = "You don't have any groups yet. Create one now and tap two iPhones together to invite friends."
        distancePillLabel.isHidden = true
        spinnerView.stopAnimating()
        configureActionButton(mode: .createGroup, title: "Create Group")
    }

    private func syncAvailableGroups(_ groups: [CKRecord]) {
        availableGroups = groups
        if let selected = selectedGroup,
           let refreshed = groups.first(where: { $0.recordID == selected.recordID }) {
            selectedGroup = refreshed
        } else if selectedGroup == nil {
            selectedGroup = groups.first
        }
        rebuildGroupPills()

        if modeControl.selectedSegmentIndex == 1,
           case .idle = coordinator.stateSubject.value,
           let group = selectedGroup {
            coordinator.startHosting(group: group)
        }
    }

    private func rebuildGroupPills() {
        groupSelectorStack.arrangedSubviews.forEach { view in
            groupSelectorStack.removeArrangedSubview(view)
            view.removeFromSuperview()
        }

        for (index, group) in availableGroups.enumerated() {
            let isSelected = (group.recordID == selectedGroup?.recordID)
            let name = (group[GroupKey.name] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Group"
            var config = isSelected ? UIButton.Configuration.filled() : UIButton.Configuration.tinted()
            config.title = name
            config.cornerStyle = .capsule
            config.baseBackgroundColor = isSelected ? .systemBlue : .secondarySystemBackground
            config.baseForegroundColor = isSelected ? .white : .label
            config.contentInsets = NSDirectionalEdgeInsets(top: 8, leading: 14, bottom: 8, trailing: 14)

            let button = UIButton(configuration: config)
            button.tag = index
            button.addTarget(self, action: #selector(groupPillTapped(_:)), for: .touchUpInside)
            groupSelectorStack.addArrangedSubview(button)
        }

        var addConfig = UIButton.Configuration.tinted()
        addConfig.title = "New"
        addConfig.image = UIImage(systemName: "plus")
        addConfig.imagePadding = 4
        addConfig.cornerStyle = .capsule
        addConfig.baseBackgroundColor = .tertiarySystemBackground
        addConfig.baseForegroundColor = .systemBlue
        addConfig.contentInsets = NSDirectionalEdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 14)
        let addButton = UIButton(configuration: addConfig)
        addButton.addTarget(self, action: #selector(createNewGroupForPairingAction), for: .touchUpInside)
        groupSelectorStack.addArrangedSubview(addButton)
    }

    // MARK: - Actions

    @objc private func closeAction() {
        Haptics.play(.cancel)
        stopIdlePulse()
        coordinator.stop()
        dismiss(animated: true)
    }

    @objc private func modeChangedAction() {
        Haptics.play(.selection)
        startActiveMode()
    }

    @objc private func groupPillTapped(_ sender: UIButton) {
        guard availableGroups.indices.contains(sender.tag) else { return }
        let group = availableGroups[sender.tag]
        guard group.recordID != selectedGroup?.recordID || coordinator.role != .host else { return }
        Haptics.play(.selection)
        selectedGroup = group
        rebuildGroupPills()
        coordinator.startHosting(group: group)
    }

    @objc private func createNewGroupForPairingAction() {
        Haptics.play(.tap)
        let alert = NewGroupAlertFactory.makeAlert { [weak self] name in
            guard let self else { return }
            self.spinnerView.startAnimating()
            self.statusTitleLabel.text = "Creating \(name)..."
            Task { @MainActor [weak self] in
                guard let self else { return }
                do {
                    let group = try await CKContainer.tapsnap.createGroupForPairing(named: name)
                    Haptics.play(.success)
                    self.selectedGroup = group
                    self.modeControl.selectedSegmentIndex = 1
                    self.groupSelectorScrollView.isHidden = false
                    self.syncAvailableGroups(Current.cloudKitGroupsSubject.value ?? [group])
                    self.coordinator.startHosting(group: group)
                } catch {
                    self.spinnerView.stopAnimating()
                    self.render(state: .error(error.localizedDescription))
                }
            }
        }
        present(alert, animated: true)
    }

    @objc private func primaryActionTapped() {
        switch buttonMode {
        case .none:
            break
        case .sendInviteNow:
            coordinator.sendInviteManually()
        case .createGroup:
            createNewGroupForPairingAction()
        case .retry:
            Haptics.play(.tap)
            startActiveMode()
        case .done:
            closeAction()
        }
    }

    // MARK: - Rendering State & Proximity Feedback

    func render(state: PairingState) {
        switch state {
        case .idle:
            if modeControl.selectedSegmentIndex == 1 && availableGroups.isEmpty {
                applyEmptyHostState()
            }

        case let .preparingShare(groupName):
            updateAccentColor(.systemBlue)
            centerIconView.image = UIImage(systemName: "icloud.and.arrow.up")
            statusTitleLabel.text = "Preparing \(groupName)..."
            statusSubtitleLabel.text = "Setting up iCloud share link for nearby pairing."
            distancePillLabel.isHidden = true
            spinnerView.startAnimating()
            configureActionButton(mode: .none, title: nil)
            updateProximityVisuals(closeness: 0)

        case let .searching(role, groupName):
            updateAccentColor(.systemBlue)
            centerIconView.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
            distancePillLabel.isHidden = true
            spinnerView.stopAnimating()
            configureActionButton(mode: .none, title: nil)
            updateProximityVisuals(closeness: 0)
            startIdlePulseIfAllowed()

            switch role {
            case .join:
                statusTitleLabel.text = "Hold Near a Friend's iPhone"
                statusSubtitleLabel.text = "Have your friend open Tap to Pair in Share Group mode, then touch the tops of both iPhones together."
            case .host:
                let title = groupName ?? "Group"
                statusTitleLabel.text = "Sharing \"\(title)\""
                statusSubtitleLabel.text = "Have your friend open Tap to Pair, then touch the tops of both iPhones together."
            }

        case let .peerDiscovered(role, peerName, groupName):
            updateAccentColor(.systemBlue)
            centerIconView.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
            spinnerView.startAnimating()
            distancePillLabel.isHidden = true
            configureActionButton(mode: .none, title: nil)
            if role == .join, let groupName, !groupName.isEmpty {
                statusTitleLabel.text = "Connecting to \(peerName)..."
                statusSubtitleLabel.text = "Found \"\(groupName)\". Bring the tops of both iPhones closer."
            } else {
                statusTitleLabel.text = "Connecting to \(peerName)..."
                statusSubtitleLabel.text = "Hold both iPhones close together."
            }

        case let .connected(role, peer, groupName):
            updateAccentColor(.systemBlue)
            centerIconView.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
            spinnerView.stopAnimating()
            updateProximityVisuals(closeness: peer.closeness)
            triggerProximityHapticsIfNeeded(closeness: peer.closeness)

            if peer.uwbAvailable {
                if let meters = peer.distanceMeters {
                    let cm = max(1, Int((meters * 100).rounded()))
                    distancePillLabel.text = "  \(cm) cm — bring tops together  "
                    distancePillLabel.isHidden = false
                } else {
                    distancePillLabel.text = "  Connected — tap tops together  "
                    distancePillLabel.isHidden = false
                }
            } else {
                distancePillLabel.text = "  Connected nearby  "
                distancePillLabel.isHidden = false
            }

            switch role {
            case .host:
                let groupTitle = groupName ?? "Group"
                statusTitleLabel.text = "Connected to \(peer.displayName)"
                statusSubtitleLabel.text = peer.uwbAvailable
                    ? "Touch the tops of both iPhones together to add \(peer.displayName) to \"\(groupTitle)\"."
                    : "Tap below to send the \"\(groupTitle)\" invite to \(peer.displayName)."
                configureActionButton(mode: .sendInviteNow, title: "Send Invite Now")
            case .join:
                let groupTitle = groupName ?? "their group"
                statusTitleLabel.text = "Connected to \(peer.displayName)"
                statusSubtitleLabel.text = peer.uwbAvailable
                    ? "Touch the tops of both iPhones together to join \"\(groupTitle)\"."
                    : "Waiting for \(peer.displayName) to send the invite to \"\(groupTitle)\"."
                configureActionButton(mode: .none, title: nil)
            }

        case let .sendingInvite(peerName, groupName):
            stopIdlePulse()
            Haptics.play(.send)
            updateAccentColor(.systemGreen)
            centerIconView.image = UIImage(systemName: "paperplane.circle.fill")
            statusTitleLabel.text = "Invited \(peerName)"
            statusSubtitleLabel.text = "Sending \"\(groupName)\" over encrypted local pairing..."
            distancePillLabel.isHidden = true
            spinnerView.startAnimating()
            configureActionButton(mode: .none, title: nil)
            updateProximityVisuals(closeness: 1.0)

        case let .acceptingInvite(groupName, hostName):
            stopIdlePulse()
            Haptics.play(.tap)
            updateAccentColor(.systemGreen)
            centerIconView.image = UIImage(systemName: "icloud.and.arrow.down.fill")
            statusTitleLabel.text = "Joining \"\(groupName)\"..."
            statusSubtitleLabel.text = "Accepting iCloud group invite from \(hostName)."
            distancePillLabel.isHidden = true
            spinnerView.startAnimating()
            configureActionButton(mode: .none, title: nil)
            updateProximityVisuals(closeness: 1.0)

        case let .joined(groupName, hostName, alreadyMember):
            stopIdlePulse()
            Haptics.play(.success)
            updateAccentColor(.systemGreen)
            centerIconView.image = UIImage(systemName: "checkmark.circle.fill")
            statusTitleLabel.text = alreadyMember ? "Already in \"\(groupName)\"" : "Joined \"\(groupName)\"!"
            statusSubtitleLabel.text = alreadyMember
                ? "You're already a member of this group with \(hostName)."
                : "You're now paired with \(hostName) and ready to send encrypted taps."
            distancePillLabel.isHidden = true
            spinnerView.stopAnimating()
            configureActionButton(mode: .done, title: "Done")
            updateProximityVisuals(closeness: 1.0)

        case let .error(message):
            stopIdlePulse()
            Haptics.play(.error)
            updateAccentColor(.systemOrange)
            centerIconView.image = UIImage(systemName: "exclamationmark.triangle.fill")
            statusTitleLabel.text = "Pairing Interrupted"
            statusSubtitleLabel.text = message
            distancePillLabel.isHidden = true
            spinnerView.stopAnimating()
            configureActionButton(mode: .retry, title: "Try Again")
            updateProximityVisuals(closeness: 0)
        }
    }

    private func renderPairedMembers(_ members: [PairedMemberEvent]) {
        guard !members.isEmpty else {
            pairedSummaryLabel.isHidden = true
            return
        }
        let lines = members.prefix(4).map { event -> String in
            switch event.outcome {
            case .joined:
                return "✓ \(event.displayName) joined"
            case .alreadyMember:
                return "✓ \(event.displayName) is already in this group"
            case let .failed(reason):
                return "✕ \(event.displayName): \(reason)"
            }
        }
        pairedSummaryLabel.text = lines.joined(separator: "\n")
        pairedSummaryLabel.isHidden = false
    }

    private func configureActionButton(mode: PrimaryButtonMode, title: String?) {
        buttonMode = mode
        guard let title, mode != .none else {
            actionButton.isHidden = true
            return
        }
        var config = actionButton.configuration ?? .filled()
        config.title = title
        config.baseBackgroundColor = (mode == .done) ? .systemGreen : .systemBlue
        actionButton.configuration = config
        actionButton.isHidden = false
    }

    private func updateAccentColor(_ color: UIColor) {
        centerIconView.tintColor = color
        iconBadgeView.backgroundColor = color.withAlphaComponent(0.18)
        iconBadgeView.layer.borderColor = color.withAlphaComponent(0.55).cgColor
        innerPulseRing.layer.borderColor = color.withAlphaComponent(0.55).cgColor
        innerPulseRing.backgroundColor = color.withAlphaComponent(0.12)
        outerPulseRing.layer.borderColor = color.withAlphaComponent(0.35).cgColor
        outerPulseRing.backgroundColor = color.withAlphaComponent(0.06)
        topGlowView.tintColor = color
    }

    private func updateProximityVisuals(closeness: CGFloat) {
        let clamped = min(max(closeness, 0), 1)
        let targetGlowAlpha = 0.20 + (0.80 * clamped)
        let targetGlowScale = 1.0 + (0.35 * clamped)
        let targetBadgeScale = 1.0 + (0.14 * clamped)

        if UIAccessibility.isReduceMotionEnabled {
            UIView.animate(withDuration: 0.2, delay: 0, options: [.beginFromCurrentState, .curveEaseOut]) {
                self.topGlowView.alpha = targetGlowAlpha
                self.topGlowView.transform = .identity
                self.iconBadgeView.transform = .identity
            }
            return
        }

        UIView.animate(springDuration: 0.25, bounce: 0.0, options: [.allowUserInteraction, .beginFromCurrentState]) {
            self.topGlowView.alpha = targetGlowAlpha
            self.topGlowView.transform = CGAffineTransform(scaleX: targetGlowScale, y: targetGlowScale)
            self.iconBadgeView.transform = CGAffineTransform(scaleX: targetBadgeScale, y: targetBadgeScale)
        }
    }

    private func triggerProximityHapticsIfNeeded(closeness: CGFloat) {
        let zone: Int
        if closeness >= 0.78 {
            zone = 2
        } else if closeness >= 0.45 {
            zone = 1
        } else {
            zone = 0
        }
        if zone > lastHapticZone {
            softHaptic.prepare()
            softHaptic.impactOccurred(intensity: zone == 2 ? 0.9 : 0.55)
        }
        lastHapticZone = zone
    }

    private func startIdlePulseIfAllowed() {
        guard !isPulseAnimating, !UIAccessibility.isReduceMotionEnabled else { return }
        isPulseAnimating = true

        outerPulseRing.transform = CGAffineTransform(scaleX: 0.92, y: 0.92)
        outerPulseRing.alpha = 0.75
        UIView.animate(
            withDuration: 1.8,
            delay: 0,
            options: [.repeat, .curveEaseOut, .allowUserInteraction]
        ) {
            self.outerPulseRing.transform = CGAffineTransform(scaleX: 1.24, y: 1.24)
            self.outerPulseRing.alpha = 0.0
        }

        innerPulseRing.transform = CGAffineTransform(scaleX: 0.96, y: 0.96)
        innerPulseRing.alpha = 0.85
        UIView.animate(
            withDuration: 1.8,
            delay: 0.45,
            options: [.repeat, .curveEaseOut, .allowUserInteraction]
        ) {
            self.innerPulseRing.transform = CGAffineTransform(scaleX: 1.16, y: 1.16)
            self.innerPulseRing.alpha = 0.15
        }
    }

    private func stopIdlePulse() {
        isPulseAnimating = false
        outerPulseRing.layer.removeAllAnimations()
        innerPulseRing.layer.removeAllAnimations()
        outerPulseRing.transform = .identity
        outerPulseRing.alpha = 0.4
        innerPulseRing.transform = .identity
        innerPulseRing.alpha = 0.7
    }
}

// MARK: - ViewBootstrappable

extension ProximityPairingViewController: ViewBootstrappable {
    func configureViews() {
        view.addSubview(topGlowView)
        view.addSubview(modeControl)
        view.addSubview(groupSelectorScrollView)
        groupSelectorScrollView.addSubview(groupSelectorStack)

        view.addSubview(radarStageView)
        radarStageView.addSubview(outerPulseRing)
        radarStageView.addSubview(innerPulseRing)
        radarStageView.addSubview(iconBadgeView)
        iconBadgeView.addSubview(centerIconView)

        let textStack = UIStackView(arrangedSubviews: [distancePillLabel, spinnerView, statusTitleLabel, statusSubtitleLabel, pairedSummaryLabel])
        textStack.translatesAutoresizingMaskIntoConstraints = false
        textStack.axis = .vertical
        textStack.alignment = .center
        textStack.spacing = 10
        view.addSubview(textStack)
        view.addSubview(actionButton)

        NSLayoutConstraint.activate([
            topGlowView.topAnchor.constraint(equalTo: view.topAnchor, constant: -90),
            topGlowView.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            topGlowView.widthAnchor.constraint(equalTo: view.widthAnchor, multiplier: 1.1),
            topGlowView.heightAnchor.constraint(equalToConstant: 240),

            modeControl.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            modeControl.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 24),
            modeControl.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -24),

            groupSelectorScrollView.topAnchor.constraint(equalTo: modeControl.bottomAnchor, constant: 14),
            groupSelectorScrollView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            groupSelectorScrollView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            groupSelectorScrollView.heightAnchor.constraint(equalToConstant: 40),

            groupSelectorStack.topAnchor.constraint(equalTo: groupSelectorScrollView.contentLayoutGuide.topAnchor),
            groupSelectorStack.bottomAnchor.constraint(equalTo: groupSelectorScrollView.contentLayoutGuide.bottomAnchor),
            groupSelectorStack.leadingAnchor.constraint(equalTo: groupSelectorScrollView.contentLayoutGuide.leadingAnchor, constant: 24),
            groupSelectorStack.trailingAnchor.constraint(equalTo: groupSelectorScrollView.contentLayoutGuide.trailingAnchor, constant: -24),
            groupSelectorStack.heightAnchor.constraint(equalTo: groupSelectorScrollView.frameLayoutGuide.heightAnchor),

            radarStageView.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            radarStageView.centerYAnchor.constraint(equalTo: view.centerYAnchor, constant: -46),
            radarStageView.widthAnchor.constraint(equalToConstant: 210),
            radarStageView.heightAnchor.constraint(equalToConstant: 210),

            outerPulseRing.centerXAnchor.constraint(equalTo: radarStageView.centerXAnchor),
            outerPulseRing.centerYAnchor.constraint(equalTo: radarStageView.centerYAnchor),
            outerPulseRing.widthAnchor.constraint(equalToConstant: 196),
            outerPulseRing.heightAnchor.constraint(equalToConstant: 196),

            innerPulseRing.centerXAnchor.constraint(equalTo: radarStageView.centerXAnchor),
            innerPulseRing.centerYAnchor.constraint(equalTo: radarStageView.centerYAnchor),
            innerPulseRing.widthAnchor.constraint(equalToConstant: 148),
            innerPulseRing.heightAnchor.constraint(equalToConstant: 148),

            iconBadgeView.centerXAnchor.constraint(equalTo: radarStageView.centerXAnchor),
            iconBadgeView.centerYAnchor.constraint(equalTo: radarStageView.centerYAnchor),
            iconBadgeView.widthAnchor.constraint(equalToConstant: 104),
            iconBadgeView.heightAnchor.constraint(equalToConstant: 104),

            centerIconView.centerXAnchor.constraint(equalTo: iconBadgeView.centerXAnchor),
            centerIconView.centerYAnchor.constraint(equalTo: iconBadgeView.centerYAnchor),
            centerIconView.widthAnchor.constraint(equalToConstant: 56),
            centerIconView.heightAnchor.constraint(equalToConstant: 56),

            distancePillLabel.heightAnchor.constraint(equalToConstant: 26),

            textStack.topAnchor.constraint(equalTo: radarStageView.bottomAnchor, constant: 24),
            textStack.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 28),
            textStack.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -28),

            actionButton.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 28),
            actionButton.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -28),
            actionButton.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -20),
            actionButton.heightAnchor.constraint(equalToConstant: 52),
        ])
    }

    func configureStreams() {
        coordinator.stateSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] state in
                self?.render(state: state)
            }
            .store(in: &cancellables)

        coordinator.pairedMembersSubject
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] members in
                guard let self else { return }
                self.renderPairedMembers(members)
                switch members.first?.outcome {
                case .joined, .alreadyMember: Haptics.play(.success)
                case .failed: Haptics.play(.error)
                case nil: break
                }
            }
            .store(in: &cancellables)

        Current.cloudKitGroupsSubject
            .receive(on: DispatchQueue.main)
            .compactMap { $0 }
            .sink { [weak self] groups in
                self?.syncAvailableGroups(groups)
            }
            .store(in: &cancellables)
    }
}

// MARK: - Top-Edge Proximity Bloom View

private final class TopProximityGlowView: UIView {
    override class var layerClass: AnyClass {
        CAGradientLayer.self
    }

    private var gradientLayer: CAGradientLayer? {
        layer as? CAGradientLayer
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        tintColor = .systemBlue
        configureGradient()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func tintColorDidChange() {
        super.tintColorDidChange()
        configureGradient()
    }

    private func configureGradient() {
        guard let gradientLayer else { return }
        gradientLayer.type = .radial
        gradientLayer.startPoint = CGPoint(x: 0.5, y: 0.25)
        gradientLayer.endPoint = CGPoint(x: 1.0, y: 1.0)
        gradientLayer.colors = [
            tintColor.withAlphaComponent(0.65).cgColor,
            tintColor.withAlphaComponent(0.22).cgColor,
            UIColor.clear.cgColor,
        ]
        gradientLayer.locations = [0.0, 0.48, 1.0]
    }
}
