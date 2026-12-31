import Foundation

/// Runs on the HLS relay actor. Store completed, independent media segments
/// once. Order by playlist sequence, even when AVPlayer issues parallel reads.
final class HLSArchive {
    private var file: FileHandle?
    private var location: URL?
    private var next: Int?
    private var queue = [Int:Data]()
    private var queuedBytes = 0
    private var warning: String?
    private var initData: Data?
    private var written = 0
    private var stopped = false
    let room: Room
    let output: URL?
    private let didWrite: @Sendable ()->Void
    init(room: Room, output: URL? = nil,didWrite: @escaping @Sendable ()->Void = {}) {
        self.didWrite = didWrite
        self.room = room
        self.output = output
    }
    func receive(_ data: Data, sequence: Int, map: Data?, protected: Bool) {
        guard !stopped, !data.isEmpty else { return }
        if protected { stop("这条线路不支持录像"); return }
        if let next, sequence < next { return }
        if queue[sequence] != nil { return }
        do {
            if file == nil {
                let ts = map == nil && data.first == 0x47
                guard ts || map != nil else { stop("该 HLS 线路缺少初始化数据，请切换线路"); return }
                let url = try output ?? CaptureResult.nextFile(room,ext:ts ? "ts" : "mp4")
                guard !FileManager.default.fileExists(atPath:url.path),
                      FileManager.default.createFile(atPath:url.path,contents:nil,attributes:[.posixPermissions:0o600]) else {
                    throw AppFailure("无法创建录像")
                }
                location = url
                file = try FileHandle(forWritingTo:url)
                initData = map
                if let map { try file?.write(contentsOf:map) }
                next = sequence
            }
            guard initData == map else { stop("初始化信息发生变化，已保留之前的录像"); return }
            if queuedBytes + data.count > 24*1024*1024 || queue.count >= 8 {
                warning = "部分直播分片缺失，已保留完整分片"
                next = min(queue.keys.min() ?? sequence,sequence)
                try drain(force:true)
                next = sequence
            }
            queue[sequence] = data
            queuedBytes += data.count
            try drain(force:false)
        } catch { stop("录像写入中断，请检查可用空间") }
    }
    private func drain(force: Bool) throws {
        while let n = next {
            if let part = queue.removeValue(forKey:n) {
                queuedBytes -= part.count
                try file?.write(contentsOf:part)
                if written == 0 { didWrite() }
                written += part.count
                next = n+1
            } else if force, let available = queue.keys.min() {
                warning = "录像可能缺少部分分片"
                next = available
            } else { break }
        }
    }
    private func stop(_ why: String) {
        stopped = true
        warning = why
        queue.removeAll()
        queuedBytes = 0
    }
    func finish() -> CaptureResult {
        stopped = true
        do {
            try drain(force:true)
            try file?.synchronize()
            try file?.close()
        } catch { warning = "录像收尾未正常完成" }
        file = nil
        if written == 0 { return CaptureResult(file:nil,warning:warning ?? "尚未收到完整分片，未生成录像") }
        return CaptureResult(file:location,warning:warning)
    }
    deinit { try? file?.close() }
}
