// CameraViewController+AVCapturePhotoCaptureDelegate.swift
// Copyright (c) 2020 Tapsnap, LLC

import AVFoundation
import CloudKit
import CoreImage
import os
import UIKit

/// Pure photo watermarking and metadata composition helper.
nonisolated enum PhotoCompositor {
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

extension CameraViewController: AVCapturePhotoCaptureDelegate {
    nonisolated func photoOutput(_: AVCapturePhotoOutput,
                                 didFinishProcessingPhoto photo: AVCapturePhoto,
                                 error: Error?) {
        guard error == nil, let rawImageData = photo.fileDataRepresentation() else {
            if let error {
                AppLogger.avFoundation.error("Error capturing photo: \(error.localizedDescription, privacy: .public)")
            }
            Task { @MainActor in Haptics.play(.error) }
            return
        }

        Task { @MainActor [weak self] in
            guard let self else { return }
            let group = self.activeCaptureGroup ?? self.currentGroup
            let groupName = group?[GroupKey.name] as? String
            let watermark = self.activeCaptureWatermark ?? Current.currentWatermarkSubject.value

            let baseData: Data
            if let watermark, let originalImage = UIImage(data: rawImageData) {
                Current.cleanupSubject.send(.watermarked)
                let layeredImage = PhotoCompositor.compositeWatermark(watermark, onto: originalImage)
                baseData = PhotoCompositor.encodeImageData(from: layeredImage) ?? rawImageData
            } else {
                baseData = rawImageData
            }

            // Always apply EXIF + GPS + timestamp metadata AFTER watermarking so it is never stripped.
            let finalPhotoData = baseData.updateMetadata(group: groupName) ?? baseData

            let outputFileURL = URL.randomOutboxSaveURL(with: .heic)
            do {
                try finalPhotoData.write(to: outputFileURL, options: .atomic)
            } catch {
                Haptics.play(.error)
                AppLogger.fileManager.error("Failed writing captured photo: \(error.localizedDescription, privacy: .public)")
                return
            }

            guard let targetGroup = group, let sendID = self.activeCaptureSendID else {
                Current.cleanupSubject.send(.cleanUp(outputFileURL))
                return
            }

            let uti = self.processedPhotoFileType?.rawValue
            let preparationResult = await CKContainer.tapsnap.prepareMessages(for: targetGroup, with: .photo(outputFileURL))
            self.handlePreparedMessages(preparationResult, for: sendID)

            if case .ready = preparationResult, UserDefaults.standard.bool(forKey: Constant.settingAutoSave) {
                do {
                    try await PhotoLibraryAsset.photo(finalPhotoData, uniformTypeIdentifier: uti).save()
                } catch {
                    AppLogger.photoLibrary.error("Failed auto-saving photo to Photos: \(error.localizedDescription, privacy: .public)")
                }
            }

            Current.cleanupSubject.send(.cleanUp(outputFileURL))
        }
    }

    nonisolated func photoOutput(_: AVCapturePhotoOutput,
                                 didFinishCaptureFor _: AVCaptureResolvedPhotoSettings,
                                 error: Error?) {
        if let error {
            AppLogger.avFoundation.error("Photo capture finished with error: \(error.localizedDescription, privacy: .public)")
        }
    }
}
