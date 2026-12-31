import SwiftUI

struct ControlBar: View {
    let player: Player
    @Environment(Store.self) private var store
    var body: some View {
        GeometryReader { space in
            let wide = space.size.width > 730
            HStack(spacing: wide ? 8 : 3) {
                Glyph(
                    player.active ? "pause.fill" : "play.fill", player.active ? "停止   空格" : "播放   空格", size: 17,
                    action: player.toggle)
                Glyph("arrow.clockwise", "刷新重连   ⌘R", size: 15, action: player.reload).disabled(player.recording)
                Glyph(
                    player.muted || player.volume == 0 ? "speaker.slash.fill" : "speaker.wave.2.fill", "静音   M",
                    size: 15
                ) {
                    player.muted.toggle()
                }
                if wide {
                    Slider(
                        value: Binding(
                            get: { player.muted ? 0 : player.volume },
                            set: {
                                player.volume = $0; player.muted = false
                            }),
                        in: 0...1
                    )
                    .frame(width: 83).controlSize(.small).tint(.white)
                }
                if space.size.width > 555 {
                    Glyph(
                        player.recording ? "stop.circle.fill" : "record.circle",
                        player.recording ? "停止录像   R" : "录像   R", size: 17,
                        action: player.toggleRecording
                    )
                    .foregroundStyle(player.recording ? .red : .white)
                    .disabled(player.saving)
                }
                Spacer(minLength: 0)
                if space.size.width >= 490 {
                    Button {
                        store.library.settings.comments.enabled.toggle()
                    } label: {
                        Text("弹").font(.system(size: 13, weight: .bold))
                            .frame(width: 26, height: 23)
                            .foregroundStyle(store.library.settings.comments.enabled ? .black : .white)
                            .background(
                                store.library.settings.comments.enabled ? Color.white : .clear,
                                in: RoundedRectangle(cornerRadius: 5)
                            )
                            .overlay { RoundedRectangle(cornerRadius: 5).stroke(.white, lineWidth: 1.2) }
                    }
                    .buttonStyle(TapStyle()).help("显示或隐藏弹幕   D").padding(.horizontal, 5)
                }
                if wide { Glyph("slider.horizontal.3", "弹幕设置") { store.sheet = .comments } }
                if space.size.width >= 450 {
                    Menu {
                        if player.qualities.isEmpty { Text("暂无其他画质") }
                        ForEach(player.qualities, id: \.self) { q in
                            Button(q, systemImage: player.selected?.quality == q ? "checkmark" : "rectangle") {
                                player.chooseQuality(q)
                            }
                        }
                        if let p = player.room?.platform, p.supportsLogin {
                            Divider()
                            Button("平台登录") { store.sheet = .login(p) }
                        }
                    } label: {
                        Text(player.selected?.quality ?? "画质").lineLimit(1).padding(.horizontal, 5)
                    }
                    .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
                    .disabled(player.recording || player.listening)
                }
                if space.size.width >= 625 { menuLines }
                Menu {
                    Button(
                        player.recording ? "停止并保存录像" : "开始录像", systemImage: "record.circle",
                        action: player.toggleRecording)
                    Button(player.listening ? "恢复画面" : "只听声音", systemImage: "headphones") {
                        player.listen(!player.listening)
                    }
                    if space.size.width < 625 { menuLines }
                    Button("弹幕设置", systemImage: "slider.horizontal.3") { store.sheet = .comments }
                    Button("弹幕屏蔽", systemImage: "text.badge.xmark") { store.sheet = .filters(nil) }
                    Button("播放设置", systemImage: "gearshape") { store.sheet = .playback }
                    Button("播放详情", systemImage: "info.circle") { store.sheet = .details }
                    Divider()
                    Button("键盘快捷键", systemImage: "keyboard") { store.sheet = .keys }
                } label: {
                    Image(systemName: "gearshape").font(.system(size: 16)).frame(width: 32, height: 33)
                }
                .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize().help("更多播放设置")
                Glyph(
                    player.theater ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right",
                    player.theater ? "退出全屏   F" : "全屏播放   F", action: store.toggleTheater)
            }
            .frame(maxHeight: .infinity).padding(.horizontal, 12).padding(.top, 16)
        }
        .frame(height: 72)
        .background(LinearGradient(colors: [.clear, .black.opacity(0.82)], startPoint: .top, endPoint: .bottom))
    }
    private var menuLines: some View {
        Menu {
            ForEach(Array(player.lines.enumerated()), id: \.element.id) { index, line in
                Button(
                    "\(index+1) · \(line.displayLine)", systemImage: player.selected == line ? "checkmark" : "network"
                ) {
                    player.select(line)
                }
            }
        } label: {
            let index = player.lines.firstIndex(where: { $0 == player.selected }) ?? 0
            Text("线路 \(index+1)").padding(.horizontal, 5)
        }
        .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
        .disabled(player.recording || player.lines.count < 2)
    }
}

struct ChatPanel: View {
    let feed: ChatFeed
    var compact = false
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var info = false
    @LocalState private var atEnd = true
    @LocalState private var jump = 0
    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Chip("聊天", active: !info) { info = false }
                Chip("简介", active: info) { info = true }
                Spacer()
                if compact && !feed.messages.isEmpty { status }
                Glyph("text.badge.xmark", "弹幕屏蔽", size: 15) { store.sheet = .filters(nil) }
            }
            .padding(.horizontal, 14).frame(height: compact ? 42 : 60)
            Divider()
            if info, let room = store.player.room {
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        Text(room.name).font(.title3.bold())
                        Text(room.subtitle).font(.headline)
                        Text(room.introduction.or("暂无简介")).lineSpacing(5).textSelection(.enabled)
                        Text("房间 #" + room.roomId).foregroundStyle(.secondary)
                        if let url = room.address.https { Link("官方直播间", destination: url) }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading).padding(16)
                }
            } else {
                ZStack(alignment: .bottom) {
                    ChatText(
                        rows: feed.messages, theme: theme, scroll: jump, onPosition: { atEnd = $0 },
                        onMenu: { store.sheet = .filters($0) })
                    if feed.messages.isEmpty {
                        let layout =
                            compact ? AnyLayout(HStackLayout(spacing: 8)) : AnyLayout(VStackLayout(spacing: 10))
                        layout {
                            Text(feed.status.or("正在接入实时弹幕…")).font(.callout).multilineTextAlignment(.center)
                                .foregroundStyle(theme.secondary)
                            if (feed.status.contains("暂") || feed.status.contains("重试")), let room = store.player.room {
                                if room.platform.supportsLogin {
                                    Button("平台登录") { store.sheet = .login(room.platform) }
                                }
                                if let url = room.address.https { Link("官方直播间", destination: url) }
                            }
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity).padding(compact ? 8 : 16)
                    }
                    if !atEnd { Button("回到底部", systemImage: "arrow.down") { jump += 1 }.padding(.bottom, 9) }
                }
                if !compact {
                    HStack {
                        status; Spacer()
                    }
                    .padding(.horizontal, 14).frame(height: 34).background(theme.rail)
                }
            }
        }
        .disabled(store.player.locked)
    }
    private var status: some View {
        HStack(spacing: 7) {
            Circle().fill(feed.status.contains("已连接") ? Color.green : .secondary).frame(width: 6, height: 6)
            Text(feed.status.or("暂无实时弹幕")).font(.caption).lineLimit(1).foregroundStyle(theme.secondary)
        }
    }
}

struct ChatText: NSViewRepresentable {
    let rows: [Message]
    let theme: Palette
    let scroll: Int
    let onPosition: (Bool) -> Void
    let onMenu: (Message) -> Void
    func makeNSView(context: Context) -> Transcript { Transcript() }
    func updateNSView(_ view: Transcript, context: Context) {
        view.onPosition = onPosition
        view.onMenu = onMenu
        view.sync(rows, palette: theme, scroll: scroll)
    }
}

/// A bounded native text layout. Append only the changed suffix. Preserve the
/// reading position when old lines roll off while the user is scrolling up.
@MainActor final class Transcript: NSScrollView {
    private let field = MessageField()
    private var items = [(message: Message, length: Int)]()
    private var dark: Bool?
    private var pinned = true
    private var scrolling = false
    private var previous = -1
    private var style = NSMutableParagraphStyle()
    var onPosition: ((Bool) -> Void)?
    var onMenu: ((Message) -> Void)?
    init() {
        super.init(frame: .zero)
        drawsBackground = false
        hasVerticalScroller = true
        autohidesScrollers = true
        field.isEditable = false
        field.isSelectable = true
        field.isRichText = true
        field.drawsBackground = false
        field.isHorizontallyResizable = false
        field.isVerticallyResizable = true
        field.textContainer?.widthTracksTextView = true
        field.textContainer?.containerSize = CGSize(width: 1, height: CGFloat.greatestFiniteMagnitude)
        field.textContainerInset = CGSize(width: 10, height: 11)
        field.autoresizingMask = [.width]
        field.minSize = .zero
        field.maxSize = NSSize(width: CGFloat.greatestFiniteMagnitude, height: CGFloat.greatestFiniteMagnitude)
        documentView = field
        style.paragraphSpacing = 8
        style.lineSpacing = 3
        style.lineBreakMode = .byCharWrapping
        field.lookup = { [weak self] position in
            guard let self else { return nil }
            var offset = position
            for row in self.items {
                if offset < row.length { return (row.message, self.onMenu) }
                offset -= row.length
            }
            return nil
        }
        contentView.postsBoundsChangedNotifications = true
        NotificationCenter.default.addObserver(
            self, selector: #selector(scrolled), name: NSView.boundsDidChangeNotification, object: contentView)
    }
    required init?(coder: NSCoder) { nil }
    @objc private func scrolled() {
        if scrolling { return }
        let value = field.bounds.height - contentView.bounds.maxY < 38
        if value != pinned {
            pinned = value
            DispatchQueue.main.async { [weak self] in self?.onPosition?(value) }
        }
    }
    private func bottom() {
        field.scrollToEndOfDocument(nil)
        if !pinned {
            pinned = true
            DispatchQueue.main.async { [weak self] in self?.onPosition?(true) }
        }
    }
    func sync(_ rows: [Message], palette: Palette, scroll: Int) {
        guard let storage = field.textStorage else { return }
        if items.last?.message.id == rows.last?.id && items.first?.message.id == rows.first?.id
            && items.count == rows.count && dark == palette.dark
        {
            if previous != scroll { previous = scroll; bottom() }
            return
        }
        scrolling = true
        defer { scrolling = false }
        let wasPinned = pinned || previous != scroll
        previous = scroll
        let oldHeight = field.bounds.height
        let origin = contentView.bounds.origin
        let trim =
            dark == palette.dark ? items.firstIndex { $0.message.id == rows.first?.id } ?? items.count : items.count
        dark = palette.dark
        let keep = items.count - trim
        let contiguous = keep <= rows.count && zip(items.suffix(keep), rows).allSatisfy { $0.0.message.id == $0.1.id }
        let remove = contiguous ? trim : items.count
        if remove > 0 {
            let length = items.prefix(remove).reduce(0) { $0 + $1.length }
            items.removeFirst(remove)
            storage.deleteCharacters(in: NSRange(location: 0, length: length))
            if !wasPinned {
                field.layoutManager?.ensureLayout(for: field.textContainer!)
                contentView.scroll(to: CGPoint(x: 0, y: max(0, origin.y + field.bounds.height - oldHeight)))
            }
        }
        storage.beginEditing()
        let font = NSFont.systemFont(ofSize: 13)
        let name = NSFont.systemFont(ofSize: 13, weight: .semibold)
        let muted = NSColor(palette.secondary)
        let accent = NSColor(palette.accent)
        for row in rows.dropFirst(items.count) {
            let special = row.kind == .highlight
            let label = (special ? "醒目留言 · " : "") + (row.name.isEmpty ? "" : row.name + "  ")
            let line = NSMutableAttributedString(
                string: label,
                attributes: [
                    .font: name, .foregroundColor: special ? NSColor.systemOrange : accent, .paragraphStyle: style,
                ])
            line.append(
                NSAttributedString(
                    string: row.text + "\n",
                    attributes: [
                        .font: font, .foregroundColor: row.kind == .system ? muted : NSColor.labelColor,
                        .paragraphStyle: style,
                    ]))
            storage.append(line)
            items.append((row, line.length))
        }
        storage.endEditing()
        if wasPinned { bottom() }
    }
}
@MainActor private final class MessageField: NSTextView {
    var lookup: ((Int) -> (Message, ((Message) -> Void)?)?)?
    private var chosen: Message?
    private var filter: ((Message) -> Void)?
    override func menu(for event: NSEvent) -> NSMenu? {
        let pos = characterIndexForInsertion(at: convert(event.locationInWindow, from: nil))
        guard let (item, callback) = lookup?(pos) else { return super.menu(for: event) }
        chosen = item
        filter = callback
        let menu = NSMenu()
        menu.addItem(withTitle: "复制弹幕", action: #selector(copyLine), keyEquivalent: "").target = self
        menu.addItem(withTitle: "屏蔽昵称或关键词", action: #selector(blockLine), keyEquivalent: "").target = self
        return menu
    }
    @objc private func copyLine() {
        guard let chosen else { return }
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(chosen.text, forType: .string)
    }
    @objc private func blockLine() { if let chosen { filter?(chosen) } }
}
