// PhotoLibraryAsset.swift
// Copyright (c) 2026 Flashpaper, LLC

import AVFoundation
import Foundation
import Photos
import UniformTypeIdentifiers

nonisolated enum PhotoLibraryAssetError: LocalizedError, Sendable {
    case invalidVideo

    var errorDescription: String? {
        "This video can’t be saved because its file is damaged or unsupported."
    }
}

nonisolated struct VideoContainerFormat: Equatable, Sendable {
    let pathExtension: String
    let uniformTypeIdentifier: String

    static let quickTime = Self(pathExtension: "mov", uniformTypeIdentifier: UTType.quickTimeMovie.identifier)
    static let mpeg4 = Self(pathExtension: "mp4", uniformTypeIdentifier: UTType.mpeg4Movie.identifier)
}

nonisolated enum PhotoLibraryAsset: Sendable {
    case photo(Data, uniformTypeIdentifier: String? = nil)
    case video(URL, uniformTypeIdentifier: String? = nil)

    /// Detects the exact ISO BMFF container format from the `ftyp` header when readable,
    /// falling back to the URL's file extension so `.mp4` videos are never mislabeled as `.mov` (F108).
    static func videoContainerFormat(for url: URL) -> VideoContainerFormat {
        if let handle = try? FileHandle(forReadingFrom: url) {
            defer { try? handle.close() }
            if let header = try? handle.read(upToCount: 32), header.count >= 12,
               header[4..<8] == Data("ftyp".utf8),
               let majorBrand = String(data: header[8..<12], encoding: .ascii) {
                if majorBrand == "qt  " {
                    return .quickTime
                }
                let mp4Brands: Set<String> = [
                    "isom", "iso2", "iso3", "iso4", "iso5", "iso6",
                    "mp41", "mp42", "avc1", "M4V ", "M4VH", "M4VP",
                    "3gp4", "3gp5", "3gp6", "3gp7", "dash", "mp71",
                ]
                if mp4Brands.contains(majorBrand) {
                    return .mpeg4
                }
            }
        }
        switch url.pathExtension.lowercased() {
        case "mp4", "m4v":
            return .mpeg4
        case "mov":
            return .quickTime
        default:
            return .quickTime
        }
    }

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
        if case let .video(url, _) = self {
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
            case let .video(url, identifier):
                let options = PHAssetResourceCreationOptions()
                options.uniformTypeIdentifier = identifier ?? Self.videoContainerFormat(for: url).uniformTypeIdentifier
                request.addResource(with: .video, fileURL: url, options: options)
            }
        }
        return true
    }
}
