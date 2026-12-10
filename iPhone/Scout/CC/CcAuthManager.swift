// SPDX-License-Identifier: MIT
import AuthenticationServices
import CryptoKit
import Foundation
import Security
import UIKit

struct CcAccountState: Equatable, Sendable {
    var signedIn: Bool = false
    var userId: String? = nil
    var displayName: String? = nil
}

struct CcAuthError: LocalizedError, Sendable {
    var message: String
    var requiresReauth: Bool = false

    var errorDescription: String? { message }
}

/// OAuth 2.0 public-client Authorization Code + PKCE (`S256`) manager for Cycling Commons / Atlas.
///
/// Refresh-token rotation is strictly single-flight via `inFlightRefresh` so concurrent API calls
/// never reuse an old refresh token (which would revoke the whole sign-in server-side).
actor CcAuthManager {
    private static let expirySafetyMarginMs: Int64 = 60_000

    private let session: URLSession
    private let discovery: CcDiscoveryClient
    private let tokenStore: CcTokenStore
    private let scoutClientHeader: String
    private let nowMs: @Sendable () -> Int64
    private var inFlightRefresh: Task<String, Error>?

    init(
        session: URLSession = .shared,
        discovery: CcDiscoveryClient,
        tokenStore: CcTokenStore,
        scoutClientHeader: String = InstanceConfig.scoutClientHeader,
        nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.session = session
        self.discovery = discovery
        self.tokenStore = tokenStore
        self.scoutClientHeader = scoutClientHeader
        self.nowMs = nowMs
    }

    func currentAccount() -> CcAccountState {
        guard let s = tokenStore.loadSession() else {
            return CcAccountState(signedIn: false)
        }
        return CcAccountState(
            signedIn: true,
            userId: s.userId,
            displayName: s.displayName
        )
    }

    /// Generates PKCE verifier/challenge + state, stores them, and returns the authorization URL.
    func beginSignIn(instance: InstanceConfig, redirectUri: String = InstanceConfig.oauthRedirectUri) async throws -> URL {
        let server = try await discovery.resolve(instance: instance)
        let verifier = Self.randomBase64Url(byteCount: 32)
        let challenge = Self.sha256Base64Url(verifier)
        let state = Self.randomBase64Url(byteCount: 24)
        tokenStore.savePendingPkce(PendingPkce(
            state: state,
            codeVerifier: verifier,
            redirectUri: redirectUri,
            createdAtMs: nowMs()
        ))
        guard var components = URLComponents(string: server.authorizationEndpoint) else {
            throw CcAuthError(message: "Invalid authorization endpoint.")
        }
        components.queryItems = [
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "client_id", value: instance.oauthClientId),
            URLQueryItem(name: "redirect_uri", value: redirectUri),
            URLQueryItem(name: "scope", value: CcServerConfig.requiredScope),
            URLQueryItem(name: "state", value: state),
            URLQueryItem(name: "code_challenge", value: challenge),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
        ]
        guard let url = components.url else {
            throw CcAuthError(message: "Could not build authorization URL.")
        }
        return url
    }

    /// Runs the full OAuth 2.0 PKCE browser sign-in flow using `ASWebAuthenticationSession`.
    func signInWithWebSession(
        instance: InstanceConfig,
        redirectUri: String = InstanceConfig.oauthRedirectUri,
        callbackScheme: String = InstanceConfig.oauthCallbackScheme
    ) async throws -> CcAccountState {
        let authUrl = try await beginSignIn(instance: instance, redirectUri: redirectUri)
        let callbackUrl = try await WebAuthRunner.authenticate(url: authUrl, callbackScheme: callbackScheme)
        let components = URLComponents(url: callbackUrl, resolvingAgainstBaseURL: false)
        let items = components?.queryItems ?? []
        let query = Dictionary(items.compactMap { item in item.value.map { (item.name, $0) } }, uniquingKeysWith: { _, last in last })
        return try await completeSignIn(
            instance: instance,
            code: query["code"],
            state: query["state"],
            oauthError: query["error"],
            oauthErrorDescription: query["error_description"]
        )
    }

    /// Completes PKCE sign-in from OAuth callback query parameters (`code`, `state`, `error`).
    /// Fetches `GET /v1/me` to populate `display_name`.
    func completeSignIn(
        instance: InstanceConfig,
        code: String?,
        state: String?,
        oauthError: String?,
        oauthErrorDescription: String?
    ) async throws -> CcAccountState {
        let pending = tokenStore.loadPendingPkce()
        tokenStore.clearPendingPkce()

        if let err = oauthError, !err.isEmpty {
            let detail = (oauthErrorDescription?.isEmpty == false) ? oauthErrorDescription! : err
            throw CcAuthError(message: "Sign-in cancelled or denied: \(detail)")
        }
        guard let pending, let state, !state.isEmpty, state == pending.state else {
            throw CcAuthError(message: "Sign-in state mismatch. Please try again.")
        }
        guard let code, !code.isEmpty else {
            throw CcAuthError(message: "Authorization code missing from callback.")
        }

        let server = try await discovery.resolve(instance: instance)
        guard let tokenUrl = URL(string: server.tokenEndpoint) else {
            throw CcAuthError(message: "Invalid token endpoint.")
        }
        var request = URLRequest(url: tokenUrl)
        request.httpMethod = "POST"
        request.applyCcAuth(instance: instance)
        request.setValue(scoutClientHeader, forHTTPHeaderField: "Scout-Client")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.httpBody = Self.formUrlEncoded([
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", pending.redirectUri),
            ("client_id", instance.oauthClientId),
            ("code_verifier", pending.codeVerifier),
        ])

        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw CcAuthError(message: "Invalid server response during token exchange.")
        }
        let body = String(data: data, encoding: .utf8) ?? ""
        if http.statusCode == 401 && isBasicAuthChallenge(http.value(forHTTPHeaderField: "WWW-Authenticate")) {
            throw CcAuthError(message: "Staging HTTP password rejected (401). Check staging configuration.")
        }
        guard (200...299).contains(http.statusCode) else {
            throw CcAuthError(message: Self.parseErrorMessage(body, fallback: "Token exchange failed (\(http.statusCode))"))
        }
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let access = json["access_token"] as? String, !access.isEmpty,
              let refresh = json["refresh_token"] as? String, !refresh.isEmpty
        else {
            throw CcAuthError(message: "Server returned incomplete tokens.")
        }
        let expiresIn = (json["expires_in"] as? NSNumber)?.int64Value ?? 3600

        let profile = await fetchProfile(instance: instance, userinfoUrl: server.userinfoEndpoint, accessToken: access)
        let saved = CcAuthSession(
            accessToken: access,
            refreshToken: refresh,
            expiresAtMs: nowMs() + expiresIn * 1000,
            userId: profile?.id,
            displayName: profile?.displayName
        )
        tokenStore.saveSession(saved)
        return CcAccountState(signedIn: true, userId: saved.userId, displayName: saved.displayName)
    }

    /// Returns a valid access token, serializing refresh-token rotation across concurrent callers.
    func validAccessToken(
        instance: InstanceConfig,
        forceRefresh: Bool = false,
        failedAccessToken: String? = nil
    ) async throws -> String {
        if let existing = inFlightRefresh {
            return try await existing.value
        }

        guard let current = tokenStore.loadSession() else {
            throw CcAuthError(message: "Sign in to \(instance.instanceName) first.", requiresReauth: true)
        }
        if forceRefresh, let failed = failedAccessToken, current.accessToken != failed {
            return current.accessToken
        }
        let notExpired = current.expiresAtMs - nowMs() > Self.expirySafetyMarginMs
        if !forceRefresh && notExpired {
            return current.accessToken
        }

        let task = Task<String, Error> { [self] in
            try await self.performRefresh(instance: instance, current: current)
        }
        inFlightRefresh = task
        defer { inFlightRefresh = nil }
        return try await task.value
    }

    /// Revokes the refresh token at `/oauth/revoke` and always clears local Keychain tokens.
    @discardableResult
    func signOut(instance: InstanceConfig) async -> Bool {
        let current = tokenStore.loadSession()
        tokenStore.clearSession()
        tokenStore.clearPendingPkce()

        guard let refresh = current?.refreshToken else { return true }
        do {
            let server = try await discovery.resolve(instance: instance)
            guard let url = URL(string: server.revocationEndpoint) else { return false }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.applyCcAuth(instance: instance)
            request.setValue(scoutClientHeader, forHTTPHeaderField: "Scout-Client")
            request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            request.httpBody = Self.formUrlEncoded([
                ("token", refresh),
                ("token_type_hint", "refresh_token"),
                ("client_id", instance.oauthClientId),
            ])
            let (_, response) = try await session.data(for: request)
            return ((response as? HTTPURLResponse)?.statusCode ?? 0) < 400
        } catch {
            return false
        }
    }

    private func performRefresh(instance: InstanceConfig, current: CcAuthSession) async throws -> String {
        let server = try await discovery.resolve(instance: instance)
        guard let tokenUrl = URL(string: server.tokenEndpoint) else {
            throw CcAuthError(message: "Invalid token endpoint.")
        }
        var request = URLRequest(url: tokenUrl)
        request.httpMethod = "POST"
        request.applyCcAuth(instance: instance)
        request.setValue(scoutClientHeader, forHTTPHeaderField: "Scout-Client")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.httpBody = Self.formUrlEncoded([
            ("grant_type", "refresh_token"),
            ("refresh_token", current.refreshToken),
            ("client_id", instance.oauthClientId),
        ])

        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw CcAuthError(message: "Invalid server response during token refresh.")
        }
        let body = String(data: data, encoding: .utf8) ?? ""
        if http.statusCode == 401 && isBasicAuthChallenge(http.value(forHTTPHeaderField: "WWW-Authenticate")) {
            throw CcAuthError(
                message: "Staging HTTP password rejected (401). Check staging configuration.",
                requiresReauth: false
            )
        }
        if http.statusCode == 400 || http.statusCode == 401 {
            tokenStore.clearSession()
            throw CcAuthError(
                message: Self.parseHumanErrorMessage(
                    body,
                    fallback: "Your sign-in expired or was revoked. Please sign in again."
                ),
                requiresReauth: true
            )
        }
        guard (200...299).contains(http.statusCode) else {
            throw CcAuthError(message: Self.parseErrorMessage(body, fallback: "Token refresh failed (\(http.statusCode))"))
        }
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let newAccess = json["access_token"] as? String, !newAccess.isEmpty
        else {
            throw CcAuthError(message: "Server returned an empty access token.")
        }
        let rotated = (json["refresh_token"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? current.refreshToken
        let expiresIn = (json["expires_in"] as? NSNumber)?.int64Value ?? 3600
        let updated = CcAuthSession(
            accessToken: newAccess,
            refreshToken: rotated,
            expiresAtMs: nowMs() + expiresIn * 1000,
            userId: current.userId,
            displayName: current.displayName
        )
        tokenStore.saveSession(updated)
        return newAccess
    }

    private func fetchProfile(
        instance: InstanceConfig,
        userinfoUrl: String,
        accessToken: String
    ) async -> (id: String?, displayName: String?)? {
        guard let url = URL(string: userinfoUrl) else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.applyCcAuth(instance: instance, accessToken: accessToken)
        request.setValue(scoutClientHeader, forHTTPHeaderField: "Scout-Client")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode),
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
            else { return nil }
            let id = (json["id"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let name = (json["display_name"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            return (id, name)
        } catch {
            return nil
        }
    }

    static func sha256Base64Url(_ input: String) -> String {
        let digest = SHA256.hash(data: Data(input.utf8))
        return base64Url(Data(digest))
    }

    static func randomBase64Url(byteCount: Int) -> String {
        var bytes = [UInt8](repeating: 0, count: byteCount)
        _ = SecRandomCopyBytes(kSecRandomDefault, byteCount, &bytes)
        return base64Url(Data(bytes))
    }

    static func base64Url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func formUrlEncoded(_ pairs: [(String, String)]) -> Data {
        let allowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        let body = pairs.map { key, value in
            let k = key.addingPercentEncoding(withAllowedCharacters: allowed) ?? key
            let v = value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
            return "\(k)=\(v)"
        }.joined(separator: "&")
        return Data(body.utf8)
    }

    static func parseHumanErrorMessage(_ body: String, fallback: String) -> String {
        guard let data = body.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return fallback }
        if let m = json["message"] as? String, !m.trimmingCharacters(in: .whitespaces).isEmpty { return m }
        if let d = json["error_description"] as? String, !d.trimmingCharacters(in: .whitespaces).isEmpty { return d }
        return fallback
    }

    static func parseErrorMessage(_ body: String, fallback: String) -> String {
        guard let data = body.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return fallback }
        if let m = json["message"] as? String, !m.trimmingCharacters(in: .whitespaces).isEmpty { return m }
        if let d = json["error_description"] as? String, !d.trimmingCharacters(in: .whitespaces).isEmpty { return d }
        if let e = json["error"] as? String, !e.trimmingCharacters(in: .whitespaces).isEmpty { return e }
        return fallback
    }
}

/// Runs `ASWebAuthenticationSession` on the main actor and bridges the completion callback to async/await.
@MainActor
private final class WebAuthRunner: NSObject, ASWebAuthenticationPresentationContextProviding {
    private var session: ASWebAuthenticationSession?

    static func authenticate(url: URL, callbackScheme: String) async throws -> URL {
        let runner = WebAuthRunner()
        return try await runner.start(url: url, callbackScheme: callbackScheme)
    }

    private func start(url: URL, callbackScheme: String) async throws -> URL {
        try await withCheckedThrowingContinuation { continuation in
            var retainedRunner: WebAuthRunner? = self
            let authSession = ASWebAuthenticationSession(
                url: url,
                callbackURLScheme: callbackScheme
            ) { callbackURL, error in
                retainedRunner?.session = nil
                retainedRunner = nil
                if let callbackURL {
                    continuation.resume(returning: callbackURL)
                } else if let authErr = error as? ASWebAuthenticationSessionError,
                          authErr.code == .canceledLogin {
                    continuation.resume(throwing: CcAuthError(message: "Sign-in cancelled."))
                } else {
                    continuation.resume(throwing: CcAuthError(message: error?.localizedDescription ?? "Sign-in failed."))
                }
            }
            authSession.presentationContextProvider = self
            authSession.prefersEphemeralWebBrowserSession = false
            self.session = authSession
            if !authSession.start() {
                retainedRunner?.session = nil
                retainedRunner = nil
                continuation.resume(throwing: CcAuthError(message: "Could not open sign-in page."))
            }
        }
    }

    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        return scenes.flatMap(\.windows).first { $0.isKeyWindow } ?? ASPresentationAnchor()
    }
}
