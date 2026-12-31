import Foundation

extension Endpoint {
    func categories() async throws -> [Category] {
        var result = [Category]()
        switch platform {
        case .bilibili:
            let obj = try await api(
                "https://api.live.bilibili.com/room/v1/Area/getList", ["need_entrance": "1", "parent_id": "0"])
            for parent in obj.list("data", "data.list") {
                let id = parent.s("id"), name = parent.s("name")
                for child in parent.list("list", "children") {
                    result.append(
                        Category(
                            platform: platform, code: child.s("id"), parentId: id, name: child.s("name"),
                            parentName: name, iconUrl: child.s("pic", "icon")))
                }
            }
        case .douyu:
            let obj = try await api("https://m.douyu.com/api/cate/list", headers: ["Referer": "https://m.douyu.com/"])
            let parents = Dictionary(
                obj.list("data.cate1Info").map { ($0.s("cate1Id"), $0.s("cate1Name")) }, uniquingKeysWith: { a, _ in a }
            )
            for child in obj.list("data.cate2Info") {
                let id = child.s("cate1Id")
                result.append(
                    Category(
                        platform: platform, code: child.s("cate2Id"), parentId: id, name: child.s("cate2Name"),
                        parentName: parents[id] ?? "", iconUrl: child.s("icon", "cate2Icon", "cate2Pic")))
            }
        case .huya, .kuaishou:
            let groups =
                platform == .huya
                ? [("1", "网游竞技"), ("2", "单机热游"), ("8", "娱乐天地"), ("3", "手游休闲")]
                : ["热门", "网游", "单机", "手游", "棋牌", "娱乐", "综合", "文化"].enumerated()
                    .map { (String($0.offset + 1), $0.element) }
            for start in stride(from: 0, to: groups.count, by: 4) {
                try Task.checkCancellation()
                let batch = await withTaskGroup(of: (Int, [Category]).self) { group in
                    for i in start..<min(start + 4, groups.count) {
                        let (id, name) = groups[i]
                        group.addTask {
                            var rows = [Category]()
                            if platform == .huya {
                                let data = try? await api(
                                    "https://live.cdn.huya.com/liveconfig/game/bussLive", ["bussType": id])
                                for item in data?.list("data") ?? [] where !item["isHide"].bool {
                                    let code = String(item.s("gid").prefix(while: { $0 != "," }))
                                    rows.append(
                                        Category(
                                            platform: platform, code: code, parentId: id,
                                            name: item.s("gameFullName", "gameHostName"),
                                            parentName: name,
                                            iconUrl: "https://huyaimg.msstatic.com/cdnimage/game/\(code)-MS.jpg"))
                                }
                            } else {
                                let data = try? await api(
                                    platform.root + "/live_api/category/data", ["type": id, "page": "1", "size": "30"])
                                for item in data?.list("data.list", "list") ?? [] {
                                    rows.append(
                                        Category(
                                            platform: platform, code: item.s("id"), parentId: id, name: item.s("name"),
                                            parentName: name, iconUrl: item.s("poster", "iconUrl", "icon")))
                                }
                            }
                            return (i, rows)
                        }
                    }
                    var all = [(Int, [Category])]()
                    for await item in group { all.append(item) }
                    return all.sorted { $0.0 < $1.0 }.flatMap { $0.1 }
                }
                result += batch
            }
        case .douyin:
            if let page = try? await response(platform.root + "/", limit: 8 * 1024 * 1024).text {
                let html = page.replacingOccurrences(of: "\\\"", with: "\"")
                let nodes = JSON.embedded(in: html, after: "\"categoryData\":")?.array ?? []
                func add(_ node: JSON, parent: Category?, depth: Int) {
                    let p = node["partition"], id = p.s("id_str", "id")
                    guard !id.isEmpty && depth < 6 else { return }
                    let comp = id + "," + p.s("type").or(parent == nil ? "4" : "1")
                    let category = Category(
                        platform: platform, code: comp, parentId: parent?.code ?? comp,
                        name: p.s("title"), parentName: parent?.name ?? p.s("title"))
                    result.append(category)
                    for child in node.list("sub_partition") { add(child, parent: parent ?? category, depth: depth + 1) }
                }
                for group in nodes { add(group, parent: nil, depth: 0) }
            }
            if result.isEmpty {
                for (id, name) in [
                    ("103,4", "游戏"), ("101,4", "聊天"), ("102,4", "音乐"), ("105,4", "舞蹈"), ("104,4", "二次元"),
                    ("106,4", "文化"),
                ] {
                    result.append(Category(platform: platform, code: id, parentId: id, name: name, parentName: "全部"))
                }
                for (id, name) in [
                    ("1010045", "王者荣耀"), ("1010057", "英雄联盟"), ("1011032", "三角洲行动"), ("1010537", "无畏契约"),
                    ("1010049", "和平精英"), ("1010056", "CS2"),
                ] {
                    result.append(
                        Category(platform: platform, code: id + ",1", parentId: "103,4", name: name, parentName: "游戏"))
                }
            }
        case .twitch:
            let obj = try await gql(
                "query TopCategories { games(first:100) {edges {node {id slug name displayName boxArtURL(width:285,height:380)}}}}"
            )
            for edge in obj.list("games.edges") {
                let n = edge["node"]
                result.append(
                    Category(
                        platform: platform, code: n.s("slug"), parentId: "twitch_top", name: n.s("displayName", "name"),
                        parentName: "热门", iconUrl: n.s("boxArtURL")))
            }
        case .kick:
            let obj = try await api(platform.root + "/api/v1/subcategories", ["page": "1", "limit": "100"])
            for n in obj.array + obj.list("data", "data.subcategories", "subcategories") {
                result.append(
                    Category(
                        platform: platform, code: n.s("slug"), parentId: n.s("category.slug", "category_id"),
                        name: n.s("name"), parentName: n.s("category.name").or("热门"),
                        iconUrl: n.s("banner.url", "banner.src", "banner", "image")))
            }
        }
        let categories = result.filter { !$0.code.isEmpty && !$0.name.isEmpty }.unique(by: \.id)
        if categories.isEmpty { throw AppFailure("没有可用分区，请稍后重试") }
        return categories
    }
}

/// Keep only a bounded set of first pages. Pagination tokens stay with the visible list.
actor CatalogCache {
    static let shared = CatalogCache()
    struct Entry<T> {
        let value: T
        var updated = Date()
    }
    private var front = [Service: Entry<Page>]()
    private var sections = [Service: Entry<[Category]>]()
    private var pending = [Service: Task<Page, Error>]()
    private var pendingCategories = [Service: Task<[Category], Error>]()
    func popular(_ endpoint: Endpoint, refresh: Bool) async throws -> Page {
        let key = endpoint.platform
        if !refresh, let item = front[key], item.updated.timeIntervalSinceNow > -45 { return item.value }
        if let task = pending[key] { return try await task.value }
        let task = Task { try await endpoint.rooms() }
        pending[key] = task
        defer { pending[key] = nil }
        let page = try await task.value
        front[key] = Entry(value: page)
        return page
    }
    func categories(_ endpoint: Endpoint, refresh: Bool) async throws -> [Category] {
        let key = endpoint.platform
        if !refresh, let item = sections[key], item.updated.timeIntervalSinceNow > -600 { return item.value }
        if let task = pendingCategories[key] { return try await task.value }
        let task = Task { try await endpoint.categories() }
        pendingCategories[key] = task
        defer { pendingCategories[key] = nil }
        let list = try await task.value
        sections[key] = Entry(value: list)
        return list
    }
    func clear() {
        front.removeAll()
        sections.removeAll()
        for task in pending.values { task.cancel() }
        for task in pendingCategories.values { task.cancel() }
    }
}
