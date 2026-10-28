import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// The picked photo → upload JPEG (C8 spec 사진, B6): decoded with its EXIF orientation applied to the
/// pixels, scaled down so the long edge is at most 2048 px (never up), drawn in sRGB, JPEG quality 0.85,
/// lowered in steps to 0.6 while the file is over 5 MiB. No metadata is written (KMP also strips every
/// segment but APP0/APP2/APP14 and checks the server rules). Runs off the main thread (`encode` is sync).
enum JpegEncoder {
    static let maxLongEdge: CGFloat = 2048
    static let byteLimit = 5 * 1024 * 1024
    /// 0.85 first, then down to 0.6 in 0.05 steps.
    static let qualities: [CGFloat] = [0.85, 0.80, 0.75, 0.70, 0.65, 0.60]

    /// The encoded pixel size for an (already oriented) `source`: unchanged when its long edge fits,
    /// otherwise scaled so the long edge is `maxLongEdge` (each side at least 1 px). Zero for an empty source.
    static func targetSize(source: CGSize, maxLongEdge: CGFloat = maxLongEdge) -> CGSize {
        guard source.width > 0, source.height > 0 else { return .zero }
        let long = max(source.width, source.height)
        guard long > maxLongEdge else { return CGSize(width: source.width.rounded(), height: source.height.rounded()) }
        let k = maxLongEdge / long
        return CGSize(width: max(1, (source.width * k).rounded()), height: max(1, (source.height * k).rounded()))
    }

    /// The first encoding within `limit` in `qualities` order; when none fits, the last one encoded
    /// (KMP then refuses it with its size rule). Nil when no quality could be encoded at all.
    static func firstFitting(qualities: [CGFloat] = qualities, limit: Int = byteLimit, encode: (CGFloat) -> Data?) -> Data? {
        var last: Data?
        for quality in qualities {
            guard let data = encode(quality) else { continue }
            if data.count <= limit { return data }
            last = data
        }
        return last
    }

    /// The upload JPEG for the picked file bytes (JPEG, HEIC, PNG…), or nil when they are not an image.
    static func encode(_ data: Data) -> Data? {
        guard let image = orientedImage(data) else { return nil }
        return firstFitting { jpeg(image, quality: $0) }
    }

    /// Decoded with the orientation applied and the long edge ≤ 2048, redrawn into an 8-bit sRGB bitmap.
    static func orientedImage(_ data: Data) -> CGImage? {
        let opts = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithData(data as CFData, opts), CGImageSourceGetCount(source) > 0,
              let oriented = orientedSize(source) else { return nil }
        let target = targetSize(source: oriented)
        guard target.width > 0 else { return nil }
        let thumbOpts = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: max(target.width, target.height),
        ] as CFDictionary
        guard let decoded = CGImageSourceCreateThumbnailAtIndex(source, 0, thumbOpts) else { return nil }
        return sRGB(decoded)
    }

    /// The displayed size (EXIF orientations 5–8 swap the sides).
    private static func orientedSize(_ source: CGImageSource) -> CGSize? {
        guard let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let w = props[kCGImagePropertyPixelWidth] as? CGFloat, let h = props[kCGImagePropertyPixelHeight] as? CGFloat else { return nil }
        let orientation = props[kCGImagePropertyOrientation] as? Int ?? 1
        return orientation >= 5 ? CGSize(width: h, height: w) : CGSize(width: w, height: h)
    }

    private static func sRGB(_ image: CGImage) -> CGImage? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: image.width, height: image.height, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        // A transparent PNG becomes white, not black.
        ctx.setFillColor(CGColor(srgbRed: 1, green: 1, blue: 1, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: image.width, height: image.height))
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        return ctx.makeImage()
    }

    static func jpeg(_ image: CGImage, quality: CGFloat) -> Data? {
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { return nil }
        return out as Data
    }
}
