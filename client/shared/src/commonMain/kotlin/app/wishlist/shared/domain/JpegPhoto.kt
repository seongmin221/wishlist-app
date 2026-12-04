package app.wishlist.shared.domain

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind

/** A cleaned JPEG ready for MEDIA-01: [bytes] are what is uploaded; the dimensions come from its SOF. */
class PreparedPhoto internal constructor(val bytes: ByteArray, val width: Int, val height: Int)

/**
 * The B6 client side of a user photo. The app has already applied the rotation and re-encoded the
 * photo as a JPEG whose long edge is at most 2048 px; [prepare] then removes what the server
 * refuses as metadata and checks the bytes with the server's own JPEG rules (server
 * `JpegInspector`/`MediaImageValidator`, without the pixel decode), so MEDIA-01 declares exactly
 * what MEDIA-02 will find.
 *
 * Kept: APP0 as plain JFIF without a thumbnail, APP2 with the `ICC_PROFILE` identifier, APP14 as
 * the fixed 12-byte Adobe marker, and every non-APP segment. Removed: every other APPn (APP1
 * EXIF/XMP, APP2 MPF, ...), COM, and every byte after the first EOI (an MPF secondary image too).
 */
object JpegPhoto {
    const val CONTENT_TYPE = "image/jpeg"
    const val MAX_BYTES = 5_242_880
    const val MAX_EDGE = 2048
    private const val MAX_SCANS = 64

    /**
     * Cleans and checks [bytes]. VALIDATION failures: `PHOTO_UNSUPPORTED` (not a baseline/extended/
     * progressive 8-bit JPEG with 1 or 3 components and at most 64 scans, or a broken structure),
     * `PHOTO_TOO_LARGE` (cleaned bytes over 5,242,880), `PHOTO_DIMENSIONS_EXCEEDED` (an edge
     * outside 1..2048).
     */
    fun prepare(bytes: ByteArray): ClientResult<PreparedPhoto> {
        val clean = sanitize(bytes) ?: return invalid(PHOTO_UNSUPPORTED)
        val header = when (val inspection = inspect(clean)) {
            is Inspection.Rejected -> return invalid(PHOTO_UNSUPPORTED)
            is Inspection.Parsed -> inspection
        }
        return when {
            clean.size > MAX_BYTES -> invalid(PHOTO_TOO_LARGE)
            header.width !in 1..MAX_EDGE || header.height !in 1..MAX_EDGE -> invalid(PHOTO_DIMENSIONS_EXCEEDED)
            else -> ClientResult.Success(PreparedPhoto(clean, header.width, header.height))
        }
    }

    /**
     * The server's MEDIA-02 verdict over a stored object (Fake completion): null when valid, else the
     * B6 `details.reason`. The pixel decode (`DECODE_FAILED`) is the one server check not mirrored.
     */
    internal fun verify(bytes: ByteArray, contentType: String?, byteSize: Int, width: Int, height: Int): String? {
        if (bytes.size > MAX_BYTES || bytes.size != byteSize) return "SIZE_MISMATCH"
        if (contentType != CONTENT_TYPE) return "CONTENT_TYPE_MISMATCH"
        val header = when (val inspection = inspect(bytes)) {
            is Inspection.Rejected -> return inspection.reason
            is Inspection.Parsed -> inspection
        }
        if (header.width !in 1..MAX_EDGE || header.height !in 1..MAX_EDGE) return "DIMENSIONS_EXCEEDED"
        if (header.width != width || header.height != height) return "DIMENSIONS_MISMATCH"
        return null
    }

    private const val PHOTO_UNSUPPORTED = "PHOTO_UNSUPPORTED"
    private const val PHOTO_TOO_LARGE = "PHOTO_TOO_LARGE"
    private const val PHOTO_DIMENSIONS_EXCEEDED = "PHOTO_DIMENSIONS_EXCEEDED"
    private const val NOT_JPEG = "NOT_JPEG"
    private const val UNSUPPORTED_JPEG = "UNSUPPORTED_JPEG"
    private const val METADATA_PRESENT = "METADATA_PRESENT"

    private fun invalid(code: String) = ClientResult.Failure(ClientError(ErrorKind.VALIDATION, code))

    private sealed interface Inspection {
        data class Parsed(val width: Int, val height: Int) : Inspection
        data class Rejected(val reason: String) : Inspection
    }

    /**
     * Copies SOI .. first EOI, dropping the segments the server treats as metadata. Entropy data is
     * copied as is (stuffed bytes and RSTn stay inside a scan). Null when the marker structure
     * cannot be followed; [inspect] judges everything else.
     */
    private fun sanitize(bytes: ByteArray): ByteArray? {
        if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8) return null
        val out = Output(bytes.size)
        out.add(bytes, 0, 2)
        var at = 2
        var inScan = false
        while (true) {
            if (inScan) {
                val next = nextMarkerInScan(bytes, at) ?: return null
                out.add(bytes, at, next - at)
                at = next
                inScan = false
            }
            if (at >= bytes.size || u8(bytes, at) != 0xFF) return null
            while (at < bytes.size && u8(bytes, at) == 0xFF) at++ // fill bytes collapse into one FF
            if (at >= bytes.size) return null
            val marker = u8(bytes, at++)
            when {
                marker == 0xD9 -> {
                    out.marker(marker)
                    return out.toByteArray()
                }
                marker == 0x01 || marker in 0xD0..0xD7 -> out.marker(marker)
                marker == 0xD8 || marker == 0x00 -> return null
                else -> {
                    if (at + 2 > bytes.size) return null
                    val length = (u8(bytes, at) shl 8) or u8(bytes, at + 1)
                    if (length < 2 || at + length > bytes.size) return null
                    if (keeps(marker, bytes, at + 2, length - 2)) {
                        out.marker(marker)
                        out.add(bytes, at, length)
                    }
                    if (marker == 0xDA) inScan = true
                    at += length
                }
            }
        }
    }

    /** Non-APP segments stay; APP0/APP2/APP14 only in the forms the server accepts; other APPn and COM go. */
    private fun keeps(marker: Int, bytes: ByteArray, payload: Int, size: Int): Boolean = when (marker) {
        0xE0 -> plainJfif(bytes, payload, size)
        0xE2 -> startsWith(bytes, payload, size, ICC_PROFILE)
        0xEE -> adobe(bytes, payload, size)
        in 0xE1..0xEF, 0xFE -> false
        else -> true
    }

    /** Server `JpegInspector.inspect`: structure first, then unsupported coding, then metadata. */
    private fun inspect(bytes: ByteArray): Inspection {
        val notJpeg = Inspection.Rejected(NOT_JPEG)
        if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8) return notJpeg
        var unsupported = false
        var metadata = false
        var sofCount = 0
        var scans = 0
        var width = 0
        var height = 0
        var at = 2
        var inScan = false
        while (true) {
            if (inScan) {
                at = nextMarkerInScan(bytes, at) ?: return notJpeg
                inScan = false
            }
            if (at >= bytes.size || u8(bytes, at) != 0xFF) return notJpeg
            while (at < bytes.size && u8(bytes, at) == 0xFF) at++
            if (at >= bytes.size) return notJpeg
            val marker = u8(bytes, at++)
            when {
                marker == 0xD9 -> {
                    if (sofCount == 0 || scans == 0) return notJpeg
                    if (at < bytes.size) metadata = true
                    return when {
                        unsupported -> Inspection.Rejected(UNSUPPORTED_JPEG)
                        metadata -> Inspection.Rejected(METADATA_PRESENT)
                        else -> Inspection.Parsed(width, height)
                    }
                }
                marker == 0x01 || marker in 0xD0..0xD7 -> Unit
                marker == 0xD8 || marker == 0x00 -> return notJpeg
                else -> {
                    if (at + 2 > bytes.size) return notJpeg
                    val length = (u8(bytes, at) shl 8) or u8(bytes, at + 1)
                    if (length < 2 || at + length > bytes.size) return notJpeg
                    val payload = at + 2
                    val payloadSize = length - 2
                    when (marker) {
                        0xC0, 0xC1, 0xC2 -> {
                            sofCount++
                            if (payloadSize < 6) return notJpeg
                            val components = u8(bytes, payload + 5)
                            if (payloadSize < 6 + 3 * components) return notJpeg
                            if (sofCount == 1) {
                                height = (u8(bytes, payload + 1) shl 8) or u8(bytes, payload + 2)
                                width = (u8(bytes, payload + 3) shl 8) or u8(bytes, payload + 4)
                            }
                            if (sofCount > 1 || u8(bytes, payload) != 8 || (components != 1 && components != 3)) unsupported = true
                        }
                        0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF -> { sofCount++; unsupported = true }
                        0xC8 -> unsupported = true
                        0xDC, 0xDE, 0xDF -> unsupported = true
                        0xDA -> {
                            if (sofCount == 0) return notJpeg
                            scans++
                            if (scans > MAX_SCANS) unsupported = true
                            inScan = true
                        }
                        0xE0 -> if (!plainJfif(bytes, payload, payloadSize)) metadata = true
                        0xEE -> if (!adobe(bytes, payload, payloadSize)) metadata = true
                        0xE2 -> if (!startsWith(bytes, payload, payloadSize, ICC_PROFILE)) metadata = true
                        in 0xE1..0xEF, 0xFE -> metadata = true
                        0xC4, 0xCC, 0xDB, 0xDD -> Unit
                        else -> return notJpeg
                    }
                    at += length
                }
            }
        }
    }

    /** JFIF without a thumbnail (JFXX and thumbnails can embed a whole JPEG with Exif). */
    private fun plainJfif(bytes: ByteArray, payload: Int, size: Int) =
        size == 14 && startsWith(bytes, payload, size, JFIF) && u8(bytes, payload + 12) == 0 && u8(bytes, payload + 13) == 0

    private fun adobe(bytes: ByteArray, payload: Int, size: Int) = size == 12 && startsWith(bytes, payload, size, ADOBE)

    /** The first marker after entropy data from [from] (FF00 is a stuffed byte and RSTn stays inside the scan). */
    private fun nextMarkerInScan(bytes: ByteArray, from: Int): Int? {
        var at = from
        while (at < bytes.size) {
            if (u8(bytes, at) != 0xFF) { at++; continue }
            var code = at + 1
            while (code < bytes.size && u8(bytes, code) == 0xFF) code++
            if (code >= bytes.size) return null
            val value = u8(bytes, code)
            if (value == 0x00 || value in 0xD0..0xD7) { at = code + 1; continue }
            return code - 1
        }
        return null
    }

    private val ICC_PROFILE = ascii("ICC_PROFILE\u0000")
    private val JFIF = ascii("JFIF\u0000")
    private val ADOBE = ascii("Adobe")

    private fun ascii(text: String) = ByteArray(text.length) { text[it].code.toByte() }

    private fun startsWith(bytes: ByteArray, offset: Int, size: Int, prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { bytes[offset + it] == prefix[it] }

    private fun u8(bytes: ByteArray, index: Int) = bytes[index].toInt() and 0xFF

    /** A growable byte buffer (common code has no ByteArrayOutputStream). */
    private class Output(capacity: Int) {
        private var buffer = ByteArray(maxOf(16, capacity))
        private var size = 0

        fun marker(code: Int) {
            ensure(2)
            buffer[size++] = 0xFF.toByte()
            buffer[size++] = code.toByte()
        }

        fun add(source: ByteArray, offset: Int, length: Int) {
            ensure(length)
            source.copyInto(buffer, size, offset, offset + length)
            size += length
        }

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + extra))
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}
