// TapsnapTests.swift
// Copyright (c) 2026 Tapsnap, LLC

import Testing
import UIKit
@testable import Tapsnap

@Suite("Onboarding")
struct OnboardingTests {
    @Test("OnboardingViewController toggles loading, errors, and button titles cleanly")
    @MainActor
    func onboardingControllerStates() {
        let vc = OnboardingViewController(
            title: "iCloud",
            image: UIImage(systemName: "icloud.fill"),
            description: "Uses your iCloud account",
            buttonText: "Continue with iCloud",
            secondaryButtonText: "Not Now",
            valueAction: { _ in },
            secondaryAction: { _ in }
        )
        vc.loadViewIfNeeded()

        #expect(vc.valueError.isHidden)
        #expect(!vc.secondaryButton.isHidden)
        #expect(vc.valueButton.isEnabled)
        #expect(vc.valueButton.configuration?.title == "Continue with iCloud")

        vc.setLoading(true)
        #expect(!vc.valueButton.isEnabled)
        #expect(!vc.secondaryButton.isEnabled)
        #expect(vc.valueButton.configuration?.showsActivityIndicator == true)

        vc.setLoading(false)
        #expect(vc.valueButton.isEnabled)
        #expect(vc.valueButton.configuration?.showsActivityIndicator == false)
        #expect(vc.valueButton.configuration?.title == "Continue with iCloud")

        vc.show(error: "iCloud unavailable")
        #expect(!vc.valueError.isHidden)
        #expect(vc.valueError.text == "iCloud unavailable")

        vc.show(error: nil)
        #expect(vc.valueError.isHidden)

        vc.setButtonTitle("Open Settings")
        #expect(vc.valueButton.configuration?.title == "Open Settings")
    }

    @Test("Every onboarding step keeps the primary action in reach and only optional steps offer a skip")
    @MainActor
    func onboardingStepLayout() {
        let root = RootViewController()
        let steps = [root.onboardingICloud, root.onboardingCamera, root.onboardingMicrophone,
                     root.onboardingNotifications, root.onboardingLocation]
        var buttonPositions = Set<CGFloat>()
        for page in steps {
            page.traitOverrides.preferredContentSizeCategory = .large
            page.view.frame = CGRect(x: 0, y: 0, width: 375, height: 647)
            page.view.layoutIfNeeded()
            let primary = page.valueButton.convert(page.valueButton.bounds, to: page.view)
            #expect(page.view.bounds.contains(primary))
            #expect(primary.height >= 44)
            buttonPositions.insert(primary.midY)

            let optional = page === root.onboardingNotifications || page === root.onboardingLocation
            #expect(page.secondaryButton.isHidden == !optional)
            if optional {
                let secondary = page.secondaryButton.convert(page.secondaryButton.bounds, to: page.view)
                #expect(secondary.minY >= primary.maxY)
                #expect(page.view.bounds.contains(secondary))
            }
        }
        #expect(buttonPositions.count == 1)
    }

    @Test("Large text and permission errors keep all actions reachable by scrolling")
    @MainActor
    func onboardingAccessibilityLayout() throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let page = RootViewController().onboardingLocation
        window.traitOverrides.preferredContentSizeCategory = .accessibilityExtraExtraExtraLarge
        window.addSubview(page.view)
        page.view.frame = CGRect(x: 0, y: 0, width: 375, height: 647)

        page.show(error: "Enable location access in Settings, then return here to try again.")
        page.view.layoutIfNeeded()
        let normal = UITraitCollection(preferredContentSizeCategory: .large)
        let footnote = UIFont.preferredFont(forTextStyle: .footnote, compatibleWith: normal)
        #expect(page.valueError.font.pointSize > footnote.pointSize)

        let scroll = try #require(page.view.subviews.compactMap { $0 as? UIScrollView }.first)
        let error = page.valueError.convert(page.valueError.bounds, to: scroll)
        let primary = page.valueButton.convert(page.valueButton.bounds, to: scroll)
        let secondary = page.secondaryButton.convert(page.secondaryButton.bounds, to: scroll)
        #expect(scroll.contentSize.height > scroll.bounds.height)
        #expect(scroll.contentSize.width == scroll.bounds.width)
        #expect(error.maxY <= primary.minY)
        #expect(primary.maxY <= secondary.minY)
        #expect(secondary.maxY <= scroll.contentSize.height)
    }
}
