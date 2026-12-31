import SwiftUI
import AVKit

struct ReplayScreen: NSViewRepresentable {
    let player: AVPlayer
    func makeNSView(context: Context) -> AVPlayerView {
        let view = AVPlayerView()
        view.controlsStyle = .inline
        view.showsFullScreenToggleButton = true
        view.allowsPictureInPicturePlayback = true
        return view
    }
    func updateNSView(_ view: AVPlayerView, context: Context) {
        if view.player !== player { view.player = player }
    }
    static func dismantleNSView(_ view: AVPlayerView, coordinator: ()) { view.player = nil }
}
struct RecordingsView: View {
    @Environment(Store.self) private var store
    @Environment(\.palette) private var theme
    @LocalState private var files = [Recording]()
    @LocalState private var replay = Replay()
    @LocalState private var selected: Recording?
    @LocalState private var ready = false
    private func finder() {
        do { try Paths.make(Paths.movies); NSWorkspace.shared.open(Paths.movies) } catch {
            store.notify(error.localizedDescription)
        }
    }
    private func external(_ file: Recording) {
        replay.close()
        if !NSWorkspace.shared.open(file.file) { store.notify("未找到能打开这段录像的播放器") }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let current = replay.file {
                HStack {
                    Glyph("chevron.backward", "返回录像库") { replay.close() }
                    Text(current.name).font(.headline).lineLimit(1)
                    Spacer()
                    Button("外部播放") { external(current) }
                }
                ZStack {
                    Color.black
                    if let player = replay.player {
                        ReplayScreen(player: player)
                    } else if replay.issue.isEmpty {
                        ProgressView().environment(\.colorScheme, .dark)
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12))
                if !replay.issue.isEmpty { Text(replay.issue).foregroundStyle(.orange) }
                HStack {
                    Text("音频").font(.headline)
                    Picker("音频", selection: Binding(get: { replay.mode }, set: replay.apply)) {
                        ForEach(replay.supported, id: \.self) { m in Text(m.rawValue).tag(m) }
                    }
                    .pickerStyle(.segmented).labelsHidden().disabled(replay.supported.count == 1)
                    Spacer()
                    Glyph("folder", "在访达中显示") { NSWorkspace.shared.activateFileViewerSelecting([current.file]) }
                }
            } else {
                HStack {
                    Text("影片 / PureStream").foregroundStyle(.secondary)
                    Spacer()
                    Button("打开文件夹", systemImage: "folder", action: finder)
                    Glyph("arrow.clockwise", "刷新录像列表") { Task { files = await Recording.list() } }
                }
                if !ready {
                    ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                } else if files.isEmpty {
                    Placeholder(symbol: "video", title: "暂无录像", detail: "观看直播时，点录像按钮或按 R 开始录像。")
                } else {
                    ScrollView {
                        LazyVStack(spacing: 10) {
                            ForEach(files) { item in
                                HStack(spacing: 12) {
                                    Glyph("play.circle.fill", "播放", size: 25) { replay.open(item) }
                                        .foregroundStyle(theme.accent)
                                    VStack(alignment: .leading, spacing: 6) {
                                        Text(item.name).font(.headline).lineLimit(1).truncationMode(.middle)
                                        Text(
                                            item.file.pathExtension.uppercased() + "   ·   "
                                                + ByteCountFormatter.string(
                                                    fromByteCount: Int64(item.size), countStyle: .file)
                                        )
                                        .foregroundStyle(theme.secondary).font(.callout)
                                    }
                                    Spacer()
                                    Button("人声回放") { replay.open(item, voice: true) }
                                    Menu {
                                        Button("外部播放") { external(item) }
                                        Button("在访达中显示") { NSWorkspace.shared.activateFileViewerSelecting([item.file]) }
                                        ShareLink(item: item.file)
                                        Divider()
                                        Button("移到废纸篓", role: .destructive) { selected = item }
                                    } label: {
                                        Image(systemName: "ellipsis.circle").font(.title3)
                                    }
                                    .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
                                }
                                .padding(14).background(theme.surface, in: RoundedRectangle(cornerRadius: 15))
                            }
                        }
                    }
                }
            }
        }
        .task {
            files = await Recording.list(); ready = true
        }
        .onDisappear { replay.close() }
        .confirmationDialog(
            "将录像移到废纸篓？", isPresented: Binding(get: { selected != nil }, set: { if !$0 { selected = nil } }),
            presenting: selected
        ) { file in
            Button("移到废纸篓", role: .destructive) {
                do {
                    try FileManager.default.trashItem(at: file.file, resultingItemURL: nil)
                    files.removeAll { $0.id == file.id }
                } catch { store.notify(error.localizedDescription) }
            }
        } message: { item in
            Text(verbatim: item.name)
        }
    }
}
