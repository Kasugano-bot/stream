import Foundation

/// Treat missing optional platform fields as empty values. Backup validation
/// checks the shapes of lists separately before applying a replacement.
struct JSON: @unchecked Sendable {
    let raw: Any
    init(_ value: Any) { raw = value }
    init(data: Data) throws { raw = try JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) }
    init(text: String) throws { try self.init(data: Data(text.utf8)) }
    var dict: [String: Any] { raw as? [String: Any] ?? [:] }
    var object: [String: JSON] { dict.mapValues(JSON.init) }
    var array: [JSON] { (raw as? [Any] ?? []).map(JSON.init) }
    var string: String { (raw as? String) ?? (raw as? NSNumber)?.stringValue ?? "" }
    var int: Int { Int(string) ?? (raw as? NSNumber)?.intValue ?? 0 }
    var double: Double { Double(string) ?? 0 }
    var bool: Bool { (raw as? Bool) ?? (string == "true" || string == "1") }
    var exists: Bool { !(raw is NSNull) }
    func has(_ key: String) -> Bool { dict[key] != nil }
    subscript(_ key: String) -> JSON { JSON(dict[key] ?? NSNull()) }
    subscript(_ index: Int) -> JSON {
        guard let items = raw as? [Any], items.indices.contains(index) else { return JSON(NSNull()) }
        return JSON(items[index])
    }
    func at(_ path: String) -> JSON {
        path.split(separator: ".")
            .reduce(self) { node, key in
                if node.raw is [Any], let i = Int(key) { return node[i] }
                return node[String(key)]
            }
    }
    func s(_ paths: String...) -> String {
        for key in paths {
            let value = at(key).string.trimmed
            if !value.isEmpty && value != "null" { return value }
        }
        return ""
    }
    func list(_ paths: String...) -> [JSON] {
        for key in paths {
            let nodes = at(key).array
            if !nodes.isEmpty { return nodes }
        }
        return []
    }
    func flag(_ key: String, _ fallback: Bool) -> Bool { has(key) ? self[key].bool : fallback }
    func number(_ key: String, _ fallback: Double, _ bound: ClosedRange<Double>) -> Double {
        guard let n = Double(self[key].string), n.isFinite else { return fallback }
        return n.clipped(bound)
    }
    func encoded() throws -> Data {
        try JSONSerialization.data(withJSONObject: raw, options: [.sortedKeys, .withoutEscapingSlashes])
    }

    /// Extract one JSON value from a server-rendered page without evaluating page scripts.
    static func embedded(in page: String, after marker: String) -> JSON? {
        guard let range = page.range(of: marker),
            let opening = page[range.upperBound...].firstIndex(where: { $0 == "{" || $0 == "[" })
        else { return nil }
        var depth = 0, string = false, escaped = false
        for index in page[opening...].indices {
            let token = page[index]
            if escaped { escaped = false; continue }
            if string && token == "\\" { escaped = true; continue }
            if token == "\"" { string.toggle(); continue }
            if string { continue }
            if token == "[" || token == "{" { depth += 1 }
            if token == "]" || token == "}" {
                depth -= 1
                if depth == 0 { return try? JSON(text: String(page[opening...index])) }
            }
        }
        return nil
    }
}
