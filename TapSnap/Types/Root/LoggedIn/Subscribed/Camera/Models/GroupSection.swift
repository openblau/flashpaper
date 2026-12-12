// GroupSection.swift
// Copyright (c) 2020 Tapsnap, LLC

import Foundation

nonisolated enum GroupSection: Int, CaseIterable, Hashable, Sendable {
    case ownedGroups
    case memberGroups
}
