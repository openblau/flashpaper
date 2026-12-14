// GroupIcon.swift
// Copyright (c) 2026 Flashpaper, LLC

import ImageIO
import UIKit
import UniformTypeIdentifiers

nonisolated struct GroupIcon: Codable, Equatable, Sendable {
    static let symbols = [
        ("person.2.fill", "Friends"), ("heart.fill", "Heart"), ("house.fill", "Home"),
        ("star.fill", "Star"), ("flame.fill", "Flame"), ("bolt.fill", "Lightning"),
        ("pawprint.fill", "Paw"), ("gamecontroller.fill", "Games"),
        ("music.note", "Music"), ("airplane", "Travel")
    ]

    enum Tint: String, Codable, CaseIterable {
        case rose, orange, green, teal, blue, indigo, purple

        // Fixed colors keep saved tiles identical across appearance modes.
        var color: UIColor {
            switch self {
            case .rose: #colorLiteral(red: 0.96, green: 0.23, blue: 0.39, alpha: 1)
            case .orange: #colorLiteral(red: 1, green: 0.50, blue: 0.08, alpha: 1)
            case .green: #colorLiteral(red: 0.17, green: 0.72, blue: 0.38, alpha: 1)
            case .teal: #colorLiteral(red: 0.02, green: 0.67, blue: 0.72, alpha: 1)
            case .blue: #colorLiteral(red: 0.05, green: 0.49, blue: 1, alpha: 1)
            case .indigo: #colorLiteral(red: 0.36, green: 0.34, blue: 0.94, alpha: 1)
            case .purple: #colorLiteral(red: 0.70, green: 0.28, blue: 0.92, alpha: 1)
            }
        }
    }

    enum Mark: Codable, Equatable {
        case symbol(String)
        case emoji(String)
        case members
    }

    var mark: Mark = .symbol("person.2.fill")
    var tint: Tint = .blue

    // Treat flags, skin tones, keycaps and joined emoji as one keyboard selection.
    static func isEmoji(_ character: Character) -> Bool {
        let scalars = character.unicodeScalars
        guard let first = scalars.first, first.properties.isEmoji else { return false }
        if first.isASCII { return scalars.contains("\u{20E3}") }
        return !scalars.contains("\u{FE0E}")
    }

    func image(members: [GroupMemberGrid.Portrait] = [], thumbnail: Bool = false) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = thumbnail ? 144.0 / 512 : 1
        format.opaque = true
        let size = CGSize(width: 512, height: 512)
        return UIGraphicsImageRenderer(size: size, format: format).image { context in
            // Invitations and older clients get a generic icon. Keep faces out of the shared PNG.
            if mark == .members {
                GroupMemberGrid.draw(members, in: context, thumbnail: thumbnail)
                return
            }
            tint.color.setFill()
            context.fill(CGRect(origin: .zero, size: size))
            let shades = [UIColor.white.withAlphaComponent(0.16).cgColor, UIColor.clear.cgColor,
                          UIColor.black.withAlphaComponent(0.25).cgColor] as CFArray
            if let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: shades, locations: nil) {
                context.cgContext.drawLinearGradient(gradient, start: .zero, end: CGPoint(x: 0, y: 512), options: [])
            }

            // Camera tiles reserve space for the name. In My Groups it sits beside the icon.
            let center = CGPoint(x: 256, y: thumbnail ? 256 : 202)
            func centered(_ size: CGSize) -> CGRect {
                CGRect(x: center.x - size.width / 2, y: center.y - size.height / 2, width: size.width, height: size.height)
            }
            switch mark {
            case .members: break
            case let .symbol(name):
                let config = UIImage.SymbolConfiguration(pointSize: 180, weight: .semibold)
                guard let symbol = UIImage(systemName: name, withConfiguration: config) else { return }
                let scale = min(258 / symbol.size.width, 214 / symbol.size.height)
                symbol.withTintColor(.white, renderingMode: .alwaysOriginal)
                    .draw(in: centered(CGSize(width: symbol.size.width * scale, height: symbol.size.height * scale)))
            case let .emoji(value):
                let text = NSAttributedString(string: value, attributes: [.font: UIFont.systemFont(ofSize: 222)])
                text.draw(at: centered(text.size()).origin)
            }
        }
    }

    // Keep the editable choice in the PNG itself. Existing clients read the same
    // avatar asset as a regular image, including when it arrives via a CKShare.
    func pngData() throws -> Data {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil),
              let image = image().cgImage else { throw CocoaError(.fileWriteUnknown) }
        let description = "FlashpaperIcon/1 " + (try JSONEncoder().encode(self)).base64EncodedString()
        let properties = [kCGImagePropertyPNGDictionary: [kCGImagePropertyPNGDescription: description]]
        CGImageDestinationAddImage(destination, image, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { throw CocoaError(.fileWriteUnknown) }
        return data as Data
    }

    static func read(from data: Data) -> Self? {
        let prefix = "FlashpaperIcon/1 "
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let png = properties[kCGImagePropertyPNGDictionary] as? [CFString: Any],
              let description = png[kCGImagePropertyPNGDescription] as? String, description.hasPrefix(prefix),
              let json = Data(base64Encoded: String(description.dropFirst(prefix.count))),
              let icon = try? JSONDecoder().decode(Self.self, from: json) else { return nil }
        switch icon.mark {
        case .members: break
        case let .symbol(name):
            guard symbols.contains(where: { $0.0 == name }) else { return nil }
        case let .emoji(value):
            guard value.count == 1, let character = value.first, isEmoji(character) else { return nil }
        }
        return icon
    }
}
