import AVFoundation
import VideoToolbox

struct PlaybackStats: Equatable, Sendable {
    var size = ""
    var codec = ""
    var decoder = ""
    var audio = ""
    var bytesPerSecond = 0.0
    var fps = 0.0
    var outputFPS: Double?
    var displayed = 0
    var reportedFrames = 0
    var frameDelay = 0.0
    var rate = 1.0
    var totalBytes = 0
    var videoFrames = 0
    var audioFrames = 0
    var dropped = 0
    var buffer = 0.0
    var playing = false
    var peer = ""
    var started = Date()
    var firstFrame = 0.0
    var error: String?
    var speed: String {
        bytesPerSecond >= 1048576
            ? String(format: "%.1f MiB/s", bytesPerSecond / 1048576)
            : String(format: "%.0f KiB/s", bytesPerSecond / 1024)
    }
}

/// A small presentation queue for streams with decode-order B frames.
/// VideoToolbox returns IOSurfaces. No pixel readback or format conversion.
// All calls are confined to FLVPlayback's serial queue. The decoder is
// synchronous (no temporal/asynchronous flags), including its output callback.
private final class OrderedVideo: @unchecked Sendable {
    private let software: Bool
    private var buffered = [(time: CMTime, sample: CMSampleBuffer)]()
    private var depth = 8
    private var lowerOffset = CMTime.zero
    private var last = CMTime.invalid
    private var decodingFailed = false
    private var session: VTDecompressionSession?
    private var format: CMFormatDescription?
    private var output: CMVideoFormatDescription?
    private let renderer: AVSampleBufferVideoRenderer
    init(_ renderer: AVSampleBufferVideoRenderer, software: Bool) {
        self.renderer = renderer
        self.software = software
    }
    deinit { reset() }
    func reset() {
        if let session { VTDecompressionSessionInvalidate(session) }
        session = nil
        format = nil
        output = nil
        buffered.removeAll()
        lowerOffset = .zero
        last = .invalid
        decodingFailed = false
    }

    private func display(until bound: CMTime) {
        while let first = buffered.first, first.time <= bound || buffered.count > depth {
            buffered.removeFirst()
            if last.isValid && first.time <= last { continue }
            last = first.time
            renderer.enqueue(first.sample)
        }
    }
    func render(_ frame: MediaFrame) throws {
        guard let desc = frame.format else { return }
        if format != desc {
            reset()
            var s: VTDecompressionSession?
            let spec: [CFString: Any] = [kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: !software]
            let attrs: [CFString: Any] = [
                kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any],
                kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            ]
            let err = VTDecompressionSessionCreate(
                allocator: kCFAllocatorDefault, formatDescription: desc,
                decoderSpecification: spec as CFDictionary, imageBufferAttributes: attrs as CFDictionary,
                outputCallback: nil, decompressionSessionOut: &s)
            guard err == noErr, let s else { throw AppFailure(software ? "该线路没有软件解码器，请切回硬解优先" : "无法启动视频解码器，请切换线路") }
            let size = CMVideoFormatDescriptionGetDimensions(desc)
            depth = (32 * 1024 * 1024 / max(1, Int(size.width) * Int(size.height) * 3 / 2)).clipped(3...12)
            if #available(macOS 14.4, *) { renderer.presentationTimeExpectation = .monotonicallyIncreasing }
            session = s
            format = desc
        }
        guard let session else { return }
        if frame.key { display(until: .positiveInfinity) }
        // Both asynchronous and temporal processing flags are off. The
        // callback completes before DecodeFrame returns on this serial queue.
        let err = VTDecompressionSessionDecodeFrame(session, sampleBuffer: frame.sample, flags: [], infoFlagsOut: nil) {
            [weak self] status, _, image, time, duration in
            guard let self else { return }
            guard status == noErr, let image else { self.decodingFailed = true; return }
            if self.output == nil {
                CMVideoFormatDescriptionCreateForImageBuffer(
                    allocator: kCFAllocatorDefault, imageBuffer: image, formatDescriptionOut: &self.output)
            }
            guard let output = self.output else { return }
            var timing = CMSampleTimingInfo(duration: duration, presentationTimeStamp: time, decodeTimeStamp: .invalid)
            var buffer: CMSampleBuffer?
            if CMSampleBufferCreateReadyWithImageBuffer(
                allocator: kCFAllocatorDefault, imageBuffer: image, formatDescription: output,
                sampleTiming: &timing, sampleBufferOut: &buffer) == noErr, let buffer
            {
                let index = self.buffered.firstIndex { $0.time > time } ?? self.buffered.count
                self.buffered.insert((time, buffer), at: index)
            } else {
                self.decodingFailed = true
            }
        }
        if err != noErr || decodingFailed { throw AppFailure("视频解码失败，请切换解码方式") }
        lowerOffset = min(lowerOffset, frame.pts - frame.dts)
        display(until: frame.dts + lowerOffset)
    }
}

/// One FLV connection per room. Network callbacks, timeline and renderer queues
/// are confined to a single dispatch queue. The UI reads one compact snapshot/s.
final class FLVPlayback: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    let layer: AVSampleBufferDisplayLayer
    private let queue = DispatchQueue(label: "PureStream.flv", qos: .userInitiated)
    private let clock = AVSampleBufferRenderSynchronizer()
    private let audio = AVSampleBufferAudioRenderer()
    private let video: AVSampleBufferVideoRenderer
    private let ordered: OrderedVideo?
    private let software: Bool
    private var positiveCompositionTime = true
    private var recover = true
    func setRecovery(_ value: Bool) {
        queue.async { [self] in recover = value }
    }
    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var displayGeneration = 0
    private var visibleFrame = false
    private var source: Source?
    private var parser = FLVDemux()
    private var recorder: MovieCapture?
    private var stats = PlaybackStats()
    private var waiting = true, running = false, videoEnabled = true, stopped = false
    private var primed = false, suspended = false
    private var received = 0, submitted = 0
    private var maxPTS = 0.0, lastTick = ProcessInfo.processInfo.systemUptime
    private var startTime = ProcessInfo.processInfo.systemUptime
    private var suppressUntilKey = true
    private var tickTimer: DispatchSourceTimer?
    private var lastVideo = 0.0, lastBytes = 0.0
    private var lastMetrics: (frames: Int, drops: Int, time: Double)?
    private var measuring = false
    private var observedDrops = 0
    private var observedFrames = 0
    #if TESTING
    private var catchUp = true
    func setCatchUp(_ value: Bool) { queue.async { [self] in catchUp = value } }
    #else
    private let catchUp = true
    #endif
    private var pending: [MediaFrame] = []
    private var pendingBytes = 0
    private var draining = false
    private var refreshing = false
    private var paused = false
    private var onStats: @Sendable (PlaybackStats) -> Void
    private var onRenew: @Sendable () -> Void

    @MainActor init(
        layer: AVSampleBufferDisplayLayer, software: Bool, volume: Float,
        onStats: @escaping @Sendable (PlaybackStats) -> Void,
        onRenew: @escaping @Sendable () -> Void
    ) {
        self.layer = layer
        self.video = layer.sampleBufferRenderer
        self.software = software
        self.ordered = software ? OrderedVideo(layer.sampleBufferRenderer, software: true) : nil
        self.onStats = onStats
        self.onRenew = onRenew
        super.init()
        clock.addRenderer(video)
        clock.addRenderer(audio)
        clock.delaysRateChangeUntilHasSufficientMediaData = false
        audio.volume = volume
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 14
        config.timeoutIntervalForResource = 7 * 24 * 3600
        let delegate = OperationQueue()
        delegate.underlyingQueue = queue
        delegate.maxConcurrentOperationCount = 1
        delegate.qualityOfService = .userInitiated
        session = URLSession(configuration: config, delegate: self, delegateQueue: delegate)
    }

    func start(_ source: Source) {
        queue.async { [self] in
            guard !stopped else { return }
            if tickTimer == nil {
                let timer = DispatchSource.makeTimerSource(queue: queue)
                timer.schedule(deadline: .now() + 1, repeating: 1, leeway: .milliseconds(120))
                timer.setEventHandler { [weak self] in self?.tick() }
                timer.resume()
                tickTimer = timer
            }
            connect(source)
        }
    }
    private func connect(_ next: Source) {
        let resume = self.source != nil
        positiveCompositionTime = true
        task?.cancel()
        task = nil
        if resume {
            parser = FLVDemux(replacing: parser)
            // Do not count an old visible frame as a successful reconnection.
            // A healthy, still-buffered renderer may keep draining in place.
            displayGeneration += 1
            visibleFrame = false
            primed = false
            stats.playing = false
            if !running || clock.currentTime().seconds - maxPTS > 0.25 { resetTimeline() }
        }
        refreshing = false
        suspended = false
        source = next
        updateDiscard()
        waiting = true
        suppressUntilKey = true
        lastBytes = ProcessInfo.processInfo.systemUptime
        lastVideo = lastBytes
        stats.error = nil
        var req = URLRequest(url: next.url)
        req.setValue(HTTP.agent, forHTTPHeaderField: "User-Agent")
        req.setValue(next.referer, forHTTPHeaderField: "Referer")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        task = session?.dataTask(with: req)
        task?.resume()
    }
    func setVolume(_ level: Float) { queue.async { [self] in audio.volume = level } }
    private func updateDiscard() {
        parser.discardVideoPayload = (!videoEnabled || paused) && recorder == nil
    }
    func setVideo(_ enabled: Bool) {
        queue.async { [self] in
            guard enabled != videoEnabled else { return }
            displayGeneration += 1
            visibleFrame = false
            primed = false
            videoEnabled = enabled
            updateDiscard()
            suppressUntilKey = true
            lastVideo = ProcessInfo.processInfo.systemUptime
            if !enabled {
                video.stopRequestingMediaData()
                audio.stopRequestingMediaData()
                pending.removeAll { $0.video }
                pendingBytes = pending.reduce(0) { $0 + $1.bytes }
                video.flush(removingDisplayedImage: true, completionHandler: nil)
                ordered?.reset()
                draining = true
                drain()
            }
        }
    }
    func pauseWhileRecording(_ pause: Bool) {
        queue.async { [self] in
            paused = pause
            updateDiscard()
            resetTimeline()
            if !pause { lastVideo = ProcessInfo.processInfo.systemUptime }
        }
    }
    func record(to file: URL, didWrite: @escaping @Sendable () -> Void = {}) {
        queue.async { [self] in
            if !stopped && recorder == nil {
                recorder = MovieCapture(file: file, didWrite: didWrite)
                updateDiscard()
            }
        }
    }
    func stopRecording(_ done: @escaping @Sendable (CaptureResult) -> Void) {
        queue.async { [self] in
            guard let current = recorder else { done(CaptureResult(file: nil, warning: "没有正在进行的录像")); return }
            recorder = nil
            updateDiscard()
            current.finish(done)
        }
    }
    func stop() {
        queue.async { [self] in
            guard !stopped else { return }
            stopped = true
            displayGeneration += 1
            tickTimer?.cancel()
            tickTimer = nil
            task?.cancel()
            task = nil
            session?.invalidateAndCancel()
            session = nil
            resetTimeline()
            recorder?.finish { _ in }
            recorder = nil
        }
    }
    private func observeFirstImage(_ generation: Int, tries: Int = 0) {
        guard #available(macOS 14.4, *) else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) { [weak self] in
            guard let self else { return }
            let ready = self.layer.isReadyForDisplay
            self.queue.async {
                guard generation == self.displayGeneration && !self.stopped && self.videoEnabled else { return }
                if ready {
                    self.visibleFrame = true
                    if self.stats.firstFrame == 0 {
                        self.stats.firstFrame = ProcessInfo.processInfo.systemUptime - self.startTime
                    }
                    self.stats.playing = true
                    self.onStats(self.stats)
                } else if tries < 124 {
                    self.observeFirstImage(generation, tries: tries + 1)
                } else {
                    self.fail("没有可显示的视频帧，请尝试兼容解码或其他线路")
                }
            }
        }
    }
    private func resetTimeline() {
        displayGeneration += 1
        visibleFrame = false
        clock.rate = 0
        video.stopRequestingMediaData()
        audio.stopRequestingMediaData()
        draining = false
        pending.removeAll()
        pendingBytes = 0
        video.flush(removingDisplayedImage: true, completionHandler: nil)
        audio.flush()
        ordered?.reset()
        running = false
        primed = false
        suppressUntilKey = true
        stats.playing = false
        if suspended { task?.resume(); suspended = false }
    }
    private func fail(_ message: String) {
        guard !stopped && stats.error == nil else { return }
        stats.error = message
        stats.playing = false
        task?.cancel()
        task = nil
        onStats(stats)
    }
    private func enqueue(_ frame: MediaFrame) throws {
        recorder?.offer(frame, audioHint: parser.audioFormat)
        maxPTS = max(maxPTS, frame.pts.seconds)
        if frame.video { lastVideo = ProcessInfo.processInfo.systemUptime }
        if paused { return }
        if frame.video && !videoEnabled { return }
        if waiting && (frame.video || !videoEnabled) {
            // The first response may arrive long after connect(). Re-anchor
            // late media on arrival rather than submitting a whole stream
            // behind the playback clock. The recorder keeps its own timeline.
            if running && frame.dts.seconds - clock.currentTime().seconds < 0.12 { resetTimeline() }
            waiting = false
        }
        if frame.video && suppressUntilKey {
            guard frame.key else { return }
            suppressUntilKey = false
        }
        if !running {
            if !frame.video && videoEnabled && parser.videoFormat != nil { return }
            let now = CMClockGetTime(CMClockGetHostTimeClock())
            let at = CMTimeAdd(now, CMTime(value: 350, timescale: 1000))
            clock.setRate(1, time: frame.dts, atHostTime: at)
            running = true
        }
        if pending.isEmpty && ready(frame) { try render(frame); return }
        guard pending.count < 960 && pendingBytes + frame.bytes <= 12 * 1024 * 1024 else {
            stats.dropped += 1
            resetTimeline()
            return
        }
        pending.append(frame)
        pendingBytes += frame.bytes
        if !draining { awaitReady() }
        if (pending.count > 250 || pendingBytes > 6 * 1024 * 1024) && !suspended && recorder == nil {
            task?.suspend()
            suspended = true
        }
    }
    private func ready(_ frame: MediaFrame) -> Bool {
        frame.video ? video.isReadyForMoreMediaData : audio.isReadyForMoreMediaData
    }
    private func awaitReady() {
        guard let first = pending.first else { return }
        draining = true
        let waitingForVideo = first.video
        let renderer: AVQueuedSampleBufferRendering = waitingForVideo ? video : audio
        renderer.requestMediaDataWhenReady(on: queue) { [weak self] in
            guard let self else { return }
            if waitingForVideo { self.video.stopRequestingMediaData() } else { self.audio.stopRequestingMediaData() }
            self.drain()
        }
    }
    private func drain() {
        guard !stopped, draining else { return }
        draining = false
        var i = 0
        do {
            while i < pending.count && ready(pending[i]) {
                try render(pending[i])
                pendingBytes -= pending[i].bytes
                i += 1
            }
        } catch { fail(error.localizedDescription); return }
        if i > 0 { pending.removeFirst(i) }
        if suspended && pending.count < 100 && pendingBytes < 3 * 1024 * 1024 { task?.resume(); suspended = false }
        if !pending.isEmpty { awaitReady() }
    }
    private func render(_ frame: MediaFrame) throws {
        if frame.video {
            guard videoEnabled else { return }
            if let ordered {
                try ordered.render(frame)
            } else {
                // Decode timestamps increase even when presentation order
                // changes (B frames). PTS is not necessarily monotonic. Give
                // AVFoundation the lower bound, never the latest frame's PTS.
                if #available(macOS 14.4, *), positiveCompositionTime {
                    if frame.pts >= frame.dts {
                        video.presentationTimeExpectation = .minimumUpcoming(frame.dts)
                    } else {
                        positiveCompositionTime = false
                        video.presentationTimeExpectation = .none
                    }
                }
                video.enqueue(frame.sample)
            }
            submitted += 1
            stats.videoFrames += 1
        } else {
            audio.enqueue(frame.sample)
            stats.audioFrames += 1
        }
        if !primed && !waiting && (frame.video || !videoEnabled) {
            primed = true
            if frame.video { observeFirstImage(displayGeneration) }
            stats.size = "\(parser.dimensions.width) × \(parser.dimensions.height)"
            stats.codec = parser.codec
            stats.decoder = software ? "软件兼容 · VideoToolbox" : "系统优先 · AVFoundation"
        }
    }

    private func tick() {
        guard !stopped && stats.error == nil else { return }
        let now = ProcessInfo.processInfo.systemUptime, gap = max(0.01, now - lastTick)
        stats.bytesPerSecond = Double(received) / gap
        stats.fps = Double(submitted) / gap
        received = 0
        submitted = 0
        lastTick = now
        if parser.channels > 0 { stats.audio = "AAC · \(parser.sampleRate) Hz · \(parser.channels) 声道" }
        if running && !paused {
            let available = maxPTS - clock.currentTime().seconds
            stats.buffer = max(0, available)
            if video.status == .failed || video.requiresFlushToResumeDecoding { fail("视频解码中断，请切换解码方式或线路"); return }
            if audio.status == .failed { fail("音频解码中断，请切换线路"); return }
            if #unavailable(macOS 14.4) { visibleFrame = video.status == .rendering && stats.videoFrames > 0 }
            if (visibleFrame || !videoEnabled) && stats.firstFrame == 0 { stats.firstFrame = now - startTime }
            stats.playing = !waiting && primed && available > -0.35 && (visibleFrame || !videoEnabled)
            if catchUp && available > 1.65 && clock.rate == 1 { clock.rate = 1.04 }
            if available < 0.65 && clock.rate > 1 { clock.rate = 1 }
            stats.rate = Double(clock.rate)
            if videoEnabled && visibleFrame { reportFrames() } else { lastMetrics = nil; stats.outputFPS = nil }
            if available < -0.9 && !refreshing { resetTimeline() }
        }
        if !suspended && !refreshing {
            let stalled = now - lastBytes > (waiting ? 12 : 3.5) && (stats.buffer < 0.5 || !running)
            let missing = !paused && videoEnabled && now - lastVideo > 10
            let expiring = (source?.expires?.timeIntervalSinceNow ?? 300) < 18
            if recover || recorder != nil {
                if stalled || missing || expiring {
                    refreshing = true
                    onRenew()
                }
            } else if stalled || missing {
                fail("当前线路中断")
                return
            }
        }
        onStats(stats)
    }

    private func reportFrames() {
        guard #available(macOS 14.4, *), !measuring else { return }
        measuring = true
        video.loadVideoPerformanceMetrics { [weak self] item in
            let total = item?.totalNumberOfFrames, dropped = item?.numberOfDroppedFrames,
                delay = item?.totalAccumulatedFrameDelay
            self?.queue
                .async { [weak self] in
                    guard let self else { return }
                    self.measuring = false
                    guard let total, let dropped, !self.stopped else { return }
                    let now = ProcessInfo.processInfo.systemUptime
                    let reset = total < self.observedFrames || dropped < self.observedDrops
                    let delta = total - (reset ? 0 : self.observedFrames)
                    let missed = dropped - (reset ? 0 : self.observedDrops)
                    self.stats.dropped += missed
                    self.stats.reportedFrames += delta
                    self.stats.frameDelay = delay ?? 0
                    self.observedDrops = dropped
                    self.observedFrames = total
                    let frames = max(self.stats.displayed, self.stats.reportedFrames - self.stats.dropped)
                    if let last = self.lastMetrics, frames >= last.frames {
                        let duration = now - last.time
                        if duration >= 0.5 { self.stats.outputFPS = Double(frames - last.frames) / duration }
                    }
                    self.stats.displayed = frames
                    self.lastMetrics = (frames, dropped, now)
                }
        }
    }

    func urlSession(
        _ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard task == dataTask, let r = response as? HTTPURLResponse, (200...299).contains(r.statusCode) else {
            completionHandler(.cancel)
            if task == dataTask { fail("当前线路暂不可用") }
            return
        }
        completionHandler(.allow)
    }
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(request.url?.scheme == "https" ? request : nil)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard task == dataTask, !stopped else { return }
        lastBytes = ProcessInfo.processInfo.systemUptime
        received += data.count
        stats.totalBytes += data.count
        do { try parser.append(data) { try enqueue($0) } } catch { fail(error.localizedDescription) }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        if self.task == task { stats.peer = metrics.transactionMetrics.last?.remoteAddress ?? "" }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard task == self.task, !stopped, stats.error == nil else { return }
        self.task = nil
        fail(error == nil ? "直播线路已结束" : "连接中断")
    }
}
