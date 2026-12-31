import AVFoundation
import AppKit

extension Checks {
    @MainActor static func hls(_ args: [String]) async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let selected: Source
        let room: Room
        if let target = Room.jump(args[0]) {
            room = target
            let result = try await Endpoint(target.platform).broadcast(target)
            guard let s = result.sources.first(where: { $0.format == .hls && !$0.audioOnly && (!$0.quality.contains("自动")) }) else {
                throw AppFailure("没有可供验证的 HLS 线路")
            }
            selected = s
        } else {
            room = Room(platform:.bilibili,roomId:"1")
            selected = Source(url:URL(fileURLWithPath:args[0]).standardizedFileURL,quality:"测试",line:"测试",format:.hls)
        }
        let window = NSWindow(contentRect:NSRect(x:0,y:0,width:640,height:360),styleMask:[.borderless],backing:.buffered,defer:false)
        window.isReleasedWhenClosed = false
        let view = NSView(frame:window.frame)
        view.wantsLayer = true
        let player = AVPlayer()
        player.isMuted = true
        player.volume = 0
        let layer = AVPlayerLayer(player:player)
        layer.frame = view.bounds
        view.layer?.addSublayer(layer)
        window.contentView = view
        window.orderBack(nil)
        let relay = HLSRelay(source:selected)
        let url = try await relay.open()
        let recording = args.contains("record")
        let output = URL(fileURLWithPath:FileManager.default.currentDirectoryPath+"/macos/.build/"+UUID().uuidString +
            (args[0].contains("cmaf") ? ".mp4" : ".ts"))
        if recording { await relay.begin(room,output:output) }
        let item = AVPlayerItem(url:url)
        item.preferredForwardBufferDuration = 3
        player.replaceCurrentItem(with:item)
        player.play()
        var frames = 0
        let seconds = args.compactMap { Int($0) }.first ?? 9
        for i in 0..<seconds {
            try await Task.sleep(for:.seconds(1))
            let report = await relay.stats()
            if layer.isReadyForDisplay { frames += 1 }
            print("HLS \(i) \(selected.host) \(Int(item.presentationSize.width))×\(Int(item.presentationSize.height)) status=\(item.status.rawValue) rate=\(player.rate) ready=\(layer.isReadyForDisplay) t=\(item.currentTime().seconds) bytes=\(report.0) requests=\(report.2) errors=\(report.3)")
            if let error = item.error { print("播放器错误 \((error as NSError).code) \(error.localizedDescription)"); break }
        }
        var result: CaptureResult?
        if recording {
            result = await relay.finish()
            print("文件 \(output.lastPathComponent) \(result?.warning ?? "OK")")
        }
        player.pause()
        player.replaceCurrentItem(with:nil)
        await relay.close()
        window.orderOut(nil)
        try expect(frames > 1,"HLS 未出帧")
        if recording { try expect(result?.file != nil && result?.warning == nil,"HLS 录像") }
    }
}
