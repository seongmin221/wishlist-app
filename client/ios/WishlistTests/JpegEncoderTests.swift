import ImageIO
import UniformTypeIdentifiers
import XCTest
@testable import Wishlist

/// The C8 photo encoder: target size math, the quality loop and one real decode with an EXIF rotation.
final class JpegEncoderTests: XCTestCase {
    func testTargetSizeKeepsAPhotoThatFitsAndScalesTheLongEdgeTo2048() {
        XCTAssertEqual(JpegEncoder.targetSize(source: CGSize(width: 1000, height: 500)), CGSize(width: 1000, height: 500))
        XCTAssertEqual(JpegEncoder.targetSize(source: CGSize(width: 2048, height: 2048)), CGSize(width: 2048, height: 2048))
        XCTAssertEqual(JpegEncoder.targetSize(source: CGSize(width: 4032, height: 3024)), CGSize(width: 2048, height: 1536))
        XCTAssertEqual(JpegEncoder.targetSize(source: CGSize(width: 3000, height: 9000)), CGSize(width: 683, height: 2048))
        // A panorama never loses its short side entirely.
        XCTAssertEqual(JpegEncoder.targetSize(source: CGSize(width: 100_000, height: 10)), CGSize(width: 2048, height: 1))
        XCTAssertEqual(JpegEncoder.targetSize(source: .zero), .zero)
    }

    func testQualityLoopStopsAtTheFirstEncodingWithinTheLimit() {
        var asked: [CGFloat] = []
        let data = JpegEncoder.firstFitting(limit: 100) { quality in
            asked.append(quality)
            return Data(count: quality > 0.71 ? 200 : 90)
        }
        XCTAssertEqual(asked, [0.85, 0.80, 0.75, 0.70])
        XCTAssertEqual(data?.count, 90)
    }

    func testQualityLoopEndsAt06WithTheLastEncodingWhenNothingFits() {
        var asked: [CGFloat] = []
        let data = JpegEncoder.firstFitting(limit: 100) { quality in
            asked.append(quality)
            return Data(count: Int(1000 * quality))
        }
        XCTAssertEqual(asked, JpegEncoder.qualities)
        XCTAssertEqual(asked.last, 0.60)
        XCTAssertEqual(data?.count, 600)
        XCTAssertNil(JpegEncoder.firstFitting { _ in nil })
    }

    func testEncodeAppliesTheOrientationAndDownscalesToAJpeg() throws {
        // 3000×1000 pixels stored with EXIF orientation 6 (rotate 90°): shown as 1000×3000.
        let source = try XCTUnwrap(Self.jpeg(width: 3000, height: 1000, orientation: 6))
        let encoded = try XCTUnwrap(JpegEncoder.encode(source))
        let image = try XCTUnwrap(CGImageSourceCreateWithData(encoded as CFData, nil))
        XCTAssertEqual(CGImageSourceGetType(image) as String?, UTType.jpeg.identifier)
        let props = try XCTUnwrap(CGImageSourceCopyPropertiesAtIndex(image, 0, nil) as? [CFString: Any])
        XCTAssertEqual(props[kCGImagePropertyPixelWidth] as? Int, 683)
        XCTAssertEqual(props[kCGImagePropertyPixelHeight] as? Int, 2048)
        XCTAssertEqual(props[kCGImagePropertyOrientation] as? Int ?? 1, 1)
        XCTAssertLessThanOrEqual(encoded.count, JpegEncoder.byteLimit)
    }

    /// Review M9: the rotation direction lands in the pixels. Stored 300×100 with the left half red and the
    /// right half blue, EXIF 6 (rotate 90° clockwise to show): the shown image has red on top, blue at the bottom
    /// (orientation 8 would give the opposite).
    func testOrientationSixPutsTheStoredLeftEdgeOnTop() throws {
        let source = try XCTUnwrap(Self.twoTone(width: 300, height: 100, orientation: 6))
        let encoded = try XCTUnwrap(JpegEncoder.encode(source))
        let image = try XCTUnwrap(CGImageSourceCreateWithData(encoded as CFData, nil).flatMap { CGImageSourceCreateImageAtIndex($0, 0, nil) })
        XCTAssertEqual(image.width, 100)
        XCTAssertEqual(image.height, 300)
        let top = try XCTUnwrap(Self.pixel(image, x: 50, y: 30))
        let bottom = try XCTUnwrap(Self.pixel(image, x: 50, y: 270))
        XCTAssertGreaterThan(top.r, 200); XCTAssertLessThan(top.b, 60)
        XCTAssertGreaterThan(bottom.b, 200); XCTAssertLessThan(bottom.r, 60)
    }

    func testEncodeRefusesBytesThatAreNotAnImage() {
        XCTAssertNil(JpegEncoder.encode(Data("not an image".utf8)))
    }

    private static func jpeg(width: Int, height: Int, orientation: Int) -> Data? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.setFillColor(CGColor(srgbRed: 0.2, green: 0.5, blue: 0.8, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
        guard let image = ctx.makeImage() else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, [kCGImagePropertyOrientation: orientation] as CFDictionary)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }

    private static func twoTone(width: Int, height: Int, orientation: Int) -> Data? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.setFillColor(CGColor(srgbRed: 1, green: 0, blue: 0, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: width / 2, height: height))
        ctx.setFillColor(CGColor(srgbRed: 0, green: 0, blue: 1, alpha: 1))
        ctx.fill(CGRect(x: width / 2, y: 0, width: width - width / 2, height: height))
        guard let image = ctx.makeImage() else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, [kCGImagePropertyOrientation: orientation, kCGImageDestinationLossyCompressionQuality: 1.0] as CFDictionary)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }

    /// The sRGB color at (x, y) with y measured from the top.
    private static func pixel(_ image: CGImage, x: Int, y: Int) -> (r: Int, g: Int, b: Int)? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        var bytes = [UInt8](repeating: 0, count: 4)
        guard let ctx = CGContext(data: &bytes, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        // Draw so that the wanted pixel lands on the single 1×1 pixel (CG's origin is bottom-left).
        ctx.draw(image, in: CGRect(x: -x, y: -(image.height - 1 - y), width: image.width, height: image.height))
        return (Int(bytes[0]), Int(bytes[1]), Int(bytes[2]))
    }
}
