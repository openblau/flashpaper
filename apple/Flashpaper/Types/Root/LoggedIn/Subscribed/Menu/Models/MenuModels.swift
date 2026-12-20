// MenuModels.swift
// Copyright (c) 2026 Flashpaper, LLC

import Foundation

struct SectionItem {
    let header: String?
    let footer: String?
    let menuItems: [MenuItem]

    init(header: String? = nil, footer: String? = nil, menuItems: [MenuItem]) {
        self.header = header
        self.footer = footer
        self.menuItems = menuItems
    }
}

enum MenuAction: Hashable {
    case profile, savedTaps, myGroups, pairNearby
    case autoSave, visualizer, music, sensors, clearPendingMedia
    case settings, weatherSources, flushMessages, autoFlushPolicy, googleDrive, resetKeys
}

struct MenuItem {
    let action: MenuAction
    let systemName: String
    let titleText: String
    let subtitleText: String?

    init(action: MenuAction,
         systemName: String,
         titleText: String,
         subtitleText: String? = nil)
    {
        self.action = action
        self.systemName = systemName
        self.titleText = titleText
        self.subtitleText = subtitleText
    }
}
