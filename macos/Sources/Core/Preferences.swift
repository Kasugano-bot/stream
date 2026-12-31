import Foundation

enum Appearance: String, CaseIterable, Sendable {
    case system = "SYSTEM", light = "LIGHT", dark = "DARK", black = "AMOLED"
    var title: String {
        switch self {
        case .system: return "跟随系统"
        case .light: return "浅色模式"
        case .dark: return "深色模式"
        case .black: return "纯黑省电"
        }
    }
}
enum Aspect: String, CaseIterable, Sendable {
    case fit = "适应屏幕", cover = "铺满裁剪", fill = "拉伸全屏", wide = "16:9", standard = "4:3"
}
enum MessageKind: String, Sendable { case scroll, top, bottom, highlight, system }
struct Message: Identifiable, Equatable, Sendable {
    let id = UUID()
    var name: String
    var text: String
    var color = 0xffffff
    var kind: MessageKind = .scroll
    var deliveryID: Int?
}
struct Mute: Hashable, Sendable {
    var name: String
    var platform: Service?
    var key: String { "\(platform?.id ?? "*"):\(name.lowercased())" }
}
struct Filters: Equatable, Sendable {
    var enabled = true
    var keywords = [String]()
    var nicknames = [Mute]()
    var hideSystem = false
    var hideSuperChat = false
    func allows(_ message: Message, _ platform: Service) -> Bool {
        guard enabled else { return true }
        if hideSystem && message.kind == .system || hideSuperChat && message.kind == .highlight { return false }
        if nicknames.contains(where: {
            ($0.platform == nil || $0.platform == platform)
                && $0.name.caseInsensitiveCompare(message.name) == .orderedSame
        }) {
            return false
        }
        return !keywords.contains { message.text.localizedCaseInsensitiveContains($0) }
    }
    mutating func merge(_ other: Filters) throws {
        if keywords.isEmpty && nicknames.isEmpty && !hideSystem && !hideSuperChat { enabled = other.enabled }
        var words = (keywords + other.keywords).map(\.trimmed)
        var names = (nicknames + other.nicknames).map { Mute(name: $0.name.trimmed, platform: $0.platform) }
        guard
            (words + names.map(\.name))
                .allSatisfy({
                    !$0.isEmpty && $0.utf16.count <= 64 && $0.rangeOfCharacter(from: .controlCharacters) == nil
                })
        else {
            throw AppFailure("请输入 1 至 64 个字符，不能包含换行或控制字符")
        }
        words = words.unique(by: { $0.lowercased() })
        names = names.unique(by: \.key)
        guard max(words.count, names.count) <= 100 else { throw AppFailure("每类屏蔽规则最多 100 条") }
        keywords = words
        nicknames = names
        hideSystem = hideSystem || other.hideSystem
        hideSuperChat = hideSuperChat || other.hideSuperChat
    }
}
struct Comments: Equatable, Sendable {
    var enabled = true
    var area = 0.5
    var opacity = 0.85
    var size = 16.0
    var speed = 1.0
    var stroke = 1.4
    var scroll = true
    var top = true
    var bottom = true
    var limit = 90
}
struct Settings: Equatable, Sendable {
    var defaultPlatform: Service = .bilibili
    var software = false
    var quality = 0
    var theme: Appearance = .system
    var dynamic = true
    var highRefresh = true
    var background = true
    var autoPiP = true
    var recover = true
    var autoUpdate = true
    var compact = false
    var refreshInterval = 60
    var owner = "Kasugano-bot"
    var repo = "stream"
    var comments = Comments()
    var filters = Filters()
    static let qualities = ["原画 / 最高", "蓝光", "超清", "流畅", "性能 · 1080p"]

    init() {}
    init(_ node: JSON) throws {
        defaultPlatform = Service(rawValue: node.s("defaultPlatform")) ?? .bilibili
        software = node.s("decodeMode") == "SOFTWARE_ONLY"
        quality = Int(node.number("preferredQualityRank", 0, 0...4))
        theme = Appearance(rawValue: node.s("themeMode")) ?? .system
        dynamic = node.flag("dynamicColor", true)
        highRefresh = node.flag("highRefreshRate", true)
        background = node.flag("backgroundPlay", true)
        autoPiP = node.flag("autoPiP", true)
        recover = node.flag("autoRefreshOnStall", true)
        autoUpdate = node.flag("autoCheckUpdate", true)
        compact = node.flag("compactFavorites", false)
        refreshInterval = Int(node.number("favoritesRefreshIntervalSec", 60, 0...3600))
        if refreshInterval > 0 { refreshInterval = max(refreshInterval, 15) }
        owner = node.s("githubOwner").or(owner)
        repo = node.s("githubRepo").or(repo)
        let d = node["danmakuConfig"]
        comments = Comments(
            enabled: d.flag("enabled", true), area: d.number("areaFraction", 0.5, 0.25...1),
            opacity: d.number("opacity", 0.85, 0.1...1), size: d.number("fontSizeSp", 16, 10...48),
            speed: d.number("speedFactor", 1, 0.25...3), stroke: d.number("strokeWidthDp", 1.4, 0...4),
            scroll: d.flag("showScroll", true), top: d.flag("showTop", true), bottom: d.flag("showBottom", true),
            limit: Int(d.number("maxOnScreen", 90, 1...200)))
        let f = node["danmakuFilters"]
        if node.has("danmakuFilters") {
            guard f.raw is [String: Any], !f.has("keywords") || f["keywords"].raw is [String],
                !f.has("nicknames") || f["nicknames"].raw is [[String: Any]]
            else { throw AppFailure("屏蔽规则格式无效") }
        }
        var imported = Filters(
            enabled: f.flag("enabled", true), keywords: f["keywords"].array.map(\.string),
            hideSystem: f["hideSystem"].bool, hideSuperChat: f["hideSuperChat"].bool)
        for nick in f["nicknames"].array {
            let p = Service(rawValue: nick.s("platform"))
            if nick["platform"].exists && p == nil { throw AppFailure("不支持的屏蔽平台") }
            imported.nicknames.append(Mute(name: nick.s("name"), platform: p))
        }
        try filters.merge(imported)
    }
    var json: [String: Any] {
        let d = comments, f = filters
        let danmaku: [String: Any] = [
            "enabled": d.enabled, "areaFraction": d.area, "opacity": d.opacity,
            "fontSizeSp": d.size, "speedFactor": d.speed, "strokeWidthDp": d.stroke, "showScroll": d.scroll,
            "showTop": d.top, "showBottom": d.bottom, "maxOnScreen": d.limit,
        ]
        let names: [[String: String]] = f.nicknames.map { nick in
            var value = ["name": nick.name]
            value["platform"] = nick.platform?.rawValue
            return value
        }
        let rules: [String: Any] = [
            "enabled": f.enabled, "keywords": f.keywords, "nicknames": names,
            "hideSystem": f.hideSystem, "hideSuperChat": f.hideSuperChat,
        ]
        return [
            "defaultPlatform": defaultPlatform.rawValue, "decodeMode": software ? "SOFTWARE_ONLY" : "HARDWARE_DEFAULT",
            "preferredQualityRank": quality, "themeMode": theme.rawValue, "dynamicColor": dynamic,
            "highRefreshRate": highRefresh, "backgroundPlay": background, "autoPiP": autoPiP,
            "autoRefreshOnStall": recover, "autoCheckUpdate": autoUpdate, "compactFavorites": compact,
            "favoritesRefreshIntervalSec": refreshInterval, "githubOwner": owner, "githubRepo": repo,
            "danmakuConfig": danmaku, "danmakuFilters": rules,
        ]
    }
}
