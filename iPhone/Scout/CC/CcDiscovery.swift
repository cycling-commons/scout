// SPDX-License-Identifier: MIT
import Foundation

/// Runtime endpoints and limits for a Cycling Commons / Scout-compatible server,
/// fetched from `/.well-known/scout-upload.json` with documented fallback paths.
struct CcServerConfig: Equatable, Sendable {
    static let defaultMaxPhotoBytes: Int64 = 15_728_640
    static let defaultMaxPhotosPerDraft = 6
    static let defaultMaxSegmentPoints = 3000
    static let requiredScope = "tags:create photos:create"

    var name: String
    var termsUrl: String?
    var privacyUrl: String?
    var contributionLicense: String?
    var photoLicense: String?
    var authorizationEndpoint: String
    var tokenEndpoint: String
    var revocationEndpoint: String
    var userinfoEndpoint: String
    var draftsEndpoint: String
    var photoUploadEndpoint: String
    var scopesSupported: [String]
    var maxPhotoBytes: Int64 = defaultMaxPhotoBytes
    var maxPhotosPerDraft: Int = defaultMaxPhotosPerDraft
    var maxSegmentPoints: Int = defaultMaxSegmentPoints

    static func fallback(instance: InstanceConfig) -> CcServerConfig {
        let base = instance.baseUrl
        return CcServerConfig(
            name: instance.instanceName,
            termsUrl: "\(base)/terms",
            privacyUrl: "\(base)/privacy",
            contributionLicense: "ODbL-1.0",
            photoLicense: "CC-BY-SA-4.0",
            authorizationEndpoint: "\(base)/oauth/authorize",
            tokenEndpoint: "\(base)/oauth/token",
            revocationEndpoint: "\(base)/oauth/revoke",
            userinfoEndpoint: "\(base)/v1/me",
            draftsEndpoint: "\(base)/v1/scout/drafts",
            photoUploadEndpoint: "\(base)/v1/photos",
            scopesSupported: ["tags:create", "photos:create"]
        )
    }
}

enum CcDiscoveryError: LocalizedError, Sendable {
    case invalidUrl(String)
    case httpsRequired(String)
    case unsupportedSpecVersion(Int)

    var errorDescription: String? {
        switch self {
        case .invalidUrl(let u): "Invalid URL: \(u)"
        case .httpsRequired(let u): "HTTPS required for server URL: \(u)"
        case .unsupportedSpecVersion(let v): "Unsupported scout-upload spec_version: \(v)"
        }
    }
}

actor CcDiscoveryClient {
    private static let cacheTtlMs: Int64 = 24 * 60 * 60 * 1000

    private struct CachedDescriptor: Sendable {
        var baseUrl: String
        var etag: String?
        var fetchedAtMs: Int64
        var config: CcServerConfig
    }

    private let session: URLSession
    private let cacheFile: URL?
    private let nowMs: @Sendable () -> Int64
    private var cached: CachedDescriptor?

    init(
        session: URLSession = .shared,
        cacheFile: URL? = CcDiscoveryClient.defaultCacheFile(),
        nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.session = session
        self.cacheFile = cacheFile
        self.nowMs = nowMs
    }

    static func defaultCacheFile() -> URL {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("scout-upload-discovery.json")
    }

    func resolve(instance: InstanceConfig, forceRefresh: Bool = false) async throws -> CcServerConfig {
        try Self.requireAllowedUrl(instance.baseUrl)
        let fallback = CcServerConfig.fallback(instance: instance)
        var existing: CachedDescriptor?
        if let c = cached, c.baseUrl == instance.baseUrl {
            existing = c
        } else if let disk = loadDiskCache(baseUrl: instance.baseUrl) {
            cached = disk
            existing = disk
        }

        let now = nowMs()
        if !forceRefresh, let existing, now - existing.fetchedAtMs < Self.cacheTtlMs {
            return existing.config
        }

        guard let url = URL(string: instance.discoveryUrl) else {
            return existing?.config ?? fallback
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.applyCcAuth(instance: instance)
        if let etag = existing?.etag {
            request.setValue(etag, forHTTPHeaderField: "If-None-Match")
        }

        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else {
                return existing?.config ?? fallback
            }
            if http.statusCode == 304, var refreshed = existing {
                refreshed.fetchedAtMs = now
                cached = refreshed
                saveDiskCache(refreshed)
                return refreshed.config
            }
            if (200...299).contains(http.statusCode),
               let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] {
                let parsed = try Self.parseDescriptor(obj, instance: instance)
                let entry = CachedDescriptor(
                    baseUrl: instance.baseUrl,
                    etag: http.value(forHTTPHeaderField: "ETag"),
                    fetchedAtMs: now,
                    config: parsed
                )
                cached = entry
                saveDiskCache(entry)
                return parsed
            }
            return existing?.config ?? fallback
        } catch {
            return existing?.config ?? fallback
        }
    }

    static func parseDescriptor(_ root: [String: Any], instance: InstanceConfig) throws -> CcServerConfig {
        let version = (root["spec_version"] as? NSNumber)?.intValue ?? 1
        if version != 1 {
            throw CcDiscoveryError.unsupportedSpecVersion(version)
        }
        let fb = CcServerConfig.fallback(instance: instance)
        func endpoint(_ key: String, _ fallbackValue: String) throws -> String {
            let raw = nonBlank(root[key]) ?? fallbackValue
            try requireAllowedUrl(raw)
            return raw
        }
        let scopes = (root["scopes_supported"] as? [String])?.filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }
            ?? fb.scopesSupported
        let maxPhotoBytes = max((root["max_photo_bytes"] as? NSNumber)?.int64Value ?? fb.maxPhotoBytes, 1024)
        let maxPhotos = min(max((root["max_photos_per_draft"] as? NSNumber)?.intValue ?? fb.maxPhotosPerDraft, 1), 20)
        let maxPts = max((root["max_segment_points"] as? NSNumber)?.intValue ?? fb.maxSegmentPoints, 2)

        return CcServerConfig(
            name: nonBlank(root["name"]) ?? fb.name,
            termsUrl: nonBlank(root["terms_url"]),
            privacyUrl: nonBlank(root["privacy_url"]),
            contributionLicense: nonBlank(root["contribution_license"]),
            photoLicense: nonBlank(root["photo_license"]),
            authorizationEndpoint: try endpoint("authorization_endpoint", fb.authorizationEndpoint),
            tokenEndpoint: try endpoint("token_endpoint", fb.tokenEndpoint),
            revocationEndpoint: try endpoint("revocation_endpoint", fb.revocationEndpoint),
            userinfoEndpoint: try endpoint("userinfo_endpoint", fb.userinfoEndpoint),
            draftsEndpoint: try endpoint("drafts_endpoint", fb.draftsEndpoint),
            photoUploadEndpoint: try endpoint("photo_upload_endpoint", fb.photoUploadEndpoint),
            scopesSupported: scopes,
            maxPhotoBytes: maxPhotoBytes,
            maxPhotosPerDraft: maxPhotos,
            maxSegmentPoints: maxPts
        )
    }

    static func requireAllowedUrl(_ raw: String) throws {
        guard let url = URL(string: raw),
              let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(),
              !host.isEmpty
        else { throw CcDiscoveryError.invalidUrl(raw) }
        let isLocalhost = host == "localhost" || host == "127.0.0.1" || host == "::1"
        if scheme != "https" && !(scheme == "http" && isLocalhost) {
            throw CcDiscoveryError.httpsRequired(raw)
        }
    }

    private func loadDiskCache(baseUrl: String) -> CachedDescriptor? {
        guard let file = cacheFile,
              FileManager.default.fileExists(atPath: file.path),
              let data = try? Data(contentsOf: file),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (root["base_url"] as? String) == baseUrl,
              let desc = root["descriptor"] as? [String: Any]
        else { return nil }
        let inst = InstanceConfig(
            instanceUrl: baseUrl,
            instanceName: (desc["name"] as? String) ?? ""
        )
        guard let config = try? Self.parseDescriptor(desc, instance: inst) else { return nil }
        return CachedDescriptor(
            baseUrl: baseUrl,
            etag: Self.nonBlank(root["etag"]),
            fetchedAtMs: (root["fetched_at_ms"] as? NSNumber)?.int64Value ?? 0,
            config: config
        )
    }

    private func saveDiskCache(_ entry: CachedDescriptor) {
        guard let file = cacheFile else { return }
        let c = entry.config
        var desc: [String: Any] = [
            "spec_version": 1,
            "name": c.name,
            "authorization_endpoint": c.authorizationEndpoint,
            "token_endpoint": c.tokenEndpoint,
            "revocation_endpoint": c.revocationEndpoint,
            "userinfo_endpoint": c.userinfoEndpoint,
            "drafts_endpoint": c.draftsEndpoint,
            "photo_upload_endpoint": c.photoUploadEndpoint,
            "scopes_supported": c.scopesSupported,
            "max_photo_bytes": c.maxPhotoBytes,
            "max_photos_per_draft": c.maxPhotosPerDraft,
            "max_segment_points": c.maxSegmentPoints,
        ]
        if let v = c.termsUrl { desc["terms_url"] = v }
        if let v = c.privacyUrl { desc["privacy_url"] = v }
        if let v = c.contributionLicense { desc["contribution_license"] = v }
        if let v = c.photoLicense { desc["photo_license"] = v }

        var wrapper: [String: Any] = [
            "base_url": entry.baseUrl,
            "fetched_at_ms": entry.fetchedAtMs,
            "descriptor": desc,
        ]
        if let etag = entry.etag { wrapper["etag"] = etag }

        if let data = try? JSONSerialization.data(withJSONObject: wrapper, options: []) {
            try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? data.write(to: file, options: .atomic)
        }
    }

    private static func nonBlank(_ value: Any?) -> String? {
        guard let s = value as? String else { return nil }
        let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }
}

extension URLRequest {
    /// Applies Cycling Commons authentication headers:
    /// - Production (`basicAuthHeader == nil`): `Authorization: Bearer <accessToken>` when authenticated.
    /// - Staging (`basicAuthHeader != null`): `Authorization: Basic <base64>` on every request,
    ///   plus `X-Scout-Token: <accessToken>` (no `Bearer ` prefix) when authenticated.
    mutating func applyCcAuth(instance: InstanceConfig, accessToken: String? = nil) {
        if let basic = instance.basicAuthHeader, !basic.isEmpty {
            setValue(basic, forHTTPHeaderField: "Authorization")
            if let token = accessToken, !token.trimmingCharacters(in: .whitespaces).isEmpty {
                setValue(token, forHTTPHeaderField: "X-Scout-Token")
            }
        } else if let token = accessToken, !token.trimmingCharacters(in: .whitespaces).isEmpty {
            setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
    }
}

func isBasicAuthChallenge(_ wwwAuthenticate: String?) -> Bool {
    guard let header = wwwAuthenticate else { return false }
    return header.trimmingCharacters(in: .whitespaces).lowercased().hasPrefix("basic")
}
