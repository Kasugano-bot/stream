import Foundation

extension Endpoint {
    func broadcast(_ input: Room, quality: String? = nil, detailsOnly: Bool = false) async throws -> Broadcast {
        guard Room.valid(input.roomId, platform), input.platform == platform else { throw AppFailure("房间号无效") }
        let result: Broadcast
        switch platform {
        case .bilibili: result = try await bili(input, quality: quality, detailsOnly: detailsOnly)
        case .huya: result = try await huya(input)
        case .douyu: result = try await douyu(input, detailsOnly: detailsOnly)
        case .douyin: result = try await douyin(input)
        case .kuaishou: result = try await kuaishou(input)
        case .twitch: result = try await twitch(input, detailsOnly: detailsOnly)
        case .kick: result = try await kick(input, detailsOnly: detailsOnly)
        }
        var resolved = result
        resolved.room = input.refreshed(by: result.room)
        resolved.sources = result.sources.unique(by: \.id).filter { ($0.expires?.timeIntervalSinceNow ?? 60) > 2 }
        return resolved
    }

    // Bilibili serves only the requested rendition per response. Pass the
    // preference on the first request to avoid a second round trip at startup.
    static func initialQuality(_ service: Service, rank: Int) -> String? {
        guard service == .bilibili else { return nil }
        switch rank {
        case 1, 4: return biliNames["400"]
        case 2: return biliNames["250"]
        case 3: return biliNames["80"]
        default: return nil
        }
    }

    private func bili(_ target: Room, quality: String?, detailsOnly: Bool) async throws -> Broadcast {
        let host = "https://api.live.bilibili.com/"
        let info = try await api(host + "room/v1/Room/get_info", ["room_id": target.roomId], useAccount: true)
        try info.check()
        let data = info["data"]
        var room = target
        room.realRoomId = data.s("room_id").or(target.roomId)
        room.title = data.s("title").plain
        room.coverUrl = data.s("user_cover", "keyframe")
        room.introduction = data.s("description").plain
        room.areaName = data.s("area_name")
        room.viewerCount = data["online"].int
        room.status = data["live_status"].int == 1 ? .live : data["live_status"].int == 2 ? .replay : .offline
        if let short = Int(data.s("short_id")), short > 0 { room.aliases.insert(String(short)) }
        if room.streamerName.isEmpty || !detailsOnly {
            if let profile = try? await api(host + "live_user/v1/Master/info", ["uid": data.s("uid")]).at("data.info") {
                room.streamerName = profile.s("uname").or(room.streamerName)
                room.streamerAvatar = profile.s("face").or(room.streamerAvatar)
            }
        }
        if detailsOnly || room.status == .offline { return Broadcast(room: room) }
        let object = try await api(
            host + "xlive/web-room/v2/index/getRoomPlayInfo",
            [
                "room_id": room.number, "protocol": "0,1", "format": "0,1,2", "codec": "0,1,2",
                "qn": Self.biliNames.first(where: { $0.value == quality })?.key ?? "10000",
                "platform": "web", "ptype": "8", "dolby": "5",
            ], useAccount: true)
        try object.check()
        let play = object.at("data.playurl_info.playurl")
        var sources = [Source](), codes = [Int]()
        for track in play.list("stream") {
            for format in track.list("format") {
                let type: StreamType = format.s("format_name") == "flv" ? .flv : .hls
                for codec in format.list("codec") {
                    let qn = codec.s("current_qn")
                    let q = Self.biliNames[qn] ?? "QN \(qn)"
                    codes += codec.list("accept_qn").map(\.int)
                    for node in codec.list("url_info") {
                        let path = node.s("host") + codec.s("base_url") + node.s("extra")
                        guard let url = path.https else { continue }
                        let server = url.host ?? ""
                        let name = server.components(separatedBy: ".").first ?? server
                        sources.append(
                            Source(
                                url: url, quality: q, line: name, format: type,
                                codec: codec.s("codec_name").uppercased(),
                                height: ["80": 360, "150": 480, "250": 720, "400": 1080][qn] ?? 0,
                                referer: room.address))
                    }
                }
            }
        }
        let qualities = codes.unique().sorted(by: >).compactMap { Self.biliNames[String($0)] }
        sources = sources.sorted { Self.serverCost($0) < Self.serverCost($1) }
        return Broadcast(room: room, sources: sources, qualities: qualities)
    }
    static let biliNames = [
        "30000": "杜比", "20000": "4K", "10000": "原画", "400": "蓝光", "250": "超清", "150": "高清", "80": "流畅",
    ]
    private static func serverCost(_ source: Source) -> Int {
        let low = source.host.contains("mcdn") || source.host.contains("szbdyd") || source.host.first?.isNumber == true
        return (low ? 100 : 0) + (source.format == .flv ? 0 : 10) + (source.codec == "AVC" ? 0 : 1)
    }

    private func huya(_ target: Room) async throws -> Broadcast {
        let response = try await api(
            "https://mp.huya.com/cache.php",
            ["m": "Live", "do": "profileRoom", "roomid": target.roomId, "showSecret": "1"], useAccount: true)
        let data = response["data"], profile = data["profileInfo"], live = data["liveData"], stream = data["stream"]
        guard profile.exists || live.exists else { throw AppFailure("虎牙没有返回该房间资料") }
        var room = card(live) ?? target
        room.realRoomId = live.s("profileRoom").or(profile.s("profileRoom")).or(target.roomId)
        room.streamerName = room.streamerName.or(profile.s("nick"))
        room.streamerAvatar = room.streamerAvatar.or(profile.s("avatar180"))
        room.introduction = live.s("contentIntro", "introduction").plain
        let preview = live.s("sHlsUrl", "replayHlsUrl")
        room.status = data.s("liveStatus") == "ON" ? .live : (preview.isEmpty ? .offline : .replay)
        var sources = [Source]()
        let names = ["TX": "腾讯云", "AL": "阿里云", "HS": "火山", "HW": "华为云", "HY": "虎牙", "WS": "网宿"]
        for type in [StreamType.flv, .hls] {
            let list = stream[type.rawValue.lowercased()]
            let rates = list.list("rateArray")
            let lines = list.list("multiLine").sorted { $0["webPriorityRate"].int > $1["webPriorityRate"].int }
            for rate in rates.isEmpty ? [JSON([String: String]())] : rates {
                let bits = rate["iBitRate"].int
                for entry in lines {
                    guard let base = entry.s("url").replacingOccurrences(of: "&amp;", with: "&").https,
                        let url = HuyaRequest.playback(base, rate: bits)
                    else { continue }
                    let code = entry.s("cdnType").uppercased()
                    let label = rate.s("sDisplayName").or("原画")
                    sources.append(
                        Source(
                            url: url, quality: label, line: names[code].map { "\($0) \(code)" } ?? code, format: type,
                            codec: rate["iCodecType"].int == 1 ? "HEVC" : "AVC",
                            bitrate: bits > 0 ? bits : live["bitRate"].int, referer: target.address))
                }
            }
        }
        if let replay = preview.https, sources.isEmpty {
            sources.append(Source(url: replay, quality: "轮播", line: "虎牙", format: .hls))
        }
        let node = stream.list("baseSteamInfoList", "baseStreamInfoList").first ?? JSON(NSNull())
        let chat = [
            "uid": node.s("lPresenterUid").or(profile.s("uid")),
            "channel": node.s("lChannelId").or(data.s("chTopId", "liveData.channel")),
            "sub": node.s("lSubChannelId").or(data.s("subChId", "chTopId")),
        ]
        return Broadcast(room: room, sources: sources, chat: chat)
    }

    private func douyu(_ target: Room, detailsOnly: Bool) async throws -> Broadcast {
        var room = target
        if let obj = try? await api(platform.root + "/betard/" + target.roomId, useAccount: true) {
            let v = obj["room"].exists ? obj["room"] : obj.at("data.room")
            if let detail = card(v) {
                room = detail
                room.realRoomId = detail.roomId
                room.introduction = v.s("room_des", "description").plain
                if detailsOnly || room.status == .offline { return Broadcast(room: room) }
            }
        }
        let value = try await api(
            "https://wxapp.douyucdn.cn/api/wechatsearch/nc/search/multiv2",
            headers: ["Content-Type": "application/x-www-form-urlencoded", "Referer": target.address],
            body: HTTP.form(["sk": room.number, "log_token": "", "ct_code": "26", "token": ""])
        )
        .at("data.recom")
        guard value.exists, value.s("roomId") == room.number || value.s("roomId") == target.roomId else {
            throw AppFailure("斗鱼没有返回该房间的播放信息")
        }
        if let new = card(value) { room = room.refreshed(by: new) }
        var sources = [Source]()
        for key in ["stream", "hls_url"] {
            if let url = value.s(key).https {
                sources.append(
                    Source(
                        url: url, quality: "高清", line: "斗鱼", format: url.path.contains("m3u8") ? .hls : .flv,
                        referer: target.address))
            }
        }
        return Broadcast(room: room, sources: sources)
    }

    private func douyin(_ target: Room) async throws -> Broadcast {
        let html = try await response(target.address, useAccount: true, limit: 8 * 1024 * 1024).text
        var node: JSON?
        for part in html.components(separatedBy: "self.__pace_f.push(").dropFirst()
        where part.contains("stream_url") || part.contains("roomInfo") {
            guard let end = part.range(of: ")</script>"), let frame = try? JSON(text: String(part[..<end.lowerBound]))
            else { continue }
            if let candidate = JSON.embedded(in: frame[1].string, after: "\"roomInfo\":"), candidate["room"].exists {
                node = candidate["room"]
                break
            }
        }
        if node == nil {
            var q = Self.douyinParameters
            q["web_rid"] = target.roomId
            node = try? await api(platform.root + "/webcast/room/web/enter/", q, useAccount: true).at("data.data.0")
        }
        guard let r = node, r.exists else { throw AppFailure("暂时无法读取该直播间，请在平台页确认状态") }
        var room = card(r) ?? target
        room.roomId = target.roomId
        let stream = r["stream_url"], pull = stream.at("live_core_sdk_data.pull_data")
        let details = try? JSON(text: pull.s("stream_data"))
        var sources = [Source]()
        let legacy = ["ORIGIN": "原画", "FULL_HD1": "蓝光", "HD1": "超清", "SD1": "高清", "SD2": "标清", "LD1": "流畅"]
        for q in pull.list("options.qualities") {
            let name = q.s("name", "sdk_key")
            let main = details?["data"][q.s("sdk_key")]["main"]
            for key in ["flv", "hls"] {
                guard let url = main?.s(key).https else { continue }
                sources.append(
                    Source(
                        url: url, quality: name, line: url.host ?? "抖音", format: key == "flv" ? .flv : .hls,
                        bitrate: q["v_bit_rate"].int / 1000, referer: target.address))
            }
        }
        for key in ["ORIGIN", "FULL_HD1", "HD1", "SD1", "SD2", "LD1"] {
            for field in ["flv_pull_url", "hls_pull_url_map"] {
                guard let url = stream[field][key].string.https else { continue }
                sources.append(
                    Source(
                        url: url, quality: legacy[key] ?? key, line: url.host ?? "抖音",
                        format: field.hasPrefix("flv") ? .flv : .hls, referer: target.address))
            }
        }
        if let url = stream.s("hls_pull_url").https {
            sources.append(Source(url: url, quality: "自动", line: "抖音", format: .hls, referer: target.address))
        }
        return Broadcast(room: room, sources: sources)
    }

    private func kuaishou(_ target: Room) async throws -> Broadcast {
        let html = try await response(target.address, useAccount: true, limit: 8 * 1024 * 1024).text
        let text = html.replacingOccurrences(
            of: #":(?:undefined|NaN|Infinity)(?=[,}])"#, with: ":null", options: .regularExpression)
        guard let state = JSON.embedded(in: text, after: "__INITIAL_STATE__"),
            let node = state.list("liveroom.playList", "liveRoom.playList")
                .first(where: { candidate in
                    let identities = ["author.id", "author.principalId", "author.userId"]
                        .map { candidate.s($0).lowercased() }
                    return identities.contains(target.roomId.lowercased())
                })
        else { throw AppFailure("快手没有返回该房间资料") }
        let live = node["liveStream"]
        var room = card(node) ?? target
        room.realRoomId = room.roomId
        room.coverUrl = live.s("poster").or(room.coverUrl)
        room.status = node.at("author.living").bool || !live.s("id").isEmpty ? .live : .offline
        var sources = [Source]()
        for codec in ["h264", "hevc"] {
            let track = live["playUrls"][codec]
            let rows = track.list("adaptationSet.representation", "adaptationSet.0.representation", "representation")
            for row in rows.sorted(by: { $0["bitrate"].int > $1["bitrate"].int }) where !row["hidden"].bool {
                guard let url = row.s("url").https else { continue }
                sources.append(
                    Source(
                        url: url, quality: row.s("name", "shortName", "qualityType").or("原画"),
                        line: url.host ?? "快手", format: url.path.contains("m3u8") ? .hls : .flv,
                        codec: codec.uppercased(), bitrate: row["bitrate"].int, referer: target.address))
            }
        }
        for key in ["url", "hlsPlayUrl"] {
            guard let url = live.s(key).https else { continue }
            sources.append(
                Source(url: url, quality: "自动", line: "快手", format: key == "url" ? .flv : .hls, referer: target.address)
            )
        }
        return Broadcast(room: room, sources: sources, chat: ["stream": live.s("id")])
    }

    private func kick(_ target: Room, detailsOnly: Bool) async throws -> Broadcast {
        let obj = try await api(platform.root + "/api/v2/channels/" + target.roomId)
        guard let room = card(obj) else { throw AppFailure("Kick 没有返回该房间资料") }
        var result = Broadcast(room: room, chat: ["channel": obj.s("chatroom.id", "chatroom_id")])
        if !detailsOnly, room.status != .offline, let url = obj.s("playback_url", "livestream.playback_url").https {
            result.sources = try await variants(url, target: target)
        }
        return result
    }

    private func twitch(_ target: Room, detailsOnly: Bool) async throws -> Broadcast {
        let params = ["login": target.roomId.lowercased()]
        let data = try await gql("query RoomDetail($login:String!){user(login:$login){\(Self.twitchUser)}}", params)
        guard let room = card(data["user"]) else { throw AppFailure("Twitch 没有返回该频道资料") }
        if detailsOnly || room.status == .offline { return Broadcast(room: room) }
        let response = try await gql(
            """
            query PlaybackToken($login:String!){
              streamPlaybackAccessToken(channelName:$login,params:{platform:"web",playerBackend:"mediaplayer",playerType:"site"}){value signature}
            }
            """, params)["streamPlaybackAccessToken"]
        guard !response.s("value").isEmpty, !response.s("signature").isEmpty else { throw AppFailure("平台未提供播放许可") }
        let url = try HTTP.address(
            "https://usher.ttvnw.net/api/channel/hls/\(room.roomId).m3u8",
            [
                "sig": response.s("signature"), "token": response.s("value"), "allow_source": "true",
                "allow_audio_only": "true",
                "player_backend": "mediaplayer", "playlist_include_framerate": "true",
                "supported_codecs": "av1,h265,h264",
                "p": String(Int.random(in: 1...999999)),
            ])
        return Broadcast(room: room, sources: try await variants(url, target: target))
    }
    private func variants(_ url: URL, target: Room) async throws -> [Source] {
        let master = try await HTTP.shared.fetch(url, headers: ["Referer": target.address], limit: 2 * 1024 * 1024)
        guard master.text.contains("#EXTM3U") else { throw AppFailure("平台未提供有效的 HLS 播放列表") }
        let list = Playlist.variants(master.text, base: master.url, referer: target.address)
        let adaptive = Source(url: url, quality: "自动", line: platform.title, format: .hls, referer: target.address)
        return list + [adaptive]
    }
}
