import AppKit
import AVFoundation
import SwiftUI

extension Checks {
    @MainActor static func ui(_ args: [String]) async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let store = Store()
        store.testing = true
        store.player.muted = true
        store.player.volume = 0
        await store.start()
        let nav = ApplicationController(store:store)
        let folder = URL(fileURLWithPath:FileManager.default.currentDirectoryPath).appendingPathComponent("macos/.build/UI")
        try Paths.make(folder)
        let view = NSHostingView(rootView:Root(store:store))
        let area = CGRect(x:10,y:10,width:1140,height:744)
        let window = NSWindow(contentRect:area,styleMask:[.titled,.resizable],backing:.buffered,defer:false)
        window.isReleasedWhenClosed = false
        window.contentView = view
        window.title = "PureStream — UI"
        window.setContentSize(area.size)
        store.window = window
        window.orderBack(nil)
        defer { window.orderOut(nil) }
        func shot(_ name: String,delay: Int = 450) async throws {
            try await Task.sleep(for:.milliseconds(delay))
            view.layoutSubtreeIfNeeded()
            view.displayIfNeeded()
            let rect = view.bounds
            guard let image = view.bitmapImageRepForCachingDisplay(in:rect) else { throw AppFailure("截图失败") }
            view.cacheDisplay(in:rect,to:image)
            guard let data = image.representation(using:.png,properties:[:]), data.count > 5000 else { throw AppFailure("画面无内容") }
            try data.write(to:folder.appendingPathComponent(name+".png"))
            print("UI \(name) \(Int(rect.width))x\(Int(rect.height)) \(data.count)")
        }
        store.library.settings.theme = .light
        store.library.settings.dynamic = false
        if !args.contains("player") {
            store.discovery.show(in:store)
            for _ in 0..<90 {
                if !store.discovery.working { break }
                try await Task.sleep(for:.milliseconds(150))
            }
            try expect(store.discovery.items.count >= 8)
            try await shot("discover",delay:1700)
            store.library.settings.theme = .dark
            window.setContentSize(CGSize(width:614,height:750))
            try await shot("compact",delay:700)
            window.setContentSize(area.size)
            store.library.follows = Array(store.discovery.items.prefix(8))
            store.library.history = Array(store.discovery.items.prefix(8))
            store.pin(store.library.follows[0])
            try store.library.saveGroup(FollowGroup(name:"常看",keys:Set(store.library.follows.prefix(3).map(\.id))))
            store.show(.follows)
            try await shot("follows")
            store.library.settings.compact = true
            try await shot("rows")
            store.show(.categories)
            store.categories.load(in:store)
            for _ in 0..<80 {
                if !store.categories.working { break }
                try await Task.sleep(for:.milliseconds(125))
            }
            try await shot("categories",delay:1400)
            store.library.settings.theme = .light
            store.show(.profile)
            try await shot("profile")
            store.library.search("游戏")
            store.search()
            try await shot("search")
            store.searchText = "游戏"
            store.searchService = .huya
            store.submit()
            try await Task.sleep(for:.milliseconds(150))
            for _ in 0..<80 {
                if !store.results.working { break }
                try await Task.sleep(for:.milliseconds(125))
            }
            try await shot("results",delay:1150)
            store.back()
        }
        if !args.contains("browser") {
            let target = args.compactMap { Room.jump($0) }.first ?? Room(platform:.huya,roomId:"798")
            store.open(target)
            for _ in 0..<150 {
                if store.player.phase == .playing { break }
                try await Task.sleep(for:.milliseconds(100))
            }
            let p = store.player
            print("room phase=\(p.phase) pip=\(p.canPiP) status=\(p.chat.status) muted=\(p.muted)")
            try expect(p.phase == .playing,"端到端播放未就绪")
            try expect(p.volumeLevel == 0 && p.muted)
            try expect(nav.performKey("r") && p.recording,"开始录像")
            try await shot("playing",delay:1900)
            if #available(macOS 14.4,*),let display = p.surface as? AVSampleBufferDisplayLayer {
                let pixels = display.sampleBufferRenderer.displayedPixelBuffer()
                try expect(pixels != nil && display.superlayer != nil && display.bounds.width >= 260,"视频图层未正确挂载")
                if let pixels { print("显示像素 \(CVPixelBufferGetWidth(pixels))×\(CVPixelBufferGetHeight(pixels))") }
            }
            let surface = p.surface
            if args.contains("pip") {
                try expect(nav.performKey("p") && p.canPiP,"系统画中画支持")
                for _ in 0..<50 {
                    if p.pip { break }
                    try await Task.sleep(for:.milliseconds(100))
                }
                print("画中画已进入 \(p.pip)，\(p.notice)")
                try expect(p.pip && surface === p.surface && p.recording,"进入画中画")
                try await Task.sleep(for:.seconds(2))
                try expect(nav.performKey("p"))
                for _ in 0..<50 {
                    if !p.pip { break }
                    try await Task.sleep(for:.milliseconds(100))
                }
                try expect(!p.pip && surface === p.surface && p.recording,"退出画中画")
                print("画中画已退出，原图层保留")
            }
            p.theater = true
            p.chatVisibilityChanged()
            try await shot("cinema")
            p.theater = false
            p.chatVisibilityChanged()
            try expect(surface === p.surface,"全屏复用图层")
            try expect(nav.performKey("a") && p.listening)
            try await shot("listen")
            try expect(nav.performKey("a") && !p.listening)
            try expect(nav.performKey(" ") && p.stopped && p.recording)
            try await Task.sleep(for:.seconds(2))
            try expect(nav.performKey(" ") && p.recording)
            try await Task.sleep(for:.seconds(6))
            print("record=\(p.firstWrite != nil) chat=\(p.chat.messages.count) ready=\(p.meter.snapshot.playing) audio=\(p.meter.snapshot.audio)")
            try expect(p.firstWrite != nil,"录像尚未写入")
            p.message("播放中")
            try await shot("playing2")
            try expect(p.phase == .playing && p.recording,"暂停后恢复")
            let stamp = Date()
            await store.shutdown()
            let saved = await Recording.list()
            try expect(saved.count == 1 && saved[0].size > 1024 && !p.saving,"退出时录像正常收尾")
            print("关窗保存耗时 \(Int(-stamp.timeIntervalSinceNow*1000))ms \(saved[0].size) bytes")
            let dest = folder.appendingPathComponent("end-to-end."+saved[0].file.pathExtension)
            try Data(contentsOf:saved[0].file,options:.mappedIfSafe).write(to:dest,options:.atomic)
        }
        await store.shutdown()
        print("图形界面检查通过")
    }
}
