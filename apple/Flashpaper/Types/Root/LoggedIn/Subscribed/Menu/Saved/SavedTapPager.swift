// SavedTapPager.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

/// A read-only snapshot, independent of the live inbox and its destructive swipes.
final class SavedTapPager: UIPageViewController, UIPageViewControllerDataSource, UIPageViewControllerDelegate {
    private let items: [URL]
    private let store: SavedTapStore

    init?(items: [URL], startingAt index: Int, store: SavedTapStore) {
        guard items.indices.contains(index) else { return nil }
        self.items = items
        self.store = store
        super.init(transitionStyle: .scroll, navigationOrientation: .vertical)
        modalPresentationStyle = .fullScreen
        view.backgroundColor = .black
        dataSource = self
        delegate = self
        setViewControllers([page(at: index)], direction: .forward, animated: false)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    private func page(at index: Int) -> PlaybackViewController {
        PlaybackViewController(messageURL: items[index], source: .gallery, savedTaps: store)
    }

    private func neighbor(of controller: UIViewController, offset: Int) -> UIViewController? {
        guard let tap = controller as? PlaybackViewController,
              let index = items.firstIndex(of: tap.messageURL),
              items.indices.contains(index + offset) else { return nil }
        return page(at: index + offset)
    }

    func pageViewController(_: UIPageViewController, viewControllerBefore controller: UIViewController) -> UIViewController? {
        neighbor(of: controller, offset: -1)
    }

    func pageViewController(_: UIPageViewController, viewControllerAfter controller: UIViewController) -> UIViewController? {
        neighbor(of: controller, offset: 1)
    }

    func pageViewController(_: UIPageViewController, didFinishAnimating _: Bool,
                            previousViewControllers _: [UIViewController], transitionCompleted completed: Bool) {
        if completed { Haptics.play(.selection) }
    }
}
