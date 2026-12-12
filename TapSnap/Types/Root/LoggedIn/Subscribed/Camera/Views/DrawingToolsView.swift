// DrawingToolsView.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

final class DrawingToolsView: UIView {
    private let intrinsicHeight: CGFloat
    private let palette: [UIColor] = [
        .white,
        .systemRed,
        .systemOrange,
        .systemYellow,
        .systemGreen,
        .systemBlue,
    ]
    private lazy var colorButtons: [UIButton] = palette.enumerated().map { offset, color in
        let button = UIButton(type: .system)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.layer.cornerRadius = 20
        button.backgroundColor = color
        button.tag = offset
        button.widthAnchor.constraint(equalToConstant: 40).isActive = true
        button.heightAnchor.constraint(equalToConstant: 40).isActive = true
        return button
    }

    private var selectedIndex: Int = 0

    lazy var colorPickerStackView: UIStackView = {
        let sv = UIStackView(arrangedSubviews: colorButtons)
        sv.translatesAutoresizingMaskIntoConstraints = false
        sv.distribution = .equalSpacing
        return sv
    }()

    lazy var selectedRing: UIView = {
        let v = UIView(frame: CGRect(x: 0, y: 0, width: 52, height: 52))
        v.isUserInteractionEnabled = false
        v.layer.cornerRadius = 26
        v.layer.borderWidth = 3
        v.layer.borderColor = UIColor.white.cgColor
        return v
    }()

    init(height: CGFloat) {
        intrinsicHeight = max(180, height - 48.0)
        super.init(frame: CGRect(x: 0, y: 0, width: 0, height: max(180, height - 48.0)))
        autoresizingMask = .flexibleWidth
        backgroundColor = .secondarySystemBackground

        if let index = palette.firstIndex(where: { $0 == Current.drawingColorSubject.value }) {
            selectedIndex = index
        }
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        positionSelectionRing(animated: false)
    }

    override var intrinsicContentSize: CGSize {
        CGSize(width: UIView.noIntrinsicMetric, height: intrinsicHeight)
    }

    private func positionSelectionRing(animated: Bool) {
        guard colorButtons.indices.contains(selectedIndex) else { return }
        let targetButton = colorButtons[selectedIndex]
        let targetCenter = colorPickerStackView.convert(targetButton.center, to: self)
        if animated {
            UIView.animate(withDuration: 0.25) {
                self.selectedRing.center = targetCenter
            }
        } else {
            selectedRing.center = targetCenter
        }
    }

    // MARK: - Actions

    @objc private func selectColorAction(sender: UIButton) {
        guard colorButtons.indices.contains(sender.tag) else { return }
        Haptics.play(.selection)
        selectedIndex = sender.tag
        Current.drawingColorSubject.send(palette[selectedIndex])
        positionSelectionRing(animated: true)
    }
}

// MARK: - ViewBootstrappable

extension DrawingToolsView: ViewBootstrappable {
    func configureButtonTargets() {
        colorButtons.forEach { button in
            button.addTarget(self, action: #selector(selectColorAction), for: .touchUpInside)
        }
    }

    func configureViews() {
        addSubview(colorPickerStackView)
        addSubview(selectedRing)

        NSLayoutConstraint.activate([
            colorPickerStackView.topAnchor.constraint(equalTo: topAnchor, constant: 32),
            colorPickerStackView.heightAnchor.constraint(equalToConstant: 40),
            colorPickerStackView.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            colorPickerStackView.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
        ])
    }
}
