package app.archive

import app.analysis.AnalysisClaimRepository
import app.analysis.AnalysisJobReconciler
import app.analysis.AnalysisLane
import app.analysis.ClaimResult
import app.analysis.PendingJobRecovery
import app.candidates.CandidateException
import app.candidates.CandidateFilter
import app.candidates.CandidateMoveRequest
import app.candidates.CandidateMoveService
import app.candidates.CandidateReadService
import app.candidates.DeletionKind
import app.candidates.MoveSelection
import app.common.FieldChange
import app.duplicates.DuplicateDecision
import app.duplicates.DuplicateDecisionRequest
import app.duplicates.DuplicateDecisionService
import app.duplicates.DuplicateException
import app.duplicates.DuplicateReadService
import app.home.HomeReadService
import app.purpose.PurposeChanges
import app.purpose.PurposeException
import app.purpose.PurposeService
import app.testutil.*
import app.wishlist.GetWishlistItemService
import app.wishlist.ItemChanges
import app.wishlist.ItemMutationException
import app.wishlist.ItemMutationService
import app.wishlist.ReadScope
import app.wishlist.ReanalysisService
import app.wishlist.RequiredAction
import app.wishlist.ReviewDecision
import app.wishlist.WishlistReadService
import java.util.UUID
import kotlin.test.*

/** B7/B8/B9 commands and Worker results against items archived through ARC-02 (implementation order B10a). */
class ArchivedItemGuardTest {
    @Test fun `no command or analysis result changes an archived item or purpose`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        val open = insertPurpose(source, owner, "열린 목적", null)
        val custom = insertCustomCategory(source, owner)
        val ready = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", customCategory = custom))
        val retryable = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", analysis = "FAILED_RETRYABLE", review = "NOT_REQUIRED",
            failureCode = "ANALYSIS_RETRYABLE_FAILURE"))
        val processing = processingItem(source, owner, AnalysisLane.GENERAL, "purpose_id='$purpose',purpose_source='USER',product_name='분석 중'")
        val active = seedItem(source, owner, ItemSeed(review = "CONFIRMED"))
        val newPair = seedPair(source, owner, ready, active)
        val oldPair = seedPair(source, owner, active, retryable)
        // An AI result judged against the purpose before it was archived.
        val aiClaim = ownedAnalysisClaim(source, owner, AnalysisLane.GENERAL)
        seedV3Snapshot(source, aiClaim, listOf(purpose))
        savePurposeResult(source, aiClaim, purpose.toString(), judged = true)

        source.archiveNow(owner, purpose)
        val archived = listOf(ready, retryable, processing.itemId)
        val frozen = itemSnapshot(source, archived)
        val purposeFrozen = purposeState(source, purpose)
        fun version(id: UUID) = itemColumns(source, id, "version")["version"]!!.toInt()
        fun itemError(code: String, block: () -> Unit) = assertEquals(code, assertFailsWith<ItemMutationException> { block() }.code)

        val items = ItemMutationService(source)
        itemError("WISHLIST_ITEM_STATE_CONFLICT") { items.edit(owner, ready, version(ready), ItemChanges(name = FieldChange.Set("편집"))) }
        itemError("WISHLIST_ITEM_STATE_CONFLICT") { items.completeManually(owner, retryable, version(retryable),
            ItemChanges(name = FieldChange.Set("이름"), category = FieldChange.Set(app.category.CategoryRef.parse("C026")!!))) }
        itemError("WISHLIST_ITEM_STATE_CONFLICT") { items.decideReview(owner, ready, version(ready), ReviewDecision.CONFIRM, ItemChanges()) }
        itemError("WISHLIST_ITEM_STATE_CONFLICT") { items.delete(owner, ready) }
        itemError("WISHLIST_ITEM_STATE_CONFLICT") { ReanalysisService(source).reanalyze(owner, retryable, UUID.randomUUID()) }
        itemError("PURPOSE_NOT_AVAILABLE") { items.edit(owner, active, version(active), ItemChanges(purpose = FieldChange.Set(purpose))) }

        fun candidateError(code: String, block: () -> Unit) = assertEquals(code, assertFailsWith<CandidateException> { block() }.code)
        val moves = CandidateMoveService(source)
        candidateError("WISHLIST_ITEM_STATE_CONFLICT") { moves.move(owner, open, UUID.randomUUID(), CandidateMoveRequest(1, listOf(MoveSelection(ready, version(ready), purpose)))) }
        candidateError("PURPOSE_NOT_FOUND") { moves.move(owner, purpose, UUID.randomUUID(), CandidateMoveRequest(purposeFrozen["version"]!!.toInt(), listOf(MoveSelection(active, version(active), null)))) }
        candidateError("PURPOSE_NOT_FOUND") { CandidateReadService(source).list(owner, purpose, CandidateFilter.None, 20, null, false) }
        candidateError("PURPOSE_NOT_FOUND") { source.impact(owner, DeletionKind.PURPOSE, purpose) }
        candidateError("PURPOSE_NOT_FOUND") { source.deleteStructure(owner, DeletionKind.PURPOSE, purpose, purposeFrozen["version"]!!.toInt(), "0".repeat(64)) }
        assertEquals("PURPOSE_NOT_FOUND", assertFailsWith<PurposeException> {
            PurposeService(source).patch(owner, purpose, purposeFrozen["version"]!!.toInt(), PurposeChanges(name = "편집"))
        }.code)
        assertNull(PurposeService(source).get(owner, purpose))
        assertEquals(0, source.impact(owner, DeletionKind.CATEGORY, custom).affectedCount, "archived items are outside the category impact")
        source.deleteWithImpact(owner, DeletionKind.CATEGORY, custom)

        // Duplicates: the pair rows stay, nothing shows, and deciding is as if the pair did not exist (404).
        assertEquals(0L, DuplicateReadService(source).list(owner, active, 20, null).totalCount)
        assertEquals(0L, DuplicateReadService(source).list(owner, ready, 20, null).totalCount)
        for ((item, pair) in listOf(ready to newPair, active to oldPair)) {
            assertEquals("DUPLICATE_CANDIDATE_NOT_FOUND", assertFailsWith<DuplicateException> {
                DuplicateDecisionService(source).decide(owner, item, UUID.randomUUID(), DuplicateDecisionRequest(pair, DuplicateDecision.KEEP_BOTH, 1, null))
            }.code)
        }
        assertEquals("OPEN - 1", pairColumns(source, newPair)); assertEquals("OPEN - 1", pairColumns(source, oldPair))

        // Analysis: the stopped job is not claimable or recoverable, and an AI result cannot link the archived purpose.
        finish(source, aiClaim)
        assertNotEquals(purpose.toString(), itemColumns(source, aiClaim.itemId, "purpose_id")["purpose_id"])
        assertEquals("READY", itemColumns(source, aiClaim.itemId, "analysis_status")["analysis_status"], "the result itself was applied")
        assertEquals(ClaimResult.Ignored, AnalysisClaimRepository(source).claim(processing.jobId, 1, AnalysisLane.GENERAL))
        analysisSql(source, "update analysis_jobs set updated_at=clock_timestamp()-interval '1 day', lease_until=clock_timestamp()-interval '1 hour'")
        AnalysisJobReconciler(source).reconcileExpired()
        PendingJobRecovery(source, InMemoryTaskQueue(), staleSeconds = 0).recover()
        assertEquals("CANCELLED", jobStage(source, processing.jobId))

        // Reads: the item keeps its detail with no actions; lists, home and purpose reads leave it out.
        val detail = assertNotNull(GetWishlistItemService(source).get(owner, ready))
        assertEquals(app.wishlist.LifecycleStatus.ARCHIVED, detail.storedState.state.lifecycleStatus)
        assertEquals(RequiredAction.NONE, app.wishlist.WishlistItemPolicy.evaluate(detail.storedState.state).requiredAction)
        assertTrue(app.wishlist.WishlistItemPolicy.evaluate(detail.storedState.state).allowedActions.isEmpty())
        val reads = WishlistReadService(source)
        for (scope in listOf(ReadScope.Category(app.category.CategoryRef.parse("C026")!!), ReadScope.PurposeUnassigned)) {
            val page = (reads.read(owner, app.wishlist.ReadQuery(scope, app.wishlist.ReadWindow.Page(100))) as app.wishlist.ReadResult.Success).page
            assertTrue(page.items.none { it.id in archived }, "$scope")
        }
        assertEquals(app.wishlist.ReadResult.PurposeNotFound, reads.read(owner, app.wishlist.ReadQuery(ReadScope.Purpose(purpose), app.wishlist.ReadWindow.Page(20))))
        assertTrue(HomeReadService(source).get(owner).actionGroups.flatMap { it.items }.none { it.id in archived })

        assertEquals(frozen, itemSnapshot(source, archived))
        assertEquals(purposeFrozen, purposeState(source, purpose))
    }
}
