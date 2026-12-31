import Foundation

@inline(never) func scan(_ bytes: UnsafeBufferPointer<UInt8>, _ seed: UInt64) -> UInt64 {
    var pos = 13, value = seed
    while pos + 15 <= bytes.count {
        let length = Int(bytes[pos + 1]) << 16 | Int(bytes[pos + 2]) << 8 | Int(bytes[pos + 3])
        if length == 0 || pos + 15 + length > bytes.count { break }
        let stamp =
            UInt64(bytes[pos + 7]) << 24 | UInt64(bytes[pos + 4]) << 16 | UInt64(bytes[pos + 5]) << 8
            | UInt64(bytes[pos + 6])
        let first = bytes[pos] == 9 && bytes[pos + 11] >> 4 == 1
        value = (value &* 31) &+ stamp &+ UInt64(length) &+ (first ? 1 : 0)
        pos += length + 15
    }
    return value
}

let data = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
let repetitions = Int(CommandLine.arguments[2])!
var result: UInt64 = 0
data.withUnsafeBytes { raw in
    let bytes = raw.bindMemory(to: UInt8.self)
    let start = DispatchTime.now().uptimeNanoseconds
    for _ in 0..<repetitions { result = scan(bytes, result) }
    print(result, DispatchTime.now().uptimeNanoseconds - start)
}
