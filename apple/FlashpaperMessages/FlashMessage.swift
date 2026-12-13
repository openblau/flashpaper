// FlashMessage.swift
// Copyright (c) 2026 Flashpaper, LLC

import Messages
import UIKit

/// Messages transfers the media in the template. The fallback URL contains
/// only a version and a random ID, never a file path, caption or account ID.
enum FlashMessage {
    static func make(_ media: FlashMedia, id: UUID = UUID()) -> MSMessage {
        let message = MSMessage()
        let layout = MSMessageTemplateLayout()
        switch media {
        case let .photo(image):
            layout.image = image
            message.accessibilityLabel = "Flashpaper photo. Tap to open or reply."
            message.summaryText = "Photo flash"
        case let .video(files):
            layout.mediaFileURL = files.recording
            message.accessibilityLabel = "Flashpaper video. Tap to open or reply."
            message.summaryText = "Video flash"
        }
        layout.caption = message.summaryText.map { "\($0) · Tap to open" }
        message.layout = layout
        message.url = URL(string: "https://flashpaper.joeblau.com/#flash/1/\(id.uuidString)")
        message.shouldExpire = true
        return message
    }

    static func identifier(_ message: MSMessage) -> UUID? {
        guard let url = message.url, let part = url.fragment?.split(separator: "/").last,
              let id = UUID(uuidString: String(part)),
              url.absoluteString == "https://flashpaper.joeblau.com/#flash/1/\(id.uuidString)" else { return nil }
        return id
    }
}

/// Bind a capture to the thread it started in. Messages participant IDs are
/// device-local and must never be treated as Flashpaper account identifiers.
struct FlashThread: Equatable {
    let local: UUID
    let others: Set<UUID>

    init(_ conversation: MSConversation) {
        local = conversation.localParticipantIdentifier
        others = Set(conversation.remoteParticipantIdentifiers)
    }
}
