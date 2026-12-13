// UIImage+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension UIImage {
    /// Use the same square crop in the profile, map pin, and embedded media artwork.
    func profilePhotoData() -> Data? {
        let side: CGFloat = 256
        guard size.width > 0, size.height > 0 else { return nil }
        let scale = side / min(size.width, size.height)
        let width = size.width * scale
        let height = size.height * scale
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format)
        let square = renderer.image { _ in
            draw(in: CGRect(x: (side - width) / 2, y: (side - height) / 2, width: width, height: height))
        }
        // Photo metadata wraps the avatar in base64 twice. Leave space in the JPEG EXIF segment.
        for quality: CGFloat in [0.82, 0.65, 0.45, 0.25] {
            if let data = square.jpegData(compressionQuality: quality), data.count <= 32_000 { return data }
        }
        return nil
    }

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
