import Foundation
import Network

/// AVPlayer obtains all segments from an ephemeral, loopback-only listener.
/// The URL contains an unguessable per-playback identifier and an opaque route
/// index. Clients cannot submit arbitrary URLs. This keeps CDN headers out of
/// local requests and lets recording reuse exactly the bytes already received.
actor HLSRelay {
    struct Route: Hashable, Sendable {
        let url: URL
        var manifest = false
        var map = false
        var sequence: Int?
        var part: Int?
        var independent = false
        var initURL: URL?
        var protected = false
    }
    struct Resource {
        let body: Data
        let type: String
    }
    private let source: Source
    private let secret = UUID().uuidString
    private var paths = [String: Route]()
    private var names = [Route: String]()
    private var ticket = 0
    private var used = [String: Int]()
    private var server: NWListener?
    private var clients = [ObjectIdentifier: NWConnection]()
    private var loading = [URL: Task<Reply, Error>]()
    private var prefix = ""
    private var archive: HLSArchive?
    private var initialization: (URL, Data)?
    private var byteCount = 0
    private var peer = ""
    private var requestCount = 0
    private var errorCount = 0
    private var active = true
    private let queue = DispatchQueue(label: "PureStream.hls", qos: .userInitiated)
    init(source: Source) { self.source = source }

    func open() async throws -> URL {
        let settings = NWParameters.tcp
        settings.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        settings.requiredInterfaceType = .loopback
        let listener = try NWListener(using: settings)
        server = listener
        listener.newConnectionHandler = { [weak self] client in
            Task { await self?.serve(client) }
        }
        let port: UInt16 = try await withCheckedThrowingContinuation { c in
            listener.stateUpdateHandler = { [weak listener] state in
                guard let listener else { return }
                switch state {
                case .ready:
                    listener.stateUpdateHandler = nil
                    c.resume(returning: listener.port?.rawValue ?? 0)
                case .failed, .cancelled:
                    listener.stateUpdateHandler = nil
                    c.resume(throwing: AppFailure("无法建立本地 HLS 播放通道"))
                default: break
                }
            }
            listener.start(queue: queue)
        }
        guard active, port != 0 else { throw CancellationError() }
        prefix = "http://127.0.0.1:\(port)/\(secret)/"
        let path = route(Route(url: source.url, manifest: true))
        guard let url = URL(string: path) else { throw AppFailure("HLS 播放地址无效") }
        return url
    }
    func stats() -> (Int, String, Int, Int) { (byteCount, peer, requestCount, errorCount) }
    func begin(_ room: Room, output: URL? = nil, didWrite: @escaping @Sendable () -> Void = {}) {
        if archive == nil { archive = HLSArchive(room: room, output: output, didWrite: didWrite) }
    }
    func finish() async -> CaptureResult {
        guard let current = archive else { return CaptureResult(file: nil, warning: "未开始录像") }
        archive = nil
        return await current.finish()
    }
    func close() async {
        active = false
        server?.cancel()
        server = nil
        for task in loading.values { task.cancel() }
        for client in clients.values { client.cancel() }
        clients.removeAll()
        paths.removeAll()
        names.removeAll()
        used.removeAll()
        initialization = nil
        if archive != nil { _ = await finish() }
    }
    private func route(_ item: Route) -> String {
        if let key = names[item] { used[key] = ticket; return prefix + key }
        ticket += 1
        let suffix =
            item.manifest
            ? "m3u8"
            : item.map
                ? "mp4" : ["m4s", "mp4", "aac", "vtt"].contains(item.url.pathExtension) ? item.url.pathExtension : "ts"
        let key = "\(ticket).\(suffix)"
        paths[key] = item
        names[item] = key
        used[key] = ticket
        if paths.count > 1024 {
            let victims = used.sorted { $0.value < $1.value }.prefix(256)
            for (old, _) in victims {
                guard let value = paths[old], value.url != source.url else { continue }
                paths.removeValue(forKey: old)
                used.removeValue(forKey: old)
                names.removeValue(forKey: value)
            }
        }
        return prefix + key
    }
    private func absolute(_ string: String, base: URL) throws -> URL {
        guard let url = URL(string: string, relativeTo: base)?.absoluteURL, url.user == nil && url.password == nil
        else {
            throw AppFailure("无效的 HLS 分片")
        }
        #if TESTING
        if source.url.isFileURL, url.isFileURL,
            url.standardizedFileURL.deletingLastPathComponent()
                == source.url.standardizedFileURL.deletingLastPathComponent()
        {
            return url
        }
        #endif
        guard url.scheme == "https", let host = url.host, host.contains("."), host.lowercased() != "localhost",
            !host.hasSuffix(".local"), !host.allSatisfy({ $0.isNumber || $0 == "." })
        else { throw AppFailure("不受支持的 HLS 来源") }
        return url
    }

    private func rewrite(_ text: String, base: URL) throws -> Data {
        guard text.hasPrefix("#EXTM3U") else { throw AppFailure("没有收到 HLS 列表") }
        var index = 0, child = false, media = false, encrypted = false, ranged = false
        var map: URL?
        var ordinal = 0, counts = [Int: Int]()
        var output = ""
        output.reserveCapacity(text.utf8.count)
        let lines = text.split(whereSeparator: \.isNewline)
        guard lines.count < 20000 else { throw AppFailure("HLS 列表过大") }
        for raw in lines {
            var line = String(raw).trimmed
            guard !line.isEmpty else { continue }
            if line.hasPrefix("#EXT-X-MEDIA-SEQUENCE:") {
                guard let n = Int(line.split(separator: ":").last ?? ""), n >= 0, n < Int.max - 20000 else {
                    throw AppFailure("无效的 HLS 分片序号")
                }
                index = n
            }
            if line.hasPrefix("#EXT-X-SKIP:") {
                let skip = Int(Playlist.attributes(line)["SKIPPED-SEGMENTS"] ?? "") ?? 0
                guard (0...100000).contains(skip), index < Int.max - 20000 - skip else {
                    throw AppFailure("无效的 HLS 增量序号")
                }
                index += skip
            }
            if line.hasPrefix("#EXT-X-STREAM-INF:") { child = true }
            if line.hasPrefix("#EXTINF:") { media = true }
            if line.hasPrefix("#EXT-X-BYTERANGE:") { ranged = true }
            if line.hasPrefix("#EXT-X-KEY:") { encrypted = Playlist.attributes(line)["METHOD"] != "NONE" }
            if line.hasPrefix("#") {
                if line.contains("URI=\""), let a = line.range(of: "URI=\""),
                    let b = line[a.upperBound...].firstIndex(of: "\"")
                {
                    let original = String(line[a.upperBound..<b])
                    if !original.hasPrefix("data:") && !original.hasPrefix("skd:") {
                        let resource = try absolute(original, base: base)
                        let isMap = line.hasPrefix("#EXT-X-MAP:")
                        let isChild =
                            line.hasPrefix("#EXT-X-MEDIA:") || line.hasPrefix("#EXT-X-I-FRAME-STREAM-INF:")
                            || line.hasPrefix("#EXT-X-RENDITION-REPORT:")
                        if isMap { map = resource }
                        let isPart = line.hasPrefix("#EXT-X-PART:")
                        let fields = isPart ? Playlist.attributes(line) : [:]
                        let local = route(
                            Route(
                                url: resource, manifest: isChild, map: isMap, sequence: isPart ? index : nil,
                                part: isPart ? ordinal : nil, independent: fields["INDEPENDENT"] == "YES",
                                initURL: isPart ? map : nil,
                                protected: encrypted || fields["BYTERANGE"] != nil))
                        if isPart { ordinal += 1 }
                        line.replaceSubrange(a.upperBound..<b, with: local)
                    }
                }
            } else {
                let remote = try absolute(line, base: base)
                let item = Route(
                    url: remote, manifest: child, sequence: media ? index : nil, initURL: map,
                    protected: encrypted || ranged)
                line = route(item)
                if media {
                    if ordinal > 0 { counts[index] = ordinal }
                    ordinal = 0
                    index += 1
                }
                media = false
                child = false
                ranged = false
            }
            output += line + "\n"
        }
        archive?.completedParts(counts)
        return Data(output.utf8)
    }

    private func request(_ url: URL) async throws -> Reply {
        if let task = loading[url] { return try await task.value }
        let referer = source.referer
        let task = Task<Reply, Error> {
            #if TESTING
            if url.isFileURL {
                return Reply(bytes: try Data(contentsOf: url), url: url, status: 200, type: "", peer: "fixture")
            }
            #endif
            return try await HTTP.shared.fetch(url, headers: ["Referer": referer], timeout: 12, limit: 24 * 1024 * 1024)
        }
        loading[url] = task
        defer { loading.removeValue(forKey: url) }
        let reply = try await task.value
        byteCount += reply.bytes.count
        requestCount += 1
        if let ip = reply.peer { peer = ip }
        return reply
    }
    private func resource(_ route: Route) async throws -> Resource {
        if let n = route.sequence { archive?.reserve(n) }
        if route.map, let cached = initialization, cached.0 == route.url {
            return Resource(body: cached.1, type: "video/mp4")
        }
        let response = try await request(route.url)
        guard active else { throw CancellationError() }
        if route.manifest || response.bytes.prefix(7) == Data("#EXTM3U".utf8) {
            let data = try rewrite(response.text, base: response.url)
            return Resource(body: data, type: "application/vnd.apple.mpegurl")
        }
        if route.map { initialization = (route.url, response.bytes) }
        if let archive, let n = route.sequence {
            var map: Data?
            if let url = route.initURL {
                if initialization?.0 != url {
                    let data = try await request(url)
                    initialization = (url, data.bytes)
                }
                map = initialization?.1
            }
            if self.archive === archive {
                archive.receive(
                    response.bytes, sequence: n, map: map, protected: route.protected, part: route.part,
                    independent: route.independent)
            }
        }
        let type =
            route.map || route.initURL != nil
            ? "video/mp4"
            : response.type.isEmpty || response.type == "application/octet-stream" ? "video/mp2t" : response.type
        return Resource(body: response.bytes, type: type)
    }
    private func serve(_ client: NWConnection) {
        guard active && clients.count < 12 else { client.cancel(); return }
        let id = ObjectIdentifier(client)
        clients[id] = client
        client.stateUpdateHandler = { [weak self] state in
            switch state {
            case .cancelled, .failed: Task { await self?.remove(id) }
            default: break
            }
        }
        client.start(queue: queue)
        queue.asyncAfter(deadline: .now() + 20) { [weak client] in client?.cancel() }
        receive(client, initial: Data())
    }
    private func remove(_ id: ObjectIdentifier) { clients.removeValue(forKey: id) }
    private func receive(_ client: NWConnection, initial: Data) {
        client.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] bytes, _, done, err in
            guard err == nil, let bytes, !bytes.isEmpty, initial.count + bytes.count <= 16384 else {
                client.cancel(); return
            }
            let data = initial + bytes
            Task {
                if data.range(of: Data("\r\n\r\n".utf8)) != nil {
                    await self?.respond(client, String(decoding: data, as: UTF8.self))
                } else if !done {
                    await self?.receive(client, initial: data)
                } else {
                    client.cancel()
                }
            }
        }
    }
    private func respond(_ client: NWConnection, _ request: String) async {
        let line = request.prefix(while: { !$0.isNewline }).split(separator: " ")
        guard line.count == 3, line[0] == "GET" || line[0] == "HEAD" else { client.cancel(); return }
        let parts = line[1].prefix(while: { $0 != "?" }).split(separator: "/")
        guard parts.count == 2, parts[0] == secret, let entry = paths[String(parts[1])] else { client.cancel(); return }
        used[String(parts[1])] = ticket
        do {
            let data = try await resource(entry)
            var bytes = data.body, extra = "", status = "200 OK"
            if let fields = request.captures(#"(?i)\r\nRange: *bytes=(\d+)-(\d*)"#), let from = Int(fields[0]),
                from < bytes.count
            {
                let last = min(Int(fields[1]) ?? bytes.count - 1, bytes.count - 1)
                guard last >= from else { client.cancel(); return }
                extra = "Content-Range: bytes \(from)-\(last)/\(bytes.count)\r\n"
                bytes = bytes[from...last]
                status = "206 Partial Content"
            }
            let header =
                "HTTP/1.1 \(status)\r\nContent-Type: \(data.type)\r\nCache-Control: no-store\r\nAccept-Ranges: bytes\r\n\(extra)Content-Length: \(bytes.count)\r\nConnection: close\r\n\r\n"
            client.send(content: Data(header.utf8), completion: .idempotent)
            client.send(
                content: line[0] == "HEAD" ? nil : bytes, contentContext: .finalMessage, isComplete: true,
                completion: .contentProcessed { _ in client.cancel() })
        } catch {
            errorCount += 1
            client.send(
                content: Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8),
                completion: .contentProcessed { _ in client.cancel() })
        }
    }
}
