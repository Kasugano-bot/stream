import WebKit
import SwiftUI

extension Service {
    var loginURL: URL {
        switch self {
        case .bilibili: return URL(string: "https://passport.bilibili.com/login")!
        case .huya: return URL(string: root + "/")!
        case .douyu: return URL(string: root + "/")!
        case .douyin: return URL(string: "https://www.douyin.com/")!
        case .kuaishou: return URL(string: root + "/")!
        default: return URL(string: root + "/")!
        }
    }
}

/// The official website handles account confirmation and QR codes. Only the
/// selected site's own first-party storage is opened, and only when signed in.
@MainActor @Observable final class Accounts {
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private var versions = [Service: UUID]()
    var active = Set<Service>()
    var expired = Set<Service>()
    var busy = false
    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        for p in Service.allCases where p.supportsLogin && defaults.bool(forKey: "login:\(p.id)") {
            active.insert(p)
        }
    }
    func store(_ p: Service) -> WKWebsiteDataStore {
        let key = "web:\(p.id)"
        let id = defaults.string(forKey: key).flatMap(UUID.init(uuidString:)) ?? UUID()
        defaults.set(id.uuidString, forKey: key)
        return WKWebsiteDataStore(forIdentifier: id)
    }
    private func authorized(_ p: Service, _ cookies: [HTTPCookie]) -> Bool {
        let keys = Set(cookies.map { $0.name.lowercased() })
        switch p {
        case .bilibili: return keys.contains("sessdata")
        case .huya: return !keys.isDisjoint(with: ["udb_cred", "udb_passdata", "udb_biztoken", "yyuid"])
        case .douyu: return !keys.isDisjoint(with: ["acf_auth", "acf_jwt_token"])
        case .douyin: return !keys.isDisjoint(with: ["sessionid", "sessionid_ss"])
        case .kuaishou: return keys.contains(where: { $0.hasSuffix("_st") || $0 == "servicetoken" })
        default: return false
        }
    }
    func access(_ p: Service, confirming: Bool = false) async -> String {
        guard p.supportsLogin && (active.contains(p) || confirming) else { return "" }
        let current = versions[p]
        let jar = await store(p).httpCookieStore.allCookies()
        guard versions[p] == current, !Task.isCancelled else { return "" }
        let shared = jar.filter { cookie in
            cookie.domain.lowercased() == "." + p.domain && cookie.path == "/" && !cookie.value.isEmpty
                && (cookie.expiresDate?.timeIntervalSinceNow ?? 1) > 0
        }
        guard authorized(p, shared) else {
            if active.contains(p) { expired.insert(p) }
            return ""
        }
        if confirming {
            active.insert(p)
            defaults.set(true, forKey: "login:\(p.id)")
        }
        expired.remove(p)
        return HTTPCookie.requestHeaderFields(with: shared)["Cookie"] ?? ""
    }
    func endpoints(_ selected: Set<Service>) async -> [Service: Endpoint] {
        var results = [Service: Endpoint]()
        for p in selected {
            if Task.isCancelled { break }
            results[p] = Endpoint(p, session: await access(p))
        }
        return results
    }
    func refresh() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        for p in active {
            let value = await access(p)
            if !value.isEmpty, p == .bilibili,
                let info = try? await Endpoint(p, session: value)
                    .api("https://api.bilibili.com/x/web-interface/nav", useAccount: true),
                info.s("code") == "-101", active.contains(p)
            {
                expired.insert(p)
            }
        }
    }
    func logout(_ p: Service) async {
        versions[p] = UUID()
        active.remove(p)
        expired.remove(p)
        defaults.removeObject(forKey: "login:\(p.id)")
        let data = store(p)
        defaults.removeObject(forKey: "web:\(p.id)")
        await data.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
        await CatalogCache.shared.clear()
    }
    func label(_ p: Service) -> String {
        if expired.contains(p) { return "登录已过期 · 点击重新登录" }
        if active.contains(p) { return "已保存登录信息" }
        return "未登录"
    }
}

struct LoginPage: NSViewRepresentable {
    let platform: Service
    let storage: WKWebsiteDataStore
    let reload: Int
    @Binding var host: String
    @Binding var issue: String
    var startURL: URL?
    var selected: ((URL) -> Void)?
    @MainActor final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        var parent: LoginPage
        var revision = -1
        init(_ parent: LoginPage) { self.parent = parent }
        func webView(
            _ view: WKWebView, decidePolicyFor action: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            if action.targetFrame?.isMainFrame == false { decisionHandler(.allow); return }
            guard let url = action.request.url, url.scheme == "https", parent.platform.owns(url.host) else {
                decisionHandler(.cancel)
                return
            }
            if action.navigationType == .linkActivated, let callback = parent.selected,
                let room = Room.jump(url.absoluteString), room.platform == parent.platform
            {
                decisionHandler(.cancel)
                callback(url)
                return
            }
            if action.targetFrame == nil { view.load(action.request); decisionHandler(.cancel); return }
            decisionHandler(.allow)
        }
        func webView(_ view: WKWebView, didCommit navigation: WKNavigation!) {
            parent.host = parent.startURL != nil ? (view.url?.absoluteString ?? "") : (view.url?.host ?? "")
        }
        func webView(_ view: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error)
        {
            if (error as NSError).code != NSURLErrorCancelled { parent.issue = "页面暂时无法加载，请重试" }
        }
    }
    func makeCoordinator() -> Coordinator { Coordinator(self) }
    func makeNSView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = storage
        config.mediaTypesRequiringUserActionForPlayback = .all
        let web = WKWebView(frame: .zero, configuration: config)
        web.navigationDelegate = context.coordinator
        web.uiDelegate = context.coordinator
        web.allowsBackForwardNavigationGestures = true
        return web
    }
    func updateNSView(_ view: WKWebView, context: Context) {
        if context.coordinator.revision != reload {
            context.coordinator.revision = reload
            view.load(URLRequest(url: startURL ?? platform.loginURL))
        }
    }
    static func dismantleNSView(_ web: WKWebView, coordinator: Coordinator) {
        web.stopLoading()
        web.navigationDelegate = nil
        web.uiDelegate = nil
        web.pauseAllMediaPlayback()
    }
}

struct LoginView: View {
    let platform: Service
    @Environment(Store.self) private var store
    @LocalState private var host = ""
    @LocalState private var issue = ""
    @LocalState private var reload = 0
    @LocalState private var busy = false
    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Label(host.or(platform.loginURL.host ?? ""), systemImage: "lock.fill").font(.callout.bold())
                Spacer()
                Button("刷新", systemImage: "arrow.clockwise") {
                    issue = ""; reload += 1
                }
            }
            LoginPage(
                platform: platform, storage: store.accounts.store(platform), reload: reload, host: $host, issue: $issue
            )
            .clipShape(RoundedRectangle(cornerRadius: 12))
            HStack {
                Text(issue.or("在官方页面点「登录」并扫码或按提示完成登录。账号资料仅供本平台使用。"))
                    .foregroundStyle(issue.isEmpty ? Color.secondary : .orange).font(.callout)
                Spacer()
                Button("已完成登录") {
                    busy = true
                    Task {
                        defer { busy = false }
                        guard !(await store.accounts.access(platform, confirming: true)).isEmpty else {
                            issue = "尚未检测到有效登录，请在网页中完成验证后重试"
                            return
                        }
                        await CatalogCache.shared.clear()
                        store.sheet = nil
                        store.notify("已保存\(platform.short)登录信息")
                        if store.player.room?.platform == platform && !store.player.recording { store.player.reload() }
                    }
                }
                .buttonStyle(.borderedProminent).disabled(busy)
            }
        }
    }
}
