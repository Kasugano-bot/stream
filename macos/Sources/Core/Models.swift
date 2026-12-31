import Foundation

enum Service: String, CaseIterable, Identifiable, Codable, Sendable {
    case bilibili = "BILIBILI", huya = "HUYA", douyu = "DOUYU", douyin = "DOUYIN"
    case kuaishou = "KUAISHOU", twitch = "TWITCH", kick = "KICK"
    var id: String { rawValue.lowercased() }
    var title: String {
        switch self {
        case .bilibili: return "哔哩哔哩"
        case .huya: return "虎牙直播"
        case .douyu: return "斗鱼直播"
        case .douyin: return "抖音直播"
        case .kuaishou: return "快手直播"
        case .twitch: return "Twitch"
        case .kick: return "Kick"
        }
    }
    var short: String { self == .bilibili ? "B站" : title.replacingOccurrences(of: "直播", with: "") }
    var brand: Int {
        switch self {
        case .bilibili: return 0xFB7299
        case .huya: return 0xFF9500
        case .douyu: return 0xFF5D23
        case .douyin: return 0xFE2C55
        case .kuaishou: return 0xFF4906
        case .twitch: return 0x9146FF
        case .kick: return 0x53FC18
        }
    }
    var root: String {
        switch self {
        case .bilibili: return "https://live.bilibili.com"
        case .huya: return "https://www.huya.com"
        case .douyu: return "https://www.douyu.com"
        case .douyin: return "https://live.douyin.com"
        case .kuaishou: return "https://live.kuaishou.com"
        case .twitch: return "https://www.twitch.tv"
        case .kick: return "https://kick.com"
        }
    }
    var domain: String { self == .twitch ? "twitch.tv" : "\(id).com" }
    var supportsLogin: Bool { self != .twitch && self != .kick }
    func owns(_ host: String?) -> Bool {
        guard let h = host?.lowercased() else { return false }
        return h == domain || h.hasSuffix("." + domain)
    }
    static func named(_ value: String) -> Service? {
        let name = value.trimmed.lowercased()
        switch name {
        case "bili", "b站": return .bilibili
        case "hy": return .huya
        case "dy": return .douyu
        case "ks": return .kuaishou
        case "ttv", "tw": return .twitch
        case "kk": return .kick
        case "tiktok": return .douyin
        default: return allCases.first { [$0.id, $0.title, $0.short].contains(name) }
        }
    }
}

enum LiveState: String, Codable, Sendable, CaseIterable {
    case live = "LIVE", replay = "REPLAY", offline = "OFFLINE"
    var title: String { self == .live ? "直播中" : self == .replay ? "轮播" : "未开播" }
    var rank: Int { self == .live ? 0 : self == .replay ? 1 : 2 }
}

struct Room: Identifiable, Hashable, Sendable {
    var platform: Service
    var roomId: String
    var realRoomId = ""
    var title = ""
    var coverUrl = ""
    var streamerName = ""
    var streamerAvatar = ""
    var areaName = ""
    var viewerCount = 0
    var status: LiveState = .live
    var introduction = ""
    var isPinned = false
    var aliases: Set<String> = []
    var id: String { "\(platform.id):\(roomId.lowercased())" }
    var number: String { realRoomId.or(roomId) }
    var name: String { streamerName.or(roomId) }
    var subtitle: String { title.or(areaName).or(platform.title) }
    var address: String { platform.root + (platform == .kuaishou ? "/u/" : "/") + roomId }
    var keys: Set<String> {
        var result = Set(
            aliases.union([realRoomId, roomId]).filter { !$0.isEmpty && $0 != "0" }
                .map {
                    "\(platform.id):\($0.lowercased())"
                })
        result.insert(id)
        return result
    }
    func matches(_ room: Room) -> Bool { platform == room.platform && !keys.isDisjoint(with: room.keys) }
    func refreshed(by update: Room) -> Room {
        var r = update
        r.aliases.formUnion(aliases.union([roomId, realRoomId]))
        r.aliases.subtract(["", "0", r.roomId, r.realRoomId])
        r.isPinned = isPinned || update.isPinned
        r.streamerName = r.streamerName.or(streamerName)
        r.streamerAvatar = r.streamerAvatar.or(streamerAvatar)
        r.coverUrl = r.coverUrl.or(coverUrl)
        r.areaName = r.areaName.or(areaName)
        r.title = r.title.or(title)
        // Stable identifiers keep group membership, list selection and scroll positions alive.
        r.realRoomId = update.number
        r.roomId = roomId
        r.aliases.insert(update.roomId)
        r.aliases.subtract(["", "0", r.roomId, r.realRoomId])
        return r
    }

    static func jump(_ text: String, defaultPlatform: Service? = nil) -> Room? {
        let raw = text.trimmed
        if let prefix = raw.captures(#"^([a-zA-Z站虎牙斗鱼抖音快手哔]+)[\s:/：#-]+([a-zA-Z0-9_-]{1,64})$"#),
            let platform = Service.named(prefix[0]), valid(prefix[1], platform)
        {
            return Room(platform: platform, roomId: prefix[1])
        }
        if let link = raw.captures(
            #"(?i)((?:https?://|purestream://)?(?:[\w-]+\.)*(?:bilibili\.com|huya\.com|douyu\.com|douyin\.com|amemv\.com|iesdouyin\.com|kuaishou\.com|gifshow\.com|twitch\.tv|kick\.com|room)/[a-zA-Z0-9/?&%=_+.#-]+)"#
        )?
        .first,
            let url = URL(string: link.contains("://") ? link : "https://" + link),
            let host = url.host?.lowercased()
        {
            var parts = url.path.split(separator: "/").map(String.init)
            let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            func param(_ keys: String...) -> String? { query.first { keys.contains($0.name) }?.value }
            if url.scheme == "purestream", host == "room", parts.count == 2,
                let p = Service.named(parts[0]), valid(parts[1], p)
            {
                return Room(platform: p, roomId: parts[1])
            }
            guard
                let p = Service.allCases.first(where: { $0.owns(host) })
                    ?? (["webcast.amemv.com", "www.iesdouyin.com", "iesdouyin.com"].contains(host)
                        ? .douyin : (host.hasSuffix(".gifshow.com") ? .kuaishou : nil))
            else { return nil }
            if ["v.douyin.com", "v.kuaishou.com"].contains(host) || (p == .kuaishou && parts.first == "f") {
                return nil
            }
            if let first = parts.first,
                ["h5", "blanc", "beta", "popout", "moderator", "profile", "u", "live"].contains(first)
            {
                parts.removeFirst()
            }
            var id = parts.first ?? ""
            switch p {
            case .douyin: id = parts.last?.trimmingCharacters(in: CharacterSet(charactersIn: "+")) ?? ""
            case .douyu: id = param("rid") ?? id
            case .kuaishou: id = param("principalId", "userId", "eid") ?? parts.last ?? id
            case .twitch: id = param("channel") ?? id
            default: break
            }
            if parts.dropFirst().contains(where: { ["clip", "video", "videos", "clips"].contains($0) }) { return nil }
            return valid(id, p) ? Room(platform: p, roomId: id) : nil
        }
        if let p = defaultPlatform, valid(raw, p) { return Room(platform: p, roomId: raw) }
        return nil
    }
    static func valid(_ value: String, _ p: Service) -> Bool {
        guard
            ![
                "directory", "videos", "video", "login", "search", "browse", "settings", "clip", "clips", "p", "g", "l",
                "u", "category", "categories", "following", "api", "undefined", "null", "0",
            ]
            .contains(value.lowercased())
        else { return false }
        switch p {
        case .bilibili, .douyu, .douyin: return value.range(of: #"^[0-9]{1,24}$"#, options: .regularExpression) != nil
        default: return value.range(of: #"^[A-Za-z0-9_-]{1,64}$"#, options: .regularExpression) != nil
        }
    }
}

struct Category: Hashable, Identifiable, Sendable {
    var platform: Service
    var code: String
    var parentId = ""
    var name: String
    var parentName = ""
    var iconUrl = ""
    var id: String { "\(platform.id):\(parentId):\(code)" }
}

enum StreamType: String, Sendable { case hls = "HLS", flv = "FLV", file = "MP4" }
struct Source: Hashable, Identifiable, Sendable {
    let url: URL
    var quality: String
    var line: String
    var format: StreamType
    var codec = ""
    var bitrate = 0
    var height = 0
    var audioOnly = false
    var referer = ""
    var id: String { url.absoluteString }
    var displayLine: String { [line, format.rawValue, codec].filter { !$0.isEmpty }.joined(separator: " · ") }
    var host: String { url.host ?? "" }
    var description: String { "\(quality) · \(displayLine)" }
    var expires: Date? {
        for pair in URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? [] {
            guard let value = pair.value else { continue }
            let n: Int?
            switch pair.name.lowercased() {
            case "wstime", "txtime": n = Int(value, radix: 16)
            case "expires", "expire", "deadline": n = Int(value)
            default: continue
            }
            if let n, n > 1_500_000_000 { return Date(timeIntervalSince1970: TimeInterval(n)) }
        }
        return nil
    }
}

struct Broadcast: Sendable {
    var room: Room
    var sources: [Source] = []
    var qualities: [String] = []
    var chat = [String: String]()
    var qualityNames: [String] { (qualities + sources.filter { !$0.audioOnly }.map(\.quality)).unique() }
}

struct AppFailure: LocalizedError, Equatable {
    let message: String
    init(_ reason: String) { message = reason }
    var errorDescription: String? { message }
}

extension String {
    var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
    func or(_ other: @autoclosure () -> String) -> String { isEmpty ? other() : self }
    func captures(_ pattern: String) -> [String]? {
        guard let regex = try? NSRegularExpression(pattern: pattern),
            let match = regex.firstMatch(in: self, range: NSRange(startIndex..., in: self))
        else { return nil }
        return (1..<match.numberOfRanges)
            .map { index in
                Range(match.range(at: index), in: self).map { String(self[$0]) } ?? ""
            }
    }
    var plain: String {
        replacingOccurrences(of: #"<[^>]{1,100}>"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: "&amp;", with: "&").replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">").replacingOccurrences(of: "&quot;", with: "\"").trimmed
    }
    var https: URL? {
        let path = hasPrefix("//") ? "https:" + self : self
        guard var c = URLComponents(string: path), ["http", "https"].contains(c.scheme?.lowercased()),
            let h = c.host, !h.isEmpty, c.user == nil, c.password == nil
        else { return nil }
        c.scheme = "https"
        return c.url
    }
}
extension Array {
    func unique<K: Hashable>(by key: (Element) -> K) -> [Element] {
        var seen = Set<K>()
        return filter { seen.insert(key($0)).inserted }
    }
}
extension Array where Element: Hashable {
    func unique() -> [Element] { unique(by: { $0 }) }
}
extension Int {
    var viewers: String {
        if self >= 100_000_000 { return String(format: "%.1f亿", Double(self) / 1e8) }
        if self >= 10_000 { return String(format: "%.1f万", Double(self) / 1e4) }
        return self > 0 ? String(self) : ""
    }
    var duration: String { String(format: "%02d:%02d:%02d", self / 3600, self / 60 % 60, self % 60) }
}
extension Comparable {
    func clipped(_ range: ClosedRange<Self>) -> Self { min(max(self, range.lowerBound), range.upperBound) }
}
