// MenuCellTableViewCell.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

final class MenuCellTableViewCell: UITableViewCell {
    override init(style _: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: .subtitle, reuseIdentifier: reuseIdentifier)
        selectionStyle = .none
        imageView?.tintColor = .label
    }

    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(menuItem: MenuItem) {
        imageView?.tintColor = menuItem.systemName == "heart.fill" ? .systemPink : .label
        imageView?.image = UIImage(systemName: menuItem.systemName)
        textLabel?.text = menuItem.titleText
        detailTextLabel?.text = menuItem.subtitleText
    }
}
