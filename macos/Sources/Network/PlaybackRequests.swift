import Foundation
import CryptoKit

/// Interoperate with the public web client API using its current request parameters.
/// Only the digest used by the service is supported. Never persist a playback URL.
private extension String {
    var requestDigest: String {
        Insecure.MD5.hash(data: Data(utf8)).map { String(format: "%02x", $0) }.joined()
    }
}

enum HuyaRequest {
    /// Complete the server-provided template for this stream. Preserve the CDN, bitrate
    /// menu, original expiry, stream name, platform and format from the room response.
    static func playback(_ url: URL, rate: Int, now: Date = Date()) -> URL? {
        guard var c = URLComponents(url: url, resolvingAgainstBaseURL: false),
            Service.huya.owns(c.host), c.scheme == "https"
        else { return nil }
        let stream = url.deletingPathExtension().lastPathComponent
        var items = Dictionary(
            (c.queryItems ?? []).compactMap { item in item.value.map { (item.name, $0) } },
            uniquingKeysWith: { a, _ in a })
        if let fm = items["fm"], let data = Data(base64Encoded: fm),
            let template = String(data: data, encoding: .utf8),
            let type = items["ctype"], let platform = items["t"],
            let expires = items["wsTime"], let deadline = Int(expires, radix: 16),
            Double(deadline) > now.timeIntervalSince1970,
            ["$0", "$1", "$2", "$3"].allSatisfy(template.contains)
        {
            // Anonymous viewer. Never use another account's ID or change the validity period.
            let nowMS = Int64(now.timeIntervalSince1970 * 1000)
            let counter = String(nowMS)
            let context = "\(counter)|\(type)|\(platform)".requestDigest
            var material = template
            for (i, v) in ["0", stream, context, expires].enumerated() {
                material = material.replacingOccurrences(of: "$\(i)", with: v)
            }
            items["wsSecret"] = material.requestDigest
            items["seqid"] = counter
            items["ver"] = "1"
            items["u"] = "0"
            items["sdk_sid"] = counter
            items["sv"] = "2401090219"
        }
        items["ratio"] = rate > 0 ? String(rate) : nil
        items["codec"] = "264"
        c.queryItems = items.keys.sorted().map { URLQueryItem(name: $0, value: items[$0]) }
        c.percentEncodedQuery = c.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        return c.url
    }
}

actor BiliQuery {
    static let shared = BiliQuery()
    private var mix = ""
    private var updated = Date.distantPast
    private let order = [
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12,
        38, 41, 13,
    ]
    func values(_ input: [String: String]) async throws -> [String: String] {
        if updated.timeIntervalSinceNow < -1800 || mix.isEmpty {
            let node = try await Endpoint(.bilibili).api("https://api.bilibili.com/x/web-interface/nav")
                .at("data.wbi_img")
            let names = ["img_url", "sub_url"]
                .compactMap { node.s($0).https?.deletingPathExtension().lastPathComponent }.joined()
            let characters = Array(names)
            guard characters.count >= 64 else { throw AppFailure("B 站没有提供请求信息") }
            mix = String(order.map { characters[$0] })
            updated = Date()
        }
        var params = input
        params["wts"] = String(Int(Date().timeIntervalSince1970))
        let allowed = CharacterSet.alphanumerics
            .intersection(.init(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"))
            .union(.init(charactersIn: "-._~"))
        let query = params.keys.sorted()
            .map { key in
                let value = (params[key] ?? "").filter { !"'!()*".contains($0) }
                return key + "=" + (value.addingPercentEncoding(withAllowedCharacters: allowed) ?? "")
            }
            .joined(separator: "&")
        params["w_rid"] = (query + mix).requestDigest
        return params
    }
}
