import SwiftUI
import AVFoundation

/// Stable layer identity matters when entering full screen. The transform
/// affects only video; overlay coordinates and hit targets stay unscaled.
@MainActor final class VideoHost: NSView {
    let stage = DanmakuStage(frame: .zero)
    private(set) weak var display: CALayer?
    weak var player: Player?
    var touch: (() -> Void)?
    var doubleClick: (() -> Void)?
    private var tracking: NSTrackingArea?
    private var aspect = Aspect.fit
    private var factor: CGFloat = 1
    private var delta = CGSize.zero
    private var start = CGPoint.zero
    private var startDelta = CGSize.zero
    private var lastEvent = 0.0
    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        layer?.backgroundColor = NSColor.black.cgColor
        layer?.masksToBounds = true
        addSubview(stage)
    }
    required init?(coder: NSCoder) { nil }
    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let tracking { removeTrackingArea(tracking) }
        let area = NSTrackingArea(
            rect: .zero, options: [.mouseMoved, .mouseEnteredAndExited, .inVisibleRect, .activeInKeyWindow],
            owner: self, userInfo: nil)
        addTrackingArea(area)
        tracking = area
    }
    override func mouseEntered(with event: NSEvent) { touch?() }
    override func mouseMoved(with event: NSEvent) {
        if event.timestamp - lastEvent > 0.25 {
            lastEvent = event.timestamp
            touch?()
        }
    }
    override func mouseDown(with event: NSEvent) {
        touch?()
        guard let player, !player.locked else { return }
        if event.clickCount == 2 {
            if player.zoom > 1 { player.resetZoom() } else { doubleClick?() }
        }
        start = event.locationInWindow
        startDelta = player.translation
    }
    override func mouseDragged(with event: NSEvent) {
        guard let player, !player.locked, factor > 1 else { return }
        let end = event.locationInWindow
        player.translation = limit(
            CGSize(width: startDelta.width + end.x - start.x, height: startDelta.height + end.y - start.y))
    }
    override func magnify(with event: NSEvent) {
        guard let player, !player.locked else { return }
        player.setZoom(player.zoom * (1 + event.magnification))
        touch?()
    }
    override func scrollWheel(with event: NSEvent) {
        guard let player, !player.locked else { return }
        let change = event.scrollingDeltaY * (event.hasPreciseScrollingDeltas ? 0.002 : 0.035)
        if change == 0 { return }
        if event.modifierFlags.contains(.option) {
            player.setZoom(player.zoom + change)
        } else {
            player.volume = (player.volume + Double(change)).clipped(0...1)
            if player.muted { player.muted = false }
        }
        touch?()
    }
    func update(_ value: Player) {
        player = value
        value.chat.stage = stage
        let changed = value.surface !== display
        if changed {
            display?.removeFromSuperlayer()
            display = value.surface
            if let display { layer?.insertSublayer(display, at: 0) }
        }
        let newAspect = value.aspect, zoom = value.zoom, pan = value.translation
        if changed || newAspect != aspect || factor != zoom || delta != pan {
            aspect = newAspect
            factor = zoom
            delta = pan
            needsLayout = true
        }
    }
    private func limit(_ value: CGSize) -> CGSize {
        let x = bounds.width * (factor - 1) / 2, y = bounds.height * (factor - 1) / 2
        return CGSize(width: value.width.clipped(-x...x), height: value.height.clipped(-y...y))
    }
    override func layout() {
        super.layout()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        stage.frame = bounds
        guard let display else { return }
        var box = bounds
        let gravity: AVLayerVideoGravity
        switch aspect {
        case .fit: gravity = .resizeAspect
        case .cover: gravity = .resizeAspectFill
        case .fill: gravity = .resize
        case .wide, .standard:
            gravity = .resize
            box = AVMakeRect(
                aspectRatio: CGSize(width: aspect == .wide ? 16 : 4, height: aspect == .wide ? 9 : 3),
                insideRect: bounds)
        }
        (display as? AVPlayerLayer)?.videoGravity = gravity
        (display as? AVSampleBufferDisplayLayer)?.videoGravity = gravity
        let pan = limit(delta)
        display.frame = box.insetBy(dx: box.width * (1 - factor) / 2, dy: box.height * (1 - factor) / 2)
            .offsetBy(dx: pan.width, dy: pan.height)
    }
}
struct VideoSurface: NSViewRepresentable {
    let player: Player
    let touch: () -> Void
    let fullScreen: () -> Void
    func makeNSView(context: Context) -> VideoHost { VideoHost(frame: .zero) }
    func updateNSView(_ view: VideoHost, context: Context) {
        view.touch = touch
        view.doubleClick = fullScreen
        view.update(player)
    }
    static func dismantleNSView(_ view: VideoHost, coordinator: ()) {
        view.stage.reset(clearCache: true)
        view.touch = nil
        view.doubleClick = nil
    }
}

struct RoomView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    let player: Player
    var body: some View {
        GeometryReader { proxy in
            let side = proxy.size.width >= 850
            let expanded = !player.theater && player.chatVisible
            let drawer = (proxy.size.width * 0.265).clipped(278...386)
            let short = !player.theater && proxy.size.height < (side || !expanded ? 470 : 620)
            HStack(spacing: 0) {
                VStack(spacing: 0) {
                    if !player.theater, let room = player.room { RoomHeader(room: room, short: short) }
                    Cinema(player: player, short: short)
                    if !player.theater, let room = player.room {
                        RoomFooter(room: room, short: short)
                        if !side && expanded {
                            ChatPanel(feed: player.chat, compact: short)
                                .frame(height: min(232, proxy.size.height * 0.28))
                        }
                    }
                }
                if side && expanded {
                    Divider()
                    ChatPanel(feed: player.chat).frame(width: drawer).background(theme.surface)
                }
            }
            .onChange(of: expanded, initial: true) { _, _ in player.chatVisibilityChanged() }
        }
    }
}

struct RoomHeader: View {
    let room: Room
    let short: Bool
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    var body: some View {
        HStack(spacing: 10) {
            Glyph("chevron.backward", "返回   Esc", action: store.back)
            VStack(alignment: .leading, spacing: 3) {
                Text(room.subtitle).font(.system(size: 16, weight: .semibold))
                Text(
                    [room.platform.title, "房间 #" + room.roomId, room.areaName].filter { !$0.isEmpty }
                        .joined(separator: " · ")
                )
                .font(.caption).foregroundStyle(theme.secondary)
            }
            .lineLimit(1)
            Spacer(minLength: 8)
            if store.player.locked {
                Glyph("lock.fill", "点击解锁") { store.player.locked = false }
            } else {
                Glyph("info.circle", "播放详情   ⌘I") { store.sheet = .details }
                Glyph(store.player.chatVisible ? "sidebar.right" : "bubble.left.and.bubble.right", "显示或隐藏聊天   C") {
                    store.player.chatVisible.toggle()
                }
                Menu {
                    RoomActions(room: room)
                    if room.platform.supportsLogin { Button("平台登录") { store.sheet = .login(room.platform) } }
                    Button("键盘快捷键") { store.sheet = .keys }
                } label: {
                    Image(systemName: "ellipsis.circle").font(.title3).frame(width: 30, height: 34)
                }
                .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
            }
        }
        .padding(.horizontal, 14).frame(height: short ? 48 : 62)
    }
}
struct RoomFooter: View {
    let room: Room
    let short: Bool
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    var body: some View {
        HStack(spacing: 12) {
            Artwork(room.streamerAvatar, pixels: 100, symbol: "person.fill").frame(width: 40, height: 40)
                .clipShape(Circle())
            VStack(alignment: .leading, spacing: 4) {
                Text(room.name).font(.system(size: 15, weight: .semibold)).lineLimit(1)
                HStack(spacing: 8) {
                    Circle().fill(room.status == .live ? Color.green : .secondary).frame(width: 7, height: 7)
                    Text(room.status.title)
                    if room.viewerCount > 0 { Text("人气 " + room.viewerCount.viewers) }
                }
                .font(.caption).foregroundStyle(theme.secondary)
            }
            Spacer()
            if let saved = store.library.followed(room) {
                Glyph(saved.isPinned ? "pin.fill" : "pin", saved.isPinned ? "取消置顶" : "置顶") { store.pin(room) }
                Button("已关注", systemImage: "checkmark") { store.library.toggle(room) }.controlSize(.large)
            } else {
                Button("关注", systemImage: "heart") { store.library.toggle(room) }.buttonStyle(.borderedProminent)
                    .controlSize(.large)
            }
            Menu {
                RoomActions(room: room)
            } label: {
                Image(systemName: "ellipsis")
            }
            .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
        }
        .padding(.horizontal, 18).frame(height: short ? 52 : 71).disabled(store.player.locked)
    }
}

struct Cinema: View {
    @Environment(Store.self) private var store
    let player: Player
    let short: Bool
    @LocalState private var showing = true
    @LocalState private var pointerOnControls = false
    @LocalState private var hide: Task<Void, Never>?
    private func touch() {
        if !showing { showing = true }
        hide?.cancel()
        hide = Task { @MainActor in
            do { try await Task.sleep(for: .seconds(2.8)) } catch { return }
            showing = false
        }
    }
    var body: some View {
        ZStack {
            Color.black
            VideoSurface(player: player, touch: touch, fullScreen: store.toggleTheater)
            if player.pip {
                Button("返回窗口", systemImage: "pip.exit", action: player.togglePiP).controlSize(.large)
            } else {
                state
            }
            if showing || pointerOnControls || player.phase != .playing {
                VStack(spacing: 0) {
                    HStack(spacing: 10) {
                        if !player.locked {
                            if player.theater {
                                Glyph("chevron.backward", "退出全屏", action: store.back)
                                Text(player.room?.name ?? "").font(.headline).lineLimit(1)
                            }
                            CaptureIndicator(player: player)
                            if player.zoom > 1 {
                                Button("还原画面", systemImage: "arrow.counterclockwise", action: player.resetZoom)
                            }
                        }
                        Spacer()
                        if !player.locked {
                            SpeedButton(meter: player.meter)
                            if player.canPiP && !player.listening {
                                Glyph(player.pip ? "pip.exit" : "pip.enter", "画中画   P", action: player.togglePiP)
                            }
                        }
                        Glyph(player.locked ? "lock.fill" : "lock.open", player.locked ? "解锁" : "锁定控制   L") {
                            player.locked.toggle(); touch()
                        }
                    }
                    .padding(12)
                    .background(
                        LinearGradient(colors: [.black.opacity(0.7), .clear], startPoint: .top, endPoint: .bottom)
                    )
                    .onHover {
                        pointerOnControls = $0; touch()
                    }
                    Spacer(minLength: 0)
                    if !player.locked {
                        ControlBar(player: player).tint(.white)
                            .onHover {
                                pointerOnControls = $0; touch()
                            }
                    }
                }
            } else if player.recording {
                VStack {
                    HStack {
                        CaptureIndicator(player: player); Spacer()
                    }; Spacer()
                }
                .padding(16).allowsHitTesting(false)
            }
            VStack {
                Spacer(); Toast(value: player.notice)
            }
            .padding(.bottom, 56).allowsHitTesting(false)
        }
        .foregroundStyle(.white).environment(\.colorScheme, .dark)
        .onAppear { touch() }.onDisappear { hide?.cancel() }
        .onChange(of: player.phase) { _, _ in touch() }
        .onChange(of: player.noticeID) { _, _ in touch() }
        .clipped()
    }
    @ViewBuilder private var state: some View {
        switch player.phase {
        case .loading:
            VStack(spacing: 12) {
                ProgressView().controlSize(.regular)
                Text(player.surface == nil ? "正在解析多线路直播流…" : "缓冲中…").font(.callout)
                    .foregroundStyle(.white.opacity(0.78))
            }
            .allowsHitTesting(false)
        case .playing:
            if player.listening {
                let layout = short ? AnyLayout(HStackLayout(spacing: 13)) : AnyLayout(VStackLayout(spacing: 15))
                layout {
                    if !short {
                        Artwork(player.room?.streamerAvatar ?? "", pixels: 240, symbol: "headphones")
                            .frame(width: 94, height: 94).clipShape(Circle())
                    }
                    Label(player.selected?.audioOnly == true ? "只听声音 · 独立音频" : "只听声音 · 原线路", systemImage: "waveform")
                    Button("恢复画面") { player.listen(false) }.controlSize(.large)
                }
                .disabled(player.locked)
            }
        case .stopped:
            Button(action: player.toggle) {
                let layout = short ? AnyLayout(HStackLayout(spacing: 10)) : AnyLayout(VStackLayout(spacing: 14))
                layout {
                    Image(systemName: "play.circle.fill").font(.system(size: short ? 30 : 54))
                    Text("已停止播放，点击恢复").font(.callout)
                }
            }
            .buttonStyle(TapStyle()).disabled(player.locked)
        case .failed(let issue):
            VStack(spacing: short ? 7 : 16) {
                if !short { Image(systemName: "play.slash").font(.system(size: 34)) }
                Text(issue).multilineTextAlignment(.center).lineLimit(short ? 1 : 3).help(issue)
                HStack {
                    Button("刷新重连", systemImage: "arrow.clockwise", action: player.reload)
                    if let p = player.room?.platform, p.supportsLogin { Button("重新登录") { store.sheet = .login(p) } }
                    if let url = player.room?.address.https { Button("官方页面") { NSWorkspace.shared.open(url) } }
                }
                .controlSize(short ? .regular : .large)
            }
            .padding(.horizontal, 16).disabled(player.locked)
        }
    }
}
struct SpeedButton: View {
    let meter: Meter
    @Environment(Store.self) private var store
    var body: some View {
        Button {
            store.sheet = .details
        } label: {
            Label(meter.snapshot.speed, systemImage: "arrow.down")
                .font(.system(size: 11, weight: .medium).monospacedDigit())
                .frame(height: 30).padding(.horizontal, 8)
        }
        .buttonStyle(TapStyle()).help("播放详情")
    }
}
struct CaptureIndicator: View {
    let player: Player
    var body: some View {
        if player.recording {
            Button(action: player.endRecording) {
                HStack(spacing: 6) {
                    Circle().fill(.red).frame(width: 8, height: 8)
                    if let date = player.firstWrite {
                        TimelineView(.periodic(from: date, by: 1)) { t in
                            Text(max(0, Int(t.date.timeIntervalSince(date))).duration)
                        }
                    } else {
                        Text(player.selected?.format == .flv ? "等待关键帧" : "等待完整分片")
                    }
                }
                .font(.caption.monospacedDigit()).padding(8).background(.black.opacity(0.6), in: Capsule())
            }
            .buttonStyle(TapStyle()).help("停止并保存录像").disabled(player.locked)
        } else if player.saving {
            Text("正在保存录像…").font(.caption)
        }
    }
}
