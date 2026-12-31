import SwiftUI

struct PlaybackSettings: View {
    @Environment(Store.self) private var store
    @LocalState private var minutes = 30
    var body: some View {
        @Bindable var store = store
        @Bindable var player = store.player
        ScrollView {
            VStack(spacing: 20) {
                GroupCard(title: "播放") {
                    Setting(
                        symbol: "headphones", title: "只听声音",
                        detail: player.recording
                            ? "仍接收视频流，不影响当前录像" : (player.audioTrack != nil ? "使用独立音频流，节省流量" : "保留原线路并暂停视频解码")
                    ) {
                        Toggle("只听声音", isOn: Binding(get: { player.listening }, set: player.listen))
                    }
                    Divider()
                    Setting(symbol: "speaker.wave.2", title: "音量") {
                        Slider(value: $player.volume, in: 0...1).frame(width: 185)
                        Button(player.muted ? "取消静音" : "静音") { player.muted.toggle() }
                    }
                    Divider()
                    Setting(symbol: "play.circle", title: "后台播放") {
                        Toggle("后台播放", isOn: $store.library.settings.background)
                    }
                    Divider()
                    Setting(symbol: "aspectratio", title: "画面比例") {
                        Picker("画面比例", selection: $player.aspect) {
                            ForEach(Aspect.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                        }
                        .frame(width: 140)
                    }
                    Divider()
                    Setting(symbol: "plus.magnifyingglass", title: "画面缩放", detail: "双指缩放，拖动画面，双击还原") {
                        Slider(
                            value: Binding(get: { Double(player.zoom) }, set: { player.setZoom($0) }), in: 1...4,
                            step: 0.1
                        )
                        .frame(width: 140)
                        Button(String(format: "%.1f×", player.zoom), action: player.resetZoom)
                    }
                    Divider()
                    Setting(
                        symbol: "cpu", title: "解码方式", detail: player.selected?.format == .flv ? "切换后将重连" : "HLS 由系统自动管理"
                    ) {
                        Picker("解码方式", selection: $store.library.settings.software) {
                            Text("硬解优先").tag(false)
                            Text("软解优先").tag(true)
                        }
                        .frame(width: 140).disabled(player.recording || player.selected?.format != .flv)
                    }
                }
                GroupCard(title: "定时关闭") {
                    HStack {
                        ForEach([15, 30, 60, 90], id: \.self) { m in
                            Button("\(m) 分钟") { player.setSleep(m) }
                        }
                        Spacer()
                        Button("取消定时") { player.setSleep(nil) }.disabled(player.sleepDeadline == nil)
                    }
                    .padding(.vertical, 12)
                    Divider()
                    HStack {
                        Stepper("自定义 \(minutes) 分钟", value: $minutes, in: 1...720)
                        Button("开始计时") { player.setSleep(minutes) }
                        Spacer()
                        if let deadline = player.sleepDeadline {
                            TimelineView(.periodic(from: Date(), by: 1)) { t in
                                Text("剩余 " + max(0, Int(deadline.timeIntervalSince(t.date))).duration).monospacedDigit()
                            }
                        } else {
                            Text("未开启").foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 12)
                }
                Text("定时结束时停止播放并保存当前录像。").font(.callout).foregroundStyle(.secondary)
            }
            .padding(1)
        }
    }
}

struct CommentSettings: View {
    @Environment(Store.self) private var store
    func control(
        _ symbol: String, _ title: String, _ binding: Binding<Double>, _ range: ClosedRange<Double>, _ step: Double,
        _ value: String
    ) -> some View {
        Setting(symbol: symbol, title: title) {
            Slider(value: binding, in: range, step: step).frame(width: 180)
            Text(value).monospacedDigit().frame(width: 60, alignment: .trailing).foregroundStyle(.secondary)
        }
    }
    var body: some View {
        @Bindable var store = store
        let options = $store.library.settings.comments
        let value = store.library.settings.comments
        ScrollView {
            VStack(spacing: 16) {
                GroupCard(title: "") {
                    Setting(symbol: "captions.bubble", title: "显示弹幕") { Toggle("显示弹幕", isOn: options.enabled) }
                    Divider()
                    control(
                        "rectangle.tophalf.inset.filled", "显示区域", options.area, 0.25...1, 0.25,
                        String(format: "%.0f%%", value.area * 100))
                    control(
                        "circle.lefthalf.filled", "不透明度", options.opacity, 0.1...1, 0.05,
                        String(format: "%.0f%%", value.opacity * 100))
                    control("textformat.size", "字号", options.size, 10...48, 1, "\(Int(value.size)) pt")
                    control("hare", "滚动速度", options.speed, 0.25...3, 0.05, String(format: "%.2f×", value.speed))
                    control("character", "描边", options.stroke, 0...4, 0.1, String(format: "%.1f pt", value.stroke))
                    control(
                        "square.stack.3d.up", "同屏上限",
                        Binding(get: { Double(value.limit) }, set: { options.limit.wrappedValue = Int($0) }), 1...200,
                        1, "\(value.limit) 条")
                }
                GroupCard(title: "显示类型") {
                    HStack(spacing: 24) {
                        Toggle("滚动", isOn: options.scroll)
                        Toggle("顶部固定", isOn: options.top)
                        Toggle("底部固定", isOn: options.bottom)
                    }
                    .padding(.vertical, 14)
                }
                HStack {
                    Button("恢复默认设置") { store.library.settings.comments = Comments() }
                    Spacer()
                    Button("弹幕屏蔽") { store.sheet = .filters(nil) }
                }
            }
            .padding(1)
        }
    }
}
struct FiltersView: View {
    let message: Message?
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var names = false
    @LocalState private var draft = ""
    @LocalState private var scope: Service?
    @LocalState private var error = ""
    private func insert() {
        let current = store.library.settings.filters
        var next = current
        do {
            let rule = names ? Filters(nicknames: [Mute(name: draft, platform: scope)]) : Filters(keywords: [draft])
            try next.merge(rule)
            next.enabled = current.enabled
            guard next != current else { error = "这条规则已经存在"; return }
            store.library.settings.filters = next
            draft = ""
            error = ""
        } catch { self.error = error.localizedDescription }
    }
    var body: some View {
        @Bindable var store = store
        let fields = $store.library.settings.filters
        let rules = store.library.settings.filters
        VStack(alignment: .leading, spacing: 13) {
            if let message {
                HStack {
                    Text(message.name + "  " + message.text).lineLimit(2).textSelection(.enabled)
                    Spacer()
                    Button("复制弹幕") { store.copy(message.text) }
                }
            }
            GroupCard(title: "") {
                Setting(symbol: "text.badge.xmark", title: "启用屏蔽", detail: "同时过滤画面和聊天列表，关闭后保留规则") {
                    Toggle("启用屏蔽", isOn: fields.enabled)
                }
                HStack(spacing: 20) {
                    Toggle("隐藏系统弹幕", isOn: fields.hideSystem)
                    Toggle("隐藏醒目留言", isOn: fields.hideSuperChat)
                }
                .padding(.vertical, 10)
            }
            Picker("类型", selection: $names) {
                Text("关键词 \(rules.keywords.count)").tag(false)
                Text("昵称 \(rules.nicknames.count)").tag(true)
            }
            .pickerStyle(.segmented).labelsHidden()
            HStack {
                if names {
                    Picker("生效平台", selection: $scope) {
                        Text("所有平台").tag(Service?.none)
                        ForEach(Service.allCases) { p in Text(p.short).tag(Optional(p)) }
                    }
                    .labelsHidden().frame(width: 106)
                }
                TextField(names ? "昵称" : "关键词", text: $draft).textFieldStyle(.roundedBorder).onSubmit(insert)
                Button("添加", systemImage: "plus", action: insert).disabled(draft.trimmed.isEmpty)
            }
            .controlSize(.large)
            Text(error.or(names ? "按完整显示名匹配，重名也会被屏蔽。" : "忽略大小写，包含关键词的弹幕将被隐藏。"))
                .foregroundStyle(error.isEmpty ? theme.secondary : .orange).font(.callout)
            ScrollView {
                LazyVStack(spacing: 6) {
                    if names {
                        ForEach(rules.nicknames, id: \.key) { mute in
                            entry(mute.name, mute.platform?.short ?? "所有平台") {
                                store.library.settings.filters.nicknames.removeAll { $0.key == mute.key }
                            }
                        }
                    } else {
                        ForEach(rules.keywords, id: \.self) { word in
                            entry(word, "") { store.library.settings.filters.keywords.removeAll { $0 == word } }
                        }
                    }
                }
            }
        }
        .onAppear {
            if let message {
                names = !message.name.isEmpty
                scope = store.player.room?.platform
                draft = names ? message.name : message.text
            }
        }
        .onChange(of: names) { _, newValue in
            draft = newValue ? (message?.name ?? "") : (message?.text ?? "")
            error = ""
        }
    }
    func entry(_ value: String, _ subtitle: String, remove: @escaping () -> Void) -> some View {
        HStack {
            Text(value).lineLimit(2)
            Spacer()
            Text(subtitle).foregroundStyle(.secondary)
            Glyph("xmark", "移除规则", size: 12, action: remove)
        }
        .padding(.leading, 14).padding(5).background(theme.surface, in: RoundedRectangle(cornerRadius: 10))
    }
}

struct DetailsView: View {
    @Environment(Store.self) private var store
    @LocalState private var frozen: PlaybackStats?
    @LocalState private var pinnedSource: Source?
    @LocalState private var reveal = false
    @LocalState private var region = ""
    @LocalState private var reference = ""
    @LocalState private var pinnedRecoveries = 0
    var body: some View {
        let player = store.player
        let snapshot = frozen ?? player.meter.snapshot
        let line = frozen == nil ? player.selected : pinnedSource
        VStack(spacing: 12) {
            HStack {
                Text(frozen == nil ? "实时信息" : "已固定快照").foregroundStyle(.secondary)
                Spacer()
                Button(frozen == nil ? "固定" : "恢复实时", systemImage: "pin") {
                    pinnedSource = line
                    pinnedRecoveries = player.recoveries
                    frozen = frozen == nil ? snapshot : nil
                }
            }
            ScrollView {
                GroupCard(title: "") {
                    datum("画质 / 线路", line?.description ?? "")
                    datum("视频规格", [snapshot.codec, snapshot.size].filter { !$0.isEmpty }.joined(separator: " · "))
                    datum("解码器", snapshot.decoder)
                    datum("音频", snapshot.audio)
                    if snapshot.firstFrame > 0 { datum("首帧耗时", String(format: "%.0f ms", snapshot.firstFrame * 1000)) }
                    if snapshot.fps > 0 { datum("送显帧率", String(format: "%.1f fps", snapshot.fps)) }
                    if let rate = snapshot.outputFPS { datum("渲染估算", String(format: "%.1f fps", rate)) }
                    datum("丢帧", "\(snapshot.dropped)")
                    datum("播放速度", String(format: "%.2f×", snapshot.rate))
                    datum(
                        "已接收", ByteCountFormatter.string(fromByteCount: Int64(snapshot.totalBytes), countStyle: .file))
                    datum("实时网速", snapshot.speed)
                    if let line, line.bitrate > 0 { datum("参考码率", "\(line.bitrate) kbps") }
                    datum("缓冲时长", String(format: "%.2f 秒", snapshot.buffer))
                    datum("线路恢复", "\(frozen == nil ? player.recoveries : pinnedRecoveries) 次")
                    datum("传输协议", line?.format.rawValue ?? "")
                    datum("CDN 主机", line?.host ?? "")
                    if !snapshot.peer.isEmpty || reference.isEmpty {
                        datum("连接 IP", snapshot.peer.or("等待系统报告"))
                    } else {
                        datum("DNS 参考地址", reference)
                    }
                    datum("IP 属地", region)
                    if reveal, let line {
                        Text(verbatim: line.url.absoluteString).font(.callout.monospaced()).textSelection(.enabled)
                            .padding(.vertical, 10)
                    }
                }
                .padding(1)
            }
            HStack {
                Text(
                    reveal
                        ? "地址可能含临时凭证，请勿分享。"
                        : reference.isEmpty ? "IP 属地为离线估算，经代理时可能显示代理地址。" : "系统尚未报告连接 IP。此处根据主机名解析，可能与实际节点不同。"
                )
                .foregroundStyle(reveal ? Color.orange : .secondary).font(.caption)
                Spacer()
                Button(reveal ? "收起地址" : "完整地址") { reveal.toggle() }
            }
        }
        .task(id: [snapshot.peer, line?.host ?? ""]) {
            let peer = snapshot.peer
            let host = line?.host ?? ""
            region = ""
            reference = ""
            let values =
                await Task.detached(priority: .utility) {
                    let ip = peer.isEmpty ? (OfflineRegion.candidate(host) ?? "") : peer
                    return (ip, ip.isEmpty ? "" : OfflineRegion.find(ip) ?? "未知")
                }
                .value
            guard !Task.isCancelled else { return }
            if peer.isEmpty { reference = values.0 }
            region = values.1
        }
    }
    private func datum(_ key: String, _ value: String) -> some View {
        HStack(alignment: .top) {
            Text(key).foregroundStyle(.secondary).frame(width: 106, alignment: .leading)
            Spacer(minLength: 8)
            Text(verbatim: value.or("—")).multilineTextAlignment(.trailing).textSelection(.enabled)
        }
        .padding(.vertical, 8)
    }
}
