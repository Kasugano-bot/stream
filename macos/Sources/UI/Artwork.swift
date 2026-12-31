import SwiftUI
import ImageIO
#if TESTING
import os
#endif

/// Do not retain full-resolution cover images or decode them on the UI thread.
final class ArtCache: @unchecked Sendable {
    static let shared = ArtCache()
    private let cache = NSCache<NSString, NSImage>()
    // While watching, retain a small set of original bytes. Returning to the
    // feed only has to decode visible thumbnails, without another network burst.
    private let originals = NSCache<NSString, NSData>()
    private let workers = OperationQueue()
    #if TESTING
    private let requests = OSAllocatedUnfairLock(initialState: (hits: 0, fetched: 0))
    var sample: (hits: Int, fetched: Int) { requests.withLock { $0 } }
    #endif
    init() {
        cache.countLimit = 180
        cache.totalCostLimit = 23 * 1024 * 1024
        originals.countLimit = 100
        originals.totalCostLimit = 3 * 1024 * 1024
        workers.name = "PureStream.thumbnails"
        workers.maxConcurrentOperationCount = 3
        workers.qualityOfService = .userInitiated
    }
    func releaseThumbnails() { cache.removeAllObjects() }
    func clear() {
        releaseThumbnails()
        originals.removeAllObjects()
    }
    func get(_ key: String) -> NSImage? { cache.object(forKey: key as NSString) }
    func image(for path: String, pixels: Int) async -> NSImage? {
        let cacheKey = "\(pixels)|" + path
        if let image = get(cacheKey) { return image }
        guard let url = path.https, !Task.isCancelled else { return nil }
        let bytes: Data
        if let stored = originals.object(forKey: path as NSString) {
            bytes = stored as Data
            #if TESTING
            requests.withLock { $0.hits += 1 }
            #endif
        } else {
            #if TESTING
            requests.withLock { $0.fetched += 1 }
            #endif
            var headers = ["Accept": "image/webp,image/*"]
            if let host = url.host, host.hasSuffix(".hdslb.com") { headers["Referer"] = Service.bilibili.root + "/" }
            guard let reply = try? await HTTP.shared.fetch(url, headers: headers, timeout: 7, limit: 3 * 1024 * 1024),
                !Task.isCancelled
            else { return nil }
            bytes = reply.bytes
        }
        return await withCheckedContinuation { continuation in
            workers.addOperation { [self] in
                guard
                    let source = CGImageSourceCreateWithData(
                        bytes as CFData,
                        [kCGImageSourceShouldCache: false] as CFDictionary),
                    let cg = CGImageSourceCreateThumbnailAtIndex(
                        source, 0,
                        [
                            kCGImageSourceCreateThumbnailFromImageAlways: true,
                            kCGImageSourceThumbnailMaxPixelSize: pixels,
                            kCGImageSourceCreateThumbnailWithTransform: true,
                            kCGImageSourceShouldCacheImmediately: true,
                        ] as CFDictionary)
                else {
                    continuation.resume(returning: nil)
                    return
                }
                let result = NSImage(cgImage: cg, size: NSSize(width: cg.width, height: cg.height))
                let cost = cg.bytesPerRow * cg.height
                if bytes.count <= min(cost / 2, 256 * 1024) {
                    originals.setObject(bytes as NSData, forKey: path as NSString, cost: bytes.count)
                }
                cache.setObject(result, forKey: cacheKey as NSString, cost: cost)
                continuation.resume(returning: result)
            }
        }
    }
}

struct Artwork: View {
    let path: String
    var pixels: Int = 480
    var symbol = "play.tv.fill"
    @LocalState private var image: NSImage?
    init(_ path: String, pixels: Int = 480, symbol: String = "play.tv.fill") {
        self.path = path
        self.pixels = pixels
        self.symbol = symbol
    }
    var body: some View {
        ZStack {
            Color.secondary.opacity(0.09)
            if let image {
                Color.clear
                    .overlay {
                        Image(nsImage: image).resizable().interpolation(.medium).scaledToFill()
                    }
                    .clipped()
            } else {
                Image(systemName: symbol).resizable().scaledToFit()
                    .frame(maxWidth: CGFloat(min(34, pixels / 4)), maxHeight: CGFloat(min(34, pixels / 4)))
                    .foregroundStyle(.secondary.opacity(0.42))
            }
        }
        .task(id: path) {
            image = ArtCache.shared.get("\(pixels)|" + path)
            if image == nil, !path.isEmpty {
                let loaded = await ArtCache.shared.image(for: path, pixels: pixels)
                if !Task.isCancelled { image = loaded }
            }
        }
        .onDisappear { image = nil }
        .accessibilityHidden(true)
    }
}
