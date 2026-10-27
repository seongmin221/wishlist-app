package app.archive

import app.analysis.AnalysisLane
import app.candidates.DeletionKind
import app.duplicates.DuplicateDetector
import app.duplicates.DuplicateReadService
import app.purpose.PurposeService
import app.testutil.*
import app.wishlist.ItemAction
import app.wishlist.RequiredAction
import app.wishlist.WishlistItemPolicy
import app.wishlist.WishlistItemRepository
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.*

class ArchiveRestorationTest {
    private fun expectError(code: String, block: () -> Unit): ArchiveException =
        assertFailsWith<ArchiveException> { block() }.also { assertEquals(code, it.code) }

    private fun policy(source: DataSource, owner: UUID, item: UUID) =
        WishlistItemPolicy.evaluate(checkNotNull(WishlistItemRepository(source).findOwned(owner, item)).storedState.state)

    @Test fun `restore revives the purpose and every candidate in one step without reviving stopped analysis`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "캠핑", null)
        val custom = insertCustomCategory(source, owner)
        val kept = insertCustomCategory(source, owner)
        val plain = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", review = "CONFIRMED"))
        val lost = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "AI", customCategory = custom, review = "PENDING"))
        val stays = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", customCategory = kept, categorySource = "USER", review = "CONFIRMED"))
        val processing = processingItem(source, owner, AnalysisLane.GENERAL, "purpose_id='$purpose',purpose_source='USER',product_name='분석 중'")
        val claim = claimJob(source, processing.jobId)
        savePending(source, claim, "C026")
        val ids = listOf(plain, lost, stays, processing.itemId)
        val purposeBefore = purposeState(source, purpose)
        val archive = source.archiveNow(owner, purpose, purchased = plain).record
        val archivedVersions = ids.associateWith { itemColumns(source, it, "version")["version"]!!.toInt() }
        val jobsBefore = analysisScalar(source, "select count(*) from analysis_jobs")
        val outboxBefore = outboxCount(source, processing.itemId)

        source.renameArchive(owner, archive.id, 1, "고친 제목")
        source.deleteWithImpact(owner, DeletionKind.CATEGORY, custom)
        val preview = source.restorationPreview(owner, archive.id)
        assertNull(preview.blockingReason); assertEquals(listOf(lost), preview.reassignmentItemIds)
        assertEquals("캠핑", preview.record.purpose.name); assertEquals(2, preview.record.version); assertEquals(plain, preview.record.purchasedItemId)

        val key = UUID.randomUUID()
        val result = source.restoreArchive(owner, archive.id, 2, preview.previewToken!!, key)
        assertFalse(result.replayed); assertEquals(ids.sortedWith(sqlUuidOrder), result.restoredItemIds); assertEquals(listOf(lost), result.categoryReassignedItemIds)
        assertEquals(4, result.candidateCount)

        for (id in ids) {
            assertEquals("ACTIVE", itemColumns(source, id, "lifecycle_status")["lifecycle_status"])
            assertEquals(archivedVersions.getValue(id) + 1, itemColumns(source, id, "version")["version"]!!.toInt(), "one version step for $id")
        }
        assertEquals(mapOf("custom_category_id" to null, "category_source" to null, "category_missing_reason" to "CUSTOM_CATEGORY_DELETED",
            "user_override_fields" to "{CATEGORY}", "purpose_id" to purpose.toString(), "review_status" to "PENDING"),
            itemColumns(source, lost, "custom_category_id", "category_source", "category_missing_reason", "user_override_fields", "purpose_id", "review_status"))
        assertEquals(RequiredAction.CATEGORY_REASSIGNMENT, policy(source, owner, lost).requiredAction)
        assertEquals(kept.toString(), itemColumns(source, stays, "custom_category_id")["custom_category_id"], "a live category stays")

        val purposeAfter = purposeState(source, purpose)
        assertEquals("ACTIVE", purposeAfter["lifecycle"]); assertEquals(purposeBefore["version"]!!.toInt() + 2, purposeAfter["version"]!!.toInt())
        assertEquals(purposeBefore["membership"], purposeAfter["membership"]); assertEquals(purposeBefore["activity"], purposeAfter["activity"])
        assertEquals(purposeAfter["version"]!!.toInt(), result.purposeVersion)
        assertEquals("캠핑", PurposeService(source).get(owner, purpose)!!.input.name, "the edited record title is not the purpose name")
        assertEquals(0, archiveRows(source)); assertEquals(0, archiveSnapshotRows(source))
        expectError("ARCHIVE_NOT_FOUND") { source.archiveDetail(owner, archive.id) }
        assertEquals(0L, source.archiveList(owner).totalCount)

        // The cancelled job stays cancelled: no new job or task, the running Worker's result is ignored, REANALYZE is offered.
        assertEquals("CANCELLED", jobStage(source, processing.jobId))
        assertEquals(jobsBefore, analysisScalar(source, "select count(*) from analysis_jobs")); assertEquals(outboxBefore, outboxCount(source, processing.itemId))
        val revived = itemSnapshot(source, listOf(processing.itemId))
        finish(source, claim)
        assertEquals(revived, itemSnapshot(source, listOf(processing.itemId)))
        assertEquals("FAILED_RETRYABLE", itemColumns(source, processing.itemId, "analysis_status")["analysis_status"])
        assertTrue(ItemAction.REANALYZE in policy(source, owner, processing.itemId).allowedActions)

        val state = itemSnapshot(source, ids)
        assertEquals(result.copy(replayed = true), source.restoreArchive(owner, archive.id, 2, preview.previewToken!!, key))
        assertEquals(state, itemSnapshot(source, ids)); assertEquals(purposeAfter, purposeState(source, purpose))
        expectError("IDEMPOTENCY_KEY_REUSED") { source.restoreArchive(owner, archive.id, 3, preview.previewToken!!, key) }
        expectError("ARCHIVE_NOT_FOUND") { source.restoreArchive(owner, archive.id, 2, preview.previewToken!!) }
        assertEquals(1, archiveReceiptRows(source, "RESTORE_ARCHIVE"))

        // A restored purpose can be archived again as a new record.
        val again = source.archiveNow(owner, purpose).record
        assertNotEquals(archive.id, again.id); assertEquals("캠핑", again.title); assertNull(again.purchasedItemId)
    }

    @Test fun `restoration is refused at the purpose limit and when the confirmed state changed`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        val custom = insertCustomCategory(source, owner)
        val item = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", customCategory = custom))
        val archive = source.archiveNow(owner, purpose).record
        val fillers = (1..30).map { insertPurpose(source, owner, "목적 $it", null) }
        fun world() = listOf(itemSnapshot(source, listOf(item)), purposeState(source, purpose), archiveRows(source), archiveSnapshotRows(source))

        val blocked = source.restorationPreview(owner, archive.id)
        assertEquals(RestorationBlockingReason.PURPOSE_LIMIT_REACHED, blocked.blockingReason); assertNull(blocked.previewToken)
        assertEquals(30, blocked.activePurposeCount)
        val before = world()
        expectError("PURPOSE_LIMIT_REACHED") { source.restoreArchive(owner, archive.id, 1, blocked.fingerprint) }
        assertEquals(before, world())

        source.deleteWithImpact(owner, DeletionKind.PURPOSE, fillers.first())
        val open = source.restorationPreview(owner, archive.id)
        assertNull(open.blockingReason); assertNotEquals(blocked.fingerprint, open.fingerprint)
        source.deleteWithImpact(owner, DeletionKind.CATEGORY, custom)
        expectError("ARCHIVE_RESTORATION_CONFLICT") { source.restoreArchive(owner, archive.id, 1, open.previewToken!!) }
        val current = source.restorationPreview(owner, archive.id)
        assertEquals(listOf(item), current.reassignmentItemIds)
        source.renameArchive(owner, archive.id, 1, "새 제목")
        assertEquals(2, expectError("ARCHIVE_VERSION_CONFLICT") { source.restoreArchive(owner, archive.id, 1, current.previewToken!!) }.currentVersion)
        expectError("ARCHIVE_RESTORATION_CONFLICT") { source.restoreArchive(owner, archive.id, 2, current.previewToken!!) }
        expectError("ARCHIVE_NOT_FOUND") { source.restorationPreview(UUID.randomUUID(), archive.id) }
        expectError("ARCHIVE_NOT_FOUND") { source.restoreArchive(UUID.randomUUID(), archive.id, 2, current.previewToken!!) }
        assertEquals(before, world(), "rejections and CAT-06 leave the archived item and purpose as they were")
        source.restoreNow(owner, archive.id)
        assertEquals(30, PurposeService(source).list(owner, app.purpose.PurposeProjection.SELECT, 30, null).activeCount)
    }

    @Test fun `restore shows kept duplicate pairs again and recomputes stale relations`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        fun analyzed(canonical: String, share: String, purposeId: UUID? = null) =
            seedAnalyzedItem(source, owner, ItemSeed(purpose = purposeId, purposeSource = if (purposeId == null) "UNASSIGNED" else "USER"), canonical)
                .also { analysisSql(source, "update wishlist_items set normalized_source_url='$share' where id='$it'") }
        val archived = analyzed("https://shop.example/x", "https://share.example/a", purpose)
        val kept = analyzed("https://shop.example/x", "https://share.example/b")
        val drifting = analyzed("https://shop.example/x", "https://share.example/c")
        setCreatedAt(source, archived, "2026-10-01T00:00:00Z"); setCreatedAt(source, kept, "2026-10-02T00:00:00Z")
        setCreatedAt(source, drifting, "2026-10-03T00:00:00Z")
        listOf(archived, kept, drifting).forEach { id -> source.connection.use { c -> c.autoCommit = false; DuplicateDetector.refresh(c, id); c.commit() } }
        fun pair(new: UUID, existing: UUID) = analysisScalar(source,
            "select (select status||' '||array_to_string(bases,',') from duplicate_candidates where new_item_id='$new' and existing_item_id='$existing')")
        assertEquals("OPEN CANONICAL_URL,SOURCE_URL", pair(kept, archived)); assertEquals("OPEN CANONICAL_URL,SOURCE_URL", pair(drifting, archived))

        source.archiveNow(owner, purpose)
        assertEquals(0L, DuplicateReadService(source).list(owner, kept, 20, null).totalCount, "archived counterparts are hidden")
        // While archived: one counterpart's identity drifts away and a new matching item arrives.
        analysisSql(source, "update wishlist_items set canonical_url='https://shop.example/y' where id='$drifting'")
        val arrived = analyzed("https://shop.example/x", "https://share.example/d")
        listOf(drifting, arrived).forEach { id -> source.connection.use { c -> c.autoCommit = false; DuplicateDetector.refresh(c, id); c.commit() } }
        assertEquals("OPEN CANONICAL_URL,SOURCE_URL", pair(drifting, archived), "pairs with an archived item are kept, not withdrawn")
        assertNull(pair(arrived, archived), "no pair is opened with an archived item")

        source.restoreNow(owner, analysisScalar(source, "select id from archives")!!.let(UUID::fromString))
        assertEquals("OPEN CANONICAL_URL,SOURCE_URL", pair(kept, archived))
        assertEquals("WITHDRAWN CANONICAL_URL,SOURCE_URL", pair(drifting, archived))
        assertEquals("OPEN CANONICAL_URL,SOURCE_URL", pair(arrived, archived))
        assertEquals(1L, DuplicateReadService(source).list(owner, kept, 20, null).totalCount)
    }
}
