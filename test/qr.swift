// Checks the QR encoder with Apple's decoder: swift test/qr.swift <file of 0/1 rows>
import CoreImage
import Foundation

let rows = try String(contentsOfFile: CommandLine.arguments[1], encoding: .utf8).split(separator: "\n")
let scale = 10, side = (rows.count + 8) * scale
var px = [UInt8](repeating: 255, count: side * side)
for (y, row) in rows.enumerated() {
    for (x, c) in row.enumerated() where c == "1" {
        for dy in 0..<scale { for dx in 0..<scale { px[((y + 4) * scale + dy) * side + (x + 4) * scale + dx] = 0 } }
    }
}
let image = CIImage(bitmapData: Data(px), bytesPerRow: side, size: CGSize(width: side, height: side), format: .L8, colorSpace: CGColorSpaceCreateDeviceGray())
let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: nil)!
print((detector.features(in: image).first as? CIQRCodeFeature)?.messageString ?? "NOT READABLE")
