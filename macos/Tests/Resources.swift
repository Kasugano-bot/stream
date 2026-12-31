import AppKit
import AVFoundation
import SwiftUI

extension Checks {
    static func memory() -> (resident:UInt64,footprint:UInt64) {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout.size(ofValue:info)/MemoryLayout<natural_t>.size)
        let capacity = Int(count)
        let status = withUnsafeMutablePointer(to:&info) { ptr -> kern_return_t in
            ptr.withMemoryRebound(to:integer_t.self,capacity:capacity) {
                task_info(mach_task_self_,task_flavor_t(TASK_VM_INFO),$0,&count)
            }
        }
        return status == KERN_SUCCESS ? (info.resident_size,info.phys_footprint) : (0,0)
    }

    /// An opt-in optimized run in a private test library. Print numeric counters
    /// only. Both the audio renderer and the mini must be muted by the runner.
    @MainActor static func resources(_ args: [String]) async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let store = Store()
        store.testing = true
        let player = store.player
        player.muted = true
        player.volume = 0
        await store.start()
        guard let room = args.compactMap({Room.jump($0)}).first else { throw AppFailure("缺少测试房间") }
        let area = NSRect(x:0,y:0,width:1140,height:744)
        let host = NSHostingView(rootView:Root(store:store))
        let window = NSWindow(contentRect:area,styleMask:[.titled,.resizable],backing:.buffered,defer:false)
        window.isReleasedWhenClosed = false
        window.contentView = host
        window.setContentSize(area.size)
        store.window = window
        window.orderBack(nil)
        defer { window.orderOut(nil) }
        func report(_ mode: String,seconds: Int) async throws {
            let start = ProcessInfo.processInfo.systemUptime, cpu = processCPU()
            var samples = [UInt64](), rss = [UInt64](), drops = 0
            let before = player.meter.snapshot, n = player.chat.stage?.accepted ?? 0
            var active = 0, low = Double.greatestFiniteMagnitude, high = 0.0
            for _ in 0..<seconds {
                try await Task.sleep(for:.seconds(1))
                let value = memory()
                samples.append(value.footprint)
                rss.append(value.resident)
                let s = player.meter.snapshot
                if s.playing { active += 1 }
                if let fps = s.outputFPS { high = max(high,fps); low = min(low,fps) }
                drops = max(drops,s.dropped-before.dropped)
                if case .failed(let why) = player.phase { throw AppFailure(why) }
                try expect(player.muted && player.volumeLevel == 0)
            }
            let elapsed = ProcessInfo.processInfo.systemUptime-start
            let percent = (processCPU()-cpu)/elapsed/10
            let after = player.meter.snapshot
            var info: [String:Any] = ["stage":mode,"active_seconds":active,"seconds":elapsed,
                "cpu_one_core_percent":percent,"footprint_bytes":samples.sorted()[samples.count/2],
                "max_footprint_bytes":samples.max() ?? 0,"rss_bytes":rss.sorted()[rss.count/2],
                "last_footprint_bytes":samples.last ?? 0,"displayed":after.displayed-before.displayed,
                "frames_submitted":after.videoFrames-before.videoFrames,"drops":drops,
                "size":after.size,"codec":after.codec,"first_frame_seconds":after.firstFrame,
                "sprites":(player.chat.stage?.accepted ?? n)-n,"connections_recovered":player.recoveries]
            if high > 0 { info["fps_low"] = low; info["fps_high"] = high }
            print(String(decoding:try JSONSerialization.data(withJSONObject:info,options:.sortedKeys),as:UTF8.self))
            fflush(stdout)
        }
        store.discovery.show(in:store)
        for _ in 0..<80 {
            if !store.discovery.working { break }
            try await Task.sleep(for:.milliseconds(150))
        }
        try expect(store.discovery.items.count > 6)
        try await Task.sleep(for:.seconds(4))
        try await report("discovery",seconds:12)
        let opening = ProcessInfo.processInfo.systemUptime
        store.open(room)
        for _ in 0..<200 {
            if player.phase == .playing { break }
            try await Task.sleep(for:.milliseconds(100))
        }
        try expect(player.phase == .playing,"直播没有启动")
        print("{\"open_seconds\":\(ProcessInfo.processInfo.systemUptime-opening)}")
        try await Task.sleep(for:.seconds(2))
        let duration = (args.compactMap { Int($0) }.first ?? 45).clipped(12...1800)
        try await report("watch",seconds:duration)
        player.toggleRecording()
        try expect(player.recording)
        try await report("record",seconds:25)
        try expect(player.firstWrite != nil)
        player.endRecording()
        for _ in 0..<200 {
            if !player.saving { break }
            try await Task.sleep(for:.milliseconds(50))
        }
        try expect(!player.saving)
        let completed = await Recording.list()
        try expect(!completed.isEmpty,"录像未生成")
        player.listen(true)
        try await Task.sleep(for:.seconds(2))
        try await report("listen",seconds:18)
        player.listen(false)
        try await Task.sleep(for:.seconds(5))
        try await report("resume",seconds:12)
        player.environmentHidden(true)
        try await Task.sleep(for:.seconds(7))
        try await report("hidden",seconds:15)
        player.environmentHidden(false)
        store.back()
        store.trim()
        try await Task.sleep(for:.seconds(4))
        try await report("after",seconds:15)
        await store.shutdown()
    }
}
