// CameraViewController+Video.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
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
    enum ValidationError: Error { case invalidVideo, missingAudio, soundtrackFailed }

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
              range.duration.isNumeric, range.duration > .zero,
              try await MovieTimelineAlignment.alignedTimeRange(for: asset).isValid else {
            throw ValidationError.invalidVideo
        }
        return size
    }
}

/// Computes a smooth, speech-aware music ducking envelope from a recorded microphone track.
nonisolated enum MusicMixDucking {
    static let microphoneVolume: Float = 0.95
    static let musicIdleVolume: Float = 0.40
    static let musicDuckedVolume: Float = 0.22
    static let fallbackMusicVolume: Float = 0.28
    static let windowDurationSeconds: Double = 0.05

    struct VolumeSegment: Equatable, Sendable {
        let startVolume: Float
        let endVolume: Float
        let timeRange: CMTimeRange
    }

    struct RMSMeasurement {
        let samplesPerWindow: Int
        private var windows: [Float] = []
        private var sumSquares = 0.0
        private var countInWindow = 0

        init(sampleRate: Int = 16_000) {
            samplesPerWindow = max(1, Int((Double(sampleRate) * MusicMixDucking.windowDurationSeconds).rounded()))
        }

        mutating func consume(_ sample: CMSampleBuffer) {
            guard let block = sample.dataBuffer else { return }
            let sizes = (try? sample.sampleSizes()) ?? []
            let declaredLength = if sizes.count == sample.numSamples {
                sizes.reduce(0, +)
            } else if sizes.count == 1, let size = sizes.first {
                size * sample.numSamples
            } else {
                block.dataLength
            }
            let length = min(block.dataLength, declaredLength)
            guard length > 0 else { return }
            var data = Data(count: length)
            let copied = data.withUnsafeMutableBytes { (bytes: UnsafeMutableRawBufferPointer) -> OSStatus in
                guard let base = bytes.baseAddress else { return -1 }
                return CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: length, destination: base)
            }
            guard copied == kCMBlockBufferNoErr else { return }
            data.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
                for value in bytes.bindMemory(to: Float.self) {
                    let sample = Double(value)
                    sumSquares += sample * sample
                    countInWindow += 1
                    if countInWindow >= samplesPerWindow {
                        windows.append(Float(sqrt(sumSquares / Double(countInWindow))))
                        sumSquares = 0
                        countInWindow = 0
                    }
                }
            }
        }

        mutating func finish() -> [Float]? {
            if countInWindow > 0 {
                windows.append(Float(sqrt(sumSquares / Double(countInWindow))))
                sumSquares = 0
                countInWindow = 0
            }
            return windows.isEmpty ? nil : windows
        }
    }

    static func measureMicrophoneRMS(in asset: AVAsset,
                                     track: AVAssetTrack,
                                     timeRange: CMTimeRange) async -> [Float]? {
        guard timeRange.isValid, timeRange.duration.isNumeric, timeRange.duration > .zero else { return nil }
        do {
            let reader = try AVAssetReader(asset: asset)
            reader.timeRange = timeRange
            let sampleRate = 16_000
            let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
                AVFormatIDKey: kAudioFormatLinearPCM,
                AVSampleRateKey: sampleRate,
                AVNumberOfChannelsKey: 1,
                AVLinearPCMBitDepthKey: 32,
                AVLinearPCMIsFloatKey: true,
                AVLinearPCMIsBigEndianKey: false,
                AVLinearPCMIsNonInterleaved: false,
            ])
            output.alwaysCopiesSampleData = false
            let provider = reader.outputProvider(for: output)
            try reader.start()
            var measurement = RMSMeasurement(sampleRate: sampleRate)
            while let frame = try await provider.next() {
                frame.withUnsafeSampleBuffer { measurement.consume($0) }
            }
            return measurement.finish()
        } catch {
            return nil
        }
    }

    static func gainEnvelope(for rmsWindows: [Float],
                             duration: CMTime,
                             windowSeconds: Double = windowDurationSeconds) -> [VolumeSegment] {
        guard !rmsWindows.isEmpty, duration.isNumeric, duration > .zero else { return [] }

        let sorted = rmsWindows.sorted()
        let p25 = sorted[min(sorted.count - 1, sorted.count / 4)]
        let noiseFloor = min(p25, 0.04)
        let speechThreshold = max(0.035, noiseFloor * 2.2)

        // Hold ducking briefly across syllables (200 ms) so music stays steady while speaking.
        let holdWindows = 4
        var targetGains = [Float](repeating: musicIdleVolume, count: rmsWindows.count)
        var holdRemaining = 0
        for i in rmsWindows.indices {
            if rmsWindows[i] >= speechThreshold {
                holdRemaining = holdWindows
                targetGains[i] = musicDuckedVolume
            } else if holdRemaining > 0 {
                holdRemaining -= 1
                targetGains[i] = musicDuckedVolume
            } else {
                targetGains[i] = musicIdleVolume
            }
        }

        // Smooth attack (~100 ms) and gentle release (~350 ms) so ducking feels natural.
        let attackAlpha: Float = 0.55
        let releaseAlpha: Float = 0.20
        var smoothed = [Float](repeating: targetGains[0], count: targetGains.count)
        var current = targetGains[0]
        for i in 1 ..< targetGains.count {
            let target = targetGains[i]
            let alpha = target < current ? attackAlpha : releaseAlpha
            current += (target - current) * alpha
            smoothed[i] = current
        }

        let timescale: CMTimeScale = 600
        let windowTicks = max(1, CMTimeValue((windowSeconds * Double(timescale)).rounded()))
        let totalDuration = CMTimeConvertScale(duration, timescale: timescale, method: .default)
        var segments: [VolumeSegment] = []
        segments.reserveCapacity(smoothed.count)

        for i in smoothed.indices {
            let start = CMTime(value: Int64(i) * windowTicks, timescale: timescale)
            guard start < totalDuration else { break }
            let rawEnd = (i + 1 < smoothed.count)
                ? CMTime(value: Int64(i + 1) * windowTicks, timescale: timescale)
                : totalDuration
            let end = min(rawEnd, totalDuration)
            guard end > start else { continue }
            let startVol = smoothed[i]
            let endVol = (i + 1 < smoothed.count) ? smoothed[i + 1] : smoothed[i]
            segments.append(VolumeSegment(
                startVolume: startVol,
                endVolume: endVol,
                timeRange: CMTimeRange(start: start, duration: end - start)
            ))
        }
        return segments
    }
}

/// Export the original picture, microphone and optional song in one pass.
nonisolated enum VideoWatermarkCompositor {
    static func prepare(_ movie: AVURLAsset, watermark: UIImage?, metadata: [AVMetadataItem],
                        music: MusicClip?, segments: [RecordedTimelineSegment] = [],
                        audioMode: RecordedMovie.AudioMode = .microphone,
                        onMusicUnavailable: (@MainActor @Sendable () -> Void)? = nil) async throws -> URL {
        if audioMode == .microphone { try await OutgoingMovie.requireAudio(movie) }
        if let music {
            defer { withExtendedLifetime(music.importedFile) {} }
            do {
                let (composition, mix, alignedDuration) = try await mixMusic(music, into: movie, segments: segments)
                return try await export(
                    composition,
                    original: movie,
                    image: watermark,
                    metadata: metadata,
                    mix: mix,
                    exportRange: CMTimeRange(start: .zero, duration: alignedDuration)
                )
            } catch {
                try Task.checkCancellation()
                if music.importedFile != nil { throw OutgoingMovie.ValidationError.soundtrackFailed }
                await onMusicUnavailable?()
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
              let videoTrack = composition.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid),
              let music = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) else {
            throw OutgoingMovie.ValidationError.missingAudio
        }

        videoTrack.preferredTransform = try await sourceVideo.load(.preferredTransform)
        // Insert the exact overlapping video+mic range at .zero so neither track overhangs on replay.
        try videoTrack.insertTimeRange(alignedRange, of: sourceVideo, at: .zero)
        var mic: AVMutableCompositionTrack?
        let sourceMic = try await movie.loadTracks(withMediaType: .audio).first
        if let sourceMic {
            guard let track = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) else {
                throw OutgoingMovie.ValidationError.missingAudio
            }
            try await MovieTimelineAlignment.insertAudio(alignedRange, of: sourceMic, into: track, at: .zero)
            mic = track
        }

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

        let soundtrack = AVMutableAudioMixInputParameters(track: music)
        let mix = AVMutableAudioMix()
        if let mic, let sourceMic {
            // Keep voice crisp and full while cleanly ducking the internal music bed underneath.
            if let rms = await MusicMixDucking.measureMicrophoneRMS(in: movie, track: sourceMic, timeRange: alignedRange) {
                let ramps = MusicMixDucking.gainEnvelope(for: rms, duration: insertedSongEnd)
                if ramps.isEmpty {
                    soundtrack.setVolume(MusicMixDucking.fallbackMusicVolume, at: .zero)
                } else {
                    for ramp in ramps {
                        soundtrack.setVolumeRamp(
                            fromStartVolume: ramp.startVolume,
                            toEndVolume: ramp.endVolume,
                            timeRange: ramp.timeRange
                        )
                    }
                }
            } else {
                soundtrack.setVolume(MusicMixDucking.fallbackMusicVolume, at: .zero)
            }
            let microphone = AVMutableAudioMixInputParameters(track: mic)
            microphone.setVolume(MusicMixDucking.microphoneVolume, at: .zero)
            if insertedSongEnd < duration { microphone.setVolume(1, at: insertedSongEnd) }
            mix.inputParameters = [soundtrack, microphone]
        } else {
            soundtrack.setVolume(1, at: .zero)
            mix.inputParameters = [soundtrack]
        }
        return (composition, mix, duration)
    }

    static func addWatermark(to movie: AVURLAsset,
                             image: UIImage,
                             metadata: [AVMetadataItem]? = nil) async throws -> URL {
        let aligned = try await MovieTimelineAlignment.alignedTimeRange(for: movie)
        guard aligned.isValid else { throw OutgoingMovie.ValidationError.invalidVideo }
        return try await export(
            movie,
            original: movie,
            image: image,
            metadata: metadata,
            mix: nil,
            exportRange: aligned
        )
    }

    private static func overlay(_ image: UIImage, on movie: AVAsset) async throws -> AVVideoComposition {
        guard let watermarkCGImage = image.cgImage, image.size.width > 0, image.size.height > 0 else {
            throw WatermarkError.invalidWatermarkImage
        }
        return try await AVVideoComposition.overlay(watermarkCGImage, on: movie)
    }

    private static func export(_ movie: AVAsset, original: AVURLAsset, image: UIImage?,
                               metadata: [AVMetadataItem]?, mix: AVAudioMix?,
                               exportRange: CMTimeRange? = nil) async throws -> URL {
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
        if let exportRange, exportRange.isValid, !exportRange.isEmpty,
           exportRange.duration.isNumeric, exportRange.duration > .zero {
            exportSession.timeRange = exportRange
        }
        if let metadata, !metadata.isEmpty {
            exportSession.metadata = metadata
        } else {
            exportSession.metadata = try await original.load(.metadata)
        }

        do {
            try await exportSession.export(to: outputFileURL, as: .mov)
            let rendered = AVURLAsset(url: outputFileURL)
            if hasAudio || mix != nil { try await OutgoingMovie.requireAudio(rendered) }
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
        let steps = captureSendSteps
        let resolveRecipients = steps.resolveRecipients
        async let lookup = resolveRecipients(group)
        let start = ContinuousClock.now
        let movieURL: URL
        do {
            let prepare = {
                try await steps.prepareMovie(recorded, metadata, watermark) { [weak self] in
                    guard let self, isSendPending(sendID) else { return }
                    showSendError("Song unavailable. Sending without music.", feedback: .warning)
                }
            }
            do {
                movieURL = try await prepare()
            } catch let error where !(error is OutgoingMovie.ValidationError) && !(error is CancellationError) {
                // iOS stops an export when the app leaves the screen. The recording is intact, so export it again.
                AppLogger.avFoundation.notice("Retrying video preparation: \(error.localizedDescription, privacy: .public)")
                let deadline = ContinuousClock.now + .seconds(20)
                repeat { try await Task.sleep(for: .milliseconds(300)) }
                while UIApplication.shared.applicationState == .background && ContinuousClock.now < deadline
                movieURL = try await prepare()
            }
        } catch OutgoingMovie.ValidationError.soundtrackFailed {
            handlePreparedMessages(.failed("Couldn’t mix the audio file. Video wasn’t sent."), for: sendID)
            return
        } catch {
            AppLogger.avFoundation.error("Outgoing video preparation failed: \(error.localizedDescription, privacy: .public)")
            handlePreparedMessages(.failed("Couldn’t prepare the video. Please record it again."), for: sendID)
            return
        }
        defer { if movieURL != url { cleanUp(url: movieURL) } }
        guard isSendPending(sendID) else { return }

        AppLogger.avFoundation.info("Movie preparation took \(String(describing: start.duration(to: .now)), privacy: .public)")
        let recipients = await lookup
        guard isSendPending(sendID) else { return }
        var preparationResult = await steps.prepareMessages(recipients, .movie(movieURL))
        if case var .ready(batch) = preparationResult, isSendPending(sendID), AccountPreferences.autoSave() {
            let stagedURL = steps.outputURL(.mov)
            do {
                try FileManager.default.linkItem(at: movieURL, to: stagedURL)
                batch.autoSaveMedia = .video(stagedURL)
                preparationResult = .ready(batch)
            } catch {
                do {
                    try FileManager.default.copyItem(at: movieURL, to: stagedURL)
                    batch.autoSaveMedia = .video(stagedURL)
                    preparationResult = .ready(batch)
                } catch {
                    AppLogger.photoLibrary.error("Failed staging video for auto-save: \(error.localizedDescription, privacy: .public)")
                }
            }
        }
        handlePreparedMessages(preparationResult, for: sendID)
    }
}
