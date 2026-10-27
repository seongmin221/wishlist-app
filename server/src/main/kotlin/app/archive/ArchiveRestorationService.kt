package app.archive

import app.candidates.SQL_UUID_ORDER
import app.duplicates.DuplicateDetector
import app.persistence.OwnerStructureLock
import app.persistence.inTransaction
import app.purpose.PurposeLimits
import app.purpose.PurposeRepository
import app.wishlist.ItemMutationRepository
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * ARC-07/08. Archived rows cannot change, so a restore revives exactly the snapshot's items. Only the live references that
 * can drift while archived — deleted custom categories and the active purpose limit — enter the preview token.
 */
class ArchiveRestorationService(
    private val dataSource: DataSource,
    /** Test seam: runs after every write, before commit. */
    private val beforeCommit: () -> Unit = {},
) {
    private val purposes = PurposeRepository()

    fun preview(owner: UUID, id: UUID): RestorationPreview = dataSource.inTransaction(readOnly = true) { c ->
        val record = ArchiveRepository.find(c, owner, id) ?: throw ArchiveException("ARCHIVE_NOT_FOUND")
        evaluate(c, owner, record, ArchiveRepository.itemIds(c, owner, id))
    }

    /** Owner -> receipt -> record -> purpose -> items (SQL ID order) -> version, limit, token -> writes and receipt. */
    fun restore(owner: UUID, id: UUID, key: UUID, request: RestorationRequest): RestorationResult {
        val fingerprint = ArchiveCandidates.sha256("v1|$id|${request.expectedVersion}|${request.previewToken}")
        return dataSource.inTransaction { c ->
            OwnerStructureLock.lock(c, owner)
            ArchiveReceipts.find(c, owner, ArchiveReceipts.RESTORE, key)?.let { stored ->
                if (stored.fingerprint != fingerprint) throw ArchiveException("IDEMPOTENCY_KEY_REUSED")
                return@inTransaction ArchiveReceipts.decodeRestoration(stored.body)
            }
            val record = ArchiveRepository.find(c, owner, id, lock = true) ?: throw ArchiveException("ARCHIVE_NOT_FOUND")
            val ids = ArchiveRepository.itemIds(c, owner, id)
            ItemMutationRepository.lockPurposes(c, owner, listOf(record.purpose.id))
            ItemMutationRepository.lockAll(c, owner, ids)
            if (record.version != request.expectedVersion) throw ArchiveException("ARCHIVE_VERSION_CONFLICT", record.version)
            val preview = evaluate(c, owner, record, ids)
            if (preview.blockingReason == RestorationBlockingReason.PURPOSE_LIMIT_REACHED) throw ArchiveException("PURPOSE_LIMIT_REACHED")
            if (preview.fingerprint != request.previewToken) throw ArchiveException("ARCHIVE_RESTORATION_CONFLICT")
            reviveItems(c, owner, ids, preview.reassignmentItemIds)
            val purposeVersion = revivePurpose(c, owner, record.purpose.id)
            // Pairs stay while archived; identities may have changed or new items arrived meanwhile (decision 9).
            ids.forEach { DuplicateDetector.refresh(c, it) }
            ArchiveRepository.remove(c, owner, id)
            val purpose = checkNotNull(purposes.find(c, owner, record.purpose.id))
            val result = RestorationResult(id, purpose.id, purposeVersion, purpose.candidateCount, purpose.membershipVersion,
                ids, preview.reassignmentItemIds, replayed = false)
            ArchiveReceipts.save(c, owner, ArchiveReceipts.RESTORE, key, fingerprint, id, ArchiveReceipts.encode(result))
            beforeCommit()
            result
        }
    }

    private fun evaluate(c: Connection, owner: UUID, record: ArchiveRecord, ids: List<UUID>): RestorationPreview {
        val active = purposes.count(c, owner, "ACTIVE")
        val blocking = RestorationBlockingReason.PURPOSE_LIMIT_REACHED.takeIf { active >= PurposeLimits.ACTIVE_LIMIT }
        val reassign = deletedCategoryItems(c, owner, ids)
        val canonical = "v1|$owner|RESTORE|${record.id}|${record.version}|${purposeVersion(c, owner, record.purpose.id)}|" +
            "${blocking ?: "-"}|${reassign.joinToString(",")}"
        return RestorationPreview(record, active, blocking, reassign, ArchiveCandidates.sha256(canonical))
    }

    /** Items whose custom category at archive time is deleted now, in SQL ID order. */
    private fun deletedCategoryItems(c: Connection, owner: UUID, ids: List<UUID>): List<UUID> = c.prepareStatement("""
        select i.id from wishlist_items i join custom_categories cc on cc.owner_id=i.owner_id and cc.id=i.custom_category_id
        where i.owner_id=? and i.id=any(?) and cc.deleted_at is not null order by i.id
    """.trimIndent()).use { s ->
        s.setObject(1, owner); s.setArray(2, c.createArrayOf("uuid", ids.toTypedArray()))
        s.executeQuery().use { r -> buildList { while (r.next()) add(r.getObject(1, UUID::class.java)) } }
    }.sortedWith(SQL_UUID_ORDER)

    private fun purposeVersion(c: Connection, owner: UUID, purpose: UUID): Int =
        c.prepareStatement("select version from purposes where owner_id=? and id=?").use { s ->
            s.setObject(1, owner); s.setObject(2, purpose); s.executeQuery().use { r -> check(r.next()); r.getInt(1) }
        }

    /**
     * Every item becomes ACTIVE with one version step. A deleted custom category leaves exactly as in CAT-06: CATEGORY
     * override and CUSTOM_CATEGORY_DELETED, with purpose, review, metadata and analysis kept (decision 3).
     */
    private fun reviveItems(c: Connection, owner: UUID, ids: List<UUID>, reassign: List<UUID>) = c.prepareStatement("""
        update wishlist_items set lifecycle_status='ACTIVE',
            custom_category_id=case when id=any(?) then null else custom_category_id end,
            category_source=case when id=any(?) then null else category_source end,
            category_missing_reason=case when id=any(?) then 'CUSTOM_CATEGORY_DELETED' else category_missing_reason end,
            user_override_fields=case when id=any(?) then
                array(select distinct f from unnest(user_override_fields || array['CATEGORY']) f order by f) else user_override_fields end,
            version=version+1, updated_at=clock_timestamp()
        where owner_id=? and id=any(?) and lifecycle_status='ARCHIVED'
    """.trimIndent()).use { s ->
        val reassigned = c.createArrayOf("uuid", reassign.toTypedArray())
        for (i in 1..4) s.setArray(i, reassigned)
        s.setObject(5, owner); s.setArray(6, c.createArrayOf("uuid", ids.toTypedArray()))
        check(s.executeUpdate() == ids.size)
    }

    /** Back to ACTIVE with its archive-time name, look and activity; the record title is not copied (decision 5). */
    private fun revivePurpose(c: Connection, owner: UUID, purpose: UUID): Int = c.prepareStatement(
        "update purposes set lifecycle_status='ACTIVE', version=version+1, updated_at=clock_timestamp() " +
            "where owner_id=? and id=? and lifecycle_status='ARCHIVED' returning version",
    ).use { s -> s.setObject(1, owner); s.setObject(2, purpose); s.executeQuery().use { r -> check(r.next()); r.getInt(1) } }
}
