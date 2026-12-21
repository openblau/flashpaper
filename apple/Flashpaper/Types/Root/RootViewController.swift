// RootViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import CoreLocation
import os
import UIKit
import UserNotifications

enum RootDestination: Equatable {
    case loggedIn(account: String)
    case loggedOut
}

struct RootNavigationState {
    private(set) var requested: RootDestination?
    private(set) var dismissalID: UUID?

    mutating func request(_ destination: RootDestination) { requested = destination }
    mutating func clearRequest() { requested = nil }
    mutating func beginDismissal(_ id: UUID) { dismissalID = id }

    mutating func finishDismissal(_ id: UUID) -> Bool {
        guard dismissalID == id else { return false }
        dismissalID = nil
        return true
    }
}

enum OnboardingMediaPermissionAction: Equatable {
    case advance, request, settings
}

struct OnboardingPermissionRequests {
    private var active: [OnboardingStep: UUID] = [:]

    mutating func begin(for step: OnboardingStep) -> UUID {
        let id = UUID()
        active[step] = id
        return id
    }

    mutating func cancel(for step: OnboardingStep) { active[step] = nil }
    func contains(_ id: UUID, for step: OnboardingStep) -> Bool { active[step] == id }
}

final class RootViewController: UIViewController {
    private var cancellables = Set<AnyCancellable>()
    private var settingsReturn: AnyCancellable?
    private var didPresentOnboarding = false
    private var sharing = GroupCapturePreferences()
    private var awaitingLocationFor: OnboardingStep?
    private var isTransitioningPresentation = false
    private var isRestoringAccount = false
    private var navigationState = RootNavigationState()
    private weak var rootController: UIViewController?
    private var rootDestination: RootDestination?
    private var permissionRequests = OnboardingPermissionRequests()

    static func mediaPermissionAction(_ status: AVAuthorizationStatus,
                                      deviceAvailable: Bool) -> OnboardingMediaPermissionAction
    {
        guard deviceAvailable else { return .advance }
        return switch status {
        case .authorized: .advance
        case .notDetermined: .request
        case .denied, .restricted: .settings
        @unknown default: .advance
        }
    }

    lazy var onboarding: UINavigationController = {
        let navigation = UINavigationController(rootViewController: onboardingICloud)
        navigation.setNavigationBarHidden(true, animated: false)
        navigation.delegate = self
        navigation.modalTransitionStyle = .crossDissolve
        navigation.modalPresentationStyle = .fullScreen
        return navigation
    }()

    // MARK: - Onboarding

    lazy var onboardingICloud: OnboardingViewController = .init(
        step: .iCloud,
        title: L10n.onboardingIcloud,
        image: UIImage(systemName: "icloud.fill"),
        description: L10n.onboardingIcloudBody,
        buttonText: L10n.onboardingContinue,
        valueAction: { [weak self] controller in
            guard let self else { return }
            controller.show(error: nil)
            controller.setLoading(true)
            Task { @MainActor [self] in
                defer { controller.setLoading(false) }
                do {
                    let profile = try await CKContainer.flashpaper.signIn()
                    sharing.account = profile.stableAccountIdentifier
                    if ProfileSetupViewController.shouldPresent(for: profile, duringOnboarding: true) {
                        let setup = ProfileSetupViewController(profile: profile) { [weak self] in
                            Task { await self?.advance(after: .iCloud) }
                        }
                        controller.present(setup, animated: true)
                    } else {
                        await self.advance(after: .iCloud)
                    }
                } catch {
                    AppLogger.cloudKit.error("iCloud onboarding failed: \(error.localizedDescription, privacy: .private)")
                    controller.show(error: CKContainer.signInMessage(for: error))
                }
            }
        }
    )

    lazy var onboardingCamera: OnboardingViewController = .init(
        step: .camera,
        title: L10n.onboardingCamera,
        image: UIImage(systemName: "camera.fill"),
        description: L10n.bodyCameraUse,
        buttonText: L10n.onboardingAllowCamera,
        valueAction: { [weak self] controller in
            guard let self else { return }
            controller.show(error: nil)
            let action = Self.mediaPermissionAction(
                AVCaptureDevice.authorizationStatus(for: .video),
                deviceAvailable: AVCaptureDevice.default(for: .video) != nil
            )
            switch action {
            case .advance:
                Task { @MainActor in await self.advance(after: .camera) }
            case .settings:
                controller.show(error: "Camera access is disabled. Enable Camera for Flashpaper in Settings, then return here.")
                controller.setButtonTitle(L10n.onboardingSettings)
                self.openAppSettings(for: .camera)
            case .request:
                let request = self.beginPermissionRequest(for: .camera)
                controller.setLoading(true)
                Task { @MainActor in
                    defer { controller.setLoading(false) }
                    let granted = await AVCaptureDevice.requestAccess(for: .video)
                    guard self.finishPermissionRequest(request, for: .camera, controller: controller) else { return }
                    if granted {
                        await self.advance(after: .camera)
                    } else {
                        controller.show(error: "Camera access is required to capture taps. Tap below to enable it in Settings.")
                        controller.setButtonTitle(L10n.onboardingSettings)
                    }
                }
            }
        }
    )

    lazy var onboardingMicrophone: OnboardingViewController = .init(
        step: .microphone,
        title: L10n.onboardingMicrophone,
        image: UIImage(systemName: "mic.fill"),
        description: L10n.bodyMicrophoneUse,
        buttonText: L10n.onboardingAllowMicrophone,
        valueAction: { [weak self] controller in
            guard let self else { return }
            controller.show(error: nil)
            let action = Self.mediaPermissionAction(
                AVCaptureDevice.authorizationStatus(for: .audio),
                deviceAvailable: AVCaptureDevice.default(for: .audio) != nil
            )
            switch action {
            case .advance:
                Task { @MainActor in await self.advance(after: .microphone) }
            case .settings:
                controller.show(error: "Microphone access is disabled. Enable Microphone for Flashpaper in Settings, then return here.")
                controller.setButtonTitle(L10n.onboardingSettings)
                self.openAppSettings(for: .microphone)
            case .request:
                let request = self.beginPermissionRequest(for: .microphone)
                controller.setLoading(true)
                Task { @MainActor in
                    defer { controller.setLoading(false) }
                    let granted = await AVCaptureDevice.requestAccess(for: .audio)
                    guard self.finishPermissionRequest(request, for: .microphone, controller: controller) else { return }
                    if granted {
                        await self.advance(after: .microphone)
                    } else {
                        controller.show(error: "Microphone access is required to record audio with video taps. Tap below to enable it in Settings.")
                        controller.setButtonTitle(L10n.onboardingSettings)
                    }
                }
            }
        }
    )

    lazy var onboardingNotifications: OnboardingViewController = .init(
        step: .notifications,
        title: L10n.onboardingNotifications,
        image: UIImage(systemName: "bell.fill"),
        description: L10n.bodyNotificationsUse,
        buttonText: L10n.onboardingAllowNotifications,
        secondaryButtonText: L10n.onboardingNotNow,
        valueAction: { [weak self] controller in
            guard let self else { return }
            let request = self.beginPermissionRequest(for: .notifications)
            controller.setLoading(true)
            Task { @MainActor in
                defer { controller.setLoading(false) }
                do {
                    _ = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
                } catch {
                    AppLogger.userNotification.error("Notification permission failed: \(error.localizedDescription, privacy: .public)")
                }
                guard self.finishPermissionRequest(request, for: .notifications, controller: controller) else { return }
                await self.advance(after: .notifications)
            }
        },
        secondaryAction: { [weak self] _ in
            guard let self else { return }
            self.cancelPermissionRequest(for: .notifications)
            Task { @MainActor in
                await self.advance(after: .notifications)
            }
        }
    )

    lazy var onboardingMotion: OnboardingViewController = .init(
        step: .motion,
        title: L10n.onboardingMotion,
        image: UIImage(systemName: "figure.walk.motion"),
        description: L10n.bodyMotionUse,
        buttonText: L10n.onboardingAllowMotion,
        secondaryButtonText: L10n.onboardingNotNow,
        valueAction: { [weak self] controller in
            guard let self else { return }
            let request = beginPermissionRequest(for: .motion)
            controller.setLoading(true)
            Task {
                let approved = await MotionSensor.requestAccess()
                controller.setLoading(false)
                guard self.finishPermissionRequest(request, for: .motion, controller: controller) else { return }
                self.sharing.recordOnboardingDecision(for: .motion, approved: approved)
                await self.advance(after: .motion)
            }
        },
        secondaryAction: { [weak self] _ in
            guard let self else { return }
            self.cancelPermissionRequest(for: .motion)
            self.sharing.recordOnboardingDecision(for: .motion, approved: false)
            Task { await self.advance(after: .motion) }
        }
    )

    lazy var onboardingWeather: OnboardingViewController = .init(
        step: .weather,
        title: L10n.onboardingWeather,
        image: UIImage(systemName: "cloud.sun"),
        description: L10n.bodyWeatherUse,
        buttonText: L10n.onboardingWeatherReady,
        secondaryButtonText: L10n.onboardingNotNow,
        valueAction: { [weak self] page in
            guard let self, page.presentedViewController == nil else { return }
            let alert = SensorSharingPrompt.weather.alert { [weak self] approved in
                if approved { self?.requestWeatherAccess() }
                else { self?.finishWeather(false) }
            }
            page.present(alert, animated: true)
        },
        secondaryAction: { [weak self] _ in self?.finishWeather(false) }
    )

    private func requestWeatherAccess() {
        // Weather uses the same iOS location grant as the map. Consent to
        // include the approximate area is a separate choice in Flashpaper.
        switch Current.locationManager.authorizationStatus {
        case .authorizedAlways, .authorizedWhenInUse:
            finishWeather(true)
        case .notDetermined:
            awaitingLocationFor = .weather
            onboardingWeather.setLoading(true)
            Current.locationManager.requestWhenInUseAuthorization()
        case .denied, .restricted:
            openAppSettings(for: .weather)
        @unknown default:
            finishWeather(false)
        }
    }

    private func finishWeather(_ approved: Bool) {
        awaitingLocationFor = nil
        sharing.recordOnboardingDecision(for: .weather, approved: approved)
        completeOnboarding()
    }

    private func finishMapLocation(_ status: CLAuthorizationStatus) {
        awaitingLocationFor = nil
        let approved = status == .authorizedAlways || status == .authorizedWhenInUse
        sharing.recordOnboardingDecision(for: .location, approved: approved)
        onboardingLocation.setLoading(false)
        Task { await advance(after: .location) }
    }

    lazy var onboardingLocation: OnboardingViewController = .init(
        step: .location,
        title: L10n.onboardingLocation,
        image: UIImage(systemName: "mappin.and.ellipse"),
        description: L10n.bodyLocationUse,
        buttonText: L10n.onboardingAllowLocation,
        secondaryButtonText: L10n.onboardingNotNow,
        valueAction: { [weak self] controller in
            guard let self else { return }
            let status = Current.locationManager.authorizationStatus
            if status == .notDetermined {
                awaitingLocationFor = .location
                controller.setLoading(true)
                Current.locationManager.requestWhenInUseAuthorization()
            } else {
                finishMapLocation(status)
            }
        },
        secondaryAction: { [weak self] _ in
            self?.awaitingLocationFor = nil
            self?.sharing.recordOnboardingDecision(for: .location, approved: false)
            Task { await self?.advance(after: .location) }
        }
    )

    func beginPermissionRequest(for step: OnboardingStep) -> UUID {
        permissionRequests.begin(for: step)
    }

    func cancelPermissionRequest(for step: OnboardingStep) {
        permissionRequests.cancel(for: step)
        if step == .location { awaitingLocationFor = nil }
    }

    func finishPermissionRequest(_ id: UUID, for step: OnboardingStep,
                                 controller: OnboardingViewController) -> Bool
    {
        guard permissionRequests.contains(id, for: step) else { return false }
        permissionRequests.cancel(for: step)
        guard onboarding.topViewController === controller else { return false }
        return true
    }

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        bootstrap()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        restoreSessionIfNeeded()
    }

    // A scene can be launched while the phone is locked. Recheck on activation
    // before treating missing preferences as a first launch.
    func restoreSessionIfNeeded() {
        guard !ProcessInfo.processInfo.isRunningUnitTests, !isTransitioningPresentation,
              UIApplication.shared.isProtectedDataAvailable else { return }
        reconcileRoot()
        guard !isTransitioningPresentation else { return }
        if let signedIn = presentedViewController as? LoggedInViewController {
            signedIn.showCameraIfNeeded()
            return
        }
        guard presentedViewController != nil || viewIfLoaded?.window != nil else { return }
        guard UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete) else {
            guard presentedViewController == nil, !didPresentOnboarding else { return }
            didPresentOnboarding = true
            present(onboarding, animated: false)
            return
        }

        // Do not gate the camera on a network round trip for an existing session.
        if Current.cloudKitUserSubject.value != nil {
            login()
            return
        }
        guard !isRestoringAccount,
              (presentedViewController as? LoggedOutViewController)?.loginButton.isEnabled != false else { return }
        isRestoringAccount = true
        Task {
            defer { isRestoringAccount = false }
            await CKContainer.flashpaper.currentUser(refresh: true)
            if Current.cloudKitUserSubject.value != nil {
                login()
            } else {
                logout()
            }
        }
    }

    // MARK: - Private

    private func advance(after step: OnboardingStep) async {
        for candidate in OnboardingStep.allCases.dropFirst(step.rawValue + 1) {
            if await needsPrompt(for: candidate) {
                pushOnboardingController(controller(for: candidate))
                return
            }
        }
        completeOnboarding()
    }

    private func needsPrompt(for step: OnboardingStep) async -> Bool {
        switch step {
        case .iCloud:
            return true
        case .camera:
            return Self.mediaPermissionAction(
                AVCaptureDevice.authorizationStatus(for: .video),
                deviceAvailable: AVCaptureDevice.default(for: .video) != nil
            ) != .advance
        case .microphone:
            return Self.mediaPermissionAction(
                AVCaptureDevice.authorizationStatus(for: .audio),
                deviceAvailable: AVCaptureDevice.default(for: .audio) != nil
            ) != .advance
        case .notifications:
            let settings = await UNUserNotificationCenter.current().notificationSettings()
            return settings.authorizationStatus == .notDetermined
        case .location:
            let status = Current.locationManager.authorizationStatus
            return sharing.onboardingDecision(for: .location) == nil &&
                (status == .notDetermined || status == .authorizedAlways || status == .authorizedWhenInUse)
        case .motion:
            return MotionSensor.available && sharing.onboardingDecision(for: .motion) == nil &&
                (MotionSensor.permission == .notDetermined || MotionSensor.permission == .authorized)
        case .weather:
            return !sharing.hasWeatherDecision
        }
    }

    private func controller(for step: OnboardingStep) -> OnboardingViewController {
        switch step {
        case .iCloud: return onboardingICloud
        case .camera: return onboardingCamera
        case .microphone: return onboardingMicrophone
        case .notifications: return onboardingNotifications
        case .location: return onboardingLocation
        case .motion: return onboardingMotion
        case .weather: return onboardingWeather
        }
    }

    private func pushOnboardingController(_ next: OnboardingViewController) {
        guard !onboarding.viewControllers.contains(next) else { return }
        onboarding.pushViewController(next, animated: true)
    }

    private func completeOnboarding() {
        settingsReturn = nil
        (onboarding.topViewController as? OnboardingViewController)?.setLoading(false)
        UserDefaults.standard.set(true, forKey: Constant.isOnboardingComplete)
        if presentedViewController === onboarding { Haptics.play(.success) }
        login()
    }

    private func login() {
        guard let profile = Current.cloudKitUserSubject.value else {
            requestRoot(.loggedOut)
            return
        }
        requestRoot(.loggedIn(account: profile.stableAccountIdentifier))
    }

    private func logout() {
        requestRoot(.loggedOut)
    }

    func requestRoot(_ destination: RootDestination) {
        navigationState.request(destination)
        reconcileRoot()
    }

    var isSettlingRoot: Bool { isTransitioningPresentation || navigationState.requested != nil }

    private func reconcileRoot() {
        guard !isTransitioningPresentation, let destination = navigationState.requested else { return }
        if rootMatches(destination) {
            navigationState.clearRequest()
            return
        }
        guard let presented = presentedViewController else {
            // Keep the request until the presented root matches it, so a refused presentation retries.
            showRoot(destination)
            return
        }

        (presented as? LoggedInViewController)?.invalidateForRootDismissal()
        let childModal = presented.presentedViewController
        let watched = [presented, childModal].compactMap { $0 }
        let dismissal = beginRootTransition()
        if childModal != nil {
            // Dismiss the entire modal stack atomically from RootViewController so
            // dismissing a child modal never re-invokes `presented.viewDidAppear(_:)` (F102).
            dismiss(animated: true) { [weak self] in
                self?.finishRootTransition(dismissal)
            }
        } else {
            presented.dismiss(animated: true) { [weak self] in
                self?.finishRootTransition(dismissal)
            }
        }
        watchRootTransition(dismissal, controllers: watched)
    }

    // A presentation or dismissal UIKit refuses (for example once the root view has
    // left the window) never calls its completion. Release the lock and retry instead.
    private func beginRootTransition() -> UUID {
        isTransitioningPresentation = true
        let id = UUID()
        navigationState.beginDismissal(id)
        return id
    }

    private struct WeakViewController {
        weak var value: UIViewController?
    }

    // Call after present or dismiss, once UIKit has created the transition.
    private func watchRootTransition(_ id: UUID, controller: UIViewController) {
        watchRootTransition(id, controllers: [controller])
    }

    private func watchRootTransition(_ id: UUID, controllers: [UIViewController]) {
        for controller in controllers {
            controller.transitionCoordinator?.animate(alongsideTransition: nil) { [weak self] context in
                guard context.isCancelled else { return }
                self?.finishRootTransition(id)
            }
        }
        checkRootTransition(id, controllers: controllers.map(WeakViewController.init))
    }

    private func checkRootTransition(_ id: UUID, controllers: [WeakViewController]) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self, navigationState.dismissalID == id else { return }
            if controllers.contains(where: {
                guard let controller = $0.value else { return false }
                return controller.isBeingPresented || controller.isBeingDismissed
            }) {
                checkRootTransition(id, controllers: controllers)
                return
            }
            finishRootTransition(id)
        }
    }

    private func finishRootTransition(_ id: UUID) {
        guard navigationState.finishDismissal(id) else { return }
        isTransitioningPresentation = false
        // Completions can run inside UIKit's transition bookkeeping.
        DispatchQueue.main.async { [weak self] in self?.reconcileRoot() }
    }

    private func rootMatches(_ destination: RootDestination) -> Bool {
        guard let presented = presentedViewController else { return false }
        return presented === rootController && rootDestination == destination
    }

    // Tests replace the signed-in camera, which would otherwise start CloudKit work.
    var makeRootController: (RootDestination) -> UIViewController = { destination in
        switch destination {
        case .loggedIn: LoggedInViewController()
        case .loggedOut: LoggedOutViewController()
        }
    }

    private func showRoot(_ destination: RootDestination) {
        let controller = makeRootController(destination)
        controller.modalPresentationStyle = .fullScreen
        rootController = controller
        rootDestination = destination
        let presentation = beginRootTransition()
        present(controller, animated: destination == .loggedOut) { [weak self] in
            self?.finishRootTransition(presentation)
        }
        watchRootTransition(presentation, controller: controller)
    }

    private func openAppSettings(for step: OnboardingStep) {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        let page = controller(for: step)
        // Only recheck after an explicit trip to Settings, never after the system prompt.
        if let scene = page.view.window?.windowScene {
            settingsReturn = NotificationCenter.default.publisher(for: UIScene.didActivateNotification, object: scene)
                .first()
                .sink { [weak self, weak page] _ in
                    Task { @MainActor in
                        guard let self, let page, self.presentedViewController === self.onboarding,
                              self.onboarding.topViewController === page, !self.isTransitioningPresentation else { return }
                        if step == .weather {
                            let status = Current.locationManager.authorizationStatus
                            self.finishWeather(status == .authorizedAlways || status == .authorizedWhenInUse)
                            return
                        }
                        guard !(await self.needsPrompt(for: step)) else { return }
                        page.show(error: nil)
                        page.setLoading(true)
                        defer { page.setLoading(false) }
                        await self.advance(after: step)
                    }
                }
        }
        UIApplication.shared.open(url)
    }
}

// MARK: - ViewBootstrappable

extension RootViewController: ViewBootstrappable {
    func configureStreams() {
        // Tests mount their own camera. A cached account would present a second camera
        // that also responds to the test's editor and keyboard events.
        guard !ProcessInfo.processInfo.isRunningUnitTests else { return }
        Current.currentLocationAuthorizationSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] status in
                guard let self, status != .notDetermined,
                      !UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete),
                      let page = self.onboarding.topViewController as? OnboardingViewController,
                      self.awaitingLocationFor == page.step else { return }
                if page.step == .location {
                    self.finishMapLocation(status)
                } else if page.step == .weather {
                    self.finishWeather(status == .authorizedAlways || status == .authorizedWhenInUse)
                }
            }
            .store(in: &cancellables)

        Current.cloudKitUserSubject
            .map { $0?.stableAccountIdentifier }
            .removeDuplicates()
            // The initial nil means the cached profile hasn't loaded yet.
            // Let restoreSessionIfNeeded finish before presenting sign-in.
            .dropFirst()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] account in
                guard let self, UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete) else { return }
                if account != nil {
                    self.login()
                } else {
                    self.logout()
                }
            }
            .store(in: &cancellables)
    }
}

extension RootViewController: UINavigationControllerDelegate {
    func navigationController(_: UINavigationController,
                              animationControllerFor operation: UINavigationController.Operation,
                              from _: UIViewController,
                              to _: UIViewController) -> UIViewControllerAnimatedTransitioning?
    {
        operation == .push ? OnboardingTransition() : nil
    }
}
