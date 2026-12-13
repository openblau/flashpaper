// FlashpaperLaunchAudio.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFAudio
import Foundation

/// A single burn. Each mono track starts at the same sample, including its leading silence.
final nonisolated class FlashpaperSpatialBurn {
    enum Source: String, CaseIterable {
        case strike = "Strike"
        case fuse = "Fuse"
        case flame = "Flame"
        case flameLeft = "FlameLeft", flameRight = "FlameRight"
        case sparksLeft = "SparksLeft", sparksRight = "SparksRight"
        case embersLeft = "EmbersLeft", embersRight = "EmbersRight"

        // Meters relative to the starting head pose. Negative z is in front.
        func position(at time: Float) -> AVAudio3DPoint {
            switch self {
            case .strike:
                return .init(x: 0, y: -0.16, z: -0.85)
            case .fuse:
                let angle = min(1, max(0, (time - 0.13) / 0.77)) * 2.35
                return .init(x: 0.12 * sin(2 * angle), y: sin(angle), z: -cos(angle))
            case .flame:
                return .init(x: 0, y: -0.3, z: -0.94)
            case .flameLeft, .flameRight:
                return .init(x: self == .flameLeft ? -1 : 1, y: 0, z: -0.22)
            case .sparksLeft, .sparksRight:
                let left = self == .sparksLeft
                let pass = min(1, max(0, (time - (left ? 0.14 : 0.24)) / 0.54))
                return .init(x: left ? -0.82 : 0.82, y: 0.38 * sin(.pi * pass), z: 1.8 * pass - 0.92)
            case .embersLeft, .embersRight:
                let drift = max(0, time - 0.43)
                return .init(x: self == .embersLeft ? -0.76 : 0.76, y: 0.48 + drift, z: 0.8 + 1.6 * drift)
            }
        }
    }

    let engine = AVAudioEngine()
    let environment = AVAudioEnvironmentNode()
    private var voices: [(Source, AVAudioPlayerNode)] = []

    @concurrent
    static func load() async throws -> sending FlashpaperSpatialBurn {
        guard let directory = Bundle.main.url(forResource: "FlashBurnSources", withExtension: nil) else {
            throw CocoaError(.fileNoSuchFile)
        }
        return try FlashpaperSpatialBurn(directory: directory)
    }

    init(directory: URL) throws {
        engine.attach(environment)
        environment.distanceAttenuationParameters.referenceDistance = 1
        environment.distanceAttenuationParameters.rolloffFactor = 0.7
        environment.reverbParameters.loadFactoryReverbPreset(.smallRoom)
        environment.reverbParameters.enable = true

        // Keep the entire spatial mix at the source rate. Only the final mixer
        // needs to convert for a different device sample rate.
        guard let stereo = AVAudioFormat(standardFormatWithSampleRate: 44100, channels: 2) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        try connect(environment, to: engine.mainMixerNode, format: stereo)
        for source in Source.allCases {
            try Task.checkCancellation()
            let url = directory.appendingPathComponent(source.rawValue).appendingPathExtension("wav")
            let file = try AVAudioFile(forReading: url)
            let format = file.processingFormat
            guard format.channelCount == 1, format.sampleRate == stereo.sampleRate,
                  file.length > 0, file.length < 2 * Int64(stereo.sampleRate),
                  let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(file.length))
            else {
                throw CocoaError(.fileReadCorruptFile)
            }
            try file.read(into: buffer)

            let voice = AVAudioPlayerNode()
            engine.attach(voice)
            try connect(voice, to: environment, format: format)
            voice.sourceMode = .pointSource
            voice.renderingAlgorithm = .auto
            voice.reverbBlend = 0.06
            voice.position = source.position(at: 0)
            voice.scheduleBuffer(buffer)
            voices.append((source, voice))
        }
    }

    private func connect(_ node: AVAudioNode, to destination: AVAudioNode, format: AVAudioFormat) throws {
        if #available(iOS 27, macOS 27, *) {
            try engine.connectNode(node, to: destination, format: format)
        } else {
            engine.connect(node, to: destination, format: format)
        }
    }

    func start() throws {
        if !engine.isInManualRenderingMode {
            let output = engine.outputNode.outputFormat(forBus: 0)
            guard output.channelCount > 0, output.sampleRate > 0 else { throw CocoaError(.featureUnsupported) }
            environment.isListenerHeadTrackingEnabled = true
        }
        engine.prepare()
        try engine.start()
    }

    func play() throws {
        guard engine.isRunning else { throw CocoaError(.featureUnsupported) }
        // One shared host timestamp keeps all the sources sample-aligned.
        let start = engine.isInManualRenderingMode ? nil :
            AVAudioTime(hostTime: mach_absolute_time() + AVAudioTime.hostTime(forSeconds: 0.008))
        for (_, voice) in voices {
            if #available(iOS 27, macOS 27, *) {
                try voice.playAudio(at: start)
            } else {
                voice.play(at: start)
            }
        }
    }

    // Follow the audio clock, even when a display frame is dropped.
    func followPlayback() {
        // Before the first render, lastRenderTime may have no valid clock.
        guard let voice = voices.first?.1, voice.isPlaying, let renderTime = voice.lastRenderTime,
              renderTime.isSampleTimeValid || renderTime.isHostTimeValid,
              let time = voice.playerTime(forNodeTime: renderTime),
              time.isSampleTimeValid, time.sampleRate > 0 else { return }
        let elapsed = Float(Double(time.sampleTime) / time.sampleRate)
        for (source, player) in voices {
            player.position = source.position(at: elapsed)
        }
    }

    func stop() {
        engine.stop()
        for (_, voice) in voices {
            voice.stop()
        }
    }
}
