import AVFoundation

struct CaptureResult: Sendable {
    let file: URL?
    let warning: String?
    var title: String { warning ?? file.map { "录像已保存 · \($0.lastPathComponent)" } ?? "没有录到有效视频" }
    static func nextFile(_ room: Room, ext: String) throws -> URL {
        try Paths.make(Paths.movies)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-dd HH.mm.ss"
        let clean = room.name.components(separatedBy: CharacterSet(charactersIn: "/:\\").union(.controlCharacters))
            .joined(separator: "-")
        let name =
            "\(formatter.string(from:Date())) \(room.platform.short) \(clean.prefix(30)) \(UUID().uuidString.prefix(5))"
        return Paths.movies.appendingPathComponent(name).appendingPathExtension(ext)
    }
}

/// Feed the original CoreMedia packets to an MP4 muxer. Writes never block the
/// transport delegate. Backpressure is bounded by bytes AND number of frames.
final class MovieCapture: @unchecked Sendable {
    private let queue = DispatchQueue(label: "PureStream.recorder", qos: .utility)
    private let lock = NSLock()
    private var pending = 0, pendingBytes = 0, closed = false, dropped = false, missingReference = false
    private let destination: URL
    private var writer: AVAssetWriter?
    private var video: AVAssetWriterInput?
    private var audio: AVAssetWriterInput?
    private var warning: String?
    private var needsKey = true
    private var wroteVideo = false
    private var origin: CMTime?
    private var activeVideo: CMFormatDescription?
    private var activeAudio: CMFormatDescription?
    private var lastAudio = CMTime.invalid, lastVideo = CMTime.invalid
    private var queued = [MediaFrame]()
    private var startupBytes = 0
    private var failed = false

    private let didWrite: @Sendable () -> Void
    init(file: URL, didWrite: @escaping @Sendable () -> Void = {}) {
        destination = file
        self.didWrite = didWrite
    }
    func offer(_ frame: MediaFrame, audioHint: CMAudioFormatDescription?) {
        lock.withLock {
            guard !closed else { return }
            if pending >= 480 || pendingBytes + frame.bytes > 12 * 1024 * 1024 {
                dropped = true
                if frame.video { missingReference = true }
                return
            }
            if missingReference && frame.video {
                if !frame.key { return }
                missingReference = false
            }
            pending += 1
            pendingBytes += frame.bytes
            queue.async { [self] in
                defer {
                    lock.withLock {
                        pending -= 1; pendingBytes -= frame.bytes
                    }
                }
                autoreleasepool { process(frame, audioHint: audioHint) }
            }
        }
    }
    private func process(_ frame: MediaFrame, audioHint: CMAudioFormatDescription?) {
        guard !failed else { return }
        if writer == nil {
            if queued.isEmpty && !(frame.video && frame.key) { return }
            // Some encoders place the AAC header immediately AFTER the first keyframe.
            queued.append(frame)
            startupBytes += frame.bytes
            if audioHint == nil && queued.count < 90 && startupBytes < 6 * 1024 * 1024 { return }
            start(audioHint)
            return
        }
        write(frame)
    }
    private func start(_ audioHint: CMAudioFormatDescription?) {
        guard let first = queued.first, let desc = first.format else { return }
        defer { queued.removeAll(); startupBytes = 0 }
        do {
            let output = try AVAssetWriter(outputURL: destination, fileType: .mp4)
            output.movieFragmentInterval = CMTime(seconds: 2, preferredTimescale: 1000)
            let v = AVAssetWriterInput(mediaType: .video, outputSettings: nil, sourceFormatHint: desc)
            v.expectsMediaDataInRealTime = true
            guard output.canAdd(v) else { throw AppFailure("无法保存此视频格式") }
            output.add(v)
            video = v
            activeVideo = desc
            if let a = audioHint {
                let input = AVAssetWriterInput(mediaType: .audio, outputSettings: nil, sourceFormatHint: a)
                input.expectsMediaDataInRealTime = true
                guard output.canAdd(input) else { throw AppFailure("无法保存此音频格式") }
                output.add(input)
                audio = input
                activeAudio = a
            }
            guard output.startWriting() else { throw AppFailure("无法开始录像，请检查可用空间") }
            output.startSession(atSourceTime: first.dts)
            origin = first.dts
            writer = output
            for sample in queued { write(sample) }
        } catch {
            failed = true
            warning = "无法写入录像，请检查剩余空间和文件权限"
        }
    }
    private func write(_ frame: MediaFrame) {
        guard !failed, let writer, writer.status == .writing, let origin, frame.dts >= origin else { return }
        let input = frame.video ? video : audio
        guard let input, frame.format == (frame.video ? activeVideo : activeAudio) else {
            if frame.video { failed = true }
            warning = "直播编码发生变化，已保留兼容片段"
            return
        }
        let last = frame.video ? lastVideo : lastAudio
        if last.isValid && frame.dts <= last { return }
        if frame.video && needsKey && !frame.key { return }
        if !input.isReadyForMoreMediaData {
            // Allow very short muxer stalls. The bounded queue isolates playback.
            for _ in 0..<20 {
                if input.isReadyForMoreMediaData || writer.status != .writing { break }
                Thread.sleep(forTimeInterval: 0.002)
            }
        }
        guard input.isReadyForMoreMediaData && input.append(frame.sample) else {
            if frame.video { needsKey = true }
            warning = "写入速度不足，录像可能有缺口"
            return
        }
        if frame.video {
            needsKey = false
            if !wroteVideo { wroteVideo = true; didWrite() }
            lastVideo = frame.dts
        } else {
            lastAudio = frame.dts
        }
    }
    func finish(_ completion: @escaping @Sendable (CaptureResult) -> Void) {
        lock.withLock {
            guard !closed else { return }
            closed = true
            let loss = dropped
            queue.async { [self] in
                if !queued.isEmpty && !failed { start(nil) }
                guard let writer, wroteVideo else {
                    writer?.cancelWriting()
                    completion(CaptureResult(file: nil, warning: warning ?? "尚未收到视频关键帧"))
                    return
                }
                let problem = warning ?? (loss ? "写入队列已满，录像可能有缺口" : nil)
                if writer.status != .writing {
                    completion(CaptureResult(file: nil, warning: "磁盘写入失败，请检查录像文件夹中的片段"))
                    return
                }
                video?.markAsFinished()
                audio?.markAsFinished()
                writer.finishWriting { [self] in
                    // Return to the serial owner before reading final writer state.
                    self.queue.async {
                        let complete = self.writer?.status == .completed
                        self.writer = nil
                        completion(
                            CaptureResult(
                                file: complete ? self.destination : nil,
                                warning: complete ? problem : "录像未正常完成，请检查录像文件夹中的片段"))
                    }
                }
            }
        }
    }
}
