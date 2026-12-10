// SPDX-License-Identifier: MIT
import Foundation
import Security

struct CcAuthSession: Codable, Equatable, Sendable {
    var accessToken: String
    var refreshToken: String
    var expiresAtMs: Int64
    var userId: String?
    var displayName: String?
}

struct PendingPkce: Codable, Equatable, Sendable {
    var state: String
    var codeVerifier: String
    var redirectUri: String
    var createdAtMs: Int64
}

protocol CcTokenStore: Sendable {
    func loadSession() -> CcAuthSession?
    func saveSession(_ session: CcAuthSession)
    func clearSession()

    func loadPendingPkce() -> PendingPkce?
    func savePendingPkce(_ pkce: PendingPkce)
    func clearPendingPkce()
}

/// Keychain-backed OAuth token store (device-only, after first unlock).
final class KeychainCcTokenStore: CcTokenStore, @unchecked Sendable {
    private let service: String
    private static let sessionAccount = "cc_oauth_session"
    private static let pkceAccount = "cc_oauth_pending_pkce"

    init(service: String = "\(Bundle.main.bundleIdentifier ?? "org.cyclingcommons.scout").cc_auth") {
        self.service = service
    }

    func loadSession() -> CcAuthSession? {
        guard let data = readData(account: Self.sessionAccount) else { return nil }
        return try? JSONDecoder().decode(CcAuthSession.self, from: data)
    }

    func saveSession(_ session: CcAuthSession) {
        guard let data = try? JSONEncoder().encode(session) else { return }
        writeData(data, account: Self.sessionAccount)
    }

    func clearSession() {
        deleteData(account: Self.sessionAccount)
    }

    func loadPendingPkce() -> PendingPkce? {
        guard let data = readData(account: Self.pkceAccount) else { return nil }
        return try? JSONDecoder().decode(PendingPkce.self, from: data)
    }

    func savePendingPkce(_ pkce: PendingPkce) {
        guard let data = try? JSONEncoder().encode(pkce) else { return }
        writeData(data, account: Self.pkceAccount)
    }

    func clearPendingPkce() {
        deleteData(account: Self.pkceAccount)
    }

    private func readData(account: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess else { return nil }
        return result as? Data
    }

    private func writeData(_ data: Data, account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            var addQuery = query
            addQuery[kSecValueData as String] = data
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            SecItemAdd(addQuery as CFDictionary, nil)
        }
    }

    private func deleteData(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

/// Thread-safe in-memory token store for unit tests.
final class InMemoryCcTokenStore: CcTokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var session: CcAuthSession?
    private var pendingPkce: PendingPkce?

    func loadSession() -> CcAuthSession? {
        lock.withLock { session }
    }

    func saveSession(_ session: CcAuthSession) {
        lock.withLock { self.session = session }
    }

    func clearSession() {
        lock.withLock { self.session = nil }
    }

    func loadPendingPkce() -> PendingPkce? {
        lock.withLock { pendingPkce }
    }

    func savePendingPkce(_ pkce: PendingPkce) {
        lock.withLock { self.pendingPkce = pkce }
    }

    func clearPendingPkce() {
        lock.withLock { self.pendingPkce = nil }
    }
}
