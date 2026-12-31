import AppKit
import AVFoundation
import Observation

/// Create at most one pending main-thread delivery per burst. Neither packet
/// arrival nor animation ticks change the browser or player view model.
final class ChatInbox: @unchecked Sendable {
    private let lock = NSLock()
    private var buffer = [Message]()
    private var scheduled = false
    private let deliver: @MainActor ([Message]) -> Void
    init(deliver: @escaping @MainActor ([Message]) -> Void) { self.deliver = deliver }
    func post(_ rows: [Message]) {
        guard !rows.isEmpty else { return }
        let start = lock.withLock {
            buffer.append(contentsOf: rows.suffix(64))
            if buffer.count > 160 { buffer.removeFirst(buffer.count - 160) }
            if scheduled { return false }
            scheduled = true
            return true
        }
        if start {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.16) { [weak self] in
                guard let self else { return }
                let batch = self.lock.withLock {
                    self.scheduled = false
                    let batch = self.buffer
                    self.buffer.removeAll(keepingCapacity: true)
                    return batch
                }
                self.deliver(batch)
            }
        }
    }
}

@MainActor @Observable final class ChatFeed {
    private(set) var messages = [Message]()
    var status = ""
    @ObservationIgnored var options = Comments() {
        didSet { if oldValue != options { stage?.reset() } }
    }
    @ObservationIgnored var filters = Filters() {
        didSet {
            guard let platform, oldValue != filters else { return }
            messages.removeAll { !filters.allows($0, platform) }
            stage?.reset()
        }
    }
    @ObservationIgnored var platform: Service?
    @ObservationIgnored weak var stage: DanmakuStage?
    @ObservationIgnored private var task: Task<Void, Never>?
    var connected: Bool { task != nil }
    @ObservationIgnored private var token = UUID()
    @ObservationIgnored var visibleChat = true
    @ObservationIgnored var visibleStage = true { didSet { if !visibleStage { stage?.reset() } } }
    @ObservationIgnored var highRefresh = true
    func connect(_ broadcast: Broadcast, _ endpoint: Endpoint) {
        stop(clear: false)
        let stamp = token
        platform = broadcast.room.platform
        let intake = ChatInbox { [weak self] batch in
            if self?.token == stamp { self?.receive(batch) }
        }
        let client = LiveChat(
            room: broadcast, endpoint: endpoint, emit: { intake.post($0) },
            state: { [weak self] value in
                Task { @MainActor [weak self] in if self?.token == stamp { self?.status = value } }
            })
        task = Task.detached(priority: .utility) { await client.run() }
    }
    func stop(clear: Bool) {
        task?.cancel()
        task = nil
        token = UUID()
        if clear { messages.removeAll(); status = ""; platform = nil }
        stage?.reset()
    }
    func receive(_ batch: [Message]) {
        guard let platform else { return }
        let accepted = batch.compactMap { value -> Message? in
            var row = value
            row.name = String(row.name.trimmed.prefix(64))
            row.text = String(row.text.trimmed.prefix(320))
            guard !row.text.isEmpty && filters.allows(row, platform) else { return nil }
            return row
        }
        if accepted.isEmpty { return }
        if visibleChat {
            var fresh = Array(messages.suffix(max(0, 200 - accepted.count)))
            fresh.append(contentsOf: accepted.suffix(200))
            messages = fresh
        }
        if visibleStage && options.enabled {
            stage?.receive(accepted, config: options, highRefresh: highRefresh)
        }
    }
    deinit { task?.cancel() }
}

struct Lanes {
    struct Occupant {
        let begin: Double
        let end: Double
        let speed: Double
        let width: Double
        func fits(_ now: Double, next: Double, span: Double) -> Bool {
            if now >= end { return true }
            guard speed > 0 && next > 0 else { return false }
            let lead = speed * (now - begin) - width
            return lead >= 18 && (next <= speed || (span - 18) / next >= end - now)
        }
    }
    private(set) var rows = [Int: Occupant]()
    mutating func reserve(
        _ count: Int, clock: Double, span: Double, width: Double,
        duration: Double, kind: MessageKind
    ) -> Int? {
        guard count > 0 && duration > 0 else { return nil }
        let v = kind == .scroll ? (span + width) / duration : 0
        for n in 0..<count {
            let i = kind == .bottom ? count - 1 - n : n
            if let old = rows[i], !old.fits(clock, next: v, span: span) { continue }
            rows[i] = Occupant(begin: clock, end: clock + duration, speed: v, width: width)
            return i
        }
        return nil
    }
}

@MainActor final class DanmakuStage: NSView {
    private var lanes = Lanes()
    private var recent = [String: Double]()
    private let sprites = NSCache<NSString, NSImage>()
    private var generation = 0
    private var priorSize = CGSize.zero
    private var fullUntil: Double = 0
    private(set) var accepted = 0
    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        layer?.masksToBounds = true
        sprites.totalCostLimit = 4 * 1024 * 1024
        sprites.countLimit = 160
    }
    required init?(coder: NSCoder) { nil }
    override func hitTest(_ point: NSPoint) -> NSView? { nil }
    override func layout() {
        super.layout()
        if priorSize != bounds.size { reset(); priorSize = bounds.size }
    }
    func reset(clearCache: Bool = false) {
        generation += 1
        for item in layer?.sublayers ?? [] { item.removeAllAnimations(); item.removeFromSuperlayer() }
        lanes = Lanes()
        fullUntil = 0
        recent.removeAll()
        if clearCache { sprites.removeAllObjects() }
    }
    private func sprite(_ msg: Message, _ config: Comments) -> NSImage {
        let text = String(msg.text.prefix(90)).replacingOccurrences(of: "\n", with: " ")
        let key = "\(config.size):\(config.stroke):\(msg.color):\(text)" as NSString
        if let cached = sprites.object(forKey: key) { return cached }
        let color = msg.color > 0 ? msg.color : 0xffffff
        let fill = NSColor(
            srgbRed: CGFloat((color >> 16) & 255) / 255, green: CGFloat((color >> 8) & 255) / 255,
            blue: CGFloat(color & 255) / 255, alpha: 1)
        let outline = -100 * config.stroke / config.size
        let label = NSAttributedString(
            string: text,
            attributes: [
                .font: NSFont.systemFont(ofSize: config.size, weight: .semibold),
                .foregroundColor: fill, .strokeColor: NSColor.black.withAlphaComponent(0.85), .strokeWidth: outline,
            ])
        let size = CGSize(width: min(2048, ceil(label.size().width) + 8), height: ceil(label.size().height) + 8)
        let image = NSImage(size: size, flipped: false) { _ in
            label.draw(at: CGPoint(x: 4, y: 4)); return true
        }
        sprites.setObject(image, forKey: key, cost: Int(size.width * size.height * 16))
        return image
    }
    func receive(_ batch: [Message], config: Comments, highRefresh: Bool) {
        guard config.enabled, let root = layer, window != nil, bounds.width > 60 && bounds.height > 40 else { return }
        let now = CACurrentMediaTime()
        guard now > fullUntil else { return }
        let step = ceil(config.size * 1.35) + 6
        let count = max(1, Int((bounds.height * config.area - 4) / step))
        if recent.count > 120 { recent = recent.filter { now - $0.value < 2 } }
        var slots = min(12, config.limit - (root.sublayers?.count ?? 0))
        let span = bounds.width
        let stamp = generation
        for row in batch {
            if slots <= 0 { break }
            if row.kind == .scroll && !config.scroll || row.kind == .bottom && !config.bottom
                || (row.kind == .top || row.kind == .highlight || row.kind == .system) && !config.top
            {
                continue
            }
            if let last = recent[row.text], now - last < 1 { continue }
            let image = sprite(row, config)
            let w = image.size.width
            let moving = row.kind == .scroll
            let speed = max(95, span / 7.2) * config.speed
            let duration = moving ? (span + w) / speed : 4.5 / config.speed
            guard let index = lanes.reserve(count, clock: now, span: span, width: w, duration: duration, kind: row.kind)
            else {
                if moving { fullUntil = now + 0.12; break }
                continue
            }
            accepted += 1
            slots -= 1
            recent[row.text] = now
            let sprite = CALayer()
            sprite.contents = image
            sprite.contentsScale = window?.backingScaleFactor ?? 2
            sprite.bounds = CGRect(origin: .zero, size: image.size)
            sprite.opacity = Float(config.opacity)
            let y = bounds.height - step * (Double(index) + 0.5) - 3
            sprite.position = CGPoint(x: moving ? -w / 2 : span / 2, y: y)
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            root.addSublayer(sprite)
            if moving {
                let move = CABasicAnimation(keyPath: "position.x")
                move.fromValue = span + w / 2
                move.toValue = -w / 2
                move.duration = duration
                move.timingFunction = CAMediaTimingFunction(name: .linear)
                if highRefresh && (window?.screen?.maximumFramesPerSecond ?? 60) > 60 {
                    move.preferredFrameRateRange = CAFrameRateRange(minimum: 60, maximum: 120, preferred: 120)
                }
                sprite.add(move, forKey: "scroll")
            }
            CATransaction.commit()
            DispatchQueue.main.asyncAfter(deadline: .now() + duration) { [weak self, weak sprite] in
                if self?.generation == stamp { sprite?.removeFromSuperlayer() }
            }
        }
    }
}
