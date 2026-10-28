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
}
