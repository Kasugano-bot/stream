import AppKit
import AVFoundation

final class SampleLog: @unchecked Sendable {
    private let lock = NSLock()
    // Don't keep the full per-frame trace in memory during long runs.
    private var latest: PlaybackStats?
    func append(_ stats: PlaybackStats) { lock.withLock { latest = stats } }
    func read() -> PlaybackStats? { lock.withLock { latest } }
}

extension Checks {
    @MainActor static func play(_ args: [String]) async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let source: Source
        if let url = URL(string: args[0]), url.scheme == "http", url.host == "127.0.0.1" {
            source = Source(url: url, quality: "测试", line: "本地", format: .flv)
        } else {
            guard let target = Room.jump(args[0]) else { throw AppFailure("请指定房间") }
            let b = try await Endpoint(target.platform).broadcast(target)
            guard
                let selected = b.sources.first(where: {
                    $0.format == .flv && (!args.contains("hevc") || $0.codec == "HEVC")
                })
            else { throw AppFailure("没有对应的线路") }
            source = selected
        }
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 640, height: 360), styleMask: [.borderless], backing: .buffered,
            defer: false)
        window.isReleasedWhenClosed = false
        let view = NSView(frame: window.frame)
        view.wantsLayer = true
        let layer = AVSampleBufferDisplayLayer()
        func ready() -> Bool {
            if #available(macOS 14.4, *) { return layer.isReadyForDisplay }
            return layer.sampleBufferRenderer.status == .rendering
        }
        layer.frame = view.bounds
        view.layer?.addSublayer(layer)
        window.contentView = view
        if args.contains("visible") {
            window.setFrameOrigin(NSPoint(x: 760, y: 320))
            window.ignoresMouseEvents = true
            window.orderFront(nil)
        } else {
            window.orderBack(nil)
        }
        let report = SampleLog()
        let player = FLVPlayback(
            layer: layer, software: args.contains("software"), volume: 0,
            onStats: { stats in report.append(stats) }, onRenew: { print("renew") })
        defer { player.stop(); window.orderOut(nil) }
        let file = URL(
            fileURLWithPath: FileManager.default.currentDirectoryPath + "/macos/.build/" + UUID().uuidString + ".mp4")
        player.setCatchUp(!args.contains("normal-rate"))
        player.start(source)
        let length = args.compactMap { Int($0) }.first.map { $0.clipped(1...7200) } ?? 12
        let cpu = processCPU(), start = ProcessInfo.processInfo.systemUptime
        var footprint = [UInt64](), resident = [UInt64]()
        var activeCount = 0, visibleSamples = 0
        for i in 0..<length {
            try await Task.sleep(for: .seconds(1))
            if window.occlusionState.contains(.visible) { visibleSamples += 1 }
            let sample = memory()
            footprint.append(sample.footprint)
            resident.append(sample.resident)
            if let latest = report.read() {
                if latest.playing { activeCount += 1 }
                print(
                    "\(args[0]) \(i) \(latest.size) \(latest.codec) \(latest.audio) \(latest.speed) fps=\(Int(latest.fps)) v=\(latest.videoFrames) a=\(latest.audioFrames) drop=\(latest.dropped)/\(latest.reportedFrames) shown=\(latest.displayed) delay=\(String(format:"%.4f",latest.frameDelay)) rate=\(latest.rate) first=\(String(format:"%.3f",latest.firstFrame)) ready=\(ready()) playing=\(latest.playing) footprint=\(sample.footprint) buffer=\(String(format:"%.2f",latest.buffer))"
                )
                fflush(stdout)
                if let err = latest.error { throw AppFailure(err) }
            }
            if i == 2 && args.contains("record") { player.record(to: file) }
            if i == 4 && args.contains("pause") { player.pauseWhileRecording(true) }
            if i == 7 && args.contains("pause") { player.pauseWhileRecording(false) }
            if i == 4 && args.contains("listen") { player.setVideo(false) }
            if i == 7 && args.contains("listen") { player.setVideo(true) }
        }
        if args.contains("record") {
            let result = await withCheckedContinuation { continuation in
                player.stopRecording { continuation.resume(returning: $0) }
            }
            print("Capture \(file.lastPathComponent) \(result.warning ?? "OK")")
            try expect(result.file != nil && result.warning == nil)
        }
        let elapsed = ProcessInfo.processInfo.systemUptime - start
        let last = report.read()
        var info: [String: Any] = [
            "seconds": elapsed, "active_samples": activeCount, "visible_samples": visibleSamples, "samples": length,
            "cpu_one_core_percent": (processCPU() - cpu) / elapsed / 10,
            "footprint_bytes": footprint.sorted()[footprint.count / 2],
            "last_footprint_bytes": footprint.last ?? 0, "max_footprint_bytes": footprint.max() ?? 0,
            "rss_bytes": resident.sorted()[resident.count / 2],
        ]
        if length >= 120 {
            info["first_minute_bytes"] = footprint.prefix(60).sorted()[30]
            info["last_minute_bytes"] = footprint.suffix(60).sorted()[30]
        }
        if let latest = last {
            info["frame_count"] = latest.reportedFrames
            info["drops"] = latest.dropped
            info["size"] = latest.size
            info["first_frame_seconds"] = latest.firstFrame
            info["decoder"] = latest.decoder
        }
        print(String(decoding: try JSONSerialization.data(withJSONObject: info, options: .sortedKeys), as: UTF8.self))
        try expect(activeCount > 0 && (last?.videoFrames ?? 0) > 0 && (last?.audioFrames ?? 0) > 0 && ready())
        if args.contains("continuous") {
            try expect(activeCount == length && last?.playing == true, "连续播放发生中断")
        }
    }
}
