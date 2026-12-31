import SwiftUI

struct DiagnosticsView: View {
    @Environment(Store.self) private var store
    @LocalState private var detail = ""
    @LocalState private var summary = ""
    @LocalState private var query = ""
    @LocalState private var days = 0
    @LocalState private var auto = true
    @LocalState private var delete = false
    @LocalState private var upload = false
    @LocalState private var token = ""
    @LocalState private var duration = 86400
    @LocalState private var summaryOnly = true
    @LocalState private var issue = ""
    @LocalState private var sharing = false
    @LocalState private var shared: URL?
    @LocalState private var visible = ""
    private func read() async {
        let latest = await RunLog.shared.read()
        let small = await RunLog.shared.read(summary: true)
        if detail != latest {
            detail = latest
            summary = small
        }
    }
    private func export() {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "PureStream.log"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        let body = visible
        Task {
            do {
                try await Task.detached { try body.write(to: url, atomically: true, encoding: .utf8) }.value;
                store.notify("已导出日志")
            } catch { issue = error.localizedDescription }
        }
    }
    private func share() {
        sharing = true
        issue = ""
        shared = nil
        Task {
            defer { sharing = false }
            do {
                let url = try await RunLog.shared.share(summary: summaryOnly, seconds: duration, token: token)
                shared = url
                store.copy(url.absoluteString, success: "链接已复制")
            } catch { issue = error.localizedDescription }
        }
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("不记录聊天内容、直播地址或账号凭证。").font(.callout).foregroundStyle(.secondary)
                Spacer()
                Button("复制播放摘要") { store.copy(summary) }
                Button("清空日志", role: .destructive) { delete = true }
            }
            HStack {
                TextField("搜索日志", text: $query).textFieldStyle(.roundedBorder)
                Picker("时间", selection: $days) {
                    Text("全部").tag(0)
                    Text("24 小时").tag(1)
                    Text("7 天").tag(7)
                    Text("30 天").tag(30)
                }
                .labelsHidden().frame(width: 118)
                Toggle("自动滚动", isOn: $auto)
            }
            LogText(value: visible, auto: auto)
            if let shared { Link(shared.absoluteString, destination: shared).textSelection(.enabled) }
            if !issue.isEmpty { Text(issue).foregroundStyle(.orange) }
            HStack {
                Button("导出文件", systemImage: "square.and.arrow.up", action: export)
                Spacer()
                Toggle("仅分享摘要", isOn: $summaryOnly)
                Button("上传分享…") { upload = true }.disabled(sharing || detail.isEmpty)
            }
            if sharing { ProgressView().controlSize(.small) }
        }
        .task {
            repeat {
                await read()
                do { try await Task.sleep(for: .seconds(4)) } catch { return }
            } while !Task.isCancelled
        }
        .task(id: "\(query)|\(days)|\(detail.utf8.count)|\(detail.suffix(128))") {
            let body = detail, key = query.trimmed, range = days
            if !key.isEmpty { do { try await Task.sleep(for: .milliseconds(180)) } catch { return } }
            let selected =
                await Task.detached(priority: .utility) {
                    let cutoff = ISO8601DateFormatter().string(from: Date().addingTimeInterval(-Double(range * 86400)))
                    return body.split(separator: "\n")
                        .filter { line in
                            (range == 0 || line.prefix(20) >= cutoff)
                                && (key.isEmpty || line.localizedCaseInsensitiveContains(key))
                        }
                        .joined(separator: "\n")
                }
                .value
            if !Task.isCancelled { visible = selected }
        }
        .confirmationDialog("清空全部运行日志？", isPresented: $delete) {
            Button("清空", role: .destructive) {
                Task {
                    await RunLog.shared.clear(); await read()
                }
            }
        }
        .sheet(isPresented: $upload) {
            VStack(alignment: .leading, spacing: 14) {
                Text("分享到 paste.debian.net").font(.title2.bold())
                Text(summaryOnly ? "将上传最近 24 行摘要。任何获得链接的人都可能看到这些内容。" : "将上传最近最多 142 KiB 日志，可能公开可见。")
                Picker("链接有效期", selection: $duration) {
                    Text("1 小时").tag(3600)
                    Text("24 小时").tag(86400)
                    Text("7 天").tag(604800)
                    Text("30 天").tag(2592000)
                }
                SecureField("X-Paste-Token（可选）", text: $token)
                ScrollView {
                    Text(
                        verbatim: summaryOnly
                            ? summary : String(decoding: detail.utf8.suffix(142 * 1024), as: UTF8.self)
                    )
                    .font(.caption.monospaced()).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                }
                HStack {
                    Spacer()
                    Button("取消") { upload = false }
                    Button("确认上传") {
                        upload = false; share()
                    }
                    .buttonStyle(.borderedProminent)
                }
            }
            .padding(22).frame(width: 540, height: 410)
        }
    }
}
struct LogText: NSViewRepresentable {
    let value: String
    let auto: Bool
    func makeNSView(context: Context) -> NSScrollView {
        let scroll = NSTextView.scrollableTextView()
        if let field = scroll.documentView as? NSTextView {
            field.isEditable = false
            field.isSelectable = true
            field.textContainerInset = NSSize(width: 10, height: 10)
            field.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        }
        return scroll
    }
    func updateNSView(_ view: NSScrollView, context: Context) {
        guard let text = view.documentView as? NSTextView, text.string != value else { return }
        text.string = value
        if auto { text.scrollToEndOfDocument(nil) }
    }
}
