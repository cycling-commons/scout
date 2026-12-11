// SPDX-License-Identifier: MIT
import Foundation
import ImageIO
import UniformTypeIdentifiers
#if canImport(Photos)
import Photos
#endif
#if canImport(UIKit)
import UIKit
#endif

struct PhotoExifMeta: Equatable, Sendable {
    var lat: Double? = nil
    var lon: Double? = nil
    var bearingDeg: Double? = nil
    var capturedAtMs: Int64? = nil
}

/// Prepares gallery and camera images for storage and upload.
///
/// Original JPEG files within the upload byte limit are kept verbatim so EXIF metadata
/// (GPS, direction, DateTimeOriginal) reaches the server intact; the server strips EXIF
/// after reading it. Non-JPEG or oversized images are transcoded to JPEG with essential
/// EXIF tags preserved.
enum RideImagePrep {
    static let maxEdgePx = 2048
    static let jpegQuality: CGFloat = 0.85
    static let maxUploadBytes = 15_728_640

    static func isValidGpsCoord(lat: Double, lon: Double) -> Bool {
        guard lat.isFinite, lon.isFinite else { return false }
        guard abs(lat) <= 90.0, abs(lon) <= 180.0 else { return false }
        // Reject redacted/uninitialized "Null Island" (0.0, 0.0)
        if abs(lat) < 1e-5 && abs(lon) < 1e-5 { return false }
        return true
    }

    /// Returns true when `data` starts with the JPEG SOI marker (`FF D8`).
    static func isJpegData(_ data: Data) -> Bool {
        data.count >= 3 && data[data.startIndex] == 0xFF && data[data.index(after: data.startIndex)] == 0xD8
    }

    /// Keeps original JPEG bytes verbatim if within `maxBytes`; otherwise transcodes to JPEG
    /// while copying over GPS, bearing, and `DateTimeOriginal` EXIF metadata.
    static func prepareJpegForStorage(_ data: Data, maxBytes: Int = maxUploadBytes) throws -> Data {
        if isJpegData(data) && data.count <= maxBytes {
            return data
        }
        let exif = readExifMeta(data)
        let transcoded = try compress(data)
        if exif.lat != nil || exif.bearingDeg != nil || exif.capturedAtMs != nil {
            return embedMissingExif(
                into: transcoded,
                capturedAtMs: exif.capturedAtMs,
                lat: exif.lat,
                lon: exif.lon,
                bearingDeg: exif.bearingDeg
            )
        }
        return transcoded
    }

    /// Embeds missing GPS, camera direction (`GPSImgDirection`), and `DateTimeOriginal` into
    /// a JPEG without re-encoding pixels (uses `CGImageDestinationAddImageFromSource`).
    static func embedMissingExif(
        into jpegData: Data,
        capturedAtMs: Int64?,
        lat: Double?,
        lon: Double?,
        bearingDeg: Double?
    ) -> Data {
        guard isJpegData(jpegData),
              let source = CGImageSourceCreateWithData(jpegData as CFData, nil)
        else { return jpegData }

        let existing = (CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]) ?? [:]
        var gps = (existing[kCGImagePropertyGPSDictionary] as? [CFString: Any]) ?? [:]
        var exif = (existing[kCGImagePropertyExifDictionary] as? [CFString: Any]) ?? [:]
        var dirty = false

        let hasExistingGps: Bool = {
            guard let eLat = gps[kCGImagePropertyGPSLatitude] as? Double,
                  let eLon = gps[kCGImagePropertyGPSLongitude] as? Double
            else { return false }
            let latRef = (gps[kCGImagePropertyGPSLatitudeRef] as? String)?.uppercased()
            let lonRef = (gps[kCGImagePropertyGPSLongitudeRef] as? String)?.uppercased()
            let sLat = latRef == "S" ? -abs(eLat) : eLat
            let sLon = lonRef == "W" ? -abs(eLon) : eLon
            return isValidGpsCoord(lat: sLat, lon: sLon)
        }()

        if !hasExistingGps, let lat, let lon, isValidGpsCoord(lat: lat, lon: lon) {
            gps[kCGImagePropertyGPSLatitude] = abs(lat)
            gps[kCGImagePropertyGPSLatitudeRef] = lat >= 0 ? "N" : "S"
            gps[kCGImagePropertyGPSLongitude] = abs(lon)
            gps[kCGImagePropertyGPSLongitudeRef] = lon >= 0 ? "E" : "W"
            dirty = true
        }

        if gps[kCGImagePropertyGPSImgDirection] == nil, let bearingDeg, bearingDeg.isFinite {
            gps[kCGImagePropertyGPSImgDirection] = BearingSampler.normalizeDegrees(bearingDeg)
            gps[kCGImagePropertyGPSImgDirectionRef] = "T"
            dirty = true
        }

        if exif[kCGImagePropertyExifDateTimeOriginal] == nil, let capturedAtMs {
            let (dt, offset) = formatExifDateTime(capturedAtMs)
            exif[kCGImagePropertyExifDateTimeOriginal] = dt
            exif[kCGImagePropertyExifOffsetTimeOriginal] = offset
            dirty = true
        }

        guard dirty else { return jpegData }

        let outData = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(outData, UTType.jpeg.identifier as CFString, 1, nil) else {
            return jpegData
        }
        var updatedProps: [CFString: Any] = [:]
        if !gps.isEmpty { updatedProps[kCGImagePropertyGPSDictionary] = gps }
        if !exif.isEmpty { updatedProps[kCGImagePropertyExifDictionary] = exif }
        CGImageDestinationAddImageFromSource(dest, source, 0, updatedProps as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { return jpegData }
        return outData as Data
    }

    /// Reads GPS coordinates, camera direction (`GPSImgDirection`), and `DateTimeOriginal` from raw image data.
    static func readExifMeta(_ data: Data) -> PhotoExifMeta {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        else { return PhotoExifMeta() }

        var lat: Double?
        var lon: Double?
        var bearing: Double?
        if let gps = props[kCGImagePropertyGPSDictionary] as? [CFString: Any] {
            if let rawLat = gps[kCGImagePropertyGPSLatitude] as? Double,
               let rawLon = gps[kCGImagePropertyGPSLongitude] as? Double {
                let latRef = (gps[kCGImagePropertyGPSLatitudeRef] as? String)?.uppercased()
                let lonRef = (gps[kCGImagePropertyGPSLongitudeRef] as? String)?.uppercased()
                let signedLat = latRef == "S" ? -abs(rawLat) : rawLat
                let signedLon = lonRef == "W" ? -abs(rawLon) : rawLon
                if isValidGpsCoord(lat: signedLat, lon: signedLon) {
                    lat = signedLat
                    lon = signedLon
                }
            }
            if let dir = gps[kCGImagePropertyGPSImgDirection] as? Double, dir.isFinite {
                bearing = BearingSampler.normalizeDegrees(dir)
            }
        }

        var capturedAtMs: Int64?
        if let exif = props[kCGImagePropertyExifDictionary] as? [CFString: Any] {
            let dtRaw = (exif[kCGImagePropertyExifDateTimeOriginal] as? String)
                ?? (exif[kCGImagePropertyExifDateTimeDigitized] as? String)
            let offsetRaw = exif[kCGImagePropertyExifOffsetTimeOriginal] as? String
            capturedAtMs = parseExifDateTimeMs(dtRaw, offsetRaw: offsetRaw)
        }
        return PhotoExifMeta(lat: lat, lon: lon, bearingDeg: bearing, capturedAtMs: capturedAtMs)
    }

    static func formatExifDateTime(_ epochMs: Int64, timeZone: TimeZone = .current) -> (String, String) {
        let date = Date(timeIntervalSince1970: Double(epochMs) / 1000.0)
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.timeZone = timeZone
        fmt.dateFormat = "yyyy:MM:dd HH:mm:ss"
        let dt = fmt.string(from: date)
        let sec = timeZone.secondsFromGMT(for: date)
        let sign = sec >= 0 ? "+" : "-"
        let absSec = abs(sec)
        let offset = String(format: "%@%02d:%02d", sign, absSec / 3600, (absSec % 3600) / 60)
        return (dt, offset)
    }

    static func parseExifDateTimeMs(_ raw: String?, offsetRaw: String? = nil, fallbackTimeZone: TimeZone = .current) -> Int64? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 19 else { return nil }
        let prefix = String(trimmed.prefix(19))
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.dateFormat = "yyyy:MM:dd HH:mm:ss"
        if let tz = parseOffsetTimeZone(offsetRaw) {
            fmt.timeZone = tz
        } else {
            fmt.timeZone = fallbackTimeZone
        }
        guard let date = fmt.date(from: prefix) else { return nil }
        return Int64((date.timeIntervalSince1970 * 1000.0).rounded())
    }

    private static func parseOffsetTimeZone(_ raw: String?) -> TimeZone? {
        guard let raw else { return nil }
        let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s == "Z" { return TimeZone(secondsFromGMT: 0) }
        guard s.count == 6, (s.hasPrefix("+") || s.hasPrefix("-")),
              let h = Int(s.dropFirst(1).prefix(2)),
              let m = Int(s.dropFirst(4).prefix(2))
        else { return nil }
        let sign = s.hasPrefix("-") ? -1 : 1
        return TimeZone(secondsFromGMT: sign * (h * 3600 + m * 60))
    }

    static func compress(_ data: Data) throws -> Data {
        #if canImport(UIKit)
        guard let image = UIImage(data: data) else {
            throw NSError(domain: "Scout", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not decode image"])
        }
        return try compress(image)
        #else
        return data
        #endif
    }

    #if canImport(UIKit)
    static func compress(_ image: UIImage) throws -> Data {
        let scaled = scaleToMax(image, maxEdge: maxEdgePx)
        guard let jpeg = scaled.jpegData(compressionQuality: jpegQuality) else {
            throw NSError(domain: "Scout", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not compress image"])
        }
        return jpeg
    }

    private static func scaleToMax(_ image: UIImage, maxEdge: Int) -> UIImage {
        let size = image.size
        let longest = max(size.width, size.height)
        let targetW: CGFloat
        let targetH: CGFloat
        if longest > CGFloat(maxEdge) {
            let scale = CGFloat(maxEdge) / longest
            targetW = max((size.width * scale).rounded(), 1)
            targetH = max((size.height * scale).rounded(), 1)
        } else if image.imageOrientation == .up {
            return image
        } else {
            targetW = max(size.width, 1)
            targetH = max(size.height, 1)
        }
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: targetW, height: targetH), format: format)
        return renderer.image { _ in
            image.draw(in: CGRect(x: 0, y: 0, width: targetW, height: targetH))
        }
    }
    #endif

    /// Saves a copy of the exact JPEG bytes (preserving EXIF GPS, direction, and DateTimeOriginal)
    /// to the iPhone Photos library using add-only permission. Best-effort: returns `false` if
    /// permission is denied or the save fails, without failing Scout's own save.
    @discardableResult
    static func saveJpegToGallery(_ jpegBytes: Data) async -> Bool {
        #if canImport(Photos)
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else { return false }
        return await withCheckedContinuation { continuation in
            PHPhotoLibrary.shared().performChanges({
                let request = PHAssetCreationRequest.forAsset()
                let options = PHAssetResourceCreationOptions()
                options.uniformTypeIdentifier = UTType.jpeg.identifier
                request.addResource(with: .photo, data: jpegBytes, options: options)
            }) { success, _ in
                continuation.resume(returning: success)
            }
        }
        #else
        return false
        #endif
    }

    static func sampleSize(width: Int, height: Int, maxEdge: Int) -> Int {
        var sample = 1
        var longest = max(width, height)
        while longest / 2 >= maxEdge {
            longest /= 2
            sample *= 2
        }
        return sample
    }
}
