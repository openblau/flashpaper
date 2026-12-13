// UIImage+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension UIImage {
    func scale(to width: CGFloat) -> UIImage? {
        guard size.width > 0, width > 0 else { return nil }
        let scaleFactor = width / size.width
        let newSize = CGSize(width: width, height: size.height * scaleFactor)

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false

        let renderer = UIGraphicsImageRenderer(size: newSize, format: format)
        return renderer.image { _ in
            draw(in: CGRect(origin: .zero, size: newSize))
        }
    }
}
