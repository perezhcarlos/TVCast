// Draws the launcher icon and the TV banner. Run by hand when the artwork changes:
//   swift tools/make_icons.swift res/drawable-nodpi
import AppKit

func png(_ w: Int, _ h: Int, _ path: String, _ draw: (CGContext) -> Void) {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: w, pixelsHigh: h, bitsPerSample: 8,
                               samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                               colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    let g = NSGraphicsContext(bitmapImageRep: rep)!
    NSGraphicsContext.current = g
    draw(g.cgContext)
    g.flushGraphics()
    try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: path))
}

func background(_ c: CGContext, _ r: CGRect, radius: CGFloat) {
    let path = CGPath(roundedRect: r, cornerWidth: radius, cornerHeight: radius, transform: nil)
    c.addPath(path); c.clip()
    let colors = [CGColor(red: 0.07, green: 0.16, blue: 0.36, alpha: 1),
                  CGColor(red: 0.04, green: 0.45, blue: 0.62, alpha: 1)] as CFArray
    let grad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1])!
    c.drawLinearGradient(grad, start: CGPoint(x: r.minX, y: r.maxY), end: CGPoint(x: r.maxX, y: r.minY), options: [])
}

// A screen outline with "cast" arcs in its lower-left corner, inside box b.
func glyph(_ c: CGContext, _ b: CGRect) {
    let lw = b.width * 0.07
    c.setStrokeColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1))
    c.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1))
    c.setLineWidth(lw); c.setLineCap(.round); c.setLineJoin(.round)
    let s = CGRect(x: b.minX, y: b.minY + b.height * 0.14, width: b.width, height: b.height * 0.72)
    let p = CGMutablePath()
    p.move(to: CGPoint(x: s.minX, y: s.minY + s.height * 0.62))
    p.addLine(to: CGPoint(x: s.minX, y: s.maxY))
    p.addLine(to: CGPoint(x: s.maxX, y: s.maxY))
    p.addLine(to: CGPoint(x: s.maxX, y: s.minY))
    p.addLine(to: CGPoint(x: s.minX + s.width * 0.62, y: s.minY))
    c.addPath(p); c.strokePath()
    let o = CGPoint(x: s.minX, y: s.minY)
    for f in [0.24, 0.44] as [CGFloat] {
        c.addArc(center: o, radius: s.width * f, startAngle: 0, endAngle: .pi / 2, clockwise: false)
        c.strokePath()
    }
    c.fillEllipse(in: CGRect(x: o.x - lw * 0.7, y: o.y - lw * 0.7, width: lw * 1.6, height: lw * 1.6))
}

let dir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "."

png(192, 192, dir + "/icon.png") { c in
    background(c, CGRect(x: 0, y: 0, width: 192, height: 192), radius: 40)
    glyph(c, CGRect(x: 44, y: 40, width: 104, height: 104))
}

png(320, 180, dir + "/banner.png") { c in
    background(c, CGRect(x: 0, y: 0, width: 320, height: 180), radius: 0)
    glyph(c, CGRect(x: 24, y: 52, width: 76, height: 76))
    let attrs: [NSAttributedString.Key: Any] = [
        .font: NSFont.systemFont(ofSize: 40, weight: .semibold),
        .foregroundColor: NSColor.white]
    NSAttributedString(string: "OpenCast", attributes: attrs).draw(at: CGPoint(x: 120, y: 66))
}
