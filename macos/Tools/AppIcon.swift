import AppKit

// The Android launcher motif, at desktop icon sizes and with a macOS inset.
let destination = URL(fileURLWithPath: CommandLine.arguments[1])
for size in [16, 32, 128, 256, 512] {
    for density in 1...2 {
        let n = size * density
        let bitmap = NSBitmapImageRep(
            bitmapDataPlanes: nil, pixelsWide: n, pixelsHigh: n, bitsPerSample: 8,
            samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0,
            bitsPerPixel: 0)!
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: bitmap)
        let context = NSGraphicsContext.current!.cgContext
        let scale = CGFloat(n) / 108
        context.translateBy(x: 0, y: CGFloat(n))
        context.scaleBy(x: scale, y: -scale)
        let rect = CGRect(x: 10, y: 10, width: 88, height: 88)
        let background = CGPath(roundedRect: rect, cornerWidth: 20, cornerHeight: 20, transform: nil)
        context.saveGState()
        context.setShadow(
            offset: CGSize(width: 0, height: -scale * 2), blur: scale * 3,
            color: NSColor.black.withAlphaComponent(0.3).cgColor)
        context.addPath(background)
        context.fillPath()
        context.restoreGState()
        context.addPath(background)
        context.clip()
        // A solid base retains the launcher motif without gradient dithering
        // that otherwise dominates the 1024px PNG and the final archive.
        context.setFillColor(CGColor(red: 0.077, green: 0.126, blue: 0.244, alpha: 1))
        context.fill(rect)
        context.move(to: CGPoint(x: 0, y: 54))
        context.addCurve(to: CGPoint(x: 108, y: 44), control1: CGPoint(x: 30, y: 34), control2: CGPoint(x: 78, y: 74))
        context.addLines(between: [
            CGPoint(x: 108, y: 44), CGPoint(x: 108, y: 108), CGPoint(x: 0, y: 108), CGPoint(x: 0, y: 54),
        ])
        context.setFillColor(CGColor(red: 0.14, green: 0.24, blue: 0.42, alpha: 0.72))
        context.fillPath()
        context.setLineWidth(size > 16 ? 4.8 : 6)
        context.setLineCap(.round)
        for (a, b, color) in [
            (-90.0, 151.0, CGColor(red: 0.43, green: 0.91, blue: 0.98, alpha: 1)),
            (200.0, 253.0, CGColor(red: 0.67, green: 0.54, blue: 1, alpha: 1)),
        ] {
            context.addArc(
                center: CGPoint(x: 54, y: 54), radius: 29, startAngle: a * .pi / 180, endAngle: b * .pi / 180,
                clockwise: false)
            context.setStrokeColor(color)
            context.strokePath()
        }
        context.setFillColor(CGColor(gray: 1, alpha: 1))
        context.move(to: CGPoint(x: 45, y: 40))
        context.addQuadCurve(to: CGPoint(x: 49, y: 37.5), control: CGPoint(x: 45, y: 35))
        context.addLine(to: CGPoint(x: 71, y: 51))
        context.addQuadCurve(to: CGPoint(x: 71, y: 56), control: CGPoint(x: 75, y: 53.5))
        context.addLine(to: CGPoint(x: 49, y: 69.5))
        context.addQuadCurve(to: CGPoint(x: 45, y: 67), control: CGPoint(x: 45, y: 72))
        context.fillPath()
        context.setFillColor(CGColor(red: 1, green: 0.33, blue: 0.44, alpha: 1))
        context.fillEllipse(in: CGRect(x: 69, y: 27, width: 12, height: 12))
        NSGraphicsContext.restoreGraphicsState()
        let file = "icon_\(size)x\(size)" + (density == 2 ? "@2x" : "") + ".png"
        try bitmap.representation(using: .png, properties: [:])!.write(to: destination.appendingPathComponent(file))
    }
}
