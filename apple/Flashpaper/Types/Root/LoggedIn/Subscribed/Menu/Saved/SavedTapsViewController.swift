// SavedTapsViewController.swift
// Copyright (c) 2026 Flashpaper, LLC

import UIKit

final class SavedTapsViewController: UICollectionViewController {
    private let store: SavedTapStore
    private let types = UISegmentedControl(items: ["Videos", "Photos"])
    private var videos = [URL]()
    private var photos = [URL]()
    private var items: [URL] { types.selectedSegmentIndex == 1 ? photos : videos }

    private lazy var selectAllButton = UIBarButtonItem(title: "Select All", style: .plain, target: self,
                                                       action: #selector(toggleAll))
    private lazy var deleteButton = UIBarButtonItem(barButtonSystemItem: .trash, target: self,
                                                    action: #selector(deleteSelection))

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
        collectionView.allowsSelectionDuringEditing = true
        collectionView.allowsMultipleSelectionDuringEditing = true
        deleteButton.tintColor = .systemRed
        deleteButton.accessibilityLabel = L10n.titleDelete
        collectionView.register(SavedTapCell.self, forCellWithReuseIdentifier: SavedTapCell.id)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        reloadTaps()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if isEditing { setEditing(false, animated: animated) }
    }

    private func reloadTaps() {
        do {
            let all = try store.items()
            videos = all.filter { ["mov", "mp4"].contains($0.pathExtension.lowercased()) }
            photos = all.filter { !["mov", "mp4"].contains($0.pathExtension.lowercased()) }
            if videos.isEmpty || photos.isEmpty {
                types.selectedSegmentIndex = videos.isEmpty && !photos.isEmpty ? 1 : 0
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
            var unavailable = UIContentUnavailableConfiguration.empty()
            unavailable.image = UIImage(systemName: "exclamationmark.circle")
            unavailable.text = "Couldn’t Load Saved Taps"
            unavailable.secondaryText = error.localizedDescription
            contentUnavailableConfiguration = unavailable
        }
        navigationItem.rightBarButtonItem = items.isEmpty ? nil : editButtonItem
        updateSelection()
        collectionView.reloadData()
    }

    override func setEditing(_ editing: Bool, animated: Bool) {
        super.setEditing(editing, animated: animated)
        collectionView.isEditing = editing
        if !editing {
            for path in collectionView.indexPathsForSelectedItems ?? [] {
                collectionView.deselectItem(at: path, animated: false)
            }
        }
        toolbarItems = editing ? [selectAllButton, .flexibleSpace(), deleteButton] : nil
        navigationController?.setToolbarHidden(!editing, animated: animated)
        updateSelection()
    }

    private func updateSelection() {
        // Keep selection scoped to one media type. Never delete hidden selections.
        navigationItem.titleView = !isEditing && !videos.isEmpty && !photos.isEmpty ? types : nil
        guard isEditing else {
            title = L10n.titleSavedTaps
            return
        }
        let count = collectionView.indexPathsForSelectedItems?.count ?? 0
        let instruction = types.selectedSegmentIndex == 1 ? "Select Photos" : "Select Videos"
        title = count == 0 ? instruction : "\(count.formatted()) Selected"
        selectAllButton.title = count == items.count ? "Deselect All" : "Select All"
        deleteButton.isEnabled = count > 0
    }

    @objc private func toggleAll() {
        guard isEditing else { return }
        let selected = collectionView.indexPathsForSelectedItems ?? []
        if selected.count == items.count {
            for path in selected { collectionView.deselectItem(at: path, animated: false) }
        } else {
            for index in items.indices {
                collectionView.selectItem(at: IndexPath(item: index, section: 0), animated: false, scrollPosition: [])
            }
        }
        Haptics.play(.selection)
        updateSelection()
    }

    @objc private func deleteSelection() {
        guard isEditing, let paths = collectionView.indexPathsForSelectedItems else { return }
        confirmDeletion(of: paths.map { items[$0.item] })
    }

    private func confirmDeletion(of urls: [URL]) {
        guard !urls.isEmpty, presentedViewController == nil else { return }
        Haptics.play(.warning)
        let title = urls.count == 1 ? "Delete Saved Tap?" : "Delete \(urls.count.formatted()) Saved Taps?"
        let alert = UIAlertController(title: title,
                                      message: "Only saved copies in Flashpaper on this iPhone will be deleted. Anything in Photos stays there.",
                                      preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: L10n.titleCancel, style: .cancel))
        alert.addAction(UIAlertAction(title: L10n.titleDelete, style: .destructive) { [weak self] _ in
            Task { await self?.deleteTaps(urls) }
        })
        present(alert, animated: true)
    }

    func deleteTaps(_ urls: [URL]) async {
        if isEditing { setEditing(false, animated: true) }
        editButtonItem.isEnabled = false
        types.isEnabled = false
        collectionView.isUserInteractionEnabled = false
        defer {
            reloadTaps()
            editButtonItem.isEnabled = true
            types.isEnabled = true
            collectionView.isUserInteractionEnabled = true
        }
        do {
            try await store.remove(urls)
            Haptics.play(.success)
        } catch {
            Haptics.play(.error)
            guard viewIfLoaded?.window != nil else { return }
            let alert = UIAlertController(title: "Couldn’t Delete All Selected Taps",
                                          message: error.localizedDescription, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            present(alert, animated: true)
        }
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
        guard items.indices.contains(indexPath.item) else { return }
        if isEditing {
            Haptics.play(.selection)
            updateSelection()
            return
        }
        collectionView.deselectItem(at: indexPath, animated: false)
        Haptics.play(.tap)
        guard let pager = SavedTapPager(items: items, startingAt: indexPath.item, store: store) else { return }
        present(pager, animated: true)
    }

    override func collectionView(_: UICollectionView, didDeselectItemAt _: IndexPath) {
        if isEditing {
            Haptics.play(.selection)
            updateSelection()
        }
    }

    override func collectionView(_: UICollectionView, contextMenuConfigurationForItemsAt indexPaths: [IndexPath],
                                 point _: CGPoint) -> UIContextMenuConfiguration? {
        guard !isEditing, let path = indexPaths.first, items.indices.contains(path.item) else { return nil }
        let url = items[path.item]
        return UIContextMenuConfiguration(identifier: nil, previewProvider: nil) { [weak self] _ in
            let delete = UIAction(title: L10n.titleDelete, image: UIImage(systemName: "trash"),
                                  attributes: .destructive) { [weak self] _ in
                self?.confirmDeletion(of: [url])
            }
            return UIMenu(children: [delete])
        }
    }
}
