import Compression
import Foundation

/// Build-only transform, run on the signing machine. Preserve range keys and
/// identifiers exactly so both clients continue to use the same data source.
@main enum PackRegions {
    static func main() throws {
        let args = CommandLine.arguments
        guard args.count == 3 else { throw AppFailure("需要 Android 资源文件与输出路径") }
        let input = try Data(contentsOf: URL(fileURLWithPath: args[1]))
        let output = URL(fileURLWithPath: args[2])
        let widths = [4, 16, 0, 0]
        let counts = (1...4).compactMap { input.unpack(4 * $0) }
        guard input.unpack(0) == OfflineRegion.original, counts.count == 4,
            counts.allSatisfy({ (1...4096).contains($0) })
        else { throw AppFailure("IP 索引格式错误") }
        let header = zip(counts, widths).reduce(20) { $0 + $1.0 * ($1.1 + 8) }
        guard input.count > header else { throw AppFailure("IP 索引目录不完整") }
        var directory = Data()
        directory.integer(UInt32(OfflineRegion.packed))
        directory.append(input[4..<20])
        var payload = Data(), cursor = 20
        let group = OfflineRegion.pageBlocks
        for (count, width) in zip(counts, widths) {
            for first in stride(from: 0, to: count, by: group) {
                let end = min(count, first + group)
                var raw = Data(), starts = Data()
                for j in 0..<group {
                    starts.integer(UInt32(raw.count))
                    if first + j < end {
                        let at = cursor + j * (width + 8) + width
                        guard let bytes = OfflineRegion.block(input, at: at, index: first + j) else {
                            throw AppFailure("无法读取 IP 数据块")
                        }
                        raw.append(bytes)
                    }
                }
                guard raw.count <= OfflineRegion.maximumPage else { throw AppFailure("IP 索引页过大") }
                let capacity = raw.count * 2 + 1024
                var packed = Data(count: capacity)
                let size = raw.withUnsafeBytes { source in
                    packed.withUnsafeMutableBytes { dest in
                        compression_encode_buffer(
                            dest.bindMemory(to: UInt8.self).baseAddress!, capacity,
                            source.bindMemory(to: UInt8.self).baseAddress!, raw.count, nil, COMPRESSION_LZMA)
                    }
                }
                guard size > 0 else { throw AppFailure("压缩 IP 数据块失败") }
                for _ in first..<end {
                    directory.append(input[cursor..<cursor + width])
                    directory.integer(UInt32(header + payload.count))
                    directory.integer(UInt32(size + 4 + starts.count))
                    cursor += width + 8
                }
                payload.integer(UInt32(raw.count))
                payload.append(starts)
                payload.append(packed.prefix(size))
            }
        }
        guard directory.count == header else { throw AppFailure("IP 索引目录长度错误") }
        let result = directory + payload
        cursor = 20
        for (count, width) in zip(counts, widths) {
            for index in 0..<count {
                let key = cursor..<cursor + width
                let offset = cursor + width
                guard input[key] == result[key], let reference = OfflineRegion.block(input, at: offset, index: index),
                    OfflineRegion.block(result, at: offset, index: index) == reference
                else {
                    throw AppFailure("打包后的 IP 索引与手机数据不一致")
                }
                cursor += width + 8
            }
        }
        guard result.count < input.count else { throw AppFailure("压缩后的 IP 索引体积异常") }
        try result.write(to: output, options: .atomic)
        print("IP 索引逐块验证通过 · \(counts.reduce(0,+)) 块 · \(input.count) → \(result.count) 字节")
    }
}
