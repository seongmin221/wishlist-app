package app.archive

import app.analysis.transitionAnalysisJob
import app.persistence.OwnerStructureLock
import app.persistence.inTransaction
import app.wishlist.ItemMutationRepository
import app.wishlist.ItemMutationService
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * ARC-09. Owner -> deletion receipt (same version replays, anything else is 404) -> record -> purpose -> items (SQL ID order)
 * -> media (ID order) -> jobs -> version -> writes. The archived items only exist as this record, so they go with it (decision 8).
 */
class ArchiveDeletionService(private val dataSource: DataSource) {
    fun delete(owner: UUID, id: UUID, expectedVersion: Int): Unit = dataSource.inTransaction { c ->
        OwnerStructureLock.lock(c, owner)
        ArchiveReceipts.deletionVersion(c, owner, id)?.let { version ->
            if (version == expectedVersion) return@inTransaction
            throw ArchiveException("ARCHIVE_NOT_FOUND")
        }
        val record = ArchiveRepository.find(c, owner, id, lock = true) ?: throw ArchiveException("ARCHIVE_NOT_FOUND")
        val ids = ArchiveRepository.itemIds(c, owner, id)
        ItemMutationRepository.lockPurposes(c, owner, listOf(record.purpose.id))
        val items = ItemMutationRepository.lockAll(c, owner, ids)
        val media = items.mapNotNull { it.row.mediaId }
        ItemMutationRepository.lockMedia(c, owner, media)
        val jobs = ArchiveRepository.lockJobs(c, ids)
        if (record.version != expectedVersion) throw ArchiveException("ARCHIVE_VERSION_CONFLICT", record.version)
        ArchiveRepository.remove(c, owner, id)
        deleteItems(c, owner, ids)
        // Archiving already stopped every analysis; this keeps the ITEM-05 guarantee if one ever slipped through.
        jobs.filter { (_, stage) -> stage in ItemMutationService.IN_PROGRESS_STAGES }.forEach { (job, _) -> c.transitionAnalysisJob(job, "CANCELLED") }
        media.forEach { ItemMutationRepository.releaseMedia(c, it) }
        c.prepareStatement("update purposes set lifecycle_status='DELETED', version=version+1, updated_at=clock_timestamp() " +
            "where owner_id=? and id=? and lifecycle_status='ARCHIVED'").use { s ->
            s.setObject(1, owner); s.setObject(2, record.purpose.id); check(s.executeUpdate() == 1)
        }
        ArchiveReceipts.saveDeletion(c, owner, id, expectedVersion)
    }

    /** ITEM-05 tombstones: the image is released and references stay for diagnostics. */
    private fun deleteItems(c: Connection, owner: UUID, ids: List<UUID>) = c.prepareStatement("""
        update wishlist_items set lifecycle_status='DELETED', media_asset_id=null, version=version+1, updated_at=clock_timestamp()
        where owner_id=? and id=any(?) and lifecycle_status='ARCHIVED'
    """.trimIndent()).use { s ->
        s.setObject(1, owner); s.setArray(2, c.createArrayOf("uuid", ids.toTypedArray())); check(s.executeUpdate() == ids.size)
    }
}
