// FlashMedia.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import ImageIO
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

/// Keep a captured movie alive until Messages sends or discards its draft.
nonisolated final class FlashFiles: Sendable {
    let directory: URL

    init() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: "FlashpaperDrafts", directoryHint: .isDirectory)
        directory = root.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                attributes: [.protectionKey: FileProtectionType.complete])
        // An extension process may be killed without a final lifecycle callback.
        let previous = try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: [.creationDateKey])
        for draft in previous ?? [] where draft != directory {
            if let date = try? draft.resourceValues(forKeys: [.creationDateKey]).creationDate,
               date.timeIntervalSinceNow < -86_400 {
                try? FileManager.default.removeItem(at: draft)
            }
        }
    }

    /// Each capture or edited movie has its own protected directory.
    var recording: URL { directory.appending(path: "capture.mov") }

    deinit { try? FileManager.default.removeItem(at: directory) }
}

nonisolated enum FlashMedia: Sendable {
    case photo(UIImage)
    case video(FlashFiles)

    enum Failure: Error { case unreadable }

    /// Keep the same center crop as the aspect-fill preview. The keyboard and capture card
    /// are outside the frame, so an edge of the canvas must also be an edge of the export.
    private static func editedSize(_ canvas: CGSize, in source: CGSize) -> CGSize {
        let fit = AVMakeRect(aspectRatio: canvas, insideRect: CGRect(origin: .zero, size: source))
        // Video codecs require even pixel dimensions.
        return CGSize(width: max(2, floor(fit.width / 2) * 2), height: max(2, floor(fit.height / 2) * 2))
    }

    /// Flatten only the user-selected edits. Preserve the original for an insertion retry.
    @concurrent func applying(_ watermark: UIImage?) async throws -> FlashMedia {
        guard let watermark, let pixels = watermark.cgImage else { return self }
        switch self {
        case let .photo(image):
            let source = CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
            let size = Self.editedSize(watermark.size, in: source)
            let bounds = CGRect(origin: .zero, size: size)
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            format.opaque = true
            let result = UIGraphicsImageRenderer(size: size, format: format).image { _ in
                let origin = CGPoint(x: (size.width - source.width) / 2, y: (size.height - source.height) / 2)
                image.draw(in: CGRect(origin: origin, size: source))
                watermark.draw(in: bounds)
            }
            return .photo(result)
        case let .video(source):
            let movie = AVURLAsset(url: source.recording)
            let output = try FlashFiles()
            guard let session = AVAssetExportSession(asset: movie, presetName: AVAssetExportPresetHighestQuality) else {
                throw Failure.unreadable
            }
            guard let track = try await movie.loadTracks(withMediaType: .video).first else { throw Failure.unreadable }
            let sourceSize = try await track.orientedRenderLayout().renderSize
            let size = Self.editedSize(watermark.size, in: sourceSize)
            session.videoComposition = try await AVVideoComposition.overlay(pixels, on: movie, cropSize: size)
            session.metadata = []
            try Task.checkCancellation()
            try await session.export(to: output.recording, as: .mov)
            return .video(output)
        }
    }

    /// Bake in orientation and pass pixels only, without camera or location metadata.
    @concurrent static func photoData(_ data: Data) async throws -> FlashMedia {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: 1920
        ]
        guard !data.isEmpty, let source = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetCount(source) > 0,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw Failure.unreadable
        }
        return .photo(UIImage(cgImage: image))
    }
}
