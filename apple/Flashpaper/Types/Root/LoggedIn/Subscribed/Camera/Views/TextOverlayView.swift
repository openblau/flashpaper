// TextOverlayView.swift
// Copyright (c) 2020 Flashpaper, LLC

import PencilKit
import UIKit

final class TextOverlayView: UITextView {
    init() {
        super.init(frame: .zero, textContainer: nil)
        translatesAutoresizingMaskIntoConstraints = false
        textAlignment = .center
        backgroundColor = .clear
        autocorrectionType = .yes
        tintColor = .clear
        textColor = .white
        isOpaque = false
        isScrollEnabled = false
        isEditable = false
        isSelectable = false
        pencilKitResponderState.activeToolPicker = nil
        pencilKitResponderState.toolPickerVisibility = .inactive
        font = UIFont.systemFont(ofSize: 44, weight: .heavy)
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOffset = .zero
        layer.shadowRadius = 3
        layer.shadowOpacity = 0.85
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // The caption doubles as the input host for Draw and Music. Never let
    // UIKit restore keyboard focus while the camera is just showing a draft.
    override var canBecomeFirstResponder: Bool {
        isEditable && super.canBecomeFirstResponder
    }

    override var canBecomeFocused: Bool {
        false
    }

    // Keep non-scrolling captions anchored at the origin so UIKit cannot
    // nudge contentOffset and clip top lines before Auto Layout grows height.
    override var contentOffset: CGPoint {
        get { super.contentOffset }
        set { super.contentOffset = isScrollEnabled ? newValue : .zero }
    }

    override func point(inside _: CGPoint, with _: UIEvent?) -> Bool {
        false
    }

    override func selectionRects(for _: UITextRange) -> [UITextSelectionRect] {
        []
    }

    override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool {
        switch action {
        case #selector(UIResponderStandardEditActions.copy(_:)),
             #selector(UIResponderStandardEditActions.selectAll(_:)),
             #selector(UIResponderStandardEditActions.paste(_:)):
            return false
        default:
            return super.canPerformAction(action, withSender: sender)
        }
    }
}
