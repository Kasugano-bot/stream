import Foundation

enum Playlist {
    static func attributes(_ value: String) -> [String: String] {
        let fields = value.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).last ?? ""
        var result = [String: String](), quoted = false, start = fields.startIndex
        func read(_ token: Substring) {
            let parts = token.split(separator: "=", maxSplits: 1)
            if parts.count == 2 {
                result[String(parts[0]).trimmed.uppercased()] = String(parts[1]).trimmed
                    .trimmingCharacters(in: CharacterSet(charactersIn: "\""))
            }
        }
        for i in fields.indices {
            if fields[i] == "\"" { quoted.toggle() }
            if fields[i] == "," && !quoted {
                read(fields[start..<i])
                start = fields.index(after: i)
            }
        }
        read(fields[start...])
        return result
    }
    static func variants(_ text: String, base: URL, referer: String) -> [Source] {
        var info: [String: String]?, external = Set<String>(), names = [String: String]()
        let lines = text.components(separatedBy: .newlines).map(\.trimmed)
        for line in lines where line.hasPrefix("#EXT-X-MEDIA:") {
            let d = attributes(line)
            if let key = d["GROUP-ID"] {
                if d["TYPE"] == "AUDIO" && d["URI"] != nil { external.insert(key) }
                if let name = d["NAME"] { names[key] = name }
            }
        }
        var sources = [Source]()
        for value in lines {
            if value.hasPrefix("#EXT-X-STREAM-INF:") { info = attributes(value); continue }
            if value.isEmpty || value.hasPrefix("#") { continue }
            guard let track = info else { continue }
            info = nil
            // A separate rendition must be opened through the master so audio isn't lost.
            if let audio = track["AUDIO"], external.contains(audio) { continue }
            guard let url = URL(string: value, relativeTo: base)?.absoluteURL, url.scheme == "https" else { continue }
            let resolution = (track["RESOLUTION"] ?? "").split(separator: "x").compactMap { Int($0) }
            let height = resolution.count == 2 ? min(resolution[0], resolution[1]) : 0
            let bandwidth = (Int(track["BANDWIDTH"] ?? "") ?? 0) / 1000
            let video = track["VIDEO"] ?? ""
            let codecs = (track["CODECS"] ?? "").lowercased()
            let codec =
                codecs.contains("avc")
                ? "AVC"
                : codecs.contains("hev") || codecs.contains("hvc") ? "HEVC" : codecs.contains("av01") ? "AV1" : ""
            let onlyAudio =
                video.lowercased().contains("audio") || (height == 0 && codec.isEmpty && codecs.hasPrefix("mp4a"))
            var label = names[video] ?? track["NAME"] ?? (height > 0 ? "\(height)p" : "\(bandwidth) kbps")
            if video == "chunked" || label.lowercased().contains("source") { label = "原画" }
            if onlyAudio { label = "独立音频" }
            sources.append(
                Source(
                    url: url, quality: label, line: url.host ?? "HLS", format: .hls,
                    codec: codec, bitrate: bandwidth, height: height, audioOnly: onlyAudio, referer: referer))
        }
        return sources.sorted { ($0.audioOnly ? -1 : $0.bitrate) > ($1.audioOnly ? -1 : $1.bitrate) }.unique(by: \.id)
    }
}
