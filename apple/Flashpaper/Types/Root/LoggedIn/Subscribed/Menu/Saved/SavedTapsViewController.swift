// SavedTapsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

final class SavedTapsViewController: UICollectionViewController {
    private let store: SavedTapStore
    private let types = UISegmentedControl(items: ["Videos", "Photos"])
    private var videos = [URL]()
    private var photos = [URL]()
    private var items: [URL] { types.selectedSegmentIndex == 1 ? photos : videos }

    init(store: SavedTapStore = .current) {
        self.store = store
        let layout = UICollectionViewFlowLayout()
        layout.minimumLineSpacing = 6
        layout.minimumInteritemSpacing = 6
        layout.sectionInset = UIEdgeInsets(top: 12, left: 12, bottom: 12, right: 12)
        super.init(collectionViewLayout: layout)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = L10n.titleSavedTaps
        types.selectedSegmentIndex = 0
        types.addTarget(self, action: #selector(changeType), for: .valueChanged)
        collectionView.backgroundColor = .systemBackground
        collectionView.register(SavedTapCell.self, forCellWithReuseIdentifier: SavedTapCell.id)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        do {
            let all = try store.items()
            videos = all.filter { $0.pathExtension.lowercased() == "mov" }
            photos = all.filter { $0.pathExtension.lowercased() != "mov" }
            if videos.isEmpty || photos.isEmpty {
                types.selectedSegmentIndex = videos.isEmpty && !photos.isEmpty ? 1 : 0
                navigationItem.titleView = nil
            } else {
                navigationItem.titleView = types
            }
            if items.isEmpty {
                var empty = UIContentUnavailableConfiguration.empty()
                empty.image = UIImage(systemName: "heart")
                empty.text = "No Saved Taps"
                empty.secondaryText = "Tap the heart while viewing a tap to keep it on this iPhone."
                contentUnavailableConfiguration = empty
            } else {
                contentUnavailableConfiguration = nil
            }
        } catch {
            videos = []
            photos = []
            navigationItem.titleView = nil
            var unavailable = UIContentUnavailableConfiguration.empty()
            unavailable.image = UIImage(systemName: "exclamationmark.circle")
            unavailable.text = "Couldn’t Load Saved Taps"
            unavailable.secondaryText = error.localizedDescription
            contentUnavailableConfiguration = unavailable
        }
        collectionView.reloadData()
    }

    @objc private func changeType() {
        Haptics.play(.selection)
        collectionView.reloadData()
        collectionView.setContentOffset(CGPoint(x: 0, y: -collectionView.adjustedContentInset.top), animated: false)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard let layout = collectionViewLayout as? UICollectionViewFlowLayout else { return }
        let width = collectionView.bounds.inset(by: collectionView.adjustedContentInset).width
        let columns = max(3, floor(width / 150))
        let side = floor((width - 24 - (columns - 1) * layout.minimumInteritemSpacing) / columns)
        let size = CGSize(width: side, height: (side * 1.45).rounded())
        if side > 0, layout.itemSize != size { layout.itemSize = size }
    }

    override func collectionView(_: UICollectionView, numberOfItemsInSection _: Int) -> Int {
        items.count
    }

    override func collectionView(_ collectionView: UICollectionView, cellForItemAt indexPath: IndexPath) -> UICollectionViewCell {
        let cell = collectionView.dequeueReusableCell(withReuseIdentifier: SavedTapCell.id, for: indexPath)
        (cell as? SavedTapCell)?.configure(url: items[indexPath.item])
        return cell
    }

    override func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
        collectionView.deselectItem(at: indexPath, animated: false)
        guard items.indices.contains(indexPath.item) else { return }
        Haptics.play(.tap)
        present(SavedTapPager(items: items, startingAt: indexPath.item, store: store), animated: true)
    }
}
