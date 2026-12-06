package app.wishlist.shared.domain

/**
 * Hand-built JPEG byte streams (marker structure only: the client and the Fake never decode
 * pixels). [jpeg] is SOI, the [before] segments, a DQT, one SOF, [scans] scans with entropy data
 * (a stuffed FF00 and an RST0 inside), EOI and [after].
 */
internal object JpegFixtures {
    fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun ascii(text: String) = ByteArray(text.length) { text[it].code.toByte() }

    fun segment(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        return bytes(0xFF, marker, length shr 8, length and 0xFF) + payload
    }

    /** Plain JFIF 1.01 without a thumbnail (14-byte payload): the only APP0 the server keeps. */
    fun app0Jfif() = segment(0xE0, ascii("JFIF") + bytes(0, 1, 1, 0, 0, 1, 0, 1, 0, 0))
    /** JFIF with a 1x1 thumbnail: rejected by the server as metadata. */
    fun app0JfifThumbnail() = segment(0xE0, ascii("JFIF") + bytes(0, 1, 1, 0, 0, 1, 0, 1, 1, 1, 1, 2, 3))
    fun app1Exif() = segment(0xE1, ascii("Exif") + bytes(0, 0, 0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8))
    fun app1Xmp() = segment(0xE1, ascii("http://ns.adobe.com/xap/1.0/") + bytes(0) + ascii("<x:xmpmeta/>"))
    fun app2Icc() = segment(0xE2, ascii("ICC_PROFILE") + bytes(0, 1, 1, 0, 0, 0, 0x10, 0x61, 0x63, 0x73, 0x70))
    fun app2Mpf() = segment(0xE2, ascii("MPF") + bytes(0, 0x4D, 0x4D, 0, 0x2A))
    /** The fixed 12-byte Adobe marker (DCTEncodeVersion, flags0, flags1, transform). */
    fun app14Adobe() = segment(0xEE, ascii("Adobe") + bytes(0, 100, 0, 0, 0, 0, 1))
    fun app13() = segment(0xED, ascii("Photoshop 3.0") + bytes(0))
    fun com(text: String = "made by a camera") = segment(0xFE, ascii(text))
    fun dqt() = segment(0xDB, bytes(0) + ByteArray(64) { 1 })
    fun dht() = segment(0xC4, bytes(0x00) + ByteArray(16).also { it[0] = 1 } + bytes(0))

    fun sof(width: Int, height: Int, marker: Int = 0xC0, precision: Int = 8, components: Int = 3): ByteArray {
        val specs = (1..components).flatMap { listOf(it, 0x11, 0) }.toIntArray()
        return segment(marker, bytes(precision, height shr 8, height and 0xFF, width shr 8, width and 0xFF, components, *specs))
    }

    fun sos(components: Int = 3): ByteArray {
        val specs = (1..components).flatMap { listOf(it, 0) }.toIntArray()
        return segment(0xDA, bytes(components, *specs, 0, 63, 0))
    }

    /** Entropy-coded data with a stuffed FF00 and an RST0 marker (both stay inside the scan). */
    val entropy = bytes(0x12, 0x34, 0xFF, 0x00, 0x56, 0xFF, 0xD0, 0x78, 0x9A)

    fun jpeg(
        width: Int = 4,
        height: Int = 3,
        before: List<ByteArray> = listOf(app0Jfif()),
        sof: ByteArray = sof(width, height),
        scans: Int = 1,
        entropyData: ByteArray = entropy,
        after: ByteArray = ByteArray(0),
    ): ByteArray {
        var out = bytes(0xFF, 0xD8)
        before.forEach { out += it }
        out += dqt()
        out += sof
        out += dht()
        repeat(scans) { out += sos(); out += entropyData }
        out += bytes(0xFF, 0xD9)
        return out + after
    }
}
