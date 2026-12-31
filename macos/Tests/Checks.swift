import Foundation
import AppKit
import os

@main enum Checks {
    private static let total = OSAllocatedUnfairLock(initialState: 0)
    static var count: Int { total.withLock { $0 } }
    static func expect(_ ok: Bool, _ detail: String = #function, line: Int = #line) throws {
        if !ok { throw AppFailure("失败 \(detail) 第 \(line) 行") }
        total.withLock { $0 += 1 }
    }
    @MainActor static func main() async {
        defer { try? FileManager.default.removeItem(at: Paths.sandbox) }
        do {
            let flags = Array(CommandLine.arguments.dropFirst())
            if let action = flags.first {
                switch action {
                case "navigation": try await navigation()
                case "splice": try await splice(Array(flags.dropFirst()))
                case "reconnect": try await reconnect(Array(flags.dropFirst()))
                case "update": try await verifyPublishedVersion(Array(flags.dropFirst()))
                case "resources": try await resources(Array(flags.dropFirst()))
                case "benchmark": try await benchmarkChat(Array(flags.dropFirst()))
                case "ui": try await ui(Array(flags.dropFirst()))
                case "replay": try await replay(Array(flags.dropFirst()))
                case "interop": try await interop(Array(flags.dropFirst()))
                case "chat": try await chat(Array(flags.dropFirst()))
                case "hls": try await hls(Array(flags.dropFirst()))
                case "play", "media":
                    guard flags.count >= 2 else { throw AppFailure("缺少直播间或素材路径") }
                    if action == "play" {
                        try await play(Array(flags.dropFirst()))
                    } else {
                        try await media(URL(fileURLWithPath: flags[1]))
                    }
                case "resolve": try await resolve(Array(flags.dropFirst()))
                case "catalog", "browse": try await catalog(Array(flags.dropFirst()), more: action == "browse")
                default: throw AppFailure("未知测试选项")
                }
            } else {
                try await core()
                try await invalidFLV()
                try await archiveOrder()
                try codecs()
                try await application()
                print("PureStream · \(count) 项离线检查通过")
            }
        } catch {
            FileHandle.standardError.write(Data("❌ \(error.localizedDescription)\n".utf8))
            exit(1)
        }
    }

    static func core() async throws {
        for (text, p, id) in [
            ("虎牙 lpl", Service.huya, "lpl"), ("哇 https://live.bilibili.com/6?from=blah #", .bilibili, "6"),
            ("https://live.kuaishou.com/u/abc", .kuaishou, "abc"), ("dy:9999", .douyu, "9999"),
            ("purestream://room/twitch/abc", .twitch, "abc"), ("https://kick.com/xqc", .kick, "xqc"),
            ("https://live.douyin.com/123456", .douyin, "123456"),
        ] {
            let target = Room.jump(text)
            try expect(target?.platform == p && target?.roomId == id, "直达 \(text)")
        }
        try expect(Room.jump("https://www.twitch.tv/directory") == nil)
        try expect(Room.jump("https://kick.com/test/clips") == nil)
        try expect(Room.jump("https://bilibili.com.bad.example/1") == nil)
        try expect(Room.jump("纯文本") == nil)
        try expect(JSON.embedded(in: #"s={"x":"[}]","a":[1,2,3]};"#, after: "s=")?.at("a.1").int == 2)
        let r = Room(platform: .bilibili, roomId: "6", realRoomId: "10001", title: "A", streamerName: "UP")
        var value = Library()
        value.toggle(r)
        value.visit(r)
        try value.saveGroup(FollowGroup(name: "比赛", keys: ["bilibili:10001"]))
        value.settings.filters.keywords = ["hello"]
        value.settings.filters.nicknames = [Mute(name: "A", platform: .huya)]
        value.search("test")
        let bytes = try value.export()
        let backup = try Backup(bytes)
        let imported = try Library().restoring(backup, merge: false)
        try expect(imported.follows == value.follows)
        try expect(imported.groups == value.groups)
        try expect(imported.settings == value.settings)
        try expect(imported.searches == value.searches)
        let repeated = try imported.restoring(backup, merge: true)
        try expect(repeated.groups == value.groups && repeated.follows.count == 1)
        let legacy = try Backup(Data(#"{"watchHistory":[]}"#.utf8))
        let replaced = try value.restoring(legacy, merge: false)
        try expect(replaced.history.isEmpty && replaced.follows.count == 1)
        try expect(value.followed(Room(platform: .bilibili, roomId: "10001"))?.roomId == "6")
        try expect(!value.settings.filters.allows(Message(name: "B", text: "HELLO"), .douyu))
        try expect(!value.settings.filters.allows(Message(name: "a", text: "你好"), .huya))
        try expect(value.settings.filters.allows(Message(name: "a", text: "你好"), .douyu))
        for invalid in [
            #"{}"#, #"{"schemaVersion":99,"watchHistory":[]}"#, #"{"searchHistory":null}"#,
            #"{"followedRooms":[{}]}"#, #"{"followGroups":[]}"#, #"{"preferences":null}"#,
        ] {
            try expect((try? Backup(Data(invalid.utf8))) == nil)
        }
        let saved = try Backup(
            Data(
                #"{"preferences":{"githubToken":"secret"},"followedRooms":[{"platform":"HUYA","roomId":"123","title":"直播","streamerName":"ABC","extraData":{"token":"secret"}}]}"#
                    .utf8))
        try expect(!String(decoding: try saved.data.export(), as: UTF8.self).contains("secret"))
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        let store = LibraryStore(url: file)
        try await store.save(value, revision: 2)
        try await store.save(Library(), revision: 1)
        let loaded = try await store.load()
        try expect(loaded.groups == value.groups)
    }

    static func resolve(_ args: [String]) async throws {
        await withTaskGroup(of: String.self) { group in
            for id in args {
                guard let target = Room.jump(id) else { continue }
                group.addTask {
                    do {
                        let r = try await Endpoint(target.platform).broadcast(target)
                        var summary =
                            "\(id) \(r.room.status.rawValue) \(r.room.number), \(r.sources.count) 线路, \(r.qualityNames)"
                        for s in r.sources.prefix(1) {
                            var req = URLRequest(url: s.url, timeoutInterval: 8)
                            req.setValue(HTTP.agent, forHTTPHeaderField: "User-Agent")
                            req.setValue(s.referer, forHTTPHeaderField: "Referer")
                            let (bytes, res) = try await URLSession(configuration: .ephemeral).bytes(for: req)
                            var prefix = [UInt8]()
                            for try await byte in bytes.prefix(7) { prefix.append(byte) }
                            bytes.task.cancel()
                            let kind =
                                prefix.starts(with: [70, 76, 86])
                                ? "FLV" : prefix == Array("#EXTM3U".utf8) ? "HLS" : "未知"
                            summary += " · \(s.host) \((res as? HTTPURLResponse)?.statusCode ?? 0) \(kind)"
                        }
                        return summary
                    } catch { return "\(id) \(error.localizedDescription)" }
                }
            }
            for await line in group { print(line) }
        }
    }

    static func catalog(_ args: [String], more: Bool) async throws {
        let services = Service.allCases.filter { args.isEmpty || args.contains($0.id) }
        try expect(!services.isEmpty)
        await withTaskGroup(of: String.self) { group in
            for p in services {
                group.addTask {
                    do {
                        let endpoint = Endpoint(p)
                        if more {
                            var report = p.id
                            do {
                                let cats = try await endpoint.categories()
                                report += " 分类 " + String(cats.count)
                                if let cat = cats.first {
                                    let result = try await endpoint.rooms(category: cat)
                                    report += " 首类 " + String(result.items.count)
                                }
                            } catch { report += " " + error.localizedDescription }
                            do {
                                let result = try await endpoint.rooms(
                                    search: [Service.twitch, .kick].contains(p) ? "xqc" : "游戏")
                                report += " 搜索 " + String(result.items.count)
                            } catch { report += " 搜索 " + error.localizedDescription }
                            return report
                        }
                        let page = try await endpoint.rooms()
                        let first = page.items.first
                        return
                            "\(p.id) \(page.items.count) · \(first?.roomId ?? "-") · \(first?.areaName ?? "-") · 封面 \(page.items.filter { $0.coverUrl.https != nil }.count)"
                    } catch { return "\(p.id) \(error.localizedDescription)" }
                }
            }
            for await line in group { print(line) }
        }
    }
}
