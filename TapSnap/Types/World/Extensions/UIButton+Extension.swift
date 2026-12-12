// UIButton+Extension.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

enum SegmentPosition {
    case top
    case middle
    case bottom
}

extension UIButton {
    func floatButton() {
        translatesAutoresizingMaskIntoConstraints = false
        tintColor = .label
        layer.shadowOffset = .zero
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowRadius = 2
        layer.shadowOpacity = 1.0
    }

    func keyboardAccessory(alpha: CGFloat = 0.3) {
        translatesAutoresizingMaskIntoConstraints = false
        tintColor = .label
        backgroundColor = UIColor.label.withAlphaComponent(alpha)
        layer.cornerRadius = 8
    }

    func segmentButton(position: SegmentPosition) {
        translatesAutoresizingMaskIntoConstraints = false
        backgroundColor = .secondarySystemBackground
        tintColor = .label
        layer.shadowOffset = .zero
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowRadius = 3
        layer.shadowOpacity = 0.3

        switch position {
        case .top:
            layer.cornerRadius = 8
            layer.maskedCorners = [.layerMinXMinYCorner, .layerMaxXMinYCorner]
        case .bottom:
            layer.cornerRadius = 8
            layer.maskedCorners = [.layerMinXMaxYCorner, .layerMaxXMaxYCorner]
        case .middle:
            break
        }
    }

    func setBackgroundColor(color: UIColor, for state: UIControl.State) {
        clipsToBounds = true
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 1, height: 1))
        let colorImage = renderer.image { context in
            color.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 1, height: 1))
        }
        setBackgroundImage(colorImage, for: state)
    }
}
