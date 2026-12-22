// CameraViewController+AVCapturePhotoCaptureDelegate.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import CoreImage
import os
import UIKit

nonisolated enum PhotoProcessingError: Error, LocalizedError, Sendable {
    case invalidSource
    case invalidWatermark
    case watermarkEncodingFailed
    case metadataPreparationFailed

    var errorDescription: String? {
        switch self {
        case .invalidSource: "Couldn’t read the captured photo."
        case .invalidWatermark: "Couldn’t apply your edits to the photo."
        case .watermarkEncodingFailed: "Couldn’t encode the edited photo."
        case .metadataPreparationFailed: "Couldn’t prepare photo metadata."
        }
    }
}

nonisolated struct PreparedPhoto: Sendable {
    let data: Data
    let uniformTypeIdentifier: String

    var fileExtension: FileExtension {
        switch uniformTypeIdentifier {
        case "public.heic", "public.heif": .heic
        case "public.jpeg": .jpg
        case "public.png": .png
        default: .dat
        }
    }
}

/// Keep full-resolution compositing off the UI thread while the still flies.
nonisolated enum PhotoCompositor {
    @concurrent static func prepare(_ data: Data, watermark: UIImage?, group: String?,
                                    sensors: CaptureSensors) async throws -> PreparedPhoto {
        var base = data
        if let watermark {
            guard watermark.size.width > 0, watermark.size.height > 0 else {
                throw PhotoProcessingError.invalidWatermark
            }
            guard let original = UIImage(data: data) else { throw PhotoProcessingError.invalidSource }
            guard let encoded = encodeImageData(from: compositeWatermark(watermark, onto: original)) else {
                throw PhotoProcessingError.watermarkEncodingFailed
            }
            base = encoded
        }
        // Add metadata after watermarking so the encoder cannot strip it.
        guard let final = base.updateMetadata(group: group, sensors: sensors),
              let source = CGImageSourceCreateWithData(final as CFData, nil),
              let type = CGImageSourceGetType(source) else {
            throw PhotoProcessingError.metadataPreparationFailed
        }
        return PreparedPhoto(data: final, uniformTypeIdentifier: type as String)
    }

    static func compositeWatermark(_ watermarkImage: UIImage, onto originalImage: UIImage) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true

        let targetSize = CGSize(
            width: originalImage.size.width * originalImage.scale,
            height: originalImage.size.height * originalImage.scale
        )
        let renderer = UIGraphicsImageRenderer(size: targetSize, format: format)

        return renderer.image { _ in
            originalImage.draw(in: CGRect(origin: .zero, size: targetSize))

            guard watermarkImage.size.width > 0 else { return }
            let widthRatio = targetSize.width / watermarkImage.size.width
            let watermarkSize = CGSize(
                width: targetSize.width,
                height: watermarkImage.size.height * widthRatio
            )
            let yOffset = (targetSize.height - watermarkSize.height) / 2.0
            let watermarkRect = CGRect(origin: CGPoint(x: 0, y: yOffset), size: watermarkSize)
            watermarkImage.draw(in: watermarkRect, blendMode: .normal, alpha: 1.0)
        }
    }

    static func encodeImageData(from image: UIImage) -> Data? {
        let context = CIContext()
        if let ciImage = CIImage(image: image),
           let colorSpace = context.workingColorSpace,
           let heifData = context.heifRepresentation(
               of: ciImage,
               format: .RGBA8,
               colorSpace: colorSpace,
               options: [:]
           ) {
            return heifData
        }
        return image.jpegData(compressionQuality: 0.92)
    }
}

/// The asynchronous work between the shutter and the upload. A send can be
/// cancelled while any step is in flight, so the caller rechecks after each one.
struct CaptureSendSteps {
    var preparePhoto: @MainActor (Data, UIImage?, String?, CaptureSensors) async throws -> PreparedPhoto
    var prepareMovie: @MainActor (RecordedMovie, MovieMetadataSnapshot, UIImage?,
                                  @escaping @MainActor @Sendable () -> Void) async throws -> URL
    var resolveRecipients: @MainActor (CKRecord) async -> Result<MessageRecipients, Error>
    var prepareMessages: @MainActor (Result<MessageRecipients, Error>, MediaCapture) async -> SendPreparationResult
    var outputURL: @MainActor (FileExtension) -> URL
    var sendMessages: @MainActor (OutgoingMessageBatch) async -> SendUploadResult = {
        await CKContainer.flashpaper.sendMessages($0)
    }
    var saveAutoSavedMedia: @MainActor (AutoSaveMedia) async throws -> Void = {
        _ = try await $0.asset.save()
    }

    static var live: CaptureSendSteps {
        CaptureSendSteps(
            preparePhoto: { data, watermark, group, sensors in
                try await PhotoCompositor.prepare(data, watermark: watermark, group: group, sensors: sensors)
            },
            prepareMovie: { recorded, metadata, watermark, onMusicUnavailable in
                let movie = AVURLAsset(url: recorded.url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
                return try await VideoWatermarkCompositor.prepare(
                    movie,
                    watermark: recorded.includesWatermark ? nil : watermark,
                    metadata: metadata.items,
                    music: metadata.music?.clip,
                    segments: recorded.segments,
                    audioMode: recorded.audioMode,
                    onMusicUnavailable: onMusicUnavailable
                )
            },
            resolveRecipients: { await CKContainer.flashpaper.resolveRecipients(for: $0) },
            prepareMessages: { await CKContainer.flashpaper.prepareMessages(for: $0, with: $1) },
            outputURL: { URL.randomOutboxSaveURL(with: $0) }
        )
    }
}

extension CameraViewController: AVCapturePhotoCaptureDelegate {
    // Delegate callbacks can arrive after another shutter tap. Keep the recipient,
    // watermark and send ID tied to the original photo settings.
    struct PhotoCapture {
        let sendID: UUID
        let group: CKRecord?
        let watermark: UIImage?
        let sensors: CaptureSensors
    }

    /// Immutable handoff container constructed on `@MainActor`, parked synchronously on
    /// `CameraSessionController.queue` before `capturePhoto(with:delegate:)`, and read back on `@MainActor`.
    nonisolated final class PhotoCaptureBox: @unchecked Sendable {
        let capture: PhotoCapture
        init(_ capture: PhotoCapture) { self.capture = capture }
    }

    func registerAcceptedPhoto(id: Int64) {
        guard let boxed = queuedPhotoCaptures.withLock({ $0.removeValue(forKey: id) }) else { return }
        pendingPhotoSubmissions = max(0, pendingPhotoSubmissions - 1)
        photoCaptures[id] = boxed.capture
    }

    private func takePhotoCapture(for id: Int64) -> PhotoCapture? {
        if let capture = photoCaptures.removeValue(forKey: id) {
            _ = queuedPhotoCaptures.withLock { $0.removeValue(forKey: id) }
            return capture
        }
        if let boxed = queuedPhotoCaptures.withLock({ $0.removeValue(forKey: id) }) {
            pendingPhotoSubmissions = max(0, pendingPhotoSubmissions - 1)
            return boxed.capture
        }
        return nil
    }

    func failPhoto(_ id: Int64) {
        guard let capture = takePhotoCapture(for: id) else { return }
        handlePreparedMessages(.failed("Couldn’t capture photo."), for: capture.sendID)
    }

    nonisolated func photoOutput(_: AVCapturePhotoOutput,
                                 didFinishProcessingPhoto photo: AVCapturePhoto,
                                 error: Error?) {
        if let error {
            AppLogger.avFoundation.error("Error capturing photo: \(error.localizedDescription, privacy: .public)")
        }
        photoProcessed(photo.resolvedSettings.uniqueID, data: error == nil ? photo.fileDataRepresentation() : nil)
    }

    nonisolated func photoProcessed(_ id: Int64, data: Data?) {
        guard let rawImageData = data else {
            Task { @MainActor [weak self] in self?.failPhoto(id) }
            return
        }

        Task { @MainActor [weak self] in
            await self?.sendCapturedPhoto(rawImageData, id: id)
        }
    }

    func sendCapturedPhoto(_ rawImageData: Data, id: Int64) async {
        guard let capture = takePhotoCapture(for: id) else { return }
        let steps = captureSendSteps
        let sendID = capture.sendID
        guard isSendPending(sendID) else { return }
        guard let targetGroup = capture.group else {
            handlePreparedMessages(.failed("No group selected."), for: sendID)
            return
        }
        let groupName = targetGroup[GroupKey.name] as? String
        let watermark = capture.watermark
        animateCapture(.photo(rawImageData), watermark: watermark, recipient: targetGroup.recordID, sendID: sendID)

        let prepared: PreparedPhoto
        do {
            prepared = try await steps.preparePhoto(rawImageData, watermark, groupName, capture.sensors)
        } catch {
            handlePreparedMessages(.failed(error.localizedDescription), for: sendID)
            AppLogger.fileManager.error("Failed preparing captured photo: \(error.localizedDescription, privacy: .public)")
            return
        }
        guard isSendPending(sendID) else { return }

        let outputFileURL = steps.outputURL(prepared.fileExtension)
        defer { cleanUp(url: outputFileURL) }
        do {
            try prepared.data.write(to: outputFileURL, options: .atomic)
        } catch {
            handlePreparedMessages(.failed("Couldn’t save photo."), for: sendID)
            AppLogger.fileManager.error("Failed writing captured photo: \(error.localizedDescription, privacy: .public)")
            return
        }

        guard isSendPending(sendID) else { return }
        let recipients = await steps.resolveRecipients(targetGroup)
        guard isSendPending(sendID) else { return }
        var preparationResult = await steps.prepareMessages(recipients, .photo(outputFileURL))
        if case var .ready(batch) = preparationResult, isSendPending(sendID), AccountPreferences.autoSave() {
            batch.autoSaveMedia = .photo(
                data: prepared.data, uniformTypeIdentifier: prepared.uniformTypeIdentifier
            )
            preparationResult = .ready(batch)
        }
        handlePreparedMessages(preparationResult, for: sendID)
    }

    nonisolated func photoOutput(_: AVCapturePhotoOutput,
                                 didFinishCaptureFor settings: AVCaptureResolvedPhotoSettings,
                                 error: Error?) {
        if let error {
            AppLogger.avFoundation.error("Photo capture finished with error: \(error.localizedDescription, privacy: .public)")
        }
        photoCaptureFinished(settings.uniqueID)
    }

    /// A successful finish normally follows processing, whose main-actor job was
    /// enqueued first and already removed the capture. If processing never arrived,
    /// fail the pending send instead of leaving it stuck.
    nonisolated func photoCaptureFinished(_ id: Int64) {
        Task { @MainActor [weak self] in self?.failPhoto(id) }
    }
}
