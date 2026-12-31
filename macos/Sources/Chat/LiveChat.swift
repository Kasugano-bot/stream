import Foundation

/// Public live chat. No session, playback URL or message body is ever logged.
struct LiveChat {
    let room: Broadcast
    let endpoint: Endpoint
    let emit: @Sendable ([Message]) -> Void
    let state: @Sendable (String) -> Void
    private var number: String { room.room.number }
    private var service: Service { room.room.platform }
    private var unavailable: AppFailure { AppFailure("暂时无法连接聊天") }

    func run() async {
        var delay = 2
        while !Task.isCancelled {
            let started = Date()
            do {
                state("连接中")
                switch service {
                case .kuaishou: try await mobile()
                case .douyin: try await douyin()
                case .bilibili:
                    do { try await socket() } catch { try Task.checkCancellation(); try await biliFeed() }
                default: try await socket()
                }
            } catch {
                if Task.isCancelled { return }
                state("暂时无法连接，\(delay) 秒后重试")
                try? await Task.sleep(for: .seconds(delay))
                delay = Date().timeIntervalSince(started) > 45 ? 2 : min(45, delay * 2)
            }
        }
    }

    typealias Frame = URLSessionWebSocketTask.Message
    private func socket() async throws {
        var address: String
        var join = [Frame](), keep: Frame?, seconds = 30
        switch service {
        case .huya:
            address = "wss://cdnws.api.huya.com"
            join = try Tars.join(room.chat).map { .data($0) }
        case .twitch:
            address = "wss://irc-ws.chat.twitch.tv:443"
            let login = "justinfan\(Int.random(in:10000...999999))"
            join = [
                .string("CAP REQ :twitch.tv/tags twitch.tv/commands\r\n"), .string("NICK \(login)\r\n"),
                .string("JOIN #\(room.room.roomId.lowercased())\r\n"),
            ]
            keep = .string("PING :tmi.twitch.tv\r\n")
            seconds = 60
        case .kick:
            guard let id = room.chat["channel"], Int64(id) != nil else { throw unavailable }
            let post = try JSON([
                "client": ["id": UUID().uuidString, "type": "web"],
                "capabilities": ["accepted_providers": [["provider": "pusher"]]],
            ])
            .encoded()
            let setup = try await endpoint.api("https://web.kick.com/api/v1/realtime/connection", body: post)
            let data =
                setup.list("data.connections", "connections").first(where: { $0.s("provider") == "pusher" })?[
                    "credentials"] ?? setup["data"]
            let app = data.s("app_key", "appKey", "key"), region = data.s("cluster")
            guard
                [app, region]
                    .allSatisfy({ $0.range(of: #"^[a-zA-Z0-9_-]{1,64}$"#, options: .regularExpression) != nil })
            else { throw unavailable }
            address = "wss://ws-\(region).pusher.com/app/\(app)?protocol=7&client=js&version=8.4.0&flash=false"
            join = [
                .string("{\"event\":\"pusher:subscribe\",\"data\":{\"auth\":\"\",\"channel\":\"chatrooms.\(id).v2\"}}")
            ]
            keep = .string("{\"event\":\"pusher:ping\",\"data\":{}}")
            seconds = 50
        case .douyu:
            address = "wss://danmuproxy.douyu.com:8506/"
            join = [.data(ChatCodec.douyu("type@=loginreq/roomid@=\(number)/"))]
            keep = .data(ChatCodec.douyu("type@=mrkl/"))
            seconds = 40
        case .bilibili:
            let root = try await endpoint.api(
                "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo",
                try await BiliQuery.shared.values(["id": number, "type": "0", "web_location": "444.8"]),
                useAccount: true)
            let server = root.at("data.host_list.0"), token = root.s("data.token")
            let host = server.s("host"), port = server["wss_port"].int
            guard service.owns(host), (1...65535).contains(port), !token.isEmpty, let id = Int64(number) else {
                throw unavailable
            }
            address = "wss://\(host):\(port)/sub"
            let packet: [String: Any] = [
                "uid": 0, "roomid": id, "protover": 3, "platform": "web", "type": 2, "key": token,
            ]
            join = [.data(ChatCodec.bili(7, try JSON(packet).encoded()))]
            keep = .data(ChatCodec.bili(2, Data("[object Object]".utf8)))
            seconds = 28
        default: throw unavailable
        }
        guard let url = URL(string: address) else { throw unavailable }
        var req = URLRequest(url: url, timeoutInterval: 15)
        req.setValue(service.root, forHTTPHeaderField: "Origin")
        req.setValue(HTTP.agent, forHTTPHeaderField: "User-Agent")
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        let session = URLSession(configuration: config)
        let client = session.webSocketTask(with: req)
        client.maximumMessageSize = 2 * 1024 * 1024
        client.resume()
        let interval = seconds, beat = keep
        let heartbeat = Task {
            while !Task.isCancelled {
                try await Task.sleep(for: .seconds(interval))
                if let beat {
                    try await client.send(beat)
                } else {
                    client.sendPing { error in if error != nil { client.cancel() } }
                }
            }
        }
        defer {
            heartbeat.cancel()
            client.cancel(with: .goingAway, reason: nil)
            session.invalidateAndCancel()
        }
        try await withTaskCancellationHandler {
            for frame in join { try await client.send(frame) }
            var connected = false, joined = false
            var mirrors = DuplicateChat()
            while !Task.isCancelled {
                let frame = try await client.receive()
                if !connected { state("已连接"); connected = true }
                var rows = [Message]()
                switch frame {
                case .data(let data):
                    switch service {
                    case .bilibili:
                        rows = try ChatCodec.readBili(data)
                        #if TESTING
                        if ProcessInfo.processInfo.environment["PURESTREAM_CHAT_STATS"] == "1" {
                            print(
                                "webcast op=\(data.unpack(8) ?? 0) format=\(data.unpack(6,2) ?? 0) bytes=\(data.count) rows=\(rows.count)"
                            )
                        }
                        #endif
                    case .douyu:
                        if !joined {
                            joined = true
                            try await client.send(.data(ChatCodec.douyu("type@=joingroup/rid@=\(number)/gid@=-9999/")))
                        }
                        rows = ChatCodec.readDouyu(data)
                    case .huya:
                        let frame = Tars.delivery(data)
                        rows = mirrors.accept(frame.rows, command: frame.channel)
                        #if TESTING
                        if !frame.rows.isEmpty, ProcessInfo.processInfo.environment["PURESTREAM_CHAT_STATS"] == "1" {
                            let ids = frame.rows.compactMap(\.deliveryID)
                            print(
                                "push channel=\(frame.channel) count=\(frame.rows.count) ids=\(ids.count) unique=\(Set(ids).count) kept=\(rows.count)"
                            )
                        }
                        #endif
                    default: break
                    }
                case .string(let text):
                    if service == .twitch {
                        if text.hasPrefix("PING") { try await client.send(.string("PONG :tmi.twitch.tv\r\n")) }
                        rows = ChatCodec.irc(text)
                    } else if service == .kick, let packet = try? JSON(text: text) {
                        if packet.s("event") == "pusher:ping" {
                            try await client.send(.string("{\"event\":\"pusher:pong\",\"data\":{}}"))
                        }
                        rows = ChatCodec.kick(packet)
                    }
                @unknown default: break
                }
                if !rows.isEmpty { emit(rows) }
            }
        } onCancel: {
            client.cancel(with: .goingAway, reason: nil)
        }
    }

    static func mobileFeed(_ response: JSON) -> JSON? {
        let outer = (response.raw as? String).flatMap { try? JSON(text: $0) } ?? response
        if outer.has("result") && outer["result"].int != 1 { return nil }
        let feed = outer.has("liveStreamFeeds") || !outer.has("data") ? outer : outer["data"]
        guard feed.s("result").or(outer.s("result")) == "1" else { return nil }
        return feed
    }
    private func mobile() async throws {
        guard let live = room.chat["stream"], !live.isEmpty else { throw unavailable }
        var cursor = "", known = [String](), reported = false
        while !Task.isCancelled {
            var q = ["liveStreamId": live]
            if !cursor.isEmpty { q["cursor"] = cursor }
            var payload: JSON?
            for host in ["livev.m.chenzhongtech.com", "m.gifshow.com"] {
                let url = try HTTP.address("https://" + host + "/wap/live/feed", q)
                let headers = [
                    "Referer": "https://livev.m.chenzhongtech.com/", "Accept": "application/json, text/plain, */*",
                    "User-Agent":
                        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1",
                ]
                if let result = try? await HTTP.shared.fetch(url, headers: headers, limit: 2 * 1024 * 1024).json(),
                    let body = Self.mobileFeed(result)
                {
                    payload = body
                    break
                }
                try Task.checkCancellation()
            }
            guard let payload else { throw unavailable }
            if !reported { state("已连接"); reported = true }
            cursor = payload.s("cursor").or(cursor)
            var rows = [Message]()
            for item in payload.list("liveStreamFeeds") where item.s("type").lowercased() == "comment" {
                let id = item.s("id", "commentId").or(item.s("author.id") + item.s("time") + item.s("content"))
                if known.contains(id) { continue }
                known.append(id)
                rows.append(
                    Message(
                        name: item.s("author.userName", "author.name", "author.user_name", "userName").or("快手用户"),
                        text: item.s("content")))
            }
            known = Array(known.suffix(256))
            if !rows.isEmpty { emit(rows) }
            try await Task.sleep(for: .seconds((Int(payload.s("pullCycleSeconds")) ?? 3).clipped(1...10)))
        }
    }
    private func biliFeed() async throws {
        var known = [String](), connected = false
        while !Task.isCancelled {
            let body = try await endpoint.api(
                "https://api.live.bilibili.com/xlive/web-room/v1/dM/gethistory", ["roomid": number], useAccount: true)
            try body.check()
            guard body.at("data.room").exists else { throw unavailable }
            if !connected { state("最近消息"); connected = true }
            var lines = [Message]()
            for item in body.list("data.room") {
                let id = item.s("timeline") + "-" + item.s("uid") + "-" + item.s("text")
                if known.contains(id) { continue }
                known.append(id)
                lines.append(
                    Message(
                        name: item.s("nickname"), text: item.s("text"),
                        color: item.at("dm_type").int > 0 ? item["color"].int : 0xffffff))
            }
            known = Array(known.suffix(128))
            if !lines.isEmpty { emit(lines) }
            try await Task.sleep(for: .seconds(4))
        }
    }
    static func webComments(_ page: JSON, known: inout [String]) -> [Message] {
        var rows = [Message]()
        for item in page.list("data.messages", "data.message_list", "data", "messages").prefix(512) {
            let method = item.s("method", "type")
            guard method == "WebcastChatMessage" || method == "chat" else { continue }
            let data = item.has("payload") ? item["payload"] : item
            var name = data.s("user.nickname", "nickname")
            var text = data.s("content", "text")
            if text.isEmpty, let body = Data(base64Encoded: data.string), let chat = try? Wire(body) {
                name = chat.nested(2)?.text(3) ?? ""
                text = chat.text(3)
            }
            let id = item.s("msg_id", "id").or(name + "\u{0}" + text)
            guard !text.isEmpty, !known.contains(id) else { continue }
            known.append(id)
            rows.append(Message(name: name, text: text))
        }
        known = Array(known.suffix(256))
        return rows
    }
    private func douyin() async throws {
        var q = Endpoint.douyinParameters, known = [String](), connected = false
        q.merge([
            "endpoint": "live_pc", "room_id": number, "resp_content_type": "protobuf",
            "version_code": "180800", "webcast_sdk_version": "1.0.15", "identity": "audience",
        ]) { _, b in b }
        while !Task.isCancelled {
            let reply = try await endpoint.response(
                service.root + "/webcast/im/fetch/", q,
                headers: ["Referer": room.room.address], useAccount: true, limit: 2 * 1024 * 1024)
            let bytes =
                reply.bytes.starts(with: [0x1f, 0x8b])
                ? (reply.bytes.expanded(limit: 2 * 1024 * 1024) ?? Data()) : reply.bytes
            if let page = try? JSON(data: bytes), page.has("status_code") {
                try page.check()
                let incoming = Self.webComments(page, known: &known)
                if !incoming.isEmpty {
                    if !connected { state("已连接"); connected = true }
                    emit(incoming)
                } else if !connected {
                    state("平台暂未返回弹幕")
                }
                let cursor = page.s("cursor", "data.cursor", "extra.cursor")
                if !cursor.isEmpty { q["cursor"] = cursor }
                let delay = page.at("data.fetch_interval").int
                try await Task.sleep(
                    for: .milliseconds(delay > 0 ? delay.clipped(2000...15000) : (connected ? 3500 : 8500)))
                continue
            }
            guard let fields = try? Wire(bytes), fields.has(2) || fields.has(1) || fields.has(5) else {
                throw unavailable
            }
            if !connected { state("已连接"); connected = true }
            q["cursor"] = fields.text(2)
            q["internal_ext"] = fields.text(5)
            var lines = [Message]()
            for raw in fields.values[1] ?? [] {
                guard let msg = try? Wire(raw), msg.text(1) == "WebcastChatMessage", let envelope = msg.nested(2) else {
                    continue
                }
                let name = envelope.nested(2)?.text(3) ?? ""
                let text = envelope.text(3)
                let id = msg.numbers[3].map(String.init) ?? name + text
                guard !text.isEmpty && !known.contains(id) else { continue }
                known.append(id)
                lines.append(Message(name: name, text: text))
            }
            known = Array(known.suffix(256))
            if !lines.isEmpty { emit(lines) }
            try await Task.sleep(for: .milliseconds(Int(min(10000, max(2000, fields.numbers[3] ?? 3000)))))
        }
    }
}

/// Huya may push the same event on both subscription channels. Pair only
/// messages from different envelopes and leave same-channel repeats alone.
struct DuplicateChat {
    private struct Entry { let at: Double; let command: Int; let id: Int? }
    private var last = [String: Entry]()
    mutating func accept(
        _ rows: [Message], command: Int, now: Double = ProcessInfo.processInfo.systemUptime
    ) -> [Message] {
        guard !rows.isEmpty else { return [] }
        if last.count > 256 { last = last.filter { now - $0.value.at < 1.5 } }
        if last.count > 512 { last.removeAll(keepingCapacity: true) }
        return rows.filter { row in
            let key = row.name + "\u{0}" + row.text
            if let peer = last[key], now - peer.at < 1.5,
                command != peer.command || (row.deliveryID != nil && row.deliveryID == peer.id)
            {
                last.removeValue(forKey: key)
                return false
            }
            last[key] = Entry(at: now, command: command, id: row.deliveryID)
            return true
        }
    }
}

struct Wire {
    var values = [Int: [Data]]()
    var numbers = [Int: UInt64]()
    func has(_ k: Int) -> Bool { values[k] != nil || numbers[k] != nil }
    func text(_ k: Int) -> String { values[k]?.first.flatMap { String(data: $0, encoding: .utf8) } ?? "" }
    func nested(_ k: Int) -> Wire? { values[k]?.first.flatMap { try? Wire($0) } }
    init(_ data: Data) throws {
        var cursor = 0, budget = 8192
        let error = AppFailure("无效的消息")
        func int() throws -> UInt64 {
            var v: UInt64 = 0
            for shift in stride(from: 0, to: 64, by: 7) {
                guard cursor < data.count else { throw error }
                let b = data[cursor]
                cursor += 1
                if shift == 63 && b > 1 { throw error }
                v |= UInt64(b & 127) << shift
                if b < 128 { return v }
            }
            throw error
        }
        while cursor < data.count {
            budget -= 1
            let tag = try int(), k = Int(tag >> 3)
            guard budget >= 0, k > 0 else { throw error }
            switch tag & 7 {
            case 0: numbers[k] = try int()
            case 1: cursor += 8
            case 2:
                let length = try int()
                guard length <= UInt64(data.count - cursor) else { throw error }
                let end = cursor + Int(length)
                values[k, default: []].append(data.subdata(in: cursor..<end))
                cursor = end
            case 5: cursor += 4
            default: throw error
            }
            if cursor > data.count { throw error }
        }
    }
}
