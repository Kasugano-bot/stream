import Foundation

struct FollowGroup: Identifiable, Equatable, Sendable {
    var id = UUID().uuidString
    var name: String
    var keys: Set<String> = []
}

struct Library: Sendable {
    var settings = Settings()
    var follows = [Room]()
    var groups = [FollowGroup]()
    var favorites = [Category]()
    var history = [Room]()
    var searches = [String]()

    func followed(_ room: Room) -> Room? { follows.first(where: { $0.matches(room) }) }
    mutating func toggle(_ room: Room) {
        if let saved = followed(room) {
            follows.removeAll { $0.matches(saved) }
            for i in groups.indices { groups[i].keys.subtract(saved.keys) }
        } else {
            follows.insert(room, at: 0)
        }
    }
    mutating func visit(_ room: Room) {
        history.removeAll { $0.matches(room) }
        history = Array(([room] + history).prefix(100))
        if let i = follows.firstIndex(where: { $0.matches(room) }) {
            follows[i] = follows[i].refreshed(by: room)
        }
    }
    mutating func search(_ value: String) {
        guard !value.trimmed.isEmpty else { return }
        searches = Array(([value.trimmed] + searches).unique(by: { $0.lowercased() }).prefix(20))
    }
    func byAlias() -> [String: String] {
        var index = [String: String]()
        for r in follows {
            for k in r.keys where index[k] == nil { index[k] = r.id }
            index[r.id] = r.id
        }
        return index
    }
    mutating func saveGroup(_ group: FollowGroup) throws {
        let name = group.name.trimmed
        guard (1...24).contains(name.utf16.count), name.rangeOfCharacter(from: .controlCharacters) == nil,
            !["全部", "全部关注", "未分组"].contains(name)
        else { throw AppFailure("请输入有效的分组名，最多 24 个字符") }
        guard !groups.contains(where: { $0.id != group.id && $0.name.lowercased() == name.lowercased() }) else {
            throw AppFailure("已有同名分组")
        }
        let map = byAlias()
        let resolved = Set(group.keys.compactMap { map[$0.lowercased()] })
        let saved = FollowGroup(id: group.id, name: name, keys: resolved)
        if let i = groups.firstIndex(where: { $0.id == group.id }) {
            groups[i] = saved
        } else {
            guard groups.count < 32 else { throw AppFailure("最多 32 个分组") }
            groups.append(saved)
        }
    }
    private static func combined(_ local: [Room], _ incoming: [Room]) -> [Room] {
        var index = [String: Int](), result = [Room]()
        for room in local + incoming {
            let keys = room.keys
            let i: Int
            if let existing = index[room.id] ?? keys.sorted().compactMap({ index[$0] }).first {
                i = existing
                // Keep local display metadata and a stable primary key on merge.
                result[i].isPinned = result[i].isPinned || room.isPinned
                result[i].aliases.formUnion(room.aliases.union([room.roomId, room.realRoomId]))
            } else {
                i = result.count
                result.append(room)
            }
            for key in keys where index[key] == nil { index[key] = i }
        }
        return result
    }
    func restoring(_ backup: Backup, merge: Bool) throws -> Library {
        var new = self
        let b = backup.data
        if backup.has("preferences") {
            if merge {
                if backup.hasFilters { try new.settings.filters.merge(b.settings.filters) }
            } else {
                new.settings = b.settings
                if !backup.hasFilters { new.settings.filters = settings.filters }
            }
        }
        if backup.has("followedRooms") {
            new.follows = Self.combined(merge ? follows : [], b.follows)
            if !merge && backup.has("followGroups") { new.groups.removeAll() }
            let byAlias = new.byAlias()
            for i in new.groups.indices { new.groups[i].keys = Set(new.groups[i].keys.compactMap { byAlias[$0] }) }
            for var group in b.groups {
                if let i = new.groups.firstIndex(where: { $0.name.lowercased() == group.name.lowercased() }) {
                    group.id = new.groups[i].id
                    group.keys.formUnion(new.groups[i].keys)
                } else if new.groups.contains(where: { $0.id == group.id }) {
                    group.id = UUID().uuidString
                }
                try new.saveGroup(group)
            }
        }
        if backup.has("favoriteCategories") {
            new.favorites = ((merge ? favorites : []) + b.favorites).unique(by: \.id)
        }
        if backup.has("watchHistory") {
            new.history = Array(Self.combined(merge ? history : [], b.history).prefix(100))
        }
        if backup.has("searchHistory") {
            new.searches = Array(((merge ? searches : []) + b.searches).unique(by: { $0.lowercased() }).prefix(20))
        }
        return new
    }
    func export() throws -> Data {
        func encodeRoom(_ r: Room) -> [String: Any] {
            let names = r.aliases.subtracting(["", "0", r.roomId, r.realRoomId]).sorted()
            let safe = names.isEmpty ? [:] : ["room_aliases": names.joined(separator: ",")]
            return [
                "platform": r.platform.rawValue, "roomId": r.roomId, "realRoomId": r.number, "title": r.title,
                "coverUrl": r.coverUrl, "streamerName": r.streamerName, "streamerAvatar": r.streamerAvatar,
                "areaName": r.areaName, "viewerCount": r.viewerCount, "onlineText": r.viewerCount.viewers,
                "status": r.status.rawValue, "isPinned": r.isPinned, "extraData": safe,
            ]
        }
        let categories = favorites.map {
            [
                "platform": $0.platform.rawValue, "id": $0.code, "name": $0.name,
                "parentId": $0.parentId, "parentName": $0.parentName, "iconUrl": $0.iconUrl,
            ]
        }
        let savedGroups: [[String: Any]] = groups.map { ["id": $0.id, "name": $0.name, "roomKeys": $0.keys.sorted()] }
        let payload: [String: Any] = [
            "schemaVersion": 2, "appName": "PureStream",
            "exportedAtEpochMs": Int64(Date().timeIntervalSince1970 * 1000), "preferences": settings.json,
            "followedRooms": follows.map(encodeRoom), "watchHistory": history.map(encodeRoom),
            "favoriteCategories": categories, "followGroups": savedGroups, "searchHistory": searches,
        ]
        let encoded = try JSON(payload).encoded()
        guard encoded.count <= Backup.maxBytes else { throw AppFailure("备份超过 8 MiB") }
        return encoded
    }
}

struct Backup: Sendable {
    static let maxBytes = 8 * 1024 * 1024
    let data: Library
    let fields: Set<String>
    let hasFilters: Bool
    func has(_ key: String) -> Bool { fields.contains(key) }
    var summary: String {
        let entries = [
            ("followedRooms", "关注", data.follows.count), ("followGroups", "分组", data.groups.count),
            ("favoriteCategories", "收藏分区", data.favorites.count), ("watchHistory", "观看历史", data.history.count),
            ("searchHistory", "搜索历史", data.searches.count),
        ]
        var lines = entries.compactMap { has($0.0) ? "\($0.1) \($0.2)" : nil }
        if has("preferences") { lines.append("偏好设置") }
        if hasFilters {
            lines.append("屏蔽规则 \(data.settings.filters.nicknames.count + data.settings.filters.keywords.count)")
        }
        return lines.joined(separator: " · ")
    }
    init(_ input: Data) throws {
        guard input.count <= Self.maxBytes else { throw AppFailure("文件超过 8 MiB") }
        let root = try JSON(data: input)
        fields = Set(root.dict.keys)
        let lists = ["followedRooms", "watchHistory", "favoriteCategories", "followGroups", "searchHistory"]
        guard !root.has("appName") || root.s("appName") == "PureStream",
            !root.has("schemaVersion") || ["1", "2"].contains(root.s("schemaVersion")),
            (root.has("preferences") || lists.contains(where: root.has)),
            !root.has("preferences") || root["preferences"].raw is [String: Any],
            !root.has("followGroups") || root.has("followedRooms")
        else { throw AppFailure("无法识别此版本的流光直播备份") }
        for key in lists where root.has(key) {
            guard root[key].raw is [Any] else { throw AppFailure("备份列表格式无效") }
        }
        func service(_ node: JSON) throws -> Service {
            guard let p = Service(rawValue: node.s("platform")) else { throw AppFailure("备份含不支持的平台") }
            return p
        }
        func rooms(_ key: String) throws -> [Room] {
            try root[key].array
                .map { node in
                    let p = try service(node), id = node.s("roomId")
                    guard Room.valid(id, p), node.has("title"), node.has("streamerName") else {
                        throw AppFailure("房间数据不完整")
                    }
                    let extra = node["extraData"]
                    let aliases =
                        extra.s("room_aliases").components(separatedBy: CharacterSet(charactersIn: ",;|")) + [
                            extra.s("requestedRoomId"), extra.s("short_id"),
                        ]
                    return Room(
                        platform: p, roomId: id, realRoomId: node.s("realRoomId").or(id), title: node.s("title"),
                        coverUrl: node.s("coverUrl"), streamerName: node.s("streamerName"),
                        streamerAvatar: node.s("streamerAvatar"),
                        areaName: node.s("areaName"), viewerCount: node["viewerCount"].int,
                        status: LiveState(rawValue: node.s("status")) ?? .live, isPinned: node["isPinned"].bool,
                        aliases: Set(aliases.filter { Room.valid($0, p) }))
                }
        }
        var library = Library()
        library.settings = try Settings(root["preferences"])
        hasFilters = root["preferences"].has("danmakuFilters") && root["schemaVersion"].int >= 2
        library.follows = try rooms("followedRooms")
        library.history = try rooms("watchHistory")
        guard !root.has("searchHistory") || root["searchHistory"].raw is [String] else { throw AppFailure("搜索历史无效") }
        library.searches = root["searchHistory"].array.map(\.string)
        library.favorites = try root["favoriteCategories"].array
            .map {
                guard !$0.s("id").isEmpty, !$0.s("name").isEmpty else { throw AppFailure("分区数据不完整") }
                return Category(
                    platform: try service($0), code: $0.s("id"), parentId: $0.s("parentId"), name: $0.s("name"),
                    parentName: $0.s("parentName"), iconUrl: $0.s("iconUrl"))
            }
        let index = library.byAlias()
        for group in root["followGroups"].array {
            let id = group.s("id")
            guard !id.isEmpty, !library.groups.contains(where: { $0.id == id }),
                !group.has("roomKeys") || group["roomKeys"].raw is [String]
            else { throw AppFailure("分组数据无效") }
            let keys = Set(group["roomKeys"].array.map { $0.string.lowercased() })
            guard keys.allSatisfy({ index[$0] != nil }) else { throw AppFailure("分组引用了不存在的关注") }
            try library.saveGroup(FollowGroup(id: id, name: group.s("name"), keys: keys))
        }
        data = library
    }
    static func read(_ url: URL) throws -> Backup {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        return try Backup(handle.read(upToCount: maxBytes + 1) ?? Data())
    }
}

enum Paths {
    #if TESTING
    static let sandbox = FileManager.default.temporaryDirectory.appendingPathComponent(
        "PureStreamTests-" + UUID().uuidString)
    static let support = sandbox.appendingPathComponent("Library")
    static let movies = sandbox.appendingPathComponent("Movies")
    static let library = support.appendingPathComponent("library.json")
    #else
    static let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("PureStream")
    static let library = support.appendingPathComponent("library.json")
    static let movies = FileManager.default.urls(for: .moviesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("PureStream")
    #endif
    static func make(_ folder: URL) throws {
        try FileManager.default.createDirectory(
            at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    }
}

/// Disk I/O is serialized off the UI thread. A pending write never replaces a newer revision.
actor LibraryStore {
    private var saved: UInt64 = 0
    let url: URL
    init(url: URL = Paths.library) { self.url = url }
    func load() throws -> Library {
        guard FileManager.default.fileExists(atPath: url.path) else { return Library() }
        return try Library().restoring(Backup.read(url), merge: false)
    }
    func save(_ value: Library, revision: UInt64) throws {
        guard revision > saved else { return }
        let bytes = try value.export()
        try Paths.make(url.deletingLastPathComponent())
        try bytes.write(to: url, options: .atomic)
        saved = revision
    }
}
