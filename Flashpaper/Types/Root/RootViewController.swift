// RootViewController.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import Combine
import CoreLocation
import os
import UIKit
import UserNotifications

final class RootViewController: UIViewController {
    private var cancellables = Set<AnyCancellable>()
    private var settingsReturn: AnyCancellable?
    private var didPresentOnboarding = false
    private var isTransitioningPresentation = false

    lazy var onboarding: UINavigationController = {
        let navigation = UINavigationController(rootViewController: onboardingICloud)
        navigation.setNavigationBarHidden(true, animated: false)
        navigation.delegate = self
        navigation.modalTransitionStyle = .crossDissolve
        navigation.modalPresentationStyle = .fullScreen
        return navigation
    }()

    // MARK: - Onboarding

    lazy var onboardingICloud: OnboardingViewController = {
        OnboardingViewController(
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
    }()

    lazy var onboardingCamera: OnboardingViewController = {
        OnboardingViewController(
            step: .camera,
            title: L10n.onboardingCamera,
            image: UIImage(systemName: "camera.fill"),
            description: L10n.bodyCameraUse,
            buttonText: L10n.onboardingAllowCamera,
            valueAction: { [weak self] controller in
                guard let self else { return }
                controller.show(error: nil)
                // On Simulator without camera hardware, continue onboarding cleanly.
                guard AVCaptureDevice.default(for: .video) != nil else {
                    Task { @MainActor in await self.advance(after: .camera) }
                    return
                }
                switch AVCaptureDevice.authorizationStatus(for: .video) {
                case .authorized:
                    Task { @MainActor in await self.advance(after: .camera) }
                case .denied, .restricted:
                    controller.show(error: "Camera access is disabled. Enable Camera for Flashpaper in Settings, then return here.")
                    controller.setButtonTitle(L10n.onboardingSettings)
                    self.openAppSettings(for: .camera)
                case .notDetermined:
                    controller.setLoading(true)
                    Task { @MainActor in
                        defer { controller.setLoading(false) }
                        let granted = await AVCaptureDevice.requestAccess(for: .video)
                        if granted {
                            await self.advance(after: .camera)
                        } else {
                            controller.show(error: "Camera access is required to capture taps. Tap below to enable it in Settings.")
                            controller.setButtonTitle(L10n.onboardingSettings)
                        }
                    }
                @unknown default:
                    Task { @MainActor in await self.advance(after: .camera) }
                }
            }
        )
    }()

    lazy var onboardingMicrophone: OnboardingViewController = {
        OnboardingViewController(
            step: .microphone,
            title: L10n.onboardingMicrophone,
            image: UIImage(systemName: "mic.fill"),
            description: L10n.bodyMicrophoneUse,
            buttonText: L10n.onboardingAllowMicrophone,
            valueAction: { [weak self] controller in
                guard let self else { return }
                controller.show(error: nil)
                guard AVCaptureDevice.default(for: .audio) != nil else {
                    Task { @MainActor in await self.advance(after: .microphone) }
                    return
                }
                switch AVCaptureDevice.authorizationStatus(for: .audio) {
                case .authorized:
                    Task { @MainActor in await self.advance(after: .microphone) }
                case .denied, .restricted:
                    controller.show(error: "Microphone access is disabled. Enable Microphone for Flashpaper in Settings, then return here.")
                    controller.setButtonTitle(L10n.onboardingSettings)
                    self.openAppSettings(for: .microphone)
                case .notDetermined:
                    controller.setLoading(true)
                    Task { @MainActor in
                        defer { controller.setLoading(false) }
                        let granted = await AVCaptureDevice.requestAccess(for: .audio)
                        if granted {
                            await self.advance(after: .microphone)
                        } else {
                            controller.show(error: "Microphone access is required to record audio with video taps. Tap below to enable it in Settings.")
                            controller.setButtonTitle(L10n.onboardingSettings)
                        }
                    }
                @unknown default:
                    Task { @MainActor in await self.advance(after: .microphone) }
                }
            }
        )
    }()

    lazy var onboardingNotifications: OnboardingViewController = {
        OnboardingViewController(
            step: .notifications,
            title: L10n.onboardingNotifications,
            image: UIImage(systemName: "bell.fill"),
            description: L10n.bodyNotificationsUse,
            buttonText: L10n.onboardingAllowNotifications,
            secondaryButtonText: L10n.onboardingNotNow,
            valueAction: { [weak self] controller in
                guard let self else { return }
                controller.setLoading(true)
                Task { @MainActor in
                    defer { controller.setLoading(false) }
                    do {
                        _ = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
                    } catch {
                        AppLogger.userNotification.error("Notification permission failed: \(error.localizedDescription, privacy: .public)")
                    }
                    await self.advance(after: .notifications)
                }
            },
            secondaryAction: { [weak self] _ in
                guard let self else { return }
                Task { @MainActor in
                    await self.advance(after: .notifications)
                }
            }
        )
    }()

    lazy var onboardingLocation: OnboardingViewController = {
        OnboardingViewController(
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
                    controller.setLoading(true)
                    Current.locationManager.requestWhenInUseAuthorization()
                } else {
                    self.completeOnboarding()
                }
            },
            secondaryAction: { [weak self] _ in
                self?.completeOnboarding()
            }
        )
    }()

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        bootstrap()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard !ProcessInfo.processInfo.isRunningUnitTests else { return }
        guard !isTransitioningPresentation, presentedViewController == nil else { return }
        if UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete) {
            Task {
                let record = await CKContainer.flashpaper.currentUser()
                if record != nil {
                    self.login()
                } else if Current.cloudKitUserSubject.value == nil {
                    self.logout()
                }
            }
        } else if !didPresentOnboarding {
            didPresentOnboarding = true
            present(onboarding, animated: false)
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
            guard AVCaptureDevice.default(for: .video) != nil else { return false }
            return AVCaptureDevice.authorizationStatus(for: .video) != .authorized
        case .microphone:
            guard AVCaptureDevice.default(for: .audio) != nil else { return false }
            return AVCaptureDevice.authorizationStatus(for: .audio) != .authorized
        case .notifications:
            let settings = await UNUserNotificationCenter.current().notificationSettings()
            return settings.authorizationStatus == .notDetermined
        case .location:
            return Current.locationManager.authorizationStatus == .notDetermined
        }
    }

    private func controller(for step: OnboardingStep) -> OnboardingViewController {
        switch step {
        case .iCloud: return onboardingICloud
        case .camera: return onboardingCamera
        case .microphone: return onboardingMicrophone
        case .notifications: return onboardingNotifications
        case .location: return onboardingLocation
        }
    }

    private func pushOnboardingController(_ next: OnboardingViewController) {
        guard !onboarding.viewControllers.contains(next) else { return }
        onboarding.pushViewController(next, animated: true)
    }

    private func completeOnboarding() {
        guard !isTransitioningPresentation else { return }
        settingsReturn = nil
        (onboarding.topViewController as? OnboardingViewController)?.setLoading(false)
        UserDefaults.standard.set(true, forKey: Constant.isOnboardingComplete)
        if presentedViewController === onboarding {
            Haptics.play(.success)
            isTransitioningPresentation = true
            onboarding.dismiss(animated: true) { [weak self] in
                guard let self else { return }
                self.isTransitioningPresentation = false
                self.login()
            }
        } else {
            login()
        }
    }

    private func login() {
        guard !isTransitioningPresentation else { return }
        switch presentedViewController {
        case is LoggedInViewController:
            break
        case let .some(presented):
            isTransitioningPresentation = true
            presented.dismiss(animated: true) { [weak self] in
                guard let self else { return }
                self.isTransitioningPresentation = false
                self.showLogin()
            }
        case .none:
            showLogin()
        }
    }

    private func logout() {
        guard !isTransitioningPresentation else { return }
        switch presentedViewController {
        case is LoggedOutViewController:
            break
        case let .some(presented):
            isTransitioningPresentation = true
            presented.dismiss(animated: true) { [weak self] in
                guard let self else { return }
                self.isTransitioningPresentation = false
                self.showLogout()
            }
        case .none:
            showLogout()
        }
    }

    private func showLogin() {
        let loggedIn = LoggedInViewController()
        loggedIn.modalPresentationStyle = .fullScreen
        present(loggedIn, animated: false)
    }

    private func showLogout() {
        let loggedOut = LoggedOutViewController()
        loggedOut.modalPresentationStyle = .fullScreen
        present(loggedOut, animated: true)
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
                              self.onboarding.topViewController === page, !self.isTransitioningPresentation,
                              !(await self.needsPrompt(for: step)) else { return }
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
                guard let self,
                      !UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete),
                      self.onboarding.topViewController === self.onboardingLocation else {
                    return
                }
                switch status {
                case .authorizedWhenInUse, .authorizedAlways, .denied, .restricted:
                    self.completeOnboarding()
                case .notDetermined:
                    break
                @unknown default:
                    self.completeOnboarding()
                }
            }
            .store(in: &cancellables)

        Current.cloudKitUserSubject
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] record in
                guard let self, UserDefaults.standard.bool(forKey: Constant.isOnboardingComplete) else { return }
                if record != nil {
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
                              to _: UIViewController) -> UIViewControllerAnimatedTransitioning? {
        operation == .push ? OnboardingTransition() : nil
    }
}
