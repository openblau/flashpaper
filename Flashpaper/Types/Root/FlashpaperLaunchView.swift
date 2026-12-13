// FlashpaperLaunchView.swift
// Copyright (c) 2026 Flashpaper, LLC

import AudioToolbox
import AVFAudio
import CoreHaptics
import MediaAccessibility
import MetalKit
import os
import UIKit

/// A single hardware-timed burn, independent of frame rate and the sound effect.
final class FlashpaperFeedback {
    enum State { case preparing, ready, playing, finished, fallback, failed, stopped }

    private(set) var state = State.preparing
    private var engine: CHHapticEngine?
    private var player: (any CHHapticAdvancedPatternPlayer)?

    static func pattern() throws -> CHHapticPattern {
        let ignition = CHHapticEvent(eventType: .hapticTransient, parameters: [
            CHHapticEventParameter(parameterID: .hapticIntensity, value: 0.68),
            CHHapticEventParameter(parameterID: .hapticSharpness, value: 0.42)
        ], relativeTime: 0)
        let rumble = CHHapticEvent(eventType: .hapticContinuous, parameters: [
            CHHapticEventParameter(parameterID: .hapticIntensity, value: 0.75),
            CHHapticEventParameter(parameterID: .hapticSharpness, value: 0.18)
        ], relativeTime: 0, duration: 0.78)
        // Ease into a low rumble, then let it die with the last edge.
        let intensity = CHHapticParameterCurve(parameterID: .hapticIntensityControl, controlPoints: [
            .init(relativeTime: 0, value: 0.82),
            .init(relativeTime: 0.06, value: 0.95),
            .init(relativeTime: 0.12, value: 0.82),
            .init(relativeTime: 0.23, value: 1),
            .init(relativeTime: 0.38, value: 0.76),
            .init(relativeTime: 0.50, value: 0.96),
            .init(relativeTime: 0.61, value: 0.8),
            .init(relativeTime: 0.66, value: 0.88),
            .init(relativeTime: 0.78, value: 0)
        ], relativeTime: 0)
        return try CHHapticPattern(events: [ignition, rumble], parameterCurves: [intensity])
    }

    func prepare() async {
        guard state == .preparing else { return }
        guard CHHapticEngine.capabilitiesForHardware().supportsHaptics else {
            state = .fallback
            return
        }
        do {
            let engine = try CHHapticEngine()
            engine.playsHapticsOnly = true
            self.engine = engine
            try await engine.start()
            guard state == .preparing else {
                if state != .stopped { try? await engine.stop() }
                return
            }
            let player = try engine.makeAdvancedPlayer(with: Self.pattern())
            player.completionHandler = { @Sendable [weak self] error in
                Task { @MainActor in
                    guard let self, self.state == .playing else { return }
                    if let error {
                        AppLogger.avFoundation.notice(
                            "Burn vibration interrupted: \(error.localizedDescription, privacy: .public)"
                        )
                    }
                    self.state = error == nil ? .finished : .failed
                }
            }
            self.player = player
            state = .ready
        } catch {
            guard state == .preparing else { return }
            AppLogger.avFoundation.notice("Burn vibration unavailable: \(error.localizedDescription, privacy: .public)")
            state = .fallback
        }
    }

    func update(at time: TimeInterval) {
        guard time >= 0.07 else { return }
        // Never start a full rumble late in the reveal if the driver took too long.
        if state == .preparing, time < 0.22 { return }
        if state == .ready, let player, time < 0.22 {
            do {
                try player.start(atTime: CHHapticTimeImmediate)
                state = .playing
                return
            } catch {
                AppLogger.avFoundation.notice("Burn vibration failed: \(error.localizedDescription, privacy: .public)")
            }
        }
        guard state == .preparing || state == .ready || state == .fallback else { return }
        state = .failed
        if time < 0.4 { Haptics.play(.paperIgnition) }
    }

    func stop() {
        state = .stopped
        try? player?.stop(atTime: CHHapticTimeImmediate)
        engine?.stop(completionHandler: nil)
        player = nil
        engine = nil
    }
}

/// Continues the system launch sheet on top of the real interface while the camera starts.
final class FlashpaperLaunchView: UIView {
    private let sheet = UIImageView()
    private let surface = CAMetalLayer()
    private var renderer: FlashpaperRenderer?
    private var displayLink: CADisplayLink?
    private var preparation: Task<Void, Never>?
    private var deadline: Task<Void, Never>?
    private var ignition: CFTimeInterval?
    private let feedback = FlashpaperFeedback()
    private var sound: SystemSoundID = 0

    init(frame: CGRect, appearance: UIUserInterfaceStyle) {
        super.init(frame: frame)
        autoresizingMask = [.flexibleWidth, .flexibleHeight]
        accessibilityElementsHidden = true
        // Full-screen presentations during account restoration must stay behind the paper.
        layer.zPosition = 1
        sheet.frame = bounds
        sheet.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        sheet.contentMode = .scaleAspectFill
        sheet.clipsToBounds = true
        // Flashpaper's controls force dark appearance. The launch storyboard follows the device.
        let traits = UITraitCollection(userInterfaceStyle: appearance)
        if let pixels = UIImage(named: "FlashpaperSheet", in: .main, compatibleWith: traits)?.cgImage {
            sheet.image = UIImage(cgImage: pixels)
        }
        addSubview(sheet)
        surface.isOpaque = false
        surface.pixelFormat = .bgra8Unorm
        layer.addSublayer(surface)

        // Load the textures and compile the pipelines while UIKit builds the first screen.
        if !UIAccessibility.isReduceMotionEnabled, !MADimFlashingLightsEnabled(),
           let paper = sheet.image?.cgImage {
            preparation = Task.detached(priority: .userInitiated) { [weak self] in
                let renderer = try? await FlashpaperRenderer.prepare(paper: paper)
                await self?.prepared(renderer)
            }
        }
    }

    required init?(coder _: NSCoder) { nil }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard !bounds.isEmpty else { return }
        let scale = min(traitCollection.displayScale, 1800 / max(bounds.width, bounds.height))
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        surface.frame = bounds
        surface.drawableSize = CGSize(width: (bounds.width * scale).rounded(),
                                      height: (bounds.height * scale).rounded())
        CATransaction.commit()
    }

    func start() {
        guard deadline == nil, superview != nil else { return }
        superview?.bringSubviewToFront(self)
        // Bound the whole transition, including driver setup on a cold device.
        deadline = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(1650))
            guard !Task.isCancelled else { return }
            self?.finish()
        }
        if preparation == nil { beginAnimation() }
    }

    private func prepared(_ renderer: sending FlashpaperRenderer?) {
        guard !Task.isCancelled else { return }
        preparation = nil
        self.renderer = renderer
        if deadline != nil { beginAnimation() }
    }

    private func beginAnimation() {
        guard let renderer, !UIAccessibility.isReduceMotionEnabled, !MADimFlashingLightsEnabled() else {
            dissolve()
            return
        }
        surface.device = renderer.device
        Task { [feedback] in await feedback.prepare() }
        let link = CADisplayLink(target: self, selector: #selector(drawFrame(_:)))
        link.preferredFrameRateRange = CAFrameRateRange(minimum: 30, maximum: 60, preferred: 60)
        displayLink = link
        link.add(to: .main, forMode: .common)
    }

    @objc private func drawFrame(_ link: CADisplayLink) {
        guard let renderer, window != nil else {
            finish()
            return
        }
        let elapsed = link.targetTimestamp - (ignition ?? link.targetTimestamp)
        guard elapsed < FlashpaperRenderer.duration else {
            finish()
            return
        }
        guard let drawable = surface.nextDrawable(),
              let command = renderer.draw(to: drawable.texture, time: Float(elapsed)) else { return }
        if ignition == nil {
            ignition = link.targetTimestamp
            // Keep the UIKit sheet in place until the GPU finishes its matching first frame.
            command.addCompletedHandler { [weak self] _ in
                Task { @MainActor in
                    guard let self, self.displayLink != nil else { return }
                    self.sheet.removeFromSuperview()
                    self.playBurn()
                }
            }
        }
        if elapsed >= 0.86 { isUserInteractionEnabled = false }
        command.present(drawable)
        command.commit()
        feedback.update(at: elapsed)
    }

    private func playBurn() {
        // System sounds respect the ringer switch without reconfiguring the recording session.
        guard !AVAudioSession.sharedInstance().isOtherAudioPlaying,
              let file = Bundle.main.url(forResource: "FlashBurn", withExtension: "wav"),
              AudioServicesCreateSystemSoundID(file as CFURL, &sound) == kAudioServicesNoError else { return }
        AudioServicesPlaySystemSound(sound)
    }

    private func dissolve() {
        isUserInteractionEnabled = false
        UIView.animate(withDuration: 0.18, animations: { self.alpha = 0 }, completion: { _ in self.finish() })
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        finish()
    }

    func finish() {
        feedback.stop()
        preparation?.cancel()
        deadline?.cancel()
        displayLink?.invalidate()
        displayLink = nil
        renderer = nil
        if sound != 0 {
            AudioServicesDisposeSystemSoundID(sound)
            sound = 0
        }
        removeFromSuperview()
    }
}

nonisolated struct FlashpaperRenderer {
    static let duration = 1.26
    let device: MTLDevice
    private let queue: MTLCommandQueue
    private let paper: MTLTexture
    private let fire: MTLTexture
    private let burn: MTLRenderPipelineState
    private let embers: MTLRenderPipelineState

    @concurrent
    static func prepare(paper: CGImage) async throws -> sending Self? {
        try build(paper: paper)
    }

    private static func build(paper: CGImage) throws -> Self? {
        guard let device = MTLCreateSystemDefaultDevice(), let queue = device.makeCommandQueue(),
              let library = device.makeDefaultLibrary(),
              let fireURL = Bundle.main.url(forResource: "Fire", withExtension: "png") else { return nil }
        func pipeline(_ name: String, blend: Bool) throws -> MTLRenderPipelineState {
            let descriptor = MTLRenderPipelineDescriptor()
            descriptor.vertexFunction = library.makeFunction(name: name + "Vertex")
            descriptor.fragmentFunction = library.makeFunction(name: name + "Fragment")
            let color = MTLRenderPipelineColorAttachmentDescriptor()
            color.pixelFormat = .bgra8Unorm
            color.isBlendingEnabled = blend
            color.sourceRGBBlendFactor = .one
            color.sourceAlphaBlendFactor = .one
            color.destinationRGBBlendFactor = .oneMinusSourceAlpha
            color.destinationAlphaBlendFactor = .oneMinusSourceAlpha
            descriptor.colorAttachments[0] = color
            return try device.makeRenderPipelineState(descriptor: descriptor)
        }
        let loader = MTKTextureLoader(device: device)
        let options: [MTKTextureLoader.Option: Any] = [.SRGB: false, .origin: MTKTextureLoader.Origin.topLeft]
        return try Self(device: device, queue: queue,
                        paper: loader.newTexture(cgImage: paper, options: options),
                        fire: loader.newTexture(URL: fireURL, options: options),
                        burn: pipeline("paper", blend: false), embers: pipeline("ember", blend: true))
    }

    func draw(to target: MTLTexture, time: Float) -> MTLCommandBuffer? {
        let pass = MTLRenderPassDescriptor()
        pass.colorAttachments[0].texture = target
        pass.colorAttachments[0].loadAction = .dontCare
        pass.colorAttachments[0].storeAction = .store
        guard let command = queue.makeCommandBuffer(),
              let encoder = command.makeRenderCommandEncoder(descriptor: pass) else { return nil }
        var frame = SIMD4<Float>(Float(target.width), Float(target.height),
                                 time, Float(paper.width) / Float(paper.height))
        encoder.setFragmentBytes(&frame, length: MemoryLayout.size(ofValue: frame), index: 0)
        encoder.setFragmentTexture(paper, index: 0)
        encoder.setFragmentTexture(fire, index: 1)
        encoder.setRenderPipelineState(burn)
        encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
        encoder.setRenderPipelineState(embers)
        encoder.setVertexBytes(&frame, length: MemoryLayout.size(ofValue: frame), index: 0)
        encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4, instanceCount: 156)
        encoder.endEncoding()
        return command
    }
}
