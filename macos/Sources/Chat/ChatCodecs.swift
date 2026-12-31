import Foundation

enum ChatCodec {
    static func douyu(_ text: String) -> Data {
        let bytes = Data(text.utf8) + Data([0])
        var d = Data()
        for _ in 0..<2 { d.integer(UInt32(bytes.count + 8), little: true) }
        d.integer(UInt32(689), little: true)
        d += bytes
        return d
    }
    static func readDouyu(_ d: Data) -> [Message] {
        var offset = 0, result = [Message]()
        let colors = [0xffffff, 0xff5555, 0x2cff65, 0x59bfff, 0xff9e45, 0xf180ff, 0xff8db3, 0x87edef]
        while offset + 12 <= d.count {
            guard let size = d.unpack(offset, 4, little: true), size >= 9, offset + size + 4 <= d.count else { break }
            let body = String(decoding: d[offset + 12..<offset + size + 3], as: UTF8.self)
            offset += size + 4
            if !body.hasPrefix("type@=chatmsg/") { continue }
            var fields = [String: String]()
            for pair in body.split(separator: "/") {
                guard let sep = pair.range(of: "@=") else { continue }
                let key = String(pair[..<sep.lowerBound])
                if ["nn", "txt", "col"].contains(key) {
                    fields[key] = pair[sep.upperBound...].replacingOccurrences(of: "@S", with: "/")
                        .replacingOccurrences(of: "@A", with: "@")
                }
            }
            if let content = fields["txt"], !content.isEmpty {
                let c = Int(fields["col"] ?? "") ?? 0
                result.append(
                    Message(
                        name: fields["nn"] ?? "斗鱼用户", text: content,
                        color: colors.indices.contains(c) ? colors[c] : 0xffffff))
            }
        }
        return result
    }
    static func bili(_ op: UInt32, _ body: Data) -> Data {
        var data = Data()
        data.integer(UInt32(body.count + 16))
        data.integer(UInt16(16))
        data.integer(UInt16(1))
        data.integer(op)
        data.integer(UInt32(1))
        data += body
        return data
    }
    static func readBili(_ data: Data, depth: Int = 0) throws -> [Message] {
        guard depth < 3 else { return [] }
        var i = 0, messages = [Message]()
        while i + 16 <= data.count && messages.count < 256 {
            guard let n = data.unpack(i), let header = data.unpack(i + 4, 2), header >= 16, n >= header,
                i + n <= data.count, let operation = data.unpack(i + 8)
            else { break }
            let version = data.unpack(i + 6, 2)
            let body = data.subdata(in: i + header..<i + n)
            i += n
            if version == 2 || version == 3 {
                if let raw = (version == 2 ? body.expanded() : body.brotli()) {
                    messages += try readBili(raw, depth: depth + 1).prefix(256 - messages.count)
                }
                continue
            }
            guard let json = try? JSON(data: body) else { continue }
            if operation == 8 && json["code"].int != 0 { throw AppFailure("B 站弹幕连接未获许可") }
            guard operation == 5 else { continue }
            let cmd = json.s("cmd")
            if cmd.hasPrefix("DANMU_MSG") {
                let v = json["info"]
                let mode = v[0][1].int
                messages.append(
                    Message(
                        name: v[2][1].string, text: v[1].string, color: v[0][3].int,
                        kind: mode == 4 ? .bottom : mode == 5 ? .top : .scroll))
            } else if cmd == "SUPER_CHAT_MESSAGE" {
                messages.append(
                    Message(
                        name: json.s("data.user_info.uname"), text: json.s("data.message"), color: 0xffca56,
                        kind: .highlight))
            } else if cmd == "NOTICE_MSG" {
                messages.append(Message(name: "公告", text: json.s("msg_common", "msg_self").plain, kind: .system))
            }
        }
        return messages
    }
    static func irc(_ raw: String) -> [Message] {
        var rows = [Message]()
        for line in raw.split(whereSeparator: \.isNewline) {
            guard let range = line.range(of: " PRIVMSG #"), let colon = line[range.upperBound...].range(of: " :") else {
                continue
            }
            let text = String(line[colon.upperBound...])
            var nick = "", color = 0xffffff
            if line.first == "@", let end = line.firstIndex(of: " ") {
                for item in line[line.index(after: line.startIndex)..<end].split(separator: ";") {
                    let pair = item.split(separator: "=", maxSplits: 1)
                    if pair.count != 2 { continue }
                    if pair[0] == "display-name" {
                        nick = pair[1].replacingOccurrences(of: "\\s", with: " ")
                            .replacingOccurrences(of: "\\:", with: ";")
                    }
                    if pair[0] == "color" { color = Int(pair[1].dropFirst(), radix: 16) ?? 0xffffff }
                }
            }
            if nick.isEmpty {
                nick = String(
                    line[..<range.lowerBound].split(separator: "!").first?.split(separator: ":").last ?? "Twitch")
            }
            rows.append(Message(name: nick, text: text, color: color))
        }
        return rows
    }

    static func kick(_ packet: JSON) -> [Message] {
        guard packet.s("event").contains("ChatMessage") else { return [] }
        let body = (try? JSON(text: packet.s("data"))) ?? packet["data"]
        let color = Int(body.s("sender.identity.color").replacingOccurrences(of: "#", with: ""), radix: 16) ?? 0xffffff
        let message = body.s("content")
            .replacingOccurrences(of: #"\[emote:\d+:([^\]]+)\]"#, with: "[$1]", options: .regularExpression)
        return message.isEmpty ? [] : [Message(name: body.s("sender.username"), text: message, color: color)]
    }
}

/// Small, bounded reader for Huya's JCE/Tars push envelopes.
struct Tars {
    indirect enum Value {
        case number(Int), text(String), bytes(Data), object([Int: Value]), list([Value]), empty
        subscript(_ index: Int) -> Value { if case .object(let x) = self { return x[index] ?? .empty }; return .empty }
        var integer: Int { if case .number(let x) = self { return x }; return 0 }
        var string: String { if case .text(let s) = self { return s }; return "" }
        func decoded() throws -> Value {
            if case .bytes(let data) = self { var r = Tars(data: data); return try r.record(0) }
            return .empty
        }
    }
    let data: Data
    var index = 0
    private static let error = AppFailure("弹幕数据不完整")
    mutating func read(_ n: Int) throws -> Int {
        guard let value = data.unpack(index, n) else { throw Self.error }
        index += n
        return value
    }
    mutating func take(_ n: Int) throws -> Data {
        guard n >= 0, n <= data.count - index else { throw Self.error }
        defer { index += n }
        return data.subdata(in: index..<index + n)
    }
    mutating func record(_ depth: Int) throws -> Value {
        var fields = [Int: Value]()
        while index < data.count {
            let h = try read(1)
            if h & 15 == 11 { break }
            let tag = h >> 4 == 15 ? try read(1) : h >> 4
            fields[tag] = try parse(h & 15, depth + 1)
        }
        return .object(fields)
    }
    mutating func field(_ depth: Int) throws -> Value {
        let h = try read(1)
        if h >> 4 == 15 { _ = try read(1) }
        return try parse(h & 15, depth + 1)
    }
    mutating func parse(_ type: Int, _ depth: Int) throws -> Value {
        guard depth <= 16 else { throw Self.error }
        switch type {
        case 0...3: return .number(try read(1 << type))
        case 4, 5: _ = try read(type == 4 ? 4 : 8); return .empty
        case 6, 7:
            let n = try read(type == 6 ? 1 : 4)
            return .text(String(decoding: try take(n), as: UTF8.self))
        case 8, 9:
            let n = try field(depth).integer
            guard (0...2048).contains(n) else { throw Self.error }
            var items = [Value]()
            for _ in 0..<(type == 8 ? n * 2 : n) { items.append(try field(depth)) }
            return .list(items)
        case 10: return try record(depth)
        case 12: return .number(0)
        case 13:
            guard try read(1) & 15 == 0 else { throw Self.error }
            let n = try field(depth).integer
            return .bytes(try take(n))
        default: throw Self.error
        }
    }
    static func join(_ metadata: [String: String]) throws -> [Data] {
        guard let channel = Int64(metadata["channel"] ?? ""), channel > 0 else { throw error }
        func envelope(_ type: UInt8, _ body: Data) -> Data {
            var out = Data([0, type, 0x1d, 0, 2])
            out.integer(UInt32(body.count))
            out += body
            return out
        }
        var profile = Data([3])
        profile.integer(Int64(metadata["uid"] ?? "") ?? 0)
        profile += Data([16, 1, 38, 0, 54, 0, 67])
        profile.integer(channel)
        profile.append(83)
        profile.integer(Int64(metadata["sub"] ?? "") ?? channel)
        profile += Data([108, 124])
        var group = Data([9, 0, 2])
        for name in ["live:\(channel)", "chat:\(channel)"] {
            group += Data([6, UInt8(name.utf8.count)]) + Data(name.utf8)
        }
        group += Data([22, 0])
        return [envelope(1, profile), envelope(16, group)]
    }
    static func messages(_ data: Data) -> [Message] { delivery(data).rows }
    static func delivery(_ data: Data) -> (channel: Int, rows: [Message]) {
        var reader = Tars(data: data)
        guard let outer = try? reader.record(0), let push = try? outer[1].decoded() else { return (0, []) }
        let command = outer[0].integer
        var packets = [(Value, Int)]()
        let group = command == 7 ? push[4].string : push[0].string
        let channel = command * 10 + (group.hasPrefix("live:") ? 1 : group.hasPrefix("chat:") ? 2 : 0)
        if command == 7 && push[1].integer == 1400 { packets.append((push[2], push[5].integer)) }
        if command == 22, case .list(let many) = push[1] {
            packets += many.filter { $0[0].integer == 1400 }.map { ($0[1], $0[2].integer) }
        }
        return (
            channel,
            packets.compactMap { value, number in
                guard let msg = try? value.decoded(), !msg[3].string.isEmpty else { return nil }
                let mode = msg[6][3].integer
                let rgb = msg[6][0].integer > 0 ? msg[6][0].integer : msg[5][0].integer
                return Message(
                    name: msg[0][2].string.or("虎牙用户"), text: msg[3].string, color: rgb > 0 ? rgb & 0xffffff : 0xffffff,
                    kind: mode == 2 ? .top : mode == 3 ? .bottom : .scroll, deliveryID: number != 0 ? number : nil)
            }
        )
    }
}
