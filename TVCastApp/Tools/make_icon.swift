// Draws the TVCast app icon into an .iconset directory (all sizes iconutil needs).
// Usage: make_icon <output.iconset>
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

func color(_ r: Int, _ g: Int, _ b: Int, _ a: CGFloat = 1) -> CGColor {
    CGColor(srgbRed: CGFloat(r) / 255, green: CGFloat(g) / 255, blue: CGFloat(b) / 255, alpha: a)
}

/// Draws the icon in a 1024×1024 design space scaled to `pixels`.
func drawIcon(pixels: Int) -> CGImage? {
    guard let space = CGColorSpace(name: CGColorSpace.sRGB),
          let ctx = CGContext(data: nil, width: pixels, height: pixels, bitsPerComponent: 8, bytesPerRow: 0,
                              space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else {
        return nil
    }
    let scale = CGFloat(pixels) / 1024
    ctx.scaleBy(x: scale, y: scale)
    ctx.setShouldAntialias(true)
    ctx.interpolationQuality = .high

    // Background: rounded square on the macOS icon grid (824 pt body, soft shadow).
    let body = CGRect(x: 100, y: 100, width: 824, height: 824)
    let bodyPath = CGPath(roundedRect: body, cornerWidth: 185, cornerHeight: 185, transform: nil)
    ctx.saveGState()
    ctx.setShadow(offset: CGSize(width: 0, height: -10), blur: 24, color: color(0, 0, 0, 0.35))
    ctx.addPath(bodyPath)
    ctx.setFillColor(color(15, 35, 90))
    ctx.fillPath()
    ctx.restoreGState()

    ctx.saveGState()
    ctx.addPath(bodyPath)
    ctx.clip()
    if let gradient = CGGradient(colorsSpace: space,
                                 colors: [color(42, 82, 190), color(12, 28, 78)] as CFArray,
                                 locations: [0, 1]) {
        ctx.drawLinearGradient(gradient, start: CGPoint(x: 512, y: 924), end: CGPoint(x: 512, y: 100), options: [])
    }
    ctx.restoreGState()

    let white = color(255, 255, 255)
    let accent = color(125, 211, 252)

    // TV screen outline.
    let screen = CGRect(x: 222, y: 330, width: 580, height: 390)
    ctx.addPath(CGPath(roundedRect: screen, cornerWidth: 54, cornerHeight: 54, transform: nil))
    ctx.setStrokeColor(white)
    ctx.setLineWidth(46)
    ctx.strokePath()

    // Stand: neck and base.
    ctx.setFillColor(white)
    ctx.addPath(CGPath(roundedRect: CGRect(x: 487, y: 250, width: 50, height: 70),
                       cornerWidth: 10, cornerHeight: 10, transform: nil))
    ctx.fillPath()
    ctx.addPath(CGPath(roundedRect: CGRect(x: 382, y: 222, width: 260, height: 44),
                       cornerWidth: 22, cornerHeight: 22, transform: nil))
    ctx.fillPath()

    // "Cast" arcs from the lower-left corner of the screen.
    let origin = CGPoint(x: 300, y: 408)
    ctx.setStrokeColor(accent)
    ctx.setLineCap(.round)
    ctx.setLineWidth(34)
    for radius in [92.0, 168.0, 244.0] {
        ctx.addArc(center: origin, radius: CGFloat(radius), startAngle: 0, endAngle: .pi / 2, clockwise: false)
        ctx.strokePath()
    }
    ctx.setFillColor(accent)
    ctx.fillEllipse(in: CGRect(x: origin.x - 28, y: origin.y - 28, width: 56, height: 56))

    return ctx.makeImage()
}

func writePNG(_ image: CGImage, to url: URL) -> Bool {
    guard let dest = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil) else {
        return false
    }
    CGImageDestinationAddImage(dest, image, nil)
    return CGImageDestinationFinalize(dest)
}

let args = CommandLine.arguments
guard args.count == 2 else {
    FileHandle.standardError.write(Data("usage: make_icon <output.iconset>\n".utf8))
    exit(2)
}
let outDir = URL(fileURLWithPath: args[1], isDirectory: true)
do {
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
} catch {
    FileHandle.standardError.write(Data("make_icon: \(error.localizedDescription)\n".utf8))
    exit(1)
}

// (file name, pixel size) pairs required by iconutil.
let variants: [(String, Int)] = [
    ("icon_16x16.png", 16), ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32), ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128), ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256), ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512), ("icon_512x512@2x.png", 1024),
]
for (name, pixels) in variants {
    guard let image = drawIcon(pixels: pixels), writePNG(image, to: outDir.appendingPathComponent(name)) else {
        FileHandle.standardError.write(Data("make_icon: failed to render \(name)\n".utf8))
        exit(1)
    }
}
print("make_icon: wrote \(variants.count) images to \(outDir.path)")
