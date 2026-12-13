// PhotoLibraryAsset.swift
// Copyright (c) 2026 Flashpaper, LLC

import Foundation
import Photos

nonisolated enum PhotoLibraryAsset: Sendable {
    case photo(Data, uniformTypeIdentifier: String? = nil)
    case video(URL)

    @discardableResult
    func save() async throws -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else { return false }

        // PhotoKit invokes the change block on its own transaction queue.
        try await PHPhotoLibrary.shared().performChanges { @Sendable in
            let request = PHAssetCreationRequest.forAsset()
            switch self {
            case let .photo(data, identifier):
                let options = PHAssetResourceCreationOptions()
                options.uniformTypeIdentifier = identifier
                request.addResource(with: .photo, data: data, options: options)
            case let .video(url):
                request.addResource(with: .video, fileURL: url, options: nil)
            }
        }
        return true
    }
}
