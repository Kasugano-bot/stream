import AppKit
import CryptoKit
import Observation

struct Version: Comparable, Equatable, Sendable {
    let numbers: [Int]
    init?(_ string: String) {
        let text = string.hasPrefix("v") ? String(string.dropFirst()) : string
        guard text.range(of: #"^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$"#, options: .regularExpression) != nil else {
            return nil
        }
        numbers = text.split(separator: ".").compactMap { Int($0) }
        if numbers.count != 3 { return nil }
    }
    static func < (lhs: Self, rhs: Self) -> Bool { lhs.numbers.lexicographicallyPrecedes(rhs.numbers) }
}
struct Update: Sendable {
    let version: Version
    let tag: String
    let repo: String
    let title: String
    let body: String
    let name: String
    let size: Int
    let checksum: String
    let asset: URL
    let web: URL
    static func repository(_ value: Settings) throws -> String {
        let valid = [value.owner, value.repo]
            .allSatisfy { item in
                item.range(of: #"^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$"#, options: .regularExpression) != nil
            }
        guard valid else { throw AppFailure("请填写正确的 GitHub 用户名与仓库名") }
        return value.owner + "/" + value.repo
    }
    init(_ node: JSON, repo: String) throws {
        let tag = node.s("tag_name")
        guard tag.hasPrefix("v"), let version = Version(tag), !node["draft"].bool, !node["prerelease"].bool else {
            throw AppFailure("没有可用的稳定版本")
        }
        let name = "PureStream-\(tag)-macos-arm64.zip"
        let files = node.list("assets").filter { $0.s("name") == name && $0.s("state") == "uploaded" }
        guard files.count == 1, let file = files.first, (1...64 * 1024 * 1024).contains(file["size"].int),
            let id = Int(file.s("id")), id > 0,
            let url = URL(string: "https://api.github.com/repos/\(repo)/releases/assets/\(id)"),
            let web = URL(string: "https://github.com/\(repo)/releases/tag/\(tag)")
        else {
            throw AppFailure("本次发布没有可用的 Apple Silicon 安装包")
        }
        let digest = file.s("digest")
        guard let hash = digest.captures(#"^sha256:([0-9a-fA-F]{64})$"#)?.first else {
            throw AppFailure("GitHub 未提供校验值，请前往发行页查看")
        }
        self.tag = tag
        self.version = version
        self.name = name
        self.asset = url
        self.web = web
        self.repo = repo
        self.title = node.s("name").or(tag)
        self.body = String(node.s("body").prefix(12000))
        self.size = file["size"].int
        self.checksum = hash.lowercased()
    }
    static func query(_ settings: Settings, token: String) async throws -> Update {
        let repo = try repository(settings)
        let url = try HTTP.address("https://api.github.com/repos/\(repo)/releases/latest")
        let data = try await HTTP.shared.fetch(
            url,
            headers: [
                "Accept": "application/vnd.github+json", "Authorization": token.isEmpty ? "" : "Bearer " + token,
            ],
            redirect: { $0.host == "api.github.com" && $0.path == url.path })
        return try Update(data.json(), repo: repo)
    }
    func verify(_ data: Data) throws {
        guard data.count == size, SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined() == checksum
        else {
            throw AppFailure("安装包校验失败，已丢弃下载内容")
        }
    }
    func save(_ url: URL, token: String) async throws {
        let response = try await HTTP.shared.fetch(
            asset,
            headers: ["Accept": "application/octet-stream", "Authorization": token.isEmpty ? "" : "Bearer " + token],
            timeout: 30, limit: size,
            redirect: { path in
                guard let host = path.host else { return false }
                return host.hasSuffix(".githubusercontent.com") || host == "objects.githubusercontent.com"
            })
        try verify(response.bytes)
        try Task.checkCancellation()
        try response.bytes.write(to: url, options: .atomic)
        var file = url
        var meta = URLResourceValues()
        meta.quarantineProperties = [
            kLSQuarantineTypeKey as String: kLSQuarantineTypeWebDownload,
            kLSQuarantineOriginURLKey as String: web,
        ]
        try file.setResourceValues(meta)
    }
}

@MainActor @Observable final class Updater {
    var busy = false
    var message = ""
    var available: Update?
    @ObservationIgnored private var access = ""
    @ObservationIgnored private var checkSource = ""
    @ObservationIgnored private var revision = UUID()
    func check(_ settings: Settings, automatic: Bool = false, token: String = "") async {
        guard !busy else { return }
        busy = true
        clear()
        let generation = revision
        message = "正在检查更新…"
        defer { busy = false }
        do {
            let repo = try Update.repository(settings)
            let result = try await Update.query(settings, token: token.trimmed)
            guard generation == revision, !Task.isCancelled else { return }
            if result.version > (Version(About.version) ?? Version("0.0.0")!) {
                available = result
                access = token.trimmed
                checkSource = repo
                message = "发现新版本 " + result.tag
            } else {
                clear(); message = "已是最新版本"
            }
        } catch {
            guard generation == revision else { return }
            clear()
            if !automatic { message = error.localizedDescription }
        }
    }
    func clear() {
        revision = UUID()
        available = nil
        message = ""
        access = ""
        checkSource = ""
    }
    func download(_ settings: Settings) {
        guard let item = available, item.repo == checkSource, checkSource == (try? Update.repository(settings)), !busy
        else {
            message = "软件源已更改，请重新检查"
            return
        }
        let prompt = NSSavePanel()
        prompt.allowedContentTypes = [.zip]
        prompt.nameFieldStringValue = item.name
        guard prompt.runModal() == .OK, let url = prompt.url else { return }
        busy = true
        message = "正在下载并核对 SHA-256…"
        Task {
            defer { busy = false }
            do {
                try await item.save(url, token: access)
                message = "校验通过，解压后将应用拖入「应用程序」即可更新"
                NSWorkspace.shared.activateFileViewerSelecting([url])
            } catch { message = error.localizedDescription }
        }
    }
}
