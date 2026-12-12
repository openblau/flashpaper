// CameraViewController+AVCaptureFileOutputRecordingDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import CloudKit
import CoreImage
import os
import UIKit

nonisolated enum WatermarkError: Error, LocalizedError, Sendable {
    case unknown
    case extractTrack
    case exportSession
    case invalidWatermarkImage

    var errorDescription: String? {
        switch self {
        case .unknown: return "Video export failed."
        case .extractTrack: return "Could not extract video track."
        case .exportSession: return "Could not initialize AVAssetExportSession."
        case .invalidWatermarkImage: return "Watermark image has invalid dimensions or CGImage."
        }
    }
}

/// Pure iOS 26 Metal/CoreImage video watermarking helper using `AVVideoComposition(applyingFiltersTo:applier:)`
/// while preserving audio (if present) and all QuickTime/iTunes metadata.
nonisolated enum VideoWatermarkCompositor {
    static func addWatermark(to movie: AVURLAsset,
                             image: UIImage,
                             metadata: [AVMetadataItem]? = nil) async throws -> URL {
        guard let watermarkCGImage = image.cgImage, image.size.width > 0, image.size.height > 0 else {
            throw WatermarkError.invalidWatermarkImage
        }

        let existingMetadata = try await movie.load(.metadata)
        let videoTracks = try await movie.loadTracks(withMediaType: .video)
        guard !videoTracks.isEmpty else {
            throw WatermarkError.extractTrack
        }

        let videoComposition = try await AVVideoComposition(applyingFiltersTo: movie) { parameters in
            let source = parameters.sourceImage
            let renderSize = parameters.renderSize
            let watermarkCI = CIImage(cgImage: watermarkCGImage)

            guard watermarkCI.extent.width > 0, renderSize.width > 0, renderSize.height > 0 else {
                return AVCIImageFilteringResult(resultImage: source)
            }

            let scale = renderSize.width / watermarkCI.extent.width
            let scaledHeight = watermarkCI.extent.height * scale
            let yOffset = (renderSize.height - scaledHeight) / 2.0

            let positionedWatermark = watermarkCI
                .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                .transformed(by: CGAffineTransform(translationX: 0, y: yOffset))

            let composited = positionedWatermark
                .composited(over: source)
                .cropped(to: CGRect(origin: .zero, size: renderSize))

            return AVCIImageFilteringResult(resultImage: composited)
        }

        let outputFileURL = URL.randomOutboxSaveURL(with: .mov)
        let preferredPreset: String
        #if targetEnvironment(simulator)
        preferredPreset = AVAssetExportPresetHighestQuality
        #else
        let supportsHEVC = await AVAssetExportSession.compatibility(
            ofExportPreset: AVAssetExportPresetHEVCHighestQuality,
            with: movie,
            outputFileType: .mov
        )
        preferredPreset = supportsHEVC ? AVAssetExportPresetHEVCHighestQuality : AVAssetExportPresetHighestQuality
        #endif

        guard let exportSession = AVAssetExportSession(asset: movie, presetName: preferredPreset)
            ?? AVAssetExportSession(asset: movie, presetName: AVAssetExportPresetHighestQuality) else {
            throw WatermarkError.exportSession
        }

        exportSession.videoComposition = videoComposition

        // Preserve original QuickTime / iTunes metadata so timestamps, GPS, author, group, and music survive watermarking.
        let preservedMetadata = (metadata?.isEmpty == false) ? metadata! : existingMetadata
        if !preservedMetadata.isEmpty {
            exportSession.metadata = preservedMetadata
        }

        try await exportSession.export(to: outputFileURL, as: .mov)
        return outputFileURL
    }
}

extension CameraViewController: AVCaptureFileOutputRecordingDelegate {
    nonisolated func fileOutput(_: AVCaptureFileOutput,
                                didFinishRecordingTo outputFileURL: URL,
                                from _: [AVCaptureConnection],
                                error: Error?) {
        var success = true
        if let nsError = error as NSError? {
            success = (nsError.userInfo[AVErrorRecordingSuccessfullyFinishedKey] as? Bool) ?? false
            if !success {
                AppLogger.avFoundation.error("Video recording failed: \(nsError.localizedDescription, privacy: .public)")
            }
        }

        Task { @MainActor [weak self] in
            guard let self else { return }
            guard success else {
                Haptics.play(.error)
                Current.cleanupSubject.send(.cleanUp(outputFileURL))
                return
            }

            let watermark = self.activeCaptureWatermark ?? Current.currentWatermarkSubject.value
            let metadata = self.activeVideoMetadata

            if let watermark {
                Current.cleanupSubject.send(.watermarked)
                let urlAsset = AVURLAsset(url: outputFileURL)
                do {
                    let watermarkedURL = try await VideoWatermarkCompositor.addWatermark(
                        to: urlAsset,
                        image: watermark,
                        metadata: metadata
                    )
                    Current.cleanupSubject.send(.cleanUp(outputFileURL))
                    await self.saveAndEnqueue(video: watermarkedURL)
                } catch {
                    AppLogger.avFoundation.error("Video watermarking failed: \(error.localizedDescription, privacy: .public)")
                    // Fall back to sending the unwatermarked recording rather than silently dropping the user's video.
                    await self.saveAndEnqueue(video: outputFileURL)
                }
            } else {
                await self.saveAndEnqueue(video: outputFileURL)
            }
        }
    }

    func saveAndEnqueue(video url: URL) async {
        guard let group = activeCaptureGroup ?? currentGroup,
              let sendID = activeCaptureSendID else {
            Current.cleanupSubject.send(.cleanUp(url))
            return
        }

        let preparationResult = await CKContainer.tapsnap.prepareMessages(for: group, with: .movie(url))
        handlePreparedMessages(preparationResult, for: sendID)

        if case .ready = preparationResult, UserDefaults.standard.bool(forKey: Constant.settingAutoSave) {
            do {
                try await PhotoLibraryAsset.video(url).save()
            } catch {
                AppLogger.photoLibrary.error("Failed auto-saving video to Photos: \(error.localizedDescription, privacy: .public)")
            }
        }

        Current.cleanupSubject.send(.cleanUp(url))
    }
}
