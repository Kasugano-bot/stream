import Foundation
import zlib
import Compression

extension Data {
    mutating func integer<T: FixedWidthInteger>(_ value: T, little: Bool = false) {
        var n = little ? value.littleEndian : value.bigEndian
        Swift.withUnsafeBytes(of: &n) { append(contentsOf: $0) }
    }
    func unpack(_ offset: Int, _ width: Int = 4, little: Bool = false) -> Int? {
        guard offset >= 0, (1...8).contains(width), offset <= count - width else { return nil }
        var n = 0
        for i in 0..<width { n = (n << 8) | Int(self[startIndex + offset + (little ? width - 1 - i : i)]) }
        return n
    }
    func brotli(limit: Int = 4 * 1024 * 1024) -> Data? {
        guard !isEmpty && count <= limit && limit > 0 else { return nil }
        return withUnsafeBytes { ptr in
            guard let input = ptr.bindMemory(to: UInt8.self).baseAddress else { return nil }
            var size = Swift.min(limit + 1, Swift.max(16 * 1024, count * 4))
            while size <= limit + 1 {
                var result = Data(count: size)
                let n = result.withUnsafeMutableBytes { out in
                    compression_decode_buffer(
                        out.bindMemory(to: UInt8.self).baseAddress!, size, input, count, nil, COMPRESSION_BROTLI)
                }
                if n <= 0 { return nil }
                if n < size { result.count = n; return result }
                if size == limit + 1 { break }
                size = Swift.min(limit + 1, size * 2)
            }
            return nil
        }
    }
    func expanded(limit: Int = 4 * 1024 * 1024) -> Data? {
        guard count > 0 && count < 8 * 1024 * 1024, limit > 0 else { return nil }
        var stream = z_stream()
        guard inflateInit2_(&stream, 47, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK else { return nil }
        defer { inflateEnd(&stream) }
        return withUnsafeBytes { input in
            stream.next_in = UnsafeMutablePointer(mutating: input.bindMemory(to: Bytef.self).baseAddress)
            stream.avail_in = uInt(input.count)
            var result = Data()
            var chunk = [UInt8](repeating: 0, count: Swift.min(32 * 1024, limit))
            while true {
                let status = chunk.withUnsafeMutableBytes { output -> Int32 in
                    stream.next_out = output.bindMemory(to: Bytef.self).baseAddress
                    stream.avail_out = uInt(output.count)
                    return inflate(&stream, Z_NO_FLUSH)
                }
                let n = chunk.count - Int(stream.avail_out)
                guard n <= limit - result.count else { return nil }
                result.append(contentsOf: chunk.prefix(n))
                if status == Z_STREAM_END { return result }
                if status != Z_OK || n == 0 { return nil }
            }
        }
    }
}

enum OfflineRegion {
    static let original = 0x50534932  // PSI2, Android source table
    static let packed = 0x50534933  // PSI3, same ranges, four blocks per LZMA page
    static let pageBlocks = 4
    static let maximumPage = 128 * 1024

    static func block(_ table: Data, at: Int, index: Int) -> Data? {
        guard let offset = table.unpack(at), let size = table.unpack(at + 4),
            (5...262144).contains(size), offset + size <= table.count,
            let n = table.unpack(offset), (1...maximumPage).contains(n)
        else { return nil }
        if table.unpack(0) == original {
            guard let bytes = table.subdata(in: offset + 4..<offset + size).expanded(limit: n),
                bytes.count == n
            else { return nil }
            return bytes
        }
        let header = 4 * (1 + pageBlocks)
        let position = index % pageBlocks
        guard table.unpack(0) == packed, size > header, position >= 0,
            let start = table.unpack(offset + 4 + 4 * position),
            let end = position == pageBlocks - 1 ? n : table.unpack(offset + 8 + 4 * position),
            start < end, end <= n
        else { return nil }
        // Inflate one page only, with one extra byte to detect overlong output.
        return table.withUnsafeBytes { input in
            guard let base = input.bindMemory(to: UInt8.self).baseAddress else { return nil }
            var page = Data(count: n + 1)
            let decoded = page.withUnsafeMutableBytes { out in
                compression_decode_buffer(
                    out.bindMemory(to: UInt8.self).baseAddress!, n + 1,
                    base + offset + header, size - header, nil, COMPRESSION_LZMA)
            }
            return decoded == n ? page.subdata(in: start..<end) : nil
        }
    }

    /// An in-flight URLSession transfer may not yet have connection metrics.
    /// The system resolver is only a reference and never replaces the actual peer.
    static func candidate(_ host: String) -> String? {
        guard !host.isEmpty, host.utf8.count <= 255 else { return nil }
        var hints = addrinfo()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        var first: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, nil, &hints, &first) == 0, let first else { return nil }
        defer { freeaddrinfo(first) }
        var current: UnsafeMutablePointer<addrinfo>? = first
        while let entry = current?.pointee {
            defer { current = entry.ai_next }
            guard let address = entry.ai_addr, entry.ai_family == AF_INET || entry.ai_family == AF_INET6 else {
                continue
            }
            var label = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(address, entry.ai_addrlen, &label, socklen_t(label.count), nil, 0, NI_NUMERICHOST) == 0 {
                return String(decoding: label.prefix(while: { $0 != 0 }).map { UInt8(bitPattern: $0) }, as: UTF8.self)
            }
        }
        return nil
    }
    static func find(
        _ address: String, file: URL? = Bundle.main.url(forResource: "regions", withExtension: "psip")
    ) -> String? {
        let v6 = address.contains(":")
        var key = [UInt8](repeating: 0, count: v6 ? 16 : 4)
        guard inet_pton(v6 ? AF_INET6 : AF_INET, address, &key) == 1 else { return nil }
        if !v6
            && (key[0] == 127 || key[0] == 10 || key[0] == 0 || (key[0] == 192 && key[1] == 168)
                || (key[0] == 172 && (16...31).contains(key[1])) || (key[0] == 198 && (18...19).contains(key[1])))
        {
            return "本地或保留地址"
        }
        if v6 && ((key[0] & 0xfe) == 0xfc || key.dropLast().allSatisfy { $0 == 0 }) { return "本地或保留地址" }
        guard let file, let table = try? Data(contentsOf: file, options: .mappedIfSafe),
            [original, packed].contains(table.unpack(0) ?? 0),
            let v4Count = table.unpack(4), let v6Count = table.unpack(8), let places = table.unpack(12),
            let networks = table.unpack(16),
            (1...4096).contains(v4Count), (1...4096).contains(v6Count), (1...128).contains(places),
            (1...128).contains(networks)
        else { return nil }
        let v6Start = 20 + 12 * v4Count, placeStart = v6Start + 24 * v6Count
        let networkStart = placeStart + 8 * places
        guard table.count >= networkStart + 8 * networks else { return nil }
        func label(_ id: Int, _ start: Int, _ count: Int) -> String? {
            guard id / 512 < count, let data = block(table, at: start + 8 * (id / 512), index: id / 512) else {
                return nil
            }
            let labels = data.split(separator: 10, omittingEmptySubsequences: false)
            guard id % 512 < labels.count else { return nil }
            return String(decoding: labels[id % 512], as: UTF8.self)
        }
        let base = v6 ? v6Start : 20
        let stride = key.count + 8
        var low = 0, high = v6 ? v6Count : v4Count
        while low + 1 < high {
            let mid = (low + high) / 2, i = base + mid * stride
            if key.lexicographicallyPrecedes(table[i..<i + key.count]) { high = mid } else { low = mid }
        }
        let start = base + low * stride
        var current = Array(table[start..<start + key.count])
        guard let ranges = block(table, at: start + key.count, index: low), let count = ranges.unpack(0, 2),
            (1...4096).contains(count),
            ranges.count >= count * 4 + 2
        else { return nil }
        let ids = ranges.count - count * 4
        var cursor = 2, selected = 0
        for row in 1..<count {
            guard cursor < ids else { return nil }
            let tag = Int(ranges[cursor]), len = (tag & 15) + 1
            var p = current.count - 1 - (tag >> 4), carry = 0
            cursor += 1
            guard len <= p + 1, cursor + len <= ids else { return nil }
            for byte in ranges[cursor..<cursor + len].reversed() {
                let total = Int(current[p]) + Int(byte) + carry
                current[p] = UInt8(truncatingIfNeeded: total)
                carry = total >> 8
                p -= 1
            }
            while carry != 0 {
                guard p >= 0 else { return nil }
                let total = Int(current[p]) + carry
                current[p] = UInt8(truncatingIfNeeded: total)
                carry = total >> 8
                p -= 1
            }
            if key.lexicographicallyPrecedes(current) { break }
            selected = row
            cursor += len
        }
        guard let code = ranges.unpack(ids + 2 * selected, 2),
            let provider = ranges.unpack(ids + 2 * (count + selected), 2),
            let place = label(code, placeStart, places), let network = label(provider, networkStart, networks)
        else { return nil }
        var pieces = place.components(separatedBy: "|")
        guard pieces.count == 3 else { return nil }
        pieces[0] = Locale(identifier: "zh_CN").localizedString(forRegionCode: pieces[0]) ?? pieces[0]
        pieces.append(network)
        return pieces.filter { !$0.isEmpty }.unique().joined(separator: " · ")
    }
}
