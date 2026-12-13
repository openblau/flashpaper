// CameraEditorBar.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

nonisolated enum EditState: Equatable, Sendable {
    case none
    case keyboard
    case drawing
    case music
}

/// The camera shows these tools bottom to top. The editor shows them left to right.
struct CameraEditorTool {
    let mode: EditState
    let symbol: String
    let label: String
    let color: UIColor

    static let drawing = Self(mode: .drawing, symbol: "scribble", label: "Draw", color: .systemOrange)
    static let music = Self(mode: .music, symbol: "music.note", label: L10n.titleMusicSync, color: .systemRed)
    static let text = Self(mode: .keyboard, symbol: "textbox", label: "Text",
                           color: UIColor(red: 1, green: 0.18, blue: 0.64, alpha: 1))
    static let all = [drawing, music, text]

    var editorIcon: UIImage? {
        let image = UIImage(systemName: symbol)?.withTintColor(.white, renderingMode: .alwaysOriginal)
        image?.accessibilityLabel = label
        return image
    }
}

/// The toolbar tracks the keyboard guide for all three input views.
final class CameraEditorBar: UIStackView {
    private let modes = CameraEditorTool.all.map(\.mode)
    private let selectorControl = UISegmentedControl()

    private let onChange: (EditState) -> Void

    init(musicLabel: String = L10n.titleMusicSync, onChange: @escaping (EditState) -> Void) {
        self.onChange = onChange
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        spacing = 16
        alignment = .center

        for (index, tool) in CameraEditorTool.all.enumerated() {
            let icon = tool.editorIcon
            if tool.mode == .music { icon?.accessibilityLabel = musicLabel }
            selectorControl.insertSegment(with: icon, at: index, animated: false)
        }
        selectorControl.addTarget(self, action: #selector(changeMode), for: .valueChanged)

        var config = UIButton.Configuration.prominentGlass()
        config.title = L10n.titleDone
        config.cornerStyle = .capsule
        let done = UIButton(configuration: config)
        done.addTarget(self, action: #selector(finishEditing), for: .touchUpInside)
        done.setContentCompressionResistancePriority(.required, for: .horizontal)
        addArrangedSubview(selectorControl)
        addArrangedSubview(done)
        done.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        selectorControl.heightAnchor.constraint(equalTo: done.heightAnchor).isActive = true
        isHidden = true
    }

    required init(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    /// Direct entry can precede the first system keyboard notification. Seed the
    /// portrait height for the current window, then use the user's docked keyboard.
    static func panelHeight(in size: CGSize, measuredKeyboard: CGSize?) -> CGFloat {
        if let measuredKeyboard, abs(measuredKeyboard.width - size.width) < 1 {
            return measuredKeyboard.height
        }
        let portraitHeight: CGFloat = size.width >= 414 ? 347 : 328
        return min(portraitHeight, (size.height * 0.5).rounded())
    }

    func show(_ mode: EditState) {
        isHidden = mode == .none
        selectorControl.selectedSegmentIndex = modes.firstIndex(of: mode) ?? UISegmentedControl.noSegment
    }

    @objc private func changeMode() {
        let index = selectorControl.selectedSegmentIndex
        guard modes.indices.contains(index) else { return }
        Haptics.play(.selection)
        onChange(modes[index])
    }

    @objc private func finishEditing() {
        Haptics.play(.tap)
        onChange(.none)
    }
}
