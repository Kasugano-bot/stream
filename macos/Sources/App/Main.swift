import SwiftUI
import MediaPlayer
import AVKit

#if !TESTING
@main enum PureStreamMain {
    @MainActor static func main() {
        if CommandLine.arguments.dropFirst().first == "--check-bundle" {
            guard CommandLine.arguments.count == 3,
                About.version == CommandLine.arguments.last,
                Bundle.main.bundleIdentifier == "io.github.kasuganobot.stream",
                Bundle.main.url(forResource: "PureStream", withExtension: "icns") != nil,
                OfflineRegion.find("8.8.8.8") != nil, OfflineRegion.find("2400:3200::1") != nil,
                Room.jump("purestream://room/bilibili/6")?.roomId == "6"
            else { exit(1) }
            print("PureStream \(About.version) · arm64 · 打包自检通过")
            return
        }
        let app = NSApplication.shared
        let controller = ApplicationController()
        app.delegate = controller
        app.setActivationPolicy(.regular)
        withExtendedLifetime(controller) { app.run() }
    }
}
#endif

@MainActor final class ApplicationController: NSObject, NSApplicationDelegate, NSWindowDelegate {
    let store: Store
    private var window: NSWindow?
    private var monitor: Any?
    private var media: [Any] = []
    private var terminating = false
    private var shuttingDown = false
    init(store: Store? = nil) {
        self.store = store ?? Store()
        super.init()
    }
    func applicationDidFinishLaunching(_ notification: Notification) {
        installMenu()
        let frame = NSRect(x: 0, y: 0, width: 1150, height: 748)
        let window = NSWindow(
            contentRect: frame, styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered, defer: false)
        window.title = "流光直播"
        window.titlebarSeparatorStyle = .none
        window.isReleasedWhenClosed = false
        window.minSize = NSSize(width: 520, height: 430)
        window.collectionBehavior = [.fullScreenPrimary]
        window.delegate = self
        self.window = window
        store.window = window
        let host = NSHostingController(rootView: Root(store: store))
        host.sizingOptions = []
        window.contentViewController = host
        window.setContentSize(
            NSSize(
                width: min(1150, (NSScreen.main?.visibleFrame.width ?? 1280) - 48),
                height: min(748, (NSScreen.main?.visibleFrame.height ?? 900) - 94)))
        window.center()
        if store.testing {
            window.orderBack(nil)
        } else {
            window.setFrameAutosaveName("PureStream.Main")
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
        }
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            if let self, self.handle(event) { return nil }
            return event
        }
        NSWorkspace.shared.notificationCenter.addObserver(
            self, selector: #selector(sleep), name: NSWorkspace.willSleepNotification, object: nil)
        NSWorkspace.shared.notificationCenter.addObserver(
            self, selector: #selector(wake), name: NSWorkspace.didWakeNotification, object: nil)
        observePlayback()
        Task { await store.start() }
    }
    func application(_ application: NSApplication, open urls: [URL]) {
        if let url = urls.first(where: { $0.scheme == "purestream" }) { store.openLink(url.absoluteString) }
    }
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        if terminating { return .terminateNow }
        if !shuttingDown {
            shuttingDown = true
            Task {
                await store.shutdown()
                terminating = true
                sender.reply(toApplicationShouldTerminate: true)
            }
        }
        return .terminateLater
    }
    func applicationWillTerminate(_ notification: Notification) {
        if let monitor { NSEvent.removeMonitor(monitor) }
        NSWorkspace.shared.notificationCenter.removeObserver(self)
        unregisterMedia()
    }
    func windowWillMiniaturize(_ notification: Notification) { store.player.minimizing() }
    func windowDidChangeOcclusionState(_ notification: Notification) {
        if let window { store.player.environmentHidden(!window.occlusionState.contains(.visible)) }
    }
    func windowDidEnterFullScreen(_ notification: Notification) {
        if store.player.room != nil { store.player.theater = true; store.player.chatVisibilityChanged() }
    }
    func windowDidExitFullScreen(_ notification: Notification) {
        store.enteredFullScreen = false
        store.player.theater = false
        store.player.chatVisibilityChanged()
    }
    @objc private func sleep() { store.player.environmentHidden(true) }
    @objc private func wake() { store.player.environmentHidden(window?.occlusionState.contains(.visible) != true) }

    private func observePlayback() {
        let p = store.player
        let (room, active) = withObservationTracking {
            (p.room, p.active)
        } onChange: { [weak self] in
            Task { @MainActor in self?.observePlayback() }
        }
        window?.title = room.map { "\($0.name) · 流光直播" } ?? "流光直播"
        if let room {
            let session = MPNowPlayingInfoCenter.default()
            session.nowPlayingInfo = [
                MPMediaItemPropertyTitle: room.subtitle, MPMediaItemPropertyArtist: room.name,
                MPMediaItemPropertyAlbumTitle: room.platform.title, MPNowPlayingInfoPropertyIsLiveStream: true,
                MPNowPlayingInfoPropertyPlaybackRate: active ? 1 : 0,
            ]
            session.playbackState = active ? .playing : .paused
            if media.isEmpty {
                let center = MPRemoteCommandCenter.shared()
                func bind(_ command: MPRemoteCommand, active: Bool?) {
                    command.isEnabled = true
                    let listener = command.addTarget { [weak p] _ in
                        Task { @MainActor in
                            if let p, p.room != nil, p.active != active { p.toggle() }
                        }
                        return .success
                    }
                    media.append((command, listener))
                }
                bind(center.togglePlayPauseCommand, active: nil)
                bind(center.playCommand, active: true)
                bind(center.pauseCommand, active: false)
                bind(center.stopCommand, active: false)
            }
        } else if !media.isEmpty {
            unregisterMedia()
        }
    }
    private func unregisterMedia() {
        for value in media {
            if let (command, listener) = value as? (MPRemoteCommand, Any) { command.removeTarget(listener) }
        }
        media.removeAll()
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        MPNowPlayingInfoCenter.default().playbackState = .stopped
    }

    func handle(_ event: NSEvent) -> Bool {
        guard store.ready, store.sheet == nil, window?.attachedSheet == nil,
            event.window == window, !event.modifierFlags.contains(.command),
            !event.modifierFlags.contains(.control), !event.modifierFlags.contains(.option)
        else { return false }
        if event.keyCode == 53 {
            if store.player.room == nil && !store.searching && store.category == nil { return false }
            store.back()
            return true
        }
        guard store.player.room != nil, !(window?.firstResponder is NSText) else { return false }
        return performKey(
            event.charactersIgnoringModifiers?.lowercased() ?? "", code: event.keyCode, repeating: event.isARepeat)
    }
    func performKey(_ key: String, code: UInt16 = 0, repeating: Bool = false) -> Bool {
        let player = store.player
        guard player.room != nil, store.sheet == nil else { return false }
        if key == "l" {
            if !repeating { player.locked.toggle(); player.message(player.locked ? "已锁定，按 L 解锁" : "已解锁") }; return true
        }
        guard !player.locked else { return false }
        if code == 126 || code == 125 {
            player.volume = (player.volume + (code == 126 ? 0.05 : -0.05)).clipped(0...1)
            player.muted = false
            player.message("音量 \(Int((player.volume*100).rounded()))%")
            return true
        }
        if repeating && !["=", "+", "-"].contains(key) { return false }
        switch key {
        case " ": player.toggle()
        case "m": player.muted.toggle(); player.message(player.muted ? "已静音" : "已恢复声音")
        case "a": player.listen(!player.listening)
        case "f": store.toggleTheater()
        case "d": store.library.settings.comments.enabled.toggle()
        case "c": player.chatVisible.toggle()
        case "r": player.toggleRecording()
        case "p": player.togglePiP()
        case "=", "+": player.setZoom(player.zoom + 0.25)
        case "-": player.setZoom(player.zoom - 0.25)
        case "0": player.resetZoom()
        default: return false
        }
        return true
    }

    private func installMenu() {
        let bar = NSMenu(title: "流光直播")
        func menu(_ title: String) -> NSMenu {
            let root = NSMenuItem()
            bar.addItem(root)
            let list = NSMenu(title: title)
            root.submenu = list
            return list
        }
        func action(_ parent: NSMenu, _ caption: String, _ key: String, _ id: String) {
            let item = parent.addItem(withTitle: caption, action: #selector(invoke(_:)), keyEquivalent: key)
            item.representedObject = id
            item.target = self
        }
        let app = menu("流光直播")
        app.addItem(
            withTitle: "关于流光直播", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        action(app, "检查更新…", "", "update")
        action(app, "设置…", ",", "settings")
        app.addItem(.separator())
        app.addItem(withTitle: "隐藏流光直播", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        app.addItem(withTitle: "退出流光直播", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        let edit = menu("编辑")
        edit.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        let redo = edit.addItem(withTitle: "重做", action: Selector(("redo:")), keyEquivalent: "z")
        redo.keyEquivalentModifierMask = [.command, .shift]
        edit.addItem(.separator())
        edit.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        edit.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        edit.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        edit.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        let navigate = menu("前往")
        for (i, tab) in Tab.allCases.enumerated() { action(navigate, tab.rawValue, String(i + 1), tab.id) }
        navigate.addItem(.separator())
        action(navigate, "搜索", "k", "search")
        action(navigate, "直达直播间", "l", "search")
        action(navigate, "刷新", "r", "reload")
        action(navigate, "观看历史", "", "history")
        action(navigate, "直播录像", "", "recordings")
        let playback = menu("播放")
        action(playback, "关注或取消关注", "d", "follow")
        action(playback, "播放详情", "i", "details")
        action(playback, "播放设置…", "", "playback")
        action(playback, "弹幕设置…", "", "comments")
        action(playback, "进入或退出画中画", "", "pip")
        let windows = menu("窗口")
        windows.addItem(withTitle: "最小化", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        windows.addItem(withTitle: "缩放", action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        windows.addItem(withTitle: "进入或退出全屏", action: #selector(NSWindow.toggleFullScreen(_:)), keyEquivalent: "f")
            .keyEquivalentModifierMask = [.control, .command]
        windows.addItem(withTitle: "关闭窗口", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        NSApp.windowsMenu = windows
        let help = menu("帮助")
        action(help, "键盘快捷键", "/", "keys")
        action(help, "运行日志…", "", "logs")
        action(help, "GitHub 项目主页", "", "home")
        NSApp.mainMenu = bar
    }
    @objc private func invoke(_ sender: NSMenuItem) {
        guard let command = sender.representedObject as? String, !store.player.locked, store.ready,
            store.sheet == nil, window?.attachedSheet == nil
        else { return }
        if let tab = Tab(rawValue: command) { store.show(tab); return }
        switch command {
        case "search": store.search()
        case "reload": store.refresh()
        case "settings": store.show(.profile)
        case "update": store.sheet = .updates; Task { await store.updater.check(store.library.settings) }
        case "keys": store.sheet = .keys
        case "logs": store.sheet = .logs
        case "history": store.sheet = .history
        case "recordings": if store.player.room == nil { store.sheet = .recordings } else { store.notify("请先退出直播间") }
        case "comments": store.sheet = .comments
        case "home": NSWorkspace.shared.open(About.homepage)
        default:
            guard let room = store.player.room else { store.notify("请先进入直播间"); return }
            switch command {
            case "follow": store.library.toggle(room)
            case "details": store.sheet = .details
            case "playback": store.sheet = .playback
            case "pip": store.player.togglePiP()
            default: break
            }
        }
    }
}
