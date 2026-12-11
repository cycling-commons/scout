// SPDX-License-Identifier: MIT
import Foundation

struct SentInboxRecord: Codable, Equatable, Sendable {
    var sentAtMs: Int64
    var draftsSent: Int
    var photosSent: Int
    var webUrl: String
}

/// Local-only bookkeeping of what this phone has sent to the Atlas Scout inbox.
/// Never polls the server for review state — only stores the returned `web_url` so the rider
/// can jump straight to their inbox.
final class CcSentStore: @unchecked Sendable {
    private let fileURL: URL
    private let lock = NSLock()

    init(fileURL: URL = CcSentStore.defaultFileURL()) {
        self.fileURL = fileURL
    }

    static func defaultFileURL() -> URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("cc_sent.json")
    }

    static func rideKey(_ fitFileName: String) -> String { "ride:\(fitFileName)" }
    static func photoKey(_ photoId: String) -> String { "photo:\(photoId)" }
    static func ridePhotoKey(_ fitFileName: String, _ photoId: String) -> String { "ridephoto:\(fitFileName):\(photoId)" }

    func get(_ key: String) -> SentInboxRecord? {
        loadAll()[key]
    }

    func loadAll() -> [String: SentInboxRecord] {
        lock.withLock { readUnlocked() }
    }

    func record(_ key: String, entry: SentInboxRecord) {
        lock.withLock {
            var all = readUnlocked()
            all[key] = entry
            writeUnlocked(all)
        }
    }

    func remove(_ key: String) {
        lock.withLock {
            var all = readUnlocked()
            if all.removeValue(forKey: key) != nil {
                writeUnlocked(all)
            }
        }
    }

    private func readUnlocked() -> [String: SentInboxRecord] {
        guard FileManager.default.fileExists(atPath: fileURL.path),
              let data = try? Data(contentsOf: fileURL),
              let decoded = try? JSONDecoder().decode([String: SentInboxRecord].self, from: data)
        else { return [:] }
        return decoded
    }

    private func writeUnlocked(_ all: [String: SentInboxRecord]) {
        guard let data = try? JSONEncoder().encode(all) else { return }
        try? FileManager.default.createDirectory(at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: fileURL, options: .atomic)
    }
}
