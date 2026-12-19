// UIImage+Extensions.swift
// Copyright (c) 2026 Flashpaper, LLC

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
            if let data = square.jpegData(compressionQuality: quality), data.count <= 32000 { return data }
        }
        return nil
    }

    static func groupPhotoSize(for size: CGSize, maximumDimension: CGFloat = 512,
                               maximumAspectRatio: CGFloat = 16) -> CGSize?
    {
        guard size.width.isFinite, size.height.isFinite, size.width > 0, size.height > 0,
              maximumDimension.isFinite, maximumDimension > 0, maximumAspectRatio >= 1 else { return nil }
        let aspectRatio = max(size.width, size.height) / min(size.width, size.height)
        guard aspectRatio.isFinite, aspectRatio <= maximumAspectRatio else { return nil }
        let scale = min(1, maximumDimension / max(size.width, size.height))
        let scaled = CGSize(width: size.width * scale, height: size.height * scale)
        guard scaled.width.isFinite, scaled.height.isFinite else { return nil }
        return CGSize(width: max(1, scaled.width.rounded()), height: max(1, scaled.height.rounded()))
    }

    func groupPhoto() -> UIImage? {
        guard let newSize = Self.groupPhotoSize(for: size) else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        return UIGraphicsImageRenderer(size: newSize, format: format).image { _ in
            draw(in: CGRect(origin: .zero, size: newSize))
        }
    }
}
