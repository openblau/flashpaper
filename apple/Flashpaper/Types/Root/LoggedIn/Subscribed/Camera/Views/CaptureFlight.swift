// CaptureFlight.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import CoreImage
import ImageIO
import UIKit

nonisolated enum CaptureStill: Sendable {
    case photo(Data)
    case video(CIImage)

    private static let context = CIContext(options: [.cacheIntermediates: false])

    /// Decode only enough pixels for the shrinking preview, off the camera and UI queues.
    @concurrent func thumbnail() async -> UIImage? {
        let maxDimension: CGFloat = 896
        let image: CGImage?
        switch self {
        case let .photo(data):
            guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
            image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true,
                kCGImageSourceThumbnailMaxPixelSize: maxDimension,
            ] as CFDictionary)
        case let .video(frame):
            let size = frame.extent.size
            guard size.width > 0, size.height > 0 else { return nil }
            let scale = min(1, maxDimension / max(size.width, size.height))
            let scaled = frame.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
            image = Self.context.createCGImage(scaled, from: scaled.extent)
        }
        return image.map { UIImage(cgImage: $0) }
    }
}

/// A new capture supersedes visual feedback only. Each send keeps its own cancel window.
final class CaptureFlight {
    private var sendID: UUID?
    private var render: Task<Void, Never>?
    private weak var overlay: UIView?

    func begin(_ id: UUID) {
        cancel()
        sendID = id
    }

    func cancel(_ id: UUID? = nil) {
        guard id == nil || id == sendID else { return }
        sendID = nil
        render?.cancel()
        render = nil
        overlay?.layer.removeAllAnimations()
        overlay?.removeFromSuperview()
        overlay = nil
    }

    func show(_ still: CaptureStill, watermark: UIImage?, to recipient: CKRecord.ID, for id: UUID,
              from preview: UIView, in grid: ContactsCollectionView,
              reduceMotion: Bool = UIAccessibility.isReduceMotionEnabled) {
        guard id == sendID, render == nil, preview.window != nil else { return }
        render = Task { [weak self, weak preview, weak grid] in
            let image = reduceMotion ? nil : await still.thumbnail()
            guard !Task.isCancelled, let self, self.sendID == id,
                  let preview, preview.window != nil, !preview.bounds.isEmpty, let host = preview.superview,
                  let cell = grid?.visibleCell(for: recipient) else { return }
            // Anchor the overlay at the tile. Its unclipped child starts over the camera.
            let landing = UIView(frame: cell.convert(cell.bounds, to: host))
            landing.isUserInteractionEnabled = false
            landing.accessibilityElementsHidden = true
            host.insertSubview(landing, aboveSubview: preview)
            self.overlay = landing
            if let image {
                self.fly(image, watermark: watermark, from: preview, into: landing)
            } else {
                landing.backgroundColor = .white
                landing.alpha = 0.32
                UIView.animate(withDuration: 0.18, animations: { landing.alpha = 0 }) { _ in
                    landing.removeFromSuperview()
                }
            }
        }
    }

    private func fly(_ image: UIImage, watermark: UIImage?, from preview: UIView, into landing: UIView) {
        let target = landing.bounds
        let card = UIView(frame: preview.convert(preview.bounds, to: landing))
        card.layer.shadowPath = UIBezierPath(roundedRect: card.bounds, cornerRadius: 24).cgPath
        card.layer.shadowOpacity = 0.35
        card.layer.shadowRadius = 18
        card.layer.shadowOffset = CGSize(width: 0, height: 10)

        let photo = UIImageView(frame: card.bounds)
        photo.image = image
        photo.contentMode = .scaleAspectFill
        photo.clipsToBounds = true
        photo.layer.cornerRadius = 24
        photo.layer.cornerCurve = .continuous
        photo.layer.borderWidth = 1
        photo.layer.borderColor = UIColor.white.withAlphaComponent(0.45).cgColor
        card.addSubview(photo)
        if let watermark {
            let edits = UIImageView(frame: photo.bounds)
            edits.image = watermark
            // The edits cover the full 9:16 capture. Crop them to the card like the photo.
            edits.contentMode = .scaleAspectFill
            photo.addSubview(edits)
        }
        landing.addSubview(card)
        landing.backgroundColor = .clear

        let start = card.center
        let end = CGPoint(x: target.midX, y: target.midY)
        let dx = end.x - start.x
        let tilt = dx / card.bounds.width * 0.12
        let fit = min(target.width / card.bounds.width, target.height / card.bounds.height)
        UIView.animateKeyframes(withDuration: 0.30, delay: 0, options: .calculationModeCubic) {
            UIView.addKeyframe(withRelativeStartTime: 0, relativeDuration: 0.22) {
                card.center = CGPoint(x: start.x + dx * 0.05, y: start.y - 10)
                card.transform = CGAffineTransform(rotationAngle: tilt).scaledBy(x: 0.86, y: 0.86)
            }
            // Arrive over the tile before the final downward drop.
            UIView.addKeyframe(withRelativeStartTime: 0.22, relativeDuration: 0.54) {
                card.center = CGPoint(x: end.x - dx * 0.04, y: end.y - target.height * 0.80)
                card.transform = CGAffineTransform(scaleX: fit * 1.55, y: fit * 1.55)
            }
            UIView.addKeyframe(withRelativeStartTime: 0.76, relativeDuration: 0.17) {
                card.center = end
                card.transform = CGAffineTransform(scaleX: fit * 0.82, y: fit * 0.82)
                landing.backgroundColor = UIColor.white.withAlphaComponent(0.24)
            }
            UIView.addKeyframe(withRelativeStartTime: 0.88, relativeDuration: 0.12) {
                card.alpha = 0
            }
            UIView.addKeyframe(withRelativeStartTime: 0.93, relativeDuration: 0.07) {
                card.transform = CGAffineTransform(scaleX: fit * 0.55, y: fit * 0.55)
                landing.backgroundColor = .clear
            }
        } completion: { _ in
            Task { @MainActor in landing.removeFromSuperview() }
        }
    }
}
