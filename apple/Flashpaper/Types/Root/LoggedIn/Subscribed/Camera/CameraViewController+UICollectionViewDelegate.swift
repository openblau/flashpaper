// CameraViewController+UICollectionViewDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import UIKit

extension CameraViewController: UICollectionViewDelegate {
    func scrollViewWillBeginDragging(_ scrollView: UIScrollView) {
        captureFlight.cancel()
    }

    func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
        let width = scrollView.bounds.width
        guard width > 0 else { return }
        let page = Int(round(scrollView.contentOffset.x / width))
        guard page != contactPageControl.currentPage else { return }
        contactPageControl.currentPage = page
        Haptics.play(.selection)
    }
}
