// FlashpaperLaunchView.swift
// Copyright (c) 2026 Flashpaper, LLC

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

/// Keep the burn on the user's audio route and respect Silent Mode.
/// The camera can prepare video while we wait to hand off the shared audio session.
final class FlashpaperLaunchSound {
    private(set) static weak var current: FlashpaperLaunchSound?
    private var spatial: FlashpaperSpatialBurn?
    private var fallback: AVAudioPlayer?
    private var fadingFallback = false
    var onFinish: (() -> Void)?

    init() {
        Self.current = self
    }

    func loadSpatialAudio() async {
        guard !AVAudioSession.sharedInstance().isOtherAudioPlaying else { return }
        do {
            let burn = try await FlashpaperSpatialBurn.load()
            guard !Task.isCancelled, Self.current === self else { return }
            spatial = burn
        } catch is CancellationError {
            return
        } catch {
            AppLogger.avFoundation.notice("Spatial burn unavailable: \(error.localizedDescription, privacy: .public)")
        }
    }

    func prepare() {
        let session = AVAudioSession.sharedInstance()
        guard !session.isOtherAudioPlaying,
              session.category == .soloAmbient || session.category == .ambient else {
            finish()
            return
        }
        do {
            if session.category == .soloAmbient { try session.setCategory(.ambient) }
        } catch {
            AppLogger.avFoundation.notice("Launch audio unavailable: \(error.localizedDescription, privacy: .public)")
            finish()
            return
        }
        if let spatial {
            do {
                try spatial.start()
                return
            } catch {
                AppLogger.avFoundation.notice("Spatial engine unavailable: \(error.localizedDescription, privacy: .public)")
            }
        }
        prepareFallback()
    }

    private func prepareFallback() {
        spatial?.stop()
        spatial = nil
        guard let url = Bundle.main.url(forResource: "FlashBurn", withExtension: "wav"),
              let player = try? AVAudioPlayer(contentsOf: url), player.prepareToPlay() else {
            finish()
            return
        }
        fallback = player
    }

    func play() {
        guard !AVAudioSession.sharedInstance().isOtherAudioPlaying else {
            finish()
            return
        }
        if let spatial {
            do {
                try spatial.play()
                return
            } catch {
                AppLogger.avFoundation.notice("Spatial playback failed: \(error.localizedDescription, privacy: .public)")
                prepareFallback()
            }
        }
        if fallback?.play() != true { finish() }
    }

    /// Leave the whole tail audible during onboarding. If the camera is waiting,
    /// fade before enabling the shutter so the microphone never picks up the cue.
    func update(timeUntilInteraction remaining: TimeInterval) {
        spatial?.followPlayback()
        guard onFinish != nil else { return }
        if remaining <= 0 {
            finish()
        } else if remaining < 0.06 {
            spatial?.environment.outputVolume = Float(remaining / 0.06)
            if let fallback, !fadingFallback {
                fadingFallback = true
                fallback.setVolume(0, fadeDuration: remaining)
            }
        }
    }

    func finish() {
        spatial?.stop()
        spatial = nil
        fallback?.stop()
        fallback = nil
        if Self.current === self { Self.current = nil }
        let completion = onFinish
        onFinish = nil
        completion?()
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
    private var sound: FlashpaperLaunchSound?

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
            let sound = FlashpaperLaunchSound()
            self.sound = sound
            preparation = Task.detached(priority: .userInitiated) { [weak self] in
                async let audio: Void = sound.loadSpatialAudio()
                let renderer = try? await FlashpaperRenderer.prepare(paper: paper)
                await audio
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
        sound?.prepare()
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
                    self.sound?.play()
                }
            }
        }
        let timeUntilInteraction = 0.86 - elapsed
        sound?.update(timeUntilInteraction: timeUntilInteraction)
        if timeUntilInteraction <= 0 { isUserInteractionEnabled = false }
        command.present(drawable)
        command.commit()
        feedback.update(at: elapsed)
    }

    private func dissolve() {
        sound?.finish()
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
        sound?.finish()
        sound = nil
        removeFromSuperview()
    }
}

/// A silent, accelerated burn. Mask the entire deck together so a queued tap
/// never shows through and AVPlayerLayer can keep displaying its last frame.
final class FlashpaperCardDissolve {
    static let duration = 0.52

    private enum State {
        case idle(suspended: Bool)
        case running(start: CFTimeInterval)
        case paused(elapsed: CFTimeInterval)
    }

    private let reveal = CAMetalLayer()
    private let flames = CAMetalLayer()
    private let now: () -> CFTimeInterval
    private var renderer: FlashpaperRenderer?
    private var link: CADisplayLink?
    private weak var stack: UIView?
    private var completion: (() -> Void)?
    private var state: State = .idle(suspended: false)

    var isRenderingSuspended: Bool {
        switch state {
        case let .idle(suspended): suspended
        case .running: false
        case .paused: true
        }
    }
    var isDisplayLinkPaused: Bool? { link?.isPaused }
    var hasPreparedRenderer: Bool { renderer != nil }

    private var allowsFire: Bool {
        !UIAccessibility.isReduceMotionEnabled && !MADimFlashingLightsEnabled()
    }

    init(now: @escaping () -> CFTimeInterval = CACurrentMediaTime) {
        self.now = now
        NotificationCenter.default.addObserver(self, selector: #selector(suspendForBackground),
                                               name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(suspendForBackground),
                                               name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(resumeFromBackground),
                                               name: UIApplication.didBecomeActiveNotification, object: nil)
        // Warm up once per viewing session. An immediate Back never waits for the GPU.
        guard allowsFire else { return }
        Task { [weak self] in
            let renderer = try? await FlashpaperRenderer.prepare(paper: nil)
            self?.renderer = renderer
        }
    }

    isolated deinit {
        link?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    @objc func suspendForBackground() {
        switch state {
        case .idle(suspended: true), .paused:
            return
        case .idle(suspended: false):
            state = .idle(suspended: true)
        case let .running(start):
            state = .paused(elapsed: max(0, now() - start))
            link?.isPaused = true
        }
    }

    @objc func resumeFromBackground() {
        switch state {
        case .idle(suspended: false), .running:
            return
        case .idle(suspended: true):
            state = .idle(suspended: false)
        case let .paused(elapsed):
            state = .running(start: now() - max(0, elapsed))
            link?.isPaused = false
        }
    }

    func run(on stack: UIView, completion: @escaping () -> Void) {
        guard let host = stack.superview, stack.window != nil, !stack.bounds.isEmpty else {
            completion()
            return
        }
        guard allowsFire, let renderer else {
            UIView.animate(withDuration: 0.18, delay: 0, options: .curveEaseOut) {
                stack.alpha = 0
            } completion: { _ in completion() }
            return
        }

        link?.invalidate()
        self.stack = stack
        self.completion = completion
        let scale = min(stack.traitCollection.displayScale, 1400 / max(stack.bounds.width, stack.bounds.height))
        let size = CGSize(width: (stack.bounds.width * scale).rounded(), height: (stack.bounds.height * scale).rounded())
        for layer in [reveal, flames] {
            layer.isOpaque = false
            layer.device = renderer.device
            layer.frame = layer === reveal ? stack.bounds : stack.frame
            layer.drawableSize = size
            layer.presentsWithTransaction = true
        }
        host.layer.addSublayer(flames)
        let link = CADisplayLink(target: self, selector: #selector(draw(_:)))
        self.link = link
        switch state {
        case .idle(suspended: true), .paused:
            state = .paused(elapsed: 0)
            link.isPaused = true
        case .idle(suspended: false), .running:
            state = .running(start: now())
            link.isPaused = false
        }
        link.add(to: .main, forMode: .common)
    }

    @objc private func draw(_ link: CADisplayLink) {
        guard case let .running(start) = state else { return }
        let progress = max(0, (link.targetTimestamp - start) / Self.duration)
        guard progress < 1, let stack, stack.window != nil, let renderer else {
            finish()
            return
        }
        let time = Float(progress * FlashpaperRenderer.duration)
        guard let light = flames.nextDrawable(), let mask = reveal.nextDrawable(),
              let command = renderer.draw(to: light.texture, time: time, mask: mask.texture) else { return }

        // Present together: the live edge and its glow must never be a frame apart.
        command.commit()
        command.waitUntilScheduled()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if stack.layer.mask == nil { stack.layer.mask = reveal }
        mask.present()
        light.present()
        CATransaction.commit()
    }

    private func finish() {
        link?.invalidate()
        link = nil
        state = .idle(suspended: false)
        stack?.isHidden = true
        stack?.layer.mask = nil
        flames.removeFromSuperlayer()
        completion?()
        completion = nil
    }
}

nonisolated struct FlashpaperRenderer {
    static let duration = 1.26
    let device: MTLDevice
    private let queue: MTLCommandQueue
    private let paper: MTLTexture?
    private let cardSeed: Float
    private let fire: MTLTexture
    private let burn: MTLRenderPipelineState
    private let embers: MTLRenderPipelineState

    @concurrent
    static func prepare(paper: CGImage?, cardSeed: Float = .random(in: 1 ... 65536)) async throws -> sending Self? {
        try build(paper: paper, cardSeed: cardSeed)
    }

    private static func build(paper: CGImage?, cardSeed: Float) throws -> Self? {
        guard let device = MTLCreateSystemDefaultDevice(), let queue = device.makeCommandQueue(),
              let library = device.makeDefaultLibrary(),
              let fireURL = Bundle.main.url(forResource: "Fire", withExtension: "png") else { return nil }
        func pipeline(_ name: String, blend: Bool) throws -> MTLRenderPipelineState {
            let descriptor = MTLRenderPipelineDescriptor()
            descriptor.vertexFunction = library.makeFunction(name: blend ? "emberVertex" : "paperVertex")
            descriptor.fragmentFunction = library.makeFunction(name: name + "Fragment")
            let color = MTLRenderPipelineColorAttachmentDescriptor()
            color.pixelFormat = .bgra8Unorm
            color.isBlendingEnabled = blend
            color.sourceRGBBlendFactor = .one
            color.sourceAlphaBlendFactor = .one
            color.destinationRGBBlendFactor = .oneMinusSourceAlpha
            color.destinationAlphaBlendFactor = .oneMinusSourceAlpha
            descriptor.colorAttachments[0] = color
            if paper == nil {
                descriptor.colorAttachments[1].pixelFormat = .bgra8Unorm
                if blend { descriptor.colorAttachments[1].writeMask = [] }
            }
            return try device.makeRenderPipelineState(descriptor: descriptor)
        }
        let loader = MTKTextureLoader(device: device)
        let options: [MTKTextureLoader.Option: Any] = [.SRGB: false, .origin: MTKTextureLoader.Origin.topLeft]
        return try Self(device: device, queue: queue,
                        paper: paper.map { try loader.newTexture(cgImage: $0, options: options) },
                        cardSeed: cardSeed, fire: loader.newTexture(URL: fireURL, options: options),
                        burn: pipeline(paper == nil ? "card" : "paper", blend: false), embers: pipeline("ember", blend: true))
    }

    func draw(to target: MTLTexture, time: Float, mask: MTLTexture? = nil) -> MTLCommandBuffer? {
        guard (paper == nil) == (mask != nil) else { return nil }
        let pass = MTLRenderPassDescriptor()
        if let mask {
            pass.colorAttachments[1].texture = mask
            pass.colorAttachments[1].loadAction = .dontCare
            pass.colorAttachments[1].storeAction = .store
        }
        pass.colorAttachments[0].texture = target
        pass.colorAttachments[0].loadAction = .dontCare
        pass.colorAttachments[0].storeAction = .store
        guard let command = queue.makeCommandBuffer(),
              let encoder = command.makeRenderCommandEncoder(descriptor: pass) else { return nil }
        let aspectOrSeed = paper.map { Float($0.width) / Float($0.height) } ?? -cardSeed
        var frame = SIMD4<Float>(Float(target.width), Float(target.height), time, aspectOrSeed)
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
