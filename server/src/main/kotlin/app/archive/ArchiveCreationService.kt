package app.archive

import app.analysis.transitionAnalysisJob
import app.persistence.OwnerStructureLock
import app.persistence.inTransaction
import app.purpose.PurposeRepository
import app.wishlist.ItemMutationRepository
import app.wishlist.ItemMutationService
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * ARC-02. One transaction: owner -> receipt -> ACTIVE purpose -> purpose lock -> version, empty, limit -> every candidate
 * (SQL ID order) -> purchase, whole-candidate token -> media (ID order) -> jobs (item ID, job ID order) -> writes and receipt.
 */
class ArchiveCreationService(
    private val dataSource: DataSource,
    /** Test seam: runs while the archive holds its item row locks. */
    private val afterItemLock: () -> Unit = {},
) {
    private val purposes = PurposeRepository()

    fun archive(owner: UUID, purposeId: UUID, key: UUID, request: ArchiveCreationRequest): ArchiveCreationResult {
        val fingerprint = ArchiveCandidates.sha256(
            "v1|$purposeId|${request.expectedVersion}|${request.previewToken}|${request.purchasedItemId ?: "-"}")
        return dataSource.inTransaction { c ->
            OwnerStructureLock.lock(c, owner)
            ArchiveReceipts.find(c, owner, ArchiveReceipts.CREATE, key)?.let { stored ->
                if (stored.fingerprint != fingerprint) throw ArchiveException("IDEMPOTENCY_KEY_REUSED")
                return@inTransaction ArchiveReceipts.decodeCreation(stored.body)
            }
            purposes.find(c, owner, purposeId) ?: throw ArchiveException("PURPOSE_NOT_FOUND")
            ItemMutationRepository.lockPurposes(c, owner, listOf(purposeId))
            // The owner lock keeps the purpose and the candidate set fixed from here on, so the checks that need no
            // item row run before an oversized purpose would lock every candidate.
            val purpose = checkNotNull(purposes.find(c, owner, purposeId))
            if (purpose.version != request.expectedVersion) throw ArchiveException("PURPOSE_VERSION_CONFLICT", purpose.version)
            val ids = ArchiveCandidates.all(c, owner, purposeId).map { it.id }
            when (ArchiveCandidates.blockingReason(ids.size)) {
                ArchiveBlockingReason.EMPTY_PURPOSE -> throw ArchiveException("ARCHIVE_EMPTY_PURPOSE")
                ArchiveBlockingReason.TOO_MANY_CANDIDATES -> throw ArchiveException("ARCHIVE_CANDIDATE_LIMIT_EXCEEDED")
                null -> Unit
            }
            val locked = ItemMutationRepository.lockAll(c, owner, ids)
            afterItemLock()
            if (request.purchasedItemId != null && locked.none { it.id == request.purchasedItemId }) {
                throw ArchiveException("ARCHIVE_PURCHASE_NOT_CANDIDATE")
            }
            val candidates = locked.map { Candidate(it.id, it.version, it.state.analysisStatus.name == "PROCESSING") }
            if (ArchiveCandidates.fingerprint(owner, purpose, request.purchasedItemId, candidates) != request.previewToken) {
                throw ArchiveException("ARCHIVE_PREVIEW_CONFLICT")
            }
            ItemMutationRepository.lockMedia(c, owner, locked.mapNotNull { it.row.mediaId })
            val jobs = ArchiveRepository.lockJobs(c, ids)
            val record = ArchiveRepository.insert(c, owner, purposeId, ids, request.purchasedItemId)
            archiveItems(c, owner, ids)
            jobs.filter { (_, stage) -> stage in ItemMutationService.IN_PROGRESS_STAGES }.forEach { (job, _) -> c.transitionAnalysisJob(job, "CANCELLED") }
            val purposeVersion = archivePurpose(c, owner, purposeId)
            val result = ArchiveCreationResult(record, purposeVersion, replayed = false)
            ArchiveReceipts.save(c, owner, ArchiveReceipts.CREATE, key, fingerprint, record.id, ArchiveReceipts.encode(result))
            result
        }
    }

    /**
     * Every candidate becomes ARCHIVED with its references kept. An item still analysing loses its execution (decision 1) and
     * waits as a retryable failure, so restoring it offers REANALYZE instead of reviving the cancelled job.
     */
    private fun archiveItems(c: Connection, owner: UUID, items: List<UUID>) = c.prepareStatement("""
        update wishlist_items set lifecycle_status='ARCHIVED',
            analysis_status=case when analysis_status='PROCESSING' then 'FAILED_RETRYABLE' else analysis_status end,
            analysis_failure_code=case when analysis_status='PROCESSING' then 'ANALYSIS_RETRYABLE_FAILURE' else analysis_failure_code end,
            version=version+1, updated_at=clock_timestamp()
        where owner_id=? and id=any(?) and lifecycle_status='ACTIVE'
    """.trimIndent()).use { s ->
        s.setObject(1, owner); s.setArray(2, c.createArrayOf("uuid", items.toTypedArray())); check(s.executeUpdate() == items.size)
    }

    private fun archivePurpose(c: Connection, owner: UUID, purpose: UUID): Int = c.prepareStatement(
        "update purposes set lifecycle_status='ARCHIVED', version=version+1, updated_at=clock_timestamp() where owner_id=? and id=? returning version",
    ).use { s -> s.setObject(1, owner); s.setObject(2, purpose); s.executeQuery().use { r -> check(r.next()); r.getInt(1) } }
}
