// MapViewOverlay.swift
// Copyright (c) 2020 Flashpaper, LLC

import Combine
import CoreLocation
import os
import UIKit

enum PlaybackControls {
    static let size: CGFloat = 48
    static let margin: CGFloat = 20

    static func button(symbol: String, label: String, configuration: UIButton.Configuration = .glass()) -> UIButton {
        var config = configuration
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
    private let inset: CGFloat = 12
    private let headline = UILabel()
    private let details = UILabel()
    private let loadWeather: (WeatherArea, Date) async throws -> FlashWeather?
    private(set) var weatherTask: Task<Void, Never>?
    private var weatherLine: UILabel?
    private var fullLine: NSAttributedString?
    private var compactLine: NSAttributedString?

    init(loadWeather: @escaping (WeatherArea, Date) async throws -> FlashWeather? = FlashWeather.load) {
        self.loadWeather = loadWeather
        super.init(effect: UIGlassEffect(style: .regular))
        translatesAutoresizingMaskIntoConstraints = false
        cornerConfiguration = .corners(radius: .fixed(18))
        isUserInteractionEnabled = false
        isAccessibilityElement = true
        accessibilityTraits = .staticText
        isHidden = true

        headline.font = UIFontMetrics(forTextStyle: .subheadline)
            .scaledFont(for: .systemFont(ofSize: 14, weight: .semibold), maximumPointSize: 18)
        details.font = UIFontMetrics(forTextStyle: .caption1)
            .scaledFont(for: .systemFont(ofSize: 12, weight: .medium), maximumPointSize: 16)
        details.textColor = .label.withAlphaComponent(0.85)
        for label in [headline, details] {
            label.textAlignment = .center
            label.adjustsFontForContentSizeCategory = true
            label.adjustsFontSizeToFitWidth = true
            label.minimumScaleFactor = 0.8
            label.lineBreakMode = .byTruncatingTail
            label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        }
        let lines = UIStackView(arrangedSubviews: [headline, details])
        lines.translatesAutoresizingMaskIntoConstraints = false
        lines.axis = .vertical
        lines.spacing = 1
        contentView.addSubview(lines)
        NSLayoutConstraint.activate([
            lines.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: inset),
            lines.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -inset),
            lines.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
        ])
    }

    required init?(coder: NSCoder) { nil }

    func configure(playbackMetadata: PlaybackMetadata?, viewer: CLLocation? = Current.currentLocationSubject.value) {
        weatherTask?.cancel()
        weatherTask = nil
        weatherLine = nil
        fullLine = nil
        compactLine = nil
        isHidden = playbackMetadata == nil
        guard let metadata = playbackMetadata else {
            headline.text = nil
            details.text = nil
            accessibilityLabel = nil
            return
        }

        let location = metadata.sharedLocation
        let address = metadata.address?.trimmingCharacters(in: .whitespacesAndNewlines)
        let city = location != nil && address != "-" && address?.isEmpty == false ? address : nil
        let title: String?
        switch (metadata.activity, city) {
        case let (.automotive, city?): title = "Riding through \(city)"
        case let (activity?, city?): title = "\(activity.description) in \(city)"
        case let (activity?, nil): title = activity.description
        case let (nil, city): title = city
        }

        var distance: String?
        if let location, let viewer, CLLocationCoordinate2DIsValid(viewer.coordinate) {
            let formatted = Current.formatter.distance.string(fromDistance: viewer.distance(from: location))
            distance = "\(formatted) away"
        }
        let date = metadata.date
        let time = date.timeIntervalSinceNow > -10 ? "Just now" :
            date.formatted(.relative(presentation: .numeric, unitsStyle: .abbreviated))
        render(title: title, distance: distance, time: time, weather: nil)

        guard let area = metadata.weatherArea else { return }
        weatherTask = Task { [weak self, loadWeather] in
            do {
                guard !Task.isCancelled, let reading = try await loadWeather(area, date), !Task.isCancelled else { return }
                self?.render(title: title, distance: distance, time: time, weather: reading)
            } catch {
                guard !Task.isCancelled else { return }
                AppLogger.coreLocation.notice("Weather unavailable: \(error.localizedDescription, privacy: .private)")
            }
        }
    }

    private func render(title: String?, distance: String?, time: String, weather: FlashWeather?) {
        // With no activity or city, promote the first available detail. Time can stand alone.
        let temperature = weather?.temperature.formatted(.measurement(
            width: .abbreviated, usage: .weather, numberFormatStyle: .number.precision(.fractionLength(0))
        ))
        let conditions = weather.flatMap { reading in
            temperature.map { "\($0) and \(reading.condition.lowercased())" }
        }
        var parts = [conditions, distance, time].compactMap { $0 }
        let first = title ?? parts.removeFirst()
        let second = parts.joined(separator: " · ")
        headline.text = first
        details.text = second
        details.isHidden = parts.isEmpty
        accessibilityLabel = ([first] + parts).joined(separator: ", ")

        guard let weather, let temperature else { return }
        let line = title == nil ? headline : details
        let font = line.font ?? UIFont.preferredFont(forTextStyle: .caption1)
        let symbol = UIImage(systemName: weather.symbol, withConfiguration: UIImage.SymbolConfiguration(font: font))
        func decorated(_ text: String) -> NSAttributedString {
            let value = NSMutableAttributedString()
            if let symbol {
                value.append(NSAttributedString(attachment: NSTextAttachment(image: symbol.withRenderingMode(.alwaysTemplate))))
                value.append(NSAttributedString(string: " "))
            }
            value.append(NSAttributedString(string: text, attributes: [.font: font]))
            return value
        }
        weatherLine = line
        fullLine = decorated(title == nil ? first : second)
        let compact = title == nil ? temperature : ([temperature] + parts.dropFirst()).joined(separator: " · ")
        compactLine = decorated(compact)
        line.attributedText = fullLine
        setNeedsLayout()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let weatherLine, let fullLine else { return }
        // Keep distance and time intact for long conditions. VoiceOver always has the complete reading.
        let fits = fullLine.size().width * weatherLine.minimumScaleFactor <= bounds.width - 2 * inset
        let text = fits ? fullLine : compactLine
        if weatherLine.attributedText != text { weatherLine.attributedText = text }
    }

    deinit { weatherTask?.cancel() }
}

/// Each card starts at street level. MapKit clamps the outermost requests to
/// its closest and widest views for this latitude and viewport.
nonisolated struct PlaybackMapZoom {
    private static let levels: [(distance: CLLocationDistance, name: String)] = [
        (1, "Closest"), (64, "Building"), (160, "Block"), (400, "Nearby"),
        (1_000, "Street"), (2_500, "Neighborhood"), (6_000, "District"), (15_000, "City"),
        (40_000, "Metro area"), (100_000, "Surrounding cities"), (300_000, "Region"),
        (1_000_000, "Country"), (3_000_000, "Continent"), (7_000_000, "Hemisphere"), (50_000_000, "World"),
    ]
    private var step = 4 // Street, 1 km
    var distance: CLLocationDistance { Self.levels[step].distance }
    var name: String { Self.levels[step].name }
    var canZoomIn: Bool { step > 0 }
    var canZoomOut: Bool { step < Self.levels.count - 1 }

    mutating func move(inward: Bool) -> Bool {
        guard inward ? canZoomIn : canZoomOut else { return false }
        step += inward ? -1 : 1
        return true
    }
}

private final class MapTiltControl: UIVisualEffectView {
    private final class AngleSlider: UISlider {
        override func trackRect(forBounds bounds: CGRect) -> CGRect {
            let inset = bounds.width / 6
            return CGRect(x: inset, y: bounds.midY - 1.25, width: bounds.width - 2 * inset, height: 2.5)
        }
    }

    let button = PlaybackControls.button(symbol: "view.3d", label: "Show 3D map", configuration: .plain())
    let slider: UISlider = AngleSlider()
    private lazy var collapsed = heightAnchor.constraint(equalToConstant: PlaybackControls.size)
    private var preferredAngle: Float = 45
    var pitch: CGFloat { slider.isHidden ? 0 : CGFloat(slider.value) }

    init() {
        super.init(effect: UIGlassEffect(style: .regular))
        let size = PlaybackControls.size
        cornerConfiguration = .corners(radius: .fixed(size / 2))
        button.configuration?.baseForegroundColor = .white
        button.configuration?.preferredSymbolConfigurationForImage = .init(pointSize: 15, weight: .semibold)
        contentView.addSubview(button)
        contentView.addSubview(slider)
        slider.translatesAutoresizingMaskIntoConstraints = false
        slider.accessibilityLabel = "Map angle"
        slider.semanticContentAttribute = .forceLeftToRight
        // Dragging down lowers the viewpoint. Keep the same direction in RTL.
        slider.transform = CGAffineTransform(rotationAngle: .pi / 2)
        slider.minimumTrackTintColor = .white.withAlphaComponent(0.75)
        slider.maximumTrackTintColor = slider.minimumTrackTintColor
        let thumb = UIImage(systemName: "circle.fill", withConfiguration: UIImage.SymbolConfiguration(pointSize: 10))
        slider.setThumbImage(thumb?.withTintColor(.white, renderingMode: .alwaysOriginal), for: .normal)
        slider.isHidden = true
        resetRange()

        let preferredHeight = heightAnchor.constraint(equalToConstant: size * 3)
        preferredHeight.priority = .defaultHigh
        NSLayoutConstraint.activate([
            button.topAnchor.constraint(equalTo: topAnchor),
            button.leadingAnchor.constraint(equalTo: leadingAnchor),
            button.trailingAnchor.constraint(equalTo: trailingAnchor),
            slider.centerXAnchor.constraint(equalTo: centerXAnchor),
            slider.centerYAnchor.constraint(equalTo: centerYAnchor, constant: size / 2),
            slider.heightAnchor.constraint(equalToConstant: size),
            slider.widthAnchor.constraint(equalTo: heightAnchor, constant: -size),
            collapsed, preferredHeight,
        ])
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(enabled: Bool, tilted: Bool) {
        button.isEnabled = enabled && slider.maximumValue > 0
        let expanded = button.isEnabled && tilted
        button.configuration?.image = UIImage(systemName: expanded ? "view.2d" : "view.3d")
        button.accessibilityLabel = expanded ? "Show 2D map" : "Show 3D map"
        if expanded, slider.isHidden, preferredAngle == 0 {
            preferredAngle = 45
            slider.value = preferredAngle
            updateAccessibilityValue()
        }
        collapsed.isActive = !expanded
        slider.isHidden = !expanded
    }

    func resetRange() {
        slider.maximumValue = 60
        slider.value = preferredAngle
        updateAccessibilityValue()
    }

    func recordAngle() {
        preferredAngle = slider.value
        updateAccessibilityValue()
    }

    func limitAngle(to angle: CGFloat) {
        slider.maximumValue = Float(angle)
        updateAccessibilityValue()
    }

    private func updateAccessibilityValue() {
        slider.accessibilityValue = "\(Int(slider.value.rounded()))°"
    }
}

final class MapViewOverlay: UIView {
    private var cancellables = Set<AnyCancellable>()
    private(set) var zoom = PlaybackMapZoom()
    var onChange: ((_ animated: Bool) -> Void)?
    var pitch: CGFloat { tiltControl.pitch }
    var heading: CLLocationDirection { tiltControl.slider.isHidden ? 0 : 45 }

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

    private let layerButton = PlaybackControls.button(symbol: "globe.americas.fill", label: "Show satellite map")
    private let tiltControl = MapTiltControl()
    private let zoomInButton = PlaybackControls.button(symbol: "plus", label: "Zoom in", configuration: .plain())
    private let zoomOutButton = PlaybackControls.button(symbol: "minus", label: "Zoom out", configuration: .plain())
    private let toggleAnnotationsButton = PlaybackControls.button(symbol: "person.2.fill", label: "Show both locations")

    init() {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        bootstrap()
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    @objc private func toggleLayer() {
        Haptics.play(.selection)
        Current.mapSatelliteSubject.send(!Current.mapSatelliteSubject.value)
    }

    @objc private func toggleMapPreviewModeAction() {
        Haptics.play(.selection)
        Current.mapDimensionSubject.send(Current.mapDimensionSubject.value == .two ? .three : .two)
    }

    @objc private func angleChanged() {
        guard !tiltControl.slider.isHidden else { return }
        tiltControl.recordAngle()
        onChange?(false)
    }

    @objc private func beginAdjustingAngle() {
        Haptics.play(.selection)
    }

    // MapKit can lower the maximum pitch as the camera pulls away. Keep the
    // user's angle for the next zoom level, but show the actual limit here.
    func reflectCamera(distance: CLLocationDistance, pitch actual: CGFloat) {
        guard abs(distance - zoom.distance) < zoom.distance * 0.05, actual + 0.5 < pitch else { return }
        tiltControl.limitAngle(to: actual)
        updateCameraControls()
    }

    @objc private func toggleAnnotationsGroupAction() {
        Haptics.play(.selection)
        Current.mapAnnotationsSubject.send(Current.mapAnnotationsSubject.value == .them ? .all : .them)
    }

    @objc private func stepZoom(_ sender: UIButton) {
        let inward = sender === zoomInButton
        guard sender.isEnabled, zoom.move(inward: inward) else { return }
        Haptics.play(.selection)
        tiltControl.resetRange()
        updateCameraControls()
        if !UIAccessibility.isReduceMotionEnabled {
            sender.imageView?.addSymbolEffect(inward ? .bounce.up : .bounce.down, options: .speed(1.5))
        }
        onChange?(true)
    }

    private func updateCameraControls() {
        let focused = Current.mapAnnotationsSubject.value == .them
        let wasHidden = tiltControl.slider.isHidden
        tiltControl.configure(enabled: focused && zoom.canZoomIn && zoom.canZoomOut,
                              tilted: Current.mapDimensionSubject.value == .three)
        if wasHidden != tiltControl.slider.isHidden, window != nil, !UIAccessibility.isReduceMotionEnabled {
            UIView.animate(withDuration: 0.24, delay: 0, options: [.beginFromCurrentState, .allowUserInteraction]) {
                self.layoutIfNeeded()
            }
        }
        zoomInButton.isEnabled = focused && zoom.canZoomIn
        zoomOutButton.isEnabled = focused && zoom.canZoomOut
        zoomInButton.accessibilityValue = focused ? zoom.name : nil
        zoomOutButton.accessibilityValue = zoomInButton.accessibilityValue
    }

    private func makeZoomControl() -> UIView {
        let glass = UIVisualEffectView(effect: UIGlassEffect(style: .regular))
        glass.cornerConfiguration = .corners(radius: .fixed(PlaybackControls.size / 2))
        let buttons = UIStackView(arrangedSubviews: [zoomInButton, zoomOutButton])
        buttons.axis = .vertical
        buttons.translatesAutoresizingMaskIntoConstraints = false
        glass.contentView.addSubview(buttons)
        NSLayoutConstraint.activate([
            buttons.topAnchor.constraint(equalTo: glass.topAnchor),
            buttons.bottomAnchor.constraint(equalTo: glass.bottomAnchor),
            buttons.leadingAnchor.constraint(equalTo: glass.leadingAnchor),
            buttons.trailingAnchor.constraint(equalTo: glass.trailingAnchor),
        ])
        return glass
    }
}

extension MapViewOverlay: ViewBootstrappable {
    func configureViews() {
        let left = UIStackView(arrangedSubviews: [layerButton, tiltControl])
        let right = UIStackView(arrangedSubviews: [toggleAnnotationsButton, makeZoomControl()])
        for stack in [left, right] {
            stack.translatesAutoresizingMaskIntoConstraints = false
            stack.axis = .vertical
            stack.spacing = 10
            addSubview(stack)
            stack.topAnchor.constraint(equalTo: topAnchor, constant: 14).isActive = true
        }
        let aboveFooter = left.bottomAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.bottomAnchor,
                                                       constant: -PlaybackControls.size - 14)
        aboveFooter.priority = .init(999)
        NSLayoutConstraint.activate([
            aboveFooter,
            left.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: PlaybackControls.margin),
            right.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -PlaybackControls.margin),
        ])
    }

    func configureButtonTargets() {
        layerButton.addTarget(self, action: #selector(toggleLayer), for: .touchUpInside)
        tiltControl.button.addTarget(self, action: #selector(toggleMapPreviewModeAction), for: .touchUpInside)
        tiltControl.slider.addTarget(self, action: #selector(beginAdjustingAngle), for: .touchDown)
        tiltControl.slider.addTarget(self, action: #selector(angleChanged), for: .valueChanged)
        zoomInButton.addTarget(self, action: #selector(stepZoom(_:)), for: .touchUpInside)
        zoomOutButton.addTarget(self, action: #selector(stepZoom(_:)), for: .touchUpInside)
        toggleAnnotationsButton.addTarget(self, action: #selector(toggleAnnotationsGroupAction), for: .touchUpInside)
    }

    func configureStreams() {
        Current.mapDimensionSubject.combineLatest(Current.mapAnnotationsSubject, Current.mapSatelliteSubject)
            .sink { [weak self] _, group, satellite in
                guard let self else { return }
                let focused = group == .them
                layerButton.configuration?.image = UIImage(systemName: satellite ? "map.fill" : "globe.americas.fill")
                layerButton.accessibilityLabel = satellite ? "Show street map" : "Show satellite map"
                updateCameraControls()
                toggleAnnotationsButton.configuration?.image = UIImage(systemName: focused ? "person.2.fill" : "person.fill")
                toggleAnnotationsButton.accessibilityLabel = focused ? "Show both locations" : "Zoom to sender"
                onChange?(true)
            }
            .store(in: &cancellables)
    }
}
