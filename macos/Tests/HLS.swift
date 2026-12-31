import AVFoundation
import AppKit

extension Checks {
    static func archiveOrder() async throws {
        let room = Room(platform: .twitch, roomId: "fixture")
        try Paths.make(Paths.movies)
        let path = Paths.movies.appendingPathComponent("order.ts")
        let first = Data([0x47, 1]), second = Data([0x47, 2]), third = Data([0x47, 3])
        let file = HLSArchive(room: room, output: path)
        file.reserve(10)
        file.reserve(11)
        file.receive(second, sequence: 11, map: nil, protected: false)
        file.receive(first, sequence: 10, map: nil, protected: false)
        file.receive(first, sequence: 10, map: nil, protected: false)
        file.receive(third, sequence: 12, map: nil, protected: false)
        let result = await file.finish()
        try expect(result.warning == nil && result.file == path)
        try expect(try Data(contentsOf: path) == first + second + third, "乱序 HLS 分片")
        let missing = HLSArchive(room: room, output: Paths.movies.appendingPathComponent("missing.ts"))
        missing.receive(first, sequence: 1, map: nil, protected: false)
        missing.receive(third, sequence: 3, map: nil, protected: false)
        let partial = await missing.finish()
        try expect(partial.warning != nil && partial.file != nil, "HLS 缺口诊断")
        try expect(try Data(contentsOf: partial.file!) == first + third)
        let forbidden = HLSArchive(room: room, output: Paths.movies.appendingPathComponent("encrypted.ts"))
        forbidden.receive(first, sequence: 1, map: nil, protected: true)
        let unavailable = await forbidden.finish()
        try expect(unavailable.warning != nil && unavailable.file == nil, "禁止直接保存受保护分片")
        let mp4 = Paths.movies.appendingPathComponent("pieces.mp4")
        let pieces = HLSArchive(room: room, output: mp4)
        let header = Data([23, 46])
        pieces.receive(second, sequence: 100, map: header, protected: false, part: 1)
        pieces.receive(first, sequence: 100, map: header, protected: false, part: 0, independent: true)
        pieces.completedParts([100: 2])
        pieces.receive(first + second, sequence: 100, map: header, protected: false)
        pieces.receive(second, sequence: 101, map: header, protected: false, part: 1)
        pieces.receive(third, sequence: 101, map: header, protected: false)
        pieces.receive(first, sequence: 102, map: header, protected: false, part: 1)
        pieces.completedParts([102: 2])
        let full = await pieces.finish()
        try expect(full.file == mp4 && full.warning == nil)
        try expect(try Data(contentsOf: mp4) == header + first + second + third, "LL-HLS 只写完整分片并去重")
        let changed = HLSArchive(room: room, output: Paths.movies.appendingPathComponent("change.mp4"))
        changed.receive(first, sequence: 10, map: header, protected: false)
        changed.receive(second, sequence: 11, map: Data([9]), protected: false)
        let cut = await changed.finish()
        try expect(cut.file != nil && cut.warning != nil)
        try expect(try Data(contentsOf: cut.file!) == header + first)
    }

    @MainActor static func hls(_ args: [String]) async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let selected: Source
        let room: Room
        if let target = Room.jump(args[0]) {
            room = target
            let result = try await Endpoint(target.platform).broadcast(target)
            guard
                let s = result.sources.first(where: {
                    $0.format == .hls && !$0.audioOnly && (!$0.quality.contains("自动"))
                })
            else {
                throw AppFailure("没有可供验证的 HLS 线路")
            }
            selected = s
        } else {
            room = Room(platform: .bilibili, roomId: "1")
            selected = Source(
                url: URL(fileURLWithPath: args[0]).standardizedFileURL, quality: "测试", line: "测试", format: .hls)
        }
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 640, height: 360), styleMask: [.borderless], backing: .buffered,
            defer: false)
        window.isReleasedWhenClosed = false
        let view = NSView(frame: window.frame)
        view.wantsLayer = true
        let player = AVPlayer()
        player.isMuted = true
        player.volume = 0
        let layer = AVPlayerLayer(player: player)
        layer.frame = view.bounds
        view.layer?.addSublayer(layer)
        window.contentView = view
        window.orderBack(nil)
        let relay = HLSRelay(source: selected)
        let url = try await relay.open()
        let recording = args.contains("record")
        let output = URL(
            fileURLWithPath: FileManager.default.currentDirectoryPath + "/macos/.build/" + UUID().uuidString
                + (args[0].contains("cmaf") ? ".mp4" : ".ts"))
        if recording { await relay.begin(room, output: output) }
        let item = AVPlayerItem(url: url)
        item.preferredForwardBufferDuration = 3
        player.replaceCurrentItem(with: item)
        player.play()
        var frames = 0
        let seconds = args.compactMap { Int($0) }.first ?? 9
        for i in 0..<seconds {
            try await Task.sleep(for: .seconds(1))
            let report = await relay.stats()
            if layer.isReadyForDisplay { frames += 1 }
            print(
                "HLS \(i) \(selected.host) \(Int(item.presentationSize.width))×\(Int(item.presentationSize.height)) status=\(item.status.rawValue) rate=\(player.rate) ready=\(layer.isReadyForDisplay) t=\(item.currentTime().seconds) bytes=\(report.0) requests=\(report.2) errors=\(report.3)"
            )
            if let error = item.error { print("播放器错误 \((error as NSError).code) \(error.localizedDescription)"); break }
        }
        var result: CaptureResult?
        if recording {
            result = await relay.finish()
            print("文件 \(output.lastPathComponent) \(result?.warning ?? "OK")")
        }
        player.pause()
        player.replaceCurrentItem(with: nil)
        await relay.close()
        window.orderOut(nil)
        try expect(frames > 1, "HLS 未出帧")
        if recording { try expect(result?.file != nil && result?.warning == nil, "HLS 录像") }
    }
}
