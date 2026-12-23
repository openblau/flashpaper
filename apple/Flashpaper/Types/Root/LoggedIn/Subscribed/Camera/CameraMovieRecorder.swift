// CameraMovieRecorder.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CoreImage
import CoreMedia
import CoreVideo
import os
import UIKit
import VideoToolbox

/// Pure orientation & portrait-frame policy shared across capture connections and movie writing.
nonisolated enum CameraOrientationPolicy {
    /// Normalizes any angle in degrees into `{0, 90, 180, 270}`.
    static func normalizedAngle(_ rawAngle: CGFloat) -> CGFloat {
        guard rawAngle.isFinite else { return 0 }
        let mod = (rawAngle.truncatingRemainder(dividingBy: 360) + 360).truncatingRemainder(dividingBy: 360)
        let snapped = (mod / 90).rounded() * 90
        return snapped.truncatingRemainder(dividingBy: 360)
    }

    /// Picks the sensor dynamic aspect ratio (e.g., iPhone Air / iPhone 17 Pro square Center Stage front sensor)
    /// so that AFTER rotating by `portraitRotationAngle`, frames match upright 9:16 portrait.
    static func preferredDynamicAspectRatio(
        supported: [AVCaptureDevice.AspectRatio],
        portraitRotationAngle: CGFloat
    ) -> AVCaptureDevice.AspectRatio? {
        guard !supported.isEmpty else { return nil }
        let angle = normalizedAngle(portraitRotationAngle)
        let swapsAxes = (angle == 90 || angle == 270)
        let preferences: [AVCaptureDevice.AspectRatio] = swapsAxes
            ? [.ratio16x9, .ratio4x3, .ratio1x1]
            : [.ratio9x16, .ratio3x4, .ratio1x1]
        return preferences.first { supported.contains($0) } ?? supported.first
    }

    /// The writer has one square-pixel, 9:16 canvas for the whole clip. A square
    /// or 4:3 first sensor must not dictate the aspect ratio of later cameras.
    static func portraitVideoSettings(from settings: [String: Any]) -> [String: Any] {
        var normalized = settings
        if let width = (settings[AVVideoWidthKey] as? NSNumber)?.intValue,
           let height = (settings[AVVideoHeightKey] as? NSNumber)?.intValue {
            // Use the largest inscribed 9:16 rectangle with even encoder dimensions.
            let units = min(min(width, height) / 18, max(width, height) / 32)
            normalized[AVVideoWidthKey] = units * 18
            normalized[AVVideoHeightKey] = units * 32

            // Each recipient gets a separate encrypted copy. Budget for delivery
            // in the original encode so unedited clips need no second pass.
            if units == 60,
               (settings[AVVideoCodecKey] as? AVVideoCodecType) == .hevc,
               var compression = settings[AVVideoCompressionPropertiesKey] as? [String: Any],
               let fps = compression[AVVideoExpectedSourceFrameRateKey] as? NSNumber, fps.doubleValue <= 30,
               let rate = compression[AVVideoAverageBitRateKey] as? NSNumber, rate.intValue > 5_000_000 {
                compression[AVVideoAverageBitRateKey] = 5_000_000
                normalized[AVVideoCompressionPropertiesKey] = compression
            }
        }
        normalized.removeValue(forKey: AVVideoCleanApertureKey)
        normalized.removeValue(forKey: AVVideoPixelAspectRatioKey)
        normalized[AVVideoScalingModeKey] = AVVideoScalingModeResizeAspectFill
        return normalized
    }

    static func isPortraitFrame(width: Int, height: Int, residualAngle: CGFloat) -> Bool {
        let angle = normalizedAngle(residualAngle)
        return angle == 90 || angle == 270 ? height <= width : width <= height
    }

    /// Converts `AVCaptureDevice.RotationCoordinator.videoRotationAngleForHorizonLevelPreview`
    /// into the device's fixed upright portrait angle on iOS 26 regardless of the current
    /// window scene interface orientation (e.g. iPad Landscape) or camera facing position (F103).
    static func portraitAngle(
        fromPreviewAngle previewAngle: CGFloat,
        interfaceOrientation: UIInterfaceOrientation,
        position: AVCaptureDevice.Position
    ) -> CGFloat {
        let offset: CGFloat = switch interfaceOrientation {
        case .portrait, .unknown:
            0
        case .portraitUpsideDown:
            180
        case .landscapeRight:
            position == .front ? 270 : 90
        case .landscapeLeft:
            position == .front ? 90 : 270
        @unknown default:
            0
        }
        return normalizedAngle(previewAngle + offset)
    }

    /// Ensures a candidate capture rotation angle yields upright portrait (`width <= height`)
    /// output for the active sensor dimensions (F103).
    static func resolvedPortraitAngle(
        candidateAngle: CGFloat,
        sensorWidth: Int,
        sensorHeight: Int,
        fallbackAngle: CGFloat = 90
    ) -> CGFloat {
        let normalized = normalizedAngle(candidateAngle)
        guard sensorWidth > 0, sensorHeight > 0 else { return normalized }
        if isPortraitFrame(width: sensorWidth, height: sensorHeight, residualAngle: normalized) {
            return normalized
        }
        let preferredFallback = sensorWidth > sensorHeight ? normalizedAngle(fallbackAngle) : 0
        if isPortraitFrame(width: sensorWidth, height: sensorHeight, residualAngle: preferredFallback) {
            return preferredFallback
        }
        return sensorWidth > sensorHeight ? 90 : 0
    }

    /// Computes how many clockwise degrees (in `{0, 90, 180, 270}`) a delivered pixel buffer still needs
    /// to rotate when the capture connection's current rotation differs from the target portrait angle.
    static func residualRotationAngle(
        expectedPortraitAngle: CGFloat,
        connectionAngle: CGFloat
    ) -> CGFloat {
        normalizedAngle(expectedPortraitAngle - connectionAngle)
    }

    /// Standard high-fidelity AAC fallback used if `recommendedAudioSettingsForAssetWriter` is temporarily
    /// unavailable while an audio connection is active.
    static var fallbackAudioSettings: [String: Any] {
        [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVNumberOfChannelsKey: 1,
            AVSampleRateKey: 48_000,
            AVEncoderBitRateKey: 128_000,
        ]
    }
}

/// Shared timeline alignment math for encoding, music overlay mixing, and gapless replay looping.
nonisolated enum MovieTimelineAlignment {
    static let maximumTrim = CMTime(value: 1, timescale: 2)

    /// Copies only the part of `range` that has sound, keeping it in sync with the picture inserted at `start`.
    static func insertAudio(_ range: CMTimeRange, of source: AVAssetTrack,
                            into track: AVMutableCompositionTrack, at start: CMTime) async throws {
        // `timeRange` counts a silent lead-in as part of the track, which would move the sound to the start.
        let audible = try await activeTrackRange(for: source).intersection(range)
        guard audible.isValid, !audible.isEmpty else { return }
        try track.insertTimeRange(audible, of: source, at: start + (audible.start - range.start))
    }

    /// Computes the exact overlapping range where BOTH video and audio (when present) are active,
    /// eliminating frozen last frames and silent tails caused by AAC priming/padding or track skew.
    /// A microphone that started late or stopped early never cuts away more than `maximumTrim` of picture.
    static func alignedTimeRange(
        videoRange: CMTimeRange,
        audioRange: CMTimeRange?,
        containerDuration: CMTime
    ) -> CMTimeRange {
        guard videoRange.isValid, !videoRange.isEmpty, videoRange.duration.isNumeric, videoRange.duration > .zero else {
            return .invalid
        }
        var start = max(.zero, videoRange.start)
        var end = (containerDuration.isNumeric && containerDuration > .zero)
            ? min(videoRange.end, containerDuration)
            : videoRange.end

        if let audioRange {
            guard audioRange.isValid, !audioRange.isEmpty,
                  audioRange.duration.isNumeric, audioRange.duration > .zero else { return .invalid }
            let overlapStart = max(start, max(.zero, audioRange.start))
            let overlapEnd = min(end, audioRange.end)
            guard overlapEnd > overlapStart else { return .invalid }
            if overlapStart - start <= maximumTrim { start = overlapStart }
            if end - overlapEnd <= maximumTrim { end = overlapEnd }
        }

        let duration = end - start
        guard duration.isNumeric, duration > .zero else { return .invalid }
        return CMTimeRange(start: start, duration: duration)
    }

    static func alignedTimeRange(for asset: AVAsset) async throws -> CMTimeRange {
        let duration = try await asset.load(.duration)
        let videoTracks = try await asset.loadTracks(withMediaType: .video)
        guard let videoTrack = videoTracks.first else { return .invalid }
        let videoRange = try await activeTrackRange(for: videoTrack)
        let audioRange: CMTimeRange?
        if let audioTrack = try await asset.loadTracks(withMediaType: .audio).first {
            audioRange = try await activeTrackRange(for: audioTrack)
        } else {
            audioRange = nil
        }
        return alignedTimeRange(videoRange: videoRange, audioRange: audioRange, containerDuration: duration)
    }

    /// Excludes leading/trailing empty QuickTime edit segments so delayed audio starts
    /// produce the true non-empty active media range `[start, end]` (F105).
    private static func activeTrackRange(for track: AVAssetTrack) async throws -> CMTimeRange {
        let segments = try await track.load(.segments)
        if !segments.isEmpty {
            let nonEmpty = segments.filter {
                !$0.isEmpty && $0.timeMapping.target.isValid && $0.timeMapping.target.duration > .zero
            }
            guard let first = nonEmpty.first, let last = nonEmpty.last else { return .invalid }
            let start = first.timeMapping.target.start
            let end = last.timeMapping.target.end
            let duration = end - start
            guard duration.isNumeric, duration > .zero else { return .invalid }
            return CMTimeRange(start: start, duration: duration)
        }
        return try await track.load(.timeRange)
    }

    /// Number of back-to-back in-memory repetitions spliced into a single `AVMutableComposition`
    /// so playback loops continuously inside one decoder/audio renderer without per-loop teardown pauses.
    static func seamlessRepeatCount(for clipDuration: CMTime, targetWindowSeconds: Double = 60) -> Int {
        let seconds = clipDuration.seconds
        guard seconds.isFinite, seconds > 0.05 else { return 1 }
        return max(1, min(32, Int(ceil(targetWindowSeconds / seconds))))
    }
}

/// Maps a continuous interval on the recorded movie timeline back to its elapsed source-clock offset
/// so overlaid music stays beat-locked even when a camera flip removes a capture gap.
nonisolated struct RecordedTimelineSegment: Equatable, Sendable {
    /// Start time in the output movie (relative to `0`).
    let outputStart: CMTime
    /// Elapsed wall/capture offset from the start of recording (includes any prior cut gaps).
    let sourceOffset: CMTime
    /// Duration of this continuous segment.
    let duration: CMTime
}

/// Result of a completed camera movie capture, carrying both the encoded file and its continuous segments.
nonisolated struct RecordedMovie: Equatable, Sendable {
    enum AudioMode: Sendable { case microphone, videoOnly }

    let url: URL
    let segments: [RecordedTimelineSegment]
    let audioMode: AudioMode
    /// The caption and drawing are already in the encoded picture, so preparation must not add them again.
    var includesWatermark = false
}

nonisolated enum RecordingAudioSettings {
    /// Preserve the capture route's bitrate convention. AVAssetWriterInput raises
    /// an Objective-C exception if given both total and per-channel bitrates.
    static func highFidelityAudioSettings(from settings: [String: Any]) -> [String: Any] {
        guard (settings[AVFormatIDKey] as? NSNumber)?.uint32Value == kAudioFormatMPEG4AAC else { return settings }
        var upgraded = settings
        if let perChannel = settings[AVEncoderBitRatePerChannelKey] as? NSNumber {
            upgraded.removeValue(forKey: AVEncoderBitRateKey)
            upgraded[AVEncoderBitRatePerChannelKey] = max(perChannel.intValue, 128_000)
            return upgraded
        }
        let channels = max(1, (settings[AVNumberOfChannelsKey] as? NSNumber)?.intValue ?? 1)
        let minimumBitRate = channels * 128_000
        let existingBitRate = (settings[AVEncoderBitRateKey] as? NSNumber)?.intValue ?? 0
        if existingBitRate < minimumBitRate {
            upgraded[AVEncoderBitRateKey] = minimumBitRate
        }
        return upgraded
    }
}

/// Hardware-accelerated frame normalizer using VideoToolbox (`VTPixelRotationSession` + `VTPixelTransferSession`)
/// so every frame written to a recording matches the writer's exact portrait dimensions and pixel format,
/// even across mid-recording camera flips between sensors with different aspect ratios or resolutions.
nonisolated final class VideoFrameNormalizer {
    let targetWidth: Int
    let targetHeight: Int

    private var canonicalPixelFormat: OSType?
    private var transferSession: VTPixelTransferSession?
    private var rotationSession: VTPixelRotationSession?
    private var rotationAngleConfigured: CGFloat?
    private var intermediatePool: CVPixelBufferPool?
    private var intermediateSize: (width: Int, height: Int, format: OSType)?
    private var outputPool: CVPixelBufferPool?
    private var outputPoolFormat: OSType?

    init(targetWidth: Int, targetHeight: Int) {
        self.targetWidth = max(2, targetWidth)
        self.targetHeight = max(2, targetHeight)
    }

    deinit {
        invalidate()
    }

    func invalidate() {
        if let transferSession {
            VTPixelTransferSessionInvalidate(transferSession)
            self.transferSession = nil
        }
        if let rotationSession {
            VTPixelRotationSessionInvalidate(rotationSession)
            self.rotationSession = nil
        }
        rotationAngleConfigured = nil
        intermediatePool = nil
        intermediateSize = nil
        outputPool = nil
        outputPoolFormat = nil
    }

    /// Returns either the original sample buffer (zero-copy fast path) or a hardware-normalized
    /// sample buffer matching `(targetWidth, targetHeight)` and `canonicalPixelFormat` with identical timing.
    func normalize(_ sample: CMSampleBuffer, residualRotationDegrees: CGFloat = 0, copyPixels: Bool = false) -> CMSampleBuffer? {
        guard let sourceBuffer = CMSampleBufferGetImageBuffer(sample) else { return nil }

        let srcWidth = CVPixelBufferGetWidth(sourceBuffer)
        let srcHeight = CVPixelBufferGetHeight(sourceBuffer)
        guard CameraOrientationPolicy.isPortraitFrame(width: srcWidth, height: srcHeight,
                                                      residualAngle: residualRotationDegrees) else { return nil }
        let srcFormat = CVPixelBufferGetPixelFormatType(sourceBuffer)
        let targetFormat = canonicalPixelFormat ?? srcFormat
        canonicalPixelFormat = targetFormat

        let rotation = CameraOrientationPolicy.normalizedAngle(residualRotationDegrees)

        // Keep camera frames zero-copy. The real-time hardware encoder also
        // requires IOSurface backing, even if the pixel dimensions already match.
        if !copyPixels, rotation == 0, srcWidth == targetWidth, srcHeight == targetHeight,
           srcFormat == targetFormat, CVPixelBufferGetIOSurface(sourceBuffer) != nil {
            return sample
        }

        guard let normalizedBuffer = normalizePixelBuffer(
            sourceBuffer,
            sourceWidth: srcWidth,
            sourceHeight: srcHeight,
            sourceFormat: srcFormat,
            targetFormat: targetFormat,
            rotationDegrees: rotation, copyPixels: copyPixels
        ) else { return nil }

        var timing = CMSampleTimingInfo(
            duration: CMSampleBufferGetDuration(sample),
            presentationTimeStamp: CMSampleBufferGetPresentationTimeStamp(sample),
            decodeTimeStamp: CMSampleBufferGetDecodeTimeStamp(sample)
        )
        var formatDescription: CMVideoFormatDescription?
        let descStatus = CMVideoFormatDescriptionCreateForImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: normalizedBuffer,
            formatDescriptionOut: &formatDescription
        )
        guard descStatus == noErr, let formatDescription else { return nil }

        var outputSample: CMSampleBuffer?
        let createStatus = CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: normalizedBuffer,
            formatDescription: formatDescription,
            sampleTiming: &timing,
            sampleBufferOut: &outputSample
        )
        guard createStatus == noErr, let outputSample else { return nil }
        return outputSample
    }

    /// Exposed for deterministic unit testing of hardware rotation + aspect-fill crop directly on `CVPixelBuffer`.
    func normalizePixelBuffer(
        _ sourceBuffer: CVPixelBuffer,
        sourceWidth: Int,
        sourceHeight: Int,
        sourceFormat: OSType,
        targetFormat: OSType,
        rotationDegrees: CGFloat, copyPixels: Bool = false
    ) -> CVPixelBuffer? {
        let rotation = CameraOrientationPolicy.normalizedAngle(rotationDegrees)
        var workingBuffer = sourceBuffer
        var workingWidth = sourceWidth
        var workingHeight = sourceHeight

        if rotation != 0 {
            let swapsAxes = (rotation == 90 || rotation == 270)
            let rotatedWidth = swapsAxes ? sourceHeight : sourceWidth
            let rotatedHeight = swapsAxes ? sourceWidth : sourceHeight

            // If rotating directly produces our exact output size & format, rotate straight into outputPool.
            let directToOutput = (rotatedWidth == targetWidth && rotatedHeight == targetHeight && sourceFormat == targetFormat)
            let destination: CVPixelBuffer?
            if directToOutput {
                destination = dequeueOutputBuffer(format: targetFormat)
            } else {
                destination = dequeueIntermediateBuffer(width: rotatedWidth, height: rotatedHeight, format: sourceFormat)
            }

            guard let destination,
                  let rotator = ensureRotationSession(angle: rotation) else {
                return nil
            }
            let status = VTPixelRotationSessionRotateImage(rotator, sourceBuffer, destination)
            guard status == noErr else { return nil }
            propagateColorAttachments(from: sourceBuffer, to: destination)

            if directToOutput {
                return destination
            }
            workingBuffer = destination
            workingWidth = rotatedWidth
            workingHeight = rotatedHeight
        }

        if !copyPixels, workingWidth == targetWidth, workingHeight == targetHeight,
           CVPixelBufferGetPixelFormatType(workingBuffer) == targetFormat,
           CVPixelBufferGetIOSurface(workingBuffer) != nil {
            return workingBuffer
        }

        guard let destination = dequeueOutputBuffer(format: targetFormat),
              let transfer = ensureTransferSession() else {
            return nil
        }
        let status = VTPixelTransferSessionTransferImage(transfer, from: workingBuffer, to: destination)
        guard status == noErr else { return nil }
        propagateColorAttachments(from: sourceBuffer, to: destination)
        return destination
    }

    private func ensureRotationSession(angle: CGFloat) -> VTPixelRotationSession? {
        if rotationSession == nil {
            var session: VTPixelRotationSession?
            guard VTPixelRotationSessionCreate(kCFAllocatorDefault, &session) == noErr, let session else {
                return nil
            }
            rotationSession = session
        }
        guard let session = rotationSession else { return nil }
        if rotationAngleConfigured != angle {
            let constant: CFString = switch angle {
            case 90: kVTRotation_CW90
            case 180: kVTRotation_180
            case 270: kVTRotation_CCW90
            default: kVTRotation_0
            }
            guard VTSessionSetProperty(session, key: kVTPixelRotationPropertyKey_Rotation, value: constant) == noErr else {
                return nil
            }
            rotationAngleConfigured = angle
        }
        return session
    }

    private func ensureTransferSession() -> VTPixelTransferSession? {
        if let transferSession { return transferSession }
        var session: VTPixelTransferSession?
        guard VTPixelTransferSessionCreate(allocator: kCFAllocatorDefault, pixelTransferSessionOut: &session) == noErr, let session else {
            return nil
        }
        // Trim = hardware aspect-fill centered crop so switching between 4:3, 1:1, and 9:16 sensors never stretches.
        guard VTSessionSetProperty(session, key: kVTPixelTransferPropertyKey_ScalingMode, value: kVTScalingMode_Trim) == noErr else {
            VTPixelTransferSessionInvalidate(session)
            return nil
        }
        _ = VTSessionSetProperty(session, key: kVTPixelTransferPropertyKey_RealTime, value: kCFBooleanTrue)
        transferSession = session
        return session
    }

    private func dequeueOutputBuffer(format: OSType) -> CVPixelBuffer? {
        if outputPool == nil || outputPoolFormat != format {
            outputPool = makePool(width: targetWidth, height: targetHeight, format: format)
            outputPoolFormat = format
        }
        guard let outputPool else { return nil }
        var buffer: CVPixelBuffer?
        let status = CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, outputPool, &buffer)
        return status == kCVReturnSuccess ? buffer : nil
    }

    private func dequeueIntermediateBuffer(width: Int, height: Int, format: OSType) -> CVPixelBuffer? {
        if intermediatePool == nil || intermediateSize?.width != width || intermediateSize?.height != height || intermediateSize?.format != format {
            intermediatePool = makePool(width: width, height: height, format: format)
            intermediateSize = (width, height, format)
        }
        guard let intermediatePool else { return nil }
        var buffer: CVPixelBuffer?
        let status = CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, intermediatePool, &buffer)
        return status == kCVReturnSuccess ? buffer : nil
    }

    private func makePool(width: Int, height: Int, format: OSType) -> CVPixelBufferPool? {
        let poolAttributes: [CFString: Any] = [
            kCVPixelBufferPoolMinimumBufferCountKey: 4,
        ]
        let bufferAttributes: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: format,
            kCVPixelBufferWidthKey: width,
            kCVPixelBufferHeightKey: height,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as [CFString: Any],
        ]
        var pool: CVPixelBufferPool?
        let status = CVPixelBufferPoolCreate(
            kCFAllocatorDefault,
            poolAttributes as CFDictionary,
            bufferAttributes as CFDictionary,
            &pool
        )
        return status == kCVReturnSuccess ? pool : nil
    }

    private func propagateColorAttachments(from source: CVPixelBuffer, to destination: CVPixelBuffer) {
        for key in [
            kCVImageBufferColorPrimariesKey,
            kCVImageBufferTransferFunctionKey,
            kCVImageBufferYCbCrMatrixKey,
        ] {
            if let value = CVBufferCopyAttachment(source, key, nil) {
                CVBufferSetAttachment(destination, key, value, .shouldPropagate)
            }
        }
    }
}

/// Composites the frozen caption and drawing onto each frame before its only encode, so an
/// edited clip needs no second decode-and-encode pass after release. The geometry matches
/// `AVVideoComposition.overlay`.
/// Confined to the video track's consumer task, so a slow render never blocks the camera queue.
nonisolated final class FrameWatermark: @unchecked Sendable {
    private let overlay: CIImage
    private let bounds: CGRect
    typealias Renderer = (CIImage, CGRect, CIRenderDestination) throws -> Void
    /// iOS refuses GPU work once the app is in the background, so the CPU finishes a clip still being encoded then.
    private var renderers: [Renderer]
    private var pool: CVPixelBufferPool?
    private var poolFormat: OSType?

    init?(_ image: CGImage, size: CGSize, renderers: [Renderer]? = nil) {
        guard image.width > 0, image.height > 0, size.width > 0, size.height > 0,
              let device = MTLCreateSystemDefaultDevice() else { return nil }
        let context = CIContext(mtlDevice: device, options: [.cacheIntermediates: false])
        self.renderers = renderers ?? [
            Self.renderer { context },
            Self.renderer { CIContext(options: [.useSoftwareRenderer: true, .cacheIntermediates: false]) },
        ]
        bounds = CGRect(origin: .zero, size: size)
        let source = CIImage(cgImage: image)
        let scale = min(size.width / source.extent.width, size.height / source.extent.height)
        let positioned = source
            .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
            .transformed(by: CGAffineTransform(translationX: (size.width - source.extent.width * scale) / 2,
                                               y: (size.height - source.extent.height * scale) / 2))
            .cropped(to: bounds)
        // Scale once here, not on every frame.
        guard let space = CGColorSpace(name: CGColorSpace.extendedSRGB),
              let scaled = context.createCGImage(positioned, from: bounds, format: .RGBAh, colorSpace: space) else { return nil }
        overlay = CIImage(cgImage: scaled)
    }

    private static func renderer(_ make: @escaping () -> CIContext) -> Renderer {
        var context: CIContext?
        return { image, bounds, destination in
            let ready = context ?? make()
            context = ready
            _ = try ready.startTask(toRender: image, from: bounds, to: destination, at: .zero).waitUntilCompleted()
        }
    }

    /// Stays with the renderer that worked, so a refused GPU isn't asked again for every remaining frame.
    private func render(_ image: CIImage, to destination: CIRenderDestination) throws {
        while let renderer = renderers.first {
            do { return try renderer(image, bounds, destination) } catch {
                guard renderers.count > 1 else { throw error }
                renderers.removeFirst()
            }
        }
        throw RecordingError.writeFailed
    }

    func apply(to sample: CMSampleBuffer) throws -> CMSampleBuffer {
        guard let source = sample.imageBuffer, let output = dequeue(like: source) else { throw RecordingError.writeFailed }
        CVBufferPropagateAttachments(source, output)
        let frame = overlay.composited(over: CIImage(cvPixelBuffer: source)).cropped(to: bounds)
        let destination = CIRenderDestination(pixelBuffer: output)
        if let attachments = CVBufferCopyAttachments(output, .shouldPropagate),
           let space = CVImageBufferCreateColorSpaceFromAttachments(attachments)?.takeRetainedValue() {
            destination.colorSpace = space
        }
        try render(frame, to: destination)
        let timing = CMSampleTimingInfo(duration: sample.duration, presentationTimeStamp: sample.presentationTimeStamp,
                                        decodeTimeStamp: sample.decodeTimeStamp)
        return try CMSampleBuffer(imageBuffer: output, dataReady: true,
                                  formatDescription: CMVideoFormatDescription(imageBuffer: output),
                                  sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
    }

    private func dequeue(like source: CVPixelBuffer) -> CVPixelBuffer? {
        let format = CVPixelBufferGetPixelFormatType(source)
        if pool == nil || poolFormat != format {
            let attributes: [CFString: Any] = [
                kCVPixelBufferPixelFormatTypeKey: format,
                kCVPixelBufferWidthKey: Int(bounds.width),
                kCVPixelBufferHeightKey: Int(bounds.height),
                kCVPixelBufferMetalCompatibilityKey: true,
                kCVPixelBufferIOSurfacePropertiesKey: [:] as [CFString: Any],
            ]
            pool = nil
            CVPixelBufferPoolCreate(nil, [kCVPixelBufferPoolMinimumBufferCountKey: 4] as CFDictionary,
                                    attributes as CFDictionary, &pool)
            poolFormat = format
        }
        guard let pool else { return nil }
        var buffer: CVPixelBuffer?
        return CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer) == kCVReturnSuccess ? buffer : nil
    }
}

/// Own the short interval while UIKit distinguishes a photo tap from a video hold.
/// Never retain camera pool surfaces, record an idle preview, or create a file for a tap.
nonisolated final class CapturePreroll {
    let pressedAt: CMTime
    private static let maxWindowSeconds: Double = 1.25
    static let maxVideoFrames = 60
    static let maxTotalFrames = 240
    private var frames: [(sample: CMSampleBuffer, video: Bool)] = []
    private var copier: VideoFrameNormalizer?
    private var videoCount = 0

    init(pressedAt: CMTime) {
        self.pressedAt = pressedAt
    }

    func capture(_ sample: CMSampleBuffer, isVideo: Bool, rotation: CGFloat) {
        let time = sample.presentationTimeStamp
        guard time.isNumeric, time >= pressedAt, sample.dataReadiness == .ready else { return }

        // Keep a rolling window up to live handoff instead of freezing early and leaving a startup hole.
        let cutoffTime = time - CMTime(seconds: Self.maxWindowSeconds, preferredTimescale: 600)
        while let oldest = frames.first, oldest.sample.presentationTimeStamp < cutoffTime {
            let removed = frames.removeFirst()
            if removed.video { videoCount = max(0, videoCount - 1) }
        }
        while frames.count >= Self.maxTotalFrames {
            let index = isVideo ? 0 : (frames.firstIndex(where: { !$0.video }) ?? 0)
            let removed = frames.remove(at: index)
            if removed.video { videoCount = max(0, videoCount - 1) }
        }

        if isVideo {
            guard let image = sample.imageBuffer else { return }
            while videoCount >= Self.maxVideoFrames, let firstVideoIndex = frames.firstIndex(where: \.video) {
                frames.remove(at: firstVideoIndex)
                videoCount = max(0, videoCount - 1)
            }
            if copier == nil {
                let width = CVPixelBufferGetWidth(image)
                let height = CVPixelBufferGetHeight(image)
                copier = VideoFrameNormalizer(targetWidth: min(width, height), targetHeight: max(width, height))
            }
            if let frame = copier?.normalize(sample, residualRotationDegrees: rotation, copyPixels: true) {
                frames.append((frame, true))
                videoCount += 1
            }
        } else {
            // The capture delegate has already copied and synchronized the microphone buffer.
            frames.append((sample, false))
        }
    }

    var bufferedCounts: (video: Int, total: Int) { (videoCount, frames.count) }

    func drain(into recording: MovieRecording, startingAt overrideStart: CMTime? = nil) throws {
        let effectiveStart = overrideStart.map { max(pressedAt, $0) } ?? pressedAt
        recording.begin(at: effectiveStart)
        defer {
            frames.removeAll()
            videoCount = 0
        }
        for frame in frames {
            try recording.append(frame.sample, isVideo: frame.video)
        }
    }
}

private nonisolated extension CMSampleBuffer {
    func copyMicrophoneData(from source: CMClock? = nil, to destination: CMClock? = nil) throws -> CMSampleBuffer {
        var copy: CMBlockBuffer?
        guard let dataBuffer, let formatDescription,
              CMBlockBufferCreateContiguous(allocator: nil, sourceBuffer: dataBuffer, blockAllocator: nil,
                                            customBlockSource: nil, offsetToData: 0, dataLength: dataBuffer.dataLength,
                                            flags: kCMBlockBufferAlwaysCopyDataFlag, blockBufferOut: &copy) == noErr,
              let copy else { throw RecordingError.noAudio }
        var timings = try sampleTimingInfos()
        if let source, let destination, source !== destination {
            for index in timings.indices {
                let pts = CMSyncConvertTime(timings[index].presentationTimeStamp, from: source, to: destination)
                guard pts.isNumeric else { throw RecordingError.noAudio }
                timings[index].presentationTimeStamp = pts
            }
        }
        return try CMSampleBuffer(dataBuffer: copy, dataReady: true, formatDescription: formatDescription,
                                  numSamples: numSamples, sampleTimings: timings, sampleSizes: sampleSizes(),
                                  makeDataReadyHandler: { _ in noErr })
    }
}

/// Both capture delegates and the recording lifecycle run on the same serial queue.
nonisolated final class CameraMovieRecorder: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate,
    AVCaptureAudioDataOutputSampleBufferDelegate, @unchecked Sendable {
    let video = AVCaptureVideoDataOutput()
    let audio = AVCaptureAudioDataOutput()
    private let queue = DispatchQueue(label: "app.flashpaper.camera.samples", qos: .userInitiated)
    private var audioClock: CMClock?
    private var videoClock: CMClock?
    private var preroll: CapturePreroll?
    private var recording: MovieRecording?
    private var drainID: UUID?
    private var completion: (@MainActor @Sendable (Result<RecordedMovie, Error>) -> Void)?

    // Bound on the sample queue, in order with the frames from each connection.
    // Never interpret an old frame using the incoming camera's sensor orientation.
    private var source: VideoSource?
    private var firstFrame: AsyncStream<Void>.Continuation?

    private struct VideoSource: Sendable {
        let connection: ObjectIdentifier
        let residualAngle: CGFloat
    }

    func suspendVideo() {
        queue.async { [self] in
            source = nil
            recording?.beginLensSwitch()
            firstFrame?.finish()
            firstFrame = nil
        }
    }

    func bindVideo(to input: AVCaptureDeviceInput, portraitAngle: CGFloat,
                   firstFrame: AsyncStream<Void>.Continuation? = nil) {
        guard let connection = video.connection(with: .video),
              connection.inputPorts.contains(where: { $0.input === input }) else {
            suspendVideo()
            firstFrame?.finish()
            return
        }
        let configured = VideoSource(
            connection: ObjectIdentifier(connection),
            residualAngle: CameraOrientationPolicy.residualRotationAngle(
                expectedPortraitAngle: portraitAngle, connectionAngle: connection.videoRotationAngle
            )
        )
        queue.async { [self] in
            source = configured
            self.firstFrame?.finish()
            self.firstFrame = firstFrame
        }
    }

    func synchronizeAudio(from audioClock: CMClock?, to videoClock: CMClock?) {
        queue.async { [self] in
            self.audioClock = audioClock
            self.videoClock = videoClock
        }
    }

    func attach(to session: AVCaptureSession, microphone: AVCaptureSession) {
        guard session.canAddOutput(video) else { return }
        video.alwaysDiscardsLateVideoFrames = true
        session.addOutput(video)
        video.automaticallyConfiguresOutputBufferDimensions = false
        video.deliversPreviewSizedOutputBuffers = false
        video.setSampleBufferDelegate(self, queue: queue)
        if microphone.canAddOutput(audio) {
            microphone.addOutput(audio)
            audio.setSampleBufferDelegate(self, queue: queue)
        }
    }

    func prime(at time: CMTime) {
        queue.async { [self] in preroll = CapturePreroll(pressedAt: time) }
    }

    func discardPreroll() {
        queue.async { [self] in preroll = nil }
    }

    /// Set up the encoder on the session queue while the sample queue continues
    /// collecting frames. Only the sample queue owns the movie after handoff.
    func start(url: URL,
               videoSettings: [String: Any]?,
               audioSettings: [String: Any]?,
               startAt overrideStart: CMTime? = nil,
               metadata: [AVMetadataItem],
               watermark: CGImage? = nil,
               onLastFrame: MovieRecording.LastFrameHandler? = nil,
               completion: @escaping @MainActor @Sendable (Result<RecordedMovie, Error>) -> Void) {
        do {
            guard let videoSettings else { throw RecordingError.unavailable }
            nonisolated(unsafe) let movie = try MovieRecording(url: url, videoSettings: videoSettings,
                                                               audioSettings: audioSettings, metadata: metadata,
                                                               watermark: watermark,
                                                               onLastFrame: onLastFrame)
            queue.async { [self] in
                if drainID != nil { finishRecording() }
                let buffered = preroll
                preroll = nil
                // A clip whose release never arrived must not block the next one.
                if recording != nil { finishRecording() }
                do {
                    // During a lens change frames resume once the new camera is bound.
                    if let buffered {
                        try buffered.drain(into: movie, startingAt: overrideStart)
                    } else if let overrideStart {
                        movie.begin(at: overrideStart)
                    }
                    recording = movie
                    self.completion = completion
                } catch {
                    let cancelled = movie.cancel()
                    Task { @MainActor in
                        await cancelled.value
                        completion(.failure(error))
                    }
                }
            }
        } catch {
            discardPreroll()
            Task { @MainActor in completion(.failure(error)) }
        }
    }

    func recommendedVideoSettings() -> [String: Any]? {
        guard video.connection(with: .video) != nil else { return nil }
        let codecs = video.availableVideoCodecTypesForAssetWriter(writingTo: .mov)
        let hevc = codecs.contains(.hevc)
            ? video.recommendedVideoSettings(forVideoCodecType: .hevc, assetWriterOutputFileType: .mov) : nil
        guard var settings = hevc ?? video.recommendedVideoSettingsForAssetWriter(writingTo: .mov) else {
            return nil
        }
        // Disable B-frame reordering and bound GOP length so looping playback starts & wraps with zero decoder flush pause.
        var compression = (settings[AVVideoCompressionPropertiesKey] as? [String: Any]) ?? [:]
        compression[AVVideoAllowFrameReorderingKey] = false
        let existingKeyInterval = (compression[AVVideoMaxKeyFrameIntervalKey] as? NSNumber)?.intValue ?? 0
        if existingKeyInterval == 0 || existingKeyInterval > 30 {
            compression[AVVideoMaxKeyFrameIntervalKey] = 30
        }
        settings[AVVideoCompressionPropertiesKey] = compression
        return settings
    }

    func recommendedAudioSettings() -> [String: Any]? {
        guard audio.connection(with: .audio) != nil else { return nil }
        return audio.recommendedAudioSettingsForAssetWriter(writingTo: .mov)
            ?? CameraOrientationPolicy.fallbackAudioSettings
    }

    func stop(at time: CMTime) {
        queue.async { [self] in
            guard let recording, drainID == nil else { return }
            recording.release(at: time)
            let id = UUID()
            drainID = id
            if recording.hasReachedRelease {
                finishRecording()
                return
            }
            // Stabilization can deliver frames after finger-up. Bound the wait for an interrupted camera.
            queue.asyncAfter(deadline: .now() + .milliseconds(500)) { [weak self] in
                guard let self, self.drainID == id else { return }
                if self.recording?.hasPicture == true { return self.finishRecording() }
                // A short clip can end before its first stabilized frame. Allow it more time to arrive.
                self.queue.asyncAfter(deadline: .now() + .seconds(1)) { [weak self] in
                    guard let self, self.drainID == id else { return }
                    self.finishRecording()
                }
            }
        }
    }

    private func finishRecording() {
        guard let recording, let completion else { return }
        self.recording = nil
        self.completion = nil
        drainID = nil
        recording.finishMovie { result in
            Task { @MainActor in completion(result) }
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        let isVideo = output === video
        var residualRotation: CGFloat = 0
        if isVideo {
            guard let source, source.connection == ObjectIdentifier(connection) else { return }
            residualRotation = source.residualAngle
            if let firstFrame, let image = sampleBuffer.imageBuffer,
               CameraOrientationPolicy.isPortraitFrame(width: CVPixelBufferGetWidth(image),
                                                       height: CVPixelBufferGetHeight(image),
                                                       residualAngle: residualRotation) {
                firstFrame.finish()
                self.firstFrame = nil
            }
        }
        guard recording != nil || preroll != nil else { return }
        do {
            // Release the microphone capture pool promptly, even during a slow camera handoff.
            let sample: CMSampleBuffer
            if isVideo {
                sample = sampleBuffer
            } else {
                // One unusable microphone buffer is a few milliseconds of sound, never a reason to lose the video.
                guard let copy = try? sampleBuffer.copyMicrophoneData(from: audioClock, to: videoClock) else { return }
                sample = copy
            }
            preroll?.capture(sample, isVideo: isVideo, rotation: residualRotation)
            guard let recording else { return }
            try recording.append(sample, isVideo: isVideo, residualRotationDegrees: residualRotation)
            if drainID != nil, recording.hasReachedRelease { finishRecording() }
        } catch {
            let cancelled = recording?.cancel()
            drainID = nil
            self.recording = nil
            let callback = completion
            completion = nil
            Task { @MainActor in
                await cancelled?.value
                callback?(.failure(error))
            }
        }
    }
}

nonisolated enum RecordingError: Error, LocalizedError {
    case unavailable, noFrames, noAudio, writeFailed

    var errorDescription: String? {
        switch self {
        case .unavailable: "The camera wasn’t ready."
        case .noFrames: "The camera didn’t send a picture."
        case .noAudio: "The microphone wasn’t ready."
        case .writeFailed: "The video couldn’t be saved."
        }
    }
}

nonisolated protocol MovieSampleReceiver: AnyObject {
    nonisolated(nonsending) func append(_ sampleBuffer: CMReadySampleBuffer<CMSampleBuffer.DynamicContent>) async throws
    func finish()
}

nonisolated extension AVAssetWriterInput.SampleBufferReceiver: MovieSampleReceiver {}

/// Serialize each encoder input independently. The initial burst of buffered frames
/// can exceed the encoder's immediate capacity. Never block the capture delegate.
/// If the encoder stalls until the queue is full, lose that sample instead of the recording.
nonisolated final class MovieTrack: Sendable {
    private typealias Sample = CMReadySampleBuffer<CMSampleBuffer.DynamicContent>
    private let samples: AsyncStream<Sample>.Continuation
    private let consumer: Task<Void, Error>

    init(_ receiver: sending some MovieSampleReceiver, capacity: Int, watermark: FrameWatermark? = nil) {
        let (stream, continuation) = AsyncStream<Sample>.makeStream(bufferingPolicy: .bufferingOldest(capacity))
        samples = continuation
        consumer = Task(priority: .userInitiated) {
            do {
                for await sample in stream {
                    try Task.checkCancellation()
                    if let watermark {
                        nonisolated(unsafe) var edited: CMSampleBuffer?
                        // A frame that can't be drawn is lost instead of the recording. It is never written
                        // without its edits, because the drawing may be covering something.
                        sample.withUnsafeSampleBuffer { edited = try? watermark.apply(to: $0) }
                        guard let edited else { continue }
                        nonisolated(unsafe) let ready = edited
                        try await receiver.append(Sample(unsafeBuffer: ready))
                    } else {
                        try await receiver.append(sample)
                    }
                }
                try Task.checkCancellation()
            } catch is CancellationError {
                // The writer cancels only after every consumer returns. Mark this input
                // finished so another input never waits to interleave with it meanwhile.
                receiver.finish()
                throw CancellationError()
            }
            receiver.finish()
        }
    }

    /// Returns false when the encoder is behind and the sample was skipped. Throws once the encoder has stopped.
    @discardableResult
    func append(_ sample: CMSampleBuffer) throws -> Bool {
        // Capture and normalization both deliver ready, immutable buffers.
        nonisolated(unsafe) let buffer = sample
        switch samples.yield(Sample(unsafeBuffer: buffer)) {
        case .enqueued: return true
        case .dropped: return false
        default: throw RecordingError.writeFailed
        }
    }

    func cancel() -> Task<Void, Error> {
        consumer.cancel()
        samples.finish()
        return consumer
    }

    func finish() -> Task<Void, Error> {
        samples.finish()
        return consumer
    }

    deinit { samples.finish() }
}

/// A single upright portrait MOV, even when video frames arrive from different lenses or aspect ratios.
nonisolated final class MovieRecording {
    typealias LastFrameHandler = @MainActor @Sendable (CIImage) -> Void

    private let onLastFrame: LastFrameHandler?
    private var lastFrame: CVPixelBuffer?
    private var switchingLens = false
    private var released = false
    private let writer: AVAssetWriter
    private let video: MovieTrack
    private let audio: MovieTrack?
    private let normalizer: VideoFrameNormalizer
    private let includesWatermark: Bool
    static let maximumDuration = CMTime(seconds: 10, preferredTimescale: 600)
    private var pressedAt: CMTime?
    private var cutoff: CMTime?
    private var observedVideo: CMTime?
    private var observedAudio: CMTime?
    private var sessionStart: CMTime?
    private var lastVideoTime: CMTime?
    private var lastVideoEnd: CMTime?
    private var observedFrameDuration = CMTime(value: 1, timescale: 30)
    private var pendingAudio: [CMSampleBuffer] = []
    private static let maximumPendingAudioBuffers = 256
    static let videoTrackCapacity = CapturePreroll.maxVideoFrames + 24
    static let audioTrackCapacity = max(maximumPendingAudioBuffers, CapturePreroll.maxTotalFrames)
    private var lastAudioTime: CMTime?
    let targetVideoSize: CGSize
    var pendingAudioCount: Int { pendingAudio.count }

    init(url: URL,
         videoSettings: [String: Any],
         audioSettings: [String: Any]?,
         metadata: [AVMetadataItem],
         watermark: CGImage? = nil,
         onLastFrame: LastFrameHandler? = nil) throws {
        self.onLastFrame = onLastFrame
        let normalizedVideoSettings = CameraOrientationPolicy.portraitVideoSettings(from: videoSettings)
        guard let width = (normalizedVideoSettings[AVVideoWidthKey] as? NSNumber)?.intValue,
              let height = (normalizedVideoSettings[AVVideoHeightKey] as? NSNumber)?.intValue,
              width > 0, height > 0 else { throw RecordingError.unavailable }
        targetVideoSize = CGSize(width: width, height: height)
        normalizer = VideoFrameNormalizer(targetWidth: width, targetHeight: height)
        // Without a compositor the movie stays clean and the export adds the edits afterwards.
        let frameWatermark = watermark.flatMap { FrameWatermark($0, size: CGSize(width: width, height: height)) }
        includesWatermark = frameWatermark != nil

        let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        self.writer = writer
        writer.metadata = metadata

        guard writer.canApply(outputSettings: normalizedVideoSettings, forMediaType: .video) else {
            throw RecordingError.unavailable
        }
        let videoInput = AVAssetWriterInput(mediaType: .video, outputSettings: normalizedVideoSettings)
        videoInput.expectsMediaDataInRealTime = true
        guard writer.canAdd(videoInput) else { throw RecordingError.unavailable }
        let videoReceiver = writer.inputReceiver(for: videoInput)
        let audioReceiver: AVAssetWriterInput.SampleBufferReceiver?
        if let audioSettings {
            let preferred = RecordingAudioSettings.highFidelityAudioSettings(from: audioSettings)
            let candidates = [preferred, audioSettings, CameraOrientationPolicy.fallbackAudioSettings]
            guard let supported = candidates.first(where: { writer.canApply(outputSettings: $0, forMediaType: .audio) }) else {
                throw RecordingError.unavailable
            }
            let audioInput = AVAssetWriterInput(mediaType: .audio, outputSettings: supported)
            audioInput.expectsMediaDataInRealTime = true
            guard writer.canAdd(audioInput) else { throw RecordingError.unavailable }
            audioReceiver = writer.inputReceiver(for: audioInput)
        } else {
            audioReceiver = nil
        }
        try writer.start()
        // Only start consumers once the writer can legally accept and finish its inputs.
        // Capacity must exceed CapturePreroll's maximum synchronous drain burst (F199).
        precondition(Self.videoTrackCapacity > CapturePreroll.maxVideoFrames,
                     "Video track capacity must exceed CapturePreroll.maxVideoFrames")
        precondition(Self.audioTrackCapacity >= CapturePreroll.maxTotalFrames,
                     "Audio track capacity must cover CapturePreroll.maxTotalFrames")
        video = MovieTrack(videoReceiver, capacity: Self.videoTrackCapacity, watermark: frameWatermark)
        if let audioReceiver {
            audio = MovieTrack(audioReceiver, capacity: Self.audioTrackCapacity)
        } else {
            audio = nil
        }
    }

    func begin(at time: CMTime) {
        pressedAt = time
        cutoff = time + Self.maximumDuration
    }

    func beginLensSwitch() {
        switchingLens = true
    }

    func release(at time: CMTime) {
        released = true
        cutoff = min(time, cutoff ?? time)
    }

    var hasPicture: Bool { sessionStart != nil }

    var hasReachedRelease: Bool {
        guard let cutoff, let observedVideo, observedVideo >= cutoff else { return false }
        return audio == nil || (observedAudio.map { $0 >= cutoff } ?? false)
    }

    func append(_ sample: CMSampleBuffer, isVideo: Bool, residualRotationDegrees: CGFloat = 0) throws {
        let time = sample.presentationTimeStamp
        guard sample.dataReadiness == .ready, time.isNumeric else { return }
        if isVideo {
            observedVideo = time
        } else {
            observedAudio = time
        }
        if let cutoff, time >= cutoff { return }
        if let pressedAt, time < pressedAt { return }

        if isVideo {
            guard lastVideoTime.map({ time > $0 }) ?? true,
                  let ready = normalizer.normalize(sample, residualRotationDegrees: residualRotationDegrees) else { return }

            // Keep the source timeline continuous across camera flips so microphone audio
            // and overlaid music never jump or lose words during a lens handoff. The last
            // pre-flip video frame holds cleanly until the incoming camera delivers its first frame.
            let isContinuousFrame = lastVideoEnd.map { (time - $0).seconds <= 0.08 } ?? true
            if sessionStart == nil {
                writer.startSession(atSourceTime: time)
                sessionStart = time
            }
            guard try video.append(ready) else { return }
            // Keep just the last accepted portrait buffer, without rendering on the sample queue.
            lastFrame = ready.imageBuffer
            switchingLens = false

            if isContinuousFrame, let previous = lastVideoTime {
                let delta = time - previous
                if delta.isNumeric, delta.seconds >= 0.008, delta.seconds <= 0.07 {
                    observedFrameDuration = delta
                }
            }
            lastVideoTime = time
            let duration = sample.duration
            let frameDuration = duration.isNumeric && duration > .zero && duration.seconds < 0.1
                ? duration : observedFrameDuration
            lastVideoEnd = time + frameDuration
        } else if audio != nil {
            // Buffer continuous microphone audio across stabilization delay and mid-recording
            // camera flips so no audio packets are dropped while waiting for the next lens.
            pendingAudio.append(sample)
            while pendingAudio.count > Self.maximumPendingAudioBuffers ||
                    (sessionStart == nil && pendingAudio.first.map({ (time - $0.presentationTimeStamp).seconds > 2.0 }) == true) {
                pendingAudio.removeFirst()
            }
        }
        try flushAudio()
    }

    private func flushAudio() throws {
        guard let audio, let sessionStart, let lastVideoEnd else { return }
        // The writer trims to the exact release time. Keep feeding the microphone
        // while the camera has no frames instead of waiting for the replacement lens.
        let endBound = switchingLens ? (cutoff ?? sessionStart + Self.maximumDuration) : min(cutoff ?? lastVideoEnd, lastVideoEnd)
        while let sample = pendingAudio.first, sample.presentationTimeStamp < endBound {
            pendingAudio.removeFirst()
            let time = sample.presentationTimeStamp
            guard time >= sessionStart else { continue }
            guard lastAudioTime.map({ time > $0 }) ?? true else { continue }
            if try audio.append(sample) { lastAudioTime = time }
        }
    }

    /// Snapshot of the continuous recorded timeline mapped back to elapsed recording time.
    var recordedSegments: [RecordedTimelineSegment] {
        guard let sessionStart, let lastVideoEnd else { return [] }
        let clampedEnd = min(cutoff ?? lastVideoEnd, lastVideoEnd)
        guard clampedEnd > sessionStart else { return [] }
        return [
            RecordedTimelineSegment(
                outputStart: .zero,
                sourceOffset: .zero,
                duration: clampedEnd - sessionStart
            ),
        ]
    }

    @discardableResult
    func cancel() -> Task<Void, Never> {
        lastFrame = nil
        normalizer.invalidate()
        let picture = video.cancel()
        let sound = audio?.cancel()
        nonisolated(unsafe) let writer = self.writer
        return Self.cancelWriting(after: [picture] + (sound.map { [$0] } ?? [])) {
            if writer.status == .writing { writer.cancelWriting() }
        }
    }

    /// AVAssetWriter must not cancel while an input is still appending. Cancelled
    /// consumers stop before their next sample, so wait for any append in flight.
    static func cancelWriting(after consumers: [Task<Void, Error>],
                              _ cancelWriting: @escaping @Sendable () -> Void) -> Task<Void, Never> {
        Task {
            for consumer in consumers {
                consumer.cancel()
                _ = await consumer.result
            }
            cancelWriting()
        }
    }

    func finish(_ completion: @escaping @Sendable (Result<URL, Error>) -> Void) {
        finishMovie { result in
            completion(result.map(\.url))
        }
    }

    func finishMovie(_ completion: @escaping @Sendable (Result<RecordedMovie, Error>) -> Void) {
        normalizer.invalidate()
        // On release during a switch, extend the last picture to finger-up. Otherwise
        // the movie export would trim valid speech back to the last pre-switch frame.
        if released, switchingLens, let lastFrame, let lastVideoEnd, let cutoff, cutoff > lastVideoEnd {
            do {
                // Some encoders infer the last sample's duration from the frame rate.
                // Timestamp it at the final frame interval so the picture covers the audio.
                let start = max(lastVideoEnd, cutoff - observedFrameDuration)
                let timing = CMSampleTimingInfo(duration: cutoff - start,
                                                presentationTimeStamp: start, decodeTimeStamp: .invalid)
                let held = try CMSampleBuffer(imageBuffer: lastFrame, dataReady: true,
                                              formatDescription: CMVideoFormatDescription(imageBuffer: lastFrame),
                                              sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
                try video.append(held)
                self.lastVideoEnd = cutoff
                try flushAudio()
            } catch {
                let cancelled = cancel()
                Task {
                    await cancelled.value
                    completion(.failure(error))
                }
                return
            }
        }
        guard let lastVideoEnd, let sessionStart else {
            let cancelled = cancel()
            Task {
                await cancelled.value
                completion(.failure(RecordingError.noFrames))
            }
            return
        }
        let end = min(cutoff ?? lastVideoEnd, lastVideoEnd)
        guard end > sessionStart else {
            let cancelled = cancel()
            Task {
                await cancelled.value
                completion(.failure(RecordingError.noFrames))
            }
            return
        }
        if let onLastFrame, let buffer = lastFrame {
            let frame = CIImage(cvPixelBuffer: buffer)
            lastFrame = nil
            Task { @MainActor in onLastFrame(frame) }
        }
        let finalSegments = recordedSegments
        // Keep the writer's actual mode even if the call ends before export. A microphone that
        // delivered nothing leaves a silent video, which the camera reports instead of discarding it.
        let audioMode: RecordedMovie.AudioMode = lastAudioTime == nil ? .videoOnly : .microphone
        let includesWatermark = self.includesWatermark
        // Never let microphone packets or the music mix extend the final image.
        let picture = video.finish()
        let sound = audio?.finish()
        nonisolated(unsafe) let writer = self.writer
        Task {
            do {
                try await picture.value
                try await sound?.value
                writer.endSession(atSourceTime: end)
                await writer.finishWriting()
                guard writer.status == .completed else { throw writer.error ?? RecordingError.writeFailed }
                completion(.success(RecordedMovie(url: writer.outputURL, segments: finalSegments, audioMode: audioMode,
                                                  includesWatermark: includesWatermark)))
            } catch {
                await Self.cancelWriting(after: [picture] + (sound.map { [$0] } ?? [])) {
                    if writer.status == .writing { writer.cancelWriting() }
                }.value
                completion(.failure(error))
            }
        }
    }
}
