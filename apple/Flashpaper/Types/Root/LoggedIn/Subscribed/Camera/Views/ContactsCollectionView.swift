// ContactsCollectionView.swift
// Copyright (c) 2026 Flashpaper, LLC

import CloudKit
import UIKit

final class ContactsCollectionView: UICollectionView {
    private lazy var groupsDataSource = CameraGroupsDiffableDataSource(collectionView: self)
    lazy var snapshotApplier: (NSDiffableDataSourceSnapshot<Int, GroupValue>, Bool) -> Void = { [weak self] snapshot, animated in
        self?.groupsDataSource.apply(snapshot, animatingDifferences: animated)
    }
    private let emptySlots = CAShapeLayer()

    init() {
        super.init(frame: .zero, collectionViewLayout: Self.makeLayout())
        dataSource = groupsDataSource
        translatesAutoresizingMaskIntoConstraints = false
        showsHorizontalScrollIndicator = false
        backgroundColor = .systemBackground
        isPagingEnabled = true
        emptySlots.fillColor = UIColor(white: 0.055, alpha: 1).cgColor
        emptySlots.zPosition = -1
        layer.addSublayer(emptySlots)
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setLoading(_ loading: Bool) {
        if loading {
            guard backgroundView == nil, groupsDataSource.snapshot().numberOfItems == 0 else { return }
            let placeholder = GroupGridPlaceholder(frame: bounds)
            backgroundView = placeholder
            // Fast loads can finish before the skeleton becomes visible.
            let entrance = CABasicAnimation(keyPath: "opacity")
            entrance.fromValue = 0
            entrance.toValue = 1
            entrance.beginTime = placeholder.layer.convertTime(CACurrentMediaTime(), from: nil) + 0.10
            entrance.fillMode = .backwards
            entrance.duration = 0.18
            placeholder.layer.add(entrance, forKey: "entrance")
        } else if backgroundView != nil {
            if window != nil { layer.addGroupReveal() }
            backgroundView = nil
        }
    }

    func showGroups(_ input: [CKRecord]) -> Int {
        let groups = GroupPages.uniqueRecords(input)
        var snapshot = NSDiffableDataSourceSnapshot<Int, GroupValue>()
        snapshot.appendSections([0])
        snapshot.appendItems(groups.map { GroupValue(record: $0) })
        snapshot.reconfigureItems(snapshot.itemIdentifiers)
        let revealing = backgroundView != nil
        setLoading(false)
        let current = groupsDataSource.snapshot()
        groupsDataSource.remember(groups)
        if current.sectionIdentifiers != snapshot.sectionIdentifiers || current.itemIdentifiers != snapshot.itemIdentifiers {
            snapshotApplier(snapshot, !revealing && window != nil)
        } else {
            // Equal values can still arrive as new record objects (phone groups are rebuilt on every
            // membership change). Hand them to the visible tiles instead of reapplying the snapshot.
            for case let cell as ContactCollectionViewCell in visibleCells {
                guard let record = cell.record, let newest = groupsDataSource.latestRecord(for: record.recordID),
                      newest !== record else { continue }
                cell.configure(record: newest)
            }
        }
        layoutEmptySlots(groupCount: groups.count)
        if revealing { layoutIfNeeded() }
        let pageSize = GroupPages.capacity
        return (snapshot.numberOfItems + pageSize - 1) / pageSize
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if emptySlots.bounds.size != bounds.size, numberOfSections > 0 {
            layoutEmptySlots(groupCount: numberOfItems(inSection: 0))
        }
    }

    // Draw only the unused part of the last page in scrollable content coordinates.
    // An empty account gets one grid without adding any recipients or page dots.
    private func layoutEmptySlots(groupCount: Int) {
        let page = max(0, groupCount - 1) / GroupPages.capacity
        let occupied = groupCount - page * GroupPages.capacity
        let path = CGMutablePath()
        for index in occupied ..< GroupPages.capacity {
            path.addRect(GroupPages.slotFrame(index, in: bounds.size, scale: traitCollection.displayScale))
        }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        emptySlots.frame = CGRect(x: CGFloat(page) * bounds.width, y: 0, width: bounds.width, height: bounds.height)
        emptySlots.path = path
        CATransaction.commit()
    }

    func visibleCell(for recipient: CKRecord.ID) -> UICollectionViewCell? {
        guard !isHidden, !isDragging, !isDecelerating,
              let indexPath = indexPathsForVisibleItems.first(where: {
                  groupsDataSource.itemIdentifier(for: $0)?.recordID == recipient
              }),
              let cell = cellForItem(at: indexPath), bounds.contains(cell.frame) else { return nil }
        return cell
    }

    // Fill each page left to right, then continue on the next row.
    private static func makeLayout() -> UICollectionViewLayout {
        let configuration = UICollectionViewCompositionalLayoutConfiguration()
        configuration.scrollDirection = .horizontal
        configuration.contentInsetsReference = .none
        let pageSize = NSCollectionLayoutSize(widthDimension: .fractionalWidth(1), heightDimension: .fractionalHeight(1))
        let page = NSCollectionLayoutGroup.custom(layoutSize: pageSize) { environment in
            let size = environment.container.effectiveContentSize
            let scale = environment.traitCollection.displayScale
            return (0 ..< GroupPages.capacity).map { index in
                NSCollectionLayoutGroupCustomItem(frame: GroupPages.slotFrame(index, in: size, scale: scale))
            }
        }
        return UICollectionViewCompositionalLayout(section: NSCollectionLayoutSection(group: page), configuration: configuration)
    }
}

private extension GroupPages {
    // Round shared edges once so one point of background separates all three tile states.
    static func slotFrame(_ index: Int, in size: CGSize, scale: CGFloat) -> CGRect {
        let gap: CGFloat = 1
        let pixels = max(1, scale)
        func span(_ position: Int, of count: Int, across length: CGFloat) -> (start: CGFloat, length: CGFloat) {
            let stride = (length + gap) / CGFloat(count)
            let start = (CGFloat(position) * stride * pixels).rounded() / pixels
            let next = (CGFloat(position + 1) * stride * pixels).rounded() / pixels
            let end = position == count - 1 ? length : next - gap
            return (start, max(0, end - start))
        }
        let x = span(index % columns, of: columns, across: size.width)
        let y = span(index / columns, of: rows, across: size.height)
        return CGRect(x: x.start, y: y.start, width: x.length, height: y.length)
    }
}

/// Each tile pulses as a unit without becoming a capture target.
private final class GroupGridPlaceholder: UIView {
    private let tiles = (0 ..< GroupPages.capacity).map { _ in CAShapeLayer() }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        isAccessibilityElement = true
        accessibilityLabel = "Loading groups"
        backgroundColor = .systemBackground
        for tile in tiles {
            layer.addSublayer(tile)
        }
        NotificationCenter.default.addObserver(self, selector: #selector(updatePulses),
                                               name: UIAccessibility.reduceMotionStatusDidChangeNotification, object: nil)
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard !bounds.isEmpty else { return }
        let width = bounds.width / CGFloat(GroupPages.columns)
        let height = bounds.height / CGFloat(GroupPages.rows)
        let size = min(width, height) * 0.38
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        for (index, tile) in tiles.enumerated() {
            let column = index % GroupPages.columns
            let row = index / GroupPages.columns
            tile.frame = GroupPages.slotFrame(index, in: bounds.size, scale: traitCollection.displayScale)
            tile.backgroundColor = UIColor.secondarySystemBackground.cgColor
            tile.fillColor = UIColor.tertiarySystemFill.cgColor
            let avatar = CGRect(x: tile.bounds.midX - size / 2, y: height * 0.4 - size / 2, width: size, height: size)
            let lineWidth = width * ((column + row).isMultiple(of: 2) ? 0.44 : 0.6)
            let line = CGRect(x: tile.bounds.midX - lineWidth / 2, y: tile.bounds.maxY - 17, width: lineWidth, height: 8)
            let shape = UIBezierPath(ovalIn: avatar)
            shape.append(UIBezierPath(roundedRect: line, cornerRadius: 4))
            tile.path = shape.cgPath
        }
        CATransaction.commit()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        updatePulses()
    }

    @objc private func updatePulses() {
        guard window != nil, !UIAccessibility.isReduceMotionEnabled else {
            for tile in tiles {
                tile.removeAnimation(forKey: "pulse")
            }
            return
        }
        for (index, tile) in tiles.enumerated() {
            let pulse = CABasicAnimation(keyPath: "opacity")
            pulse.fromValue = 0.62
            pulse.toValue = 1
            pulse.duration = 0.95
            pulse.autoreverses = true
            pulse.repeatCount = .infinity
            pulse.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)
            // Spread the phases out of row order so no wave travels across the page.
            let phase = Double((index * 3) % tiles.count) / Double(tiles.count)
            pulse.timeOffset = phase * 2 * pulse.duration
            tile.add(pulse, forKey: "pulse")
        }
    }
}
