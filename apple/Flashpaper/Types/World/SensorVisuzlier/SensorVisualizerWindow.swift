// SensorVisualizerWindow.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

public class SensorVisualizerWindow: UIWindow {
    let primaryColor: UIColor
    let secondaryColor: UIColor
    var animator: UIDynamicAnimator?

    var touchPointViews = [UITouch: UIView]()

    internal let visualizationWindow: UIWindow

    /// Initialize a sensor visualizer window attached to a window scene.
    public init(windowScene: UIWindowScene,
                primary: UIColor = .systemBlue,
                secondary: UIColor = .systemBlue) {
        primaryColor = primary
        secondaryColor = secondary

        let overlay = UIWindow(windowScene: windowScene)
        overlay.isUserInteractionEnabled = false
        overlay.windowLevel = .statusBar
        overlay.backgroundColor = .clear
        overlay.isHidden = !Current.showTouchVisuzlierSubject.value
        overlay.rootViewController = UIViewController()
        visualizationWindow = overlay

        super.init(windowScene: windowScene)

        if let windowView = visualizationWindow.rootViewController?.view {
            animator = UIDynamicAnimator(referenceView: windowView)
        }
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }
}
