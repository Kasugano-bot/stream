import AppKit
import Observation
import UniformTypeIdentifiers

enum Tab: String, CaseIterable, Identifiable {
    case discover = "发现", follows = "关注", categories = "分区", profile = "我的"
    var id: String { rawValue }
    var symbol: String {
        switch self {
        case .discover: return "safari"
        case .follows: return "heart"
        case .categories: return "square.grid.2x2"
        case .profile: return "person.crop.circle"
        }
    }
}
enum Panel: Identifiable {
    case official(Service, URL), groups, login(Service), filters(Message?), comments, playback, details, history,
        recordings, updates, logs, keys, restore(Backup)
    var id: String {
        switch self {
        case .official(let p, _): return p.short + "官方搜索"
        case .groups: return "管理分组"
        case .login(let p): return p.short + "登录"
        case .filters: return "弹幕屏蔽"
        case .comments: return "弹幕设置"
        case .playback: return "播放设置"
        case .details: return "播放详情"
        case .history: return "观看历史"
        case .recordings: return "直播录像"
        case .updates: return "版本更新"
        case .logs: return "运行日志"
        case .keys: return "键盘快捷键"
        case .restore: return "恢复备份"
        }
    }
}

@MainActor @Observable final class Store {
    let player = Player()
    let accounts = Accounts()
    let updater = Updater()
    let discovery = Feed()
    let results = Feed()
    let categoryRooms = Feed()
    let categories = Categories()
    var ready = false
    var activeTab = Tab.discover
    var searching = false
    var searchText = ""
    var searchFocus = 0
    var searchService: Service?
    var liveOnly = false
    private(set) var followsPosition = RoomPosition()
    var groupID = "" { didSet { if groupID != oldValue { followsPosition = RoomPosition() } } }
    var followState: LiveState? { didSet { if followState != oldValue { followsPosition = RoomPosition() } } }
    var refreshing = false
    var category: Category?
    var selectedPlatform: Service?
    var sheet: Panel?
    var toast = ""
    var saveError = ""
    var pendingRoom: Room?
    var library = Library() {
        didSet {
            if library.settings.owner != oldValue.settings.owner || library.settings.repo != oldValue.settings.repo {
                updater.clear()
            }
            if library.settings.defaultPlatform != oldValue.settings.defaultPlatform {
                category = nil
                categoryRooms.clear()
                categories.favorites = false
                categories.service = library.settings.defaultPlatform
                if ready && activeTab == .categories && !testing { categories.load(in: self) }
            }
            if library.settings != oldValue.settings { player.config = library.settings }
            if ready { scheduleSave() }
        }
    }
    @ObservationIgnored weak var window: NSWindow?
    @ObservationIgnored private let storage: LibraryStore
    @ObservationIgnored private var started = false
    @ObservationIgnored private var readFailed = false
    @ObservationIgnored private var revision: UInt64 = 0
    @ObservationIgnored private var saving: Task<Void, Never>?
    @ObservationIgnored private var toastTask: Task<Void, Never>?
    @ObservationIgnored private var jumpTask: Task<Void, Never>?
    @ObservationIgnored private var refreshTask: Task<Void, Never>?
    @ObservationIgnored private var artworkTrim: Task<Void, Never>?
    @ObservationIgnored private var lastRefresh: Date?
    @ObservationIgnored private var refreshToken = UUID()
    @ObservationIgnored private var pendingLink: String?
    @ObservationIgnored private var memoryPressure: DispatchSourceMemoryPressure?
    @ObservationIgnored var testing = false

    init(storage: LibraryStore = LibraryStore()) {
        self.storage = storage
        player.onOpen = { [weak self] room in self?.library.visit(room) }
        player.onReport = { [weak self] text in self?.notify(text) }
        player.onReturn = { [weak self] in self?.bringBack() }
        player.sessionFor = { [weak self] p in await self?.accounts.access(p) ?? "" }
        player.onClose = { [weak self] in
            self?.artworkTrim?.cancel()
            self?.artworkTrim = nil
            self?.leaveFullScreenIfNeeded()
        }
    }
    func start() async {
        guard !started else { return }
        started = true
        do { library = try await storage.load() } catch {
            readFailed = true
            saveError = "无法读取资料库，已暂停保存以保护原文件。请在「我的」中恢复备份。"
        }
        player.config = library.settings
        categories.service = library.settings.defaultPlatform
        ready = true
        guard !testing else { return }
        let pressure = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: .main)
        pressure.setEventHandler { [weak self] in self?.trim() }
        pressure.resume()
        memoryPressure = pressure
        if let link = pendingLink { pendingLink = nil; openLink(link) }
        ensureDiscovery()
        await RunLog.shared.add(.init("启动"))
        if library.settings.autoUpdate {
            try? await Task.sleep(for: .seconds(2))
            await updater.check(library.settings, automatic: true)
        }
    }
    func trim() {
        ArtCache.shared.clear()
        player.chat.stage?.reset(clearCache: true)
        Task { await CatalogCache.shared.clear() }
        if !searching { results.clear() }
        if category == nil { categoryRooms.clear() }
        if activeTab != .discover { discovery.clear() }
    }
    func notify(_ value: String) {
        if player.room != nil && sheet == nil { player.message(value); return }
        toast = value
        toastTask?.cancel()
        toastTask = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(3)) } catch { return }
            self?.toast = ""
        }
    }
    func copy(_ text: String, success: String = "已复制") {
        NSPasteboard.general.clearContents()
        if NSPasteboard.general.setString(text, forType: .string) { notify(success) }
    }
    func bringBack() {
        window?.deminiaturize(nil)
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }
    func fullScreen() { window?.toggleFullScreen(nil) }
    private func leaveFullScreenIfNeeded() {
        if enteredFullScreen, window?.styleMask.contains(.fullScreen) == true { fullScreen() }
        enteredFullScreen = false
    }
    @ObservationIgnored var enteredFullScreen = false
    func toggleTheater() {
        guard player.room != nil, !player.locked else { return }
        if window?.styleMask.contains(.fullScreen) == false { enteredFullScreen = true }
        fullScreen()
    }

    private func scheduleSave() {
        guard !readFailed else { return }
        revision &+= 1
        saving?.cancel()
        saving = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
            await self?.persist()
        }
    }
    func persist() async {
        guard ready && !readFailed, revision > 0 else { return }
        do { try await storage.save(library, revision: revision); saveError = "" } catch {
            saveError = "未能保存更改。" + error.localizedDescription
        }
    }
    func shutdown() async {
        player.close()
        jumpTask?.cancel()
        refreshTask?.cancel()
        saving?.cancel()
        await persist()
        while player.saving { try? await Task.sleep(for: .milliseconds(50)) }
    }
    // Starting from a room link skips the landing feed until the user returns.
    func ensureDiscovery() {
        guard ready, !testing, player.room == nil, activeTab == .discover, !searching, discovery.needsInitialLoad else {
            return
        }
        discovery.show(in: self, service: selectedPlatform)
    }
    func show(_ tab: Tab) {
        if player.locked { return }
        if player.room != nil { player.close() }
        jumpTask?.cancel()
        sheet = nil
        searching = false
        if activeTab == tab { category = nil }
        activeTab = tab
        if !ready || testing { return }
        switch tab {
        case .discover:
            if !discovery.working && discovery.items.isEmpty { discovery.show(in: self, service: selectedPlatform) }
        case .categories:
            if category == nil { categories.load(in: self) }
        case .follows: refreshFollows(manual: false)
        case .profile: break
        }
    }
    func back() {
        if sheet != nil { sheet = nil; return }
        if player.locked { player.locked = false; return }
        if player.room != nil {
            if player.theater { toggleTheater() } else { player.close() }
        } else if searching {
            searching = false; jumpTask?.cancel()
        } else if activeTab == .categories && category != nil {
            category = nil; categoryRooms.clear()
        } else {
            show(.discover)
        }
    }
    func open(_ room: Room) {
        guard ready else { pendingLink = room.address; return }
        if player.locked { return }
        jumpTask?.cancel()
        refreshTask?.cancel()
        sheet = nil
        toast = ""
        player.open(room)
        // Keep instant return during quick channel checks. Long viewing
        // sessions do not need decoded cover images from the discovery grid.
        artworkTrim = Task {
            do { try await Task.sleep(for: .seconds(12)) } catch { return }
            ArtCache.shared.releaseThumbnails()
        }
        player.theater = window?.styleMask.contains(.fullScreen) == true
        player.chatVisibilityChanged()
    }
    func openLink(_ link: String) {
        if !ready { pendingLink = link; return }
        if let room = Room.jump(link) { open(room); bringBack() } else { notify("无法识别这个直播间地址") }
    }
    func search() {
        guard !player.locked else { return }
        if player.room != nil { player.close() }
        sheet = nil
        searching = true
        searchFocus &+= 1
    }
    func submit(direct: Bool = false) {
        let value = searchText.trimmed
        guard !value.isEmpty && value.utf8.count <= 4096 else { notify("请输入有效的主播名、房间号或链接"); return }
        jumpTask?.cancel()
        if !value.contains("://") && !value.contains("?") { library.search(value) }
        let service = searchService
        jumpTask = Task { [weak self] in
            guard let self else { return }
            do {
                if let room = try await Endpoint.resolveJump(
                    value, fallback: direct ? service ?? library.settings.defaultPlatform : nil)
                {
                    if !Task.isCancelled { open(room) }
                } else if !Task.isCancelled {
                    if direct {
                        notify("未识别房间号，可用「平台名 房间号」直达")
                    } else if value.contains("://") {
                        notify("未识别此链接")
                    } else {
                        results.show(in: self, service: service, query: value, refresh: true)
                    }
                }
            } catch { if !Task.isCancelled { notify(error.localizedDescription) } }
        }
    }
    func enter(_ value: Category) {
        category = value
        categoryRooms.show(in: self, service: value.platform, category: value)
    }
    func toggleFavorite(_ value: Category) {
        if library.favorites.contains(where: { $0.id == value.id }) {
            library.favorites.removeAll { $0.id == value.id }
            notify("已取消收藏分区")
        } else {
            library.favorites.insert(value, at: 0); notify("已收藏分区")
        }
    }
    func pin(_ room: Room) {
        if let i = library.follows.firstIndex(where: { $0.matches(room) }) { library.follows[i].isPinned.toggle() }
    }
    func assign(_ room: Room, _ groupID: String) {
        guard let room = library.followed(room), let i = library.groups.firstIndex(where: { $0.id == groupID }) else {
            return
        }
        if library.groups[i].keys.contains(room.id) {
            library.groups[i].keys.remove(room.id)
        } else {
            library.groups[i].keys.insert(room.id)
        }
    }
    func refresh() {
        if player.room != nil {
            player.reload()
        } else if searching {
            if !searchText.trimmed.isEmpty { submit() }
        } else if activeTab == .discover {
            discovery.show(in: self, service: selectedPlatform, refresh: true)
        } else if activeTab == .follows {
            refreshFollows(manual: true)
        } else if activeTab == .categories {
            if let category {
                categoryRooms.show(in: self, service: category.platform, category: category, refresh: true)
            } else {
                categories.load(in: self, refresh: true)
            }
        } else {
            Task { await accounts.refresh() }
        }
    }
    func refreshFollows(manual: Bool) {
        let rooms = library.follows
        guard !refreshing, !rooms.isEmpty else { return }
        let interval = library.settings.refreshInterval
        if !manual && (interval == 0 || (lastRefresh?.timeIntervalSinceNow ?? -1e10) > -Double(interval)) { return }
        refreshing = true
        let token = UUID()
        refreshToken = token
        refreshTask = Task { [weak self] in
            guard let self else { return }
            defer { if refreshToken == token { refreshing = false } }
            let auth = await accounts.endpoints(Set(rooms.map(\.platform)))
            var changes = [String: Room]()
            await withTaskGroup(of: (String, Room?).self) { group in
                for (i, r) in rooms.enumerated() {
                    guard !Task.isCancelled else { group.cancelAll(); break }
                    if i >= 5, let (key, value) = await group.next() { changes[key] = value }
                    group.addTask {
                        guard !Task.isCancelled else { return (r.id, nil) }
                        let updated = try? await auth[r.platform]?.broadcast(r, detailsOnly: true)
                        return (r.id, updated?.room)
                    }
                }
                for await (key, value) in group { changes[key] = value }
            }
            guard !Task.isCancelled && refreshToken == token else { return }
            var updated = library.follows
            for i in updated.indices {
                if var fresh = changes[updated[i].id] {
                    fresh.isPinned = updated[i].isPinned
                    updated[i] = updated[i].refreshed(by: fresh)
                }
            }
            if updated != library.follows { library.follows = updated }
            lastRefresh = Date()
            if manual { notify("已刷新 \(changes.count) / \(rooms.count) 位主播") }
        }
    }
    func exportBackup() {
        let chooser = NSSavePanel()
        chooser.allowedContentTypes = [.json]
        chooser.nameFieldStringValue = "PureStream-\(Date().formatted(.iso8601.year().month().day())).json"
        guard chooser.runModal() == .OK, let url = chooser.url else { return }
        let snapshot = library
        Task {
            do {
                try await Task.detached { try snapshot.export().write(to: url, options: .atomic) }.value
                notify("已导出备份，不含账号凭证")
            } catch { notify(error.localizedDescription) }
        }
    }
    func importBackup() {
        let chooser = NSOpenPanel()
        chooser.allowedContentTypes = [.json, .plainText, .data]
        guard chooser.runModal() == .OK, let url = chooser.url else { return }
        Task {
            do { let backup = try await Task.detached { try Backup.read(url) }.value; sheet = .restore(backup) } catch {
                notify(error.localizedDescription)
            }
        }
    }
    func restore(_ backup: Backup, merge: Bool) async throws {
        let restored = try library.restoring(backup, merge: merge)
        refreshTask?.cancel()
        saving?.cancel()
        revision &+= 1
        let current = revision
        try await storage.save(restored, revision: current)
        readFailed = false
        saveError = ""
        library = restored
        groupID = ""
        categories.service = library.settings.defaultPlatform
        sheet = nil
        notify(merge ? "已合并备份" : "已恢复备份")
    }
}
