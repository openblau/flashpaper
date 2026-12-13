// MapViewOverlay.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
import CoreLocation
import UIKit

enum PlaybackControls {
    static let size: CGFloat = 48
    static let margin: CGFloat = 20

    static func button(symbol: String, label: String) -> UIButton {
        var config = UIButton.Configuration.glass()
        config.image = UIImage(systemName: symbol)
        config.preferredSymbolConfigurationForImage = .init(pointSize: 19, weight: .medium)
        config.baseForegroundColor = .label
        config.cornerStyle = .capsule
        config.contentInsets = .zero
        let button = UIButton(configuration: config)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.accessibilityLabel = label
        button.widthAnchor.constraint(equalToConstant: size).isActive = true
        button.heightAnchor.constraint(equalToConstant: size).isActive = true
        return button
    }
}

final class PlaybackLocationView: UIVisualEffectView {
    private let place = UILabel()
    private let details = UILabel()

    init() {
        super.init(effect: UIGlassEffect(style: .regular))
        translatesAutoresizingMaskIntoConstraints = false
        cornerConfiguration = .corners(radius: .fixed(18))
        isUserInteractionEnabled = false
        isAccessibilityElement = true
        accessibilityTraits = .staticText
        isHidden = true

        place.font = UIFontMetrics(forTextStyle: .subheadline)
            .scaledFont(for: .systemFont(ofSize: 14, weight: .semibold), maximumPointSize: 18)
        details.font = UIFontMetrics(forTextStyle: .caption1)
            .scaledFont(for: .systemFont(ofSize: 12, weight: .medium), maximumPointSize: 16)
        for label in [place, details] {
            label.textAlignment = .center
            label.adjustsFontForContentSizeCategory = true
            label.adjustsFontSizeToFitWidth = true
            label.minimumScaleFactor = 0.8
            label.lineBreakMode = .byTruncatingTail
            label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        }
        let lines = UIStackView(arrangedSubviews: [place, details])
        lines.translatesAutoresizingMaskIntoConstraints = false
        lines.axis = .vertical
        lines.spacing = 1
        contentView.addSubview(lines)
        NSLayoutConstraint.activate([
            lines.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 12),
            lines.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -12),
            lines.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
        ])
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func configure(playbackMetadata: PlaybackMetadata?) {
        guard let metadata = playbackMetadata else {
            isHidden = true
            accessibilityLabel = nil
            return
        }
        let location = metadata.sharedLocation
        let address = metadata.address?.trimmingCharacters(in: .whitespacesAndNewlines)
        place.text = location == nil ? "Location not shared" : (address == "-" ? nil : address)
        place.isHidden = place.text?.isEmpty ?? true

        let distance = location.flatMap { sender in
            Current.currentLocationSubject.value.map { viewer in
                Current.formatter.distance.string(fromDistance: viewer.distance(from: sender))
            }
        }
        let justNow = metadata.date.timeIntervalSinceNow > -10
        let time = justNow ? "Just now" : metadata.date.formatted(.relative(presentation: .numeric, unitsStyle: .abbreviated))
        details.text = [distance.map { "\($0) away" }, time].compactMap { $0 }.joined(separator: " · ")
        details.textColor = place.isHidden ? .label : .label.withAlphaComponent(0.82)
        accessibilityLabel = [place.text, details.text].compactMap { $0 }.joined(separator: ", ")
        isHidden = false
    }
}

final class MapViewOverlay: UIView {
    var cancellables = Set<AnyCancellable>()

    // A tiny fictional street grid, enlarged with nearest-neighbor sampling. Even the
    // first frame of a private tap contains no real map, labels, or position dot.
    static let privacyMosaic: UIImage = {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: CGSize(width: 24, height: 18), format: format).image { renderer in
            let context = renderer.cgContext
            context.setFillColor(red: 0.12, green: 0.18, blue: 0.25, alpha: 1)
            context.fill(renderer.format.bounds)
            context.setFillColor(red: 0.04, green: 0.29, blue: 0.27, alpha: 1)
            context.fillEllipse(in: CGRect(x: -4, y: -3, width: 14, height: 12))
            context.fillEllipse(in: CGRect(x: 14, y: 10, width: 9, height: 7))
            context.setStrokeColor(red: 0.53, green: 0.65, blue: 0.76, alpha: 0.48)
            context.setLineWidth(0.7)
            context.saveGState()
            context.rotate(by: -.pi / 6)
            for i in stride(from: -12, through: 36, by: 3) {
                context.move(to: CGPoint(x: i, y: 0))
                context.addLine(to: CGPoint(x: i, y: 32))
                context.move(to: CGPoint(x: -12, y: i))
                context.addLine(to: CGPoint(x: 24, y: i))
            }
            context.strokePath()
            context.restoreGState()
            context.setStrokeColor(red: 0.06, green: 0.25, blue: 0.39, alpha: 1)
            context.setLineWidth(4)
            context.move(to: CGPoint(x: -2, y: 12))
            context.addCurve(to: CGPoint(x: 26, y: 2), control1: CGPoint(x: 12, y: 18), control2: CGPoint(x: 8, y: 3))
            context.strokePath()
        }
    }()

    private let toggle3DButton = PlaybackControls.button(symbol: "view.3d", label: "Show 3D map")
    private let toggleAnnotationsButton = PlaybackControls.button(symbol: "person.2.fill", label: "Show both locations")

    private lazy var mapActionsStack: UIStackView = {
        let sv = UIStackView(arrangedSubviews: [toggle3DButton, toggleAnnotationsButton])
        sv.translatesAutoresizingMaskIntoConstraints = false
        sv.axis = .vertical
        sv.spacing = 10
        return sv
    }()

    init() {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Actions

    @objc private func toggleMapPreviewModeAction() {
        Haptics.play(.selection)
        Current.mapDimensionSubject.send(Current.mapDimensionSubject.value == .two ? .three : .two)
    }

    @objc private func toggleAnnotationsGroupAction() {
        Haptics.play(.selection)
        Current.mapAnnotationsSubject.send(Current.mapAnnotationsSubject.value == .them ? .all : .them)
    }
}

extension MapViewOverlay: ViewBootstrappable {
    func configureViews() {
        addSubview(mapActionsStack)
        NSLayoutConstraint.activate([
            mapActionsStack.topAnchor.constraint(equalTo: topAnchor, constant: 14),
            mapActionsStack.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -PlaybackControls.margin),
        ])
    }

    func configureButtonTargets() {
        toggle3DButton.addTarget(self, action: #selector(toggleMapPreviewModeAction), for: .touchUpInside)
        toggleAnnotationsButton.addTarget(self, action: #selector(toggleAnnotationsGroupAction), for: .touchUpInside)
    }

    func configureStreams() {
        Current.mapDimensionSubject.combineLatest(Current.mapAnnotationsSubject)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] dimension, group in
                guard let self else { return }
                let focused = group == .them
                let show3D = dimension == .two || !focused
                self.toggle3DButton.isEnabled = focused
                self.toggle3DButton.configuration?.image = UIImage(systemName: show3D ? "view.3d" : "view.2d")
                self.toggle3DButton.accessibilityLabel = show3D ? "Show 3D map" : "Show 2D map"
                self.toggleAnnotationsButton.configuration?.image = UIImage(systemName: focused ? "person.2.fill" : "person.fill")
                self.toggleAnnotationsButton.accessibilityLabel = focused ? "Show both locations" : "Zoom to sender"
            }
            .store(in: &cancellables)
    }
}
