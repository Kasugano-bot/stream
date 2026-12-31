import Foundation

struct Page: Sendable {
    var items: [Room]
    var next = ""
    var exhausted = false
    var scope = ""
}

extension Endpoint {
    func rooms(page: Int = 1, cursor: String = "", category: Category? = nil, search: String = "") async throws -> Page
    {
        let number = String(page)
        let find = !search.isEmpty
        var raw = [JSON](), next = "", finished = false
        switch platform {
        case .bilibili:
            if find {
                let result = try await api(
                    "https://api.bilibili.com/x/web-interface/search/type",
                    [
                        "search_type": "live", "keyword": search, "page": number, "cover_type": "user_cover",
                        "highlight": "0",
                    ],
                    headers: ["Referer": "https://search.bilibili.com/"], useAccount: true)
                try result.check()
                raw = result.list("data.result.live_room", "data.result") + result.list("data.result.live_user")
            } else {
                let base = "https://api.live.bilibili.com/room/v3/area/getRoomList"
                let params = [
                    "platform": "web", "parent_area_id": category?.parentId ?? "0",
                    "area_id": category?.code.components(separatedBy: "_").last ?? "0",
                    "cate_id": "0", "sort_type": "online", "page_size": "30", "page": number,
                ]
                let obj = try await api(base, params, useAccount: true)
                try obj.check()
                raw = obj.list("data.list", "data")
            }
        case .huya:
            if find {
                let result = try await api(
                    "https://search.cdn.huya.com/",
                    [
                        "m": "Search", "do": "getSearchContent", "q": search,
                        "uid": "0", "v": "1", "typ": "-5", "livestate": "0", "rows": "30",
                        "start": String((page - 1) * 30),
                    ])
                raw = result.list("response.3.docs") + result.list("response.1.docs")
            } else {
                var q = ["m": "LiveList", "do": "getLiveListByPage", "tagAll": "0", "page": number]
                q["gameId"] = category?.code
                let obj = try await api(platform.root + "/cache.php", q)
                try obj.check()
                raw = obj.list("data.datas")
            }
        case .douyu:
            let obj: JSON
            if find {
                obj = try await api(
                    platform.root + "/japi/search/api/searchShow", ["kw": search, "page": number, "pageSize": "20"],
                    useAccount: true)
            } else if let cat = category {
                guard Int(cat.code) != nil else { throw AppFailure("分区编号无效") }
                obj = try await api(platform.root + "/gapi/rkc/directory/mixList/2_\(cat.code)/\(page)")
            } else {
                obj = try await api(platform.root + "/japi/weblist/apinc/allpage/6/\(page)")
            }
            try obj.check()
            raw = obj.list("data.rl", "data.relateShow")
        case .douyin:
            let obj: JSON
            if find {
                obj = try await api(
                    "https://www.douyin.com/aweme/v1/web/live/search/",
                    [
                        "aid": "6383", "device_platform": "webapp", "keyword": search, "search_channel": "aweme_live",
                        "offset": String((page - 1) * 10), "count": "10", "version_code": "190500",
                    ],
                    headers: [
                        "Referer": Self.officialSearch(.douyin, keyword: search)?.absoluteString ?? platform.root
                    ], useAccount: true)
                if obj["status_code"].int != 0 || obj.list("data").isEmpty {
                    if page > 1 { return Page(items: [], exhausted: true) }
                    let groups = (try? await CatalogCache.shared.categories(self, refresh: false)) ?? []
                    if let category = groups.first(where: { $0.name.localizedCaseInsensitiveContains(search) }),
                        let list = try? await rooms(category: category), !list.items.isEmpty
                    {
                        return Page(items: list.items, exhausted: true, scope: "抖音仅返回「\(category.name)」分区")
                    }
                    let popular = try await CatalogCache.shared.popular(self, refresh: false)
                    let matches = popular.items.filter {
                        ($0.name + " " + $0.title + " " + $0.areaName).localizedCaseInsensitiveContains(search)
                    }
                    return Page(items: matches, exhausted: true, scope: "抖音仅匹配热门直播")
                }
            } else {
                let partition = (category?.code ?? "720,1").components(separatedBy: ",")
                var params = Self.douyinParameters
                params.merge([
                    "count": "24", "offset": String((page - 1) * 24), "partition": partition.first ?? "720",
                    "partition_type": partition.last ?? "1", "req_from": "2", "enter_from": "link_share",
                ]) { _, b in b }
                if let value = try? await api(
                    platform.root + "/webcast/web/partition/detail/room/v2/", params, useAccount: true),
                    !value.list("data.data").isEmpty
                {
                    obj = value
                } else if category == nil && page == 1 {
                    obj = try await api(
                        platform.root + "/webcast/feed/",
                        [
                            "aid": "6383", "app_name": "douyin_web",
                            "live_id": "1", "device_platform": "web", "language": "zh-CN", "count": "20",
                            "source_key": "web_homepage_hot_web_live_card",
                        ], useAccount: true)
                    finished = true
                } else if let category, page == 1, partition.count == 2,
                    let key = Int(partition[0]), let type = Int(partition[1]), key > 0, type > 0
                {
                    let pageData = try await response(
                        platform.root + "/categorynew/\(type)_\(key)",
                        useAccount: true, limit: 6 * 1024 * 1024)
                    let rooms = Self.categoryCards(pageData.text)
                    guard !rooms.isEmpty else { throw AppFailure("平台暂时无法提供「\(category.name)」分区") }
                    obj = JSON(["data": rooms.map(\.raw)])
                    finished = true
                } else if page > 1 {
                    return Page(items: [], exhausted: true)
                } else {
                    throw AppFailure("平台暂时无法提供该分区")
                }
            }
            try obj.check()
            raw = obj.list("data.data", "data")
        case .kuaishou:
            if find {
                let ref = try HTTP.address(platform.root + "/search", ["keyword": search]).absoluteString
                let fields = ["keyword": search, "page": number, "lssid": cursor]
                let obj = try await api(
                    platform.root + "/live_api/search/author", fields, headers: ["Referer": ref], useAccount: true)
                try obj.check()
                raw = obj.list("data.list", "list")
                next = obj.s("data.ussid", "ussid")
                if !session.isEmpty {
                    var live = fields
                    live["pageSize"] = "20"
                    if let result = try? await api(
                        platform.root + "/live_api/search/liveStream", live,
                        headers: ["Referer": ref], useAccount: true)
                    {
                        raw = result.list("data.list", "list") + raw
                    }
                }
                if raw.isEmpty && page == 1 {
                    let popular = try await CatalogCache.shared.popular(self, refresh: false)
                    let matches = popular.items.filter {
                        ($0.name + " " + $0.title + " " + $0.areaName).localizedCaseInsensitiveContains(search)
                    }
                    return Page(items: matches, exhausted: true, scope: "快手仅匹配热门直播")
                }
            } else if let category {
                let board = category.code.count < 7 ? "gameboard" : "non-gameboard"
                var q = ["page": number, "pageSize": "20", "filterType": "0", "gameId": category.code]
                if !cursor.isEmpty { q["cursor"] = cursor }
                let obj = try await api(platform.root + "/live_api/" + board + "/list", q)
                try obj.check()
                raw = obj.list("data.list", "list")
                next = obj.s("data.cursor", "cursor")
                finished = !obj["data"].flag("hasMore", true)
            } else {
                let obj = try await api(platform.root + "/live_api/home/list")
                try obj.check()
                for group in obj.list("data.list", "list") {
                    let games = group.list("gameLiveInfo")
                    for g in games.isEmpty ? [group] : games {
                        let list = g.list("liveInfo")
                        raw.append(contentsOf: list.isEmpty ? [g] : list)
                    }
                }
                finished = true
            }
        case .twitch:
            let result = try await twitchCatalog(search: search, category: category, cursor: cursor)
            raw = result.0
            next = result.1
            finished = next.isEmpty
        case .kick:
            if find {
                let obj = try await api(
                    "https://search.kick.com/api/v1/search/enriched", ["query": search],
                    headers: ["x-app-platform": "web"])
                raw = obj.list("data.livestreams", "livestreams") + obj.list("data.channels", "channels")
                finished = true
            } else if page == 1 && category == nil,
                let obj = try? await api(
                    "https://web.kick.com/api/v1/livestreams", ["limit": "30", "sort": "viewer_count_desc"]),
                !obj.list("data.livestreams", "livestreams", "data").isEmpty
            {
                raw = obj.list("data.livestreams", "livestreams", "data")
            } else {
                var params = ["page": number, "limit": "30", "sort": "desc"]
                if let cat = category {
                    if cat.code.hasPrefix("parent:") {
                        params["category"] = String(cat.code.dropFirst(7))
                    } else {
                        params["subcategory"] = cat.code
                    }
                }
                let obj = try await api(platform.root + "/stream/livestreams/all", params)
                raw = obj.list("data.livestreams", "livestreams", "data")
                if raw.isEmpty { raw = obj.array }
            }
        }
        let cards = raw.compactMap { card($0, search: find) }.unique(by: \.id)
        if cards.isEmpty && !find && page == 1 && category == nil { throw AppFailure("\(platform.short)暂时没有返回直播列表") }
        return Page(items: Array(cards.prefix(180)), next: next, exhausted: finished || cards.isEmpty)
    }

    static func officialSearch(_ platform: Service, keyword: String) -> URL? {
        guard !keyword.trimmed.isEmpty else { return nil }
        switch platform {
        case .douyin:
            var url = URLComponents()
            url.scheme = "https"
            url.host = "www.douyin.com"
            url.path = "/search/" + keyword
            url.queryItems = [URLQueryItem(name: "type", value: "live")]
            return url.url
        case .kuaishou:
            return try? HTTP.address(platform.root + "/search", ["keyword": keyword])
        default: return nil
        }
    }
    static func categoryCards(_ html: String) -> [JSON] {
        for chunk in html.components(separatedBy: "self.__pace_f.push(").dropFirst() where chunk.contains("roomsData") {
            guard let end = chunk.range(of: ")</script>"),
                let frame = try? JSON(text: String(chunk[..<end.lowerBound])),
                let list = JSON.embedded(in: frame[1].string, after: "\"roomsData\":")
            else { continue }
            let rows = list.list("data")
            if !rows.isEmpty { return rows }
        }
        return []
    }
    static let douyinParameters = [
        "aid": "6383", "app_name": "douyin_web", "live_id": "1", "device_platform": "web",
        "language": "zh-CN", "cookie_enabled": "true", "screen_width": "1920", "screen_height": "1080",
        "browser_language": "zh-CN", "browser_platform": "MacIntel", "browser_name": "Safari",
        "browser_version": "18.0", "browser_online": "true",
    ]

    func card(_ item: JSON, search: Bool = false) -> Room? {
        var room = Room(platform: platform, roomId: "")
        switch platform {
        case .bilibili:
            room.roomId = item.s("roomid", "room_id", "roomId")
            room.title = item.s("title", "room_title").plain
            room.streamerName = item.s("uname", "name").plain
            room.streamerAvatar = item.s("face", "uface")
            room.coverUrl = item.s("cover", "user_cover", "keyframe", "pic", "room_cover")
            room.areaName = item.s("area_name", "area_v2_name", "area")
            room.viewerCount = item["online"].int
            if item.s("live_status", "is_live") == "0" { room.status = .offline }
        case .huya:
            room.roomId = item.s("profileRoom", "room_id")
            room.title = item.s("introduction", "roomName", "game_introduction", "game_roomName").plain
            room.streamerName = item.s("nick", "game_nick", "game_nickName").plain
            room.streamerAvatar = item.s("avatar180", "game_avatarUrl180", "game_imgUrl")
            room.coverUrl = item.s("screenshot", "game_screenshot")
            room.areaName = item.s("gameFullName", "gameHostName", "gameName").plain
            room.viewerCount = Int(item.s("totalCount", "userCount", "game_total_count")) ?? 0
            if item.s("live_status", "game_liveStatus") == "0" { room.status = .offline }
        case .douyu:
            room.roomId = item.s("rid", "room_id", "roomId")
            room.title = item.s("rn", "roomName", "room_name", "description").plain
            room.streamerName = item.s("nn", "nickName", "nickname", "owner_name").plain
            room.areaName = item.s("c2name", "cateName", "second_lvl_name", "cate2_name")
            room.coverUrl = item.s("rs16", "rs1", "roomSrc", "room_src", "room_pic")
            room.streamerAvatar = item.s("av", "avatar", "avatar_mid")
            if !room.coverUrl.isEmpty && !room.coverUrl.contains("/")
                || (room.coverUrl.https == nil && !room.coverUrl.isEmpty)
            {
                room.coverUrl = "https://rpic.douyucdn.cn/" + room.coverUrl
            }
            if room.streamerAvatar.https == nil && !room.streamerAvatar.isEmpty {
                room.streamerAvatar = "https://apic.douyucdn.cn/upload/" + room.streamerAvatar
            }
            room.viewerCount = Int(item.s("ol", "hot", "online")) ?? 0
            if item.s("isLive", "show_status") == "0" || item.s("show_status") == "2" { room.status = .offline }
        case .douyin:
            let data =
                (try? JSON(text: item.s("lives.rawdata", "rawdata", "live_info.rawdata")))
                ?? (item["room"].exists ? item["room"] : (item["data"].exists ? item["data"] : item))
            room.realRoomId = data.s("id_str", "id")
            room.roomId = item.s("web_rid").or(data.s("owner.web_rid", "web_rid")).or(room.realRoomId)
            room.title = data.s("title").plain
            room.streamerName = data.s("owner.nickname", "nickname").plain
            room.streamerAvatar = data.s("owner.avatar_thumb.url_list.0", "owner.avatar_medium.url_list.0")
            room.coverUrl = data.s("cover.url_list.0", "background.url_list.0").or(room.streamerAvatar)
            room.viewerCount = Int(data.s("user_count", "stats.user_count", "stats.total_user")) ?? 0
            room.areaName = item.s("tag_name", "game_tag.tag_name").or(data.s("partition.title", "game_tag.tag_name"))
            if data.s("status") == "4" { room.status = .offline }
        case .kuaishou:
            room.roomId = item.s(
                "author.id", "author.principalId", "user.id", "author.user_id", "principalId", "userId", "id")
            room.streamerName =
                item.s("author.name", "author.user_name", "user.name", "name", "user_name", "userName").plain
            room.streamerAvatar = item.s("author.avatar", "author.headurl", "user.avatar", "avatar", "headurl")
            room.title = item.s("caption", "liveStream.caption", "description", "author.description").plain
            room.coverUrl = item.s("poster", "coverUrl", "gameInfo.poster", "liveStream.poster").or(room.streamerAvatar)
            room.areaName = item.s("gameInfo.name", "gameName")
            room.viewerCount = item["watchingCount"].int
            if search && !item["living"].bool && !item["isLiving"].bool && !item["liveStream"].exists {
                room.status = .offline
            }
        case .twitch:
            let host = item["broadcaster"].exists ? item["broadcaster"] : item
            let live = item["broadcaster"].exists ? item : item["stream"]
            room.roomId = host.s("login")
            room.streamerName = host.s("displayName")
            room.streamerAvatar = host.s("profileImageURL")
            room.title = live.s("title").or(host.s("broadcastSettings.title", "lastBroadcast.title"))
            room.coverUrl = live.s("previewImageURL").or(host.s("offlineImageURL"))
            room.areaName = live.s("game.displayName", "game.name").or(host.s("broadcastSettings.game.displayName"))
            room.viewerCount = live["viewersCount"].int
            room.status = live.exists ? (live.s("type") == "rerun" ? .replay : .live) : .offline
            room.introduction = host.s("description")
        case .kick:
            let host = item["channel"].exists ? item["channel"] : item
            let live = item["livestream"].exists ? item["livestream"] : item
            room.roomId = host.s("slug", "channel_slug", "user.username", "username").lowercased()
            room.streamerName = host.s("user.username", "username", "name", "slug")
            room.streamerAvatar = host.s("user.profile_pic", "profile_pic", "profile_picture", "profilepic")
            room.title = live.s("session_title", "title").plain
            room.coverUrl = live.s("thumbnail.url", "thumbnail.src", "thumbnail", "thumbnail_url")
                .or(host.s("banner_image.url"))
            room.areaName = live.s("categories.0.name", "category.name", "subcategory.name")
            room.viewerCount = live["viewer_count"].int
            if (item.has("livestream") && !item["livestream"].exists) || !live.flag("is_live", true) {
                room.status = .offline
            }
        }
        guard Room.valid(room.roomId, platform) else { return nil }
        return room
    }
}

extension JSON {
    func check() throws {
        for name in ["error", "code", "status_code"] {
            if let code = Int(self[name].string), code != 0 && code != 200 {
                throw AppFailure("平台暂时无法提供数据（\(code)）")
            }
        }
    }
}

extension Endpoint {
    static let twitchStream =
        "id title type viewersCount previewImageURL(width:640,height:360) game { id slug name displayName }"
    static let twitchUser =
        "id login displayName description profileImageURL(width:150) offlineImageURL broadcastSettings { title game { displayName } } stream { \(twitchStream) }"
    func gql(_ query: String, _ variables: [String: Any] = [:]) async throws -> JSON {
        let body = try JSON(["query": query, "variables": variables]).encoded()
        let result = try await api(
            "https://gql.twitch.tv/gql", headers: ["Client-ID": "ue6666qo983tsx6so1t0vnawi233wa"], body: body)
        guard result["data"].exists else { throw AppFailure("Twitch 请求失败，请稍后重试") }
        return result["data"]
    }
    private func twitchCatalog(search: String, category: Category?, cursor: String) async throws -> ([JSON], String) {
        var params = [String: String]()
        if !cursor.isEmpty { params["cursor"] = cursor }
        if !search.isEmpty {
            params["query"] = search
            let result = try await gql(
                """
                query SearchChannels($query:String!, $cursor:String) {
                  searchFor(userQuery:$query, platform:"web", target:{index:CHANNEL,cursor:$cursor,limit:30}) {
                    channels { cursor edges { item { ... on User { \(Self.twitchUser) } } } }
                  }
                }
                """, params
            )
            .at("searchFor.channels")
            return (result.list("edges").map { $0["item"] }, result.s("cursor"))
        }
        let stream =
            "streams(first:30,after:$cursor){pageInfo{hasNextPage} edges{cursor node{\(Self.twitchStream) broadcaster{id login displayName profileImageURL(width:150)}}}}"
        let q: String
        if let cat = category {
            params["slug"] = cat.code
            q = "query CategoryStreams($slug:String,$cursor:Cursor){game(slug:$slug){\(stream)}}"
        } else {
            q = "query PopularStreams($cursor:Cursor){\(stream)}"
        }
        let result = try await gql(q, params).at(category == nil ? "streams" : "game.streams")
        let edges = result.list("edges")
        return (edges.map { $0["node"] }, result.at("pageInfo.hasNextPage").bool ? edges.last?.s("cursor") ?? "" : "")
    }
}
