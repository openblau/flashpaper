// PhotoLibraryAsset.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import Foundation
import Photos

nonisolated enum PhotoLibraryAssetError: LocalizedError, Sendable {
    case invalidVideo

    var errorDescription: String? {
        "This video can’t be saved because its file is damaged or unsupported."
    }
}

nonisolated enum PhotoLibraryAsset: Sendable {
    case photo(Data, uniformTypeIdentifier: String? = nil)
    case video(URL)

    static func validateVideo(at url: URL) async throws {
        let asset = AVURLAsset(url: url)
        async let playable = asset.load(.isPlayable)
        async let exportable = asset.load(.isExportable)
        async let protected = asset.load(.hasProtectedContent)
        async let tracks = asset.loadTracks(withMediaType: .video)
        guard try await playable, try await exportable, try await !protected,
              let track = try await tracks.first, try await tracks.count == 1 else {
            throw PhotoLibraryAssetError.invalidVideo
        }
        let range = try await track.load(.timeRange)
        let size = try await track.load(.naturalSize)
        guard range.duration.isNumeric, range.duration > .zero,
              size.width > 0, size.height > 0 else { throw PhotoLibraryAssetError.invalidVideo }
    }

    @discardableResult
    func save() async throws -> Bool {
        if case let .video(url) = self {
            try await Self.validateVideo(at: url)
        }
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
