import AppKit
import SwiftUI
import AVFoundation
import CryptoKit

extension Checks {
    /// Explicit post-release smoke check. Do not run network calls in offline tests.
    static func verifyPublishedVersion(_ args: [String]) async throws {
        guard args.count == 1, Version(args[0]) != nil else { throw AppFailure("请指定稳定版标签") }
        let info = try await Update.query(Settings(), token: "")
        try expect(info.tag == args[0], "公开版本不符")
        try Paths.make(Paths.sandbox)
        let target = Paths.sandbox.appendingPathComponent(info.name)
        try await info.save(target, token: "")
        let data = try Data(contentsOf: target, options: .mappedIfSafe)
        try info.verify(data)
        let local = URL(fileURLWithPath: "dist/" + info.name)
        let staged = try Data(contentsOf: local, options: .mappedIfSafe)
        try expect(data == staged && data.starts(with: [0x50, 0x4b, 0x03, 0x04]))
        let provenance = try target.resourceValues(forKeys: [.quarantinePropertiesKey])
        try expect(provenance.quarantineProperties != nil, "缺少系统下载来源信息")
        print("Mac 更新器已读取公开稳定版并验证 \(info.name)  \(info.size) B  \(info.checksum)")
    }

    @MainActor static func application() async throws {
        let store = Store()
        store.testing = true
        await store.start()
        let nav = ApplicationController(store: store)
        let player = store.player
        player.muted = true
        let one = Room(platform: .huya, roomId: "music", realRoomId: "123", title: "Concert", streamerName: "Artist")
        let two = Room(platform: .bilibili, roomId: "21", status: .offline)
        let three = Room(platform: .huya, roomId: "99", status: .live)
        let four = Room(platform: .douyu, roomId: "888", status: .replay)
        let pages: [Service: [Room]] = [.huya: [one, three, three], .douyu: [four], .bilibili: [two]]
        try expect(Feed.combine(pages, search: false) == [two, one, four, three])
        try expect(Feed.combine(pages, search: true).last == two)
        try expect(store.discovery.needsInitialLoad)
        store.testing = false
        store.player.room = one
        store.ensureDiscovery()
        try expect(!store.discovery.working)
        store.player.room = nil
        store.ensureDiscovery()
        let first = store.discovery.version
        try expect(store.discovery.working && !store.discovery.needsInitialLoad)
        store.ensureDiscovery()
        try expect(store.discovery.version == first)
        store.testing = true
        store.discovery.position.offset = 50
        store.discovery.clear()
        try expect(store.discovery.needsInitialLoad && store.discovery.position.offset == 0)
        store.followsPosition.offset = 50
        store.followState = .live
        try expect(store.followsPosition.offset == 0)
        store.followsPosition.offset = 50
        store.groupID = "-"
        try expect(store.followsPosition.offset == 0)
        store.followState = nil
        store.groupID = ""
        store.library.settings.defaultPlatform = .huya
        try expect(store.categories.service == .huya)
        store.library.settings.defaultPlatform = .bilibili
        try expect(store.categories.service == .bilibili)
        store.library.toggle(one)
        store.library.visit(one)
        let group = FollowGroup(name: "音乐")
        try store.library.saveGroup(group)
        store.assign(one, group.id)
        try expect(store.library.groups[0].keys == [one.id])
        store.pin(one)
        try expect(store.library.follows.first?.isPinned == true)
        store.library.settings.theme = .black
        try expect(player.config.theme == .black)
        try expect(!nav.performKey("a"))
        player.room = one
        for key in ["d", "l", "l", "d", "+", "-", "=", "0", "c", "c", "m", "m"] {
            try expect(nav.performKey(key))
        }
        try expect(player.zoom == 1 && player.chatVisible && player.muted && player.config.comments.enabled)
        try expect(nav.performKey("l"))
        try expect(!nav.performKey("r"))
        try expect(!nav.performKey("f"))
        store.back()
        try expect(!player.locked && player.room == one)
        player.setSleep(15)
        try expect(player.sleepDeadline != nil)
        store.back()
        try expect(player.room == nil && player.sleepDeadline == nil && !player.recording)
        player.room = one
        let audio = Source(
            url: URL(string: "https://example.invalid/audio")!, quality: "独立音频", line: "音频", format: .hls,
            audioOnly: true)
        player.broadcast = Broadcast(room: one, sources: [audio])
        player.listen(true)
        try expect(player.stopped && player.selected == nil && player.listening)
        player.listen(false)
        try expect(player.stopped && !player.listening && player.surface == nil)
        player.pipChanged(true)
        player.pipClosedByUser()
        try expect(player.room == nil && !player.pip && !player.chat.connected)
        store.show(.profile)
        store.search()
        try expect(store.searching)
        store.back()
        try expect(store.activeTab == .profile && !store.searching)
        store.show(.follows)
        await store.persist()
        let disk = try await LibraryStore().load()
        try expect(disk.groups == store.library.groups && disk.follows[0].isPinned && disk.settings.theme == .black)
        try await store.restore(Backup(disk.export()), merge: true)
        try expect(store.library.follows.count == 1 && store.library.history.count == 1)
        let staged = LibraryStore(url: Paths.support.appendingPathComponent("late.json"))
        try await staged.save(disk, revision: 2)
        try await staged.save(Library(), revision: 1)
        let restored = try await staged.load()
        try expect(restored.follows.count == 1)
        try expect(Version("1.6.0")! > Version("v1.5.99")!)
        try expect(Version("1.5.0-tv.2") == nil)
        let data = Data("macos".utf8)
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        let asset: [String: Any] = [
            "state": "uploaded", "name": "PureStream-v1.5.0-macos-arm64.zip", "size": data.count, "id": 8,
            "digest": "sha256:" + digest,
        ]
        let extra = [
            "PureStream-v1.5.0-universal-release.apk", "PureStream-v1.5.0-tv-release.apk",
            "PureStream-v1.5.0-macos-arm64.zip.sha256", "PureStream-v1.5.0-macos-x86_64.zip",
        ]
        .map { ["name": $0] as [String: Any] }
        let info = try Update(JSON(["tag_name": "v1.5.0", "assets": extra + [asset]]), repo: "test/stream")
        try expect(info.asset.lastPathComponent == "8")
        try info.verify(data)
        do { try info.verify(Data("bad!!".utf8)); try expect(false, "接受了错误校验值") } catch let e as AppFailure {
            try expect(e.message.contains("校验失败"))
        }
        for wrong in [extra, extra + [asset, asset]] {
            try expect((try? Update(JSON(["tag_name": "v1.5.0", "assets": wrong]), repo: "test/stream")) == nil)
        }
        var malformed = Settings()
        for repo in ["a/other", "..", "bad?query", "test#end", "file://x"] {
            malformed.repo = repo
            try expect((try? Update.repository(malformed)) == nil)
        }
        var center = SpeechFilter(mode: .voice, rate: 48000)
        var left = SpeechFilter(mode: .left, rate: 44100)
        var right = SpeechFilter(mode: .right, rate: 44100)
        var original = SpeechFilter(mode: .original, rate: 48000)
        try expect(left.pair(1, -1) == (1, 1))
        try expect(right.pair(1, -1) == (-1, -1))
        try expect(original.pair(0.2, -0.6) == (0.2, -0.6))
        var peak: Float = 0, inBand = 0.0, raw = 0.0
        for i in 0..<4800 {
            let tone = 0.18 * sin(2 * Double.pi * 850 * Double(i) / 48000)
            let pair = center.pair(Float(tone), Float(tone))
            peak = max(peak, abs(pair.0))
            inBand += Double(pair.0 * pair.0)
            raw += tone * tone
        }
        try expect(inBand > raw * 1.4 && peak < 1)
        for i in 0..<100 {
            let sample: Float = i % 5 < 3 ? 1 : -1
            let pair = center.pair(sample, sample)
            try expect(abs(pair.0) <= 1 && pair.0 == pair.1)
        }
        await store.shutdown()
    }

    @MainActor static func interop(_ args: [String]) async throws {
        let files = args.map { URL(fileURLWithPath: $0) }
        guard files.count == 2 else { throw AppFailure("需要输入和输出文件名") }
        let backup = try Backup.read(files[0])
        let restored = try Library().restoring(backup, merge: false)
        try expect(restored.follows.count == 1 && restored.history.count == 1)
        let room = restored.follows[0]
        try expect(room.roomId == "music" && room.number == "123" && room.platform == .huya)
        try expect(restored.groups.first?.keys.contains(room.id) == true)
        try expect(restored.settings.filters.keywords.contains("BlockMe"))
        try expect(restored.settings.filters.nicknames.contains(Mute(name: "One", platform: .twitch)))
        try expect(restored.settings.filters.hideSystem)
        var modified = restored
        modified.settings.comments.opacity = 0.65
        modified.settings.dynamic = false
        modified.follows[0].isPinned = true
        modified.search("直播测试")
        try modified.export().write(to: files[1], options: .atomic)
        print("已读取 Android 备份，保留房间别名、分组、历史与过滤规则，并导出 macOS 备份")
    }

    @MainActor static func replay(_ args: [String]) async throws {
        NSApplication.shared.setActivationPolicy(.accessory)
        NSApp.finishLaunching()
        for name in args {
            let file = URL(fileURLWithPath: name).standardizedFileURL
            let asset = AVURLAsset(url: file)
            let playable = (try? await asset.load(.isPlayable)) ?? false
            let types = try? await asset.load(.tracks).map { $0.mediaType.rawValue }
            print("\(file.pathExtension) playable=\(playable) tracks=\(types ?? [])")
            let replay = Replay()
            replay.open(Recording(file: file, size: 0, created: Date()), voice: true, muted: true)
            try await Task.sleep(for: .seconds(1.8))
            print("回放 \(replay.mode.rawValue) \(replay.channels) ch \(replay.issue)")
            guard let movie = replay.player else { throw AppFailure("回放失败 " + replay.issue) }
            let expected = replay.supported
            try expect(replay.mode == .voice && movie.isMuted && movie.volume == 0)
            for mode in expected {
                let before = movie.currentTime().seconds
                replay.apply(mode)
                try await Task.sleep(for: .milliseconds(700))
                let after = movie.currentTime().seconds
                try expect(mode == replay.mode && after > before && replay.issue.isEmpty, "回放 \(mode.rawValue)")
            }
            replay.close()
            try expect(replay.player == nil)
            print("\(file.lastPathComponent) 已静音验证 \(expected.count) 种模式")
        }
    }
}
