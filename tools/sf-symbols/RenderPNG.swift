import AppKit
import Foundation

// args: outDir weight pointSize name1 [name2 ...]
let args = CommandLine.arguments
guard args.count >= 5 else { FileHandle.standardError.write("usage: outDir weight pt names...\n".data(using:.utf8)!); exit(2) }
let outDir = args[1]
let weightName = args[2].lowercased()
let pt = CGFloat(Double(args[3]) ?? 1024)

// Bootstrap AppKit so NSImage(systemSymbolName:) reliably resolves symbols
// even when launched from a non-interactive shell.
let app = NSApplication.shared
app.setActivationPolicy(.accessory)
app.finishLaunching()

let weightMap: [String: NSFont.Weight] = [
    "ultralight": .ultraLight, "thin": .thin, "light": .light, "regular": .regular,
    "medium": .medium, "semibold": .semibold, "bold": .bold, "heavy": .heavy, "black": .black
]
let weight = weightMap[weightName] ?? .regular

for name in Array(args.dropFirst(4)) {
    let cfg = NSImage.SymbolConfiguration(pointSize: pt, weight: weight)
    guard let base = NSImage(systemSymbolName: name, accessibilityDescription: nil),
          let img = base.withSymbolConfiguration(cfg) else { print("MISSING \(name)"); continue }
    let s = img.size
    let W = Int(ceil(s.width)); let H = Int(ceil(s.height))
    guard W > 0, H > 0,
          let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: W, pixelsHigh: H,
            bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
            colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0) else { print("REPFAIL \(name)"); continue }
    let ctx = NSGraphicsContext(bitmapImageRep: rep)!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = ctx
    NSColor.black.set()
    img.draw(in: NSRect(x: 0, y: 0, width: W, height: H))
    NSGraphicsContext.restoreGraphicsState()
    guard let png = rep.representation(using: .png, properties: [:]) else { print("PNGFAIL \(name)"); continue }
    let safe = name
    try? png.write(to: URL(fileURLWithPath: "\(outDir)/\(safe).png"))
    print("OK \(name) \(W)x\(H)")
}
