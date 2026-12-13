// Haptics.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

@MainActor
final class Haptics {
    enum Cue: Equatable {
        case tap, selection, cancel
        case paperIgnition
        case shutter, recordingStarted, recordingEnding, recordingStopped, send
        case pluck, drag(CGFloat), threshold, flick, settle
        case success, warning, error
    }

    private static var current: Haptics?
    private weak var window: UIWindow?
    private let light: UIImpactFeedbackGenerator
    private let soft: UIImpactFeedbackGenerator
    private let medium: UIImpactFeedbackGenerator
    private let rigid: UIImpactFeedbackGenerator
    private let selection: UISelectionFeedbackGenerator
    private let notification: UINotificationFeedbackGenerator

    private init(window: UIWindow) {
        self.window = window
        light = UIImpactFeedbackGenerator(style: .light, view: window)
        soft = UIImpactFeedbackGenerator(style: .soft, view: window)
        medium = UIImpactFeedbackGenerator(style: .medium, view: window)
        rigid = UIImpactFeedbackGenerator(style: .rigid, view: window)
        selection = UISelectionFeedbackGenerator(view: window)
        notification = UINotificationFeedbackGenerator(view: window)
    }

    // The window keeps the same generators available across presentation transitions.
    static func install(in window: UIWindow) {
        current = Haptics(window: window)
    }

    static func prepareCardImpact() {
        current?.rigid.prepare()
    }

    static func play(_ cue: Cue) {
        guard let current, current.window?.windowScene?.activationState == .foregroundActive else { return }
        switch cue {
        case .tap:
            current.light.impactOccurred(intensity: 0.55)
        case .selection:
            current.selection.selectionChanged()
        case .cancel:
            current.soft.impactOccurred(intensity: 0.7)
        case .paperIgnition:
            current.medium.impactOccurred(intensity: 0.65)
        case .shutter:
            current.rigid.impactOccurred(intensity: 0.85)
        case .recordingStarted:
            current.medium.impactOccurred()
        case .recordingEnding:
            current.light.impactOccurred(intensity: 0.45)
        case .recordingStopped:
            current.rigid.impactOccurred(intensity: 0.65)
        case .send:
            current.light.impactOccurred()
            current.notification.prepare()
        case .pluck, .settle:
            current.rigid.impactOccurred(intensity: 0.65)
        case let .drag(intensity):
            current.soft.impactOccurred(intensity: intensity)
            current.soft.prepare()
            current.rigid.prepare()
        case .threshold:
            current.rigid.impactOccurred(intensity: 0.55)
            current.medium.prepare()
        case .flick:
            current.medium.impactOccurred(intensity: 0.85)
        case .success:
            current.notification.notificationOccurred(.success)
        case .warning:
            current.notification.notificationOccurred(.warning)
        case .error:
            current.notification.notificationOccurred(.error)
        }
    }

    static func confirm(_ succeeded: Bool) {
        play(succeeded ? .success : .error)
    }
}
