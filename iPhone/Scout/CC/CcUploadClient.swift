// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation

struct CcUploadedPhoto: Equatable, Sendable {
    var id: String
    var status: String
}

struct CcCreatedDraft: Equatable, Sendable {
    var id: String
    var status: String
    var webUrl: String
}

enum CcUploadError: Equatable, Sendable {
    case authRequired(message: String)
    case actionRequired(errorCode: String, message: String, actionUrl: String?)
    case failed(httpCode: Int?, errorCode: String?, message: String, retryable: Bool)
}

enum CcUploadOutcome<T: Equatable & Sendable>: Equatable, Sendable {
    case success(T)
    case error(CcUploadError)
}

struct CcBatchProgress: Equatable, Sendable {
    var phase: String
    var completed: Int
    var total: Int
}

struct CcBatchResult: Equatable, Sendable {
    var draftsSent: Int
    var photosSent: Int
    var firstWebUrl: String?
    var error: CcUploadError? = nil
}

/// Direct authenticated upload client for Cycling Commons / Atlas:
/// - `POST /v1/photos` (`multipart/form-data`, `202 Accepted` or `409 duplicate`)
/// - `POST /v1/scout/drafts` (`application/json`, `201 Created` or `409 duplicate`)
///
/// Every request sends `Scout-Client: ios/<version>`, `Idempotency-Key: <lowercase hex SHA-256>`,
/// and production Bearer or staging Basic + `X-Scout-Token` auth headers.
final class CcUploadClient: Sendable {
    static let maxDraftJsonBytes = 131_072
    private static let maxAttempts = 3
    private static let maxRetryAfterSec: Int64 = 15

    static let allowedDraftKeys: Set<String> = [
        "tag", "detail", "lat", "lon", "at",
        "note", "title", "description", "segment", "photo_ids",
    ]
    static let forbiddenDraftKeys: Set<String> = [
        "track", "points", "trkpt", "polyline", "records",
        "route", "coordinates", "gpx", "fit",
    ]

    private let session: URLSession
    private let discovery: CcDiscoveryClient
    private let auth: CcAuthManager
    private let scoutClientHeader: String
    private let sleepMs: @Sendable (UInt64) async -> Void

    init(
        session: URLSession = .shared,
        discovery: CcDiscoveryClient,
        auth: CcAuthManager,
        scoutClientHeader: String = InstanceConfig.scoutClientHeader,
        sleepMs: @escaping @Sendable (UInt64) async -> Void = { ms in
            try? await Task.sleep(nanoseconds: ms * 1_000_000)
        }
    ) {
        self.session = session
        self.discovery = discovery
        self.auth = auth
        self.scoutClientHeader = scoutClientHeader
        self.sleepMs = sleepMs
    }

    func sendDrafts(
        instance: InstanceConfig,
        drafts: [ScoutDraftItem],
        onProgress: @Sendable (CcBatchProgress) -> Void = { _ in }
    ) async -> CcBatchResult {
        let server: CcServerConfig
        do {
            server = try await discovery.resolve(instance: instance)
        } catch {
            return CcBatchResult(
                draftsSent: 0,
                photosSent: 0,
                firstWebUrl: nil,
                error: .failed(httpCode: nil, errorCode: "discovery_error", message: error.localizedDescription, retryable: false)
            )
        }

        let totalPhotos = drafts.reduce(0) { $0 + min($1.photos.count, server.maxPhotosPerDraft) }
        let totalSteps = totalPhotos + drafts.count
        var completedSteps = 0
        var photosSent = 0
        var draftsSent = 0
        var firstWebUrl: String?

        for draft in drafts {
            var uploadedPhotoIds: [String] = []
            for photo in draft.photos.prefix(server.maxPhotosPerDraft) {
                onProgress(CcBatchProgress(
                    phase: "Uploading photo \(photosSent + 1) of \(totalPhotos)…",
                    completed: completedSteps,
                    total: totalSteps
                ))
                let lat: Double
                let lon: Double
                if case .photoOnly = draft {
                    lat = photo.lat ?? draft.lat
                    lon = photo.lon ?? draft.lon
                } else {
                    lat = draft.lat
                    lon = draft.lon
                }
                switch await uploadPhoto(instance: instance, server: server, photo: photo, lat: lat, lon: lon) {
                case .success(let uploaded):
                    uploadedPhotoIds.append(uploaded.id)
                    photosSent += 1
                    completedSteps += 1
                case .error(let err):
                    return CcBatchResult(draftsSent: draftsSent, photosSent: photosSent, firstWebUrl: firstWebUrl, error: err)
                }
            }

            onProgress(CcBatchProgress(
                phase: "Sending draft \(draftsSent + 1) of \(drafts.count)…",
                completed: completedSteps,
                total: totalSteps
            ))
            switch await createDraft(instance: instance, server: server, draft: draft, photoIds: uploadedPhotoIds) {
            case .success(let created):
                if firstWebUrl == nil { firstWebUrl = created.webUrl }
                draftsSent += 1
                completedSteps += 1
            case .error(let err):
                return CcBatchResult(draftsSent: draftsSent, photosSent: photosSent, firstWebUrl: firstWebUrl, error: err)
            }
        }

        onProgress(CcBatchProgress(phase: "Done", completed: totalSteps, total: totalSteps))
        return CcBatchResult(
            draftsSent: draftsSent,
            photosSent: photosSent,
            firstWebUrl: firstWebUrl ?? instance.inboxUrl,
            error: nil
        )
    }

    func uploadPhoto(
        instance: InstanceConfig,
        server: CcServerConfig,
        photo: RidePhoto,
        lat: Double,
        lon: Double
    ) async -> CcUploadOutcome<CcUploadedPhoto> {
        guard FileManager.default.fileExists(atPath: photo.fileURL.path),
              let bytes = try? Data(contentsOf: photo.fileURL)
        else {
            return .error(.failed(httpCode: nil, errorCode: "missing_file", message: "Photo file is missing on this phone.", retryable: false))
        }
        if Int64(bytes.count) > server.maxPhotoBytes {
            return .error(.failed(
                httpCode: 413,
                errorCode: "payload_too_large",
                message: "Photo exceeds the \(server.maxPhotoBytes / (1024 * 1024)) MB limit.",
                retryable: false
            ))
        }
        guard let url = URL(string: server.photoUploadEndpoint) else {
            return .error(.failed(httpCode: nil, errorCode: "bad_url", message: "Invalid photo upload URL.", retryable: false))
        }
        let idempotencyKey = Self.sha256Hex(bytes)
        let boundary = "ScoutBoundary-\(UUID().uuidString)"
        let multipartBody = Self.buildMultipartPhotoBody(
            boundary: boundary,
            fileName: photo.fileName,
            jpegBytes: bytes,
            lat: lat,
            lon: lon,
            bearingDeg: photo.bearingDeg,
            accuracyM: photo.accuracyM
        )

        return await executeAuthorized(
            instance: instance,
            buildRequest: { token in
                var req = URLRequest(url: url)
                req.httpMethod = "POST"
                req.applyCcAuth(instance: instance, accessToken: token)
                req.setValue(self.scoutClientHeader, forHTTPHeaderField: "Scout-Client")
                req.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")
                req.setValue("application/json", forHTTPHeaderField: "Accept")
                req.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
                req.httpBody = multipartBody
                return req
            },
            parseSuccess: { code, body in
                guard code == 202 || code == 200 || code == 201 || code == 409 else { return nil }
                guard let data = body.data(using: .utf8),
                      let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                      let id = json["id"] as? String, !id.isEmpty
                else {
                    return .error(.failed(httpCode: code, errorCode: "bad_response", message: "Server returned no photo id.", retryable: false))
                }
                let status = (json["status"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "pending_scan"
                return .success(CcUploadedPhoto(id: id, status: status))
            }
        )
    }

    func createDraft(
        instance: InstanceConfig,
        server: CcServerConfig,
        draft: ScoutDraftItem,
        photoIds: [String]
    ) async -> CcUploadOutcome<CcCreatedDraft> {
        guard let url = URL(string: server.draftsEndpoint) else {
            return .error(.failed(httpCode: nil, errorCode: "bad_url", message: "Invalid drafts URL.", retryable: false))
        }
        let bodyBytes: Data
        do {
            let jsonText = try Self.buildDraftJson(draft: draft, photoIds: photoIds, maxSegmentPoints: server.maxSegmentPoints)
            bodyBytes = Data(jsonText.utf8)
        } catch {
            return .error(.failed(httpCode: nil, errorCode: "invalid_draft", message: error.localizedDescription, retryable: false))
        }
        if bodyBytes.count > Self.maxDraftJsonBytes {
            return .error(.failed(httpCode: 413, errorCode: "payload_too_large", message: "Draft exceeds the 128 KB limit.", retryable: false))
        }
        let idempotencyKey = Self.sha256Hex(bodyBytes)

        return await executeAuthorized(
            instance: instance,
            buildRequest: { token in
                var req = URLRequest(url: url)
                req.httpMethod = "POST"
                req.applyCcAuth(instance: instance, accessToken: token)
                req.setValue(self.scoutClientHeader, forHTTPHeaderField: "Scout-Client")
                req.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")
                req.setValue("application/json", forHTTPHeaderField: "Accept")
                req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
                req.httpBody = bodyBytes
                return req
            },
            parseSuccess: { code, body in
                guard code == 201 || code == 200 || code == 409 else { return nil }
                guard let data = body.data(using: .utf8),
                      let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                      let id = json["id"] as? String, !id.isEmpty
                else {
                    return .error(.failed(httpCode: code, errorCode: "bad_response", message: "Server returned no draft id.", retryable: false))
                }
                let rawWebUrl = (json["web_url"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                let webUrl: String
                if let u = rawWebUrl {
                    webUrl = u.hasPrefix("/") ? "\(instance.baseUrl)\(u)" : u
                } else {
                    webUrl = instance.inboxUrl
                }
                let status = (json["status"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "draft"
                return .success(CcCreatedDraft(id: id, status: status, webUrl: webUrl))
            }
        )
    }

    private func executeAuthorized<T: Equatable & Sendable>(
        instance: InstanceConfig,
        buildRequest: (String) -> URLRequest,
        parseSuccess: (Int, String) -> CcUploadOutcome<T>?
    ) async -> CcUploadOutcome<T> {
        var didRefresh = false
        var attempt = 0
        while attempt < Self.maxAttempts {
            attempt += 1
            let token: String
            do {
                token = try await auth.validAccessToken(instance: instance)
            } catch let authErr as CcAuthError {
                if authErr.requiresReauth {
                    return .error(.authRequired(message: authErr.message))
                }
                return .error(.failed(httpCode: nil, errorCode: "auth_error", message: authErr.message, retryable: true))
            } catch {
                return .error(.failed(httpCode: nil, errorCode: "auth_error", message: error.localizedDescription, retryable: true))
            }

            let data: Data
            let response: URLResponse
            do {
                (data, response) = try await session.data(for: buildRequest(token))
            } catch {
                if attempt < Self.maxAttempts {
                    await sleepMs(backoffMs(attempt))
                    continue
                }
                return .error(.failed(
                    httpCode: nil,
                    errorCode: "network_error",
                    message: "Network error: \(error.localizedDescription)",
                    retryable: true
                ))
            }

            guard let http = response as? HTTPURLResponse else {
                return .error(.failed(httpCode: nil, errorCode: "bad_response", message: "Unexpected response from server.", retryable: true))
            }
            let code = http.statusCode
            let body = String(data: data, encoding: .utf8) ?? ""
            let retryAfterSec = http.value(forHTTPHeaderField: "Retry-After")
                .flatMap { Int64($0.trimmingCharacters(in: .whitespaces)) }
            let wwwAuth = http.value(forHTTPHeaderField: "WWW-Authenticate")

            if let ok = parseSuccess(code, body) {
                return ok
            }

            let errJson = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
            let errCode = (errJson?["error"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let errMessage = (errJson?["message"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                ?? defaultErrorMessage(code)
            let rawErrUrl = (errJson?["url"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let errUrl = rawErrUrl.map { $0.hasPrefix("/") ? "\(instance.baseUrl)\($0)" : $0 }

            switch code {
            case 401:
                if isBasicAuthChallenge(wwwAuth) {
                    return .error(.failed(
                        httpCode: 401,
                        errorCode: "staging_auth_failed",
                        message: "Staging HTTP password rejected (401). Check staging configuration.",
                        retryable: false
                    ))
                }
                if !didRefresh {
                    didRefresh = true
                    do {
                        _ = try await auth.validAccessToken(
                            instance: instance,
                            forceRefresh: true,
                            failedAccessToken: token
                        )
                        attempt -= 1
                        continue
                    } catch let authErr as CcAuthError {
                        return .error(.authRequired(message: authErr.message))
                    } catch {
                        return .error(.authRequired(message: "Your sign-in expired. Please sign in again."))
                    }
                }
                return .error(.authRequired(message: errMessage))

            case 403:
                if errCode == "terms_not_accepted" || errCode == "photo_consent_required" {
                    return .error(.actionRequired(errorCode: errCode!, message: errMessage, actionUrl: errUrl))
                }
                return .error(.failed(httpCode: code, errorCode: errCode, message: errMessage, retryable: false))

            case 400, 413, 415, 422:
                return .error(.failed(httpCode: code, errorCode: errCode, message: errMessage, retryable: false))

            case 429:
                let waitSec = min(max(retryAfterSec ?? 2, 1), Self.maxRetryAfterSec)
                if attempt < Self.maxAttempts && (retryAfterSec == nil || retryAfterSec! <= Self.maxRetryAfterSec) {
                    await sleepMs(UInt64(waitSec) * 1000)
                    continue
                }
                return .error(.failed(httpCode: code, errorCode: errCode ?? "rate_limited", message: errMessage, retryable: true))

            case 500...599:
                if attempt < Self.maxAttempts {
                    let waitMs: UInt64
                    if code == 503, let ra = retryAfterSec {
                        waitMs = UInt64(min(max(ra, 1), Self.maxRetryAfterSec)) * 1000
                    } else {
                        waitMs = backoffMs(attempt)
                    }
                    await sleepMs(waitMs)
                    continue
                }
                return .error(.failed(httpCode: code, errorCode: errCode, message: errMessage, retryable: true))

            default:
                return .error(.failed(httpCode: code, errorCode: errCode, message: errMessage, retryable: false))
            }
        }
        return .error(.failed(httpCode: nil, errorCode: "retry_exhausted", message: "Upload failed after retries.", retryable: true))
    }

    private func backoffMs(_ attempt: Int) -> UInt64 {
        1000 * UInt64(1 << max(attempt - 1, 0))
    }

    private func defaultErrorMessage(_ code: Int) -> String {
        switch code {
        case 401: "Your sign-in expired. Please sign in again."
        case 403: "Permission denied by server."
        case 413: "Upload is too large for the server."
        case 429: "Too many uploads right now. Please try again later."
        case 500...599: "Server error (\(code)). Your local copy is safe — try again later."
        default: "Upload failed (HTTP \(code))."
        }
    }

    /// Builds a strict `POST /v1/scout/drafts` JSON body conforming to the Atlas contract.
    /// Automatically thins very long surface segments if serialized JSON exceeds 128 KB.
    static func buildDraftJson(
        draft: ScoutDraftItem,
        photoIds: [String],
        maxSegmentPoints: Int = 3000
    ) throws -> String {
        var pointCap = maxSegmentPoints
        while true {
            var obj: [String: Any] = [:]
            switch draft {
            case .pointTag(let d):
                obj["tag"] = d.tag
                if let detail = d.detail { obj["detail"] = detail }
                obj["lat"] = roundCoord(d.lat)
                obj["lon"] = roundCoord(d.lon)
                obj["at"] = formatIsoUtc(d.atMs)
                if let note = d.note?.trimmingCharacters(in: .whitespacesAndNewlines), !note.isEmpty {
                    obj["note"] = String(note.prefix(RideDraftExtractor.tagNoteMax))
                }
                if !photoIds.isEmpty {
                    obj["photo_ids"] = photoIds
                }

            case .surfaceStretch(let d):
                guard (1...8).contains(d.detail) else {
                    throw NSError(domain: "CcUploadClient", code: 1, userInfo: [
                        NSLocalizedDescriptionKey: "Surface detail must be 1..8, was \(d.detail)",
                    ])
                }
                let thinned = RideDraftExtractor.thinLine(d.line, maxPoints: pointCap)
                guard let start = thinned.first, let end = thinned.last, thinned.count >= 2 else {
                    throw NSError(domain: "CcUploadClient", code: 2, userInfo: [
                        NSLocalizedDescriptionKey: "Surface stretch needs at least 2 points.",
                    ])
                }
                obj["tag"] = "surface"
                obj["detail"] = d.detail
                obj["lat"] = roundCoord(start.lat)
                obj["lon"] = roundCoord(start.lon)
                obj["at"] = formatIsoUtc(d.atMs)
                if let note = d.note?.trimmingCharacters(in: .whitespacesAndNewlines), !note.isEmpty {
                    obj["note"] = String(note.prefix(RideDraftExtractor.tagNoteMax))
                }
                if !photoIds.isEmpty {
                    obj["photo_ids"] = photoIds
                }
                let lineArr: [[NSDecimalNumber]] = thinned.map { [roundCoord($0.lon), roundCoord($0.lat)] }
                obj["segment"] = [
                    "a": [roundCoord(start.lon), roundCoord(start.lat)],
                    "b": [roundCoord(end.lon), roundCoord(end.lat)],
                    "line": lineArr,
                ]

            case .photoOnly(let d):
                obj["lat"] = roundCoord(d.lat)
                obj["lon"] = roundCoord(d.lon)
                obj["at"] = formatIsoUtc(d.atMs)
                if let title = d.title?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty {
                    obj["title"] = String(title.prefix(RideDraftExtractor.photoTitleMax))
                }
                if let desc = d.description?.trimmingCharacters(in: .whitespacesAndNewlines), !desc.isEmpty {
                    obj["description"] = String(desc.prefix(RideDraftExtractor.photoDescriptionMax))
                }
                obj["photo_ids"] = photoIds
            }

            for key in obj.keys {
                precondition(!forbiddenDraftKeys.contains(key), "Forbidden draft key: \(key)")
                precondition(allowedDraftKeys.contains(key), "Unexpected draft key: \(key)")
            }

            let data = try JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])
            if case .surfaceStretch = draft, data.count > maxDraftJsonBytes, pointCap > 20 {
                pointCap = (pointCap * 3) / 4
                continue
            }
            return String(data: data, encoding: .utf8) ?? "{}"
        }
    }

    static func buildMultipartPhotoBody(
        boundary: String,
        fileName: String,
        jpegBytes: Data,
        lat: Double,
        lon: Double,
        bearingDeg: Double?,
        accuracyM: Double?
    ) -> Data {
        var body = Data()
        let safeFileName = fileName.replacingOccurrences(of: "\"", with: "")
        body.append(Data("--\(boundary)\r\n".utf8))
        body.append(Data("Content-Disposition: form-data; name=\"photo\"; filename=\"\(safeFileName)\"\r\n".utf8))
        body.append(Data("Content-Type: image/jpeg\r\n\r\n".utf8))
        body.append(jpegBytes)
        body.append(Data("\r\n".utf8))

        func appendField(_ name: String, _ value: String) {
            body.append(Data("--\(boundary)\r\n".utf8))
            body.append(Data("Content-Disposition: form-data; name=\"\(name)\"\r\n\r\n".utf8))
            body.append(Data("\(value)\r\n".utf8))
        }

        appendField("lat", String(format: "%.6f", locale: Locale(identifier: "en_US_POSIX"), lat))
        appendField("lon", String(format: "%.6f", locale: Locale(identifier: "en_US_POSIX"), lon))
        if let bearingDeg {
            appendField("bearing_deg", String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), bearingDeg))
        }
        if let accuracyM {
            appendField("accuracy_m", String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), accuracyM))
        }
        body.append(Data("--\(boundary)--\r\n".utf8))
        return body
    }

    static func formatIsoUtc(_ epochMs: Int64) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: Date(timeIntervalSince1970: Double(epochMs) / 1000.0))
    }

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static let coordRounding = NSDecimalNumberHandler(
        roundingMode: .plain,
        scale: 6,
        raiseOnExactness: false,
        raiseOnOverflow: false,
        raiseOnUnderflow: false,
        raiseOnDivideByZero: false
    )

    private static func roundCoord(_ value: Double) -> NSDecimalNumber {
        NSDecimalNumber(value: value).rounding(accordingToBehavior: coordRounding)
    }
}
