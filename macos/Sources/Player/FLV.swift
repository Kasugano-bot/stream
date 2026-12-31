import AVFoundation
import AudioToolbox

// The demuxer finishes all attachment changes before publishing a sample.
// Both consumers only read the immutable compressed sample and its metadata.
struct MediaFrame: @unchecked Sendable {
    let sample: CMSampleBuffer
    let video: Bool
    let key: Bool
    var pts: CMTime { CMSampleBufferGetPresentationTimeStamp(sample) }
    var dts: CMTime { CMSampleBufferGetDecodeTimeStamp(sample) }
    var bytes: Int { CMSampleBufferGetTotalSampleSize(sample) }
    var format: CMFormatDescription? { CMSampleBufferGetFormatDescription(sample) }
}

/// An incremental FLV demuxer. The transport buffer retains at most one incomplete tag.
/// AVC/HEVC and AAC stay compressed through both the renderer and the recorder.
final class FLVDemux {
    static let maxTag = 8 * 1024 * 1024
    private var partial = Data()
    // Preserve codec and timeline headers while an audio-only listener
    // skips all video sample allocations and compressed data copies.
    var discardVideoPayload = false
    private var header = true
    private(set) var videoFormat: CMVideoFormatDescription?
    private(set) var audioFormat: CMAudioFormatDescription?
    private(set) var sampleRate = 0
    private(set) var channels = 0
    private(set) var codec = ""
    private var epoch: Int64?
    private var high: Int64 = 0
    private var prior: Int64?
    private var discontinuity: Int64 = 0
    private var last: [UInt8: Int64] = [:]
    private var pictureStep: Int64 = 33
    private var audioPackets: Int64 = 0
    private var waitForKey = true
    private let base: Int64
    private var lastPicturePTS: Int64?
    private var priorPictureEnd: Int64?
    private var adjustment: (start: Int64, overlap: Int64)?

    init(baseTimeMS: Int64 = 0) { base = baseTimeMS }
    init(replacing previous: FLVDemux) {
        base = previous.continuationMS
        priorPictureEnd = previous.lastPicturePTS.map { $0 + previous.pictureStep } ?? previous.priorPictureEnd
    }

    // A connection can end with a future reference picture while its B
    // pictures are still in transit. Preserve presentation order across the
    // new keyframe, then ease just the overlapping PTS back to the audio
    // timeline. Apply the same monotone mapping to out-of-order B pictures.
    private func presentationTime(_ value: Int64) -> Int64 {
        if let floor = priorPictureEnd {
            priorPictureEnd = nil
            let offset = floor - value
            if offset > 0 && offset < 2_000 { adjustment = (value, offset) }
        }
        var result = value
        if let correction = adjustment {
            let elapsed = max(0, value - correction.start)
            result += max(0, correction.overlap - elapsed / 8)
            if elapsed > correction.overlap * 8 + 2_000 { adjustment = nil }
        }
        lastPicturePTS = max(lastPicturePTS ?? result, result)
        return result
    }
    var retainedBytes: Int { partial.count }

    // A future reference picture can have a PTS far beyond the last decoded
    // sample. Basing the next GOP on it adds a gap on every renewal. Use the
    // next decode boundary, always strictly after both tracks' previous DTS.
    var continuationMS: Int64 {
        guard let newest = last.values.max() else { return base }
        // A passthrough MP4 audio track advances by decoded sample count.
        // Track its exact duration instead of adding a rounded AAC frame per
        // connection. Fall back to live DTS for missing or gapped audio.
        if audioPackets > 0, sampleRate > 0 {
            let hz = Int64(sampleRate)
            let end = base + (audioPackets * 1_024_000 + hz / 2) / hz
            if abs(end - newest) <= 80 { return max(newest + 1, end) }
        }
        var next = Int64.max
        if let dts = last[9], dts + pictureStep > newest { next = dts + pictureStep }
        if let dts = last[8], sampleRate > 0 {
            let duration = Int64((1_024_000 + sampleRate / 2) / sampleRate)
            if dts + duration > newest { next = min(next, dts + duration) }
        }
        return next == Int64.max ? newest + 1 : next
    }
    var dimensions: CMVideoDimensions {
        guard let format = videoFormat else { return CMVideoDimensions(width: 0, height: 0) }
        return CMVideoFormatDescriptionGetDimensions(format)
    }
    func append(_ data: Data, deliver: (MediaFrame) throws -> Void) throws {
        guard data.count <= Self.maxTag * 2 else { throw AppFailure("输入数据块过大") }
        if partial.isEmpty {
            let consumed = try parse(data, deliver: deliver)
            if consumed < data.count { partial = Data(data.dropFirst(consumed)) }
        } else {
            partial.append(data)
            let consumed = try parse(partial, deliver: deliver)
            if consumed == partial.count {
                partial.removeAll(keepingCapacity: partial.count < 128 * 1024)
            } else if consumed > 0 {
                partial = Data(partial.dropFirst(consumed))
            }
        }
        guard partial.count <= Self.maxTag + 15 else { throw AppFailure("直播数据不完整") }
    }
    private func parse(_ data: Data, deliver: (MediaFrame) throws -> Void) throws -> Int {
        try data.withUnsafeBytes { raw in
            let b = raw.bindMemory(to: UInt8.self)
            var offset = 0
            if header {
                guard b.count >= 9 else { return 0 }
                guard b[0] == 70 && b[1] == 76 && b[2] == 86 && b[3] == 1 else { throw AppFailure("线路没有返回 FLV 视频") }
                let size = Int(b[5]) << 24 | Self.u24(b, 6)
                guard (9...4096).contains(size) else { throw AppFailure("无效的 FLV 文件头") }
                guard b.count >= size + 4 else { return 0 }
                header = false
                offset = size + 4
            }
            while offset + 15 <= b.count {
                let type = b[offset] & 31
                let n = Self.u24(b, offset + 1)
                guard n <= Self.maxTag else { throw AppFailure("FLV 单帧超过 8 MiB") }
                let end = offset + 11 + n
                if end + 4 > b.count { break }
                let previous = Int(b[end]) << 24 | Self.u24(b, end + 1)
                guard previous == 0 || previous == n + 11 else { throw AppFailure("FLV 标签长度不匹配") }
                if n >= 2 && (type == 8 || type == 9) {
                    let timestamp = Int64(Int(b[offset + 7]) << 24 | Self.u24(b, offset + 4))
                    if let frame = try packet(b, start: offset + 11, end: end, type: type, timestamp: timestamp) {
                        try deliver(frame)
                    }
                }
                offset = end + 4
            }
            return offset
        }
    }

    private static func u24(_ b: UnsafeBufferPointer<UInt8>, _ i: Int) -> Int {
        Int(b[i]) << 16 | Int(b[i + 1]) << 8 | Int(b[i + 2])
    }
    private func time(_ stamp: Int64, type: UInt8) -> Int64? {
        if let prior, prior > 0xe0000000 && stamp < 0x10000000 { high += 1 << 32 }
        prior = stamp
        let raw = high + stamp
        let first = epoch ?? raw
        epoch = first
        var result = base + raw - first + discontinuity
        if let old = last[type] {
            let gap = result - old
            if gap > 5000 || gap < -1500 {
                let target = (last.values.max() ?? old) + 1
                discontinuity += target - result
                result = target
                waitForKey = true
            } else if result <= old {
                return nil
            } else if type == 9 && gap <= 100 {
                pictureStep = gap
            }
        }
        if result < 0 { return nil }
        last[type] = result
        return result
    }

    private func packet(
        _ b: UnsafeBufferPointer<UInt8>, start: Int, end: Int, type: UInt8,
        timestamp: Int64
    ) throws -> MediaFrame? {
        let video = type == 9
        var offset = start, cts = 0, key = false
        let format: CMFormatDescription
        if video {
            guard end - start >= 5 else { return nil }
            let extended = b[start] & 0x80 != 0
            key = (b[start] >> 4) & 7 == 1
            let packet = extended ? b[start] & 15 : b[start + 1]
            let hevc: Bool
            if extended {
                let four = String(decoding: b[start + 1...start + 4], as: UTF8.self)
                guard ["hvc1", "hev1", "avc1"].contains(four) else { throw AppFailure("线路编码暂不支持，请切换 AVC 线路") }
                hevc = four != "avc1"
            } else {
                guard b[start] & 15 == 7 || b[start] & 15 == 12 else { throw AppFailure("未识别的视频编码，请切换线路") }
                hevc = b[start] & 15 == 12
            }
            offset += 5
            if packet == 0 {
                let value = try Self.videoDescription(b, start: offset, end: end, hevc: hevc)
                if videoFormat != value { waitForKey = true }
                videoFormat = value
                codec = hevc ? "HEVC" : "AVC"
                return nil
            }
            guard packet == 1 || (packet == 3 && extended), let desc = videoFormat else { return nil }
            if packet == 1 {
                if extended {
                    guard end - offset >= 3 else { return nil }
                    offset += 3
                }
                cts = Self.u24(b, offset - 3)
                if cts >= 0x800000 { cts -= 0x1000000 }
                guard abs(cts) < 60_000 else { return nil }
            }
            format = desc
        } else {
            guard b[start] >> 4 == 10 else { throw AppFailure("未识别的音频编码，请切换 AAC 线路") }
            offset += 2
            if b[start + 1] == 0 {
                try configureAudio(Array(b[offset..<end]))
                return nil
            }
            guard b[start + 1] == 1, let desc = audioFormat else { return nil }
            format = desc
        }
        guard offset < end, let ms = time(timestamp, type: type) else { return nil }
        if !video { audioPackets += 1 }
        if video && discardVideoPayload { waitForKey = true; return nil }
        if video && waitForKey {
            if !key { return nil }
            waitForKey = false
        }
        var block: CMBlockBuffer?
        var size = end - offset
        guard
            CMBlockBufferCreateWithMemoryBlock(
                allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: size,
                blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0, dataLength: size,
                flags: 0, blockBufferOut: &block) == noErr,
            let block, let address = b.baseAddress,
            CMBlockBufferReplaceDataBytes(
                with: address.advanced(by: offset), blockBuffer: block, offsetIntoDestination: 0, dataLength: size)
                == noErr
        else { throw AppFailure("视频缓冲区分配失败") }
        var info = CMSampleTimingInfo(
            duration: video ? .invalid : CMTime(value: 1024, timescale: Int32(sampleRate)),
            presentationTimeStamp: CMTime(value: video ? presentationTime(ms + Int64(cts)) : ms, timescale: 1000),
            decodeTimeStamp: CMTime(value: ms, timescale: 1000))
        var sample: CMSampleBuffer?
        let status = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
            sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &info, sampleSizeEntryCount: 1,
            sampleSizeArray: &size, sampleBufferOut: &sample)
        guard status == noErr, let sample else { throw AppFailure("媒体帧构建失败（\(status)）") }
        if video && !key, let array = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) {
            let values = unsafeBitCast(CFArrayGetValueAtIndex(array, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(
                values, Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        return MediaFrame(sample: sample, video: video, key: key)
    }

    private func configureAudio(_ config: [UInt8]) throws {
        let rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
        guard (2...96).contains(config.count) else { throw AppFailure("AAC 配置无效") }
        let freq = Int(config[0] & 7) * 2 + Int(config[1] >> 7)
        let count = Int(config[1] >> 3 & 15)
        guard rates.indices.contains(freq), (1...7).contains(count) else { throw AppFailure("不支持的 AAC 采样格式") }
        sampleRate = rates[freq]
        channels = count == 7 ? 8 : count
        var audio = AudioStreamBasicDescription(
            mSampleRate: Double(sampleRate), mFormatID: kAudioFormatMPEG4AAC,
            mFormatFlags: UInt32(config[0] >> 3), mBytesPerPacket: 0, mFramesPerPacket: 1024, mBytesPerFrame: 0,
            mChannelsPerFrame: UInt32(channels), mBitsPerChannel: 0, mReserved: 0)
        // ES_Descriptor -> DecoderConfigDescriptor -> AudioSpecificConfig, SLConfigDescriptor.
        let size = UInt8(config.count)
        var cookie: [UInt8] = [
            3, 23 + size, 0, 1, 0, 4, 15 + size, 0x40, 0x15, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 5, size,
        ]
        cookie += config + [6, 1, 2]
        var description: CMAudioFormatDescription?
        let status = CMAudioFormatDescriptionCreate(
            allocator: kCFAllocatorDefault, asbd: &audio, layoutSize: 0, layout: nil,
            magicCookieSize: cookie.count, magicCookie: cookie, extensions: nil, formatDescriptionOut: &description)
        guard status == noErr, let description else { throw AppFailure("AAC 配置失败（\(status)）") }
        audioFormat = description
    }

    private static func videoDescription(
        _ b: UnsafeBufferPointer<UInt8>, start: Int, end: Int,
        hevc: Bool
    ) throws -> CMVideoFormatDescription {
        let failure = AppFailure("解码配置不完整，请切换线路")
        guard end - start >= (hevc ? 23 : 7), let address = b.baseAddress else { throw failure }
        let prefix = Int32((b[start + (hevc ? 21 : 4)] & 3) + 1)
        var sizes = [Int](), pointers = [UnsafePointer<UInt8>]()
        var offset = start + (hevc ? 23 : 6)
        func read(_ count: Int, keep: Bool = true) throws {
            guard count <= 64 else { throw failure }
            for _ in 0..<count {
                guard offset + 2 <= end else { throw failure }
                let n = Int(b[offset]) * 256 + Int(b[offset + 1])
                offset += 2
                guard n > 0, offset + n <= end else { throw failure }
                if keep { pointers.append(address.advanced(by: offset)); sizes.append(n) }
                offset += n
            }
        }
        if hevc {
            for _ in 0..<b[start + 22] {
                guard offset + 3 <= end else { throw failure }
                let kind = b[offset] & 63
                let n = Int(b[offset + 1]) * 256 + Int(b[offset + 2])
                offset += 3
                try read(n, keep: (32...34).contains(kind))
            }
        } else {
            try read(Int(b[start + 5] & 31))
            guard offset < end else { throw failure }
            let n = Int(b[offset])
            offset += 1
            try read(n)
        }
        guard sizes.count >= (hevc ? 3 : 2), [1, 2, 4].contains(prefix) else { throw failure }
        var format: CMVideoFormatDescription?
        let status: OSStatus
        if hevc {
            status = CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: sizes.count,
                parameterSetPointers: pointers, parameterSetSizes: sizes, nalUnitHeaderLength: prefix, extensions: nil,
                formatDescriptionOut: &format)
        } else {
            status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: sizes.count,
                parameterSetPointers: pointers, parameterSetSizes: sizes, nalUnitHeaderLength: prefix,
                formatDescriptionOut: &format)
        }
        guard status == noErr, let format else { throw failure }
        let dims = CMVideoFormatDescriptionGetDimensions(format)
        guard (1...8192).contains(dims.width), (1...8192).contains(dims.height) else { throw failure }
        return format
    }
}
