import Foundation

/// The relay submits already downloaded media in request order. Disk I/O
/// (including fsync at stop) must not block AVPlayer's next playlist request.
final class HLSArchive: @unchecked Sendable {
    private let worker = DispatchQueue(label: "PureStream.segments", qos: .utility)
    private let lock = NSLock()
    private var backlog = 0, jobs = 0, overrun = false
    private let output: SegmentFile

    init(room: Room, output: URL? = nil, didWrite: @escaping @Sendable () -> Void = {}) {
        self.output = SegmentFile(room: room, output: output, didWrite: didWrite)
    }
    func reserve(_ number: Int) {
        worker.async { [self] in output.reserve(number) }
    }
    func completedParts(_ counts: [Int: Int]) {
        if !counts.isEmpty { worker.async { [self] in output.completedParts(counts) } }
    }
    func receive(_ bytes: Data, sequence: Int, map: Data?, protected: Bool, part: Int? = nil, independent: Bool = false)
    {
        lock.withLock {
            guard jobs < 64, backlog + bytes.count <= 24 * 1024 * 1024 else { overrun = true; return }
            backlog += bytes.count
            jobs += 1
            worker.async { [self] in
                defer {
                    lock.withLock {
                        jobs -= 1; backlog -= bytes.count
                    }
                }
                output.receive(
                    bytes, sequence: sequence, map: map, protected: protected, part: part, independent: independent)
            }
        }
    }
    func finish() async -> CaptureResult {
        await withCheckedContinuation { continuation in
            worker.async { [self] in
                let result = output.finish(overrun: lock.withLock { overrun })
                continuation.resume(returning: result)
            }
        }
    }
}

/// A serial muxless writer. Full segments supersede pending LL-HLS parts.
/// Only a contiguous set of parts with a known final count can be committed.
private final class SegmentFile {
    private struct Block {
        var data: Data
        var map: Data?
        var independent: Bool
    }
    private let room: Room
    private let output: URL?
    private let didWrite: @Sendable () -> Void
    private var file: FileHandle?
    private var location: URL?
    private var next: Int?
    private var waiting = [Int: Block]()
    private var pieces = [Int: [Int: Block]]()
    private var expected = [Int: Int]()
    private var partialBytes = 0, queuedBytes = 0
    private var warning: String?
    private var initData: Data?
    private var written = 0
    private var stopped = false

    init(room: Room, output: URL?, didWrite: @escaping @Sendable () -> Void) {
        self.didWrite = didWrite
        self.room = room
        self.output = output
    }
    func reserve(_ n: Int) {
        if written == 0 { next = min(n, next ?? n) }
    }
    func completedParts(_ counts: [Int: Int]) {
        guard !stopped else { return }
        expected = counts
        for n in pieces.keys.sorted() {
            if let total = expected[n] { assemble(n, count: total) }
        }
    }
    private func discard(_ n: Int) {
        if let group = pieces.removeValue(forKey: n) {
            partialBytes -= group.values.reduce(0) { $0 + $1.data.count }
        }
    }
    private func assemble(_ n: Int, count: Int) {
        guard (1...256).contains(count), let group = pieces[n], group.count == count, let first = group[0] else {
            return
        }
        var data = Data()
        for i in 0..<count {
            guard let block = group[i], block.map == first.map else { return }
            data.append(block.data)
        }
        discard(n)
        accept(Block(data: data, map: first.map, independent: first.independent), n)
    }
    func receive(_ data: Data, sequence: Int, map: Data?, protected: Bool, part: Int?, independent: Bool) {
        guard !stopped, !data.isEmpty, waiting[sequence] == nil else { return }
        if protected { stop("该线路包含受保护的媒体或字节范围，无法直接录像"); return }
        if let next, written > 0 && sequence < next { return }
        if let part {
            guard part >= 0, part < 256, pieces[sequence]?[part] == nil else { return }
            if partialBytes + data.count > 12 * 1024 * 1024 || pieces.count > 5 {
                if let oldest = pieces.keys.min() { discard(oldest) }
                guard partialBytes + data.count <= 12 * 1024 * 1024 else { return }
            }
            partialBytes += data.count
            pieces[sequence, default: [:]][part] = Block(data: data, map: map, independent: independent)
            if let count = expected[sequence] { assemble(sequence, count: count) }
        } else {
            discard(sequence)
            accept(Block(data: data, map: map, independent: true), sequence)
        }
    }
    private func accept(_ block: Block, _ sequence: Int) {
        reserve(sequence)
        waiting[sequence] = block
        queuedBytes += block.data.count
        do { try drain(force: queuedBytes > 24 * 1024 * 1024 || waiting.count > 8) } catch { stop("录像写入中断，请检查可用空间") }
    }
    private func open(_ block: Block) throws {
        let ts = block.map == nil && block.data.first == 0x47
        guard ts || block.map != nil else { stop("该 HLS 线路缺少初始化数据，请切换线路"); return }
        let url = try output ?? CaptureResult.nextFile(room, ext: ts ? "ts" : "mp4")
        guard !FileManager.default.fileExists(atPath: url.path),
            FileManager.default.createFile(atPath: url.path, contents: nil, attributes: [.posixPermissions: 0o600])
        else {
            throw AppFailure("无法创建录像")
        }
        location = url
        file = try FileHandle(forWritingTo: url)
        initData = block.map
        if let map = block.map { try file?.write(contentsOf: map) }
    }
    private func drain(force: Bool) throws {
        while let n = next, !stopped {
            if let block = waiting.removeValue(forKey: n) {
                queuedBytes -= block.data.count
                next = n + 1
                if file == nil {
                    if !block.independent { continue }
                    try open(block)
                }
                guard !stopped, initData == block.map else {
                    if !stopped { stop("初始化信息发生变化，已保留之前的录像") }
                    return
                }
                try file?.write(contentsOf: block.data)
                if written == 0 { didWrite() }
                written += block.data.count
                for old in pieces.keys.sorted() where old <= n { discard(old) }
            } else if force, let available = waiting.keys.min() {
                if written > 0 { warning = "录像可能缺少部分分片" }
                next = available
            } else {
                break
            }
        }
    }
    private func stop(_ why: String) {
        stopped = true
        warning = why
        waiting.removeAll()
        pieces.removeAll()
    }
    func finish(overrun: Bool) -> CaptureResult {
        do {
            try drain(force: true)
            try file?.synchronize()
            try file?.close()
        } catch { warning = "录像收尾未正常完成" }
        stopped = true
        file = nil
        if written == 0 {
            if let location { try? FileManager.default.removeItem(at: location) }
            return CaptureResult(file: nil, warning: warning ?? "尚未收到完整分片，未生成录像")
        }
        return CaptureResult(file: location, warning: warning ?? (overrun ? "录像队列已满，部分分片未能写入" : nil))
    }
    deinit { try? file?.close() }
}
