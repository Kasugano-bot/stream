import AppKit
import SwiftUI

/// A comparison of the live transcript, not the video pipeline or a general
/// language ranking. Both render the same moving window of 200 messages.
@MainActor @Observable private final class SampleRows {
    var rows = [Message]()
}
private struct MeasuredChat: View {
    let source: SampleRows
    let appKit: Bool
    let theme = Palette(dark: false, black: false, dynamic: false)
    var body: some View {
        if appKit {
            ChatText(rows: source.rows, theme: theme, scroll: 0, onPosition: { _ in }, onMenu: { _ in })
        } else {
            ScrollViewReader { scroller in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 8) {
                        ForEach(source.rows) { row in
                            Text("\(Text(row.name).fontWeight(.semibold).foregroundStyle(theme.accent))  \(row.text)")
                                .font(.system(size: 13)).lineSpacing(3).id(row.id)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 15).padding(.vertical, 11)
                }
                .onChange(of: source.rows.last?.id) { _, last in
                    if let last { scroller.scrollTo(last, anchor: .bottom) }
                }
            }
        }
    }
}
extension Checks {
    static func processCPU() -> Double {
        var usage = rusage()
        getrusage(RUSAGE_SELF, &usage)
        let seconds = usage.ru_utime.tv_sec + usage.ru_stime.tv_sec
        let micros = usage.ru_utime.tv_usec + usage.ru_stime.tv_usec
        return Double(seconds) * 1000 + Double(micros) / 1000
    }
    @MainActor static func benchmarkChat(_ args: [String]) async throws {
        let native = args.first == "appkit"
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.finishLaunching()
        let source = SampleRows()
        let view = NSHostingView(rootView: MeasuredChat(source: source, appKit: native))
        let area = CGRect(x: 10, y: 10, width: 292, height: 610)
        let window = NSWindow(contentRect: area, styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = view
        window.setContentSize(area.size)
        window.orderBack(nil)
        defer { window.orderOut(nil) }
        let total = 96, batch = 6, warmup = 38
        let waitMS = args.count > 1 ? max(20, Int(args[1]) ?? 160) : 160
        let input = (0..<(total + warmup) * batch)
            .map { i in
                Message(name: "观众\(i%43)", text: i % 3 == 0 ? "第 \(i) 条消息，欢迎大家来直播间一起聊天！" : "你好，今天第 \(i) 条消息")
            }
        var cpu = 0.0, wall = 0.0
        var times = [Double]()
        for i in 0..<(total + warmup) {
            if i == warmup {
                cpu = processCPU()
                wall = ProcessInfo.processInfo.systemUptime
            }
            let start = processCPU()
            let from = i * batch, end = from + batch
            source.rows = Array(input[max(0, end - 200)..<end])
            await Task.yield()
            view.layoutSubtreeIfNeeded()
            view.displayIfNeeded()
            CATransaction.flush()
            try await Task.sleep(for: .milliseconds(waitMS))
            if i >= warmup { times.append(processCPU() - start) }
        }
        let duration = ProcessInfo.processInfo.systemUptime - wall
        let used = processCPU() - cpu
        var usage = rusage()
        getrusage(RUSAGE_SELF, &usage)
        try expect(source.rows.count == 200 && view.bounds.width == 292)
        let sorted = times.sorted()
        let result: [String: Any] = [
            "backend": native ? "AppKit" : "SwiftUI", "width": 292, "height": 610, "retained": 200, "batch": batch,
            "samples": total, "interval_ms": waitMS, "seconds": duration, "cpu_ms": used,
            "cpu_one_core_percent": used / duration / 10, "p95_cpu_ms": sorted[Int(Double(total) * 0.95)],
            "maximum_rss_bytes": Int(usage.ru_maxrss),
        ]
        print(String(decoding: try JSONSerialization.data(withJSONObject: result, options: .sortedKeys), as: UTF8.self))
    }
}
