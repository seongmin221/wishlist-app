@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.fake

import app.wishlist.shared.core.*
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.CreateItemCommand
import kotlinx.coroutines.async
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.uuid.Uuid

/** The development controls run the B7 wire rules (ITEM-04~08); keys are UUIDs like the wire's. */
class FakeItemStateTransitionTest {
    private val attempt = "6f1c8b0e-1d52-4a4f-9a58-0b7b1f6a2c11"

    @Test fun processing_rejects_mutations_but_allows_repeat_delete() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create()
        assertEquals(ErrorKind.CONFLICT, f.controls.edit(item.id, 1, ItemEdit(name = Change.Set("New"))).error().kind)
        assertEquals(ErrorKind.CONFLICT, f.controls.manualComplete(item.id, 1, "New", "C026").error().kind)
        assertEquals(ErrorKind.CONFLICT, f.controls.review(item.id, 1, ReviewDecision.CONFIRM).error().kind)
        assertEquals(ErrorKind.CONFLICT, f.controls.reanalyze(item.id, attempt).error().kind)
        f.controls.delete(item.id).successValue(); f.controls.delete(item.id).successValue()
        assertEquals(ErrorKind.NOT_FOUND, f.controls.delete("00000000-0000-4000-8000-000000000099").error().kind)
        f.login("B"); assertEquals(ErrorKind.NOT_FOUND, f.controls.delete(item.id).error().kind)
    }
    // Debug/test controls apply the B7 rules but never consume a pending failNext/delayNext of the wire API.
    @Test fun controls_leave_pending_injections_for_the_next_wire_call() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create(); f.finish(item)
        val wire = FakeItemMutationRepository(f.store)
        listOf(ApiId.ITEM_03, ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08)
            .forEach { f.store.failNext(it, ClientError(ErrorKind.NETWORK)) }
        f.store.delayNext(ApiId.ITEM_04, 10_000)
        f.controls.edit(item.id, 2, ItemEdit(brand = Change.Set("Acme"))).successValue()
        assertEquals(0L, testScheduler.currentTime)
        // Their own outcomes follow the B7 rules; only the injections matter here.
        f.controls.review(item.id, 3, ReviewDecision.CONFIRM)
        f.controls.manualComplete(item.id, 4, "New", "C026")
        f.controls.reanalyze(item.id, attempt)
        f.controls.delete(item.id).successValue()
        f.controls.delete(item.id).successValue()
        listOf(
            wire.edit(item.id, 3, ItemEdit(brand = Change.Clear)),
            wire.delete(item.id),
            wire.reanalyze(item.id, attempt),
            wire.completeManually(item.id, 3, ManualCompletion("New", "C026")),
            wire.decideReview(item.id, 3, ReviewCommand(ReviewDecision.CONFIRM)),
            f.repository.get(item.id),
        ).forEach { assertEquals(ErrorKind.NETWORK, it.error().kind) }
        assertEquals(10_000L, testScheduler.currentTime)
    }
    @Test fun simultaneous_edits_enforce_version_cas() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create(); f.finish(item)
        val a = async { f.controls.edit(item.id, 2, ItemEdit(name = Change.Set("A"))) }
        val b = async { f.controls.edit(item.id, 2, ItemEdit(name = Change.Set("B"))) }
        val results = listOf(a.await(), b.await())
        assertEquals(1, results.count { it is ClientResult.Success })
        assertEquals(3, results.single { it is ClientResult.Failure }.error().currentVersion)
        assertEquals(3, f.repository.get(item.id).successValue().version)
    }
    // B7: the image is only changed through a media ID and the category can never be cleared.
    @Test fun omission_preserves_values_and_explicit_clear_clears_the_brand() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create(); f.finish(item)
        val updated = f.controls.edit(item.id, 2, ItemEdit(brand = Change.Set("Acme"))).successValue()
        assertEquals("Headphones", updated.product.name); assertEquals("Acme", updated.product.brand)
        val cleared = f.controls.edit(item.id, 3, ItemEdit(brand = Change.Clear, categoryId = Change.Set("C024"))).successValue()
        assertNull(cleared.product.brand); assertEquals("Headphones", cleared.product.name)
        assertEquals("C024", cleared.category.id); assertEquals(ValueSource.USER, cleared.category.source)
        assertEquals(RequiredAction.NONE, cleared.requiredAction)
        assertFailsWith<IllegalArgumentException> { ItemEdit(categoryId = Change.Clear) }
    }
    @Test fun manual_completion_retains_analysis_and_failure_and_blocks_retry() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create()
        f.controls.completeAnalysis(item.id, 1, AnalysisOutcome(AnalysisStatus.FAILED_RETRYABLE,
            null, null, CategoryMissingReason.EXTRACTION_UNRESOLVED, "TEMPORARY_FAILURE")).successValue()
        assertEquals(ErrorKind.VALIDATION, f.controls.manualComplete(item.id, 2, " ", "C026").error().kind)
        val completed = f.controls.manualComplete(item.id, 2, "Manual name", "C026").successValue()
        assertEquals(AnalysisStatus.FAILED_RETRYABLE, completed.analysis.status)
        assertEquals("TEMPORARY_FAILURE", completed.analysis.failureCode)
        assertEquals(fakeTime, completed.manualCompletionAt)
        assertEquals(ReviewStatus.CONFIRMED, completed.reviewStatus)
        assertEquals(setOf(ItemAction.EDIT, ItemAction.DELETE), completed.allowedActions)
        assertEquals(ErrorKind.CONFLICT, f.controls.reanalyze(item.id, attempt).error().kind)
        assertEquals(ErrorKind.CONFLICT, f.controls.manualComplete(item.id, 3, "Again", "C026").error().kind)
    }
    @Test fun review_defer_and_confirm_cannot_reopen_completed_review() = runTest {
        for (decision in ReviewDecision.entries) {
            val f = FakeFixture(); f.login(); val item = f.create(); f.finish(item)
            val reviewed = f.controls.review(item.id, 2, decision).successValue()
            assertEquals(if(decision == ReviewDecision.DEFER) ReviewStatus.DEFERRED else ReviewStatus.CONFIRMED, reviewed.reviewStatus)
            assertEquals(RequiredAction.NONE, reviewed.requiredAction)
            assertFalse(ItemAction.REVIEW in reviewed.allowedActions)
            assertEquals(ErrorKind.CONFLICT, f.controls.review(item.id, 3, ReviewDecision.CONFIRM).error().kind)
            val edited = f.controls.edit(item.id, 3, ItemEdit(name = Change.Set("Edited"))).successValue()
            assertEquals(reviewed.reviewStatus, edited.reviewStatus)
            assertEquals(RequiredAction.NONE, edited.requiredAction)
        }
    }
    @Test fun retry_attempt_is_idempotent_and_stale_generation_cannot_overwrite() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create(); f.finish(item, AnalysisStatus.FAILED_RETRYABLE)
        val retry = f.controls.reanalyze(item.id, attempt).successValue()
        assertEquals(3, retry.version); assertEquals(AnalysisStatus.PROCESSING, retry.analysis.status)
        assertEquals(retry, f.controls.reanalyze(item.id, attempt).successValue())
        f.controls.completeAnalysis(item.id, 1, AnalysisOutcome(AnalysisStatus.READY, "Stale", "C026", null, null)).successValue()
        assertEquals(retry, f.repository.get(item.id).successValue())
        f.controls.completeAnalysis(item.id, 2, AnalysisOutcome(AnalysisStatus.READY, "Fresh", "C026", null, null)).successValue()
        val fresh = f.repository.get(item.id).successValue()
        assertEquals("Fresh", fresh.product.name); assertEquals(4, fresh.version)
        assertEquals(fresh, f.controls.reanalyze(item.id, attempt).successValue())
    }
    @Test fun deletion_ignores_late_analysis_result_and_keeps_tombstone_version() = runTest {
        val f = FakeFixture(); f.login(); val command = f.command()
        val item = f.repository.create(command).successValue(); f.controls.delete(item.id).successValue()
        f.finish(item)
        val tombstone = f.repository.create(command).successValue()
        assertEquals(LifecycleStatus.DELETED, tombstone.lifecycleStatus)
        assertEquals(2, tombstone.version); assertEquals(emptySet(), tombstone.allowedActions)
        assertEquals(ErrorKind.NOT_FOUND, f.repository.get(item.id).error().kind)
    }
    @Test fun reanalysis_preserves_user_edited_name_and_category() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create()
        f.controls.completeAnalysis(item.id, 1, AnalysisOutcome(AnalysisStatus.FAILED_RETRYABLE,
            null, null, CategoryMissingReason.EXTRACTION_UNRESOLVED, "TEMPORARY_FAILURE")).successValue()
        f.controls.edit(item.id, 2, ItemEdit(name = Change.Set("내 이름"), categoryId = Change.Set("C024"))).successValue()
        f.controls.reanalyze(item.id, attempt).successValue()
        f.controls.completeAnalysis(item.id, 2, AnalysisOutcome(AnalysisStatus.READY, "AI name", "C026", null, null)).successValue()
        val done = f.repository.get(item.id).successValue()
        assertEquals("내 이름", done.product.name); assertEquals(ValueSource.USER, done.product.nameSource)
        assertEquals("C024", done.category.id); assertEquals(ValueSource.USER, done.category.source)
        assertEquals(AnalysisStatus.READY, done.analysis.status); assertNull(done.analysis.failureCode)
        assertEquals(ReviewStatus.NOT_REQUIRED, done.reviewStatus)
        assertEquals(RequiredAction.NONE, done.requiredAction)
    }
    @Test fun partial_result_keeps_existing_name_and_fills_only_missing_values() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create()
        f.controls.completeAnalysis(item.id, 1, AnalysisOutcome(AnalysisStatus.FAILED_RETRYABLE,
            "First", null, null, "TEMPORARY_FAILURE")).successValue()
        f.controls.reanalyze(item.id, attempt).successValue()
        f.controls.completeAnalysis(item.id, 2, AnalysisOutcome(AnalysisStatus.PARTIAL,
            "Second", null, CategoryMissingReason.AI_ABSTAINED, null)).successValue()
        val partial = f.repository.get(item.id).successValue()
        assertEquals("First", partial.product.name); assertEquals(ValueSource.AI, partial.product.nameSource)
        assertEquals(CategoryMissingReason.AI_ABSTAINED, partial.category.missingReason)
    }
    @Test fun ai_category_without_name_does_not_request_review() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create()
        f.controls.completeAnalysis(item.id, 1, AnalysisOutcome(AnalysisStatus.PARTIAL, null, "C026", null, null)).successValue()
        val partial = f.repository.get(item.id).successValue()
        assertEquals(ReviewStatus.NOT_REQUIRED, partial.reviewStatus)
        assertEquals(RequiredAction.INFORMATION_COMPLETION, partial.requiredAction)
        val named = f.controls.edit(item.id, 2, ItemEdit(name = Change.Set("Headphones"))).successValue()
        assertEquals(RequiredAction.NONE, named.requiredAction)
    }
    @Test fun missing_category_reason_defaults_like_server_and_ready_requires_category() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create()
        assertEquals(ErrorKind.VALIDATION, f.controls.completeAnalysis(item.id, 1,
            AnalysisOutcome(AnalysisStatus.READY, "Headphones", null, null, null)).error().kind)
        f.controls.completeAnalysis(item.id, 1, AnalysisOutcome(AnalysisStatus.FAILED_TERMINAL, "Headphones", null, null, "BLOCKED")).successValue()
        assertEquals(CategoryMissingReason.EXTRACTION_UNRESOLVED, f.repository.get(item.id).successValue().category.missingReason)
    }
    @Test fun uppercase_seed_ids_are_reachable_through_every_operation() = runTest {
        val f = FakeFixture(); f.login()
        val seeds = BoardSeeds.create(Clock { fakeTime }, IdGenerator { Uuid.random().toString().uppercase() })
        f.store.seed(seeds).successValue()
        val seeded = seeds.items.first()
        assertEquals(seeded.id.lowercase(), seeded.id)
        assertEquals(seeded.id, f.repository.get(seeded.id.uppercase()).successValue().id)
        assertEquals(seeded.id, f.repository.create(CreateItemCommand(seeded.clientSubmissionId.uppercase(),
            seeded.sourceUrl, fakeTime)).successValue().id)
        assertTrue(seeds.displayMetadata.cards.all { card -> seeds.items.any { it.id == card.itemId } })
        f.controls.edit(seeded.id.uppercase(), seeded.version, ItemEdit(name = Change.Set("Renamed"))).successValue()
        f.controls.delete(seeded.id.uppercase()).successValue()
        assertEquals(ErrorKind.NOT_FOUND, f.repository.get(seeded.id).error().kind)
    }
    @Test fun malformed_control_ids_are_validation_errors_like_get() = runTest {
        val f = FakeFixture(); f.login()
        assertEquals(ErrorKind.VALIDATION, f.controls.delete("unknown").error().kind)
        assertEquals(ErrorKind.VALIDATION, f.controls.reanalyze("unknown", attempt).error().kind)
        assertEquals(ErrorKind.VALIDATION, f.controls.reanalyze("00000000-0000-4000-8000-000000000099", "attempt").error().kind)
        assertEquals(ErrorKind.NOT_FOUND, f.controls.delete("00000000-0000-4000-8000-000000000099").error().kind)
    }
    @Test fun completed_generation_is_not_applied_twice() = runTest {
        val f = FakeFixture(); f.login(); val item = f.create(); f.finish(item); f.finish(item)
        assertEquals(2, f.repository.get(item.id).successValue().version)
    }
}
