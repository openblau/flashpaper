// EXIFData+Extensions.swift
// Copyright (c) 2020 Flashpaper, LLC

import AVFoundation
import CloudKit
import CoreLocation
import ImageIO
import MediaPlayer
import UIKit

/// Owns only the temporary copy returned by the document picker, never the original.
nonisolated final class ImportedAudioFile: Sendable {
    let url: URL
    init(pickerCopy: URL) { url = pickerCopy }
    deinit { try? FileManager.default.removeItem(at: url) }
}

/// Used only on the sender, never serialized into the tap's metadata.
nonisolated struct MusicClip: Sendable {
    let url: URL
    let start: TimeInterval
    // Retain the picker copy for the entire asynchronous export.
    let importedFile: ImportedAudioFile?

    init(url: URL, start: TimeInterval) {
        self.url = url
        self.start = start
        importedFile = nil
    }

    init(file: ImportedAudioFile, start: TimeInterval) {
        url = file.url
        self.start = start
        importedFile = file
    }
}

extension MPMediaItem {
    var exportableMusicURL: URL? {
        guard !hasProtectedAsset else { return nil }
        return assetURL
    }

    func musicClip(at position: TimeInterval) -> MusicClip? {
        guard let url = exportableMusicURL, position.isFinite, position >= 0,
              playbackDuration <= 0 || position < playbackDuration else { return nil }
        return MusicClip(url: url, start: position)
    }
}

nonisolated struct MusicMetadataSnapshot: Sendable {
    let coverArtData: Data?
    let title: String?
    let artist: String?
    let songId: String?
    var clip: MusicClip?
}

// MARK: - Photo Metadata

extension Data {
    nonisolated func updateMetadata(group name: String?, sensors: CaptureSensors) -> Data? {
        return updateMetadata(
            group: name,
            author: ProfileName.cachedSender(),
            address: sensors.address,
            location: sensors.location,
            date: Date(),
            avatarData: ProfileName.cachedAvatar(),
            activity: sensors.activity,
            weatherArea: sensors.weatherArea
        )
    }

    nonisolated func updateMetadata(group name: String?,
                                    author: String?,
                                    address: String?,
                                    location: CLLocation?,
                                    date: Date,
                                    avatarData: Data? = nil,
                                    activity: FlashActivity? = nil,
                                    weatherArea: WeatherArea? = nil) -> Data? {
        guard let source = CGImageSourceCreateWithData(self as CFData, nil),
              let imageType = CGImageSourceGetType(source),
              let copiedMetadata = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any] else {
            return nil
        }

        let exifProperties = EXIFProperties(
            address: address,
            group: name,
            author: author,
            timestamp: date.timeIntervalSince1970,
            avatarData: avatarData,
            activity: activity?.rawValue,
            weatherArea: weatherArea?.encoded
        )
        let exifCommentString = try? JSONEncoder().encode(exifProperties).base64EncodedString()
        let formattedDate = Formatter.exifDateString(from: date)
        let orientationNumber: NSNumber? = {
            guard let raw = copiedMetadata[kCGImagePropertyOrientation as String] as? NSNumber,
                  raw.intValue != 1 else { return nil }
            return raw
        }()

        // Build a fresh allowlisted CGImageMetadata (replace, never merge) so camera hardware,
        // lens, serial, owner, local OffsetTime, {ExifAux}, and {MakerApple} are stripped
        // losslessly without recompression on JPEG/HEIC (F195), while ImageIO writes EXIF
        // UserComment (0x9286) as TIFF UNDEFINED (7) with the 8-byte ASCII\0\0\0 prefix (F229).
        let imageTypeString = imageType as String
        let supportsLosslessCopy = imageTypeString == "public.jpeg"
            || imageTypeString == "public.heic"
            || imageTypeString == "public.heif"

        if supportsLosslessCopy {
            let cleanMetadata = CGImageMetadataCreateMutable()
            if let orientationNumber {
                _ = CGImageMetadataSetValueMatchingImageProperty(
                    cleanMetadata,
                    kCGImagePropertyTIFFDictionary,
                    kCGImagePropertyTIFFOrientation,
                    orientationNumber
                )
            }
            if let exifCommentString {
                guard CGImageMetadataSetValueMatchingImageProperty(
                    cleanMetadata,
                    kCGImagePropertyExifDictionary,
                    kCGImagePropertyExifUserComment,
                    exifCommentString as CFString
                ) else { return nil }
            }
            _ = CGImageMetadataSetValueMatchingImageProperty(
                cleanMetadata,
                kCGImagePropertyExifDictionary,
                kCGImagePropertyExifDateTimeDigitized,
                formattedDate as CFString
            )
            _ = CGImageMetadataSetValueMatchingImageProperty(
                cleanMetadata,
                kCGImagePropertyExifDictionary,
                kCGImagePropertyExifDateTimeOriginal,
                formattedDate as CFString
            )
            _ = CGImageMetadataSetValueMatchingImageProperty(
                cleanMetadata,
                kCGImagePropertyExifDictionary,
                kCGImagePropertyExifOffsetTimeDigitized,
                "+00:00" as CFString
            )
            _ = CGImageMetadataSetValueMatchingImageProperty(
                cleanMetadata,
                kCGImagePropertyExifDictionary,
                kCGImagePropertyExifOffsetTimeOriginal,
                "+00:00" as CFString
            )

            if let currentLocation = location, CLLocationCoordinate2DIsValid(currentLocation.coordinate) {
                _ = CGImageMetadataSetValueMatchingImageProperty(
                    cleanMetadata,
                    kCGImagePropertyGPSDictionary,
                    kCGImagePropertyGPSLatitudeRef,
                    (currentLocation.coordinate.latitude < 0 ? "S" : "N") as CFString
                )
                _ = CGImageMetadataSetValueMatchingImageProperty(
                    cleanMetadata,
                    kCGImagePropertyGPSDictionary,
                    kCGImagePropertyGPSLatitude,
                    NSNumber(value: abs(currentLocation.coordinate.latitude))
                )
                _ = CGImageMetadataSetValueMatchingImageProperty(
                    cleanMetadata,
                    kCGImagePropertyGPSDictionary,
                    kCGImagePropertyGPSLongitudeRef,
                    (currentLocation.coordinate.longitude < 0 ? "W" : "E") as CFString
                )
                _ = CGImageMetadataSetValueMatchingImageProperty(
                    cleanMetadata,
                    kCGImagePropertyGPSDictionary,
                    kCGImagePropertyGPSLongitude,
                    NSNumber(value: abs(currentLocation.coordinate.longitude))
                )
            }

            let destinationData = NSMutableData()
            guard let destination = CGImageDestinationCreateWithData(destinationData, imageType, 1, nil) else {
                return nil
            }
            let copyOptions: [CFString: Any] = [
                kCGImageDestinationMetadata: cleanMetadata,
                kCGImageDestinationMergeMetadata: false,
            ]
            if CGImageDestinationCopyImageSource(destination, source, copyOptions as CFDictionary, nil) {
                return destinationData as Data
            }
        }

        // Fallback for non-JPEG/HEIC formats (e.g. PNG): re-emit from CGImage with allowlisted metadata only.
        guard let cgImage = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
        var metadata = [String: Any]()
        if let orientationNumber {
            metadata[kCGImagePropertyOrientation as String] = orientationNumber
        }
        var exif = [String: Any]()
        if let exifCommentString {
            exif[kCGImagePropertyExifUserComment as String] = exifCommentString
        }
        exif[kCGImagePropertyExifDateTimeDigitized as String] = formattedDate
        exif[kCGImagePropertyExifDateTimeOriginal as String] = formattedDate
        exif[kCGImagePropertyExifOffsetTimeDigitized as String] = "+00:00"
        exif[kCGImagePropertyExifOffsetTimeOriginal as String] = "+00:00"
        metadata[kCGImagePropertyExifDictionary as String] = exif

        if let currentLocation = location, CLLocationCoordinate2DIsValid(currentLocation.coordinate) {
            metadata[kCGImagePropertyGPSDictionary as String] = [
                kCGImagePropertyGPSLatitudeRef as String: currentLocation.coordinate.latitude < 0 ? "S" : "N",
                kCGImagePropertyGPSLatitude as String: abs(currentLocation.coordinate.latitude),
                kCGImagePropertyGPSLongitudeRef as String: currentLocation.coordinate.longitude < 0 ? "W" : "E",
                kCGImagePropertyGPSLongitude as String: abs(currentLocation.coordinate.longitude),
            ]
        }

        let destinationData = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(destinationData, imageType, 1, nil) else {
            return nil
        }
        CGImageDestinationAddImage(destination, cgImage, metadata as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            return nil
        }
        return destinationData as Data
    }

    // Older versions embedded the current song in the Flashpaper EXIF comment.
    // Replace only that comment when exporting a legacy photo, without recompressing it.
    nonisolated func removingLegacyPhotoMusic() throws -> Data {
        guard let source = CGImageSourceCreateWithData(self as CFData, nil),
              let type = CGImageSourceGetType(source),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
              let exif = properties[kCGImagePropertyExifDictionary as String] as? [String: Any],
              let comment = exif[kCGImagePropertyExifUserComment as String] as? String,
              let data = Data(base64Encoded: comment),
              var fields = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return self }

        let songKeys = ["songTitle", "songArtist", "songId", "songCoverArt"]
        guard songKeys.contains(where: { fields[$0] != nil }) else { return self }
        for key in songKeys { fields.removeValue(forKey: key) }

        let cleanComment = try JSONSerialization.data(withJSONObject: fields).base64EncodedString()
        guard let existing = CGImageSourceCopyMetadataAtIndex(source, 0, nil),
              let changes = CGImageMetadataCreateMutableCopy(existing) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        let output = NSMutableData()
        let options = [kCGImageDestinationMetadata: changes] as CFDictionary
        guard CGImageMetadataSetValueMatchingImageProperty(changes, kCGImagePropertyExifDictionary,
                                                          kCGImagePropertyExifUserComment, cleanComment as CFString),
              let destination = CGImageDestinationCreateWithData(output, type, 1, nil),
              CGImageDestinationCopyImageSource(destination, source, options, nil) else {
            throw CocoaError(.fileWriteUnknown)
        }
        return output as Data
    }

    nonisolated var playbackMetadata: PlaybackMetadata? {
        guard let source = CGImageSourceCreateWithData(self as CFData, nil),
              let metadata = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any] else {
            return nil
        }

        var group: String?
        var author: String?
        var address: String?
        var date: Date?
        var avatar: UIImage?
        var activity: FlashActivity?
        var weatherArea: WeatherArea?

        if let exif = metadata[kCGImagePropertyExifDictionary as String] as? [String: Any] {
            if let exifCommentString = exif[kCGImagePropertyExifUserComment as String] as? String,
               let exifData = Data(base64Encoded: exifCommentString),
               let exifProperties = try? JSONDecoder().decode(EXIFProperties.self, from: exifData) {
                group = exifProperties.group
                author = exifProperties.author
                address = exifProperties.address
                activity = exifProperties.activity.flatMap(FlashActivity.init(rawValue:))
                weatherArea = exifProperties.weatherArea.flatMap(WeatherArea.init(encoded:))
                if let timestamp = exifProperties.timestamp, timestamp.isFinite, timestamp > 0 {
                    date = Date(timeIntervalSince1970: timestamp)
                }
                if let avatarData = exifProperties.avatarData, avatarData.count <= 32_768 {
                    avatar = UIImage(data: avatarData)
                }
            }

            if date == nil,
               let dateTimeDigitized = exif[kCGImagePropertyExifDateTimeDigitized as String] as? String,
               let parsed = Formatter.dateFromEXIFString(dateTimeDigitized) {
                date = parsed
            }

            if date == nil,
               let dateTimeOriginal = exif[kCGImagePropertyExifDateTimeOriginal as String] as? String,
               let parsed = Formatter.dateFromEXIFString(dateTimeOriginal) {
                date = parsed
            }
        }

        if avatar == nil,
           let aux = metadata[kCGImagePropertyExifAuxDictionary as String] as? [String: Any],
           let avatarData = aux["avatar"] as? Data,
           avatarData.count <= 32_768 {
            avatar = UIImage(data: avatarData)
        }

        var location: CLLocation?
        if let gps = metadata[kCGImagePropertyGPSDictionary as String] as? [String: Any],
           let latitude = gps[kCGImagePropertyGPSLatitude as String] as? Double,
           let latitudeRef = gps[kCGImagePropertyGPSLatitudeRef as String] as? String,
           let longitude = gps[kCGImagePropertyGPSLongitude as String] as? Double,
           let longitudeRef = gps[kCGImagePropertyGPSLongitudeRef as String] as? String {
            let lat = latitudeRef == "S" ? -abs(latitude) : abs(latitude)
            let lon = longitudeRef == "W" ? -abs(longitude) : abs(longitude)
            location = CLLocation(latitude: lat, longitude: lon)
        }

        return PlaybackMetadata(
            group: group ?? "-",
            author: ProfileName.sender(author) ?? "-",
            thumbnail: avatar ?? UIImage(),
            date: date ?? Date(),
            location: location,
            address: address,
            activity: activity,
            weatherArea: weatherArea
        )
    }
}

// MARK: - Movie Metadata

nonisolated struct MovieMetadataSnapshot: Sendable {
    let group: String?
    let author: String?
    let address: String?
    let location: CLLocation?
    let date: Date
    let avatarData: Data?
    let music: MusicMetadataSnapshot?
    let activity: FlashActivity?
    let weatherArea: WeatherArea?

    var syncsAppleMusic: Bool {
        // Music Sync can resume the system queue even when a subscription
        // track has no exportable audio. Only the compositor needs a clip.
        guard let music, music.clip?.importedFile == nil else { return false }
        return music.songId?.hasPrefix("spotify:") != true
    }

    var items: [AVMetadataItem] {
        [AVMetadataItem].movieMetadata(group: group, author: author, address: address, location: location,
                                       date: date, avatarData: avatarData, music: music, activity: activity,
                                       weatherArea: weatherArea)
    }

    @MainActor static func capture(group name: String?, sensors: CaptureSensors = CaptureSensors(),
                                   soundtrack: MusicClip? = nil) -> MovieMetadataSnapshot {
        let address = sensors.address
        let location = sensors.location
        let author = ProfileName.sender(Current.cloudKitUserSubject.value?[UserAliasKey.name] as? String)
            ?? ProfileName.cachedSender()
        let avatarData = ProfileName.cachedAvatar()

        var music: MusicMetadataSnapshot?
        if let soundtrack {
            music = MusicMetadataSnapshot(coverArtData: nil, title: nil, artist: nil, songId: nil, clip: soundtrack)
        } else if Current.musicSyncSubject.value, let track = MusicProvider.attachedSpotify {
            music = track.metadata
        } else if MusicProvider.syncsAppleMusic,
           let nowPlaying = MPMusicPlayerController.systemMusicPlayer.nowPlayingItem {
            music = MusicMetadataSnapshot(
                coverArtData: nowPlaying.artwork?.image(at: CGSize(width: 128, height: 128))?.pngData(),
                title: nowPlaying.title,
                artist: nowPlaying.artist ?? nowPlaying.albumArtist,
                songId: String(nowPlaying.playbackStoreID)
            )
            music?.clip = nowPlaying.musicClip(at: MPMusicPlayerController.systemMusicPlayer.currentPlaybackTime)
        }

        return MovieMetadataSnapshot(
            group: name,
            author: author,
            address: address,
            location: location,
            date: Date(),
            avatarData: avatarData,
            music: music,
            activity: sensors.activity,
            weatherArea: sensors.weatherArea
        )
    }
}

private extension AVMetadataIdentifier {
    nonisolated static let flashActivity = AVMetadataIdentifier(rawValue: "mdta/com.joeblau.flashpaper.activity")
    nonisolated static let flashWeather = AVMetadataIdentifier(rawValue: "mdta/com.joeblau.flashpaper.weather")
}

/// Android appends a Flashpaper UUID box to the movie. AVFoundation only
/// exposes the standard metadata tracks, so skip media payloads by their box size.
nonisolated struct AndroidMovieMetadata: Decodable, Sendable {
    let senderName: String?
    let groupName: String?
    let capturedAtEpochMs: Int64?
    let latitude: Double?
    let longitude: Double?
    let placeName: String?
    let avatarData: String?
    let activity: String?
    let weatherAreaCode: String?
    let musicTitle: String?
    let musicArtist: String?
    let musicUrl: String?

    private static let identifier = Data([0xf1, 0xa5, 0xb4, 0xa0]) + Data("FLASHPAPERM1".utf8)

    @concurrent static func read(from url: URL) async throws -> Self? {
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        let length = try file.seekToEnd()
        var offset: UInt64 = 0
        var result: Self?
        for _ in 0..<4096 {
            guard offset <= length, length - offset >= 8 else { break }
            try file.seek(toOffset: offset)
            guard let header = try file.read(upToCount: 8), header.count == 8 else { break }
            var size = header.prefix(4).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
            var headerSize: UInt64 = 8
            if size == 1 {
                guard let wide = try file.read(upToCount: 8), wide.count == 8 else { break }
                size = wide.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
                headerSize = 16
            } else if size == 0 {
                size = length - offset
            }
            guard size >= headerSize, size <= length - offset else { break }
            let bodySize = size - headerSize
            if header.suffix(4) == Data("uuid".utf8), (18...1_048_592).contains(bodySize),
               try file.read(upToCount: 16) == identifier,
               let data = try file.read(upToCount: Int(bodySize - 16)), data.count == bodySize - 16,
               let decoded = try? JSONDecoder().decode(Self.self, from: data) {
                result = decoded
            }
            offset += size
        }
        return result
    }

    func playback(fallbackDate: Date) -> PlaybackMetadata {
        var location: CLLocation?
        if let latitude, let longitude,
           CLLocationCoordinate2DIsValid(.init(latitude: latitude, longitude: longitude)) {
            location = CLLocation(latitude: latitude, longitude: longitude)
        }
        var thumbnail = UIImage()
        if location != nil, let avatarData, avatarData.utf8.count <= 43_692,
           let data = Data(base64Encoded: avatarData), data.count <= 32_768,
           let avatar = UIImage(data: data) {
            thumbnail = avatar
        }
        let date = capturedAtEpochMs.flatMap { $0 > 0 ? Date(timeIntervalSince1970: Double($0) / 1000) : nil }
        return PlaybackMetadata(group: groupName ?? "-", author: ProfileName.sender(senderName) ?? "-", thumbnail: thumbnail,
            date: date ?? fallbackDate, location: location, address: location == nil ? nil : placeName,
            title: musicTitle, artist: musicArtist, songId: musicUrl,
            activity: activity.flatMap(FlashActivity.init(rawValue:)),
            weatherArea: weatherAreaCode.flatMap(WeatherArea.init(encoded:)))
    }
}

extension Array where Element: AVMetadataItem {
    nonisolated func loadPlaybackMetadata(fallbackDate: Date = Date(), movieURL: URL? = nil) async -> PlaybackMetadata {
        if let movieURL, let android = try? await AndroidMovieMetadata.read(from: movieURL) {
            // A missing Android location is an intentional privacy choice. Never
            // resurrect older QuickTime GPS tags when the author turned sharing off.
            var metadata = android.playback(fallbackDate: fallbackDate)
            if metadata.author == "-" { metadata.author = await MovieSender.name(for: movieURL) ?? "-" }
            return metadata
        }
        let group = await firstStringValue(for: [.quickTimeMetadataAlbum, .quickTimeUserDataAlbum, .commonIdentifierAlbumName]) ?? "-"
        let sender = await firstStringValue(for: [.quickTimeMetadataArtist, .quickTimeUserDataArtist, .commonIdentifierArtist])
        var author = ProfileName.sender(sender)
        if author == nil, let movieURL { author = await MovieSender.name(for: movieURL) }
        let date = await firstDateValue(for: [.quickTimeMetadataCreationDate, .quickTimeUserDataCreationDate, .commonIdentifierCreationDate]) ?? fallbackDate
        let locationString = await firstStringValue(for: [.quickTimeMetadataLocationISO6709, .quickTimeUserDataLocationISO6709, .commonIdentifierLocation])
        let location = locationString.flatMap { Self.parseISO6709Location($0) }
        let address = await firstStringValue(for: [.quickTimeMetadataDescription, .quickTimeUserDataInformation, .commonIdentifierDescription])

        var coverArt: UIImage?
        if let coverArtData = await firstDataValue(for: [.iTunesMetadataCoverArt, .commonIdentifierArtwork]),
           coverArtData.count <= 262_144 {
            coverArt = UIImage(data: coverArtData)
        }

        var thumbnail = UIImage()
        if let avatarData = await firstDataValue(for: [.quickTimeMetadataArtwork, .id3MetadataAttachedPicture]),
           avatarData.count <= 32_768,
           let avatarImage = UIImage(data: avatarData) {
            thumbnail = avatarImage
        }

        let activity = await firstStringValue(for: [.flashActivity])
        let weatherArea = await firstStringValue(for: [.flashWeather])
        let title = await firstStringValue(for: [.iTunesMetadataSongName])
        let artist = await firstStringValue(for: [.iTunesMetadataArtist])
        let contentID = await firstStringValue(for: [.quickTimeMetadataContentIdentifier])
        let songId = if let contentID, contentID.hasPrefix("spotify:") {
            contentID
        } else {
            await firstStringValue(for: [.iTunesMetadataSongID])
        }

        return PlaybackMetadata(
            group: group,
            author: author ?? "-",
            thumbnail: thumbnail,
            date: date,
            location: location,
            address: address,
            coverArt: coverArt,
            title: title,
            artist: artist,
            songId: songId,
            activity: activity.flatMap(FlashActivity.init(rawValue:)),
            weatherArea: weatherArea.flatMap(WeatherArea.init(encoded:))
        )
    }

    nonisolated static func movieMetadata(group name: String?,
                                          author: String?,
                                          address: String?,
                                          location: CLLocation?,
                                          date: Date,
                                          avatarData: Data? = nil,
                                          music: MusicMetadataSnapshot? = nil,
                                          activity: FlashActivity? = nil,
                                          weatherArea: WeatherArea? = nil) -> [AVMetadataItem] {
        var metadata = [AVMetadataItem]()

        if let groupName = name, !groupName.isEmpty {
            metadata.append(makeItem(identifier: .quickTimeMetadataAlbum, value: groupName as NSString))
            metadata.append(makeItem(identifier: .quickTimeUserDataAlbum, value: groupName as NSString))
        }

        if let author = ProfileName.sender(author) {
            metadata.append(makeItem(identifier: .quickTimeMetadataArtist, value: author as NSString))
            metadata.append(makeItem(identifier: .quickTimeUserDataArtist, value: author as NSString))
        }

        if let avatarData {
            metadata.append(makeItem(identifier: .quickTimeMetadataArtwork, value: avatarData as NSData))
        }

        let isoDate = Formatter.iso8601String(from: date)
        metadata.append(makeItem(identifier: .quickTimeMetadataCreationDate, value: isoDate as NSString))
        metadata.append(makeItem(identifier: .quickTimeUserDataCreationDate, value: isoDate as NSString))

        if let location {
            let iso6709 = formatISO6709Location(location)
            metadata.append(makeItem(identifier: .quickTimeMetadataLocationISO6709, value: iso6709 as NSString))
            metadata.append(makeItem(identifier: .quickTimeUserDataLocationISO6709, value: iso6709 as NSString))
        }

        if let address, !address.isEmpty {
            metadata.append(makeItem(identifier: .quickTimeMetadataDescription, value: address as NSString))
            metadata.append(makeItem(identifier: .quickTimeUserDataInformation, value: address as NSString))
        }

        if let activity {
            metadata.append(makeItem(identifier: .flashActivity, value: activity.rawValue as NSString))
        }
        if let weatherArea {
            metadata.append(makeItem(identifier: .flashWeather, value: weatherArea.encoded as NSString))
        }

        if let music {
            if let coverArtData = music.coverArtData {
                metadata.append(makeItem(identifier: .iTunesMetadataCoverArt, value: coverArtData as NSData))
            }
            if let title = music.title, !title.isEmpty {
                metadata.append(makeItem(identifier: .iTunesMetadataSongName, value: title as NSString))
            }
            if let artist = music.artist, !artist.isEmpty {
                metadata.append(makeItem(identifier: .iTunesMetadataArtist, value: artist as NSString))
            }
            if let songId = music.songId, !songId.isEmpty {
                // Apple catalog IDs are numeric. Preserve a Spotify URI as UTF-8 QuickTime metadata.
                let key: AVMetadataIdentifier = songId.hasPrefix("spotify:") ? .quickTimeMetadataContentIdentifier : .iTunesMetadataSongID
                metadata.append(makeItem(identifier: key, value: songId as NSString))
            }
        }

        return metadata
    }

    nonisolated static func formatISO6709Location(_ location: CLLocation) -> String {
        String(
            format: "%+09.5f%+010.5f%+.2f/",
            location.coordinate.latitude,
            location.coordinate.longitude,
            location.altitude
        )
    }

    /// Parses both standard ISO 6709 strings (`+37.77490-122.41940+010.00/`) and legacy comma-separated Flashpaper strings.
    nonisolated static func parseISO6709Location(_ string: String) -> CLLocation? {
        let trimmed = string.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        // Legacy comma-separated format: "+37.77490,-122.41940,+10,CRSWGS_84"
        if trimmed.contains(",") {
            let parts = trimmed.split(separator: ",")
            if parts.count >= 2,
               let lat = Double(parts[0]),
               let lon = Double(parts[1]) {
                return CLLocation(latitude: lat, longitude: lon)
            }
        }

        // Standard ISO 6709 format: "+37.77490-122.41940+010.00/" or "+37.7749-122.4194/"
        let pattern = /([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)?/
        if let match = trimmed.firstMatch(of: pattern),
           let lat = Double(match.1),
           let lon = Double(match.2) {
            if let altMatch = match.3, let alt = Double(altMatch) {
                return CLLocation(
                    coordinate: CLLocationCoordinate2D(latitude: lat, longitude: lon),
                    altitude: alt,
                    horizontalAccuracy: 0,
                    verticalAccuracy: 0,
                    timestamp: Date()
                )
            }
            return CLLocation(latitude: lat, longitude: lon)
        }

        return nil
    }

    // MARK: - Private Async Helpers

    nonisolated private static func makeItem(identifier: AVMetadataIdentifier,
                                             value: any NSCopying & NSObjectProtocol) -> AVMutableMetadataItem {
        let item = AVMutableMetadataItem()
        item.identifier = identifier
        item.value = value
        return item
    }

    nonisolated private func firstStringValue(for identifiers: [AVMetadataIdentifier]) async -> String? {
        for identifier in identifiers {
            let items = AVMetadataItem.metadataItems(from: self, filteredByIdentifier: identifier)
            for item in items {
                if let str = try? await item.load(.stringValue), !str.isEmpty {
                    return str
                }
            }
        }
        return nil
    }

    nonisolated private func firstDateValue(for identifiers: [AVMetadataIdentifier]) async -> Date? {
        for identifier in identifiers {
            let items = AVMetadataItem.metadataItems(from: self, filteredByIdentifier: identifier)
            for item in items {
                if let date = try? await item.load(.dateValue) {
                    return date
                }
                if let str = try? await item.load(.stringValue),
                   let parsed = Formatter.dateFromISO8601OrTimestamp(str) {
                    return parsed
                }
            }
        }
        return nil
    }

    nonisolated private func firstDataValue(for identifiers: [AVMetadataIdentifier]) async -> Data? {
        for identifier in identifiers {
            let items = AVMetadataItem.metadataItems(from: self, filteredByIdentifier: identifier)
            for item in items {
                if let data = try? await item.load(.dataValue), !data.isEmpty {
                    return data
                }
            }
        }
        return nil
    }
}
