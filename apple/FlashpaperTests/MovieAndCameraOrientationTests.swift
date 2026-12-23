// MovieAndCameraOrientationTests.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import CloudKit
import Contacts
import ContactsUI
import CoreHaptics
import CoreImage
import CoreLocation
import CryptoKit
import Foundation
import ImageIO
import MapKit
import MediaPlayer
import Metal
import PencilKit
import Synchronization
import Testing
import UIKit
@testable import Flashpaper

@Suite("Movie recording across camera changes", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct MovieRecordingTests {
    @Test("HEVC delivery budget preserves 1080p, frame rate and lower camera bitrates")
    func videoDeliveryBudget() throws {
        func settings(codec: AVVideoCodecType = .hevc, rate: Int = 7_651_584, fps: Int = 30) -> [String: Any] {
            CameraOrientationPolicy.portraitVideoSettings(from: [
                AVVideoCodecKey: codec, AVVideoWidthKey: 1920, AVVideoHeightKey: 1080,
                AVVideoCompressionPropertiesKey: [
                    AVVideoAverageBitRateKey: rate, AVVideoExpectedSourceFrameRateKey: fps,
                    AVVideoMaxKeyFrameIntervalKey: 30,
                ],
            ])
        }
        let adjusted = settings()
        let properties = try #require(adjusted[AVVideoCompressionPropertiesKey] as? [String: Int])
        #expect(adjusted[AVVideoWidthKey] as? Int == 1080)
        #expect(adjusted[AVVideoHeightKey] as? Int == 1920)
        #expect(properties[AVVideoAverageBitRateKey] == 5_000_000)
        #expect(properties[AVVideoExpectedSourceFrameRateKey] == 30)
        #expect(properties[AVVideoMaxKeyFrameIntervalKey] == 30)
        for (raw, expected) in [(settings(rate: 3_000_000), 3_000_000), (settings(fps: 60), 7_651_584),
                                (settings(codec: .h264), 7_651_584)] {
            let original = try #require(raw[AVVideoCompressionPropertiesKey] as? [String: Int])
            #expect(original[AVVideoAverageBitRateKey] == expected)
        }
    }

    // Capture supplies per-channel VBR settings on the iPhone Air and 17 Pro.
    private var deviceAudioSettings: [String: Any] {
        [
            AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: 1,
            AVEncoderBitRateStrategyKey: AVAudioBitRateStrategy_Variable,
            AVEncoderAudioQualityForVBRKey: 91, AVEncoderBitRatePerChannelKey: 96_000,
        ]
    }

    @Test("AAC uses exactly one bitrate key, preserving the device's VBR configuration")
    func musicEncoderSettings() {
        let adjusted = RecordingAudioSettings.highFidelityAudioSettings(from: deviceAudioSettings)
        #expect(adjusted[AVEncoderBitRateKey] == nil)
        #expect(adjusted[AVEncoderBitRatePerChannelKey] as? Int == 128_000)
        #expect(adjusted[AVEncoderBitRateStrategyKey] as? String == AVAudioBitRateStrategy_Variable)
        #expect(adjusted[AVEncoderAudioQualityForVBRKey] as? Int == 91)
        let pcm = RecordingAudioSettings.highFidelityAudioSettings(from: [AVFormatIDKey: kAudioFormatLinearPCM])
        #expect(pcm[AVEncoderBitRateKey] == nil)
    }

    @Test("The sent movie starts at touch-down and drains stabilized frames only through release")
    func pressToRelease() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let start = CMTime(value: 900, timescale: 30)
        func time(_ index: Int) -> CMTime { start + CMTime(value: Int64(index), timescale: 30) }
        let pressed = CapturePreroll(pressedAt: start)
        #if targetEnvironment(simulator)
        let codec = AVVideoCodecType.h264
        #else
        let codec = AVVideoCodecType.hevc
        #endif
        let lastFrame = Mutex<CIImage?>(nil)
        let movie = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: codec, AVVideoWidthKey: 1080, AVVideoHeightKey: 1920],
            audioSettings: deviceAudioSettings, metadata: [],
            onLastFrame: { frame in lastFrame.withLock { $0 = frame } }
        )
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)
        // Reuse one camera surface. Each frame has a distinct luminance to detect stale pixels.
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 1080, 1920, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                         cameraPixelAttributes, &storage) == kCVReturnSuccess)
        let shared = try #require(storage)
        for tick in -2 ... 30 {
            let index = tick - 3 // Video stabilization lags the microphone by 100 ms.
            if tick == 11 { try pressed.drain(into: movie) }
            if tick == 26 {
                movie.release(at: time(26))
                #expect(!movie.hasReachedRelease)
            }
            let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: time(tick))
            var fresh: CVPixelBuffer?
            if tick >= 11 {
                try #require(CVPixelBufferCreate(nil, 1080, 1920, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                                 cameraPixelAttributes, &fresh) == kCVReturnSuccess)
            }
            let pixels = fresh ?? shared
            CVPixelBufferLockBaseAddress(pixels, [])
            for plane in 0 ..< 2 {
                let bytes = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane)
                memset(CVPixelBufferGetBaseAddressOfPlane(pixels, plane), plane == 0 ? Int32(48 + index * 6) : 128, bytes)
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: time(index), decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                           formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            if tick < 11 {
                pressed.capture(sound, isVideo: false, rotation: 0)
                pressed.capture(frame, isVideo: true, rotation: 0)
            } else {
                try movie.append(sound, isVideo: false)
                try movie.append(frame, isVideo: true)
                try await Task.sleep(for: .milliseconds(33))
            }
        }
        #expect(movie.hasReachedRelease)
        let written = try await withCheckedThrowingContinuation { continuation in
            movie.finish { continuation.resume(with: $0) }
        }
        let ready = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: written), watermark: nil, metadata: [], music: nil)
        let asset = AVURLAsset(url: ready)
        let duration = try await asset.load(.duration)
        #expect(abs(duration.seconds - 26.0 / 30) < 0.01)
        let tracks = try await asset.loadTracks(withMediaType: .video)
        let track = try #require(tracks.first)
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
        ])
        let provider = reader.outputProvider(for: output)
        try reader.start()
        var values = [Int]()
        while let frame = try await provider.next() {
            let luma = try frame.withUnsafeSampleBuffer { sample -> Int in
                let pixels = try #require(sample.imageBuffer)
                CVPixelBufferLockBaseAddress(pixels, .readOnly)
                defer { CVPixelBufferUnlockBaseAddress(pixels, .readOnly) }
                let base = try #require(CVPixelBufferGetBaseAddressOfPlane(pixels, 0))
                return Int(base.load(as: UInt8.self))
            }
            values.append(luma)
        }
        #expect(values.count == 26)
        #expect(zip(values, values.dropFirst()).allSatisfy { $0 < $1 })
        #expect(abs((values.first ?? 0) - 48) <= 4)
        #expect(abs((values.last ?? 0) - 198) <= 4)
        // The flight uses frame 25, including the stabilizer drain but excluding frames after release.
        let still = try #require(lastFrame.withLock { $0 })
        let thumbnail = await CaptureStill.video(still).thumbnail()
        #expect(thumbnail?.size == CGSize(width: 504, height: 896))
        let buffer = try #require(still.pixelBuffer)
        CVPixelBufferLockBaseAddress(buffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let base = try #require(CVPixelBufferGetBaseAddressOfPlane(buffer, 0))
        #expect(base.load(as: UInt8.self) == 198)
    }

    @Test("A lens switch keeps continuous audio without jumping, and release during a flip trims cleanly",
          arguments: [true, false])
    func lensGap(releaseDuringGap: Bool) async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let music = MusicMetadataSnapshot(coverArtData: nil, title: "Song", artist: "Artist", songId: "12345")
        let metadata = [AVMetadataItem].movieMetadata(group: "Group", author: "A", address: nil, location: nil,
                                                      date: Date(), music: music)
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: deviceAudioSettings,
            metadata: metadata
        )
        let frames = releaseDuringGap ? 12 : 24
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48000, channels: 1,
                                             interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)
        for index in 0 ..< frames {
            let timestamp = CMTime(value: Int64(index), timescale: 30)
            if index == 8 { recorder.beginLensSwitch() }
            if !(8 ..< 15).contains(index) {
                var storage: CVPixelBuffer?
                // Exercise the recorder's fallback for buffers without IOSurface backing.
                let status = CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA, nil, &storage)
                try #require(status == kCVReturnSuccess)
                let pixels = try #require(storage)
                CVPixelBufferLockBaseAddress(pixels, [])
                if let base = CVPixelBufferGetBaseAddress(pixels) {
                    memset(base, index < 8 ? 0 : 255, CVPixelBufferGetBytesPerRow(pixels) * CVPixelBufferGetHeight(pixels))
                }
                CVPixelBufferUnlockBaseAddress(pixels, [])
                let format = try CMVideoFormatDescription(imageBuffer: pixels)
                let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                                presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
                let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true, formatDescription: format,
                                               sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
                try recorder.append(frame, isVideo: true)
                if index == 15 { try recorder.append(frame, isVideo: true) }
            }

            let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: timestamp)
            try recorder.append(sound, isVideo: false)
            try await Task.sleep(for: .milliseconds(8))
        }
        recorder.release(at: CMTime(value: Int64(frames), timescale: 30))
        let writtenURL = try await withCheckedThrowingContinuation { continuation in
            recorder.finish { continuation.resume(with: $0) }
        }
        let asset = AVURLAsset(url: writtenURL)
        let videos = try await asset.loadTracks(withMediaType: .video)
        let audios = try await asset.loadTracks(withMediaType: .audio)
        #expect(videos.count == 1)
        #expect(audios.count == 1)
        let videoRange = try await #require(videos.first).load(.timeRange)
        let audioRange = try await #require(audios.first).load(.timeRange)
        // All microphone packets up to finger-up survive, even without a new camera frame.
        let expected = Double(frames) / 30
        let duration = try await asset.load(.duration)
        #expect(abs(duration.seconds - expected) < 0.02)
        #expect(abs(videoRange.duration.seconds - expected) < 0.02, "Video ends at \(videoRange.end.seconds)s")
        #expect(abs(audioRange.duration.seconds - expected) < 0.04)
        let rms = try #require(await MusicMixDucking.measureMicrophoneRMS(in: asset, track: audios[0], timeRange: audioRange))
        #expect(rms.count >= frames * 2 / 3 - 1)
        #expect(rms.dropLast().allSatisfy { $0 > 0.05 }, "A silent 50 ms window appeared in the recorded tone")
        let parsed = try await asset.load(.metadata).loadPlaybackMetadata()
        #expect(parsed.group == "Group")
        #expect(parsed.title == "Song")
        #expect(parsed.artist == "Artist")
        #expect(parsed.songId == "12345")
        let unavailable = MusicClip(url: url.appendingPathExtension("missing"), start: 0)
        let fallback = try await VideoWatermarkCompositor.prepare(asset, watermark: nil, metadata: metadata, music: unavailable)
        #expect(fallback == url)
        let levels = try await audioLevels(in: AVURLAsset(url: fallback))
        #expect(levels.microphone > 4_000)
        #expect(levels.music < 500)
    }

    @Test("Releasing before the first video frame fails without sending an empty movie")
    func noFrames() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: nil, metadata: []
        )
        let result = await withCheckedContinuation { continuation in
            recorder.finish { continuation.resume(returning: $0) }
        }
        if case .success = result { Issue.record("An empty recording should fail") }
    }

    @Test("Recording startup bounds preroll and pre-video audio even with repeated timestamps")
    func boundedStartupBuffers() async throws {
        let preroll = CapturePreroll(pressedAt: .zero)
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                         cameraPixelAttributes, &storage) == kCVReturnSuccess)
        let pixels = try #require(storage)
        CVPixelBufferLockBaseAddress(pixels, [])
        for plane in 0..<2 {
            let count = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane)
            memset(CVPixelBufferGetBaseAddressOfPlane(pixels, plane), plane == 0 ? 48 : 128, count)
        }
        CVPixelBufferUnlockBaseAddress(pixels, [])
        let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                        presentationTimeStamp: .zero, decodeTimeStamp: .invalid)
        let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                       formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                       sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
        #expect(frame.dataReadiness == .ready)
        let normalizer = VideoFrameNormalizer(targetWidth: 180, targetHeight: 320)
        #expect(normalizer.normalize(frame, copyPixels: true) != nil)
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000,
                                             channels: 1, interleaved: true))
        let sound = try makeAudioSampleBuffer(samples: [Int16](repeating: 1, count: 1), format: pcm, timestamp: .zero)
        for _ in 0..<80 { preroll.capture(frame, isVideo: true, rotation: 0) }
        for _ in 0..<300 { preroll.capture(sound, isVideo: false, rotation: 0) }
        #expect(preroll.bufferedCounts.video == 60)
        #expect(preroll.bufferedCounts.total == 240)

        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorder = try MovieRecording(url: url,
                                          videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264,
                                                          AVVideoWidthKey: 180, AVVideoHeightKey: 320],
                                          audioSettings: deviceAudioSettings, metadata: [])
        for _ in 0..<300 { try recorder.append(sound, isVideo: false) }
        #expect(recorder.pendingAudioCount == 256)
        await recorder.cancel().value
    }

    /// Records `frames` pictures at 30 fps with microphone samples only in `sound`.
    private func recordMovie(to url: URL, frames: Int, sound: Range<Int>) async throws -> RecordedMovie {
        let movie = try MovieRecording(url: url,
                                       videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264,
                                                       AVVideoWidthKey: 180, AVVideoHeightKey: 320],
                                       audioSettings: deviceAudioSettings, metadata: [])
        movie.begin(at: .zero)
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 440, count: 1600)
        for index in 0 ..< frames {
            let time = CMTime(value: Int64(index), timescale: 30)
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA,
                                             cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: time, decodeTimeStamp: .invalid)
            try movie.append(CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                            formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                            sampleTiming: timing, makeDataReadyHandler: { _ in noErr }), isVideo: true)
            if sound.contains(index) {
                try movie.append(makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: time), isVideo: false)
            }
            try await Task.sleep(for: .milliseconds(5))
        }
        return try await withCheckedThrowingContinuation { continuation in
            movie.finishMovie { continuation.resume(with: $0) }
        }
    }

    @Test("A microphone that delivers nothing leaves a sendable silent video instead of losing the recording")
    func silentMicrophoneKeepsVideo() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorded = try await recordMovie(to: url, frames: 30, sound: 0 ..< 0)
        #expect(recorded.audioMode == .videoOnly)
        let watermark = makeSolidImage(size: CGSize(width: 180, height: 16), color: .white)
        for image in [nil, watermark] {
            let ready = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: recorded.url), watermark: image, metadata: [],
                                                                   music: nil, audioMode: recorded.audioMode)
            defer { if ready != url { try? FileManager.default.removeItem(at: ready) } }
            #expect(abs(try await AVURLAsset(url: ready).load(.duration).seconds - 1) < 0.05)
        }
        #expect(try await PlayerLooper.buildSeamlessLoopComposition(from: AVURLAsset(url: url)) != nil)
    }

    @Test("A microphone that starts late or stops early never cuts the picture short", arguments: [30 ..< 45, 0 ..< 10])
    func partialMicrophoneKeepsFullPicture(sound: Range<Int>) async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorded = try await recordMovie(to: url, frames: 45, sound: sound)
        #expect(recorded.audioMode == .microphone)
        let watermark = makeSolidImage(size: CGSize(width: 180, height: 16), color: .white)
        let ready = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: recorded.url), watermark: watermark,
                                                               metadata: [], music: nil)
        defer { try? FileManager.default.removeItem(at: ready) }
        let asset = AVURLAsset(url: ready)
        #expect(abs(try await asset.load(.duration).seconds - 1.5) < 0.06)

        // The loop keeps the sound at its original offset from the picture in every repetition.
        let loop = try #require(try await PlayerLooper.buildSeamlessLoopComposition(from: asset))
        #expect(abs(loop.singleLoopRange.duration.seconds - 1.5) < 0.06)
        let audio = try #require(loop.composition.tracks(withMediaType: .audio).first)
        let starts = audio.segments.filter { !$0.isEmpty }.map(\.timeMapping.target.start.seconds)
        try #require(starts.count >= 2)
        for repetition in 0 ..< 2 {
            let expected = Double(sound.lowerBound) / 30 + Double(repetition) * loop.singleLoopRange.duration.seconds
            #expect(abs(starts[repetition] - expected) < 0.08)
        }
    }

    @Test("A refused graphics renderer falls back, and a frame that can't be drawn is skipped instead of ending the recording")
    func watermarkSurvivesRenderingFailures() async throws {
        let size = CGSize(width: 64, height: 64)
        let red = try #require(makeSolidImage(size: size, color: .red).cgImage)
        let software = CIContext(options: [.useSoftwareRenderer: true])
        var refused = 0, drawn = 0
        let fallback = try #require(FrameWatermark(red, size: size, renderers: [
            { _, _, _ in refused += 1; throw RecordingError.unavailable },
            { image, bounds, destination in
                drawn += 1
                _ = try software.startTask(toRender: image, from: bounds, to: destination, at: .zero).waitUntilCompleted()
            },
        ]))
        func frame(_ index: Int) throws -> CMSampleBuffer {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, 64, 64, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: CMTime(value: Int64(index), timescale: 30), decodeTimeStamp: .invalid)
            return try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                      formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                      sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
        }
        for index in 0 ..< 3 {
            let output = try #require(try fallback.apply(to: frame(index)).imageBuffer)
            CVPixelBufferLockBaseAddress(output, .readOnly)
            let bytes = try #require(CVPixelBufferGetBaseAddress(output)).assumingMemoryBound(to: UInt8.self)
            #expect(bytes[2] > 200 && bytes[0] < 60, "The edit is missing from the frame")
            CVPixelBufferUnlockBaseAddress(output, .readOnly)
        }
        #expect(refused == 1 && drawn == 3)

        var attempt = 0
        let flaky = try #require(FrameWatermark(red, size: size, renderers: [{ image, bounds, destination in
            attempt += 1
            if attempt == 2 { throw RecordingError.unavailable }
            _ = try software.startTask(toRender: image, from: bounds, to: destination, at: .zero).waitUntilCompleted()
        }]))
        let receiver = CountingSampleReceiver()
        let track = MovieTrack(receiver, capacity: 8, watermark: flaky)
        for index in 0 ..< 4 { try track.append(frame(index)) }
        try await track.finish().value
        #expect(receiver.count == 3)
    }

    @Test("A stalled encoder skips samples instead of ending the recording")
    func fullEncoderQueueSkipsSample() async throws {
        let receiver = GatedSampleReceiver()
        let track = MovieTrack(receiver, capacity: 2)
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 32, 32, kCVPixelFormatType_32BGRA, nil, &storage) == kCVReturnSuccess)
        let pixels = try #require(storage)
        var accepted = [Bool]()
        for index in 0 ..< 8 {
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: CMTime(value: Int64(index), timescale: 30),
                                            decodeTimeStamp: .invalid)
            accepted.append(try track.append(CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                                            formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                                            sampleTiming: timing, makeDataReadyHandler: { _ in noErr })))
        }
        #expect(accepted.first == true && accepted.last == false)
        // Releasing before the consumer reaches the receiver would leave it suspended forever.
        var started = receiver.started.makeAsyncIterator()
        _ = await started.next()
        let cancelled = track.cancel()
        receiver.release()
        _ = await cancelled.result
        #expect(throws: RecordingError.writeFailed) {
            let timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: .zero, decodeTimeStamp: .invalid)
            try track.append(CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                            formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                            sampleTiming: timing, makeDataReadyHandler: { _ in noErr }))
        }
    }

    @Test("Writer cancellation drains active consumers before temporary capture cleanup")
    func coordinatedWriterCancellation() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorder = try MovieRecording(url: url,
                                          videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264,
                                                          AVVideoWidthKey: 180, AVVideoHeightKey: 320],
                                          audioSettings: nil, metadata: [])
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA,
                                         cameraPixelAttributes, &storage) == kCVReturnSuccess)
        let pixels = try #require(storage)
        for index in 0..<12 {
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: CMTime(value: Int64(index), timescale: 30),
                                            decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                           formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            try recorder.append(frame, isVideo: true)
        }
        await recorder.cancel().value
        #expect(!FileManager.default.fileExists(atPath: url.path))
        try await Task.sleep(for: .milliseconds(50))
        #expect(!FileManager.default.fileExists(atPath: url.path))
    }

    @Test("The writer cancels only after an in-flight append returns, and no append starts after cancel")
    func writerCancelWaitsForInFlightAppend() async throws {
        let receiver = GatedSampleReceiver()
        let track = MovieTrack(receiver, capacity: 8)
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 32, 32, kCVPixelFormatType_32BGRA, nil, &storage) == kCVReturnSuccess)
        let pixels = try #require(storage)
        for index in 0..<3 {
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: CMTime(value: Int64(index), timescale: 30),
                                            decodeTimeStamp: .invalid)
            try track.append(CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                            formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                            sampleTiming: timing, makeDataReadyHandler: { _ in noErr }))
        }
        // The first append is suspended inside the receiver when cancellation starts.
        var started = receiver.started.makeAsyncIterator()
        _ = await started.next()
        let cancelled = MovieRecording.cancelWriting(after: [track.cancel()]) {
            receiver.record("cancelWriting")
        }
        try await Task.sleep(for: .milliseconds(100))
        #expect(receiver.events == ["append"])
        receiver.release()
        await cancelled.value
        #expect(receiver.events == ["append", "appended", "finish", "cancelWriting"])
    }

    @Test("Full CapturePreroll video burst drains synchronously into MovieRecording without dropping frames (F199)")
    func fullPrerollVideoBurstDrainsWithoutOverflow() async throws {
        #expect(MovieRecording.videoTrackCapacity > CapturePreroll.maxVideoFrames)
        let preroll = CapturePreroll(pressedAt: .zero)
        var storage: CVPixelBuffer?
        try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                         cameraPixelAttributes, &storage) == kCVReturnSuccess)
        let pixels = try #require(storage)
        CVPixelBufferLockBaseAddress(pixels, [])
        for plane in 0 ..< 2 {
            let count = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane)
            memset(CVPixelBufferGetBaseAddressOfPlane(pixels, plane), plane == 0 ? 96 : 128, count)
        }
        CVPixelBufferUnlockBaseAddress(pixels, [])
        let desc = try CMVideoFormatDescription(imageBuffer: pixels)

        // Buffer all 60 video frames within the 1.25s preroll window (60fps -> 1.0s).
        for index in 0 ..< CapturePreroll.maxVideoFrames {
            let timing = CMSampleTimingInfo(
                duration: CMTime(value: 1, timescale: 60),
                presentationTimeStamp: CMTime(value: Int64(index), timescale: 60),
                decodeTimeStamp: .invalid
            )
            let frame = try CMSampleBuffer(
                imageBuffer: pixels,
                dataReady: true,
                formatDescription: desc,
                sampleTiming: timing,
                makeDataReadyHandler: { _ in noErr }
            )
            preroll.capture(frame, isVideo: true, rotation: 0)
        }
        #expect(preroll.bufferedCounts.video == CapturePreroll.maxVideoFrames)

        let url = URL.temporaryDirectory.appendingPathComponent("preroll-burst-\(UUID().uuidString).mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: nil,
            metadata: []
        )
        // Synchronous drain of all 60 frames must not overflow MovieTrack's AsyncStream buffer.
        try preroll.drain(into: recorder)
        let result = await withCheckedContinuation { continuation in
            recorder.finish { continuation.resume(returning: $0) }
        }
        let outputURL = try result.get()
        let asset = AVURLAsset(url: outputURL)
        #expect(try await asset.load(.isPlayable))
        let duration = try await asset.load(.duration)
        #expect(duration.seconds > 0.8)
    }

    @Test("VideoWatermarkCompositor.addWatermark exports [aligned.start, aligned.end] when audio starts late (F105)")
    func watermarkedVideoExportsNonZeroAlignedStartRange() async throws {
        let inputURL = URL.temporaryDirectory.appendingPathComponent("delayed-audio-\(UUID().uuidString).mov")
        defer { try? FileManager.default.removeItem(at: inputURL) }

        let recorder = try MovieRecording(
            url: inputURL,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: deviceAudioSettings,
            metadata: []
        )
        recorder.begin(at: .zero)

        // Video covers [0.0s, 0.53s] (16 frames at 30fps): first 9 frames dark (Y=32), remaining bright (Y=220).
        // Audio starts late at 0.30s (so aligned ≈ [0.28s, 0.53s], aligned.start > aligned.duration!).
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 440, count: 1600)
        for index in 0 ..< 16 {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                             cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            CVPixelBufferLockBaseAddress(pixels, [])
            let yBytes = CVPixelBufferGetBytesPerRowOfPlane(pixels, 0) * CVPixelBufferGetHeightOfPlane(pixels, 0)
            let uvBytes = CVPixelBufferGetBytesPerRowOfPlane(pixels, 1) * CVPixelBufferGetHeightOfPlane(pixels, 1)
            memset(CVPixelBufferGetBaseAddressOfPlane(pixels, 0), index < 9 ? 32 : 220, yBytes)
            memset(CVPixelBufferGetBaseAddressOfPlane(pixels, 1), 128, uvBytes)
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let pts = CMTime(value: Int64(index), timescale: 30)
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: pts, decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(
                imageBuffer: pixels, dataReady: true,
                formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                sampleTiming: timing, makeDataReadyHandler: { _ in noErr }
            )
            try recorder.append(frame, isVideo: true)
            if index >= 9 {
                let audioSample = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: pts)
                try recorder.append(audioSample, isVideo: false)
            }
        }
        let recordedResult = await withCheckedContinuation { continuation in
            recorder.finishMovie { continuation.resume(returning: $0) }
        }
        let recorded = try recordedResult.get()
        let inputAsset = AVURLAsset(url: recorded.url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let aligned = try await MovieTimelineAlignment.alignedTimeRange(for: inputAsset)
        try #require(aligned.isValid && aligned.start.seconds >= 0.25 && aligned.start > aligned.duration)

        let transparentFormat = UIGraphicsImageRendererFormat()
        transparentFormat.scale = 1.0
        transparentFormat.opaque = false
        let watermark = UIGraphicsImageRenderer(size: CGSize(width: 180, height: 320), format: transparentFormat).image { _ in }
        let exportedURL = try await VideoWatermarkCompositor.addWatermark(
            to: inputAsset,
            image: watermark,
            metadata: []
        )
        defer { try? FileManager.default.removeItem(at: exportedURL) }

        let exportedAsset = AVURLAsset(url: exportedURL, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        try await OutgoingMovie.requireAudio(exportedAsset)
        let exportedTracks = try await exportedAsset.loadTracks(withMediaType: .video)
        let exportedVideo = try #require(exportedTracks.first)
        let exportedDuration = try await exportedVideo.load(.timeRange).duration.seconds
        #expect(abs(exportedDuration - aligned.duration.seconds) < 0.08)

        // First frame of exported movie must come from the aligned bright post-0.27s region, not the dark prefix.
        let generator = AVAssetImageGenerator(asset: exportedAsset)
        generator.appliesPreferredTrackTransform = true
        let firstFrame = try await generator.image(at: .zero).image
        let ctx = try #require(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                         space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0))
        ctx.draw(firstFrame, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        let luma = try #require(ctx.data?.assumingMemoryBound(to: UInt8.self))[0]
        #expect(luma > 160)
    }

    @Test("CameraOrientationPolicy normalizes iOS 26 preview angles for every sensor mounting (F103)")
    func portraitAngleFromPreviewAcrossOrientationsAndSensors() {
        // Standard landscape-mounted back camera (native portrait = 90°):
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 90, interfaceOrientation: .portrait, position: .back) == 90)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 270, interfaceOrientation: .portraitUpsideDown, position: .back) == 90)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 0, interfaceOrientation: .landscapeRight, position: .back) == 90)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 180, interfaceOrientation: .landscapeLeft, position: .back) == 90)

        // Standard landscape-mounted front camera (native portrait = 90°):
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 90, interfaceOrientation: .portrait, position: .front) == 90)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 270, interfaceOrientation: .portraitUpsideDown, position: .front) == 90)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 180, interfaceOrientation: .landscapeRight, position: .front) == 90)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 0, interfaceOrientation: .landscapeLeft, position: .front) == 90)

        // Landscape-mounted iPad front camera (native portrait = 270°, upright at landscapeRight = 0°):
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 270, interfaceOrientation: .portrait, position: .front) == 270)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 90, interfaceOrientation: .portraitUpsideDown, position: .front) == 270)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 0, interfaceOrientation: .landscapeRight, position: .front) == 270)
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 180, interfaceOrientation: .landscapeLeft, position: .front) == 270)

        // Upright front camera (iPhone 17 and iPhone Air, native portrait = 0°):
        #expect(CameraOrientationPolicy.portraitAngle(fromPreviewAngle: 0, interfaceOrientation: .portrait, position: .front) == 0)
    }

    @Test("CameraSessionController clamps maxPhotoDimensions across lens changes and guards inactive capturePhoto (F104)")
    @MainActor
    func clampedPhotoDimensionsAndInactiveCaptureGuard() {
        let highRes = CMVideoDimensions(width: 4032, height: 3024)
        let frontMax = CMVideoDimensions(width: 3088, height: 2316)
        let hd = CMVideoDimensions(width: 1920, height: 1080)

        // Switching from high-res back to lower-res front clamps within formatSupported.
        let clampedFront = CameraSessionController.clampedPhotoDimensions(
            outputMax: highRes,
            formatSupported: [hd, frontMax]
        )
        #expect(clampedFront.width == frontMax.width && clampedFront.height == frontMax.height)

        // When outputMax is lower than largest supported format, clamps <= outputMax.
        let clampedOutput = CameraSessionController.clampedPhotoDimensions(
            outputMax: hd,
            formatSupported: [hd, highRes]
        )
        #expect(clampedOutput.width == hd.width && clampedOutput.height == hd.height)

        // Unbootstrapped controller rejects capturePhoto synchronously without calling onAccepted.
        let controller = CameraSessionController()
        final class DummyDelegate: NSObject, AVCapturePhotoCaptureDelegate {}
        let delegate = DummyDelegate()
        let acceptedCalled = Mutex<Bool>(false)
        let submitted = controller.capturePhoto(
            delegate: delegate,
            onAccepted: { _ in acceptedCalled.withLock { $0 = true } },
            onUnavailable: {}
        )
        #expect(!submitted)
        #expect(!acceptedCalled.withLock { $0 })
    }
}

private nonisolated final class FakeZoomDevice: ZoomableCaptureDevice, @unchecked Sendable {
    private let state: Mutex<(factor: CGFloat, profile: CameraZoomProfile)>

    init(profile: CameraZoomProfile) {
        state = Mutex((factor: profile.defaultZoomFactor, profile: profile))
    }

    var videoZoomFactor: CGFloat { state.withLock { $0.factor } }
    var profile: CameraZoomProfile {
        get { state.withLock { $0.profile } }
        set { state.withLock { $0.profile = newValue } }
    }
    var zoomProfile: CameraZoomProfile { profile }

    func setZoomFactor(_ factor: CGFloat, animated _: Bool) throws {
        state.withLock { $0.factor = factor }
    }
}

private nonisolated final class CountingSampleReceiver: MovieSampleReceiver, @unchecked Sendable {
    private let appended = Mutex(0)
    var count: Int { appended.withLock { $0 } }
    nonisolated(nonsending) func append(_: CMReadySampleBuffer<CMSampleBuffer.DynamicContent>) async throws {
        appended.withLock { $0 += 1 }
    }
    func finish() {}
}

/// Records the order of appends relative to writer cancellation. The first
/// append stays suspended until the test releases it.
private nonisolated final class GatedSampleReceiver: MovieSampleReceiver, @unchecked Sendable {
    private let log = Mutex<[String]>([])
    private let gate = Mutex<CheckedContinuation<Void, Never>?>(nil)
    private let startedPair = AsyncStream<Void>.makeStream()
    var started: AsyncStream<Void> { startedPair.stream }
    var events: [String] { log.withLock { $0 } }

    func record(_ event: String) { log.withLock { $0.append(event) } }

    nonisolated(nonsending) func append(_: CMReadySampleBuffer<CMSampleBuffer.DynamicContent>) async throws {
        record("append")
        await withCheckedContinuation { continuation in
            gate.withLock { $0 = continuation }
            startedPair.continuation.yield()
        }
        record("appended")
    }

    func finish() { record("finish") }

    func release() {
        gate.withLock { $0?.resume(); $0 = nil }
    }
}


@Suite("Camera orientation & smooth multi-lens zoom", .serialized, .simulatorExclusive, .timeLimit(.minutes(3)))
struct CameraOrientationAndZoomTests {
    #if !targetEnvironment(simulator)
    private nonisolated final class MicrophoneTiming: NSObject, AVCaptureAudioDataOutputSampleBufferDelegate, Sendable {
        // Keep only timestamps. A delayed delegate callback need not imply a gap in the audio.
        let intervals = Mutex<[(start: Double, end: Double)]>([])

        func captureOutput(_ output: AVCaptureOutput, didOutput sample: CMSampleBuffer, from connection: AVCaptureConnection) {
            let start = sample.presentationTimeStamp.seconds
            intervals.withLock { $0.append((start, start + sample.duration.seconds)) }
        }
    }

    @Test("Microphone samples span live front and back camera switches",
          .enabled(if: AVCaptureDevice.authorizationStatus(for: .video) == .authorized &&
                       AVCaptureDevice.authorizationStatus(for: .audio) == .authorized))
    @MainActor
    func microphoneClockAcrossFlips() async throws {
        let controller = CameraSessionController()
        controller.bootstrap()
        let initial = await controller.setCamera(to: .back)
        try #require(initial == .back)
        let output = try #require(controller.microphoneSession.outputs.compactMap { $0 as? AVCaptureAudioDataOutput }.first)
        let timing = MicrophoneTiming()
        output.setSampleBufferDelegate(timing, queue: DispatchQueue(label: "MicrophoneTiming"))
        controller.startRunningIfNeeded()
        defer {
            controller.stopRunning()
            output.setSampleBufferDelegate(nil, queue: nil)
        }
        for _ in 0..<100 {
            if timing.intervals.withLock({ $0.count >= 5 }) { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        try #require(controller.session.isRunning && controller.microphoneSession.isRunning)
        try #require(controller.session.synchronizationClock != nil && controller.microphoneSession.synchronizationClock != nil)
        try #require(timing.intervals.withLock { $0.count } >= 5)
        for position in [AVCaptureDevice.Position.front, .back] {
            let before = timing.intervals.withLock { $0.count }
            let actual = await controller.setCamera(to: position)
            try #require(actual == position)
            try await Task.sleep(for: .milliseconds(300))
            #expect(timing.intervals.withLock { $0.count } > before)
        }
        let samples = timing.intervals.withLock { $0 }
        let worstGap = try #require(zip(samples, samples.dropFirst()).map { abs($1.start - $0.end) }.max())
        #expect(worstGap < 0.020)
    }

    @Test("Front and rear connections use their own portrait angles after each switch",
          .enabled(if: AVCaptureDevice.authorizationStatus(for: .video) == .authorized))
    @MainActor
    func cameraConnectionCalibration() async throws {
        guard #available(iOS 27.0, *) else { return }
        let controller = CameraSessionController()
        let preview = CameraPreviewView(session: controller.session)
        controller.attachPreviewLayer(preview.previewLayer)
        // Configure the physical sensors without starting capture or recording.
        controller.bootstrap()
        let checkMicrophone = AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
        for (index, position) in [AVCaptureDevice.Position.front, .back, .front, .back].enumerated() {
            // Queue the same audio transitions used when opening and closing the inbox.
            if checkMicrophone, index == 1 { controller.detachMicrophoneForPlayback() }
            if checkMicrophone, index == 2 { controller.restoreMicrophone() }
            let actual = await controller.setCamera(to: position)
            if checkMicrophone {
                let audio = AVAudioSession.sharedInstance()
                let output = try #require(controller.microphoneSession.outputs.compactMap { $0 as? AVCaptureAudioDataOutput }.first)
                #expect(audio.allowHapticsAndSystemSoundsDuringRecording)
                #expect(audio.mode == .default)
                #expect(audio.categoryOptions.contains(.mixWithOthers))
                #expect(audio.category == .playAndRecord)
                #expect(audio.categoryOptions.contains(.defaultToSpeaker))
                if index == 1 {
                    #expect(output.connection(with: .audio) == nil)
                } else {
                    #expect(output.connection(with: .audio)?.isEnabled == true)
                }
            }
            try #require(actual == position)
            let output = try #require(controller.session.outputs.compactMap { $0 as? AVCaptureVideoDataOutput }.first)
            let video = try #require(output.connection(with: .video))
            let display = try #require(preview.previewLayer?.connection)
            let input = try #require(video.inputPorts.first?.input as? AVCaptureDeviceInput)
            let rotation = AVCaptureDevice.RotationCoordinator(device: input.device, previewLayer: nil)
            let portrait = rotation.videoRotationAngleRelative(toDeviceOrientation: .portrait)
            #expect(input.device.position == position)
            #expect(display.inputPorts.first?.input === input)
            #expect(video.videoRotationAngle == portrait)
            #expect(display.videoRotationAngle == portrait)
            #expect(video.isVideoMirrored == (position == .front))
            #expect(display.isVideoMirrored == (position == .front))
            #expect(!output.deliversPreviewSizedOutputBuffers)
            #expect(controller.session.sessionPreset == .hd1920x1080)
        }
    }
    #endif

    @MainActor @Test("Photo capture requires an enabled, active camera connection")
    func photoConnectionReadiness() {
        let controller = CameraSessionController()
        #expect(!controller.hasActivePhotoConnection)
        #expect(CameraSessionController.isPhotoConnectionReady(interrupted: false, enabled: true, active: true))
        // A configured connection that is disabled, inactive or interrupted, or none at all.
        #expect(!CameraSessionController.isPhotoConnectionReady(interrupted: false, enabled: false, active: true))
        #expect(!CameraSessionController.isPhotoConnectionReady(interrupted: false, enabled: true, active: false))
        #expect(!CameraSessionController.isPhotoConnectionReady(interrupted: true, enabled: true, active: true))
        #expect(!CameraSessionController.isPhotoConnectionReady(interrupted: false, enabled: nil, active: nil))
    }

    // The simulator has no camera, so the photo output never has a ready
    // connection. Starting a capture anyway raises inside AVFoundation.
    @MainActor @Test("The camera does not start a photo capture without a ready connection")
    func capturePhotoSkipsUnreadyConnection() {
        let previous = Current.mediaActionSubject.value
        let camera = CameraViewController()
        camera.loadViewIfNeeded()
        defer { Current.mediaActionSubject.send(previous) }
        #expect(!CameraSessionController().hasActivePhotoConnection)
        Current.mediaActionSubject.send(.capturePhoto)
        #expect(camera.photoCaptures.isEmpty)
        Current.mediaActionSubject.send(.none)
    }

    @Test("CameraOrientationPolicy normalizes angles, portrait settings, and dynamic aspect ratios")
    func orientationPolicyCalculations() {
        #expect(CameraOrientationPolicy.normalizedAngle(0) == 0)
        #expect(CameraOrientationPolicy.normalizedAngle(90) == 90)
        #expect(CameraOrientationPolicy.normalizedAngle(180) == 180)
        #expect(CameraOrientationPolicy.normalizedAngle(270) == 270)
        #expect(CameraOrientationPolicy.normalizedAngle(360) == 0)
        #expect(CameraOrientationPolicy.normalizedAngle(-90) == 270)
        #expect(CameraOrientationPolicy.normalizedAngle(450) == 90)

        // Landscape sensor (needs 90° rotation for portrait) -> pick 16:9 so rotated frame is 9:16 portrait.
        let ratios: [AVCaptureDevice.AspectRatio] = [.ratio4x3, .ratio3x4, .ratio16x9, .ratio9x16, .ratio1x1]
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 90) == .ratio16x9)
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 270) == .ratio16x9)
        // Native portrait sensor (needs 0° or 180° rotation) -> pick 9:16 directly.
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 0) == .ratio9x16)
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: ratios, portraitRotationAngle: 180) == .ratio9x16)
        #expect(CameraOrientationPolicy.preferredDynamicAspectRatio(supported: [], portraitRotationAngle: 90) == nil)

        // Portrait video settings always enforce width < height and aspect-fill scaling.
        let landscapeSettings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.hevc,
            AVVideoWidthKey: 1920,
            AVVideoHeightKey: 1080,
        ]
        let normalized = CameraOrientationPolicy.portraitVideoSettings(from: landscapeSettings)
        #expect((normalized[AVVideoWidthKey] as? Int) == 1080)
        #expect((normalized[AVVideoHeightKey] as? Int) == 1920)
        #expect((normalized[AVVideoScalingModeKey] as? String) == AVVideoScalingModeResizeAspectFill)
        for width in [1920, 1440] {
            let cropped = CameraOrientationPolicy.portraitVideoSettings(from: [
                AVVideoWidthKey: width, AVVideoHeightKey: 1920,
            ])
            #expect(cropped[AVVideoWidthKey] as? Int == 1080)
            #expect(cropped[AVVideoHeightKey] as? Int == 1920)
        }

        // Residual rotation angle accounts for connection angle lag during camera swaps.
        #expect(CameraOrientationPolicy.residualRotationAngle(expectedPortraitAngle: 90, connectionAngle: 90) == 0)
        #expect(CameraOrientationPolicy.residualRotationAngle(expectedPortraitAngle: 90, connectionAngle: 0) == 90)
        #expect(CameraOrientationPolicy.residualRotationAngle(expectedPortraitAngle: 0, connectionAngle: 90) == 270)
    }

    @Test("Leftover sideways frames are skipped, but a camera that only sends sideways frames is still recorded")
    func steadySidewaysFramesAreCropped() throws {
        func frame(_ width: Int, _ height: Int) throws -> CMSampleBuffer {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30), presentationTimeStamp: .zero, decodeTimeStamp: .invalid)
            return try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                      formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                      sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
        }
        let normalizer = VideoFrameNormalizer(targetWidth: 180, targetHeight: 320)
        for _ in 0 ..< 2 {
            for _ in 0 ..< VideoFrameNormalizer.maximumSidewaysFrames {
                #expect(normalizer.normalize(try frame(320, 180)) == nil)
            }
            // A correct frame starts the count again.
            #expect(normalizer.normalize(try frame(180, 320)) != nil)
        }
        for _ in 0 ..< VideoFrameNormalizer.maximumSidewaysFrames { _ = normalizer.normalize(try frame(320, 180)) }
        let cropped = try #require(normalizer.normalize(try frame(320, 180))?.imageBuffer)
        #expect(CVPixelBufferGetWidth(cropped) == 180 && CVPixelBufferGetHeight(cropped) == 320)
    }

    @Test("VideoFrameNormalizer rotates landscape pixels 90° clockwise into upright portrait pixels")
    func pixelAccurateClockwiseRotation() throws {
        // Create 320x180 BGRA landscape buffer: top half (y < 90) = RED, bottom half (y >= 90) = BLUE.
        var storage: CVPixelBuffer?
        let status = CVPixelBufferCreate(nil, 320, 180, kCVPixelFormatType_32BGRA, nil, &storage)
        try #require(status == kCVReturnSuccess)
        let source = try #require(storage)

        CVPixelBufferLockBaseAddress(source, [])
        let base = try #require(CVPixelBufferGetBaseAddress(source)).assumingMemoryBound(to: UInt8.self)
        let stride = CVPixelBufferGetBytesPerRow(source)
        for y in 0 ..< 180 {
            let isTop = y < 90
            for x in 0 ..< 320 {
                let offset = y * stride + x * 4
                base[offset + 0] = isTop ? 0 : 255   // B
                base[offset + 1] = 0                 // G
                base[offset + 2] = isTop ? 255 : 0   // R
                base[offset + 3] = 255               // A
            }
        }
        CVPixelBufferUnlockBaseAddress(source, [])

        let normalizer = VideoFrameNormalizer(targetWidth: 180, targetHeight: 320)
        defer { normalizer.invalidate() }

        let rotated = try #require(normalizer.normalizePixelBuffer(
            source,
            sourceWidth: 320,
            sourceHeight: 180,
            sourceFormat: kCVPixelFormatType_32BGRA,
            targetFormat: kCVPixelFormatType_32BGRA,
            rotationDegrees: 90
        ))
        #expect(CVPixelBufferGetWidth(rotated) == 180)
        #expect(CVPixelBufferGetHeight(rotated) == 320)

        // Rotating 90° CW sends old TOP half -> new RIGHT half (x > 90), old BOTTOM half -> new LEFT half (x < 90).
        CVPixelBufferLockBaseAddress(rotated, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(rotated, .readOnly) }
        let outBase = try #require(CVPixelBufferGetBaseAddress(rotated)).assumingMemoryBound(to: UInt8.self)
        let outStride = CVPixelBufferGetBytesPerRow(rotated)

        let leftPixel = 160 * outStride + 30 * 4
        let rightPixel = 160 * outStride + 150 * 4
        #expect(outBase[leftPixel + 0] > 200 && outBase[leftPixel + 2] < 50)   // Blue on left
        #expect(outBase[rightPixel + 2] > 200 && outBase[rightPixel + 0] < 50) // Red on right
    }

    // Red above blue is asymmetric under all quarter turns. The square sensor
    // has green edges outside the 9:16 crop, so stretching also fails this test.
    private func paintOrientationMarkers(_ pixels: CVPixelBuffer, angle: Int, invalid: Bool) throws {
        CVPixelBufferLockBaseAddress(pixels, [])
        defer { CVPixelBufferUnlockBaseAddress(pixels, []) }
        let base = try #require(CVPixelBufferGetBaseAddress(pixels)).assumingMemoryBound(to: UInt32.self)
        let stride = CVPixelBufferGetBytesPerRow(pixels) / 4
        let width = CVPixelBufferGetWidth(pixels)
        let height = CVPixelBufferGetHeight(pixels)
        for y in 0 ..< height {
            for x in 0 ..< width {
                let top = switch angle {
                case 90: x < width / 2
                case 270: x >= width / 2
                default: y < height / 2
                }
                let outside = width == height && (x < width / 5 || x >= width * 4 / 5)
                let red: UInt32 = angle == 0 ? 0xFFFF0000 : 0xFFFFFF00
                base[y * stride + x] = invalid || outside ? 0xFF00FF00 : (top ? red : 0xFF0000FF)
            }
        }
    }

    private func checkDecodedMovie(_ movie: AVURLAsset, watermarked: Bool) async throws {
        let size = try await OutgoingMovie.validate(movie)
        #expect(size == CGSize(width: 180, height: 320))
        let audio = try await movie.loadTracks(withMediaType: .audio)
        #expect(audio.count == 1)
        let generator = AVAssetImageGenerator(asset: movie)
        generator.appliesPreferredTrackTransform = true
        generator.requestedTimeToleranceBefore = CMTime(value: 1, timescale: 30)
        generator.requestedTimeToleranceAfter = .zero
        let context = CIContext()
        for index in 0 ..< 12 {
            let time = CMTime(value: Int64(index), timescale: 30)
            let image = try await generator.image(at: time).image
            let ci = CIImage(cgImage: image)
            func pixel(_ x: Int, _ y: Int) -> [UInt8] {
                var rgba = [UInt8](repeating: 0, count: 4)
                context.render(ci, toBitmap: &rgba, rowBytes: 4, bounds: CGRect(x: x, y: y, width: 1, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
                return rgba
            }
            // Core Image uses a bottom-left origin. Check both sides of the crop.
            for x in [16, 164] {
                let top = pixel(x, 245)
                let bottom = pixel(x, 75)
                #expect(top[0] > 160 && top[2] < 90, "Top of frame \(index) at \(x)")
                #expect(bottom[2] > 160 && bottom[0] < 90, "Bottom of frame \(index) at \(x)")
                if index % 3 == 2 {
                    // Every alternate lens has a yellow top, so a frozen video cannot pass.
                    #expect((top[1] > 130) == (index / 3 % 2 == 1))
                }
            }
            if watermarked {
                let center = pixel(90, 160)
                #expect(center[0] > 160 && center[1] > 160 && center[2] > 160)
            }
        }
    }

    @Test("Full HD camera buffers retain 1080 × 1920 after a lens change and watermark export")
    func fullHDExport() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        #if targetEnvironment(simulator)
        let codec = AVVideoCodecType.h264
        #else
        let codec = AVVideoCodecType.hevc
        #endif
        let writer = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: codec, AVVideoWidthKey: 1920, AVVideoHeightKey: 1080],
            audioSettings: nil, metadata: []
        )
        let sources = [(1080, 1920, 0), (1920, 1080, 90), (1440, 1920, 0), (1080, 1920, 0)]
        for (index, (width, height, angle)) in sources.enumerated() {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                             cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            CVPixelBufferLockBaseAddress(pixels, [])
            for plane in 0 ..< CVPixelBufferGetPlaneCount(pixels) {
                let ptr = try #require(CVPixelBufferGetBaseAddressOfPlane(pixels, plane))
                let count = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane)
                memset(ptr, plane == 0 ? Int32(50 + 50 * index) : 128, count)
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: CMTime(value: Int64(index), timescale: 30),
                                            decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                           formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            try writer.append(frame, isVideo: true, residualRotationDegrees: CGFloat(angle))
            try await Task.sleep(for: .milliseconds(34))
        }
        let recorded = try await withCheckedThrowingContinuation { continuation in
            writer.finishMovie { continuation.resume(with: $0) }
        }
        #expect(recorded.audioMode == .videoOnly)
        let movie = AVURLAsset(url: recorded.url)
        let size = try await OutgoingMovie.validate(movie)
        #expect(size == CGSize(width: 1080, height: 1920))
        let watermark = makeSolidImage(size: CGSize(width: 180, height: 12), color: .white)
        let output = try await VideoWatermarkCompositor.prepare(movie, watermark: watermark, metadata: [],
                                                               music: nil, audioMode: recorded.audioMode)
        defer { try? FileManager.default.removeItem(at: output) }
        let rendered = AVURLAsset(url: output)
        let exportedSize = try await OutgoingMovie.validate(rendered)
        #expect(exportedSize == size)
        #expect(try await rendered.loadTracks(withMediaType: .audio).isEmpty)
        let duration = try await rendered.load(.duration)
        #expect(duration.seconds >= 0.1)
    }

    @Test("Edits composited while recording match the export and skip the second encode")
    func watermarkDuringRecording() async throws {
        let canvas = CGSize(width: 201, height: 437)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let watermark = UIGraphicsImageRenderer(size: canvas, format: format).image { context in
            UIColor.red.setFill()
            context.fill(CGRect(x: 20, y: 60, width: 80, height: 60))
            UIColor.white.withAlphaComponent(0.5).setFill()
            context.fill(CGRect(x: 100, y: 300, width: 80, height: 60))
        }
        let still = Mutex<CIImage?>(nil)
        func record(_ image: CGImage?) async throws -> RecordedMovie {
            let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
            let recorder = try MovieRecording(
                url: url,
                videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 360, AVVideoHeightKey: 640],
                audioSettings: nil, metadata: [], watermark: image,
                onLastFrame: { frame in still.withLock { $0 = frame } }
            )
            for index in 0 ..< 12 {
                var storage: CVPixelBuffer?
                try #require(CVPixelBufferCreate(nil, 360, 640, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                                 cameraPixelAttributes, &storage) == kCVReturnSuccess)
                let pixels = try #require(storage)
                for (key, value) in [(kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_709_2),
                                     (kCVImageBufferTransferFunctionKey, kCVImageBufferTransferFunction_ITU_R_709_2),
                                     (kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_709_2)] {
                    CVBufferSetAttachment(pixels, key, value, .shouldPropagate)
                }
                CVPixelBufferLockBaseAddress(pixels, [])
                for plane in 0 ..< 2 {
                    memset(CVPixelBufferGetBaseAddressOfPlane(pixels, plane), plane == 0 ? 90 : 128,
                           CVPixelBufferGetBytesPerRowOfPlane(pixels, plane) * CVPixelBufferGetHeightOfPlane(pixels, plane))
                }
                CVPixelBufferUnlockBaseAddress(pixels, [])
                let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                                presentationTimeStamp: CMTime(value: Int64(index), timescale: 30),
                                                decodeTimeStamp: .invalid)
                let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                               formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                               sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
                try recorder.append(frame, isVideo: true)
            }
            return try await withCheckedThrowingContinuation { continuation in
                recorder.finishMovie { continuation.resume(with: $0) }
            }
        }

        let clean = try await record(nil)
        let burned = try await record(watermark.cgImage)
        #expect(!clean.includesWatermark && burned.includesWatermark)
        let exported = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: clean.url), watermark: watermark,
                                                                 metadata: [], music: nil, audioMode: .videoOnly)
        let ready = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: burned.url), watermark: nil,
                                                              metadata: [], music: nil, audioMode: .videoOnly)
        defer { for url in [clean.url, burned.url, exported] { try? FileManager.default.removeItem(at: url) } }
        // Nothing is left to render after release.
        #expect(ready == burned.url)

        let context = CIContext()
        func pixels(_ image: CIImage) -> [[Int]] {
            // Both shapes, their surroundings and the frame edges, from a bottom-left origin.
            [(120, 508), (250, 158), (20, 20), (340, 620), (180, 320), (250, 508)].map { x, y in
                var rgba = [UInt8](repeating: 0, count: 4)
                context.render(image, toBitmap: &rgba, rowBytes: 4, bounds: CGRect(x: x, y: y, width: 1, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpace(name: CGColorSpace.sRGB))
                return rgba.map(Int.init)
            }
        }
        func decoded(_ url: URL) async throws -> [[Int]] {
            let asset = AVURLAsset(url: url)
            #expect(try await OutgoingMovie.validate(asset) == CGSize(width: 360, height: 640))
            let generator = AVAssetImageGenerator(asset: asset)
            generator.requestedTimeToleranceBefore = .zero
            generator.requestedTimeToleranceAfter = .zero
            return pixels(CIImage(cgImage: try await generator.image(at: CMTime(value: 6, timescale: 30)).image))
        }
        let expected = try await decoded(exported)
        let actual = try await decoded(burned.url)
        #expect(expected[0][0] > 180 && expected[0][1] < 90, "The fixture must cover the drawing")
        for (left, right) in zip(expected, actual) {
            for (a, b) in zip(left, right) { #expect(abs(a - b) <= 12, "\(expected) vs \(actual)") }
        }
        // The flight animation draws the edits itself, so its still stays clean.
        let frame = try #require(still.withLock { $0 })
        #expect(pixels(frame)[0][0] < 130)
    }

    @Test("Reject a sideways delivery before encryption")
    func rejectLandscapeMovie() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [], portrait: false)
        await #expect(throws: OutgoingMovie.ValidationError.self) {
            _ = try await OutgoingMovie.validate(AVURLAsset(url: url))
        }
    }

    @Test("MovieRecording produces upright portrait video across mid-recording orientation and aspect-ratio flips")
    func movieRecordingAcrossOrientationAndAspectRatioFlips() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }

        // Deliberately pass landscape settings to verify portrait normalization kicks in automatically.
        let recorder = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 320, AVVideoHeightKey: 180],
            audioSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48000, AVNumberOfChannelsKey: 1],
            metadata: []
        )
        #expect(recorder.targetVideoSize == CGSize(width: 180, height: 320))

        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)
        for index in 0 ..< 12 {
            let timestamp = CMTime(value: Int64(index), timescale: 30)
            // At each handoff inject a sideways buffer with no trustworthy rotation.
            let invalid = index > 0 && index.isMultiple(of: 3)
            let (w, h, residual): (Int, Int, Int) = switch index {
            case 3, 6, 9: (320, 180, 0)
            case 0 ..< 3: (180, 320, 0)
            case 4 ..< 6: (320, 180, 90)
            case 7 ..< 9: (240, 240, 0)
            default: (320, 180, 270)
            }

            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, w, h, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            try paintOrientationMarkers(pixels, angle: residual, invalid: invalid)
            let format = try CMVideoFormatDescription(imageBuffer: pixels)
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
            let frame = try CMSampleBuffer(imageBuffer: pixels, dataReady: true, formatDescription: format,
                                           sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
            try recorder.append(frame, isVideo: true, residualRotationDegrees: CGFloat(residual))

            let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: timestamp)
            try recorder.append(sound, isVideo: false)
            try await Task.sleep(for: .milliseconds(5))
        }

        let writtenURL = try await withCheckedThrowingContinuation { continuation in
            recorder.finish { continuation.resume(with: $0) }
        }
        let asset = AVURLAsset(url: writtenURL)
        let tracks = try await asset.loadTracks(withMediaType: .video)
        let videoTrack = try #require(tracks.first)
        let (naturalSize, transform, range) = try await videoTrack.load(.naturalSize, .preferredTransform, .timeRange)
        #expect(naturalSize == CGSize(width: 180, height: 320))
        #expect(transform == .identity)
        #expect(range.duration.seconds > 0.3)
        try await checkDecodedMovie(asset, watermarked: false)

        let watermark = makeSolidImage(size: CGSize(width: 180, height: 16), color: .white)
        // The first second of the song is silent. Only the selected position contains music.
        let song = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("caf")
        defer { try? FileManager.default.removeItem(at: song) }
        try writeTestSong(to: song, format: pcm)
        let exported = try await VideoWatermarkCompositor.prepare(asset, watermark: watermark, metadata: [],
                                                                  music: MusicClip(url: song, start: 1))
        defer { try? FileManager.default.removeItem(at: exported) }
        let pki = PublicKeyCryptography()
        let sender = Curve25519.Signing.PrivateKey()
        let recipient = Curve25519.KeyAgreement.PrivateKey()
        let data = try Data(contentsOf: exported)
        let sealed = try pki.encrypt(data, to: recipient.publicKey, signedBy: sender)
        let received = try pki.decrypt(sealed, using: recipient, from: sender.publicKey)
        #expect(data == received)
        let copy = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: copy) }
        try received.write(to: copy)
        let receivedMovie = AVURLAsset(url: copy)
        try await checkDecodedMovie(receivedMovie, watermarked: true)
        let levels = try await audioLevels(in: receivedMovie)
        #expect(levels.microphone > 1_500)
        #expect(levels.music > 1_500)
    }

    @Test("The camera indicates video-only mode and recovers even if the call still owns the lens")
    @MainActor
    func callCameraRecovery() async throws {
        let call = Mutex(true)
        let camera = CameraSessionController(hasActiveCall: { _ in call.withLock { $0 } })
        let container = UIView()
        CameraProgressLayout.installMicrophoneStatus(in: container, camera: camera)
        let badge = try #require(container.subviews.first)
        #expect(badge.isHidden)
        camera.restoreMicrophone()
        let deadline = ContinuousClock.now + .seconds(10)
        while badge.isHidden, ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(5)) }
        #expect(camera.isVideoOnly && !badge.isHidden)
        #expect(camera.session.inputs.isEmpty)

        // No camera input is attached. An unsuccessful start must release the
        // silent mode just like a finished clip, even without a finger-up.
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        let result = await withCheckedContinuation { continuation in
            camera.startRecording(url: url) { continuation.resume(returning: $0) }
        }
        guard case .failure(RecordingError.unavailable) = result else {
            Issue.record("Expected the camera to reject a recording without video input")
            return
        }
        call.withLock { $0 = false }
        camera.detachMicrophoneForPlayback()
        let end = ContinuousClock.now + .seconds(10)
        while !badge.isHidden, ContinuousClock.now < end { try await Task.sleep(for: .milliseconds(5)) }
        #expect(!camera.isVideoOnly && badge.isHidden)
    }

    @Test("A call can reserve the microphone without making permission and hardware errors silent")
    func microphonePriority() {
        for code in [AVAudioSession.ErrorCode.insufficientPriority, .cannotInterruptOthers] {
            #expect(CameraAudio.isPriorityConflict(NSError(domain: NSOSStatusErrorDomain, code: code.rawValue)))
            #expect(!CameraAudio.isPriorityConflict(NSError(domain: NSCocoaErrorDomain, code: code.rawValue)))
        }
        #expect(!CameraAudio.isPriorityConflict(RecordingError.noAudio))
    }

    @Test("Video-only call captures pass through to encryption and loop without an audio track")
    func callVideoDelivery() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        let prepared = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: url), watermark: nil,
                                                                 metadata: [], music: nil, audioMode: .videoOnly)
        #expect(prepared == url)
        let loop = try #require(try await PlayerLooper.buildSeamlessLoopComposition(from: AVURLAsset(url: prepared)))
        #expect(loop.repeatCount > 1 && loop.singleLoopRange.duration > .zero)
        #expect(loop.composition.tracks(withMediaType: .audio).isEmpty)
        #expect(loop.composition.tracks(withMediaType: .video).count == 1)
    }

    @Test("Recording keeps internal Apple Music clips off built-in speakers and resumes them on headphones")
    @MainActor func musicSyncResumesTheQueue() {
        func snapshot(_ song: MusicMetadataSnapshot?) -> MovieMetadataSnapshot {
            MovieMetadataSnapshot(group: "Group", author: nil, address: nil, location: nil, date: .now,
                                  avatarData: nil, music: song, activity: nil, weatherArea: nil)
        }
        let player = PreviewPlayer()
        var song = MusicMetadataSnapshot(coverArtData: nil, title: "Song", artist: "Artist", songId: "12345")
        #expect(snapshot(nil).startRecordingMusic(videoOnly: false, player: player, isolatedOutput: false) == nil)
        #expect(snapshot(song).startRecordingMusic(videoOnly: true, player: player, isolatedOutput: false) == nil)
        #expect(player.playbackState == .paused)
        // DRM-protected track (clip == nil) resumes system playback.
        #expect(snapshot(song).startRecordingMusic(videoOnly: false, player: player, isolatedOutput: false) != nil)
        #expect(player.playbackState == .playing && player.currentPlaybackTime == 63)
        #expect(song.clip == nil)
        // Exportable track on built-in speaker pauses system playback so speaker bleed never doubles the studio mix.
        song.clip = MusicClip(url: URL(fileURLWithPath: "/sample.m4a"), start: 63)
        #expect(snapshot(song).startRecordingMusic(videoOnly: false, player: player, isolatedOutput: false) == nil)
        #expect(player.playbackState == .paused)
        // Exportable track on headphones/AirPods plays cleanly for isolated monitoring.
        #expect(snapshot(song).startRecordingMusic(videoOnly: false, player: player, isolatedOutput: true) != nil)
        #expect(player.playbackState == .playing)

        #expect(!CameraAudio.hasIsolatedMonitoringOutput(for: [.builtInSpeaker]))
        #expect(!CameraAudio.hasIsolatedMonitoringOutput(for: [.builtInReceiver]))
        #expect(!CameraAudio.hasIsolatedMonitoringOutput(for: []))
        #expect(CameraAudio.hasIsolatedMonitoringOutput(for: [.bluetoothA2DP]))
        #expect(CameraAudio.hasIsolatedMonitoringOutput(for: [.headphones]))
        #expect(CameraAudio.hasIsolatedMonitoringOutput(for: [.usbAudio]))
    }

    @Test("Volume analysis reads fragmented PCM and only the declared sample byte range")
    func fragmentedAudioMeasurement() throws {
        var storage: CMBlockBuffer?
        try #require(CMBlockBufferCreateEmpty(allocator: kCFAllocatorDefault, capacity: 0,
                                              flags: 0, blockBufferOut: &storage) == kCMBlockBufferNoErr)
        let block = try #require(storage)
        for _ in 0..<3 {
            try #require(CMBlockBufferAppendMemoryBlock(
                block, memoryBlock: nil, length: 8, blockAllocator: kCFAllocatorDefault,
                customBlockSource: nil, offsetToData: 0, dataLength: 8, flags: 0
            ) == kCMBlockBufferNoErr)
        }
        let values: [Float] = [1, -1, 0.5, -0.5, 100, 100]
        try values.withUnsafeBytes { bytes in
            let base = try #require(bytes.baseAddress)
            try #require(CMBlockBufferReplaceDataBytes(with: base, blockBuffer: block,
                                                       offsetIntoDestination: 0,
                                                       dataLength: bytes.count) == kCMBlockBufferNoErr)
        }
        #expect(!CMBlockBufferIsRangeContiguous(block, atOffset: 0, length: 24))
        let format = try #require(AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 16_000,
                                                channels: 1, interleaved: false))
        let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 16_000),
                                        presentationTimeStamp: .zero, decodeTimeStamp: .invalid)
        let sample = try CMSampleBuffer(dataBuffer: block, dataReady: true,
                                        formatDescription: format.formatDescription,
                                        numSamples: 4, sampleTimings: [timing], sampleSizes: [4],
                                        makeDataReadyHandler: { _ in noErr })
        var measurement = MusicMixDucking.RMSMeasurement(sampleRate: 40)
        measurement.consume(sample)
        let completed = measurement.finish()
        let rms = try #require(completed)
        #expect(rms.count == 2)
        #expect(abs(rms[0] - 1) < 0.001 && abs(rms[1] - 0.5) < 0.001)
    }

    @Test("MusicMixDucking keeps background music clear when quiet and smoothly ducks it under speech")
    func musicMixDuckingEnvelope() {
        // 10 quiet windows (0.5s), 10 speech windows (0.5s), 16 quiet windows (0.8s).
        let rms: [Float] = Array(repeating: 0.005, count: 10)
            + Array(repeating: 0.20, count: 10)
            + Array(repeating: 0.005, count: 16)
        let ramps = MusicMixDucking.gainEnvelope(for: rms, duration: CMTime(seconds: 1.8, preferredTimescale: 600))
        #expect(ramps.count == rms.count)
        // Starts at idle bed when microphone is quiet.
        #expect(abs(ramps[0].startVolume - MusicMixDucking.musicIdleVolume) < 0.001)
        // Ducks smoothly down toward musicDuckedVolume during speech.
        #expect(ramps[16].endVolume < 0.25)
        #expect(ramps[16].endVolume >= MusicMixDucking.musicDuckedVolume - 0.001)
        // Recovers back toward idle bed after speech stops.
        #expect(ramps.last!.endVolume > 0.34)
        // Every ramp is strictly contiguous and non-overlapping.
        for i in 1 ..< ramps.count {
            #expect(ramps[i].timeRange.start == ramps[i - 1].timeRange.end)
        }
    }

    @Test("A selected audio file stays local, uses its cue and works with no microphone")
    @MainActor
    func importedSoundtrack() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        let song = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("wav")
        defer {
            try? FileManager.default.removeItem(at: url)
            try? FileManager.default.removeItem(at: song)
        }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000,
                                             channels: 1, interleaved: true))
        try writeTestSong(to: song, format: pcm)
        let selection = try await SoundtrackSelection(pickerCopy: song)
        let panel = SoundtrackView(keyboardHeight: 328, selection: selection)
        panel.scrubber.value = 1
        panel.scrubber.sendActions(for: .valueChanged)
        let snapshot = MovieMetadataSnapshot.capture(group: "Group", soundtrack: selection.clip)
        #expect(!snapshot.syncsAppleMusic)
        #expect(snapshot.music?.title == nil && snapshot.music?.songId == nil)
        #expect(snapshot.music?.clip?.start == 1)
        var removed = false
        panel.onRemove = { removed = true }
        panel.toggle.setOn(false, animated: false)
        panel.toggle.sendActions(for: .valueChanged)
        #expect(removed)
        let mixed = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: url), watermark: nil,
                                                              metadata: snapshot.items, music: snapshot.music?.clip,
                                                              audioMode: .videoOnly)
        defer { try? FileManager.default.removeItem(at: mixed) }
        let levels = try await audioLevels(in: AVURLAsset(url: mixed))
        #expect(levels.music > 1_500)
        #expect(levels.microphone < 500)
        try FileManager.default.removeItem(at: song)
        await #expect(throws: OutgoingMovie.ValidationError.soundtrackFailed) {
            _ = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: url), watermark: nil,
                                                          metadata: [], music: selection.clip, audioMode: .videoOnly)
        }
    }

    @Test("An empty imported soundtrack is rejected before creating cues")
    @MainActor
    func rejectEmptySoundtrack() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("wav")
        defer { try? FileManager.default.removeItem(at: url) }
        let format = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000,
                                                channels: 1, interleaved: true))
        _ = try AVAudioFile(forWriting: url, settings: format.settings)
        await #expect(throws: OutgoingMovie.ValidationError.missingAudio) {
            _ = try await SoundtrackSelection(pickerCopy: url)
        }
    }

    @Test("A movie without recorded sound cannot silently proceed to upload")
    func rejectMissingSound() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        await #expect(throws: OutgoingMovie.ValidationError.self) {
            _ = try await VideoWatermarkCompositor.prepare(AVURLAsset(url: url), watermark: nil, metadata: [], music: nil)
        }
    }

    @Test("CameraZoomProfile configures Triple, DualWide, and Single-lens cameras accurately")
    func zoomProfileAcrossCameraHardware() {
        // Triple camera (e.g. iPhone 17 Pro / 15 Pro Max): 0.5x Ultra Wide, 1x Wide, 5x Telephoto.
        let triple = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 120.0,
            formatMaxZoomFactor: 120.0,
            displayMultiplier: 0.5,
            switchOverFactors: [2.0, 10.0],
            hasUltraWideConstituent: true
        )
        #expect(triple.supportsZoom)
        #expect(triple.minZoomFactor == 1.0)
        #expect(triple.defaultZoomFactor == 2.0)
        #expect(triple.displayZoom(for: 1.0) == 0.5)
        #expect(triple.displayZoom(for: 2.0) == 1.0)
        #expect(triple.displayZoom(for: 10.0) == 5.0)
        #expect(triple.maxZoomFactor == 30.0) // 15x display ceiling (3x beyond 5x telephoto)
        #expect(triple.opticalPresetFactors == [1.0, 2.0, 4.0, 10.0])
        #expect(triple.nextOpticalPreset(after: 1.0) == 2.0)
        #expect(triple.nextOpticalPreset(after: 2.0) == 4.0)
        #expect(triple.nextOpticalPreset(after: 4.0) == 10.0)
        #expect(triple.nextOpticalPreset(after: 10.0) == 1.0) // wraps to 0.5x

        // Dual Wide camera (0.5x Ultra Wide + 1x Wide): default must be 2.0 (1x Wide), not 1.0!
        let dualWide = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 20.0,
            formatMaxZoomFactor: 20.0,
            displayMultiplier: 0.5,
            switchOverFactors: [2.0],
            hasUltraWideConstituent: true
        )
        #expect(dualWide.defaultZoomFactor == 2.0)
        #expect(dualWide.opticalPresetFactors == [1.0, 2.0, 4.0])

        // Single Wide camera (e.g. iPhone Air): 1x Wide -> 2x optical crop -> 10x max.
        let singleWide = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 10.0,
            formatMaxZoomFactor: 10.0,
            displayMultiplier: 1.0,
            switchOverFactors: [],
            hasUltraWideConstituent: false
        )
        #expect(singleWide.defaultZoomFactor == 1.0)
        #expect(singleWide.maxZoomFactor == 10.0)
        #expect(singleWide.opticalPresetFactors == [1.0, 2.0])

        let changedFormat = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0, maxAvailableZoomFactor: 120.0, formatMaxZoomFactor: 6.0,
            displayMultiplier: 0.5, switchOverFactors: [2.0, 10.0], hasUltraWideConstituent: true
        )
        #expect(changedFormat.maxZoomFactor == 6.0)
        #expect(changedFormat.clamp(10.0) == 6.0)
    }

    @MainActor @Test("Each zoom gesture uses limits from the device's current lens and format")
    func zoomDrainUsesFreshDeviceLimits() async throws {
        func profile(max: CGFloat) -> CameraZoomProfile {
            CameraZoomProfile(minZoomFactor: 1, maxZoomFactor: max, defaultZoomFactor: 1,
                              displayMultiplier: 1, opticalPresetFactors: [1], switchOverFactors: [])
        }
        let device = FakeZoomDevice(profile: profile(max: 6))
        let controller = CameraSessionController()
        controller.zoomDeviceOverride = device
        func drag(_ deltaY: CGFloat, until settled: @escaping (CGFloat) -> Bool) async throws {
            controller.handleZoomCommand(.verticalDrag(deltaY: deltaY))
            let deadline = ContinuousClock.now + .seconds(2)
            while !settled(device.videoZoomFactor), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(5))
            }
        }
        try await drag(-10_000) { $0 >= 6 }
        #expect(device.videoZoomFactor == 6)

        // A new format raises the ceiling between gestures.
        device.profile = profile(max: 10)
        try await drag(-10_000) { $0 > 6 }
        #expect(device.videoZoomFactor == 10)

        // A lens with a lower ceiling clamps the very next gesture.
        device.profile = profile(max: 3)
        try await drag(-1) { $0 < 10 }
        #expect(device.videoZoomFactor == 3)
    }

    @Test("Logarithmic zoom tracks finger 1:1 continuously across all lens switchovers with zero jumps or dead zones")
    func smoothLogarithmicZoomContinuity() {
        let triple = CameraZoomProfile.make(
            minAvailableZoomFactor: 1.0,
            maxAvailableZoomFactor: 120.0,
            formatMaxZoomFactor: 120.0,
            displayMultiplier: 0.5,
            switchOverFactors: [2.0, 8.0],
            hasUltraWideConstituent: true
        )

        // Sweep continuously from 0.5x (raw 1.0) across 1x (raw 2.0) and 4x (raw 8.0) up to 12x (raw 24.0).
        var zoom = triple.minZoomFactor
        let expectedStepRatio = pow(2.0, 1.0 / CameraZoomProfile.defaultPointsPerDoubling)
        var switchOversCrossed = 0

        for _ in 0 ..< 800 {
            let next = triple.zoomFactor(from: zoom, verticalDelta: -1.0)
            if next < triple.maxZoomFactor {
                let ratio = next / zoom
                #expect(abs(ratio - expectedStepRatio) < 1e-6)
            }
            if triple.didCrossSwitchOver(from: zoom, to: next) {
                switchOversCrossed += 1
            }
            zoom = next
        }

        // Must have smoothly crossed both switchovers (0.5x->1x and 1x->4x) exactly once each!
        #expect(switchOversCrossed == 2)
        #expect(zoom > 16.0)

        // Reversing direction after hitting the floor has zero dead zone.
        let atFloor = triple.zoomFactor(from: triple.minZoomFactor, verticalDelta: 400)
        #expect(atFloor == triple.minZoomFactor)
        let nudgedUp = triple.zoomFactor(from: atFloor, verticalDelta: -5)
        #expect(nudgedUp > triple.minZoomFactor)

        // Round-trip drag up 180pt and back down 180pt lands exactly back on start.
        let doubled = triple.zoomFactor(from: 2.0, verticalDelta: -180)
        #expect(abs(doubled - 4.0) < 1e-6)
        let returned = triple.zoomFactor(from: doubled, verticalDelta: 180)
        #expect(abs(returned - 2.0) < 1e-6)

        let pinched = triple.zoomFactor(from: 2.0, pinchScaleDelta: 1.5)
        #expect(pinched == 3.0)
        #expect(abs(triple.zoomFactor(from: pinched, pinchScaleDelta: 2.0 / 3.0) - 2.0) < 1e-6)
        #expect(triple.zoomFactor(from: triple.maxZoomFactor, pinchScaleDelta: 1.1) == triple.maxZoomFactor)
    }

    @Test("AAC settings preserve per-channel quality for mono and stereo")
    func recordingBitRates() {
        // AAC settings upgrade iOS's 64 kbps default to >= 128 kbps per channel.
        let monoUpgraded = RecordingAudioSettings.highFidelityAudioSettings(from: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 64_000,
        ])
        #expect((monoUpgraded[AVEncoderBitRateKey] as? Int) == 128_000)

        let stereoUpgraded = RecordingAudioSettings.highFidelityAudioSettings(from: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVNumberOfChannelsKey: 2,
            AVEncoderBitRateKey: 96_000,
        ])
        #expect((stereoUpgraded[AVEncoderBitRateKey] as? Int) == 256_000)
    }

    @Test("MovieTimelineAlignment trims overhanging audio or video tails so loops never pause")
    func timelineAlignmentTrimsOverhangs() {
        // Audio overhangs video by 150ms and starts 20ms late -> intersection clips both ends cleanly.
        let video = CMTimeRange(start: .zero, duration: CMTime(seconds: 2.95, preferredTimescale: 600))
        let audio = CMTimeRange(
            start: CMTime(seconds: 0.02, preferredTimescale: 600),
            duration: CMTime(seconds: 3.08, preferredTimescale: 600)
        )
        let aligned = MovieTimelineAlignment.alignedTimeRange(
            videoRange: video,
            audioRange: audio,
            containerDuration: CMTime(seconds: 3.10, preferredTimescale: 600)
        )
        #expect(aligned.isValid)
        #expect(abs(aligned.start.seconds - 0.02) < 0.001)
        #expect(abs(aligned.end.seconds - 2.95) < 0.001)
        #expect(abs(aligned.duration.seconds - 2.93) < 0.001)

        // Video longer than audio -> trims silent tail so audio never drops out at the loop seam.
        let shortAudio = CMTimeRange(start: .zero, duration: CMTime(seconds: 2.80, preferredTimescale: 600))
        let trimmedTail = MovieTimelineAlignment.alignedTimeRange(
            videoRange: video,
            audioRange: shortAudio,
            containerDuration: video.duration
        )
        #expect(abs(trimmedTail.start.seconds) < 0.001)
        #expect(abs(trimmedTail.duration.seconds - 2.80) < 0.001)

        // Short clips repeat enough times inside a single in-memory composition to avoid per-loop teardown pauses.
        #expect(MovieTimelineAlignment.seamlessRepeatCount(for: CMTime(seconds: 3.0, preferredTimescale: 600)) == 20)
        #expect(MovieTimelineAlignment.seamlessRepeatCount(for: CMTime(seconds: 10.0, preferredTimescale: 600)) == 6)
    }

    @Test("Movie export rejects invalid or nonoverlapping audio and video ranges")
    func timelineAlignmentRequiresOverlap() {
        let video = CMTimeRange(start: .zero, duration: CMTime(seconds: 1, preferredTimescale: 600))
        let laterAudio = CMTimeRange(start: CMTime(seconds: 2, preferredTimescale: 600),
                                     duration: CMTime(seconds: 1, preferredTimescale: 600))
        #expect(!MovieTimelineAlignment.alignedTimeRange(videoRange: video, audioRange: laterAudio,
                                                         containerDuration: laterAudio.end).isValid)
        let touchingAudio = CMTimeRange(start: video.end, duration: video.duration)
        #expect(!MovieTimelineAlignment.alignedTimeRange(videoRange: video, audioRange: touchingAudio,
                                                         containerDuration: touchingAudio.end).isValid)
        #expect(!MovieTimelineAlignment.alignedTimeRange(videoRange: video, audioRange: .invalid,
                                                         containerDuration: video.end).isValid)
        #expect(MovieTimelineAlignment.alignedTimeRange(videoRange: video, audioRange: nil,
                                                        containerDuration: video.end).isValid)
    }

    @Test("Music Sync recording discards pre-music hold preroll and tracks camera-flip segments for song alignment")
    func musicSyncPrerollTrimAndSegmentAlignment() async throws {
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }

        let t0 = CMTime(value: 300, timescale: 30) // Touch-down at 10.0s
        let musicStart = t0 + CMTime(value: 11, timescale: 30) // Music starts 0.367s later on long-press .began
        let preroll = CapturePreroll(pressedAt: t0)
        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)

        let movie = try MovieRecording(
            url: url,
            videoSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 180, AVVideoHeightKey: 320],
            audioSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: 1],
            metadata: []
        )

        func makePortraitFrame(at timestamp: CMTime, luma: UInt8) throws -> CMSampleBuffer {
            var storage: CVPixelBuffer?
            try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
            let pixels = try #require(storage)
            CVPixelBufferLockBaseAddress(pixels, [])
            if let base = CVPixelBufferGetBaseAddress(pixels) {
                memset(base, Int32(luma), CVPixelBufferGetBytesPerRow(pixels) * CVPixelBufferGetHeight(pixels))
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                            presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
            return try CMSampleBuffer(imageBuffer: pixels, dataReady: true,
                                      formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                                      sampleTiming: timing, makeDataReadyHandler: { _ in noErr })
        }

        // Capture 11 pre-music frames (0..10) + 2 post-music frames (11..12) into preroll.
        for i in 0 ... 12 {
            let ts = t0 + CMTime(value: Int64(i), timescale: 30)
            preroll.capture(try makePortraitFrame(at: ts, luma: UInt8(i * 10)), isVideo: true, rotation: 0)
            preroll.capture(try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: ts), isVideo: false, rotation: 0)
        }
        // Drain with overrideStart = musicStart: pre-music frames 0..10 MUST be discarded!
        try preroll.drain(into: movie, startingAt: musicStart)

        // Continue recording: frames 13..18, then a 0.20s camera-flip hole (19..24), then frames 25..30.
        for i in 13 ... 30 {
            let ts = t0 + CMTime(value: Int64(i), timescale: 30)
            if !(19 ... 24).contains(i) {
                try movie.append(try makePortraitFrame(at: ts, luma: UInt8(min(255, i * 8))), isVideo: true)
            }
            try movie.append(try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: ts), isVideo: false)
        }

        let recorded = try await withCheckedThrowingContinuation { continuation in
            movie.finishMovie { continuation.resume(with: $0) }
        }
        #expect(recorded.audioMode == .microphone)
        // Camera flip must NOT cut audio or split the timeline: 1 unbroken segment spanning frames 11..30 (20/30s).
        #expect(recorded.segments.count == 1)
        #expect(abs(recorded.segments[0].outputStart.seconds) < 0.001)
        #expect(abs(recorded.segments[0].sourceOffset.seconds) < 0.001)
        #expect(abs(recorded.segments[0].duration.seconds - 20.0 / 30.0) < 0.02)

        // Verify total recorded movie is strictly post-music (~20 frames = 0.67s), discarding pre-music preroll
        // while keeping continuous audio across the 6-frame camera-flip handoff.
        let rawAsset = AVURLAsset(url: recorded.url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let rawDuration = try await rawAsset.load(.duration)
        #expect(abs(rawDuration.seconds - 20.0 / 30.0) < 0.04)

        // Verify mixMusic aligns the overlaid song across the segments and trims to exact video∩audio overlap.
        let songURL = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("caf")
        defer { try? FileManager.default.removeItem(at: songURL) }
        try writeTestSong(to: songURL, format: pcm)
        let mixedURL = try await VideoWatermarkCompositor.prepare(
            rawAsset,
            watermark: nil,
            metadata: [],
            music: MusicClip(url: songURL, start: 1.0),
            segments: recorded.segments
        )
        defer { try? FileManager.default.removeItem(at: mixedURL) }

        let mixedAsset = AVURLAsset(url: mixedURL, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let vRange = try await #require(try await mixedAsset.loadTracks(withMediaType: .video).first).load(.timeRange)
        let aRange = try await #require(try await mixedAsset.loadTracks(withMediaType: .audio).first).load(.timeRange)
        #expect(abs(vRange.duration.seconds - aRange.duration.seconds) < 0.05)
        let levels = try await audioLevels(in: mixedAsset)
        #expect(levels.microphone > 1_000)
        #expect(levels.music > 1_000)
    }

    @Test("PlayerLooper builds a seamless multi-loop composition trimmed to exact video∩audio overlap")
    func seamlessLoopCompositionTrimsOverhangAndPreservesOrientation() async throws {
        // Create a movie where audio intentionally overhangs video by 200ms (the classic loop-pause trigger).
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }

        let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        let videoInput = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: 180,
            AVVideoHeightKey: 320,
        ])
        videoInput.expectsMediaDataInRealTime = false
        let audioInput = AVAssetWriterInput(mediaType: .audio, outputSettings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 48_000,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 128_000,
        ])
        audioInput.expectsMediaDataInRealTime = false
        let videoReceiver = writer.inputReceiver(for: videoInput)
        let audioReceiver = writer.inputReceiver(for: audioInput)
        try writer.start()
        writer.startSession(atSourceTime: .zero)

        let pcm = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
        let tone = testTone(frequency: 600, count: 1600)

        // Write 15 frames of video (0.50s) and 21 buffers of audio (0.70s -> 200ms audio overhang!).
        for i in 0 ..< 21 {
            let ts = CMTime(value: Int64(i), timescale: 30)
            if i < 15 {
                var storage: CVPixelBuffer?
                try #require(CVPixelBufferCreate(nil, 180, 320, kCVPixelFormatType_32BGRA, cameraPixelAttributes, &storage) == kCVReturnSuccess)
                let pixels = try #require(storage)
                let timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                                presentationTimeStamp: ts, decodeTimeStamp: .invalid)
                nonisolated(unsafe) let frame = try CMSampleBuffer(
                    imageBuffer: pixels, dataReady: true,
                    formatDescription: CMVideoFormatDescription(imageBuffer: pixels),
                    sampleTiming: timing, makeDataReadyHandler: { _ in noErr }
                )
                try await videoReceiver.append(CMReadySampleBuffer(unsafeBuffer: frame))
            }
            nonisolated(unsafe) let sound = try makeAudioSampleBuffer(samples: tone, format: pcm, timestamp: ts)
            try await audioReceiver.append(CMReadySampleBuffer(unsafeBuffer: sound))
        }
        videoReceiver.finish()
        audioReceiver.finish()
        await writer.finishWriting()
        #expect(writer.status == .completed)

        let sourceAsset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let seamless = try #require(try await PlayerLooper.buildSeamlessLoopComposition(from: sourceAsset, targetWindowSeconds: 5))
        #expect(seamless.repeatCount >= 8)
        // Single loop duration must trim away the 200ms audio overhang (~0.50s, not ~0.70s!).
        #expect(abs(seamless.singleLoopRange.duration.seconds - 0.50) < 0.04)

        let compVideo = try #require(seamless.composition.tracks(withMediaType: .video).first)
        let compAudio = try #require(seamless.composition.tracks(withMediaType: .audio).first)
        let compVideoRange = compVideo.timeRange
        let compAudioRange = compAudio.timeRange
        // Video and audio tracks in the seamless loop composition are locked to the exact same duration!
        #expect(abs(compVideoRange.duration.seconds - compAudioRange.duration.seconds) < 0.01)
        #expect(abs(compVideoRange.duration.seconds - seamless.singleLoopRange.duration.seconds * Double(seamless.repeatCount)) < 0.02)
    }

    @Test("PlayerLooper uses the original asset when seamless composition fails")
    func loopCompositionFailureFallsBackToOriginalAsset() async throws {
        enum FixtureError: Error { case compositionFailed }
        let url = URL.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("mov")
        defer { try? FileManager.default.removeItem(at: url) }
        try await writeSyntheticPortraitMovie(to: url, metadata: [])
        let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let prepared = try #require(try await PlayerLooper.preparePlayback(from: asset) { _ in
            throw FixtureError.compositionFailed
        })
        #expect(prepared.asset === asset)
        #expect(prepared.loopRange.isValid)
    }
}


// MARK: - Flashpaper launch

@Suite("Flashpaper launch", .serialized, .simulatorExclusive, .timeLimit(.minutes(2)))
@MainActor
struct FlashpaperLaunchTests {
    @Test("The launch vibration runs through the fire and ends before the ember trail")
    func haptics() async throws {
        let pattern = try FlashpaperFeedback.pattern()
        #expect(pattern.duration > 0.72 && pattern.duration < 0.85)
        guard CHHapticEngine.capabilitiesForHardware().supportsHaptics else { return }
        let feedback = FlashpaperFeedback()
        defer { feedback.stop() }
        await feedback.prepare()
        feedback.update(at: 0.04)
        try #require(feedback.state == .ready)
        feedback.update(at: 0.09)
        try #require(feedback.state == .playing)
        try await Task.sleep(for: .milliseconds(450))
        feedback.update(at: 0.54)
        #expect(feedback.state == .playing)
        let finishDeadline = ContinuousClock.now + .seconds(3)
        while feedback.state != .finished, ContinuousClock.now < finishDeadline {
            try await Task.sleep(for: .milliseconds(25))
        }
        #expect(feedback.state == .finished)
    }

    @Test("Skipping the burn cancels a pending vibration")
    func skipBurn() async {
        let feedback = FlashpaperFeedback()
        feedback.stop()
        await feedback.prepare()
        feedback.update(at: 0.12)
        #expect(feedback.state == .stopped)
    }

    @Test("A seeded fire eats all four edges of the live card without repainting its center")
    func cardBurnFrames() async throws {
        let width = 120, height = 240
        let descriptor = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm,
                                                                  width: width, height: height, mipmapped: false)
        descriptor.storageMode = .shared
        descriptor.usage = .renderTarget
        func pixels(_ texture: MTLTexture) -> [SIMD4<UInt8>] {
            var result = [SIMD4<UInt8>](repeating: .zero, count: width * height)
            result.withUnsafeMutableBytes { bytes in
                guard let base = bytes.baseAddress else { return }
                texture.getBytes(base, bytesPerRow: width * 4, from: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0)
            }
            return result
        }

        var previousPattern: [UInt8]?
        for seed: Float in [53, 871] {
            let prepared = try await FlashpaperRenderer.prepare(paper: nil, cardSeed: seed)
            let renderer = try #require(prepared)
            let target = try #require(renderer.device.makeTexture(descriptor: descriptor))
            let mask = try #require(renderer.device.makeTexture(descriptor: descriptor))
            func render(_ time: Float) async throws {
                let command = try #require(renderer.draw(to: target, time: time, mask: mask))
                let completed: Bool = await withCheckedContinuation { continuation in
                    command.addCompletedHandler { result in continuation.resume(returning: result.status == .completed) }
                    command.commit()
                }
                try #require(completed)
            }

            try await render(0)
            #expect(pixels(mask).allSatisfy { $0.w == 255 })
            #expect(pixels(target).allSatisfy { $0 == .zero })
            try await render(0.45)
            let middle = pixels(mask).map(\.w)
            let center = (height / 2) * width + width / 2
            #expect(middle[center] == 255)
            let overlay = pixels(target)
            #expect(overlay[center] == .zero)
            #expect(overlay.contains { $0.z > 220 && $0.x < 100 })
            #expect(middle.prefix(width).allSatisfy { $0 == 0 } && middle.suffix(width).allSatisfy { $0 == 0 })
            #expect((0 ..< height).allSatisfy { middle[$0 * width] == 0 && middle[($0 + 1) * width - 1] == 0 })
            if let previousPattern { #expect(middle != previousPattern) }
            previousPattern = middle

            try await render(0.65)
            let late = pixels(mask)
            #expect(middle.indices.allSatisfy { late[$0].w <= middle[$0] })
            try await render(Float(FlashpaperRenderer.duration))
            #expect(pixels(mask).allSatisfy { $0.w == 0 })
            #expect(pixels(target).allSatisfy { $0 == .zero })
        }
    }

    @Test("The GPU starts on the launch texture, reveals from the top and leaves no opaque pixels")
    func burnFrames() async throws {
        let size = 160
        let descriptor = MTLTextureDescriptor.texture2DDescriptor(
            pixelFormat: .bgra8Unorm, width: size, height: size * 2, mipmapped: false
        )
        descriptor.storageMode = .shared
        descriptor.usage = .renderTarget

        for style in [UIUserInterfaceStyle.dark, .light] {
            let traits = UITraitCollection(userInterfaceStyle: style)
            let sheet = try #require(UIImage(named: "FlashpaperSheet", in: .main, compatibleWith: traits)?.cgImage)
            let prepared = try await FlashpaperRenderer.prepare(paper: sheet)
            let renderer = try #require(prepared)
            let target = try #require(renderer.device.makeTexture(descriptor: descriptor))
            func frame(at time: Float) async throws -> [SIMD4<UInt8>] {
                let buffer = try #require(renderer.draw(to: target, time: time))
                let completed: Bool = await withCheckedContinuation { continuation in
                    buffer.addCompletedHandler { result in continuation.resume(returning: result.status == .completed) }
                    buffer.commit()
                }
                try #require(completed)
                var pixels = [SIMD4<UInt8>](repeating: .zero, count: size * size * 2)
                pixels.withUnsafeMutableBytes { bytes in
                    guard let base = bytes.baseAddress else { return }
                    target.getBytes(base, bytesPerRow: size * 4, from: MTLRegionMake2D(0, 0, size, size * 2), mipmapLevel: 0)
                }
                return pixels
            }

            let start = try await frame(at: 0)
            #expect(start.allSatisfy { $0.w == 255 })
            #expect((start[size * size].y > 128) == (style == .light))
            let mid = try await frame(at: 0.51)
            #expect(mid.prefix(size * 40).filter { $0.w == 0 }.count > size * 36)
            #expect(mid.suffix(size * 40).allSatisfy { $0.w == 255 })
            #expect(mid.contains { $0.z > 235 && $0.x < 60 && $0.w > 220 })
            let trail = try await frame(at: 1.05)
            #expect(trail.contains { $0.z > 0 && $0.z > $0.x })
            let end = try await frame(at: Float(FlashpaperRenderer.duration))
            #expect(end.allSatisfy { $0 == .zero })
        }
    }

    @Test("Launch audio hands off once when skipped or when the camera becomes interactive")
    func launchAudioHandoff() {
        for skipped in [false, true] {
            let sound = FlashpaperLaunchSound()
            var handoffs = 0
            sound.onFinish = { handoffs += 1 }
            sound.update(timeUntilInteraction: 0.04)
            #expect(handoffs == 0)
            #expect(FlashpaperLaunchSound.current === sound)
            if skipped {
                sound.finish()
            } else {
                sound.update(timeUntilInteraction: 0)
            }
            #expect(handoffs == 1)
            #expect(FlashpaperLaunchSound.current == nil)
            sound.finish()
            #expect(handoffs == 1)
        }
    }

    @Test("The fuse passes overhead, sparks pass either ear, and embers recede behind the listener")
    func burnPositions() {
        typealias Source = FlashpaperSpatialBurn.Source
        #expect(Source.strike.position(at: 0.06).z < 0)
        #expect(Source.fuse.position(at: 0.15).z < 0)
        #expect(Source.fuse.position(at: 0.64).y > 0.95)
        #expect(Source.fuse.position(at: 0.9).z > 0)
        #expect(Source.sparksLeft.position(at: 0.45).x < 0)
        #expect(Source.sparksRight.position(at: 0.45).x > 0)
        for source in [Source.sparksLeft, .sparksRight] {
            #expect(source.position(at: 0.2).z < 0)
            #expect(source.position(at: 0.8).z > 0)
        }
        for source in [Source.embersLeft, .embersRight] {
            #expect(source.position(at: 0.95).z > source.position(at: 0.5).z)
        }
    }

    @Test("The bundled mono sources render a clear stereo burn that fades with the animation")
    func renderSpatialBurn() async throws {
        let burn = try await FlashpaperSpatialBurn.load()
        let engine = burn.engine
        let sources = engine.attachedNodes.compactMap { $0 as? AVAudioPlayerNode }
        #expect(sources.count == FlashpaperSpatialBurn.Source.allCases.count)
        for source in sources {
            #expect(source.outputFormat(forBus: 0).channelCount == 1)
            #expect(engine.outputConnectionPoints(for: source, outputBus: 0).first?.node === burn.environment)
        }

        let format = try #require(AVAudioFormat(standardFormatWithSampleRate: 44100, channels: 2))
        let frames = AVAudioFrameCount(format.sampleRate / 60)
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
        burn.environment.outputType = .headphones
        try engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: frames)
        defer { burn.stop() }
        try burn.start()
        try burn.play()

        var peak: Float = 0
        var difference: Float = 0
        var mono: Float = 0
        var tail: Float = 0
        for frame in 0 ..< Int(FlashpaperRenderer.duration * 60) {
            burn.followPlayback()
            if frame == 38 {
                #expect(sources.contains { $0.position.y > 0.95 && abs($0.position.x) < 0.2 })
            }
            let status = try engine.renderOffline(frames, to: buffer)
            try #require(status == .success)
            let channels = try #require(buffer.floatChannelData)
            for index in 0 ..< Int(buffer.frameLength) {
                let left = channels[0][index]
                let right = channels[1][index]
                let amplitude = max(abs(left), abs(right))
                peak = max(peak, amplitude)
                difference += abs(left - right)
                mono += abs(left + right)
                if frame >= 69 { tail = max(tail, amplitude) }
            }
        }
        #expect(peak > 0.02 && peak < 1)
        #expect(difference > mono * 0.05)
        #expect(mono > difference * 0.5)
        #expect(tail < peak * 0.01)
    }

    @Test("The stereo fallback has distinct channels and ends before the embers disappear")
    func soundLength() throws {
        let file = try #require(Bundle.main.url(forResource: "FlashBurn", withExtension: "wav"))
        let player = try AVAudioPlayer(contentsOf: file)
        #expect(player.numberOfChannels == 2)
        let audio = try AVAudioFile(forReading: file)
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: audio.processingFormat,
                                                  frameCapacity: AVAudioFrameCount(audio.length)))
        try audio.read(into: buffer)
        try #require(buffer.format.channelCount == 2)
        let channels = try #require(buffer.floatChannelData)
        let frames = 0 ..< Int(buffer.frameLength)
        #expect(frames.contains { abs(channels[0][$0] - channels[1][$0]) > 0.01 })
        #expect(player.duration > 0.8 && player.duration < FlashpaperRenderer.duration)
        #expect(FlashpaperRenderer.duration < 2)
    }
}
