import AppKit
import AVFoundation
import AVKit
import MediaPlayer
import Observation

@MainActor @Observable final class Meter {
    var snapshot = PlaybackStats()
}

@MainActor @Observable final class Player {
    var room: Room?
    var broadcast: Broadcast?
    var selected: Source?
    var phase: Phase = .stopped
    enum Phase: Equatable { case loading, playing, stopped, failed(String) }
    var surface: CALayer?
    var notice = ""
    var noticeID = UUID()
    var volume: Double = 0.65 { didSet { applyVolume() } }
    var muted = false { didSet { applyVolume() } }
    var aspect: Aspect = .fit
    var zoom: CGFloat = 1
    var translation = CGSize.zero
    var locked = false
    var theater = false
    var pip = false
    var canPiP = false
    var chatVisible = true
    var listening = false
    var inactiveVideo = false
    var recordingSince: Date?
    var firstWrite: Date?
    var saving = false
    var sleepDeadline: Date?
    var recoveries = 0
    var config = Settings() {
        didSet {
            chat.options = config.comments
            chat.filters = config.filters
            chat.highRefresh = config.highRefresh
            if config.software != oldValue.software, let current = selected, current.format == .flv && wantsPlayback {
                if recordingSince == nil { play(current) }
            }
            if oldValue.comments.enabled != config.comments.enabled { chatVisibilityChanged() }
            if oldValue.background != config.background && hidden { environmentHidden(true) }
            if oldValue.recover != config.recover {
                flv?.setRecovery(config.recover)
                scheduleExpiry()
            }
        }
    }
    let chat = ChatFeed()
    let meter = Meter()
    @ObservationIgnored var onOpen: ((Room) -> Void)?
    @ObservationIgnored var onClose: (() -> Void)?
    @ObservationIgnored var onReport: ((String) -> Void)?
    @ObservationIgnored var onReturn: (() -> Void)?
    @ObservationIgnored var sessionFor: (Service) async -> String = { _ in "" }
    @ObservationIgnored private var flv: FLVPlayback?
    @ObservationIgnored private var hls: HLSRelay?
    @ObservationIgnored private var movie: AVPlayer?
    @ObservationIgnored private var pipBridge: PictureBridge?
    @ObservationIgnored private var pending: Task<Void, Never>?
    @ObservationIgnored private var periodic: Task<Void, Never>?
    @ObservationIgnored private var visibility: Task<Void, Never>?
    @ObservationIgnored private var sleeper: Task<Void, Never>?
    @ObservationIgnored private var renewal: Task<Void, Never>?
    @ObservationIgnored private var recovery: Task<Void, Never>?
    @ObservationIgnored private var sleepInstant: ContinuousClock.Instant?
    @ObservationIgnored private var generation = UUID()
    @ObservationIgnored private var serverGeneration = UUID()
    @ObservationIgnored private var lastEndpoint: Endpoint?
    @ObservationIgnored private var videoBeforeListen: Source?
    @ObservationIgnored private var hidden = false
    @ObservationIgnored private var backgroundStop = false
    @ObservationIgnored private var healthySince: Date?
    @ObservationIgnored private var retryCount = 0
    @ObservationIgnored private var helpTask: Task<Void, Never>?
    @ObservationIgnored private var power: NSObjectProtocol?
    @ObservationIgnored private var finishing: Task<Void, Never>?
    @ObservationIgnored private var recordingStart: Task<Void, Never>?
    @ObservationIgnored private var wantsPlayback = false
    @ObservationIgnored private var requesting = false
    @ObservationIgnored private var previousHlsBytes = 0
    @ObservationIgnored private var lastPosition = -1.0
    @ObservationIgnored private var blockedAt: Date?
    @ObservationIgnored private var hlsStart = Date()
    @ObservationIgnored private var previousSelection: Source?
    var recording: Bool { recordingSince != nil }
    var active: Bool { phase == .playing || phase == .loading }
    var qualities: [String] { broadcast?.qualityNames ?? [] }
    var lines: [Source] { broadcast?.sources.filter { $0.quality == selected?.quality } ?? [] }
    var audioTrack: Source? { broadcast?.sources.first(where: \.audioOnly) }
    var volumeLevel: Float { muted ? 0 : Float(volume) }
    var stopped: Bool { phase == .stopped }

    func open(_ card: Room) {
        if room != nil { close() }
        generation = UUID()
        room = card
        wantsPlayback = true
        meter.snapshot = PlaybackStats()
        recoveries = 0
        retryCount = 0
        listening = false
        theater = false
        locked = false
        hidden = false
        inactiveVideo = false
        aspect = .fit
        resetZoom()
        chat.options = config.comments
        chat.filters = config.filters
        chat.highRefresh = config.highRefresh
        log("进入直播间")
        resolve()
    }

    func message(_ text: String) {
        notice = text
        noticeID = UUID()
        helpTask?.cancel()
        helpTask = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(3)) } catch { return }
            self?.notice = ""
        }
    }
    private func log(_ action: String, stats: Bool = false) {
        let event = RunLog.Event(
            action, room?.platform, format: selected?.format.rawValue ?? "", stats: stats ? meter.snapshot : nil)
        Task { await RunLog.shared.add(event) }
    }
    private func allowedNow() -> Bool {
        if let instant = sleepInstant, ContinuousClock.now >= instant {
            setSleep(nil)
            stopForSleep()
            return false
        }
        return wantsPlayback || recording
    }

    private func resolve(quality: String? = nil, refreshing: Bool = false) {
        guard let room else { return }
        let stamp = generation
        pending?.cancel()
        requesting = true
        if !refreshing { phase = .loading }
        pending = Task { [weak self] in
            guard let self else { return }
            defer { if !Task.isCancelled && generation == stamp { requesting = false } }
            do {
                let account = await sessionFor(room.platform)
                try Task.checkCancellation()
                let endpoint = Endpoint(room.platform, session: account)
                let requested = quality ?? Endpoint.initialQuality(room.platform, rank: config.quality)
                var info = try await endpoint.broadcast(room, quality: requested)
                // The room and stream manifests can change in adjacent requests.
                // Retry an empty live result once, never replay a rejected request.
                if info.room.status == .live && info.sources.isEmpty && config.recover && !refreshing {
                    try await Task.sleep(for: .milliseconds(850))
                    info = try await endpoint.broadcast(room, quality: requested)
                }
                try Task.checkCancellation()
                guard generation == stamp && allowedNow() else { return }
                self.room = info.room
                if !refreshing { onOpen?(info.room) }
                guard info.room.status != .offline else {
                    if recording { endRecording() }
                    releaseEngine()
                    phase = .failed("主播暂未开播")
                    wantsPlayback = false
                    return
                }
                let best = choose(info, quality: requested, prefer: refreshing ? selected : nil)
                guard let best else { throw AppFailure("平台没有提供可用线路，可在官方页面查看") }
                if refreshing && recording && best.format != selected?.format {
                    message("没有兼容的续录线路，正在保存当前录像")
                    endRecording()
                }
                broadcast = info
                lastEndpoint = endpoint
                if !refreshing || chat.platform == nil { connectChat() }
                if let quality, best.quality != quality { message("平台实际返回\(best.quality)") }
                play(best, reusing: refreshing && best.format == .flv)
            } catch {
                guard !Task.isCancelled && generation == stamp else { return }
                if refreshing || selected != nil {
                    handleError(error.localizedDescription)
                } else {
                    phase = .failed(error.localizedDescription); wantsPlayback = false
                }
            }
        }
    }

    private func choose(_ info: Broadcast, quality: String?, prefer: Source?) -> Source? {
        let list = info.sources.filter { !$0.audioOnly }
        if listening && !recording, let sound = info.sources.first(where: \.audioOnly) {
            // Keep a current picture source even after a pause or a manifest renewal.
            videoBeforeListen = list.first(where: { $0.quality == videoBeforeListen?.quality }) ?? list.first
            return sound
        }
        if let current = prefer {
            let compatible = list.filter {
                $0.quality == current.quality && $0.format == current.format && $0.codec == current.codec
            }
            if let same = compatible.first(where: { $0.line == current.line }) { return same }
            if let other = compatible.first { return other }
        }
        if let quality, let match = list.first(where: { $0.quality == quality }) { return match }
        let explicit = list.filter { $0.quality != "自动" }
        let fixed = explicit.isEmpty ? list : explicit
        let options = fixed.map(\.quality).unique()
        if config.quality == 4 {
            let known = fixed.filter { $0.height > 0 && $0.height <= 1080 }
            if let h = known.map(\.height).max(), let best = known.first(where: { $0.height == h }) { return best }
            return fixed.first(where: { $0.bitrate > 0 && $0.bitrate <= 6000 }) ?? fixed.first
        }
        guard !options.isEmpty else { return nil }
        if config.quality == 3 {
            if let low = fixed.filter({ $0.bitrate > 0 }).map(\.bitrate).min(),
                fixed.allSatisfy({ $0.bitrate > 0 })
            {
                return fixed.first(where: { $0.bitrate == low })
            }
            return fixed.first(where: { $0.quality == options.last })
        }
        let index = min(config.quality, options.count - 1)
        return list.first { $0.quality == options[index] }
    }

    func chooseQuality(_ name: String) {
        guard !recording else { message("请先停止录像再切换画质"); return }
        guard !listening else { message("恢复画面后可选择画质"); return }
        if name == selected?.quality && active { return }
        wantsPlayback = true
        if let source = broadcast?.sources.first(where: { $0.quality == name }) {
            select(source)
        } else {
            resolve(quality: name)
        }
    }
    func select(_ source: Source) {
        if recording { message("请先停止录像再切换线路"); return }
        if source == selected && phase == .playing { return }
        pending?.cancel()
        requesting = false
        recovery?.cancel()
        wantsPlayback = true
        if (source.expires?.timeIntervalSinceNow ?? 60) < 12 { resolve(quality: source.quality) } else { play(source) }
    }

    private func play(_ source: Source, reusing: Bool = false) {
        guard allowedNow() else { return }
        recovery?.cancel()
        recovery = nil
        let reuse = reusing && flv != nil
        if !reuse { releaseEngine() }
        selected = source
        let stamp = serverGeneration
        if wantsPlayback { phase = .loading }
        healthySince = nil
        blockedAt = nil
        meter.snapshot = PlaybackStats()
        log(reuse ? "线路续接" : "开始播放")
        if source.format == .flv {
            if flv == nil {
                let layer = AVSampleBufferDisplayLayer()
                layer.backgroundColor = NSColor.black.cgColor
                flv = FLVPlayback(
                    layer: layer, software: config.software, volume: volumeLevel,
                    onStats: { [weak self] stats in
                        Task { @MainActor [weak self] in
                            guard let self, self.serverGeneration == stamp else { return }
                            self.receive(stats)
                        }
                    },
                    onRenew: { [weak self] in
                        Task { @MainActor [weak self] in
                            guard let self, self.serverGeneration == stamp else { return }
                            self.renew()
                        }
                    })
                surface = layer
                preparePiP(layer: layer)
            }
            flv?.setRecovery(config.recover)
            flv?.setVideo(!listening && !inactiveVideo)
            flv?.start(source)
        } else {
            startHLS(source, stamp: stamp)
        }
        scheduleExpiry()
        if hidden { environmentHidden(true) } else { chatVisibilityChanged() }
        energy()
    }

    private func startHLS(_ source: Source, stamp: UUID) {
        let av = AVPlayer()
        av.isMuted = muted
        av.volume = volumeLevel
        av.preventsDisplaySleepDuringVideoPlayback = true
        let layer = AVPlayerLayer(player: av)
        movie = av
        surface = layer
        preparePiP(layer: layer)
        let relay = HLSRelay(source: source)
        hls = relay
        hlsStart = Date()
        lastPosition = -1
        previousHlsBytes = 0
        periodic = Task { [weak self] in
            do {
                let local = try await relay.open()
                guard self?.serverGeneration == stamp && !Task.isCancelled else { await relay.close(); return }
                let item = AVPlayerItem(url: local)
                item.preferredForwardBufferDuration = 3
                item.canUseNetworkResourcesForLiveStreamingWhilePaused = false
                av.replaceCurrentItem(with: item)
                av.play()
                while !Task.isCancelled {
                    try await Task.sleep(for: .milliseconds(self?.phase == .loading ? 250 : 1000))
                    let values = await relay.stats()
                    guard let self, serverGeneration == stamp, !Task.isCancelled else { break }
                    sampleHLS(av, item: item, layer: layer, values: values)
                }
            } catch {
                if !Task.isCancelled && self?.serverGeneration == stamp { self?.handleError("无法打开 HLS 播放列表") }
            }
        }
    }
    private func sampleHLS(_ av: AVPlayer, item: AVPlayerItem, layer: AVPlayerLayer, values: (Int, String, Int, Int)) {
        if item.status == .failed { handleError("HLS 播放失败，请尝试其他线路"); return }
        // AVPlayer-backed PiP can be paused by macOS without going through our controls.
        // An intentional pause is different from waitingToPlayAtSpecifiedRate.
        if pip && !recording && item.status == .readyToPlay {
            if wantsPlayback && phase == .playing && av.timeControlStatus == .paused {
                pause()
            } else if !wantsPlayback && av.timeControlStatus == .playing {
                resume()
            }
        }
        let now = item.currentTime().seconds
        let elapsed = Date().timeIntervalSince(hlsStart)
        var stats = meter.snapshot
        let size = item.presentationSize
        stats.size = size.width > 0 ? "\(Int(size.width)) × \(Int(size.height))" : ""
        stats.decoder = "系统自适应 · AVPlayer"
        stats.codec = selected?.codec ?? ""
        stats.peer = values.1
        stats.bytesPerSecond = Double(values.0 - previousHlsBytes) / max(0.05, Date().timeIntervalSince(stats.started))
        stats.started = Date()
        stats.totalBytes = values.0
        stats.rate = Double(av.rate)
        previousHlsBytes = values.0
        if now.isFinite {
            if let range = item.loadedTimeRanges.last?.timeRangeValue {
                stats.buffer = max(0, CMTimeRangeGetEnd(range).seconds - now)
            }
            if let access = item.accessLog()?.events.last {
                stats.dropped = access.numberOfDroppedVideoFrames
            }
            let moving = av.timeControlStatus == .playing && (lastPosition < 0 || now > lastPosition + 0.01)
            // AVKit moves presentation to its own layer during PiP. The window's
            // AVPlayerLayer can legitimately stay unready after a live-edge seek.
            let presentingInPiP = pip && stats.firstFrame > 0 && size.width > 0
            stats.playing = moving && (layer.isReadyForDisplay || presentingInPiP || listening || inactiveVideo)
            lastPosition = now
            if stats.playing && stats.firstFrame == 0 { stats.firstFrame = elapsed }
            for track in item.tracks {
                if track.assetTrack?.mediaType == .video {
                    let enabled = !listening && !inactiveVideo && (wantsPlayback || !recording)
                    if track.isEnabled != enabled { track.isEnabled = enabled }
                } else if track.assetTrack?.mediaType == .audio {
                    stats.audio = "系统音轨"
                }
            }
        }
        if !stats.playing && wantsPlayback {
            if blockedAt == nil { blockedAt = Date() }
            if Date().timeIntervalSince(blockedAt ?? Date()) > (stats.firstFrame == 0 ? 15 : 5) {
                handleError("HLS 缓冲超时")
                return
            }
        } else {
            blockedAt = nil
        }
        receive(stats)
    }

    private func receive(_ stats: PlaybackStats) {
        guard allowedNow() else { return }
        meter.snapshot = stats
        if let failure = stats.error { handleError(failure); return }
        if stats.playing && wantsPlayback {
            if phase != .playing { phase = .playing; log("首帧", stats: true); energy() }
            if healthySince == nil { healthySince = Date() }
            if let start = healthySince, Date().timeIntervalSince(start) > 20 { retryCount = 0 }
        } else if phase == .playing && wantsPlayback {
            phase = .loading
        }
    }

    private func scheduleExpiry() {
        renewal?.cancel()
        guard let current = selected, config.recover || recording else { return }
        let delay = current.expires.map { $0.timeIntervalSinceNow - 25 } ?? (room?.platform == .douyu ? 270 : 0)
        if delay > 0 && delay < 7 * 86400 {
            renewal = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(delay)) } catch { return }
                self?.renew()
            }
        }
    }
    func renew() {
        guard allowedNow() && !requesting else { return }
        if !config.recover && !recording { return }
        if recording && hls != nil { return }
        recoveries += 1
        resolve(quality: selected?.quality, refreshing: true)
    }
    private func handleError(_ why: String) {
        guard allowedNow(), recovery == nil else { return }
        let source = selected
        log("线路中断", stats: true)
        if (!config.recover && !recording) || retryCount >= 5 {
            if recording { endRecording() }
            wantsPlayback = false
            releaseEngine()
            phase = .failed(why)
            return
        }
        if recording && hls != nil { endRecording() }
        retryCount += 1
        if wantsPlayback { phase = .loading }
        let stamp = generation
        let attempt = retryCount
        recovery = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds([350, 900, 1800, 3000, 6000][attempt - 1])) } catch { return }
            guard let self, generation == stamp, allowedNow() else { return }
            recovery = nil
            if let source, attempt <= 2,
                let alternate = broadcast?.sources
                    .first(where: { item in
                        item.url != source.url && item.format == source.format && item.codec == source.codec
                            && item.quality == source.quality && (item.expires?.timeIntervalSinceNow ?? 60) > 12
                            && item.id != self.previousSelection?.id
                    })
            {
                recoveries += 1
                previousSelection = source
                play(alternate, reusing: source.format == .flv)
            } else {
                renew()
            }
        }
    }

    func reload() {
        if recording { message("正在录像，暂不手动重连"); return }
        retryCount = 0
        wantsPlayback = true
        backgroundStop = false
        releaseEngine()
        resolve(quality: selected?.quality)
    }
    func toggle() {
        if wantsPlayback { pause() } else { resume() }
    }
    private func pause() {
        wantsPlayback = false
        pending?.cancel()
        requesting = false
        recovery?.cancel()
        recovery = nil
        if recording || pip {
            flv?.pauseWhileRecording(true)
            movie?.isMuted = true
            if !recording { movie?.pause() }
            pipBridge?.invalidate()
        } else {
            releaseEngine()
        }
        chat.stop(clear: false)
        phase = .stopped
        energy()
    }
    private func resume() {
        if sleepInstant.map({ ContinuousClock.now >= $0 }) == true { setSleep(nil) }
        wantsPlayback = true
        backgroundStop = false
        retryCount = 0
        if flv != nil || movie != nil {
            phase = .loading
            flv?.pauseWhileRecording(false)
            if let av = movie {
                av.isMuted = muted
                if !recording { av.seek(to: .positiveInfinity) }
                av.play()
            }
            connectChat()
            pipBridge?.invalidate()
            energy()
        } else {
            resolve(quality: selected?.quality)
        }
    }
    private func applyVolume() {
        flv?.setVolume(volumeLevel)
        movie?.isMuted = muted || !wantsPlayback
        movie?.volume = volumeLevel
    }
    func listen(_ enabled: Bool) {
        if enabled == listening { return }
        listening = enabled
        if enabled && pip { pipBridge?.stop() }
        if !wantsPlayback {
            // Changing presentation while stopped must not start playback.
            if !enabled { videoBeforeListen = nil }
            flv?.setVideo(!enabled && !inactiveVideo)
        } else if enabled, !recording, let audioTrack {
            videoBeforeListen = selected
            select(audioTrack)
        } else if !enabled, let former = videoBeforeListen {
            videoBeforeListen = nil
            select(former)
        } else {
            flv?.setVideo(!enabled && !inactiveVideo)
        }
        chatVisibilityChanged()
        energy()
    }
    func resetZoom() { zoom = 1; translation = .zero }
    func setZoom(_ value: CGFloat) {
        zoom = value.clipped(1...4)
        if zoom == 1 { translation = .zero }
    }
    func environmentHidden(_ value: Bool) {
        hidden = value
        visibility?.cancel()
        if !value || pip {
            inactiveVideo = false
            flv?.setVideo(!listening)
            if backgroundStop && (sleepInstant == nil || ContinuousClock.now < sleepInstant!) { resume() }
            chatVisibilityChanged()
            energy()
            return
        }
        if !config.background && wantsPlayback {
            backgroundStop = true
            pause()
            return
        }
        chatVisibilityChanged()
        visibility = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(5)) } catch { return }
            guard let self, hidden, !pip, !listening, wantsPlayback, !recording, !meter.snapshot.audio.isEmpty else {
                return
            }
            inactiveVideo = true
            flv?.setVideo(false)
            energy()
        }
    }
    func setSleep(_ minutes: Int?) {
        sleeper?.cancel()
        guard let minutes else { sleepInstant = nil; sleepDeadline = nil; return }
        let interval = minutes.clipped(1...720) * 60
        let instant = ContinuousClock.now.advanced(by: .seconds(interval))
        sleepInstant = instant
        sleepDeadline = Date().addingTimeInterval(Double(interval))
        sleeper = Task { [weak self] in
            do { try await ContinuousClock().sleep(until: instant) } catch { return }
            guard let self, sleepInstant == instant else { return }
            sleepDeadline = nil
            sleepInstant = nil
            stopForSleep()
        }
    }
    private func stopForSleep() {
        backgroundStop = false
        if recording { endRecording() }
        pause()
        if pip { pipBridge?.stop() }
        message("已按定时设置停止播放")
    }

    func toggleRecording() {
        if recording { endRecording(); return }
        guard !saving, let room, wantsPlayback, phase == .playing else { message("请在播放后开始录像"); return }
        if selected?.audioOnly == true { message("请先恢复画面"); return }
        let stamp = Date()
        firstWrite = nil
        let didWrite: @Sendable () -> Void = { [weak self] in
            Task { @MainActor [weak self] in
                guard self?.recordingSince == stamp else { return }
                self?.firstWrite = Date()
            }
        }
        if let flv {
            do { flv.record(to: try CaptureResult.nextFile(room, ext: "mp4"), didWrite: didWrite) } catch {
                message("无法创建影片文件夹"); return
            }
        } else if let hls {
            recordingStart = Task { await hls.begin(room, didWrite: didWrite) }
        } else {
            return
        }
        recordingSince = stamp
        log("开始录像")
    }
    func endRecording() {
        guard recording else { return }
        recordingSince = nil
        firstWrite = nil
        saving = true
        let start = recordingStart
        recordingStart = nil
        let done: @Sendable (CaptureResult) -> Void = { [weak self] result in
            Task { @MainActor [weak self] in
                guard let self else { return }
                saving = false
                log(result.warning == nil ? "录像保存完成" : "录像需要检查", stats: true)
                if room == nil { onReport?(result.title) } else { message(result.title) }
                if !wantsPlayback && !pip { releaseEngine() }
            }
        }
        if let flv {
            flv.stopRecording(done)
        } else if let hls {
            finishing = Task {
                await start?.value; done(await hls.finish())
            }
        } else {
            done(CaptureResult(file: nil, warning: "录像线路已关闭"))
        }
    }
    private func connectChat() {
        guard wantsPlayback, let info = broadcast, let endpoint = lastEndpoint else { return }
        let canShowComments = config.comments.enabled && !listening
        guard !hidden && !pip && (canShowComments || (!theater && chatVisible)) else { return }
        chat.connect(info, endpoint)
    }
    func chatVisibilityChanged() {
        let stage = config.comments.enabled && !listening && !hidden && !pip && active
        let side = !hidden && !theater && chatVisible && !pip
        chat.visibleStage = stage
        chat.visibleChat = side
        if !stage && !side { chat.stop(clear: false) } else if !chat.connected { connectChat() }
    }

    func close() {
        if recording { endRecording() }
        log("退出直播间", stats: true)
        generation = UUID()
        wantsPlayback = false
        pending?.cancel()
        pending = nil
        requesting = false
        visibility?.cancel()
        helpTask?.cancel()
        setSleep(nil)
        chat.stop(clear: true)
        chat.stage?.reset(clearCache: true)
        lastEndpoint = nil
        selected = nil
        previousSelection = nil
        videoBeforeListen = nil
        broadcast = nil
        room = nil
        phase = .stopped
        backgroundStop = false
        theater = false
        notice = ""
        releaseEngine()
        onClose?()
    }
    private func energy() {
        if let power { ProcessInfo.processInfo.endActivity(power); self.power = nil }
        if wantsPlayback && !listening && (!hidden || pip) {
            power = ProcessInfo.processInfo.beginActivity(options: [.idleDisplaySleepDisabled], reason: "正在观看直播")
        }
    }
    private func releaseEngine() {
        serverGeneration = UUID()
        periodic?.cancel()
        renewal?.cancel()
        recovery?.cancel()
        periodic = nil
        recovery = nil
        renewal = nil
        if let power { ProcessInfo.processInfo.endActivity(power); self.power = nil }
        pipBridge?.detach()
        pipBridge = nil
        canPiP = false
        pip = false
        flv?.stop()
        flv = nil
        movie?.pause()
        movie?.replaceCurrentItem(with: nil)
        movie = nil
        if let hls {
            let finish = finishing
            Task {
                await finish?.value; await hls.close()
            }
        }
        finishing = nil
        hls = nil
        surface?.removeFromSuperlayer()
        surface = nil
    }
    private func preparePiP(layer: CALayer) {
        if AVPictureInPictureController.isPictureInPictureSupported() {
            pipBridge = PictureBridge(owner: self, layer: layer)
            canPiP = pipBridge != nil
        }
    }
    func minimizing() {
        guard config.autoPiP, !pip, phase == .playing, !listening else { return }
        if pipBridge?.start() == true { pip = true }
    }
    func togglePiP() {
        guard !listening else { message("请先恢复画面"); return }
        if pip { pipBridge?.stop() } else { pipBridge?.start() }
    }
    func pipChanged(_ value: Bool) {
        pip = value
        if !value && !wantsPlayback && !recording { releaseEngine() }
        environmentHidden(hidden)
    }
    func pipClosedByUser() {
        // The close button ends the room. The restore button and P return to it.
        close()
    }
}
