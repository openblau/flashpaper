// UIView+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension UIView {
    func floatView() {
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowRadius = 2
        layer.shadowOpacity = 1.0
    }

    var toImage: UIImage? {
        guard bounds.size.width > 0, bounds.size.height > 0 else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.opaque = isOpaque
        format.scale = traitCollection.displayScale > 0 ? traitCollection.displayScale : 2.0
        let renderer = UIGraphicsImageRenderer(size: bounds.size, format: format)
        return renderer.image { context in
            layer.render(in: context.cgContext)
        }
    }

    static func buildTouchView(touchColor: UIColor, borderColor: UIColor) -> UIView {
        let view = UIView(frame: CGRect(x: 0, y: 0, width: 64, height: 64))
        view.layer.backgroundColor = touchColor.cgColor
        view.layer.borderWidth = 1
        view.layer.borderColor = borderColor.cgColor
        view.layer.cornerRadius = view.frame.height / 2
        view.layer.opacity = 1.0
        return view
    }
}
