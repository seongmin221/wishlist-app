package app.http

import app.archive.ArchivePosition
import app.common.CursorPrimitives
import app.common.parseCanonicalUuid
import app.wishlist.ReadPosition
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** B10 position hints bound to their owner and resource. Never an authorization credential. */
object ArchiveCursorCodec {
    private val tokenCharacters = Regex("[A-Za-z0-9_-]+")
    private val fingerprintFormat = Regex("[0-9a-f]{64}")

    /** ARC-01, bound to the purpose, the purchase choice and the whole-candidate fingerprint it was read with. */
    fun encodePreview(owner: UUID, purpose: UUID, purchased: UUID?, fingerprint: String, position: ReadPosition): String =
        encode("v1|ARCHIVE_PREVIEW|${CursorPrimitives.ownerTag(owner)}|$purpose|${purchased ?: "-"}|$fingerprint|" +
            "${micros(position.createdAt)}|${position.id}")

    fun decodePreview(owner: UUID, purpose: UUID, purchased: UUID?, raw: String): Pair<String, ReadPosition>? = runCatching {
        val f = fields(raw)
        require(f.size == 8 && f[0] == "v1" && f[1] == "ARCHIVE_PREVIEW" && f[2] == CursorPrimitives.ownerTag(owner))
        require(f[3] == purpose.toString() && f[4] == (purchased?.toString() ?: "-") && f[5].matches(fingerprintFormat))
        f[5] to ReadPosition(instant(f[6]), requireNotNull(parseCanonicalUuid(f[7])))
    }.getOrNull()

    /** ARC-03 position of the last record. */
    fun encodeList(owner: UUID, position: ArchivePosition): String =
        encode("v1|ARCHIVES|${CursorPrimitives.ownerTag(owner)}|${micros(position.archivedAt)}|${position.id}")

    fun decodeList(owner: UUID, raw: String): ArchivePosition? = runCatching {
        val f = fields(raw)
        require(f.size == 5 && f[0] == "v1" && f[1] == "ARCHIVES" && f[2] == CursorPrimitives.ownerTag(owner))
        ArchivePosition(instant(f[3]), requireNotNull(parseCanonicalUuid(f[4])))
    }.getOrNull()

    /** ARC-05 snapshot position; a record never changes, so no fingerprint is needed. */
    fun encodeItems(owner: UUID, archive: UUID, position: Int): String =
        encode("v1|ARCHIVE_ITEMS|${CursorPrimitives.ownerTag(owner)}|$archive|$position")

    fun decodeItems(owner: UUID, archive: UUID, raw: String): Int? = runCatching {
        val f = fields(raw)
        require(f.size == 5 && f[0] == "v1" && f[1] == "ARCHIVE_ITEMS" && f[2] == CursorPrimitives.ownerTag(owner) && f[3] == archive.toString())
        require(f[4].matches(Regex("0|[1-9][0-9]{0,3}")))
        f[4].toInt()
    }.getOrNull()

    private fun encode(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun micros(time: Instant) = CursorPrimitives.micros(time).also { require(it in 0..CursorPrimitives.MAX_MICROS) }

    private fun instant(text: String): Instant = text.toLong().also { require(it in 0..CursorPrimitives.MAX_MICROS) }.let(CursorPrimitives::instant)

    private fun fields(raw: String): List<String> {
        require(raw.length in 1..2048 && tokenCharacters.matches(raw))
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(raw))).toString().split('|')
    }
}
