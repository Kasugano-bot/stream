import AVFoundation
import AVKit
import MediaToolbox
import Observation

enum ReplayMode: String, CaseIterable, Sendable {
    case original = "原声", voice = "人声增强", left = "左声道", right = "右声道"
}

/// Same mid-channel emphasis as the phone. This processor is reachable only
/// from an AVPlayerItem used for replay, never from either recording path.
struct SpeechFilter {
    private var bass: Float = 0, speech: Float = 0
    let low: Float
    let high: Float
    let mode: ReplayMode
    init(mode: ReplayMode, rate: Double) {
        self.mode = mode
        low = Float(1 - exp(-2 * Double.pi * 150 / max(1, rate)))
        high = Float(1 - exp(-2 * Double.pi * 3800 / max(1, rate)))
    }
    private func limit(_ sample: Float) -> Float {
        let floor: Float = 20000.0 / 32768.0
        let knee: Float = 12767.0 / 32768.0
        let excess = abs(sample) - floor
        if excess <= 0 { return sample }
        let value = floor + knee * excess / (knee + excess)
        return sample < 0 ? -value : value
    }
    mutating func pair(_ l: Float, _ r: Float) -> (Float, Float) {
        switch mode {
        case .original: return (l, r)
        case .left: return (l, l)
        case .right: return (r, r)
        case .voice:
            let center = (l + r) * 0.5
            bass += low * (center - bass)
            speech += high * (center - bass - speech)
            return (limit(0.5 * l + 1.6 * speech), limit(0.5 * r + 1.6 * speech))
        }
    }
}

private final class ReplayTap {
    let mode: ReplayMode
    var filter: SpeechFilter?
    var channels = 0
    var interleaved = false
    init(_ mode: ReplayMode) { self.mode = mode }
    func configure(_ format: AudioStreamBasicDescription) {
        filter = nil
        let count = Int(format.mChannelsPerFrame)
        guard format.mFormatID == kAudioFormatLinearPCM, format.mBitsPerChannel == 32,
            format.mFormatFlags & kAudioFormatFlagIsFloat != 0, (1...2).contains(count),
            format.mSampleRate > 0
        else { return }
        channels = count
        interleaved = format.mFormatFlags & kAudioFormatFlagIsNonInterleaved == 0
        filter = SpeechFilter(mode: mode, rate: format.mSampleRate)
    }
    func apply(_ data: UnsafeMutablePointer<AudioBufferList>, count: Int) {
        guard var state = filter, count > 0 else { return }
        let buffers = UnsafeMutableAudioBufferListPointer(data)
        let stride = interleaved ? channels : 1
        guard buffers.count >= (interleaved ? 1 : channels),
            Int(buffers[0].mDataByteSize) >= count * stride * MemoryLayout<Float>.size,
            let left = buffers[0].mData?.assumingMemoryBound(to: Float.self)
        else { return }
        let right: UnsafeMutablePointer<Float>
        if channels == 1 {
            right = left
        } else if interleaved {
            right = left + 1
        } else {
            guard Int(buffers[1].mDataByteSize) >= count * MemoryLayout<Float>.size,
                let other = buffers[1].mData?.assumingMemoryBound(to: Float.self)
            else { return }
            right = other
        }
        for frame in 0..<count {
            let index = frame * stride
            let pair = state.pair(left[index], right[index])
            left[index] = pair.0
            if channels == 2 { right[index] = pair.1 }
        }
        filter = state
    }
    static func from(_ tap: MTAudioProcessingTap) -> ReplayTap {
        Unmanaged<ReplayTap>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).takeUnretainedValue()
    }
    func make() throws -> MTAudioProcessingTap {
        var callbacks = MTAudioProcessingTapCallbacks(
            version: kMTAudioProcessingTapCallbacksVersion_0,
            clientInfo: Unmanaged.passUnretained(self).toOpaque(),
            init: { _, ptr, storage in
                guard let ptr else { return }
                storage.pointee = Unmanaged<ReplayTap>.fromOpaque(ptr).retain().toOpaque()
            },
            finalize: { tap in
                Unmanaged<ReplayTap>.fromOpaque(MTAudioProcessingTapGetStorage(tap)).release()
            },
            prepare: { tap, _, desc in
                ReplayTap.from(tap).configure(desc.pointee)
            },
            unprepare: { tap in
                ReplayTap.from(tap).filter = nil
            },
            process: { tap, frames, _, data, count, flags in
                guard MTAudioProcessingTapGetSourceAudio(tap, frames, data, flags, nil, count) == noErr else {
                    count.pointee = 0; return
                }
                ReplayTap.from(tap).apply(data, count: count.pointee)
            })
        var result: MTAudioProcessingTap?
        let status = MTAudioProcessingTapCreate(
            kCFAllocatorDefault, &callbacks, kMTAudioProcessingTapCreationFlag_PostEffects, &result)
        guard status == noErr, let result else { throw AppFailure("暂不支持此音轨") }
        return result
    }
}

@MainActor @Observable final class Replay {
    var mode: ReplayMode = .original
    var file: Recording?
    var channels = 0
    var issue = ""
    var player: AVPlayer?
    @ObservationIgnored private var track: AVAssetTrack?
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var observer: NSKeyValueObservation?
    var supported: [ReplayMode] {
        channels == 2 ? ReplayMode.allCases : channels == 1 ? [.original, .voice] : [.original]
    }
    func open(_ selected: Recording, voice: Bool = false, muted: Bool = false) {
        close()
        issue = ""
        file = selected
        let asset = AVURLAsset(url: selected.file)
        task = Task { [weak self] in
            do {
                let playable = try await asset.load(.isPlayable)
                guard playable else { throw AppFailure("系统不支持这段录像，请选择外部播放器") }
                let audio = try await asset.loadTracks(withMediaType: .audio).first
                let format = try? await audio?.load(.formatDescriptions).first
                try Task.checkCancellation()
                guard let self else { return }
                track = audio
                channels = Int(format?.audioStreamBasicDescription?.mChannelsPerFrame ?? 0)
                let item = AVPlayerItem(asset: asset)
                let movie = AVPlayer(playerItem: item)
                movie.isMuted = muted
                if muted { movie.volume = 0 }
                player = movie
                if voice { apply(.voice) }
                observer = item.observe(\.status, options: [.new]) { [weak self] item, _ in
                    if item.status == .failed {
                        Task { @MainActor in
                            if item === self?.player?.currentItem { self?.issue = "无法解码，请选择外部播放器" }
                        }
                    }
                }
                movie.play()
            } catch {
                if !Task.isCancelled { self?.issue = error.localizedDescription }
            }
        }
    }
    func apply(_ value: ReplayMode) {
        guard let item = player?.currentItem else { return }
        issue = ""
        if value == .original {
            item.audioMix = nil
            mode = value
            return
        }
        guard let track, supported.contains(value) else { issue = "仅支持单声道或双声道音轨"; return }
        do {
            let mix = AVMutableAudioMix()
            let input = AVMutableAudioMixInputParameters(track: track)
            input.audioTapProcessor = try ReplayTap(value).make()
            mix.inputParameters = [input]
            item.audioMix = mix
            mode = value
        } catch { issue = error.localizedDescription }
    }
    func close() {
        task?.cancel()
        task = nil
        observer = nil
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        player = nil
        track = nil
        mode = .original
        channels = 0
        file = nil
    }
}
