// UINavigationBar+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

/// A transparent navigation bar that lets touches on empty bar areas pass through to the camera/playback view behind it,
/// while preserving taps on bar button items and custom title views (including iOS 26 glass bar button containers).
final class PassthroughNavigationBar: UINavigationBar {
    override init(frame: CGRect) {
        super.init(frame: frame)
        configureTransparentAppearance()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        configureTransparentAppearance()
    }

    private func configureTransparentAppearance() {
        let appearance = UINavigationBarAppearance()
        appearance.configureWithTransparentBackground()
        appearance.titleTextAttributes = [
            .foregroundColor: UIColor.label,
        ]
        standardAppearance = appearance
        scrollEdgeAppearance = appearance
        compactAppearance = appearance
        isTranslucent = true
        backgroundColor = .clear
    }

    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        guard let hitView = super.hitTest(point, with: event) else { return nil }
        if hitView === self { return nil }

        // Allow taps on controls or views inside bar button / title containers, passing through empty background chrome.
        var current: UIView? = hitView
        while let view = current, view !== self {
            if view is UIControl {
                return hitView
            }
            if let gestured = view.gestureRecognizers, !gestured.isEmpty {
                return hitView
            }
            let typeName = String(describing: type(of: view))
            if typeName.contains("Button") || typeName.contains("BarButton") || typeName.contains("TitleView") {
                return hitView
            }
            current = view.superview
        }
        return nil
    }
}
