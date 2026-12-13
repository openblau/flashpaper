// AVAssetTrack+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CoreImage

nonisolated extension AVAssetTrack {
    /// Computes the properly oriented render size and normalized transform so the track renders upright inside `(0, 0, renderSize)`.
    func orientedRenderLayout() async throws -> (renderSize: CGSize, transform: CGAffineTransform) {
        let (naturalSize, preferredTransform) = try await load(.naturalSize, .preferredTransform)
        return Self.normalizedLayout(naturalSize: naturalSize, preferredTransform: preferredTransform)
    }

    static func normalizedLayout(naturalSize: CGSize,
                                 preferredTransform: CGAffineTransform) -> (renderSize: CGSize, transform: CGAffineTransform) {
        let transformedRect = CGRect(origin: .zero, size: naturalSize).applying(preferredTransform)
        let renderSize = CGSize(width: abs(transformedRect.width), height: abs(transformedRect.height))
        let normalizedTransform = preferredTransform.concatenating(
            CGAffineTransform(translationX: -transformedRect.origin.x, y: -transformedRect.origin.y)
        )
        return (renderSize, normalizedTransform)
    }
}

nonisolated extension AVVideoComposition {
    /// Composite the camera caption and drawing onto the movie.
    static func overlay(_ watermarkCGImage: CGImage, on movie: AVAsset, cropSize: CGSize? = nil) async throws -> AVVideoComposition {
        let watermarkCI = CIImage(cgImage: watermarkCGImage)

        let composition = try await AVVideoComposition(applyingFiltersTo: movie) { parameters in
            let source = parameters.sourceImage
            if let cropSize {
                let centered = source.transformed(by: CGAffineTransform(
                    translationX: cropSize.width / 2 - source.extent.midX,
                    y: cropSize.height / 2 - source.extent.midY
                ))
                let overlay = watermarkCI.transformed(by: CGAffineTransform(
                    scaleX: cropSize.width / watermarkCI.extent.width,
                    y: cropSize.height / watermarkCI.extent.height
                ))
                let frame = overlay.composited(over: centered).cropped(to: CGRect(origin: .zero, size: cropSize))
                return AVCIImageFilteringResult(resultImage: frame)
            }
            let renderSize = parameters.renderSize

            // The preview aspect-fills its bounds. Center the same visible region
            // within the full movie, including on tall or narrow screens.
            let scale = min(renderSize.width / watermarkCI.extent.width, renderSize.height / watermarkCI.extent.height)
            let xOffset = (renderSize.width - watermarkCI.extent.width * scale) / 2
            let yOffset = (renderSize.height - watermarkCI.extent.height * scale) / 2

            let positionedWatermark = watermarkCI
                .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                .transformed(by: CGAffineTransform(translationX: xOffset, y: yOffset))

            let composited = positionedWatermark
                .composited(over: source)
                .cropped(to: CGRect(origin: .zero, size: renderSize))

            return AVCIImageFilteringResult(resultImage: composited)
        }
        guard let cropSize, cropSize != composition.renderSize else { return composition }
        return AVVideoComposition(configuration: .init(
            customVideoCompositorClass: composition.customVideoCompositorClass,
            frameDuration: composition.frameDuration, instructions: composition.instructions,
            renderSize: cropSize, sourceTrackIDForFrameTiming: composition.sourceTrackIDForFrameTiming
        ))
    }
}
