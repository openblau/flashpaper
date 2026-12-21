// ProximityPairingViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import Combine
import UIKit

@MainActor
protocol ProximityPairingSession: AnyObject {
    var offer: PhoneMembership? { get }
    func start()
    func confirm()
    func stop()
}

extension PhonePairingSession: ProximityPairingSession {}

/// Use the same verified Nearby link for every combination of phones.
final class ProximityPairingViewController: UIViewController {
    private var cancellables = Set<AnyCancellable>()

    private var phonePairing: (any ProximityPairingSession)?
    /// True from viewWillAppear until viewDidDisappear. UIKit attaches the view to its window only
    /// after viewWillAppear, so a group snapshot arriving in between must still start sharing.
    private var isVisible = false
    var makePairingSession: (UUID?, @escaping (PhonePairingSession.State) -> Void) -> any ProximityPairingSession = {
        PhonePairingSession(group: $0, update: $1)
    }

    var refreshGroups: () async -> Void = { await CKContainer.flashpaper.fetchAllGroups() }
    private let fixedGroupID: CKRecord.ID?
    private(set) var selectedGroup: CKRecord?
    private var availableGroups: [CKRecord] = []
    /// Set when a previously selected owned group disappears from `availableGroups` so we never
    /// silently substitute a different group and start advertising it without user confirmation (F029).
    private var selectionDisappeared = false
    private var currentSessionState: PhonePairingSession.State?
    private var stoppedForBackground = false
    private var stoppedForModal = false

    private var activeGroupName: String? {
        selectedGroup.map { GroupInvitation.name(of: $0) }
    }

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

    lazy var modeControl: UISegmentedControl = {
        let sc = UISegmentedControl(items: ["Join Group", "Share Group"])
        sc.translatesAutoresizingMaskIntoConstraints = false
        sc.selectedSegmentIndex = fixedGroupID == nil ? 0 : 1
        sc.addTarget(self, action: #selector(modeChangedAction), for: .valueChanged)
        return sc
    }()

    private lazy var groupSelectorScrollView: UIScrollView = {
        let sv = UIScrollView()
        sv.translatesAutoresizingMaskIntoConstraints = false
        sv.showsHorizontalScrollIndicator = false
        sv.alwaysBounceHorizontal = true
        sv.isHidden = true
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

    let spinnerView: UIActivityIndicatorView = {
        let v = UIActivityIndicatorView(style: .medium)
        v.translatesAutoresizingMaskIntoConstraints = false
        v.hidesWhenStopped = true
        return v
    }()

    let distancePillLabel: UILabel = {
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
        case join
        case confirmPhone
        case createGroup
        case retry
        case done
    }

    private var buttonMode: PrimaryButtonMode = .none
    private var joiningOffer = false

    // MARK: - Init

    init(initialGroup: CKRecord? = nil) {
        selectedGroup = initialGroup
        fixedGroupID = initialGroup?.recordID
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    isolated deinit {
        phonePairing?.stop()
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
        if let groups = Current.cloudKitGroupsSubject.value { syncAvailableGroups(groups) }

        Task { [refreshGroups] in
            await refreshGroups()
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        outerPulseRing.layer.cornerRadius = outerPulseRing.bounds.width / 2
        innerPulseRing.layer.cornerRadius = innerPulseRing.bounds.width / 2
        iconBadgeView.layer.cornerRadius = iconBadgeView.bounds.width / 2
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        isVisible = true
        startActiveMode()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        startIdlePulseIfAllowed()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        stopIdlePulse()
        // Stop as soon as this controller or any ancestor is dismissed (C0117);
        // viewDidDisappear also stops on every other disappearance (#88).
        if Self.isDismissing(self) {
            stopPairing()
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        isVisible = false
        stoppedForBackground = false
        stoppedForModal = false
        stopPairing()
    }

    static func isDismissing(_ controller: UIViewController) -> Bool {
        var current: UIViewController? = controller
        while let item = current {
            if item.isBeingDismissed || item.isMovingFromParent { return true }
            current = item.parent
        }
        return false
    }

    // MARK: - Mode Management

    private func stopPairing() {
        joiningOffer = false
        currentSessionState = nil
        phonePairing?.stop()
        phonePairing = nil
    }

    private func startActiveMode() {
        lastHapticZone = 0
        stoppedForBackground = false
        stoppedForModal = false
        stopPairing()
        guard UIApplication.shared.applicationState != .background else { return }
        let sharing = modeControl.selectedSegmentIndex == 1
        groupSelectorScrollView.isHidden = !sharing || fixedGroupID != nil
        if sharing && Current.cloudKitGroupsSubject.value == nil {
            applyLoadingGroupsState()
            return
        }
        let id = selectedGroup.flatMap { UUID(uuidString: $0.recordID.recordName) }
        if sharing && id == nil {
            if fixedGroupID == nil && !availableGroups.isEmpty && selectionDisappeared {
                applySelectGroupState()
            } else {
                applyEmptyHostState()
            }
            return
        }
        let session = makePairingSession(sharing ? id : nil) { [weak self] state in self?.renderPhone(state) }
        phonePairing = session
        session.start()
    }

    private func applySelectGroupState() {
        updateAccentColor(.systemBlue)
        centerIconView.image = UIImage(systemName: "person.2.fill")
        statusTitleLabel.text = "Select a Group to Share"
        statusSubtitleLabel.text = "Your previous group is no longer available. Choose a group above to start sharing."
        distancePillLabel.isHidden = true
        spinnerView.stopAnimating()
        stopIdlePulse()
        configureActionButton(mode: .none, title: nil)
    }

    private func applyLoadingGroupsState() {
        updateAccentColor(.systemBlue)
        centerIconView.image = UIImage(systemName: "person.2.fill")
        statusTitleLabel.text = "Loading Groups…"
        statusSubtitleLabel.text = "Your groups will be available to share in a moment."
        distancePillLabel.isHidden = true
        spinnerView.startAnimating()
        configureActionButton(mode: .none, title: nil)
    }

    private func applyEmptyHostState() {
        updateAccentColor(.systemBlue)
        centerIconView.image = UIImage(systemName: "person.2.badge.plus")
        if fixedGroupID != nil {
            statusTitleLabel.text = "Group Unavailable"
            statusSubtitleLabel.text = "Return to My Groups and try again."
            distancePillLabel.isHidden = true
            spinnerView.stopAnimating()
            configureActionButton(mode: .done, title: "Done")
            return
        }
        statusTitleLabel.text = "Create a Group to Share"
        statusSubtitleLabel.text = "You don't have any groups yet. Create one to invite a nearby phone."
        distancePillLabel.isHidden = true
        spinnerView.stopAnimating()
        configureActionButton(mode: .createGroup, title: "Create Group")
    }

    func syncAvailableGroups(_ groups: [CKRecord]) {
        availableGroups = GroupInvitation.ownedGroups(groups, restrictedTo: fixedGroupID)
        let previous = selectedGroup?.recordID
        if let previous {
            if let matched = availableGroups.first(where: { $0.recordID == previous }) {
                selectedGroup = matched
                selectionDisappeared = false
            } else {
                // Never silently substitute a different owned group when the selected group disappears (F029).
                selectedGroup = nil
                selectionDisappeared = true
            }
        } else if !selectionDisappeared {
            selectedGroup = availableGroups.first
        }
        if fixedGroupID == nil {
            rebuildGroupPills()
        } else {
            title = selectedGroup.map { GroupInvitation.name(of: $0) } ?? "Tap to Pair"
            modeControl.isHidden = true
        }
        guard modeControl.selectedSegmentIndex == 1 else { return }
        if selectionDisappeared && selectedGroup == nil {
            stopPairing()
            if isVisible {
                if fixedGroupID == nil && !availableGroups.isEmpty {
                    applySelectGroupState()
                } else {
                    applyEmptyHostState()
                }
            }
            return
        }
        if isVisible,
           presentedViewController == nil,
           navigationController?.presentedViewController == nil,
           previous != selectedGroup?.recordID || phonePairing == nil
        {
            startActiveMode()
        }
    }

    private func rebuildGroupPills() {
        for view in groupSelectorStack.arrangedSubviews {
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
        stopPairing()
        dismiss(animated: true)
    }

    @objc private func modeChangedAction() {
        Haptics.play(.selection)
        startActiveMode()
    }

    @objc private func groupPillTapped(_ sender: UIButton) {
        guard availableGroups.indices.contains(sender.tag) else { return }
        let group = availableGroups[sender.tag]
        guard group.recordID != selectedGroup?.recordID else { return }
        Haptics.play(.selection)
        selectionDisappeared = false
        selectedGroup = group
        rebuildGroupPills()
        startActiveMode()
    }

    @objc private func createNewGroupForPairingAction() {
        Haptics.play(.tap)
        stopPairing()
        stoppedForModal = true
        let editor = GroupEditorViewController { [weak self] group in
            guard let self else { return }
            self.stoppedForModal = false
            self.selectionDisappeared = false
            var groups = Current.cloudKitGroupsSubject.value ?? []
            if !groups.contains(where: { $0.recordID == group.recordID }) {
                groups.append(group)
            }
            self.selectedGroup = group
            self.modeControl.selectedSegmentIndex = 1
            self.groupSelectorScrollView.isHidden = false
            self.syncAvailableGroups(groups)
            self.startActiveMode()
        }
        editor.onDismiss = { [weak self] in
            guard let self, self.stoppedForModal else { return }
            self.stoppedForModal = false
            guard self.isVisible,
                  self.presentedViewController == nil,
                  self.navigationController?.presentedViewController == nil else { return }
            self.startActiveMode()
        }
        present(UINavigationController(rootViewController: editor), animated: true)
    }

    @objc private func primaryActionTapped() {
        switch buttonMode {
        case .none:
            break
        case .confirmPhone:
            phonePairing?.confirm()
        case .join:
            guard let session = phonePairing, let offer = session.offer,
                  let row = PeerPush.shared.memberships().first(where: { $0.id == offer.id && $0.generation == offer.generation }) else { return }
            joiningOffer = true
            renderConnectingOffer(title: row.title, showRetry: false, subtitle: "Connecting to the group owner for confirmation…")
            Task { [weak self] in
                do {
                    try await PeerPush.shared.joinGroup(row)
                    guard let self, self.phonePairing === session else { return }
                    self.joiningOffer = false
                    self.showOffer()
                } catch {
                    guard let self, self.phonePairing === session else { return }
                    self.joiningOffer = false
                    if let latest = PeerPush.shared.memberships().first(where: { $0.id == offer.id && $0.generation == offer.generation }),
                       latest.state == .member {
                        self.showOffer()
                        return
                    }
                    self.renderConnectingOffer(
                        title: row.title,
                        showRetry: true,
                        pill: "  Waiting to connect  ",
                        subtitle: "Still connecting — keep Flashpaper open on both phones and retry.",
                        animate: false
                    )
                }
            }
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

    func renderPhone(_ state: PhonePairingSession.State) {
        currentSessionState = state
        distancePillLabel.isHidden = true
        pairedSummaryLabel.isHidden = true
        spinnerView.stopAnimating()
        stopIdlePulse()
        updateProximityVisuals(closeness: 0)
        updateAccentColor(.systemBlue)
        centerIconView.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
        configureActionButton(mode: .none, title: nil)
        let share = modeControl.selectedSegmentIndex == 1
        let groupName = share ? activeGroupName : nil
        switch state {
        case .searching:
            statusTitleLabel.text = share
                ? (groupName.map { "Sharing “\($0)”" } ?? "Sharing Group")
                : "Looking for a Group"
            statusSubtitleLabel.text = share
                ? "Choose Join Group on the other phone. " + PeerStorage.disclosure
                : "Choose Share Group on the other phone. Keep both phones nearby."
            startIdlePulseIfAllowed()
        case let .verify(code):
            if let groupName {
                distancePillLabel.text = "  Sharing \(groupName)  "
                distancePillLabel.isHidden = false
            }
            statusTitleLabel.text = code
            statusSubtitleLabel.text = if let groupName {
                "Check that the codes match on both phones before sharing “\(groupName)”. Close if they differ."
            } else {
                "Check that the codes match on both phones before you pair. Close if they differ."
            }
            configureActionButton(mode: .confirmPhone, title: "Codes Match")
        case .exchanging:
            if let groupName {
                distancePillLabel.text = "  Sharing \(groupName)  "
                distancePillLabel.isHidden = false
            }
            statusTitleLabel.text = "Pairing phones"
            statusSubtitleLabel.text = "Confirm the code on the other phone to exchange public keys."
            spinnerView.startAnimating()
        case .paired:
            Haptics.play(.success)
            if modeControl.selectedSegmentIndex == 1 {
                updateAccentColor(.systemGreen)
                centerIconView.image = UIImage(systemName: "checkmark.circle.fill")
                statusTitleLabel.text = "Invitation Sent"
                statusSubtitleLabel.text = "The other person can join now or from My Groups."
                configureActionButton(mode: .done, title: "Done")
            } else { showOffer() }
        case let .failed(message):
            updateAccentColor(.systemOrange)
            centerIconView.image = UIImage(systemName: "exclamationmark.triangle.fill")
            statusTitleLabel.text = "Pairing Interrupted"
            statusSubtitleLabel.text = message
            configureActionButton(mode: .retry, title: "Try Again")
        }
    }

    private func showOffer() {
        guard let offer = phonePairing?.offer else { return }
        guard let row = PeerPush.shared.memberships().first(where: { $0.id == offer.id && $0.generation == offer.generation }) else {
            joiningOffer = false
            spinnerView.stopAnimating()
            stopIdlePulse()
            distancePillLabel.isHidden = true
            statusTitleLabel.text = "Invitation Unavailable"
            configureActionButton(mode: .done, title: "Done")
            return
        }
        renderOffer(row, connecting: joiningOffer)
    }

    func renderOffer(_ row: PhoneMembership, connecting: Bool = false) {
        if row.state == .member {
            joiningOffer = false
            spinnerView.stopAnimating()
            stopIdlePulse()
            distancePillLabel.isHidden = true
            updateAccentColor(.systemGreen)
            centerIconView.image = UIImage(systemName: "checkmark.circle.fill")
            statusTitleLabel.text = row.title
            statusSubtitleLabel.text = "You’re in this group."
            configureActionButton(mode: .done, title: "Done")
        } else if connecting {
            renderConnectingOffer(title: row.title, showRetry: false, subtitle: "Connecting to the group owner for confirmation…")
        } else if row.state == .joining {
            renderConnectingOffer(title: row.title, showRetry: true, subtitle: "Connecting — waiting for confirmation from the group owner.")
        } else {
            spinnerView.stopAnimating()
            stopIdlePulse()
            distancePillLabel.isHidden = true
            updateAccentColor(.systemBlue)
            centerIconView.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
            statusTitleLabel.text = row.title
            statusSubtitleLabel.text = PeerStorage.disclosure
            configureActionButton(mode: .join, title: "Join Group")
        }
    }

    private func renderConnectingOffer(
        title: String,
        showRetry: Bool,
        pill: String = "  Connecting…  ",
        subtitle: String,
        animate: Bool = true
    ) {
        updateAccentColor(.systemBlue)
        centerIconView.image = UIImage(systemName: "iphone.gen3.radiowaves.left.and.right")
        distancePillLabel.text = pill
        distancePillLabel.isHidden = false
        statusTitleLabel.text = title
        statusSubtitleLabel.text = subtitle
        if animate {
            spinnerView.startAnimating()
            startIdlePulseIfAllowed()
        } else {
            spinnerView.stopAnimating()
            stopIdlePulse()
        }
        configureActionButton(mode: showRetry ? .join : .none, title: showRetry ? "Retry Join" : nil)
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
        NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
            .sink { [weak self] _ in
                guard let self else { return }
                if case .paired = self.currentSessionState {
                    self.stopIdlePulse()
                    return
                }
                if self.joiningOffer {
                    self.stopIdlePulse()
                    return
                }
                if self.phonePairing != nil {
                    self.stoppedForBackground = true
                }
                self.stopPairing()
            }
            .store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)
            .sink { [weak self] _ in
                guard let self,
                      self.stoppedForBackground,
                      self.isVisible,
                      self.viewIfLoaded?.window != nil,
                      self.phonePairing == nil,
                      !self.joiningOffer,
                      self.presentedViewController == nil,
                      self.navigationController?.presentedViewController == nil else { return }
                self.stoppedForBackground = false
                self.startActiveMode()
            }
            .store(in: &cancellables)

        PeerPush.shared.groupChanges.receive(on: DispatchQueue.main)
            .sink { [weak self] in self?.showOffer() }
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

    @available(*, unavailable)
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
