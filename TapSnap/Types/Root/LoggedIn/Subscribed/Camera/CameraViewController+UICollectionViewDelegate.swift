// CameraViewController+UICollectionViewDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

import UIKit

extension CameraViewController: UICollectionViewDelegate {
    func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
        let width = scrollView.bounds.width
        guard width > 0 else { return }
        contactPageControl.currentPage = Int(round(scrollView.contentOffset.x / width))
    }
}
