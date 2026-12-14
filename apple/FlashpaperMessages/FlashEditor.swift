// FlashEditor.swift
// Copyright (c) 2026 Flashpaper, LLC

import PencilKit
import UIKit
#if FLASH_TEST_HOST
@testable import Flashpaper
#endif

/// Edits belong to one Messages draft, independent of the main camera's selected recipients.
final class FlashEditor: UIView, UITextViewDelegate {
    private let canvas = NonFocusingCanvasView()
    private let caption = TextOverlayView()
    private let track = UILabel()
    private let tools = UIStackView()
    private let clear = UIButton(type: .custom)
    private let rendered = UIImageView()
    // The camera hosts this bar outside the image, above the active input panel.
    private(set) lazy var bar = CameraEditorBar(musicLabel: "Music") { [weak self] in self?.show($0) }
    private lazy var pens = DrawingToolsView { [weak self] in self?.canvas.tool = $0 }
    private lazy var music: FlashMusicPanel = {
        let panel = FlashMusicPanel(frame: .zero)
        panel.onChange = { [weak self] song in
            self?.track.text = song.map { "♫  \($0)" }
        }
        return panel
    }()
    private(set) var mode: EditState = .none
    var onEditing: ((Bool) -> Void)?
    private(set) var watermark: UIImage?
    private(set) var videoWatermark: UIImage?
    var recording = false {
        didSet { rendered.image = recording ? videoWatermark : watermark }
    }
    var expanded = false {
        didSet {
            if !expanded, mode != .none { show(.none) }
            updateTools()
        }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        clipsToBounds = true
        canvas.backgroundColor = .clear
        canvas.isOpaque = false
        canvas.isScrollEnabled = false
        canvas.drawingPolicy = .anyInput
        canvas.overrideUserInterfaceStyle = .light
        canvas.pencilKitResponderState.activeToolPicker = nil
        canvas.pencilKitResponderState.toolPickerVisibility = .inactive
        canvas.isDrawingEnabled = false
        caption.delegate = self
        caption.font = .systemFont(ofSize: 36, weight: .heavy)
        caption.accessibilityLabel = "Flash text"
        track.font = .systemFont(ofSize: 16, weight: .semibold)
        track.textAlignment = .center
        track.numberOfLines = 2
        track.adjustsFontSizeToFitWidth = true
        track.minimumScaleFactor = 0.8
        track.accessibilityIdentifier = "Flash song"
        track.textColor = .white
        track.layer.shadowOpacity = 1
        track.layer.shadowRadius = 3
        track.layer.shadowOffset = .zero
        rendered.contentMode = .scaleAspectFit
        for item in [rendered, canvas, caption, track, tools, clear] as [UIView] {
            addSubview(item)
        }
        for item in [clear, tools, track, canvas, rendered] { item.translatesAutoresizingMaskIntoConstraints = false }
        tools.axis = .vertical
        tools.spacing = 12
        for tool in CameraEditorTool.all.reversed() {
            let button = UIButton(type: .custom)
            button.floatButton()
            button.setImage(UIImage(systemName: tool.symbol), for: .normal)
            button.accessibilityLabel = tool.mode == .music ? "Music" : tool.label
            button.addAction(UIAction { [weak self] _ in
                Haptics.play(.tap)
                self?.show(tool.mode)
            }, for: .touchUpInside)
            tools.addArrangedSubview(button)
            button.heightAnchor.constraint(equalToConstant: 48).isActive = true
        }
        clear.floatButton()
        clear.setImage(UIImage(systemName: "trash"), for: .normal)
        clear.accessibilityLabel = "Clear edits"
        clear.addAction(UIAction { [weak self] _ in self?.reset() }, for: .touchUpInside)
        for item in [rendered, canvas] as [UIView] {
            NSLayoutConstraint.activate([
                item.leadingAnchor.constraint(equalTo: leadingAnchor), item.trailingAnchor.constraint(equalTo: trailingAnchor),
                item.topAnchor.constraint(equalTo: topAnchor), item.bottomAnchor.constraint(equalTo: bottomAnchor)
            ])
        }
        let guide = safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            tools.trailingAnchor.constraint(equalTo: guide.trailingAnchor, constant: -12),
            tools.topAnchor.constraint(equalTo: guide.topAnchor, constant: 72),
            tools.widthAnchor.constraint(equalToConstant: 48),
            clear.topAnchor.constraint(equalTo: guide.topAnchor, constant: 12),
            clear.leadingAnchor.constraint(equalTo: guide.leadingAnchor, constant: 12),
            clear.widthAnchor.constraint(equalToConstant: 48), clear.heightAnchor.constraint(equalToConstant: 48),
            caption.centerXAnchor.constraint(equalTo: guide.centerXAnchor),
            caption.widthAnchor.constraint(equalTo: guide.widthAnchor, constant: -40),
            caption.centerYAnchor.constraint(equalTo: guide.centerYAnchor),
            track.centerXAnchor.constraint(equalTo: centerXAnchor),
            track.widthAnchor.constraint(lessThanOrEqualTo: guide.widthAnchor, constant: -136),
            track.topAnchor.constraint(equalTo: topAnchor, constant: 18)
        ])
        updateTools()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self && mode == .none ? nil : hit
    }

    // A larger system keyboard can change the preview height. Keep ink attached to the image.
    private var drawingSize: CGSize = .zero

    override func layoutSubviews() {
        super.layoutSubviews()
        guard expanded, !bounds.isEmpty, bounds.size != drawingSize else { return }
        if drawingSize.width > 0, drawingSize.height > 0, !canvas.drawing.bounds.isEmpty {
            let scale = CGAffineTransform(scaleX: bounds.width / drawingSize.width, y: bounds.height / drawingSize.height)
            canvas.drawing = canvas.drawing.transformed(using: scale)
        }
        drawingSize = bounds.size
    }

    private func updateTools() {
        let editing = mode != .none
        rendered.isHidden = editing
        for item in [canvas, caption, track] as [UIView] { item.isHidden = !editing }
        tools.isHidden = !expanded || editing
        clear.isHidden = tools.isHidden || watermark == nil
        for (button, tool) in zip(tools.arrangedSubviews, CameraEditorTool.all.reversed()) {
            let used = switch tool.mode {
            case .keyboard: !caption.text.isEmpty
            case .music: track.text != nil
            case .drawing: !canvas.drawing.bounds.isEmpty
            case .none: false
            }
            button.tintColor = used ? tool.color : .white
        }
    }

    func show(_ state: EditState) {
        guard state != mode, expanded || state == .none else { return }
        mode = state
        bar.show(state)
        canvas.isDrawingEnabled = state == .drawing
        canvas.isUserInteractionEnabled = state == .drawing
        caption.tintColor = state == .keyboard ? .white : .clear
        if state == .none {
            caption.resignFirstResponder()
            caption.inputView = nil
            caption.isEditable = false
            caption.isSelectable = false
            snapshot()
        }
        updateTools()
        onEditing?(state != .none)
        guard state != .none else { return }
        caption.isEditable = true
        caption.isSelectable = true
        let height = CameraEditorBar.panelHeight(in: superview?.bounds.size ?? bounds.size,
                                                 measuredKeyboard: nil)
        switch state {
        case .keyboard, .none:
            caption.inputView = nil
        case .drawing:
            pens.frame.size.height = height
            canvas.tool = pens.pen
            caption.inputView = pens
        case .music:
            music.frame.size.height = height
            music.refresh()
            caption.inputView = music
        }
        if caption.isFirstResponder { caption.reloadInputViews() }
        else { caption.becomeFirstResponder() }
    }

    func textView(_ textView: UITextView, shouldChangeTextIn range: NSRange, replacementText text: String) -> Bool {
        guard mode == .keyboard, let font = textView.font, let range = Range(range, in: textView.text) else { return false }
        let proposed = textView.text.replacingCharacters(in: range, with: text)
        guard !text.isEmpty else { return true }
        let measured = proposed.hasSuffix("\n") ? proposed + " " : proposed
        let box = (measured as NSString).boundingRect(with: CGSize(width: max(1, caption.bounds.width - 10),
                                                                   height: .greatestFiniteMagnitude),
                                                      options: [.usesLineFragmentOrigin, .usesFontLeading],
                                                      attributes: [.font: font], context: nil)
        return box.height <= font.lineHeight * 4.25
    }

    func reset() {
        caption.text = ""
        canvas.drawing = PKDrawing()
        canvas.undoManager?.removeAllActions(withTarget: canvas)
        if track.text != nil { music.select(nil) }
        watermark = nil
        videoWatermark = nil
        rendered.image = nil
        show(.none)
        updateTools()
    }

    private func snapshot() {
        guard !bounds.isEmpty, !caption.text.isEmpty || !canvas.drawing.bounds.isEmpty || track.text != nil else {
            watermark = nil
            videoWatermark = nil
            rendered.image = nil
            return
        }
        layoutIfNeeded()
        let format = UIGraphicsImageRendererFormat()
        format.scale = traitCollection.displayScale > 0 ? min(2, traitCollection.displayScale) : 2
        let renderer = UIGraphicsImageRenderer(size: bounds.size, format: format)
        let artwork = renderer.image { context in
            if !canvas.drawing.bounds.isEmpty {
                canvas.traitCollection.performAsCurrent {
                    canvas.drawing.image(from: bounds, scale: format.scale).draw(in: bounds)
                }
            }
            context.cgContext.translateBy(x: caption.frame.minX, y: caption.frame.minY)
            caption.layer.render(in: context.cgContext)
        }
        // Place the same track at opposite edges without re-rendering the ink or caption.
        func withSong(at y: CGFloat) -> UIImage {
            guard track.text != nil else { return artwork }
            return renderer.image { context in
                artwork.draw(in: bounds)
                let label = CGRect(x: bounds.midX - track.bounds.midX, y: y, width: track.bounds.width, height: track.bounds.height)
                context.cgContext.setShadow(offset: .zero, blur: 3, color: UIColor.black.cgColor)
                track.drawText(in: label)
            }
        }
        watermark = withSong(at: track.frame.minY)
        videoWatermark = withSong(at: bounds.maxY - 18 - track.bounds.height)
        rendered.image = recording ? videoWatermark : watermark
    }
}
