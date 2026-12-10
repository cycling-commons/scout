// SPDX-License-Identifier: MIT
import Foundation

struct InstanceConfig: Equatable, Sendable {
    var instanceUrl: String
    var instanceName: String
    var oauthClientId: String = "scout-ios"
    /// Optional HTTP Basic Auth header (e.g. `"Basic <base64>"`) for password-protected
    /// staging instances only. Nil in production.
    var basicAuthHeader: String? = nil

    var baseUrl: String { instanceUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")) }

    var reviewUrl: String { "\(baseUrl)/scout/review" }
    var inboxUrl: String { "\(baseUrl)/scout/inbox" }
    var discoveryUrl: String { "\(baseUrl)/.well-known/scout-upload.json" }

    static var scoutClientHeader: String {
        let version = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String)
            .flatMap { $0.isEmpty ? nil : $0 } ?? "1.4.10"
        return "ios/\(version)"
    }

    static var oauthCallbackScheme: String {
        Bundle.main.bundleIdentifier ?? "org.cyclingcommons.scout"
    }

    static var oauthRedirectUri: String {
        "\(oauthCallbackScheme)://oauth/callback"
    }
}

enum InstanceConfigLoader {
    static func load() -> InstanceConfig? {
        guard let url = Bundle.main.url(forResource: "instance", withExtension: "json"),
              let data = try? Data(contentsOf: url),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let instanceUrl = root["instance_url"] as? String,
              let instanceName = root["instance_name"] as? String
        else { return nil }
        let clientId = (root["oauth_client_id"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let basicAuth = (root["basic_auth"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return InstanceConfig(
            instanceUrl: instanceUrl,
            instanceName: instanceName,
            oauthClientId: (clientId?.isEmpty == false) ? clientId! : "scout-ios",
            basicAuthHeader: (basicAuth?.isEmpty == false) ? basicAuth : nil
        )
    }
}
