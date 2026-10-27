package app.archive

import app.analysis.AnalysisLane
import app.candidates.CandidateMoveRequest
import app.candidates.CandidateMoveService
import app.candidates.DeletionKind
import app.candidates.MoveSelection
import app.common.FieldChange
import app.media.MediaReferences
import app.purpose.PurposeChanges
import app.purpose.PurposeProjection
import app.purpose.PurposeService
import app.testutil.*
import app.wishlist.ItemChanges
import app.wishlist.ItemMutationService
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.*

class ArchiveCreationTest {
    private fun expectError(code: String, block: () -> Unit): ArchiveException =
        assertFailsWith<ArchiveException> { block() }.also { assertEquals(code, it.code) }

    /** Items, purposes, records, receipts and jobs as text, to prove a rejected archive changed nothing. */
    private fun world(source: DataSource, items: List<UUID>, purposes: List<UUID>) = listOf(
        itemSnapshot(source, items), purposes.map { purposeState(source, it) }, archiveRows(source), archiveSnapshotRows(source),
        archiveReceiptRows(source, "CREATE_ARCHIVE"), analysisScalar(source, "select string_agg(stage, ',' order by id) from analysis_jobs"),
    )

    @Test fun `archive snapshots every candidate atomically and stops their analysis`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "캠핑", "여름 캠핑")
        val other = insertPurpose(source, owner, "다른 목적", null)
        val custom = insertCustomCategory(source, owner)
        val customName = analysisScalar(source, "select name from custom_categories where id='$custom'")
        val (media, _) = insertMedia(source, owner)
        val public = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", media = media, imageSource = "USER"))
        val customItem = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "AI", customCategory = custom, imageUrl = null))
        val unnamed = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", name = null, nameSource = null, analysis = "PARTIAL",
            review = "NOT_REQUIRED", category = null, categorySource = null, missingReason = "AI_ABSTAINED"))
        val processing = processingItem(source, owner, AnalysisLane.GENERAL, "purpose_id='$purpose',purpose_source='USER',product_name='분석 중'")
        val elsewhere = seedItem(source, owner, ItemSeed(purpose = other, purposeSource = "USER"))
        val unassigned = seedItem(source, owner)
        setCreatedAt(source, public, "2026-10-01T00:00:00Z"); setCreatedAt(source, customItem, "2026-10-02T00:00:00Z")
        setCreatedAt(source, unnamed, "2026-10-03T00:00:00Z"); setCreatedAt(source, processing.itemId, "2026-10-04T00:00:00Z")
        val candidates = listOf(public, customItem, unnamed, processing.itemId)
        val versions = candidates.associateWith { itemColumns(source, it, "version")["version"]!!.toInt() }
        val bystanders = itemSnapshot(source, listOf(elsewhere, unassigned))

        val preview = source.archivePreview(owner, purpose, purchased = customItem)
        assertEquals(4, preview.candidateCount); assertEquals(1, preview.analysisInProgressCount)
        assertNull(preview.blockingReason); assertEquals(customItem, preview.purchasedItem?.id)
        assertEquals(listOf(processing.itemId, unnamed, customItem, public), preview.items.map { it.id }, "createdAt DESC, purchase stays in place")
        // The token is a whole-candidate fingerprint: page size and position do not change it.
        val first = source.archivePreview(owner, purpose, purchased = customItem, limit = 3)
        assertEquals(preview.previewToken, first.previewToken); assertNotNull(first.next)
        val second = source.archivePreview(owner, purpose, purchased = customItem, limit = 3, after = first.next, fingerprint = first.fingerprint)
        assertEquals(listOf(public), second.items.map { it.id }); assertNull(second.next)
        assertNotEquals(preview.previewToken, source.archivePreview(owner, purpose).previewToken, "the purchase choice is part of the token")

        val created = source.createArchive(owner, purpose, 1, preview.previewToken!!, purchased = customItem)
        val record = created.record
        assertFalse(created.replayed); assertEquals(2, created.purposeVersion)
        assertEquals("캠핑", record.title); assertEquals(4, record.candidateCount); assertEquals(customItem, record.purchasedItemId)
        assertEquals(PurposeSnapshot(purpose, "캠핑", "여름 캠핑", "CORAL", "HEART"), record.purpose)

        for (id in candidates) {
            val now = itemColumns(source, id, "lifecycle_status", "version", "purpose_id")
            assertEquals("ARCHIVED", now["lifecycle_status"], "$id"); assertEquals(versions.getValue(id) + 1, now["version"]!!.toInt())
            assertEquals(purpose.toString(), now["purpose_id"], "the purpose link stays for restoration")
        }
        assertEquals(mapOf("analysis_status" to "FAILED_RETRYABLE", "analysis_failure_code" to "ANALYSIS_RETRYABLE_FAILURE"),
            itemColumns(source, processing.itemId, "analysis_status", "analysis_failure_code"))
        assertEquals("CANCELLED", jobStage(source, processing.jobId))
        assertNull(analysisScalar(source, "select execution_token::text from analysis_jobs where id='${processing.jobId}'"))
        assertEquals(mapOf("version" to "2", "lifecycle" to "ARCHIVED", "count" to "0"), purposeState(source, purpose).filterKeys { it in setOf("version", "lifecycle", "count") })
        assertEquals(bystanders, itemSnapshot(source, listOf(elsewhere, unassigned)))
        assertEquals("ACTIVE", purposeState(source, other)["lifecycle"])

        val snapshot = source.archiveItems(owner, record.id).items
        assertEquals(listOf(customItem, processing.itemId, unnamed, public), snapshot.map { it.itemId }, "purchase first, then createdAt DESC")
        assertEquals(listOf(0, 1, 2, 3), snapshot.map { it.position })
        assertEquals(listOf(true, false, false, false), snapshot.map { it.purchased })
        assertEquals(ArchiveCategory(custom.toString(), "CUSTOM", customName!!, "G003"), snapshot[0].category)
        assertEquals(ArchiveCategory("C026", "PUBLIC", analysisScalar(source, "select name from public_categories where id='C026'")!!,
            analysisScalar(source, "select parent_id from public_categories where id='C026'")), snapshot[3].category)
        assertNull(snapshot[2].category); assertNull(snapshot[2].productName)
        assertEquals(media, snapshot[3].mediaId); assertNotNull(snapshot[3].mediaObjectKey)
        assertEquals("분석 중", snapshot[1].productName)

        // Later changes to live categories and purposes never reach the record.
        analysisSql(source, "update custom_categories set name='바뀐 이름' where id='$custom'")
        source.deleteWithImpact(owner, DeletionKind.CATEGORY, custom)
        source.deleteWithImpact(owner, DeletionKind.PURPOSE, other)
        assertEquals(snapshot, source.archiveItems(owner, record.id).items)
        assertEquals(custom.toString(), itemColumns(source, customItem, "custom_category_id")["custom_category_id"], "CAT-06 does not touch ARCHIVED items")

        // The snapshot protects the image on its own, even if the item reference were gone.
        analysisSql(source, "update wishlist_items set media_asset_id=null where id='$public'")
        assertEquals("true", analysisScalar(source, "select (${MediaReferences.referenced("m")})::text from media_assets m where id='$media'"))

        val listed = source.archiveList(owner)
        assertEquals(1, listed.totalCount); assertEquals(listOf(customItem, processing.itemId, unnamed), listed.entries.single().previews.map { it.itemId })
        assertEquals(customItem, listed.entries.single().purchasedItem?.itemId)
        val purposes = PurposeService(source).list(owner, PurposeProjection.SUMMARY, 30, null)
        assertEquals(1, purposes.archivedCount); assertEquals(listOf("캠핑"), purposes.recentArchiveTitles)
        assertTrue(purposes.entries.none { it.purpose.id == purpose })
    }

    @Test fun `empty and oversized purposes and foreign purchases cannot be archived`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val empty = insertPurpose(source, owner, "빈 목적", null)
        val emptyPreview = source.archivePreview(owner, empty)
        assertEquals(ArchiveBlockingReason.EMPTY_PURPOSE, emptyPreview.blockingReason); assertNull(emptyPreview.previewToken)
        expectError("ARCHIVE_EMPTY_PURPOSE") { source.createArchive(owner, empty, 1, emptyPreview.fingerprint) }
        assertEquals(listOf("EDIT", "DELETE", "ADD_CANDIDATES"), PurposeService(source).get(owner, empty)!!.allowedActions.map { it.name })

        val large = insertPurpose(source, owner, "큰 목적", null)
        seedBulkCandidates(source, owner, large, ArchiveLimits.MAX_CANDIDATES + 1)
        val largePreview = source.archivePreview(owner, large, limit = 1)
        assertEquals(ArchiveBlockingReason.TOO_MANY_CANDIDATES, largePreview.blockingReason); assertNull(largePreview.previewToken)
        expectError("ARCHIVE_CANDIDATE_LIMIT_EXCEEDED") { source.createArchive(owner, large, 1, largePreview.fingerprint) }
        assertFalse(app.purpose.PurposeAction.ARCHIVE in PurposeService(source).get(owner, large)!!.allowedActions)
        analysisSql(source, "update wishlist_items set lifecycle_status='DELETED' where id=(select id from wishlist_items where purpose_id='$large' limit 1)")
        val atLimit = source.archivePreview(owner, large, limit = 1)
        assertNull(atLimit.blockingReason)
        assertEquals(500, source.createArchive(owner, large, 1, atLimit.previewToken!!).record.candidateCount, "500 is still allowed")

        val purpose = insertPurpose(source, owner, "목적", null)
        val item = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        val stranger = UUID.randomUUID()
        val foreign = seedItem(source, stranger, ItemSeed())
        val unrelated = seedItem(source, owner)
        for (purchased in listOf(foreign, unrelated, UUID.randomUUID())) {
            expectError("ARCHIVE_PURCHASE_NOT_CANDIDATE") { source.archivePreview(owner, purpose, purchased) }
        }
        val token = source.archivePreview(owner, purpose).previewToken!!
        val before = world(source, listOf(item, unrelated), listOf(purpose))
        expectError("ARCHIVE_PURCHASE_NOT_CANDIDATE") { source.createArchive(owner, purpose, 1, token, purchased = unrelated) }
        assertEquals(1, expectError("PURPOSE_VERSION_CONFLICT") { source.createArchive(owner, purpose, 2, token) }.currentVersion)
        expectError("PURPOSE_NOT_FOUND") { source.createArchive(stranger, purpose, 1, token) }
        expectError("PURPOSE_NOT_FOUND") { source.archivePreview(stranger, purpose) }
        assertEquals(before, world(source, listOf(item, unrelated), listOf(purpose)))
    }

    @Test fun `any change to the candidates after the confirmation is a conflict and changes nothing`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        val other = insertPurpose(source, owner, "다른 목적", null)
        val a = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", review = "CONFIRMED"))
        val b = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", review = "CONFIRMED"))
        val outside = seedItem(source, owner, ItemSeed(review = "CONFIRMED"))
        setCreatedAt(source, a, "2026-10-01T00:00:00Z"); setCreatedAt(source, b, "2026-10-02T00:00:00Z")
        val all = listOf(a, b, outside)
        fun purposeVersion() = purposeState(source, purpose)["version"]!!.toInt()
        fun itemVersion(id: UUID) = itemColumns(source, id, "version")["version"]!!.toInt()

        // An edit to a candidate that the confirmation page never showed still invalidates it.
        val page = source.archivePreview(owner, purpose, limit = 1)
        assertEquals(listOf(b), page.items.map { it.id })
        ItemMutationService(source).edit(owner, a, itemVersion(a), ItemChanges(name = FieldChange.Set("고친 이름")))
        var before = world(source, all, listOf(purpose, other))
        expectError("ARCHIVE_PREVIEW_CONFLICT") { source.createArchive(owner, purpose, purposeVersion(), page.previewToken!!) }
        expectError("ARCHIVE_PREVIEW_CONFLICT") { source.archivePreview(owner, purpose, limit = 1, after = page.next, fingerprint = page.fingerprint) }
        assertEquals(before, world(source, all, listOf(purpose, other)))

        val added = source.archivePreview(owner, purpose)
        CandidateMoveService(source).move(owner, purpose, UUID.randomUUID(), CandidateMoveRequest(purposeVersion(), listOf(MoveSelection(outside, itemVersion(outside), null))))
        before = world(source, all, listOf(purpose, other))
        expectError("ARCHIVE_PREVIEW_CONFLICT") { source.createArchive(owner, purpose, purposeVersion(), added.previewToken!!) }
        assertEquals(before, world(source, all, listOf(purpose, other)))

        val moved = source.archivePreview(owner, purpose)
        CandidateMoveService(source).move(owner, other, UUID.randomUUID(), CandidateMoveRequest(1, listOf(MoveSelection(a, itemVersion(a), purpose))))
        before = world(source, all, listOf(purpose, other))
        expectError("ARCHIVE_PREVIEW_CONFLICT") { source.createArchive(owner, purpose, purposeVersion(), moved.previewToken!!) }
        assertEquals(before, world(source, all, listOf(purpose, other)))

        val renamed = source.archivePreview(owner, purpose)
        PurposeService(source).patch(owner, purpose, purposeVersion(), PurposeChanges(name = "새 이름"))
        val conflict = expectError("PURPOSE_VERSION_CONFLICT") { source.createArchive(owner, purpose, renamed.purpose.version, renamed.previewToken!!) }
        assertEquals(purposeVersion(), conflict.currentVersion)

        val purchased = source.archivePreview(owner, purpose)
        expectError("ARCHIVE_PREVIEW_CONFLICT") { source.createArchive(owner, purpose, purposeVersion(), purchased.previewToken!!, purchased = b) }
        assertEquals(0, archiveRows(source))
        assertEquals("새 이름", source.archiveNow(owner, purpose).record.title, "the default title is the purpose name at archive time")
    }

    @Test fun `a resent archive replays its result and a reused key is rejected`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        val item = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        val key = UUID.randomUUID()
        val preview = source.archivePreview(owner, purpose, purchased = item)
        val created = source.createArchive(owner, purpose, 1, preview.previewToken!!, purchased = item, key = key)
        val state = world(source, listOf(item), listOf(purpose))

        val replay = source.createArchive(owner, purpose, 1, preview.previewToken!!, purchased = item, key = key)
        assertTrue(replay.replayed); assertEquals(created.copy(replayed = true), replay)
        assertEquals(state, world(source, listOf(item), listOf(purpose)))
        expectError("IDEMPOTENCY_KEY_REUSED") { source.createArchive(owner, purpose, 1, preview.previewToken!!, key = key) }
        expectError("PURPOSE_NOT_FOUND") { source.createArchive(owner, purpose, 1, preview.previewToken!!, purchased = item) }
        expectError("PURPOSE_NOT_FOUND") { source.createArchive(UUID.randomUUID(), purpose, 1, preview.previewToken!!, purchased = item, key = key) }

        // After a restore the old key still replays the creation instead of archiving again.
        source.restoreNow(owner, created.record.id)
        assertTrue(source.createArchive(owner, purpose, 1, preview.previewToken!!, purchased = item, key = key).replayed)
        assertEquals(0, archiveRows(source)); assertEquals("ACTIVE", purposeState(source, purpose)["lifecycle"])
        assertEquals(1, archiveReceiptRows(source, "CREATE_ARCHIVE"))
    }
}
