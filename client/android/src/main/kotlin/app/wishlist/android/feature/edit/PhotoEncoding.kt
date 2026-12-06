package app.wishlist.android.feature.edit

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * C8 photo re-encode rules (spec 확정 계약 · 사진, B6): the picked photo is decoded with its EXIF orientation
 * applied to the pixels, scaled so the long edge is at most [MAX_EDGE], and written as sRGB JPEG at quality
 * 0.85, lowered in steps to 0.6 while it is over [MAX_BYTES]. KMP (`JpegPhoto.prepare`) then strips the
 * metadata and checks the server rules; a photo still too large fails there. Pure math only (JVM tested);
 * [PhotoEncoder] does the Android decode/encode.
 */
internal object PhotoEncoding {
    const val MAX_EDGE = 2048
    const val MAX_BYTES = 5 * 1024 * 1024
    val QUALITIES = listOf(85, 80, 75, 70, 65, 60)

    data class Size(val width: Int, val height: Int)

    /** Rotate [degrees] clockwise, then mirror horizontally when [mirror] (Android `Matrix.setRotate` + `postScale(-1, 1)`). */
    data class Orientation(val degrees: Int, val mirror: Boolean)

    /** The output size: unchanged when the long edge fits, else the long edge is [maxEdge] and the ratio stays (short edge ≥ 1). */
    fun targetSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Size {
        val long = max(width, height)
        if (long <= maxEdge) return Size(width, height)
        val scale = maxEdge.toDouble() / long
        val w = if (width >= height) maxEdge else (width * scale).roundToInt().coerceAtLeast(1)
        val h = if (height > width) maxEdge else (height * scale).roundToInt().coerceAtLeast(1)
        return Size(w, h)
    }

    /** The largest power-of-two decode sample that still leaves the long edge at least [maxEdge] (less memory, exact scale after). */
    fun sampleSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Int {
        val long = max(width, height)
        var sample = 1
        while (long / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    /** EXIF `Orientation` 1..8 (anything else is 1). */
    fun orientation(exif: Int): Orientation = when (exif) {
        2 -> Orientation(0, true)
        3 -> Orientation(180, false)
        4 -> Orientation(180, true)
        5 -> Orientation(90, true)
        6 -> Orientation(90, false)
        7 -> Orientation(270, true)
        8 -> Orientation(270, false)
        else -> Orientation(0, false)
    }

    /** The stored size as shown: a quarter turn swaps the edges. */
    fun orientedSize(width: Int, height: Int, orientation: Orientation): Size =
        if (orientation.degrees % 180 != 0) Size(height, width) else Size(width, height)

    /** [encode] at each quality until one fits [maxBytes]; when none does, the last (lowest) result. */
    fun encodeWithinLimit(maxBytes: Int = MAX_BYTES, qualities: List<Int> = QUALITIES, encode: (Int) -> ByteArray): ByteArray {
        var last = ByteArray(0)
        for (quality in qualities) {
            last = encode(quality)
            if (last.size <= maxBytes) return last
        }
        return last
    }
}
