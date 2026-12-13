// UIButton+Extension.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension UIButton {
    func floatButton() {
        // Keep the glass independent of selection so only the symbol takes the accent.
        let effect = UIGlassEffect(style: .regular)
        effect.isInteractive = true
        let glass = UIVisualEffectView(effect: effect)
        glass.cornerConfiguration = .capsule()
        glass.isUserInteractionEnabled = false

        var config = UIButton.Configuration.plain()
        config.automaticallyUpdateForSelection = false
        config.contentInsets = .zero
        config.preferredSymbolConfigurationForImage = .init(pointSize: 16, weight: .medium)
        config.background = .clear()
        config.background.customView = glass
        config.background.backgroundColorTransformer = UIConfigurationColorTransformer { _ in .clear }
        // Inset the visible circle to 40 points within the 48-point tap target.
        config.background.backgroundInsets = .init(top: 4, leading: 4, bottom: 4, trailing: 4)
        configuration = config
        translatesAutoresizingMaskIntoConstraints = false
        tintColor = .label
    }
}
