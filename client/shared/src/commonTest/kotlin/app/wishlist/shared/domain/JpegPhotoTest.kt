package app.wishlist.shared.domain

import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.domain.JpegFixtures.app0Jfif
import app.wishlist.shared.domain.JpegFixtures.app0JfifThumbnail
import app.wishlist.shared.domain.JpegFixtures.app13
import app.wishlist.shared.domain.JpegFixtures.app14Adobe
import app.wishlist.shared.domain.JpegFixtures.app1Exif
import app.wishlist.shared.domain.JpegFixtures.app1Xmp
import app.wishlist.shared.domain.JpegFixtures.app2Icc
import app.wishlist.shared.domain.JpegFixtures.app2Mpf
import app.wishlist.shared.domain.JpegFixtures.bytes
import app.wishlist.shared.domain.JpegFixtures.com
import app.wishlist.shared.domain.JpegFixtures.jpeg
import app.wishlist.shared.domain.JpegFixtures.sof
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** B6 client photo rules: strip to APP0(JFIF)/APP2(ICC)/APP14(Adobe), then the server's JPEG checks. */
class JpegPhotoTest {
    private fun unsupported(input: ByteArray) {
        val error = JpegPhoto.prepare(input).error()
        assertEquals(ErrorKind.VALIDATION to "PHOTO_UNSUPPORTED", error.kind to error.code)
    }

    @Test fun keepsAPlainJpegByteForByteAndReadsTheDimensionsFromSof() {
        val input = jpeg(width = 640, height = 480)
        val photo = JpegPhoto.prepare(input).successValue()
        assertContentEquals(input, photo.bytes)
        assertEquals(640 to 480, photo.width to photo.height)
    }

    @Test fun removesExifXmpMpfOtherAppSegmentsAndComments() {
        val dirty = jpeg(before = listOf(app0Jfif(), app1Exif(), app1Xmp(), app2Mpf(), app13(), com()))
        val photo = JpegPhoto.prepare(dirty).successValue()
        assertContentEquals(jpeg(before = listOf(app0Jfif())), photo.bytes)
        assertNull(JpegPhoto.verify(photo.bytes, "image/jpeg", photo.bytes.size, 4, 3))
    }

    @Test fun keepsIccProfileAndAdobeSegmentsInOrder() {
        val input = jpeg(before = listOf(app0Jfif(), app1Exif(), app2Icc(), app14Adobe()))
        assertContentEquals(jpeg(before = listOf(app0Jfif(), app2Icc(), app14Adobe())), JpegPhoto.prepare(input).successValue().bytes)
    }

    @Test fun dropsAJfifWithAThumbnail() {
        val input = jpeg(before = listOf(app0JfifThumbnail(), app2Icc()))
        assertContentEquals(jpeg(before = listOf(app2Icc())), JpegPhoto.prepare(input).successValue().bytes)
    }

    @Test fun dropsBytesAfterTheFirstEoiIncludingAnMpfSecondaryImage() {
        val secondary = jpeg(width = 2, height = 2, before = listOf(app1Exif()))
        val input = jpeg(before = listOf(app0Jfif(), app2Mpf()), after = secondary)
        assertContentEquals(jpeg(), JpegPhoto.prepare(input).successValue().bytes)
    }

    @Test fun keepsProgressiveScansAndSegmentsBetweenThem() {
        val progressive = jpeg(sof = sof(4, 3, marker = 0xC2), scans = 3)
        assertContentEquals(progressive, JpegPhoto.prepare(progressive).successValue().bytes)
        JpegPhoto.prepare(jpeg(sof = sof(4, 3, marker = 0xC2), scans = 64)).successValue()
    }

    @Test fun readsSof1AndGrayscale() {
        val photo = JpegPhoto.prepare(jpeg(sof = sof(2048, 1, marker = 0xC1, components = 1))).successValue()
        assertEquals(2048 to 1, photo.width to photo.height)
    }

    @Test fun rejectsLosslessHierarchicalArithmeticAndTwoFrames() {
        unsupported(jpeg(sof = sof(4, 3, marker = 0xC3)))
        unsupported(jpeg(sof = sof(4, 3, marker = 0xC5)))
        unsupported(jpeg(sof = sof(4, 3, marker = 0xC9)))
        unsupported(jpeg(sof = sof(4, 3) + sof(4, 3, marker = 0xC1)))
    }

    @Test fun rejectsTwelveAndSixteenBitPrecisionAndOddComponentCounts() {
        unsupported(jpeg(sof = sof(4, 3, precision = 16)))
        unsupported(jpeg(sof = sof(4, 3, precision = 12)))
        unsupported(jpeg(sof = sof(4, 3, components = 4)))
        unsupported(jpeg(sof = sof(4, 3, components = 2)))
    }

    @Test fun rejectsMoreThanSixtyFourScans() {
        unsupported(jpeg(sof = sof(4, 3, marker = 0xC2), scans = 65))
    }

    @Test fun rejectsNonJpegAndBrokenStructure() {
        unsupported(ByteArray(0))
        unsupported(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val complete = jpeg()
        unsupported(complete.copyOf(complete.size - 2)) // no EOI
        unsupported(jpeg().copyOf(20)) // cut inside a segment
        unsupported(bytes(0xFF, 0xD8, 0xFF, 0xD9)) // no frame, no scan
    }

    @Test fun rejectsEdgesOutsideOneTo2048() {
        val wide = JpegPhoto.prepare(jpeg(width = 2049, height = 10)).error()
        assertEquals(ErrorKind.VALIDATION to "PHOTO_DIMENSIONS_EXCEEDED", wide.kind to wide.code)
        assertEquals("PHOTO_DIMENSIONS_EXCEEDED", JpegPhoto.prepare(jpeg(width = 10, height = 2049)).error().code)
        assertEquals("PHOTO_DIMENSIONS_EXCEEDED", JpegPhoto.prepare(jpeg(width = 0, height = 10)).error().code)
        assertEquals(2048 to 2048, JpegPhoto.prepare(jpeg(width = 2048, height = 2048)).successValue().let { it.width to it.height })
    }

    @Test fun sizeLimitAppliesToTheCleanedBytes() {
        val fill = ByteArray(5_242_880) { 0x11 }
        val tooLarge = JpegPhoto.prepare(jpeg(entropyData = fill)).error()
        assertEquals(ErrorKind.VALIDATION to "PHOTO_TOO_LARGE", tooLarge.kind to tooLarge.code)
        // Metadata past the limit does not count: the cleaned stream fits.
        val base = jpeg()
        val padding = ByteArray(5_242_880 - base.size) { 0x22 }
        val bigComment = app1Exif() + JpegFixtures.segment(0xE1, ByteArray(60_000)) + com("x".repeat(60_000))
        val withMetadata = jpeg(before = listOf(app0Jfif(), bigComment), entropyData = JpegFixtures.entropy + padding)
        assertEquals(5_242_880, JpegPhoto.prepare(withMetadata).successValue().bytes.size)
    }

    @Test fun serverVerificationReasonsForTheFake() {
        val clean = jpeg(width = 8, height = 6)
        assertNull(JpegPhoto.verify(clean, "image/jpeg", clean.size, 8, 6))
        assertEquals("SIZE_MISMATCH", JpegPhoto.verify(clean, "image/jpeg", clean.size + 1, 8, 6))
        assertEquals("CONTENT_TYPE_MISMATCH", JpegPhoto.verify(clean, "image/png", clean.size, 8, 6))
        assertEquals("NOT_JPEG", JpegPhoto.verify(bytes(1, 2, 3, 4), "image/jpeg", 4, 8, 6))
        val exif = jpeg(width = 8, height = 6, before = listOf(app1Exif()))
        assertEquals("METADATA_PRESENT", JpegPhoto.verify(exif, "image/jpeg", exif.size, 8, 6))
        val trailing = jpeg(width = 8, height = 6, after = bytes(0))
        assertEquals("METADATA_PRESENT", JpegPhoto.verify(trailing, "image/jpeg", trailing.size, 8, 6))
        val lossless = jpeg(sof = sof(8, 6, marker = 0xC3))
        assertEquals("UNSUPPORTED_JPEG", JpegPhoto.verify(lossless, "image/jpeg", lossless.size, 8, 6))
        val wide = jpeg(width = 4096, height = 6)
        assertEquals("DIMENSIONS_EXCEEDED", JpegPhoto.verify(wide, "image/jpeg", wide.size, 4096, 6))
        assertEquals("DIMENSIONS_MISMATCH", JpegPhoto.verify(clean, "image/jpeg", clean.size, 6, 8))
    }
}
