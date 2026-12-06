package app.wishlist.android.feature.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** C8 photo re-encode math (pure): long edge ≤ 2048, EXIF orientation, quality 0.85 → 0.6 under 5 MiB. */
class PhotoEncodingTest {
    @Test fun aSmallPhotoKeepsItsSize() {
        assertEquals(PhotoEncoding.Size(1200, 800), PhotoEncoding.targetSize(1200, 800))
        assertEquals(PhotoEncoding.Size(2048, 2048), PhotoEncoding.targetSize(2048, 2048))
    }

    @Test fun theLongEdgeBecomes2048AndTheRatioStays() {
        assertEquals(PhotoEncoding.Size(2048, 1536), PhotoEncoding.targetSize(4032, 3024))
        assertEquals(PhotoEncoding.Size(1536, 2048), PhotoEncoding.targetSize(3024, 4032))
        // 4000 x 3 → short edge never 0.
        assertEquals(PhotoEncoding.Size(2048, 2), PhotoEncoding.targetSize(4000, 3))
        assertEquals(PhotoEncoding.Size(2048, 1), PhotoEncoding.targetSize(100_000, 1))
    }

    @Test fun theDecodeSampleKeepsAtLeastTheTargetEdge() {
        assertEquals(1, PhotoEncoding.sampleSize(2048, 1000))
        assertEquals(1, PhotoEncoding.sampleSize(4000, 3000))
        assertEquals(2, PhotoEncoding.sampleSize(4096, 3072))
        assertEquals(4, PhotoEncoding.sampleSize(9000, 100))
        assertEquals(1, PhotoEncoding.sampleSize(0, 0))
    }

    @Test fun exifOrientationMapsToRotationThenMirror() {
        assertEquals(PhotoEncoding.Orientation(0, false), PhotoEncoding.orientation(1))
        assertEquals(PhotoEncoding.Orientation(0, false), PhotoEncoding.orientation(0))
        assertEquals(PhotoEncoding.Orientation(0, true), PhotoEncoding.orientation(2))
        assertEquals(PhotoEncoding.Orientation(180, false), PhotoEncoding.orientation(3))
        assertEquals(PhotoEncoding.Orientation(180, true), PhotoEncoding.orientation(4))
        assertEquals(PhotoEncoding.Orientation(90, true), PhotoEncoding.orientation(5))
        assertEquals(PhotoEncoding.Orientation(90, false), PhotoEncoding.orientation(6))
        assertEquals(PhotoEncoding.Orientation(270, true), PhotoEncoding.orientation(7))
        assertEquals(PhotoEncoding.Orientation(270, false), PhotoEncoding.orientation(8))
        assertEquals(PhotoEncoding.Orientation(0, false), PhotoEncoding.orientation(99))
    }

    @Test fun aQuarterTurnSwapsTheEdges() {
        assertEquals(PhotoEncoding.Size(3024, 4032), PhotoEncoding.orientedSize(4032, 3024, PhotoEncoding.orientation(6)))
        assertEquals(PhotoEncoding.Size(4032, 3024), PhotoEncoding.orientedSize(4032, 3024, PhotoEncoding.orientation(3)))
        // The target is computed on the oriented edges: a portrait shot stays portrait.
        val oriented = PhotoEncoding.orientedSize(4032, 3024, PhotoEncoding.orientation(8))
        assertEquals(PhotoEncoding.Size(1536, 2048), PhotoEncoding.targetSize(oriented.width, oriented.height))
    }

    @Test fun qualityStartsAt85AndStopsAtTheFirstThatFits() {
        val tried = mutableListOf<Int>()
        val out = PhotoEncoding.encodeWithinLimit(maxBytes = 10) { q -> tried += q; ByteArray(if (q > 70) 20 else 5) { q.toByte() } }
        assertEquals(listOf(85, 80, 75, 70), tried)
        assertArrayEquals(ByteArray(5) { 70 }, out)
    }

    @Test fun aPhotoThatFitsAtOnceIsEncodedOnce() {
        val tried = mutableListOf<Int>()
        PhotoEncoding.encodeWithinLimit { q -> tried += q; ByteArray(100) }
        assertEquals(listOf(85), tried)
    }

    @Test fun nothingFitsEndsAt60AndKeepsThatResult() {
        val tried = mutableListOf<Int>()
        val out = PhotoEncoding.encodeWithinLimit(maxBytes = 1) { q -> tried += q; ByteArray(3) { q.toByte() } }
        assertEquals(listOf(85, 80, 75, 70, 65, 60), tried)
        assertArrayEquals(ByteArray(3) { 60 }, out)
        assertEquals(5 * 1024 * 1024, PhotoEncoding.MAX_BYTES)
    }
}
