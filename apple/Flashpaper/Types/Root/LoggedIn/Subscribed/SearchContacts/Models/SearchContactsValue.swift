// SearchContactsValue.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

nonisolated struct SearchContactsValue: Hashable, Sendable {
    let image: UIImage
    let name: String
    let identifier: UUID

    init(name: String, identifier: UUID = UUID()) {
        self.image = UIImage(systemName: "person.crop.circle.fill",
                             withConfiguration: UIImage.SymbolConfiguration(scale: .large)) ?? UIImage()
        self.name = name
        self.identifier = identifier
    }

    func hash(into hasher: inout Hasher) {
        hasher.combine(identifier)
    }

    static func == (lhs: SearchContactsValue, rhs: SearchContactsValue) -> Bool {
        lhs.identifier == rhs.identifier
    }
}
