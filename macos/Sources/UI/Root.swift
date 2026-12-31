import SwiftUI

struct Root: View {
    let store: Store
    @Environment(\.colorScheme) private var system
    var body: some View {
        @Bindable var store = store
        let value = store.library.settings
        let scheme: ColorScheme = value.theme == .system ? system : value.theme == .light ? .light : .dark
        let theme = Palette(dark: scheme == .dark, black: value.theme == .black, dynamic: value.dynamic)
        Group {
            if !store.ready {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if store.player.room != nil {
                RoomView(player: store.player)
            } else {
                GeometryReader { proxy in
                    let rail = proxy.size.width >= 680
                    VStack(spacing: 0) {
                        HStack(spacing: 0) {
                            if rail { NavigationBar(vertical: true) }
                            VStack(spacing: 6) {
                                if !store.saveError.isEmpty {
                                    Text(store.saveError).font(.callout).foregroundStyle(.orange)
                                        .textSelection(.enabled)
                                }
                                switch (store.searching, store.activeTab) {
                                case (true, _): SearchView()
                                case (false, .discover): DiscoverView()
                                case (false, .follows): FollowsView()
                                case (false, .categories): CategoryView()
                                case (false, .profile): ProfileView()
                                }
                            }
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                            .padding(.horizontal, rail ? 22 : 15).padding(.top, rail ? 15 : 10)
                        }
                        if !rail && !store.searching { NavigationBar(vertical: false) }
                    }
                }
            }
        }
        .background(theme.background)
        .overlay(alignment: .bottom) { if store.sheet == nil { Toast(value: store.toast) } }
        .sheet(item: $store.sheet) { panel in
            PanelContainer(panel: panel)
                .environment(\.palette, theme).environment(store).environment(\.colorScheme, scheme)
                .tint(theme.accent)
        }
        .environment(\.palette, theme).environment(store).environment(\.colorScheme, scheme)
        .tint(theme.accent).frame(minWidth: 520, minHeight: 395)
    }
}
struct NavigationBar: View {
    let vertical: Bool
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    var body: some View {
        Group {
            if vertical {
                VStack(spacing: 16) {
                    BrandMark(size: 37).padding(.top, 21).padding(.bottom, 17)
                    items
                    Spacer()
                    Glyph("keyboard", "键盘快捷键   ⌘/") { store.sheet = .keys }.foregroundStyle(theme.secondary)
                        .padding(.bottom, 16)
                }
                .frame(width: 86)
            } else {
                HStack {
                    Spacer(); items; Spacer()
                }
                .frame(height: 70)
            }
        }
        .background(theme.rail)
    }
    @ViewBuilder private var items: some View {
        ForEach(Tab.allCases) { tab in
            let active = !store.searching && store.activeTab == tab
            Button {
                store.show(tab)
            } label: {
                VStack(spacing: 5) {
                    Image(systemName: tab.symbol)
                        .symbolVariant(active ? .fill : .none)
                        .font(.system(size: 20, weight: .medium)).frame(width: 56, height: 33)
                        .background(active ? theme.selected : .clear, in: Capsule())
                        .foregroundStyle(active ? theme.accentText : theme.secondary)
                        .overlay(alignment: .topTrailing) {
                            if tab == .profile && store.updater.available != nil {
                                Circle().fill(.red).frame(width: 8, height: 8)
                            }
                        }
                    Text(tab.rawValue).font(.system(size: 12, weight: active ? .semibold : .regular))
                        .foregroundStyle(active ? theme.accent : theme.secondary)
                }
                .frame(maxWidth: vertical ? 74 : .infinity).padding(.vertical, 3)
            }
            .buttonStyle(TapStyle()).accessibilityAddTraits(active ? .isSelected : [])
            .help("\(tab.rawValue)   ⌘\((Tab.allCases.firstIndex(of:tab) ?? 0)+1)")
        }
    }
}

struct PanelContainer: View {
    let panel: Panel
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    private var size: CGSize {
        let screen =
            store.window?.screen?.visibleFrame.size ?? NSScreen.main?.visibleFrame.size
            ?? CGSize(width: 1100, height: 780)
        let desired: (CGFloat, CGFloat)
        switch panel {
        case .login, .official: desired = (1000, 740)
        case .groups, .recordings, .history, .logs: desired = (760, 610)
        case .restore: desired = (540, 300)
        case .accounts: desired = (600, 535)
        case .updates: desired = (570, 490)
        case .keys: desired = (520, 620)
        default: desired = (560, 618)
        }
        return CGSize(width: min(desired.0, screen.width - 40), height: min(desired.1, screen.height - 84))
    }
    var body: some View {
        VStack(spacing: 16) {
            HStack {
                Text(panel.id).font(.system(size: 21, weight: .bold))
                Spacer()
                Button("完成") { store.sheet = nil }.keyboardShortcut(.cancelAction)
            }
            content.frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .padding(22).frame(width: size.width, height: size.height)
        .background(theme.background).overlay(alignment: .bottom) { Toast(value: store.toast) }
    }
    @ViewBuilder private var content: some View {
        switch panel {
        case .official(let service, let url): OfficialSearch(service: service, url: url)
        case .groups: GroupsView()
        case .login(let service): LoginView(platform: service)
        case .comments: CommentSettings()
        case .filters(let message): FiltersView(message: message)
        case .playback: PlaybackSettings()
        case .details: DetailsView()
        case .accounts: AccountList()
        case .history: HistoryView()
        case .recordings: RecordingsView()
        case .updates: UpdateView()
        case .logs: DiagnosticsView()
        case .keys: KeysView()
        case .restore(let backup): RestoreView(backup: backup)
        }
    }
}

struct KeysView: View {
    @Environment(\.palette) private var theme
    static let rows = [
        ("⌘ 1 / 2 / 3 / 4", "发现、关注、分区、我的"), ("⌘ K / ⌘ L", "搜索或粘贴直播间链接"),
        ("⌘ R", "刷新当前页面或重连"), ("⌘ ,", "偏好设置"), ("⌘ /", "键盘快捷键"),
        ("Esc", "关闭面板、退出全屏或返回"), ("空格", "播放或停止"), ("F / 双击", "切换全屏"),
        ("M", "静音或恢复"), ("↑ / ↓", "调节音量"), ("D", "显示或隐藏弹幕"),
        ("C", "显示或隐藏聊天"), ("R", "开始或停止录像"), ("A", "只听声音或恢复画面"),
        ("P", "画中画"), ("L", "锁定或解锁操作"), ("⌘ I", "播放详情"), ("⌘ D", "关注或取消关注"),
        ("+ / − / 0", "放大、缩小、还原"), ("双指缩放 / 拖动", "缩放或平移画面"), ("⌥ 滚动", "缩放画面"),
    ]
    var body: some View {
        ScrollView {
            VStack(spacing: 7) {
                ForEach(Self.rows, id: \.0) { key, title in
                    HStack {
                        Text(title)
                        Spacer()
                        Text(key).font(.system(size: 13, weight: .semibold, design: .rounded))
                            .padding(.horizontal, 12).padding(.vertical, 6)
                            .background(theme.inset, in: RoundedRectangle(cornerRadius: 7))
                    }
                    .padding(.horizontal, 10)
                }
            }
        }
    }
}
