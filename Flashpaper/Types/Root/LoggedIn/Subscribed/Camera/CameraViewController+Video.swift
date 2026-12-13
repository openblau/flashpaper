// CameraViewController+Video.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import CoreImage
import os
import UIKit

nonisolated enum WatermarkError: Error, LocalizedError, Sendable {
    case unknown
    case exportSession
    case invalidWatermarkImage

    var errorDescription: String? {
        switch self {
        case .unknown: return "Video export failed."
        case .exportSession: return "Could not initialize AVAssetExportSession."
        case .invalidWatermarkImage: return "Watermark image has invalid dimensions or CGImage."
        }
    }
}

/// Check the exact file handed to encryption, without decoding or transcoding it.
nonisolated enum OutgoingMovie {
    enum ValidationError: Error { case invalidVideo, missingAudio }

    static func requireAudio(_ asset: AVURLAsset) async throws {
        guard let audio = try await asset.loadTracks(withMediaType: .audio).first,
              try await audio.load(.timeRange).duration > .zero else { throw ValidationError.missingAudio }
    }

    static func validate(_ asset: AVURLAsset) async throws -> CGSize {
        let tracks = try await asset.loadTracks(withMediaType: .video)
        guard tracks.count == 1, let track = tracks.first,
              try await asset.load(.isPlayable) else { throw ValidationError.invalidVideo }
        let size = try await track.orientedRenderLayout().renderSize
        let range = try await track.load(.timeRange)
        guard size.width > 0, size.height > 0, abs(size.width * 16 - size.height * 9) < 1,
              range.duration.isNumeric, range.duration > .zero else { throw ValidationError.invalidVideo }
        return size
    }
}

/// Export the original picture, microphone and optional song in one pass.
nonisolated enum VideoWatermarkCompositor {
    static func prepare(_ movie: AVURLAsset, watermark: UIImage?, metadata: [AVMetadataItem],
                        music: MusicClip?, segments: [RecordedTimelineSegment] = []) async throws -> URL {
        try await OutgoingMovie.requireAudio(movie)
        if let music {
            do {
                let (composition, mix, alignedDuration) = try await mixMusic(music, into: movie, segments: segments)
                return try await export(
                    composition,
                    original: movie,
                    image: watermark,
                    metadata: metadata,
                    mix: mix,
                    exportDuration: alignedDuration
                )
            } catch {
                try Task.checkCancellation()
                AppLogger.avFoundation.notice("Song unavailable for export, keeping microphone audio: \(error.localizedDescription, privacy: .public)")
            }
        }
        if let watermark {
            return try await addWatermark(to: movie, image: watermark, metadata: metadata)
        }
        _ = try await OutgoingMovie.validate(movie)
        return movie.url
    }

    private static func mixMusic(_ clip: MusicClip,
                                 into movie: AVURLAsset,
                                 segments: [RecordedTimelineSegment]) async throws -> (AVComposition, AVAudioMix, CMTime) {
        let song = AVURLAsset(url: clip.url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        guard try await song.load(.isExportable), let source = try await song.loadTracks(withMediaType: .audio).first else {
            throw OutgoingMovie.ValidationError.missingAudio
        }
        let songRange = try await source.load(.timeRange)
        let alignedRange = try await MovieTimelineAlignment.alignedTimeRange(for: movie)
        guard alignedRange.isValid, alignedRange.duration.isNumeric, alignedRange.duration > .zero else {
            throw OutgoingMovie.ValidationError.invalidVideo
        }

        let duration = alignedRange.duration
        let songOrigin = max(songRange.start, CMTime(seconds: clip.start, preferredTimescale: 48_000))
        guard songRange.end > songOrigin else { throw OutgoingMovie.ValidationError.missingAudio }

        let composition = AVMutableComposition()
        guard let sourceVideo = try await movie.loadTracks(withMediaType: .video).first,
              let sourceMic = try await movie.loadTracks(withMediaType: .audio).first,
              let videoTrack = composition.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid),
              let mic = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid),
              let music = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) else {
            throw OutgoingMovie.ValidationError.missingAudio
        }

        videoTrack.preferredTransform = try await sourceVideo.load(.preferredTransform)
        // Insert the exact overlapping video+mic range at .zero so neither track overhangs on replay.
        try videoTrack.insertTimeRange(alignedRange, of: sourceVideo, at: .zero)
        try mic.insertTimeRange(alignedRange, of: sourceMic, at: .zero)

        // Align song segments with any camera-flip timeline cuts so studio music and mic stay phase-synced.
        var insertedSongEnd = CMTime.zero
        if segments.count > 1 {
            for segment in segments {
                let outputStart = segment.outputStart
                guard outputStart < duration else { break }
                let clippedDuration = min(segment.duration, duration - outputStart)
                guard clippedDuration > .zero else { continue }
                let segmentSongStart = songOrigin + segment.sourceOffset
                guard segmentSongStart < songRange.end else { break }
                let available = min(clippedDuration, songRange.end - segmentSongStart)
                guard available > .zero else { continue }
                try music.insertTimeRange(CMTimeRange(start: segmentSongStart, duration: available), of: source, at: outputStart)
                insertedSongEnd = max(insertedSongEnd, outputStart + available)
            }
        } else {
            let length = min(duration, songRange.end - songOrigin)
            guard length > .zero else { throw OutgoingMovie.ValidationError.missingAudio }
            try music.insertTimeRange(CMTimeRange(start: songOrigin, duration: length), of: source, at: .zero)
            insertedSongEnd = length
        }
        guard insertedSongEnd > .zero else { throw OutgoingMovie.ValidationError.missingAudio }

        let microphone = AVMutableAudioMixInputParameters(track: mic)
        microphone.setVolume(0.5, at: .zero)
        if insertedSongEnd < duration { microphone.setVolume(1, at: insertedSongEnd) }
        let soundtrack = AVMutableAudioMixInputParameters(track: music)
        soundtrack.setVolume(0.5, at: .zero)
        let mix = AVMutableAudioMix()
        mix.inputParameters = [microphone, soundtrack]
        return (composition, mix, duration)
    }

    static func addWatermark(to movie: AVURLAsset,
                             image: UIImage,
                             metadata: [AVMetadataItem]? = nil) async throws -> URL {
        let aligned = try await MovieTimelineAlignment.alignedTimeRange(for: movie)
        return try await export(
            movie,
            original: movie,
            image: image,
            metadata: metadata,
            mix: nil,
            exportDuration: aligned.isValid ? aligned.duration : nil
        )
    }

    private static func overlay(_ image: UIImage, on movie: AVAsset) async throws -> AVVideoComposition {
        guard let watermarkCGImage = image.cgImage, image.size.width > 0, image.size.height > 0 else {
            throw WatermarkError.invalidWatermarkImage
        }
        let watermarkCI = CIImage(cgImage: watermarkCGImage)

        return try await AVVideoComposition(applyingFiltersTo: movie) { parameters in
            let source = parameters.sourceImage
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

    }

    private static func export(_ movie: AVAsset, original: AVURLAsset, image: UIImage?,
                               metadata: [AVMetadataItem]?, mix: AVAudioMix?,
                               exportDuration: CMTime? = nil) async throws -> URL {
        let videoSize = try await OutgoingMovie.validate(original)
        let hasAudio = try await !original.loadTracks(withMediaType: .audio).isEmpty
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

        if let image { exportSession.videoComposition = try await overlay(image, on: movie) }
        exportSession.audioMix = mix
        exportSession.shouldOptimizeForNetworkUse = true
        if let exportDuration, exportDuration.isNumeric, exportDuration > .zero {
            exportSession.timeRange = CMTimeRange(start: .zero, duration: exportDuration)
        }
        if let metadata, !metadata.isEmpty {
            exportSession.metadata = metadata
        } else {
            exportSession.metadata = try await original.load(.metadata)
        }

        do {
            try await exportSession.export(to: outputFileURL, as: .mov)
            let rendered = AVURLAsset(url: outputFileURL)
            if hasAudio { try await OutgoingMovie.requireAudio(rendered) }
            let exportedSize = try await OutgoingMovie.validate(rendered)
            guard exportedSize == videoSize else { throw OutgoingMovie.ValidationError.invalidVideo }
            return outputFileURL
        } catch {
            try? FileManager.default.removeItem(at: outputFileURL)
            throw error
        }
    }
}

extension CameraViewController {
    func finishRecording(_ recorded: RecordedMovie, metadata: MovieMetadataSnapshot, watermark: UIImage?,
                         group: CKRecord?, sendID: UUID) async {
        let url = recorded.url
        defer { cleanUp(url: url) }
        guard let group else {
            handlePreparedMessages(.failed("No group selected."), for: sendID)
            return
        }
        guard isSendPending(sendID) else { return }
        let container = CKContainer.flashpaper
        async let lookup = container.resolveRecipients(for: group)
        let start = ContinuousClock.now
        let movieURL: URL
        do {
            let movie = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
            if watermark != nil { Current.cleanupSubject.send(.watermarked) }
            movieURL = try await VideoWatermarkCompositor.prepare(
                movie,
                watermark: watermark,
                metadata: metadata.items,
                music: metadata.music?.clip,
                segments: recorded.segments
            )
        } catch {
            AppLogger.avFoundation.error("Outgoing video preparation failed: \(error.localizedDescription, privacy: .public)")
            handlePreparedMessages(.failed("Couldn’t prepare the video. Please record it again."), for: sendID)
            return
        }
        defer { if movieURL != url { cleanUp(url: movieURL) } }

        AppLogger.avFoundation.info("Movie preparation took \(String(describing: start.duration(to: .now)), privacy: .public)")
        let recipients = await lookup
        guard isSendPending(sendID) else { return }
        let preparationResult = await container.prepareMessages(for: recipients, with: .movie(movieURL))
        handlePreparedMessages(preparationResult, for: sendID)

        if case .ready = preparationResult, UserDefaults.standard.bool(forKey: Constant.settingAutoSave) {
            do {
                try await PhotoLibraryAsset.video(movieURL).save()
            } catch {
                AppLogger.photoLibrary.error("Failed auto-saving video to Photos: \(error.localizedDescription, privacy: .public)")
            }
        }
    }
}
