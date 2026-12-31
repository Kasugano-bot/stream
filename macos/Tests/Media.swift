import AVFoundation

extension Checks {
    static func invalidFLV() async throws {
        try expect(Endpoint.initialQuality(.bilibili, rank: 4) == "蓝光")
        try expect(Endpoint.initialQuality(.bilibili, rank: 1) == "蓝光")
        try expect(Endpoint.initialQuality(.bilibili, rank: 2) == "超清")
        try expect(Endpoint.initialQuality(.bilibili, rank: 3) == "流畅")
        try expect(Endpoint.initialQuality(.bilibili, rank: 0) == nil)
        try expect(Endpoint.initialQuality(.huya, rank: 1) == nil)
        let bad = [
            Data(repeating: 0, count: 40),
            Data([70, 76, 86, 1, 5, 0, 0, 0, 9, 0, 0, 0, 0, 9, 255, 255, 255] + Array(repeating: 0, count: 20)),
        ]
        for value in bad {
            let demux = FLVDemux()
            var failed = false
            do { try demux.append(value) { _ in } } catch { failed = true }
            try expect(failed)
        }
        let list = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="eng",URI="separate.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.4d402a,mp4a",AUDIO="eng"
            bad-video-only.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="avc1.4d402a,mp4a"
            ../full/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=180000,VIDEO="audio_only",CODECS="mp4a.40.2"
            audio.m3u8
            """
        let variants = Playlist.variants(list, base: URL(string: "https://example.com/current/list.m3u8")!, referer: "")
        try expect(variants.count == 2 && variants[0].height == 1080 && variants[0].url.path == "/full/index.m3u8")
        try expect(variants[1].audioOnly)
    }
    /// Feed multiple short-lived connections into the same recorder. Reset FLV
    /// timestamps on each leg and split some of the groups of pictures early.
    static func splice(_ args: [String]) async throws {
        guard let path = args.first else { throw AppFailure("需要包含视频与 AAC 音轨的合成 FLV") }
        let segments = args.dropFirst().first.flatMap(Int.init) ?? 12
        try expect((2...60).contains(segments))
        let folder = URL(fileURLWithPath: "macos/.build", isDirectory: true)
        let file = folder.appendingPathComponent("splice-" + UUID().uuidString + ".mp4")
        let recorder = MovieCapture(file: file)
        var base: Int64 = 0, picture = CMTime.invalid, sound = CMTime.invalid
        var frames = 0, audio = 0
        var source = FLVDemux()
        var latestPTS = CMTime.invalid
        for index in 0..<segments {
            if index > 0 { source = FLVDemux(replacing: source) }
            let input = try FileHandle(forReadingFrom: URL(fileURLWithPath: path))
            defer { try? input.close() }
            let cut = base + 3_800 + Int64((index * 733) % 5_300)
            let prior = frames
            while source.continuationMS < cut {
                guard let bytes = try input.read(upToCount: 48 * 1024), !bytes.isEmpty else { break }
                try source.append(bytes) { frame in
                    if frame.video {
                        try expect(!picture.isValid || frame.dts > picture)
                        if frames == prior {
                            try expect(frame.key && (!latestPTS.isValid || frame.pts > latestPTS))
                        }
                        if !latestPTS.isValid || latestPTS < frame.pts { latestPTS = frame.pts }
                        picture = frame.dts
                        frames += 1
                    } else {
                        try expect(!sound.isValid || frame.dts > sound)
                        sound = frame.dts
                        audio += 1
                    }
                    recorder.offer(frame, audioHint: source.audioFormat)
                }
                try await Task.sleep(for: .milliseconds(2))
            }
            try expect(frames > prior && source.continuationMS > base)
            base = source.continuationMS
        }
        let result = await withCheckedContinuation { continuation in
            recorder.finish { continuation.resume(returning: $0) }
        }
        try expect(result.file != nil && result.warning == nil, result.warning ?? "多次续录")
        print("Capture \(file.lastPathComponent) OK")
        let asset = AVURLAsset(url: file)
        let tracks = try await asset.load(.tracks)
        guard let v = tracks.first(where: { $0.mediaType == .video }),
            let a = tracks.first(where: { $0.mediaType == .audio })
        else { throw AppFailure("续录丢失音视频轨道") }
        let videoEnd = try await v.load(.timeRange).end.seconds
        let audioEnd = try await a.load(.timeRange).end.seconds
        print("连续 \(segments) 段，视频 \(frames) 帧 / \(videoEnd) 秒，音频 \(audio) 包 / \(audioEnd) 秒")
        try expect(abs(videoEnd - audioEnd) < 0.15, "续录后音视频时差过大")
    }

    static func media(_ file: URL) async throws {
        let bytes = try Data(contentsOf: file)
        let output = file.deletingPathExtension().appendingPathExtension(UUID().uuidString + ".mp4")
        let recorder = MovieCapture(file: output)
        let demux = FLVDemux()
        var i = 0, index = 0, video = 0, audio = 0, keys = 0
        var v = CMTime.invalid, a = CMTime.invalid
        let sizes = [1, 3, 7, 67, 337, 2003, 38991, 9907]
        while i < bytes.count {
            let n = min(bytes.count - i, sizes[index % sizes.count])
            try demux.append(bytes.subdata(in: i..<i + n)) { frame in
                if frame.video {
                    video += 1
                    if frame.key { keys += 1 }
                    try expect(!v.isValid || frame.dts > v)
                    v = frame.dts
                } else {
                    audio += 1
                    try expect(!a.isValid || frame.dts > a)
                    a = frame.dts
                }
                if frame.dts.seconds > 0.45 { recorder.offer(frame, audioHint: demux.audioFormat) }
            }
            i += n
            index += 1
            if index % 8 == 0 { try await Task.sleep(for: .milliseconds(2)) }
        }
        let lastMS = Int64((max(v.seconds, a.seconds) * 1000).rounded())
        try expect(demux.continuationMS > lastMS && demux.continuationMS - lastMS <= 100)
        try expect(FLVDemux(baseTimeMS: demux.continuationMS).continuationMS == demux.continuationMS)
        let listening = FLVDemux()
        listening.discardVideoPayload = true
        var heard = 0
        try listening.append(bytes) { frame in
            try expect(!frame.video)
            heard += 1
        }
        try expect(heard == audio)
        let result = await withCheckedContinuation { continuation in
            recorder.finish { continuation.resume(returning: $0) }
        }
        print(
            "文件 \(output.path) · \(demux.codec) \(demux.dimensions.width)x\(demux.dimensions.height) \(demux.sampleRate) Hz \(demux.channels) ch · 视频 \(video) 音频 \(audio) 关键帧 \(keys) · 末帧 \(v.seconds) \(a.seconds)"
        )
        try expect(demux.retainedBytes == 0 && video > 25 && keys >= 2 && audio > 50)
        try expect(abs(v.seconds - a.seconds) < 0.3)
        try expect(result.warning == nil && result.file != nil, result.warning ?? "录像")
        let asset = AVURLAsset(url: output)
        let tracks = try await asset.load(.tracks)
        try expect(tracks.contains { $0.mediaType == .video } && tracks.contains { $0.mediaType == .audio })
        let length = try await asset.load(.duration)
        try expect(length.seconds > 1)
        print("录像 \(length.seconds) 秒 · \(count) 项媒体检查通过")
    }
}
