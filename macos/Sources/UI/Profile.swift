import SwiftUI

struct GroupCard<Content: View>: View {
    let title: String
    @ViewBuilder let content: () -> Content
    @Environment(\.palette) private var theme
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            if !title.isEmpty { SectionHeading(title: title).padding(.leading, 3) }
            VStack(alignment: .leading, spacing: 0) { content() }
                .padding(.horizontal, 18).padding(.vertical, 6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(theme.surface, in: RoundedRectangle(cornerRadius: 18))
                .overlay { RoundedRectangle(cornerRadius: 18).strokeBorder(theme.line) }
        }
    }
}
struct Setting<Control: View>: View {
    let symbol: String
    let title: String
    var detail = ""
    @ViewBuilder var control: () -> Control
    @Environment(\.palette) private var theme
    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: symbol).foregroundStyle(theme.accent).font(.system(size: 16)).frame(width: 24)
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.system(size: 14, weight: .medium))
                if !detail.isEmpty {
                    Text(detail).font(.callout).foregroundStyle(theme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: 6)
            control().labelsHidden().toggleStyle(.switch).controlSize(.small)
        }
        .frame(minHeight: 30).padding(.vertical, 9)
    }
}
struct SettingLink: View {
    let symbol: String
    let title: String
    var detail = ""
    var value = ""
    var action: () -> Void
    var body: some View {
        Button(action: action) {
            Setting(symbol: symbol, title: title, detail: detail) {
                if !value.isEmpty { Text(value).foregroundStyle(.secondary) }
                Image(systemName: "chevron.forward").font(.caption).foregroundStyle(.secondary)
            }
        }
        .buttonStyle(TapStyle())
    }
}
struct ProfileView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var count = 0
    @LocalState private var logSize = 0
    var body: some View {
        @Bindable var store = store
        let settings = $store.library.settings
        VStack(spacing: 12) {
            Header(title: "我的") {
                Button("键盘快捷键", systemImage: "keyboard") { store.sheet = .keys }
                    .buttonStyle(.plain).foregroundStyle(theme.secondary)
            }
            ScrollView {
                VStack(spacing: 22) {
                    GroupCard(title: "") {
                        HStack(spacing: 14) {
                            BrandMark(size: 47)
                            VStack(alignment: .leading, spacing: 6) {
                                Text("流光直播").font(.system(size: 20, weight: .bold))
                                Text("PureStream  ·  Apple Silicon").font(.callout)
                                    .foregroundStyle(theme.secondary)
                            }
                            Spacer()
                            Button("项目主页", systemImage: "arrow.up.right") { NSWorkspace.shared.open(About.homepage) }
                        }
                        .padding(.top, 9).padding(.bottom, 16)
                        HStack(spacing: 8) {
                            ProfileAction(
                                symbol: "play.rectangle.on.rectangle.fill", title: "直播录像", detail: "\(count) 个"
                            ) {
                                store.sheet = .recordings
                            }
                            ProfileAction(
                                symbol: "clock.arrow.circlepath", title: "观看历史",
                                detail: "\(store.library.history.count) 条"
                            ) {
                                store.sheet = .history
                            }
                            ProfileAction(
                                symbol: "arrow.down.square", title: "版本更新",
                                detail: store.updater.available?.tag ?? About.version
                            ) {
                                store.sheet = .updates
                            }
                            ProfileAction(
                                symbol: "ladybug.fill", title: "运行日志",
                                detail: logSize == 0
                                    ? "0 KB"
                                    : ByteCountFormatter.string(fromByteCount: Int64(logSize), countStyle: .file)
                            ) {
                                store.sheet = .logs
                            }
                        }
                        .padding(.bottom, 10)
                    }
                    AccountList()
                    GroupCard(title: "外观") {
                        Setting(symbol: "circle.lefthalf.filled", title: "主题模式") {
                            Picker("主题", selection: settings.theme) {
                                ForEach(Appearance.allCases, id: \.self) { value in Text(value.title).tag(value) }
                            }
                            .frame(width: 155)
                        }
                        Divider()
                        Setting(symbol: "paintpalette", title: "跟随系统动态配色", detail: "使用 Mac 的强调色") {
                            Toggle("动态配色", isOn: settings.dynamic)
                        }
                    }
                    GroupCard(title: "播放与显示") {
                        Setting(symbol: "cpu", title: "默认解码方式", detail: "兼容模式用于 FLV，HLS 由系统解码") {
                            Picker("解码", selection: settings.software) {
                                Text("硬解优先").tag(false); Text("软解优先").tag(true)
                            }
                            .frame(width: 155)
                        }
                        Divider()
                        Setting(symbol: "sparkles.tv", title: "默认画质") {
                            Picker("画质", selection: settings.quality) {
                                ForEach(Settings.qualities.indices, id: \.self) { i in
                                    Text(Settings.qualities[i]).tag(i)
                                }
                            }
                            .frame(width: 155)
                        }
                        Divider()
                        Setting(symbol: "square.grid.2x2", title: "分区默认平台") {
                            Picker("平台", selection: settings.defaultPlatform) {
                                ForEach(Service.allCases) { p in Text(p.title).tag(p) }
                            }
                            .frame(width: 155)
                        }
                        Divider()
                        Setting(
                            symbol: "gauge.with.dots.needle.67percent", title: "自适应高刷新率", detail: "滚动弹幕优先流畅，静止时按需刷新"
                        ) {
                            Toggle("自适应高刷新率", isOn: settings.highRefresh)
                        }
                        Divider()
                        Setting(symbol: "arrow.clockwise", title: "卡顿时自动刷新") { Toggle("自动刷新", isOn: settings.recover) }
                        Divider()
                        Setting(symbol: "headphones", title: "后台播放", detail: "窗口被遮挡时保留声音，按需暂停视频解码") {
                            Toggle("后台播放", isOn: settings.background)
                        }
                        Divider()
                        Setting(symbol: "pip.enter", title: "最小化时自动进入画中画") { Toggle("画中画", isOn: settings.autoPiP) }
                        Divider()
                        Setting(symbol: "heart", title: "关注列表刷新间隔") {
                            Picker("刷新间隔", selection: settings.refreshInterval) {
                                ForEach(
                                    ([0, 15, 30, 60, 120, 300, 600] + [store.library.settings.refreshInterval]).unique()
                                        .sorted(), id: \.self
                                ) { value in
                                    Text(value == 0 ? "手动刷新" : "\(value) 秒").tag(value)
                                }
                            }
                            .frame(width: 155)
                        }
                        Divider()
                        SettingLink(symbol: "captions.bubble", title: "弹幕设置") { store.sheet = .comments }
                        Divider()
                        SettingLink(symbol: "text.badge.xmark", title: "弹幕屏蔽") { store.sheet = .filters(nil) }
                    }
                    GroupCard(title: "数据备份") {
                        SettingLink(
                            symbol: "square.and.arrow.up", title: "导出备份", detail: "包含偏好、关注、分组、收藏分区和历史，不包含账号凭证",
                            action: store.exportBackup)
                        Divider()
                        SettingLink(
                            symbol: "square.and.arrow.down", title: "恢复备份", detail: "支持手机端 JSON，可先预览再合并或覆盖",
                            action: store.importBackup)
                    }
                    GroupCard(title: "缓存") {
                        SettingLink(symbol: "trash", title: "释放内存缓存") {
                            store.trim(); store.notify("已释放图片和列表缓存")
                        }
                    }
                    Text("流光直播 · PureStream").font(.callout).foregroundStyle(theme.secondary).padding(.vertical, 6)
                }
                .frame(maxWidth: 820).padding(.horizontal, 1).padding(.bottom, 16).frame(maxWidth: .infinity)
            }
        }
        .task(id: store.sheet?.id) {
            if store.sheet == nil && !store.testing {
                count = await Recording.list().count
                logSize = await RunLog.shared.bytes()
            }
        }
    }
}

private struct ProfileAction: View {
    let symbol: String
    let title: String
    let detail: String
    var action: () -> Void
    @Environment(\.palette) private var theme
    @LocalState private var hovered = false
    var body: some View {
        Button(action: action) {
            VStack(spacing: 7) {
                Image(systemName: symbol).font(.system(size: 17, weight: .medium)).foregroundStyle(theme.accent)
                    .frame(height: 21)
                Text(title).font(.system(size: 14, weight: .semibold))
                Text(detail).font(.callout).foregroundStyle(theme.secondary)
            }
            .lineLimit(1).frame(maxWidth: .infinity).padding(.vertical, 12)
            .background(hovered ? theme.selected : theme.inset.opacity(0.76), in: RoundedRectangle(cornerRadius: 14))
        }
        .buttonStyle(TapStyle()).onHover { hovered = $0 }
    }
}

private struct AccountList: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var removing: Service?
    var body: some View {
        GroupCard(title: "") {
            Setting(symbol: "person.crop.circle.fill", title: "平台账号", detail: "部分原画需登录") {
                Button(store.accounts.busy ? "正在检查" : "检查状态", systemImage: "arrow.clockwise") {
                    Task { await store.accounts.refresh() }
                }
                .disabled(store.accounts.busy)
            }
            ForEach(Service.allCases.filter(\.supportsLogin)) { service in
                Divider()
                HStack(spacing: 12) {
                    ServiceDot(service: service, diameter: 10).frame(width: 24)
                    Text(service.title).font(.system(size: 14, weight: .medium))
                    let signedIn = store.accounts.active.contains(service)
                    if signedIn {
                        Text(store.accounts.expired.contains(service) ? "登录已过期" : "已保存登录信息")
                            .font(.callout).foregroundStyle(theme.secondary)
                    }
                    Spacer(minLength: 4)
                    if signedIn { Button("退出登录") { removing = service } }
                    Button {
                        store.sheet = .login(service)
                    } label: {
                        Label(signedIn ? "重新登录" : "登录", systemImage: "rectangle.portrait.and.arrow.right")
                            .foregroundStyle(theme.accentText).padding(.horizontal, 14).frame(height: 28)
                            .background(theme.selected, in: Capsule())
                    }
                    .buttonStyle(TapStyle())
                }
                .padding(.vertical, 9)
            }
            Divider()
            Text("Twitch 和 Kick 无需登录。各平台单独存储，退出登录会清除本机该平台的登录数据。")
                .font(.callout).foregroundStyle(theme.secondary).padding(.vertical, 10)
        }
        .confirmationDialog(
            "退出\(removing?.short ?? "")登录？",
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing
        ) { p in
            Button("退出登录", role: .destructive) {
                Task {
                    await store.accounts.logout(p); store.notify("已退出\(p.short)登录")
                }
            }
        }
    }
}

struct HistoryView: View {
    @Environment(Store.self) private var store
    @LocalState private var clearing = false
    var body: some View {
        VStack {
            if store.library.history.isEmpty {
                Placeholder(symbol: "clock.arrow.circlepath", title: "还没有观看记录")
            } else {
                HStack {
                    Text("最近观看的 \(store.library.history.count) 个直播间").foregroundStyle(.secondary)
                    Spacer()
                    Button("清空记录", systemImage: "trash") { clearing = true }
                }
                ScrollView {
                    LazyVStack(spacing: 9) {
                        ForEach(store.library.history) { room in
                            HStack {
                                RoomCard(room: room, compact: true)
                                Glyph("xmark", "移除记录", size: 13) {
                                    store.library.history.removeAll { $0.id == room.id }
                                }
                            }
                        }
                    }
                }
            }
        }
        .confirmationDialog("清空观看历史？", isPresented: $clearing) {
            Button("清空", role: .destructive) { store.library.history.removeAll() }
        }
    }
}
struct RestoreView: View {
    let backup: Backup
    @Environment(Store.self) private var store
    @LocalState private var overwrite = false
    @LocalState private var issue = ""
    @LocalState private var busy = false
    private func restore(_ merge: Bool) {
        busy = true
        Task {
            defer { busy = false }
            do { try await store.restore(backup, merge: merge) } catch { issue = error.localizedDescription }
        }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(backup.summary).font(.headline).lineSpacing(6)
            Text("合并会保留本机偏好并去重。覆盖会替换备份中列出的项目。两种方式都保留当前账号。")
                .lineSpacing(4).foregroundStyle(.secondary)
            if backup.has("preferences") {
                Text("备份中的更新源为 \(backup.data.settings.owner)/\(backup.data.settings.repo)").textSelection(.enabled)
            }
            if !issue.isEmpty { Text(issue).foregroundStyle(.orange) }
            HStack {
                Button("覆盖恢复", role: .destructive) { overwrite = true }
                Spacer()
                Button("合并到本机") { restore(true) }.buttonStyle(.borderedProminent)
            }
            .controlSize(.large).disabled(busy)
        }
        .confirmationDialog("确认覆盖对应资料？", isPresented: $overwrite) {
            Button("覆盖恢复", role: .destructive) { restore(false) }
        }
    }
}
struct UpdateView: View {
    @Environment(Store.self) private var store
    @LocalState private var token = ""
    @LocalState private var advanced = false
    var body: some View {
        @Bindable var store = store
        let updater = store.updater
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 12) {
                BrandMark(size: 46)
                VStack(alignment: .leading, spacing: 5) {
                    Text("流光直播 \(About.version)").font(.headline)
                    Text(updater.message.or("macOS · Apple Silicon")).foregroundStyle(.secondary)
                }
                Spacer()
                if updater.busy { ProgressView().controlSize(.small) }
                Button("检查更新") { Task { await updater.check(store.library.settings, token: token) } }
                    .controlSize(.large).disabled(updater.busy)
            }
            Toggle("启动时自动检查更新", isOn: $store.library.settings.autoUpdate)
            DisclosureGroup("GitHub 软件源", isExpanded: $advanced) {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        TextField("所有者", text: $store.library.settings.owner)
                        Text("/")
                        TextField("仓库", text: $store.library.settings.repo)
                    }
                    SecureField("私有仓库只读令牌（可选，仅本次检查使用）", text: $token)
                    Button("恢复默认软件源") {
                        store.library.settings.owner = Settings().owner
                        store.library.settings.repo = Settings().repo
                        token = ""
                    }
                }
                .textFieldStyle(.roundedBorder).padding(.vertical, 6).disabled(updater.busy)
            }
            if let update = updater.available {
                Divider()
                Text(update.title).font(.title3.bold())
                ScrollView {
                    Text(verbatim: update.body).frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled)
                        .lineSpacing(4)
                }
                HStack {
                    Link("在 GitHub 查看", destination: update.web)
                    Spacer()
                    Button("下载 \(ByteCountFormatter.string(fromByteCount:Int64(update.size),countStyle:.file))") {
                        updater.download(store.library.settings)
                    }
                    .buttonStyle(.borderedProminent).disabled(updater.busy)
                }
            } else {
                Spacer()
            }
        }
        .onChange(of: store.library.settings.owner + "/" + store.library.settings.repo) { _, _ in token = "" }
    }
}
