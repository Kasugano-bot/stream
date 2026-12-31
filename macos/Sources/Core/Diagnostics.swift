import Foundation
import AppKit

enum About {
    static let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "开发版"
    static let homepage = URL(string: "https://github.com/Kasugano-bot/stream")!
    static let device = ProcessInfo.processInfo.operatingSystemVersionString
    static var recordingCount: Int {
        (try? FileManager.default.contentsOfDirectory(at: Paths.movies, includingPropertiesForKeys: nil)
            .filter {
                ["mp4", "ts", "m4v", "mov"].contains($0.pathExtension.lowercased())
            }
            .count) ?? 0
    }
}

actor RunLog {
    static let shared = RunLog()
    private let folder = Paths.support.appendingPathComponent("Logs")
    private var limit = 1536 * 1024
    private var current: URL { folder.appendingPathComponent("current.log") }
    private var previous: URL { folder.appendingPathComponent("previous.log") }
    private var size: Int?
    private let formatter = ISO8601DateFormatter()
    /// Accept only structured, non-sensitive fields. Never log chat, URLs, headers or user input.
    struct Event: Sendable {
        let platform: Service?
        let action: String
        let format: String
        let stats: PlaybackStats?
        init(_ action: String, _ service: Service? = nil, format: String = "", stats: PlaybackStats? = nil) {
            self.action = action
            platform = service
            self.format = format
            self.stats = stats
        }
    }
    func add(_ e: Event) {
        var line = "\(formatter.string(from:Date())) [\(e.platform?.short ?? "应用")] \(e.action) \(e.format)"
        if let s = e.stats {
            line += " \(s.codec) \(s.size) \(s.decoder) \(s.audio)"
            line += String(
                format: " 首帧 %.2fs 缓冲 %.2fs 视频 %d 音频 %d 丢帧 %d", s.firstFrame, s.buffer, s.videoFrames, s.audioFrames,
                s.dropped)
        }
        let bytes = Data((line + "\n").utf8)
        do {
            let fm = FileManager.default
            try Paths.make(folder)
            if size == nil { size = (try? current.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0 }
            if (size ?? 0) + bytes.count > limit {
                if fm.fileExists(atPath: previous.path) { try fm.removeItem(at: previous) }
                try fm.moveItem(at: current, to: previous)
                size = 0
            }
            if !fm.fileExists(atPath: current.path) {
                fm.createFile(atPath: current.path, contents: nil, attributes: [.posixPermissions: 0o600])
            }
            let file = try FileHandle(forWritingTo: current)
            defer { try? file.close() }
            try file.seekToEnd()
            try file.write(contentsOf: bytes)
            size = (size ?? 0) + bytes.count
        } catch { size = nil }
    }
    func read(summary: Bool = false) -> String {
        let header = "PureStream \(About.version) · \(About.device) · Apple Silicon\n"
        let combined = [previous, current].compactMap { try? Data(contentsOf: $0) }.reduce(Data(), +)
        let lines = String(decoding: combined.suffix(summary ? 16 * 1024 : limit * 2), as: UTF8.self)
            .split(separator: "\n")
        return header + lines.suffix(summary ? 24 : lines.count).joined(separator: "\n")
    }
    func clear() {
        for item in [previous, current] { try? FileManager.default.removeItem(at: item) }
        size = 0
    }
    func share(summary: Bool, seconds: Int, token: String) async throws -> URL {
        let excerpt = read(summary: summary)
        let data = String(decoding: excerpt.utf8.suffix(142 * 1024), as: UTF8.self)
        let body = try JSON([
            "lang": "text", "code": data, "expire": seconds.clipped(3600...2592000),
            "poster": "PureStream",
        ])
        .encoded()
        let response = try await HTTP.shared.fetch(
            URL(string: "https://paste.debian.net/api/v1/paste")!,
            headers: ["Content-Type": "application/json", "X-Paste-Token": token.trimmed], body: body, limit: 64 * 1024,
            redirect: { $0.host == "paste.debian.net" })
        let payload = try response.json()
        let id = payload.s("id")
        guard let link = payload.s("url").or(id.isEmpty ? "" : "https://paste.debian.net/" + id + "/").https,
            link.host == "paste.debian.net"
        else { throw AppFailure("未获取分享链接") }
        return link
    }
}

struct Recording: Identifiable, Hashable, Sendable {
    let file: URL
    let size: Int
    let created: Date
    var id: URL { file }
    var name: String { file.deletingPathExtension().lastPathComponent }
    static func list() async -> [Recording] {
        let values: Set<URLResourceKey> = [.isRegularFileKey, .fileSizeKey, .creationDateKey, .isSymbolicLinkKey]
        let urls =
            (try? FileManager.default.contentsOfDirectory(
                at: Paths.movies, includingPropertiesForKeys: Array(values),
                options: [.skipsHiddenFiles])) ?? []
        return
            urls.compactMap { url -> Recording? in
                guard ["mp4", "ts", "mov", "m4v"].contains(url.pathExtension.lowercased()),
                    let meta = try? url.resourceValues(forKeys: values), meta.isRegularFile == true,
                    meta.isSymbolicLink != true, let size = meta.fileSize
                else { return nil }
                return Recording(file: url, size: size, created: meta.creationDate ?? .distantPast)
            }
            .sorted { $0.created > $1.created }
    }
}
