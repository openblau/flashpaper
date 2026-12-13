// DrawingToolsView.swift
// Copyright (c) 2026 Flashpaper, LLC

import PencilKit
import UIKit

final class NonFocusingCanvasView: PKCanvasView {
    override var canBecomeFirstResponder: Bool { false }
    override var canBecomeFocused: Bool { false }
}

/// The custom input views share the keyboard's docked silhouette.
class CameraInputPanel: UIView {
    override init(frame: CGRect) {
        super.init(frame: frame)
        autoresizingMask = .flexibleWidth
        backgroundColor = .secondarySystemBackground
        layer.cornerCurve = .continuous
        cornerConfiguration = .uniformEdges(topRadius: .fixed(34), bottomRadius: .containerConcentric(minimum: 34))
        clipsToBounds = true
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
}

/// The camera keeps this input view across mode changes so the next stroke
/// uses the same pen, even after visiting Text or Music.
final class DrawingToolsView: CameraInputPanel {
    private let widths: [CGFloat] = [1, 6, 12, 18, 25]
    private let sizePicker = UISegmentedControl()
    private let colors = [
        Swatch("White", .white), Swatch("Red", .systemRed),
        Swatch("Orange", .systemOrange), Swatch("Yellow", .systemYellow),
        Swatch("Black", .black), Swatch("Green", .systemGreen),
        Swatch("Blue", .systemBlue), Swatch("Purple", .systemPurple),
    ]
    private var selectedColor: Swatch
    private let onChange: (PKInkingTool) -> Void

    var pen: PKInkingTool {
        // The camera canvas uses light traits even when the tools appear in dark mode.
        let color = selectedColor.color.resolvedColor(with: traitCollection)
        return PKInkingTool(.pen, color: color.withAlphaComponent(0.8), width: widths[sizePicker.selectedSegmentIndex])
    }

    init(onChange: @escaping (PKInkingTool) -> Void) {
        self.onChange = onChange
        selectedColor = colors[0]
        super.init(frame: .zero)

        for (index, width) in widths.enumerated() {
            let diameter = max(4, width)
            let size = CGSize(width: diameter, height: diameter)
            let image = UIGraphicsImageRenderer(size: size).image { context in
                context.cgContext.fillEllipse(in: CGRect(origin: .zero, size: size))
            }
            image.accessibilityLabel = "Pen, \(Int(width)) points"
            sizePicker.insertSegment(with: image, at: index, animated: false)
        }
        sizePicker.selectedSegmentIndex = 2
        sizePicker.addTarget(self, action: #selector(penDidChange), for: .valueChanged)
        selectedColor.isSelected = true
        for button in colors {
            button.addTarget(self, action: #selector(selectColor), for: .touchUpInside)
        }

        let topColors = UIStackView(arrangedSubviews: Array(colors.prefix(4)))
        let bottomColors = UIStackView(arrangedSubviews: Array(colors.suffix(4)))
        topColors.distribution = .fillEqually
        bottomColors.distribution = .fillEqually
        let rows = UIStackView(arrangedSubviews: [sizePicker, topColors, bottomColors])
        rows.axis = .vertical
        rows.spacing = 12
        rows.translatesAutoresizingMaskIntoConstraints = false
        rows.setCustomSpacing(24, after: sizePicker)
        topColors.heightAnchor.constraint(equalTo: bottomColors.heightAnchor).isActive = true
        addSubview(rows)

        let guide = safeAreaLayoutGuide
        let width = rows.widthAnchor.constraint(equalTo: guide.widthAnchor, constant: -40)
        let height = rows.heightAnchor.constraint(equalToConstant: 232)
        width.priority = .defaultHigh
        height.priority = .defaultHigh
        NSLayoutConstraint.activate([
            rows.centerXAnchor.constraint(equalTo: guide.centerXAnchor),
            rows.centerYAnchor.constraint(equalTo: guide.centerYAnchor),
            rows.widthAnchor.constraint(lessThanOrEqualToConstant: 420),
            rows.heightAnchor.constraint(lessThanOrEqualTo: guide.heightAnchor, constant: -16),
            sizePicker.heightAnchor.constraint(equalToConstant: 52),
            width, height,
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    @objc private func selectColor(_ swatch: Swatch) {
        guard swatch !== selectedColor else { return }
        selectedColor.isSelected = false
        selectedColor = swatch
        swatch.isSelected = true
        penDidChange()
    }

    @objc private func penDidChange() {
        Haptics.play(.selection)
        onChange(pen)
    }
}

private final class Swatch: UIButton {
    let color: UIColor

    init(_ name: String, _ color: UIColor) {
        self.color = color
        super.init(frame: .zero)
        accessibilityLabel = name
        contentMode = .redraw
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override var isSelected: Bool {
        didSet { setNeedsDisplay() }
    }

    override var isHighlighted: Bool {
        didSet { alpha = isHighlighted ? 0.6 : 1 }
    }

    override func draw(_ rect: CGRect) {
        // The ring and disk share a center even during a keyboard resize.
        let center = CGPoint(x: bounds.midX, y: bounds.midY)
        let radius = max(0, min(25, min(bounds.width, bounds.height) / 2 - 7))
        let circle = UIBezierPath(arcCenter: center, radius: radius, startAngle: 0, endAngle: 2 * .pi, clockwise: true)
        color.setFill()
        circle.fill()
        UIColor.label.withAlphaComponent(0.16).setStroke()
        circle.stroke()
        if isSelected {
            let ring = UIBezierPath(ovalIn: circle.bounds.insetBy(dx: -5, dy: -5))
            ring.lineWidth = 2.5
            UIColor.label.setStroke()
            ring.stroke()
        }
    }
}
