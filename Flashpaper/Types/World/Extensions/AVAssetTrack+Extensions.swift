// AVAssetTrack+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation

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
