import Foundation

private final class MessageLog: @unchecked Sendable {
    private let lock = NSLock()
    private var n = 0
    private var latest = ""
    func receive(_ messages: [Message]) { lock.withLock { n += messages.count } }
    func state(_ value: String) { lock.withLock { latest = value } }
    func read() -> String { lock.withLock { "\(latest) · \(n) 条消息" } }
}

extension Checks {
    static func codecs() throws {
        let pkt = ChatCodec.douyu("type@=chatmsg/nn@=用户/txt@=1@S2@A3/col@=1/")
        let msgs = ChatCodec.readDouyu(pkt + pkt)
        try expect(msgs.count == 2 && msgs[1].text == "1/2@3")
        let core = try JSON(["cmd": "DANMU_MSG", "info": [[0, 5, 1, 42], "你好", [0, "测试"]]]).encoded()
        let packet = ChatCodec.bili(5, core)
        let messages = try ChatCodec.readBili(packet)
        try expect(messages.first?.text == "你好" && messages.first?.kind == .top)
        let lines = ChatCodec.irc("@color=#AB0101;display-name=Test\\sName :test!t@t PRIVMSG #room :hello\r\n")
        try expect(lines.first?.name == "Test Name" && lines.first?.text == "hello" && lines.first?.color == 0xAB0101)
        var known = [String]()
        let publicChat = try JSON(
            text:
                #"{"data":[{"method":"WebcastChatMessage","msg_id":"1","payload":{"user":{"nickname":"用户"},"content":"文本"}},{"method":"WebcastGiftMessage","msg_id":"2","payload":{"text":"不显示"}}]}"#
        )
        let rows = LiveChat.webComments(publicChat, known: &known)
        try expect(rows.count == 1 && rows[0].name == "用户" && rows[0].text == "文本")
        try expect(LiveChat.webComments(publicChat, known: &known).isEmpty)
        var dedup = DuplicateChat()
        try expect(dedup.accept(messages, command: 7, now: 0).count == 1)
        try expect(dedup.accept(messages, command: 22, now: 0.3).isEmpty)
        try expect(dedup.accept(messages, command: 7, now: 0.4).count == 1)
        try expect(dedup.accept(messages, command: 7, now: 0.5).count == 1)
        try expect(dedup.accept(messages, command: 22, now: 2.1).count == 1)
        let first = Message(name: "A", text: "相同文字", deliveryID: 31)
        let repeated = Message(name: "A", text: "相同文字", deliveryID: 32)
        try expect(dedup.accept([first], command: 70, now: 3).count == 1)
        try expect(dedup.accept([first], command: 72, now: 3.08).isEmpty)
        try expect(dedup.accept([repeated], command: 70, now: 3.10).count == 1)
        try expect(dedup.accept([repeated], command: 70, now: 3.11).isEmpty)
        try expect(dedup.accept([first, repeated], command: 70, now: 4).count == 2)
        let kick = try JSON(
            text: #"{"event":"App\\Events\\ChatMessageEvent","data":{"content":"test","sender":{"username":"A"}}}"#)
        try expect(ChatCodec.kick(kick).first?.text == "test")
        let commands = try Tars.join(["channel": "100", "sub": "123", "uid": "1"])
        var parser = Tars(data: commands[1])
        let envelope = try parser.record(0)
        try expect(envelope[0].integer == 16)
        let abc = try Wire(Data([10, 3, 97, 98, 99, 16, 130, 1]))
        try expect(abc.text(1) == "abc" && abc.numbers[2] == 130)
        for n in 0...50 {
            let corrupt = Data(repeating: 0xff, count: n)
            try expect(Tars.messages(corrupt).isEmpty && ChatCodec.readDouyu(corrupt).isEmpty)
            try expect(try ChatCodec.readBili(corrupt).isEmpty)
            if n != 0 { try expect((try? Wire(corrupt)) == nil) }
        }
        try expect(OfflineRegion.candidate("127.0.0.1") == "127.0.0.1")
        try expect(OfflineRegion.candidate("::1") == "::1")
        try expect(OfflineRegion.candidate("") == nil)
        let db = URL(fileURLWithPath: "app/src/phone/assets/regions.psip")
        try expect(OfflineRegion.find("8.8.8.8", file: db) != nil)
        try expect(OfflineRegion.find("2400:3200::1", file: db) != nil)
        try expect(OfflineRegion.find("127.0.0.1", file: db) == "本地或保留地址")
    }
    static func chat(_ args: [String]) async throws {
        await withTaskGroup(of: String.self) { group in
            for id in args {
                guard let target = Room.jump(id) else { continue }
                group.addTask {
                    let endpoint = Endpoint(target.platform)
                    let log = MessageLog()
                    do {
                        let room = try await endpoint.broadcast(target)
                        let client = LiveChat(
                            room: room, endpoint: endpoint, emit: { log.receive($0) }, state: { log.state($0) })
                        let task = Task { await client.run() }
                        try await Task.sleep(for: .seconds(13))
                        task.cancel()
                        await task.value
                        return id + " " + log.read()
                    } catch { return id + " " + error.localizedDescription }
                }
            }
            for await result in group { print(result) }
        }
    }
}
