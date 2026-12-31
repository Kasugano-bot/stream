import AppKit

extension Checks {
    /// Exercise the app delegate, native menu and actual scrolling containers.
    /// Events stay inside the test process. No global keyboard monitoring or
    /// accessibility privileges are necessary.
    @MainActor static func navigation() async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let store = Store()
        store.testing = true
        store.player.muted = true
        store.player.volume = 0
        await store.start()
        let cards = (0..<120)
            .map {
                Room(platform: .huya, roomId: String($0), title: "测试 \($0)", streamerName: "主播 \($0)", status: .live)
            }
        store.discovery.items = cards
        store.library.follows = cards
        let controller = ApplicationController(store: store)
        controller.applicationDidFinishLaunching(Notification(name: NSApplication.didFinishLaunchingNotification))
        guard let window = store.window, let content = window.contentView, let menu = app.mainMenu else {
            throw AppFailure("窗口未创建")
        }
        defer {
            window.orderOut(nil)
            controller.applicationWillTerminate(Notification(name: NSApplication.willTerminateNotification))
        }
        func action(_ key: String) throws {
            for section in menu.items {
                guard let list = section.submenu else { continue }
                if let index = list.items.firstIndex(where: {
                    $0.keyEquivalent == key && $0.keyEquivalentModifierMask == .command
                }) {
                    list.performActionForItem(at: index)
                    return
                }
            }
            throw AppFailure("找不到快捷键 \(key)")
        }
        func findScroll(_ view: NSView) -> NSScrollView? {
            if let scroll = view as? NSScrollView,
                (scroll.documentView?.bounds.height ?? 0) > 1500
            {
                return scroll
            }
            for child in view.subviews {
                if let match = findScroll(child) { return match }
            }
            return nil
        }
        func currentScroll() async throws -> NSScrollView {
            try await Task.sleep(for: .milliseconds(620))
            content.layoutSubtreeIfNeeded()
            guard let scroll = findScroll(content) else { throw AppFailure("没有找到房间列表") }
            return scroll
        }
        func testPosition(tab: Tab, key: String, position: RoomPosition) async throws {
            try action(key)
            try expect(store.activeTab == tab)
            let scroll = try await currentScroll()
            let y = min(2500, (scroll.documentView?.bounds.height ?? 0) * 0.5)
            scroll.documentView?.scroll(NSPoint(x: 0, y: y))
            scroll.reflectScrolledClipView(scroll.contentView)
            try await Task.sleep(for: .milliseconds(530))
            let start = scroll.contentView.documentVisibleRect.minY
            let pageWidth = scroll.documentView?.bounds.width
            try expect(start > 850)
            try action("4")
            try expect(store.activeTab == .profile)
            try await Task.sleep(for: .milliseconds(350))
            try action(key)
            let returning = try await currentScroll()
            let restored = returning.contentView.documentVisibleRect.minY
            try expect(abs(restored - start) < 3 && position.width == pageWidth, "标签切换后没回到原浏览位置")
            store.player.room = cards[1]
            try await Task.sleep(for: .milliseconds(480))
            store.back()
            let afterRoom = try await currentScroll().contentView.documentVisibleRect.minY
            try expect(store.player.room == nil && abs(afterRoom - start) < 3, "退房后没回到原浏览位置")
            print(
                "\(tab.rawValue) · 宽度 \(Int(position.width)) · 初始 \(Int(start)) · 切页返回 \(Int(restored)) · 退房返回 \(Int(afterRoom))"
            )
        }
        try await testPosition(tab: .discover, key: "1", position: store.discovery.position)
        try await testPosition(tab: .follows, key: "2", position: store.followsPosition)
        store.library.settings.compact = true
        window.setContentSize(CGSize(width: 550, height: 640))
        try await testPosition(tab: .follows, key: "2", position: store.followsPosition)
        try action("3")
        try expect(store.activeTab == .categories)
        try action(",")
        try expect(store.activeTab == .profile)
        for key in ["l", "k"] {
            try action(key)
            try expect(store.searching)
            guard
                let escape = NSEvent.keyEvent(
                    with: .keyDown, location: .zero, modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime,
                    windowNumber: window.windowNumber, context: nil, characters: "\u{1b}",
                    charactersIgnoringModifiers: "\u{1b}",
                    isARepeat: false, keyCode: 53
                )
            else { throw AppFailure("测试事件创建失败") }
            try expect(controller.handle(escape) && !store.searching)
        }
        try action("/")
        try expect(store.sheet?.id == Panel.keys.id)
        try action("1")
        try expect(store.activeTab == .profile && store.sheet?.id == Panel.keys.id)
        store.sheet = nil
        await store.shutdown()
        print("导航、快捷键和滚动位置检查通过")
    }
}
