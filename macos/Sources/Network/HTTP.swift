import Foundation

struct Reply: Sendable {
    let bytes: Data
    let url: URL
    let status: Int
    let type: String
    let peer: String?
    var text: String { String(decoding: bytes, as: UTF8.self) }
    func json() throws -> JSON {
        guard let value = try? JSON(data: bytes) else { throw AppFailure("平台没有返回有效数据，请稍后重试") }
        return value
    }
}

final class HTTP: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    static let shared = HTTP()
    static let agent =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
    private final class Transfer {
        let limit: Int
        let continuation: CheckedContinuation<Reply, Error>
        let redirect: (URL) -> Bool
        var buffer = Data()
        var peer: String?
        var overflow = false
        init(limit: Int, redirect: @escaping (URL) -> Bool, continuation: CheckedContinuation<Reply, Error>) {
            self.limit = limit
            self.redirect = redirect
            self.continuation = continuation
        }
    }
    private let lock = NSLock()
    private var running = [Int: Transfer]()
    private var session: URLSession!
    override init() {
        super.init()
        let config = URLSessionConfiguration.ephemeral
        config.httpAdditionalHeaders = ["User-Agent": Self.agent, "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.7"]
        config.httpMaximumConnectionsPerHost = 6
        config.timeoutIntervalForResource = 30
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        let queue = OperationQueue()
        queue.name = "PureStream.http"
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .userInitiated
        session = URLSession(configuration: config, delegate: self, delegateQueue: queue)
    }

    static func address(_ base: String, _ query: [String: String] = [:]) throws -> URL {
        guard var c = URLComponents(string: base), c.scheme == "https", c.user == nil, c.password == nil, c.host != nil
        else {
            throw AppFailure("地址格式无效")
        }
        if !query.isEmpty {
            c.queryItems =
                (c.queryItems ?? [])
                + query.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
            c.percentEncodedQuery = c.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        }
        guard let url = c.url else { throw AppFailure("地址格式无效") }
        return url
    }

    static func form(_ values: [String: String]) -> Data {
        var c = URLComponents()
        c.queryItems = values.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
        return Data((c.percentEncodedQuery ?? "").replacingOccurrences(of: "+", with: "%2B").utf8)
    }

    func fetch(
        _ url: URL, headers: [String: String] = [:], body: Data? = nil, timeout: Double = 9,
        limit: Int = 5 * 1024 * 1024, redirect: @escaping (URL) -> Bool = { _ in true }
    ) async throws -> Reply {
        guard url.scheme == "https", url.user == nil, url.password == nil else { throw AppFailure("仅接受 HTTPS 地址") }
        var request = URLRequest(url: url, timeoutInterval: timeout)
        if let body {
            request.httpMethod = "POST"
            request.httpBody = body
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        for (key, value) in headers where !value.isEmpty { request.setValue(value, forHTTPHeaderField: key) }
        let task = session.dataTask(with: request)
        let response: Reply = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                lock.withLock {
                    running[task.taskIdentifier] = Transfer(
                        limit: limit, redirect: redirect, continuation: continuation)
                }
                task.resume()
                if Task.isCancelled { task.cancel() }
            }
        } onCancel: {
            task.cancel()
        }
        try Task.checkCancellation()
        guard (200...299).contains(response.status) else {
            throw AppFailure(
                [403, 412, 429].contains(response.status)
                    ? "平台暂时限制了请求（\(response.status)）" : "请求失败（HTTP \(response.status)）")
        }
        return response
    }

    private func entry(_ task: URLSessionTask) -> Transfer? { lock.withLock { running[task.taskIdentifier] } }
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let url = request.url, url.scheme == "https", url.user == nil, url.password == nil,
            let transfer = entry(task), transfer.redirect(url)
        else { completionHandler(nil); return }
        var next = request
        if url.host != response.url?.host || url.port != response.url?.port {
            next.setValue(nil, forHTTPHeaderField: "Authorization")
            next.setValue(nil, forHTTPHeaderField: "Cookie")
            if next.httpBody != nil || next.httpMethod == "POST" { completionHandler(nil); return }
        }
        completionHandler(next)
    }
    func urlSession(
        _ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let request = entry(dataTask) else { completionHandler(.cancel); return }
        request.overflow = response.expectedContentLength > Int64(request.limit)
        completionHandler(request.overflow ? .cancel : .allow)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let request = entry(dataTask) else { return }
        guard data.count <= request.limit - request.buffer.count else {
            request.overflow = true; dataTask.cancel(); return
        }
        request.buffer.append(data)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        entry(task)?.peer = metrics.transactionMetrics.last?.remoteAddress
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let t = lock.withLock({ running.removeValue(forKey: task.taskIdentifier) }) else { return }
        if t.overflow { t.continuation.resume(throwing: AppFailure("响应过大，已停止下载")); return }
        if let error { t.continuation.resume(throwing: error); return }
        guard let r = task.response as? HTTPURLResponse, let url = r.url else {
            t.continuation.resume(throwing: AppFailure("网络没有响应")); return
        }
        t.continuation.resume(
            returning: Reply(bytes: t.buffer, url: url, status: r.statusCode, type: r.mimeType ?? "", peer: t.peer))
    }
}

struct Endpoint: Sendable {
    let platform: Service
    let session: String
    init(_ p: Service, session: String = "") { platform = p; self.session = session }
    func response(
        _ base: String, _ query: [String: String] = [:], headers: [String: String] = [:],
        body: Data? = nil, useAccount: Bool = false, limit: Int = 5 * 1024 * 1024
    ) async throws -> Reply {
        let url = try HTTP.address(base, query)
        var h = [
            "Referer": platform.root + "/", "Origin": platform.root, "Accept": "application/json, text/plain, */*",
        ]
        if useAccount && platform.owns(url.host) && platform.supportsLogin { h["Cookie"] = session }
        h.merge(headers) { _, new in new }
        return try await HTTP.shared.fetch(
            url, headers: h, body: body, limit: limit, redirect: { !useAccount || platform.owns($0.host) })
    }
    func api(
        _ base: String, _ query: [String: String] = [:], headers: [String: String] = [:],
        body: Data? = nil, useAccount: Bool = false
    ) async throws -> JSON {
        try await response(base, query, headers: headers, body: body, useAccount: useAccount).json()
    }

    static func resolveJump(_ value: String, fallback: Service?) async throws -> Room? {
        if let found = Room.jump(value) { return found }
        if let item = value.captures(
            #"(?i)https?://((?:v\.douyin\.com|v\.kuaishou\.com|www\.kuaishou\.com/f|b23\.tv)/[A-Za-z0-9_-]+)"#)?
            .first,
            let url = ("https://" + item + "/").https
        {
            let allowed = { (url: URL) in
                Service.douyin.owns(url.host) || Service.kuaishou.owns(url.host) || Service.bilibili.owns(url.host)
                    || ["webcast.amemv.com", "www.iesdouyin.com", "b23.tv"].contains(url.host)
            }
            let result = try await HTTP.shared.fetch(url, limit: 3 * 1024 * 1024, redirect: allowed)
            if let target = Room.jump(result.url.absoluteString) { return target }
            throw AppFailure("分享链接没有指向直播间")
        }
        return Room.jump(value, defaultPlatform: fallback)
    }
}
