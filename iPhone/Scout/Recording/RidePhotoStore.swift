// SPDX-License-Identifier: MIT
import Foundation

/**
 One captured photo, stored either next to a ride FIT (`rides/<stem>/`) or in
 the standalone photos directory (`photos/`). Field names match Android & future upload payload.
 */
struct RidePhoto: Identifiable, Equatable, Sendable {
    var id: String
    var fileName: String
    var fileURL: URL
    var capturedAtMs: Int64
    var lat: Double?
    var lon: Double?
    var accuracyM: Double?
    var bearingDeg: Double? = nil
    var title: String = ""
    var note: String = ""

    /// Backwards-compatible alias for callers expecting the previous single-field name.
    var caption: String { note }
}

/**
 On-device photo sidecar: `<dir>/photos.json` + JPEGs.
 - Ride photos live next to the FIT (`Application Support/rides/<stem>/`).
 - Standalone photos live in `Application Support/photos/`.
 */
enum RidePhotoStore {
    static let manifestName = "photos.json"
    static let titleMax = 120
    static let noteMax = 300
    static let captionMax = 200

    static func standaloneDir() -> URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("photos", isDirectory: true)
    }

    static func companionDir(_ fitFile: URL) -> URL {
        fitFile.deletingLastPathComponent().appendingPathComponent(stem(fitFile), isDirectory: true)
    }

    static func stem(_ fitFile: URL) -> String {
        let name = fitFile.lastPathComponent
        if name.lowercased().hasSuffix(".fit") {
            return String(name.dropLast(4))
        }
        return name
    }

    static func count(_ fitFile: URL) -> Int { countInDir(companionDir(fitFile)) }

    static func list(_ fitFile: URL) -> [RidePhoto] { listInDir(companionDir(fitFile)) }

    static func countStandalone() -> Int { countInDir(standaloneDir()) }

    static func listStandalone() -> [RidePhoto] { listInDir(standaloneDir()) }

    static func countInDir(_ dir: URL) -> Int { listInDir(dir).count }

    static func listInDir(_ dir: URL) -> [RidePhoto] {
        let manifest = dir.appendingPathComponent(manifestName)
        guard FileManager.default.fileExists(atPath: manifest.path),
              let text = try? String(contentsOf: manifest, encoding: .utf8)
        else { return [] }
        return (try? parseManifest(text, dir: dir))?.filter {
            FileManager.default.fileExists(atPath: $0.fileURL.path)
        } ?? []
    }

    @discardableResult
    static func addPreparedJpeg(
        fitFile: URL,
        jpegBytes: Data,
        capturedAtMs: Int64,
        lat: Double?,
        lon: Double?,
        accuracyM: Double?,
        caption: String = "",
        bearingDeg: Double? = nil,
        title: String = "",
        note: String? = nil
    ) throws -> RidePhoto {
        try addPreparedJpegToDir(
            dir: companionDir(fitFile),
            jpegBytes: jpegBytes,
            capturedAtMs: capturedAtMs,
            lat: lat,
            lon: lon,
            accuracyM: accuracyM,
            bearingDeg: bearingDeg,
            title: title,
            note: note ?? caption
        )
    }

    @discardableResult
    static func addStandaloneJpeg(
        jpegBytes: Data,
        capturedAtMs: Int64,
        lat: Double?,
        lon: Double?,
        accuracyM: Double?,
        bearingDeg: Double? = nil,
        title: String = "",
        note: String = ""
    ) throws -> RidePhoto {
        try addPreparedJpegToDir(
            dir: standaloneDir(),
            jpegBytes: jpegBytes,
            capturedAtMs: capturedAtMs,
            lat: lat,
            lon: lon,
            accuracyM: accuracyM,
            bearingDeg: bearingDeg,
            title: title,
            note: note
        )
    }

    @discardableResult
    static func addPreparedJpegToDir(
        dir: URL,
        jpegBytes: Data,
        capturedAtMs: Int64,
        lat: Double?,
        lon: Double?,
        accuracyM: Double?,
        bearingDeg: Double? = nil,
        title: String = "",
        note: String = ""
    ) throws -> RidePhoto {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let existing = listInDir(dir)
        let next = nextId(existing)
        let fileName = "\(next).jpg"
        let jpeg = dir.appendingPathComponent(fileName)
        try jpegBytes.write(to: jpeg)
        let photo = RidePhoto(
            id: next,
            fileName: fileName,
            fileURL: jpeg,
            capturedAtMs: capturedAtMs,
            lat: lat,
            lon: lon,
            accuracyM: accuracyM,
            bearingDeg: bearingDeg.map(BearingSampler.normalizeDegrees),
            title: String(title.trimmingCharacters(in: .whitespacesAndNewlines).prefix(titleMax)),
            note: String(note.trimmingCharacters(in: .whitespacesAndNewlines).prefix(noteMax))
        )
        try writeManifest(dir: dir, photos: existing + [photo])
        return photo
    }

    @discardableResult
    static func updatePhotoMeta(fitFile: URL, photoId: String, title: String, note: String) -> RidePhoto? {
        updateMetaInDir(companionDir(fitFile), photoId: photoId, title: title, note: note)
    }

    @discardableResult
    static func updateStandaloneMeta(photoId: String, title: String, note: String) -> RidePhoto? {
        updateMetaInDir(standaloneDir(), photoId: photoId, title: title, note: note)
    }

    @discardableResult
    static func updateMetaInDir(_ dir: URL, photoId: String, title: String, note: String) -> RidePhoto? {
        let existing = listInDir(dir)
        var updated: RidePhoto?
        let next = existing.map { photo -> RidePhoto in
            guard photo.id == photoId else { return photo }
            var copy = photo
            copy.title = String(title.trimmingCharacters(in: .whitespacesAndNewlines).prefix(titleMax))
            copy.note = String(note.trimmingCharacters(in: .whitespacesAndNewlines).prefix(noteMax))
            updated = copy
            return copy
        }
        if updated != nil {
            try? writeManifest(dir: dir, photos: next)
        }
        return updated
    }

    @discardableResult
    static func deletePhoto(fitFile: URL, photoId: String) -> Bool {
        deletePhotoInDir(companionDir(fitFile), photoId: photoId)
    }

    @discardableResult
    static func deleteStandalonePhoto(photoId: String) -> Bool {
        deletePhotoInDir(standaloneDir(), photoId: photoId)
    }

    @discardableResult
    static func deletePhotoInDir(_ dir: URL, photoId: String) -> Bool {
        let existing = listInDir(dir)
        guard let target = existing.first(where: { $0.id == photoId }) else { return false }
        try? FileManager.default.removeItem(at: target.fileURL)
        let remaining = existing.filter { $0.id != photoId }
        if remaining.isEmpty {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(manifestName))
            try? FileManager.default.removeItem(at: dir)
        } else {
            try? writeManifest(dir: dir, photos: remaining)
        }
        return true
    }

    @discardableResult
    static func deleteCompanion(_ fitFile: URL) -> Bool {
        let dir = companionDir(fitFile)
        if !FileManager.default.fileExists(atPath: dir.path) { return true }
        return (try? FileManager.default.removeItem(at: dir)) != nil
    }

    static func encodeManifest(_ photos: [RidePhoto]) throws -> String {
        var array: [[String: Any]] = []
        for photo in photos {
            var obj: [String: Any] = [
                "id": photo.id,
                "file": photo.fileName,
                "capturedAtMs": photo.capturedAtMs,
                "title": photo.title,
                "note": photo.note,
            ]
            if let lat = photo.lat { obj["lat"] = lat }
            if let lon = photo.lon { obj["lon"] = lon }
            if let accuracyM = photo.accuracyM { obj["accuracyM"] = accuracyM }
            if let bearingDeg = photo.bearingDeg { obj["bearingDeg"] = bearingDeg }
            array.append(obj)
        }
        let data = try JSONSerialization.data(withJSONObject: ["photos": array], options: [])
        return String(data: data, encoding: .utf8) ?? "{}"
    }

    static func parseManifest(_ json: String, dir: URL) throws -> [RidePhoto] {
        guard let data = json.data(using: .utf8),
              let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let array = root["photos"] as? [[String: Any]]
        else { return [] }
        return array.compactMap { obj in
            guard let id = obj["id"] as? String, !id.isEmpty else { return nil }
            let fileName = (obj["file"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "\(id).jpg"
            let note = (obj["note"] as? String) ?? (obj["caption"] as? String) ?? ""
            return RidePhoto(
                id: id,
                fileName: fileName,
                fileURL: dir.appendingPathComponent(fileName),
                capturedAtMs: int64(obj["capturedAtMs"]),
                lat: optionalDouble(obj["lat"]),
                lon: optionalDouble(obj["lon"]),
                accuracyM: optionalDouble(obj["accuracyM"]),
                bearingDeg: optionalDouble(obj["bearingDeg"]).map(BearingSampler.normalizeDegrees),
                title: obj["title"] as? String ?? "",
                note: note
            )
        }
    }

    private static func writeManifest(dir: URL, photos: [RidePhoto]) throws {
        try encodeManifest(photos).write(
            to: dir.appendingPathComponent(manifestName),
            atomically: true,
            encoding: .utf8
        )
    }

    private static func nextId(_ existing: [RidePhoto]) -> String {
        let maxId = existing.compactMap { photo -> Int? in
            let raw = photo.id.hasPrefix("p_") ? String(photo.id.dropFirst(2)) : photo.id
            return Int(raw)
        }.max() ?? 0
        return String(format: "p_%03d", maxId + 1)
    }

    private static func int64(_ value: Any?) -> Int64 {
        if let n = value as? NSNumber { return n.int64Value }
        if let i = value as? Int { return Int64(i) }
        if let i = value as? Int64 { return i }
        return 0
    }

    private static func optionalDouble(_ value: Any?) -> Double? {
        if value == nil || value is NSNull { return nil }
        if let n = value as? NSNumber { return n.doubleValue }
        if let d = value as? Double { return d.isNaN ? nil : d }
        return nil
    }
}
