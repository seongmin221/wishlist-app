package app.archive

import app.persistence.inTransaction
import app.purpose.PurposeRepository
import app.wishlist.ReadPosition
import app.wishlist.WishlistItemRepository
import app.wishlist.WishlistReadRepository
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/**
 * ARC-01. Page, counts and token come from one repeatable-read snapshot. The page is createdAt DESC, id DESC with an
 * exclusive boundary; the token is computed over every candidate, so it does not depend on the page or the limit.
 */
class ArchivePreviewService(private val dataSource: DataSource) {
    private val purposes = PurposeRepository()
    private val reader = WishlistReadRepository()
    private val items = WishlistItemRepository(dataSource)

    fun get(owner: UUID, purposeId: UUID, purchased: UUID?, limit: Int, after: ReadPosition?, expectedFingerprint: String?): ArchivePreview {
        require(limit in 1..ArchiveLimits.MAX_PAGE)
        return dataSource.inTransaction(readOnly = true) { c ->
            val purpose = purposes.find(c, owner, purposeId) ?: throw ArchiveException("PURPOSE_NOT_FOUND")
            val candidates = ArchiveCandidates.all(c, owner, purposeId)
            if (purchased != null && candidates.none { it.id == purchased }) throw ArchiveException("ARCHIVE_PURCHASE_NOT_CANDIDATE")
            val fingerprint = ArchiveCandidates.fingerprint(owner, purpose, purchased, candidates)
            if (expectedFingerprint != null && expectedFingerprint != fingerprint) throw ArchiveException("ARCHIVE_PREVIEW_CONFLICT")
            val keyset = if (after == null) "" else " and (created_at,id) < (?,?)"
            val rows = c.prepareStatement("select id,created_at from wishlist_items where ${ArchiveCandidates.PREDICATE}$keyset " +
                "order by created_at desc,id desc limit ?").use { s ->
                s.setObject(1, owner); s.setObject(2, purposeId)
                var i = 3
                if (after != null) { s.setObject(i++, after.createdAt.atOffset(ZoneOffset.UTC)); s.setObject(i++, after.id) }
                s.setInt(i, limit + 1)
                s.executeQuery().use { r -> buildList { while (r.next()) add(ReadPosition(r.getTimestamp(2).toInstant(), r.getObject(1, UUID::class.java))) } }
            }
            val page = rows.take(limit)
            ArchivePreview(
                purpose, candidates.size.toLong(), candidates.count { it.processing }.toLong(), ArchiveCandidates.blockingReason(candidates.size),
                purchased?.let { items.findOwned(c, owner, it) }, reader.load(c, owner, page), page.lastOrNull()?.takeIf { rows.size > limit }, fingerprint,
            )
        }
    }
}
