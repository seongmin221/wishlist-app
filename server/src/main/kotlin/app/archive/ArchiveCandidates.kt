package app.archive

import app.candidates.SQL_UUID_ORDER
import app.purpose.Purpose
import java.security.MessageDigest
import java.sql.Connection
import java.util.UUID

internal data class Candidate(val id: UUID, val version: Int, val processing: Boolean)

/** Shared by ARC-01 and ARC-02 so the confirmation and the final check compute the same fingerprint. */
internal object ArchiveCandidates {
    const val PREDICATE = "owner_id=? and purpose_id=? and lifecycle_status='ACTIVE'"

    /** Every ACTIVE candidate of the purpose in SQL ID order. */
    fun all(c: Connection, owner: UUID, purpose: UUID): List<Candidate> =
        c.prepareStatement("select id, version, analysis_status='PROCESSING' from wishlist_items where $PREDICATE order by id").use { s ->
            s.setObject(1, owner); s.setObject(2, purpose)
            s.executeQuery().use { r -> buildList { while (r.next()) add(Candidate(r.getObject(1, UUID::class.java), r.getInt(2), r.getBoolean(3))) } }
        }

    fun blockingReason(count: Int): ArchiveBlockingReason? = when {
        count == 0 -> ArchiveBlockingReason.EMPTY_PURPOSE
        count > ArchiveLimits.MAX_CANDIDATES -> ArchiveBlockingReason.TOO_MANY_CANDIDATES
        else -> null
    }

    fun fingerprint(owner: UUID, purpose: Purpose, purchased: UUID?, items: List<Candidate>): String {
        val canonical = "v1|$owner|ARCHIVE|${purpose.id}|${purpose.version}|${purpose.membershipVersion}|${purchased ?: "-"}|" +
            items.sortedWith(compareBy(SQL_UUID_ORDER) { it.id }).joinToString(",") { "${it.id}:${it.version}" }
        return sha256(canonical)
    }

    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
