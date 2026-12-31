import AppKit
import AVFoundation

extension Checks {
    /// Exercise the real Player recovery path, including MP4 recording across
    /// EOF, with two local FLV connections whose FLV timestamps both start at zero.
    @MainActor static func reconnect(_ args: [String]) async throws {
        guard args.count == 2, let primary = URL(string: args[0]),
            primary.scheme == "http", primary.host == "127.0.0.1",
            let fallback = URL(string: "backup.flv", relativeTo: primary)?.absoluteURL,
            let seconds = Int(args[1]), (14...7200).contains(seconds)
        else {
            throw AppFailure("需要本机测试流和检查时间")
        }
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let player = Player()
        player.volume = 0
        player.muted = true
        let room = Room(platform: .huya, roomId: "fixture", title: "Fixture", streamerName: "Replay")
        player.room = room
        let first = Source(url: primary, quality: "合成流", line: "首选", format: .flv)
        let next = Source(url: fallback, quality: "合成流", line: "备用", format: .flv)
        player.broadcast = Broadcast(room: room, sources: [first, next])
        let bounds = NSRect(x: 0, y: 0, width: 640, height: 360)
        let window = NSWindow(contentRect: bounds, styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        let host = NSView(frame: bounds)
        host.wantsLayer = true
        window.contentView = host
        player.select(first)
        guard let surface = player.surface else { throw AppFailure("视频图层未创建") }
        surface.frame = host.bounds
        host.layer?.addSublayer(surface)
        if ProcessInfo.processInfo.environment["PURESTREAM_TEST_VISIBLE"] == "1" {
            window.setFrameOrigin(NSPoint(x: 760, y: 320))
            window.ignoresMouseEvents = true
            window.orderFront(nil)
        } else {
            window.orderBack(nil)
        }
        defer { player.close(); window.orderOut(nil) }
        var recovered = false
        var bufferRestored = false
        for i in 0..<seconds {
            try await Task.sleep(for: .seconds(1))
            try expect(player.surface === surface && player.volumeLevel == 0)
            let info = player.meter.snapshot
            if ProcessInfo.processInfo.environment["PURESTREAM_TEST_TRACE"] == "1" {
                print(
                    "t=\(i+1) \(player.phase) sent=\(info.videoFrames) frames=\(info.reportedFrames) drop=\(info.dropped) buffer=\(String(format: "%.2f",info.buffer))"
                )
                fflush(stdout)
            }
            if i == 1 {
                try expect(player.phase == .playing, "主线路无画面")
                player.toggleRecording()
            }
            if i > 1 { try expect(player.recording, "断线后录像停止") }
            if player.selected == next && player.phase == .playing {
                if !recovered { print("切换成功，已恢复画面 \(i+1)s") }
                recovered = true
                if info.buffer > 0.20 { bufferRestored = true }
            }
            if case .failed(let message) = player.phase { throw AppFailure(message) }
        }
        try expect(bufferRestored && player.meter.snapshot.buffer > 0.12, "备用线路缺少可播放缓冲")
        let frames = player.meter.snapshot.videoFrames
        let drops = player.meter.snapshot.dropped
        try expect(player.firstWrite != nil && player.phase == .playing && recovered && player.recoveries == 1)
        player.close()
        for _ in 0..<250 {
            if !player.saving { break }
            try await Task.sleep(for: .milliseconds(20))
        }
        let saved = await Recording.list()
        try expect(!player.saving && saved.count == 1 && saved[0].size > 1024)
        let asset = AVURLAsset(url: saved[0].file)
        let duration = try await asset.load(.duration).seconds
        let tracks = try await asset.load(.tracks).map(\.mediaType)
        try expect(tracks.contains(.video) && tracks.contains(.audio))
        try expect(duration > Double(seconds - 8) && duration < Double(seconds + 3), "重新连接后时间轴断开")
        let dir = URL(fileURLWithPath: "macos/.build", isDirectory: true)
        let name = "reconnect-" + UUID().uuidString + ".mp4"
        try FileManager.default.copyItem(at: saved[0].file, to: dir.appendingPathComponent(name))
        print("Capture \(name) OK")
        print("断流恢复 1 次，播放 \(frames) 帧，丢帧 \(drops)，录像时长 \(duration)")
    }
}
