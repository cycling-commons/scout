// SPDX-License-Identifier: MIT
import Foundation

enum RideShareTarget {
    case atlas
    case file
}

struct PackedRide: Equatable, Sendable {
    var fileURL: URL
    var mime: String
}

enum RideShare {
    private static func stamp(_ date: Date = Date()) -> String {
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.timeZone = TimeZone(secondsFromGMT: 0)
        fmt.dateFormat = "yyyyMMdd-HHmmss"
        return fmt.string(from: date)
    }

    static func packed(_ fitFile: URL) throws -> PackedRide {
        if RideZipPackager.needsZip(fitFile) {
            let zip = FileManager.default.temporaryDirectory
                .appendingPathComponent("shares", isDirectory: true)
                .appendingPathComponent(RideZipPackager.zipNameFor(fitFile))
            return PackedRide(fileURL: try RideZipPackager.pack(fitFile, destZip: zip), mime: "application/zip")
        }
        return PackedRide(fileURL: fitFile, mime: "application/octet-stream")
    }

    static func packedStandalonePhotos(photos: [RidePhoto]? = nil) throws -> PackedRide? {
        let list = photos ?? RidePhotoStore.listStandalone()
        guard !list.isEmpty else { return nil }
        let zip = FileManager.default.temporaryDirectory
            .appendingPathComponent("shares", isDirectory: true)
            .appendingPathComponent("scout-photos-\(stamp()).zip")
        return PackedRide(fileURL: try RideZipPackager.packPhotos(list, destZip: zip), mime: "application/zip")
    }

    static func packedSinglePhoto(_ photo: RidePhoto) throws -> PackedRide {
        let date = Date(timeIntervalSince1970: TimeInterval(photo.capturedAtMs) / 1000)
        let zip = FileManager.default.temporaryDirectory
            .appendingPathComponent("shares", isDirectory: true)
            .appendingPathComponent("scout-photo-\(stamp(date))-\(photo.id).zip")
        return PackedRide(fileURL: try RideZipPackager.packPhotos([photo], destZip: zip), mime: "application/zip")
    }

    /// Copy into the app Documents folder so Files.app can see it (Atlas drop-in flow).
    @discardableResult
    static func copyToDocuments(_ packed: PackedRide) -> URL? {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let dest = docs.appendingPathComponent(packed.fileURL.lastPathComponent)
        do {
            if FileManager.default.fileExists(atPath: dest.path) {
                try FileManager.default.removeItem(at: dest)
            }
            try FileManager.default.copyItem(at: packed.fileURL, to: dest)
            return dest
        } catch {
            return nil
        }
    }
}
