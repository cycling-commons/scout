// SPDX-License-Identifier: MIT
import Foundation

struct LatLon: Equatable, Sendable {
    var lat: Double
    var lon: Double
}

enum ScoutDraftItem: Identifiable, Equatable, Sendable {
    case pointTag(PointTagDraft)
    case surfaceStretch(SurfaceStretchDraft)
    case photoOnly(PhotoOnlyDraft)

    var id: String { localId }

    var localId: String {
        switch self {
        case .pointTag(let d): d.localId
        case .surfaceStretch(let d): d.localId
        case .photoOnly(let d): d.localId
        }
    }

    var atMs: Int64 {
        switch self {
        case .pointTag(let d): d.atMs
        case .surfaceStretch(let d): d.atMs
        case .photoOnly(let d): d.atMs
        }
    }

    var lat: Double {
        switch self {
        case .pointTag(let d): d.lat
        case .surfaceStretch(let d): d.lat
        case .photoOnly(let d): d.lat
        }
    }

    var lon: Double {
        switch self {
        case .pointTag(let d): d.lon
        case .surfaceStretch(let d): d.lon
        case .photoOnly(let d): d.lon
        }
    }

    var photos: [RidePhoto] {
        switch self {
        case .pointTag(let d): d.photos
        case .surfaceStretch(let d): d.photos
        case .photoOnly(let d): d.photos
        }
    }

    var isPhotoOnly: Bool {
        if case .photoOnly = self { return true }
        return false
    }
}

struct PointTagDraft: Equatable, Sendable {
    var localId: String
    var tag: String
    var detail: Int?
    var atMs: Int64
    var lat: Double
    var lon: Double
    var note: String?
    var photos: [RidePhoto]
}

struct SurfaceStretchDraft: Equatable, Sendable {
    var localId: String
    var detail: Int
    var atMs: Int64
    var lat: Double
    var lon: Double
    var line: [LatLon]
    var note: String?
    var photos: [RidePhoto]
}

struct PhotoOnlyDraft: Equatable, Sendable {
    var localId: String
    var atMs: Int64
    var lat: Double
    var lon: Double
    var title: String?
    var description: String?
    var photos: [RidePhoto]
}

/// An unterminated surface stretch (no END tap and no later tag before ride end).
/// Shown on the "Set the end" map screen; left open it is skipped.
struct OpenSurfaceStretch: Identifiable, Equatable, Sendable {
    var localId: String
    var detail: Int
    var startAtMs: Int64
    var candidateLine: [LatLon]
    var note: String?
    var photos: [RidePhoto]
    var chosenEndIndex: Int? = nil

    var id: String { localId }
    var isResolved: Bool {
        guard let idx = chosenEndIndex else { return false }
        return idx >= 1 && idx < candidateLine.count
    }

    func toSurfaceDraft(maxSegmentPoints: Int = 3000) -> SurfaceStretchDraft? {
        guard let idx = chosenEndIndex, idx >= 1, idx < candidateLine.count else { return nil }
        let sub = Array(candidateLine[0...idx])
        let thinned = RideDraftExtractor.thinLine(sub, maxPoints: maxSegmentPoints)
        guard thinned.count >= 2 else { return nil }
        return SurfaceStretchDraft(
            localId: localId,
            detail: detail,
            atMs: startAtMs,
            lat: thinned[0].lat,
            lon: thinned[0].lon,
            line: thinned,
            note: note,
            photos: photos
        )
    }
}

struct ExtractedRideDrafts: Equatable, Sendable {
    var readyDrafts: [ScoutDraftItem]
    var openStretches: [OpenSurfaceStretch]
    var photosMissingLocation: [RidePhoto]

    func allDraftsToSend(maxSegmentPoints: Int = 3000) -> [ScoutDraftItem] {
        let resolved = openStretches.compactMap { stretch -> ScoutDraftItem? in
            stretch.toSurfaceDraft(maxSegmentPoints: maxSegmentPoints).map(ScoutDraftItem.surfaceStretch)
        }
        return (readyDrafts + resolved).sorted { $0.atMs < $1.atMs }
    }
}

/// Extracts raw Atlas drafts from a local Scout FIT file + companion photos.
/// Never sends the full FIT file or route — only tags, bounded surface stretches (<= 3000 pts), and photos.
enum RideDraftExtractor {
    private static let photoMatchWindowMs: Int64 = 5_000
    private static let earthRadiusM = 6_371_000.0
    static let tagNoteMax = 200
    static let photoTitleMax = 120
    static let photoDescriptionMax = 300

    static func extractFromRide(
        fitFile: URL,
        maxSegmentPoints: Int = 3000,
        maxPhotosPerDraft: Int = 6
    ) throws -> ExtractedRideDrafts {
        let records = try ScoutFitReader.readFile(fitFile)
        let photos = RidePhotoStore.list(fitFile)
        return extract(
            records: records,
            photos: photos,
            maxSegmentPoints: maxSegmentPoints,
            maxPhotosPerDraft: maxPhotosPerDraft
        )
    }

    static func extractStandalonePhotos(_ photos: [RidePhoto]) -> ExtractedRideDrafts {
        var ready: [ScoutDraftItem] = []
        var missingGps: [RidePhoto] = []
        for photo in photos {
            if let lat = photo.lat, let lon = photo.lon {
                let title = String(photo.title.trimmingCharacters(in: .whitespacesAndNewlines).prefix(photoTitleMax))
                let desc = String(photo.note.trimmingCharacters(in: .whitespacesAndNewlines).prefix(photoDescriptionMax))
                ready.append(.photoOnly(PhotoOnlyDraft(
                    localId: "photo_\(photo.id)",
                    atMs: photo.capturedAtMs,
                    lat: lat,
                    lon: lon,
                    title: title.isEmpty ? nil : title,
                    description: desc.isEmpty ? nil : desc,
                    photos: [photo]
                )))
            } else {
                missingGps.append(photo)
            }
        }
        return ExtractedRideDrafts(readyDrafts: ready, openStretches: [], photosMissingLocation: missingGps)
    }

    static func extract(
        records: [ParsedFitRecord],
        photos: [RidePhoto],
        maxSegmentPoints: Int = 3000,
        maxPhotosPerDraft: Int = 6
    ) -> ExtractedRideDrafts {
        let rawTags = collectAndApplyUndo(records)

        struct PendingSurface {
            var startIdx: Int
            var startRecord: ParsedFitRecord
            var detail: Int
        }

        var drafts: [ScoutDraftItem] = []
        var openStretches: [OpenSurfaceStretch] = []
        var openSurface: PendingSurface?
        var seq = 0

        func closeSurface(at endIdx: Int) {
            guard let pending = openSurface else { return }
            openSurface = nil
            let pts = gpsLine(records, from: pending.startIdx, to: endIdx)
            guard pts.count >= 2 else { return }
            let thinned = thinLine(pts, maxPoints: maxSegmentPoints)
            seq += 1
            drafts.append(.surfaceStretch(SurfaceStretchDraft(
                localId: "surface_\(seq)",
                detail: pending.detail,
                atMs: pending.startRecord.unixMs,
                lat: thinned[0].lat,
                lon: thinned[0].lon,
                line: thinned,
                note: nil,
                photos: []
            )))
        }

        for tag in rawTags {
            if tag.poiType == PoiType.surface {
                if openSurface != nil { closeSurface(at: tag.recordIndex) }
                if tag.poiDetail >= Surface.asphalt && tag.poiDetail <= Surface.sand {
                    openSurface = PendingSurface(
                        startIdx: tag.recordIndex,
                        startRecord: tag.record,
                        detail: tag.poiDetail
                    )
                }
            } else {
                // Rule from CC contract: a tag of another type inside a stretch ends the stretch at that tag.
                if openSurface != nil { closeSurface(at: tag.recordIndex) }
                if let lat = tag.record.lat, let lon = tag.record.lon, let tagName = tagNameFor(tag.poiType) {
                    seq += 1
                    drafts.append(.pointTag(PointTagDraft(
                        localId: "tag_\(seq)",
                        tag: tagName,
                        detail: tag.poiDetail > 0 ? tag.poiDetail : nil,
                        atMs: tag.record.unixMs,
                        lat: lat,
                        lon: lon,
                        note: nil,
                        photos: []
                    )))
                }
            }
        }

        if let pending = openSurface, !records.isEmpty {
            let candidate = gpsLine(records, from: pending.startIdx, to: records.count - 1)
            if candidate.count >= 2 {
                seq += 1
                openStretches.append(OpenSurfaceStretch(
                    localId: "open_surface_\(seq)",
                    detail: pending.detail,
                    startAtMs: pending.startRecord.unixMs,
                    candidateLine: candidate,
                    note: nil,
                    photos: []
                ))
            }
        }

        var attachedToReady: [String: [RidePhoto]] = [:]
        var attachedToOpen: [String: [RidePhoto]] = [:]
        var standaloneFromRide: [ScoutDraftItem] = []
        var missingGps: [RidePhoto] = []

        for photo in photos.sorted(by: { $0.capturedAtMs < $1.capturedAtMs }) {
            let bestReady = drafts
                .filter { abs($0.atMs - photo.capturedAtMs) <= photoMatchWindowMs }
                .min { abs($0.atMs - photo.capturedAtMs) < abs($1.atMs - photo.capturedAtMs) }
            let bestOpen = openStretches
                .filter { abs($0.startAtMs - photo.capturedAtMs) <= photoMatchWindowMs }
                .min { abs($0.startAtMs - photo.capturedAtMs) < abs($1.startAtMs - photo.capturedAtMs) }

            let readyDelta = bestReady.map { abs($0.atMs - photo.capturedAtMs) } ?? Int64.max
            let openDelta = bestOpen.map { abs($0.startAtMs - photo.capturedAtMs) } ?? Int64.max

            var attached = false
            if let bestReady, readyDelta <= openDelta {
                var bucket = attachedToReady[bestReady.localId] ?? []
                if bucket.count < maxPhotosPerDraft {
                    bucket.append(photo)
                    attachedToReady[bestReady.localId] = bucket
                    attached = true
                }
            } else if let bestOpen {
                var bucket = attachedToOpen[bestOpen.localId] ?? []
                if bucket.count < maxPhotosPerDraft {
                    bucket.append(photo)
                    attachedToOpen[bestOpen.localId] = bucket
                    attached = true
                }
            }

            if !attached {
                if let lat = photo.lat, let lon = photo.lon {
                    let title = String(photo.title.trimmingCharacters(in: .whitespacesAndNewlines).prefix(photoTitleMax))
                    let desc = String(photo.note.trimmingCharacters(in: .whitespacesAndNewlines).prefix(photoDescriptionMax))
                    standaloneFromRide.append(.photoOnly(PhotoOnlyDraft(
                        localId: "ride_photo_\(photo.id)",
                        atMs: photo.capturedAtMs,
                        lat: lat,
                        lon: lon,
                        title: title.isEmpty ? nil : title,
                        description: desc.isEmpty ? nil : desc,
                        photos: [photo]
                    )))
                } else {
                    missingGps.append(photo)
                }
            }
        }

        let enrichedReady: [ScoutDraftItem] = drafts.map { item in
            guard let ps = attachedToReady[item.localId], !ps.isEmpty else { return item }
            let note = firstCombinedTagNote(ps)
            switch item {
            case .pointTag(var d):
                d.photos = ps
                d.note = note
                return .pointTag(d)
            case .surfaceStretch(var d):
                d.photos = ps
                d.note = note
                return .surfaceStretch(d)
            case .photoOnly:
                return item
            }
        } + standaloneFromRide

        let enrichedOpen: [OpenSurfaceStretch] = openStretches.map { open in
            guard let ps = attachedToOpen[open.localId], !ps.isEmpty else { return open }
            var copy = open
            copy.photos = ps
            copy.note = firstCombinedTagNote(ps)
            return copy
        }

        return ExtractedRideDrafts(
            readyDrafts: enrichedReady.sorted { $0.atMs < $1.atMs },
            openStretches: enrichedOpen,
            photosMissingLocation: missingGps
        )
    }

    private struct NormalizedTag {
        var recordIndex: Int
        var record: ParsedFitRecord
        var poiType: Int
        var poiDetail: Int
    }

    private static func collectAndApplyUndo(_ records: [ParsedFitRecord]) -> [NormalizedTag] {
        var kept: [NormalizedTag] = []
        for (i, rec) in records.enumerated() {
            if rec.poiType == PoiType.none || rec.poiType == 255 { continue }
            let (normType, normDetail) = normalizePoi(rec.poiType, rec.poiDetail)
            if normType != PoiType.surface {
                if let prevIdx = kept.lastIndex(where: { $0.poiType == normType }),
                   rec.unixMs - kept[prevIdx].record.unixMs <= Timings.undoMs {
                    kept.remove(at: prevIdx)
                    continue
                }
            }
            kept.append(NormalizedTag(recordIndex: i, record: rec, poiType: normType, poiDetail: normDetail))
        }
        return kept
    }

    private static func normalizePoi(_ type: Int, _ detail: Int) -> (Int, Int) {
        switch type {
        case PoiType.water: (PoiType.resupply, Resupply.water)
        case PoiType.food: (PoiType.resupply, Resupply.food)
        case PoiType.mechanical: (PoiType.resupply, Resupply.mechanical)
        default: (type, detail)
        }
    }

    static func tagNameFor(_ poiType: Int) -> String? {
        switch poiType {
        case PoiType.resupply: "resupply"
        case PoiType.closure: "closure"
        case PoiType.surface: "surface"
        case PoiType.danger: "notice"
        case PoiType.scenery: "scenery"
        case PoiType.other: "other"
        default: nil
        }
    }

    static func surfaceLabelFor(_ detail: Int) -> String {
        switch detail {
        case Surface.asphalt: "Asphalt"
        case Surface.concrete: "Concrete"
        case Surface.paving: "Paving"
        case Surface.sett: "Sett"
        case Surface.cobbles: "Cobbles"
        case Surface.gravel: "Gravel"
        case Surface.dirt: "Dirt"
        case Surface.sand: "Sand"
        default: "Surface"
        }
    }

    private static func gpsLine(_ records: [ParsedFitRecord], from: Int, to: Int) -> [LatLon] {
        guard !records.isEmpty else { return [] }
        let start = max(from, 0)
        let end = min(to, records.count - 1)
        guard start <= end else { return [] }
        var out: [LatLon] = []
        for i in start...end {
            let r = records[i]
            if let lat = r.lat, let lon = r.lon {
                let pt = LatLon(lat: lat, lon: lon)
                if out.last != pt { out.append(pt) }
            }
        }
        return out
    }

    /// Thin a polyline to at most `maxPoints` while always keeping both exact endpoints.
    static func thinLine(_ points: [LatLon], maxPoints: Int = 3000) -> [LatLon] {
        let cap = max(maxPoints, 2)
        if points.count <= cap { return points }

        var cum = Array(repeating: 0.0, count: points.count)
        for i in 1..<points.count {
            cum[i] = cum[i - 1] + distanceMeters(points[i - 1], points[i])
        }
        let total = cum.last ?? 0
        var out: [LatLon] = []
        out.reserveCapacity(cap)
        out.append(points[0])

        if total <= 0 {
            for k in 1..<(cap - 1) {
                let idx = (k * (points.count - 1)) / (cap - 1)
                out.append(points[idx])
            }
        } else {
            var srcIdx = 1
            for k in 1..<(cap - 1) {
                let targetDist = total * Double(k) / Double(cap - 1)
                while srcIdx < points.count - 2 && cum[srcIdx] < targetDist {
                    srcIdx += 1
                }
                out.append(points[srcIdx])
            }
        }
        out.append(points[points.count - 1])
        return out
    }

    static func polylineDistanceMeters(_ points: [LatLon]) -> Double {
        guard points.count >= 2 else { return 0 }
        var total = 0.0
        for i in 1..<points.count {
            total += distanceMeters(points[i - 1], points[i])
        }
        return total
    }

    static func distanceMeters(_ a: LatLon, _ b: LatLon) -> Double {
        let dLat = (b.lat - a.lat) * .pi / 180.0
        let dLon = (b.lon - a.lon) * .pi / 180.0
        let lat1 = a.lat * .pi / 180.0
        let lat2 = b.lat * .pi / 180.0
        let sLat = sin(dLat / 2)
        let sLon = sin(dLon / 2)
        let h = sLat * sLat + cos(lat1) * cos(lat2) * sLon * sLon
        return 2.0 * earthRadiusM * asin(sqrt(min(max(h, 0.0), 1.0)))
    }

    private static func firstCombinedTagNote(_ photos: [RidePhoto]) -> String? {
        for p in photos {
            let t = p.title.trimmingCharacters(in: .whitespacesAndNewlines)
            let n = p.note.trimmingCharacters(in: .whitespacesAndNewlines)
            let combined: String
            if !t.isEmpty && !n.isEmpty {
                combined = "\(t) — \(n)"
            } else if !t.isEmpty {
                combined = t
            } else {
                combined = n
            }
            let oneLine = combined.replacingOccurrences(of: "\n", with: " ").trimmingCharacters(in: .whitespaces)
            if !oneLine.isEmpty { return String(oneLine.prefix(tagNoteMax)) }
        }
        return nil
    }
}
