@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.repository

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.FakeItemMutationRepository
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.fakeTime
import app.wishlist.shared.data.fake.pendingMedia
import app.wishlist.shared.data.fake.readyMedia
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.data.remote.AuthTokenProvider
import app.wishlist.shared.data.remote.RemoteItemMutationRepository
import app.wishlist.shared.data.remote.ScriptedItemMutationServer
import app.wishlist.shared.data.remote.transportOf
import app.wishlist.shared.model.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A finished (or [status]) item; the store applies the policy. A larger [seq] is newer. */
internal fun mutationItem(
    seq: Int,
    status: AnalysisStatus = AnalysisStatus.READY,
    review: ReviewStatus = ReviewStatus.CONFIRMED,
    name: String? = "헤드폰",
    brand: String? = "소니",
    category: ItemCategory = ItemCategory("C026", ValueSource.AI),
    purpose: ItemPurpose = ItemPurpose(),
    lifecycle: LifecycleStatus = LifecycleStatus.ACTIVE,
    failureCode: String? = null,
): WishlistItem {
    val at = fakeTime + seq.seconds
    return WishlistItem(
        id = Uuid.random().toString(), clientSubmissionId = Uuid.random().toString(), version = 1,
        sourceUrl = "https://shop.example/mutation/$seq",
        product = ProductSnapshot(name = name, brand = brand, nameSource = name?.let { ValueSource.AI }),
        category = category, purpose = purpose, analysis = ItemAnalysis(status, failureCode),
        reviewStatus = review, lifecycleStatus = lifecycle, requiredAction = RequiredAction.NONE, createdAt = at, updatedAt = at,
    )
}

/** One backend shared by every owner of a scenario; setup goes straight to the backend's store. */
interface ItemMutationContractFixture {
    /** The client repository, signed in as [ownerId]. */
    suspend fun repositoryFor(ownerId: String): ItemMutationRepository
    /** The client's current session snapshot (for snapshot-bound calls). */
    fun snapshot(): SessionSnapshot
    /** The snapshot-bound client repository (same instance as [repositoryFor]). */
    fun snapshotRepository(): ItemMutationRepository
    suspend fun place(ownerId: String, item: WishlistItem): WishlistItem
    /** The backend's current item (ITEM-03 truth), or null when it is gone. */
    suspend fun stored(ownerId: String, id: String): WishlistItem?
    suspend fun createPurpose(ownerId: String, name: String): String
    /** A READY photo of [ownerId] (MEDIA-01, PUT, MEDIA-02 on the backend's store). */
    suspend fun readyMedia(ownerId: String): String
    /** A PENDING photo of [ownerId] (MEDIA-01 only). */
    suspend fun pendingMedia(ownerId: String): String
    fun advanceSeconds(seconds: Long)
    /** Runs [call] while the client session switches to [to] before the answer is published. */
    suspend fun <T> switchingDuring(to: String, call: suspend () -> ClientResult<T>): ClientResult<T>
    suspend fun close() {}
}

/** ITEM-04~08 (B7) behaviour, run on Fake and on Remote (MockEngine). Client wire handling, not a server check. */
abstract class ItemMutationContractTest {
    protected abstract fun createFixture(): ItemMutationContractFixture

    private val ownerA = "00000000-0000-4000-8000-00000000000a"
    private val ownerB = "00000000-0000-4000-8000-00000000000b"
    private val unknownId = "00000000-0000-4000-8000-0000000000ff"
    private var seq = 0
    private fun key() = Uuid.random().toString()

    private suspend fun scenario(block: suspend (ItemMutationContractFixture) -> Unit) {
        val fixture = createFixture()
        try { block(fixture) } finally { fixture.close() }
    }

    private suspend fun ItemMutationContractFixture.placeA(item: WishlistItem = mutationItem(++seq)) = place(ownerA, item)
    private fun ClientError.assert(kind: ErrorKind, code: String?, currentVersion: Int? = null) {
        assertEquals(kind, this.kind, "$this")
        assertEquals(code, this.code, "$this")
        assertEquals(currentVersion, this.currentVersion, "$this")
    }

    @Test fun editSendsChangedFieldsKeepsOmittedAndClearsBrand() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA()
            val branded = repo.edit(item.id, 1, ItemEdit(brand = Change.Set("보스"))).successValue()
            assertEquals(2, branded.version)
            assertEquals("보스", branded.product.brand)
            assertEquals("헤드폰", branded.product.name)
            assertEquals(ValueSource.AI, branded.product.nameSource)
            assertEquals(ItemCategory("C026", ValueSource.AI, name = "헤드폰", parentId = "G003", kind = "PUBLIC"), branded.category)
            val cleared = repo.edit(item.id, 2, ItemEdit(brand = Change.Clear)).successValue()
            assertNull(cleared.product.brand)
            assertEquals(3, cleared.version)
            val renamed = repo.edit(item.id, 3, ItemEdit(name = Change.Set("  내 헤드폰"))).successValue()
            assertEquals("  내 헤드폰", renamed.product.name)
            assertEquals(ValueSource.USER, renamed.product.nameSource)
            assertEquals(renamed, f.stored(ownerA, item.id))
        }
    }

    @Test fun unchangedValuesKeepTheVersionAndSources() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA()
            val same = repo.edit(item.id, 1, ItemEdit(name = Change.Set("헤드폰"), brand = Change.Set("소니"),
                categoryId = Change.Set("C026"), mediaId = Change.Clear)).successValue()
            assertEquals(1, same.version)
            assertEquals(ValueSource.AI, same.product.nameSource)
            assertEquals(ValueSource.AI, same.category.source)
            // An unchanged long extracted name is never re-validated.
            val long = f.placeA(mutationItem(++seq, name = "가".repeat(250)))
            assertEquals(1, repo.edit(long.id, 1, ItemEdit(name = Change.Set("가".repeat(250)))).successValue().version)
            // A brand that is already absent: clearing it changes nothing.
            val noBrand = f.placeA(mutationItem(++seq, brand = null))
            assertEquals(1, repo.edit(noBrand.id, 1, ItemEdit(brand = Change.Clear)).successValue().version)
        }
    }

    @Test fun purposeClearRecordsUserUnassignedAndSetShowsThePurpose() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val purpose = f.createPurpose(ownerA, "출퇴근 헤드폰")
            val item = f.placeA()
            val unassigned = repo.edit(item.id, 1, ItemEdit(purposeId = Change.Clear)).successValue()
            assertEquals(ItemPurpose(null, ValueSource.USER), unassigned.purpose)
            assertEquals(2, unassigned.version)
            assertEquals(2, repo.edit(item.id, 2, ItemEdit(purposeId = Change.Clear)).successValue().version)
            val linked = repo.edit(item.id, 2, ItemEdit(purposeId = Change.Set(purpose))).successValue()
            assertEquals(ItemPurpose(purpose, ValueSource.USER, "출퇴근 헤드폰", "CORAL", "HEART"), linked.purpose)
            assertEquals(DeletionImpact(PurposeImpact(purpose, "출퇴근 헤드폰", 1, 0)), linked.deletionImpact)
        }
    }

    @Test fun categoryOrPurposeChangeConfirmsReviewOnlyWithoutAiValuesLeft() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val review = f.placeA(mutationItem(++seq, review = ReviewStatus.PENDING))
            assertEquals(RequiredAction.CLASSIFICATION_REVIEW, review.requiredAction)
            val confirmed = repo.edit(review.id, 1, ItemEdit(categoryId = Change.Set("C024"))).successValue()
            assertEquals(ReviewStatus.CONFIRMED, confirmed.reviewStatus)
            assertEquals(ItemCategory("C024", ValueSource.USER, name = "키보드", parentId = "G003", kind = "PUBLIC"), confirmed.category)
            assertEquals(RequiredAction.NONE, confirmed.requiredAction)

            val purpose = f.createPurpose(ownerA, "AI 목적")
            val aiPurpose = f.placeA(mutationItem(++seq, review = ReviewStatus.PENDING, purpose = ItemPurpose(purpose, ValueSource.AI)))
            val stillPending = repo.edit(aiPurpose.id, 1, ItemEdit(categoryId = Change.Set("C024"))).successValue()
            assertEquals(ReviewStatus.PENDING, stillPending.reviewStatus)
            assertEquals(ReviewStatus.CONFIRMED, repo.edit(aiPurpose.id, 2, ItemEdit(purposeId = Change.Clear)).successValue().reviewStatus)

            // A name-only edit leaves the review alone.
            val named = f.placeA(mutationItem(++seq, review = ReviewStatus.PENDING))
            assertEquals(ReviewStatus.PENDING, repo.edit(named.id, 1, ItemEdit(name = Change.Set("새 이름"))).successValue().reviewStatus)
        }
    }

    @Test fun versionConflictComesBeforeStateConflict() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA()
            repo.edit(item.id, 2, ItemEdit(name = Change.Set("새"))).error().assert(ErrorKind.CONFLICT, "WISHLIST_ITEM_VERSION_CONFLICT", 1)
            val processing = f.placeA(mutationItem(++seq, status = AnalysisStatus.PROCESSING, name = null, category = ItemCategory()))
            repo.edit(processing.id, 3, ItemEdit(name = Change.Set("새"))).error().assert(ErrorKind.CONFLICT, "WISHLIST_ITEM_VERSION_CONFLICT", 1)
            repo.completeManually(processing.id, 3, ManualCompletion("새", "C026")).error()
                .assert(ErrorKind.CONFLICT, "WISHLIST_ITEM_VERSION_CONFLICT", 1)
        }
    }

    @Test fun disallowedStatesAreStateConflicts() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val processing = f.placeA(mutationItem(++seq, status = AnalysisStatus.PROCESSING, name = null, category = ItemCategory()))
            val state = "WISHLIST_ITEM_STATE_CONFLICT"
            // State is checked before the text rules.
            repo.edit(processing.id, 1, ItemEdit(name = Change.Set("a\nb"))).error().assert(ErrorKind.CONFLICT, state, 1)
            val done = f.placeA()
            repo.completeManually(done.id, 1, ManualCompletion("새", "C026")).error().assert(ErrorKind.CONFLICT, state, 1)
            repo.decideReview(done.id, 1, ReviewCommand(ReviewDecision.CONFIRM)).error().assert(ErrorKind.CONFLICT, state, 1)
            repo.reanalyze(done.id, key()).error().assert(ErrorKind.CONFLICT, state, 1)
            val archived = f.placeA(mutationItem(++seq, lifecycle = LifecycleStatus.ARCHIVED))
            repo.delete(archived.id).error().assert(ErrorKind.CONFLICT, state, 1)
            repo.edit(archived.id, 1, ItemEdit(brand = Change.Clear)).error().assert(ErrorKind.CONFLICT, state, 1)
        }
    }

    @Test fun invalidInputNamesItsFields() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA()
            val input = "INVALID_WISHLIST_ITEM_INPUT"
            fun ClientError.fields(vararg names: String) { assert(ErrorKind.VALIDATION, input); assertEquals(names.toSet(), fields) }
            repo.edit(item.id, 1, ItemEdit()).error().fields()
            repo.edit(item.id, 1, ItemEdit(name = Change.Set("한 줄\n두 줄"))).error().fields("name")
            repo.edit(item.id, 1, ItemEdit(name = Change.Set("   "))).error().fields("name")
            repo.edit(item.id, 1, ItemEdit(name = Change.Set("탭\t"), brand = Change.Set("b".repeat(201)))).error().fields("brand", "name")
            repo.edit(item.id, 1, ItemEdit(brand = Change.Set("방향‮"))).error().fields("brand")
            repo.edit(item.id, 0, ItemEdit(brand = Change.Clear)).error().fields("expectedVersion")
            repo.edit(item.id, 1, ItemEdit(categoryId = Change.Set("NOPE"), purposeId = Change.Set("x"), mediaId = Change.Set("y"))).error()
                .fields("categoryId", "mediaId", "purposeId")
            // 200 code points (surrogate pairs count once) is still valid.
            assertEquals("😀".repeat(200), repo.edit(item.id, 1, ItemEdit(brand = Change.Set("😀".repeat(200)))).successValue().product.brand)
            assertEquals(2, f.stored(ownerA, item.id)!!.version)
        }
    }

    @Test fun missingOtherOwnerDeletedAndMalformedIds() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val notFound = "WISHLIST_ITEM_NOT_FOUND"
            repo.edit(unknownId, 1, ItemEdit(brand = Change.Clear)).error().assert(ErrorKind.NOT_FOUND, notFound)
            repo.delete(unknownId).error().assert(ErrorKind.NOT_FOUND, notFound)
            repo.reanalyze(unknownId, key()).error().assert(ErrorKind.NOT_FOUND, notFound)
            repo.edit("not-a-uuid", 1, ItemEdit(brand = Change.Clear)).error().assert(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_ID")
            repo.delete("not-a-uuid").error().assert(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_ID")
            val others = f.place(ownerB, mutationItem(++seq))
            repo.edit(others.id, 1, ItemEdit(brand = Change.Clear)).error().assert(ErrorKind.NOT_FOUND, notFound)
            repo.delete(others.id).error().assert(ErrorKind.NOT_FOUND, notFound)
            val item = f.placeA()
            repo.delete(item.id).successValue()
            repo.edit(item.id, 1, ItemEdit(brand = Change.Clear)).error().assert(ErrorKind.NOT_FOUND, notFound)
            repo.decideReview(item.id, 1, ReviewCommand(ReviewDecision.DEFER)).error().assert(ErrorKind.NOT_FOUND, notFound)
            assertEquals(1, f.stored(ownerB, others.id)?.version)
        }
    }

    @Test fun linkingAReadyPhotoShowsItsDisplayUrlAndClearingRestoresTheAnalysisImage() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val analyzed = mutationItem(++seq).let { it.copy(product = it.product.copy(imageUrl = "https://img.example/a.jpg", imageSource = ValueSource.AI)) }
            val item = f.placeA(analyzed)
            val media = f.readyMedia(ownerA)
            val linked = repo.edit(item.id, 1, ItemEdit(mediaId = Change.Set(media))).successValue()
            assertEquals(2, linked.version)
            assertEquals(Triple("https://media.wishlist.invalid/display/$media", media, ValueSource.USER),
                Triple(linked.product.imageUrl, linked.product.imageMediaId, linked.product.imageSource))
            assertEquals("media:$media", linked.product.imageKey)
            assertEquals(linked, f.stored(ownerA, item.id))
            // The same photo again changes nothing.
            assertEquals(2, repo.edit(item.id, 2, ItemEdit(mediaId = Change.Set(media.uppercase()))).successValue().version)
            val cleared = repo.edit(item.id, 2, ItemEdit(mediaId = Change.Clear)).successValue()
            assertEquals(3, cleared.version)
            assertEquals(Triple("https://img.example/a.jpg", null, ValueSource.AI),
                Triple(cleared.product.imageUrl, cleared.product.imageMediaId, cleared.product.imageSource))
            // Without an analysis image, clearing leaves no image at all.
            val bare = f.placeA()
            val other = f.readyMedia(ownerA)
            repo.edit(bare.id, 1, ItemEdit(mediaId = Change.Set(other))).successValue()
            val none = repo.edit(bare.id, 2, ItemEdit(mediaId = Change.Clear)).successValue()
            assertEquals(Triple(null, null, null), Triple(none.product.imageUrl, none.product.imageMediaId, none.product.imageSource))
        }
    }

    @Test fun onlyTheOwnersReadyPhotoThatNoOtherItemUsesCanBeLinked() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val first = f.placeA()
            val second = f.placeA()
            val notAvailable = "MEDIA_NOT_AVAILABLE"
            repo.edit(first.id, 1, ItemEdit(mediaId = Change.Set(f.pendingMedia(ownerA)))).error().assert(ErrorKind.CONFLICT, notAvailable)
            repo.edit(first.id, 1, ItemEdit(mediaId = Change.Set(f.readyMedia(ownerB)))).error().assert(ErrorKind.CONFLICT, notAvailable)
            val media = f.readyMedia(ownerA)
            repo.edit(first.id, 1, ItemEdit(mediaId = Change.Set(media))).successValue()
            repo.edit(second.id, 1, ItemEdit(mediaId = Change.Set(media))).error().assert(ErrorKind.CONFLICT, notAvailable)
            // Replacing the first item's photo frees it for another item.
            repo.edit(first.id, 2, ItemEdit(mediaId = Change.Set(f.readyMedia(ownerA)))).successValue()
            assertEquals(media, repo.edit(second.id, 1, ItemEdit(mediaId = Change.Set(media))).successValue().product.imageMediaId)
            // Deleting an item frees its photo too.
            repo.delete(second.id).successValue()
            val third = f.placeA()
            assertEquals(media, repo.edit(third.id, 1, ItemEdit(mediaId = Change.Set(media))).successValue().product.imageMediaId)
        }
    }

    @Test fun manualCompletionLinksAPhoto() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA(mutationItem(++seq, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED, name = null))
            val media = f.readyMedia(ownerA)
            val done = repo.completeManually(item.id, 1, ManualCompletion("헤드폰", "C026", mediaId = Change.Set(media))).successValue()
            assertEquals(media to ValueSource.USER, done.product.imageMediaId to done.product.imageSource)
            assertEquals("https://media.wishlist.invalid/display/$media", done.product.imageUrl)
        }
    }

    @Test fun changedReferencesAreCheckedCategoryThenPurposeThenMedia() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA()
            val missing = Uuid.random().toString()
            repo.edit(item.id, 1, ItemEdit(categoryId = Change.Set(missing), purposeId = Change.Set(missing), mediaId = Change.Set(missing)))
                .error().assert(ErrorKind.CONFLICT, "CATEGORY_NOT_AVAILABLE")
            repo.edit(item.id, 1, ItemEdit(purposeId = Change.Set(missing), mediaId = Change.Set(missing)))
                .error().assert(ErrorKind.CONFLICT, "PURPOSE_NOT_AVAILABLE")
            repo.edit(item.id, 1, ItemEdit(mediaId = Change.Set(missing))).error().assert(ErrorKind.CONFLICT, "MEDIA_NOT_AVAILABLE")
            // Text rules come before references.
            repo.edit(item.id, 1, ItemEdit(name = Change.Set("\u0000"), categoryId = Change.Set(missing))).error()
                .assert(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_INPUT")
            assertEquals(1, f.stored(ownerA, item.id)!!.version)
        }
    }

    @Test fun manualCompletionRecordsUserValuesAndKeepsAnalysis() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val failed = f.placeA(mutationItem(++seq, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED,
                category = ItemCategory(missingReason = CategoryMissingReason.EXTRACTION_UNRESOLVED), failureCode = "TEMPORARY_FAILURE"))
            assertEquals(setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE, ItemAction.REANALYZE), failed.allowedActions)
            repo.completeManually(failed.id, 1, ManualCompletion("\n", "C026")).error().assert(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_INPUT")
            f.advanceSeconds(5)
            val done = repo.completeManually(failed.id, 1, ManualCompletion("헤드폰", "C026", brand = Change.Clear)).successValue()
            assertEquals(2, done.version)
            assertEquals(ValueSource.USER, done.product.nameSource)
            assertNull(done.product.brand)
            assertEquals(ItemCategory("C026", ValueSource.USER, name = "헤드폰", parentId = "G003", kind = "PUBLIC"), done.category)
            assertEquals(fakeTime + 5.seconds, done.manualCompletionAt)
            assertEquals(ReviewStatus.CONFIRMED, done.reviewStatus)
            assertEquals(ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE, "TEMPORARY_FAILURE"), done.analysis)
            assertEquals(RequiredAction.NONE, done.requiredAction)
            assertEquals(setOf(ItemAction.EDIT, ItemAction.DELETE), done.allowedActions)
            repo.completeManually(failed.id, 2, ManualCompletion("헤드폰", "C026")).error()
                .assert(ErrorKind.CONFLICT, "WISHLIST_ITEM_STATE_CONFLICT", 2)
            // Same values still count as a write (the completion time is always recorded).
            val partial = f.placeA(mutationItem(++seq, status = AnalysisStatus.PARTIAL, review = ReviewStatus.NOT_REQUIRED,
                category = ItemCategory(missingReason = CategoryMissingReason.AI_ABSTAINED)))
            assertEquals(2, repo.completeManually(partial.id, 1, ManualCompletion("헤드폰", "C024")).successValue().version)
        }
    }

    @Test fun reviewDecisionSavesTheCardDraft() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val purpose = f.createPurpose(ownerA, "출퇴근")
            val first = f.placeA(mutationItem(++seq, review = ReviewStatus.PENDING))
            assertTrue(ItemAction.REVIEW in first.allowedActions)
            val confirmed = repo.decideReview(first.id, 1, ReviewCommand(ReviewDecision.CONFIRM)).successValue()
            assertEquals(ReviewStatus.CONFIRMED to RequiredAction.NONE, confirmed.reviewStatus to confirmed.requiredAction)
            assertEquals(ValueSource.AI, confirmed.category.source)
            assertFalse(ItemAction.REVIEW in confirmed.allowedActions)
            val second = f.placeA(mutationItem(++seq, review = ReviewStatus.PENDING))
            val deferred = repo.decideReview(second.id, 1, ReviewCommand(ReviewDecision.DEFER, Change.Set("C024"), Change.Set(purpose))).successValue()
            assertEquals(ReviewStatus.DEFERRED, deferred.reviewStatus)
            assertEquals("C024" to ValueSource.USER, deferred.category.id to deferred.category.source)
            assertEquals(purpose to ValueSource.USER, deferred.purpose.id to deferred.purpose.source)
            val third = f.placeA(mutationItem(++seq, review = ReviewStatus.PENDING, purpose = ItemPurpose(purpose, ValueSource.AI)))
            val unassigned = repo.decideReview(third.id, 1, ReviewCommand(ReviewDecision.CONFIRM, purposeId = Change.Clear)).successValue()
            assertEquals(ItemPurpose(null, ValueSource.USER), unassigned.purpose)
            repo.decideReview(third.id, 2, ReviewCommand(ReviewDecision.CONFIRM)).error()
                .assert(ErrorKind.CONFLICT, "WISHLIST_ITEM_STATE_CONFLICT", 2)
        }
    }

    @Test fun deleteIsRepeatableEvenWhileProcessing() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val processing = f.placeA(mutationItem(++seq, status = AnalysisStatus.PROCESSING, name = null, category = ItemCategory()))
            repo.delete(processing.id).successValue()
            repo.delete(processing.id).successValue()
            assertNull(f.stored(ownerA, processing.id))
            repo.reanalyze(processing.id, key()).error().assert(ErrorKind.NOT_FOUND, "WISHLIST_ITEM_NOT_FOUND")
        }
    }

    @Test fun reanalyzeReplaysItsKeyAndRejectsReuseOnAnotherItem() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            fun failed() = mutationItem(++seq, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED,
                failureCode = "TEMPORARY_FAILURE")
            val x = f.placeA(failed())
            val y = f.placeA(failed())
            val k = key()
            repo.reanalyze(x.id, "not-a-key").error().assert(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
            val started = repo.reanalyze(x.id, k).successValue()
            assertEquals(2, started.version)
            assertEquals(ItemAnalysis(AnalysisStatus.PROCESSING), started.analysis)
            assertEquals(RequiredAction.ANALYSIS_IN_PROGRESS, started.requiredAction)
            assertEquals("헤드폰", started.product.name)
            // Replay comes before the state check: PROCESSING now, still the same success.
            assertEquals(started, repo.reanalyze(x.id, k.uppercase()).successValue())
            repo.reanalyze(y.id, k).error().assert(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
            repo.reanalyze(x.id, key()).error().assert(ErrorKind.CONFLICT, "WISHLIST_ITEM_STATE_CONFLICT", 2)
            repo.delete(x.id).successValue()
            repo.reanalyze(x.id, k).error().assert(ErrorKind.NOT_FOUND, "WISHLIST_ITEM_NOT_FOUND")
        }
    }

    @Test fun reanalyzeIsLimitedToTenPerMinutePerOwner() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val items = (1..12).map {
                f.placeA(mutationItem(++seq, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED))
            }
            items.take(10).forEachIndexed { i, item -> if (i == 5) f.advanceSeconds(20); repo.reanalyze(item.id, key()).successValue() }
            f.advanceSeconds(10)
            val limited = repo.reanalyze(items[10].id, key()).error()
            limited.assert(ErrorKind.RATE_LIMITED, "WISHLIST_ITEM_REANALYSIS_RATE_LIMITED")
            assertEquals(30L, limited.retryAfterSeconds)
            // Another owner has its own budget.
            val others = f.place(ownerB, mutationItem(++seq, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED))
            f.advanceSeconds(30)
            repo.reanalyze(items[10].id, key()).successValue()
            f.repositoryFor(ownerB).reanalyze(others.id, key()).successValue()
        }
    }

    @Test fun singleItemResponsesCarryTheDeletionImpact() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val purpose = f.createPurpose(ownerA, "여행 캐리어")
            val x = f.placeA(mutationItem(++seq, purpose = ItemPurpose(purpose, ValueSource.USER)))
            f.placeA(mutationItem(++seq, purpose = ItemPurpose(purpose, ValueSource.USER)))
            val edited = repo.edit(x.id, 1, ItemEdit(brand = Change.Clear)).successValue()
            assertEquals(DeletionImpact(PurposeImpact(purpose, "여행 캐리어", 2, 1)), edited.deletionImpact)
            val plain = f.placeA()
            assertEquals(DeletionImpact(null), repo.edit(plain.id, 1, ItemEdit(brand = Change.Clear)).successValue().deletionImpact)
            assertEquals(DeletionImpact(PurposeImpact(purpose, "여행 캐리어", 3, 2)),
                repo.edit(plain.id, 2, ItemEdit(purposeId = Change.Set(purpose))).successValue().deletionImpact)
        }
    }

    @Test fun staleSessionMutationNotPublished() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val item = f.placeA()
            assertEquals(ErrorKind.SESSION_CHANGED,
                f.switchingDuring(ownerB) { repo.edit(item.id, 1, ItemEdit(brand = Change.Clear)) }.error().kind)
            // A command made for the previous snapshot is never sent for the new account.
            f.repositoryFor(ownerA)
            val before = f.snapshot()
            f.repositoryFor(ownerB)
            val snapshotRepo = f.snapshotRepository() as SnapshotItemMutationRepository
            val other = f.placeA()
            assertEquals(ErrorKind.SESSION_CHANGED, snapshotRepo.edit(other.id, 1, ItemEdit(brand = Change.Clear), before).error().kind)
            assertEquals(ErrorKind.SESSION_CHANGED, snapshotRepo.delete(other.id, before).error().kind)
            assertEquals(ErrorKind.SESSION_CHANGED, snapshotRepo.reanalyze(other.id, key(), before).error().kind)
            assertEquals(ErrorKind.SESSION_CHANGED,
                snapshotRepo.completeManually(other.id, 1, ManualCompletion("a", "C026"), before).error().kind)
            assertEquals(ErrorKind.SESSION_CHANGED,
                snapshotRepo.decideReview(other.id, 1, ReviewCommand(ReviewDecision.CONFIRM), before).error().kind)
            assertEquals(other, f.stored(ownerA, other.id)?.copy(deletionImpact = null))
        }
    }
}

private class FakeMutationFixture : ItemMutationContractFixture {
    var now: Instant = fakeTime
    val session = MutableAuthSession()
    val store = FakeStore(session, Clock { now }, IdGenerator { Uuid.random().toString() })
    val repo = FakeItemMutationRepository(store)

    override suspend fun repositoryFor(ownerId: String): ItemMutationRepository {
        if (session.state.value.accountId != ownerId) session.changeAccount(ownerId)
        return repo
    }
    override fun snapshot() = session.state.value
    override fun snapshotRepository(): ItemMutationRepository = repo

    private suspend fun <T> asOwner(ownerId: String, block: suspend () -> T): T {
        val previous = session.state.value.accountId
        if (previous != ownerId) session.changeAccount(ownerId)
        return block().also { if (previous != null && previous != ownerId) session.changeAccount(previous) }
    }

    override suspend fun place(ownerId: String, item: WishlistItem) = asOwner(ownerId) { store.putItem(item).successValue() }
    override suspend fun stored(ownerId: String, id: String) = asOwner(ownerId) { (store.get(id) as? ClientResult.Success)?.value }
    override suspend fun createPurpose(ownerId: String, name: String) = asOwner(ownerId) {
        store.createPurpose(PurposeCommand(name, null, "coral", "heart"), Uuid.random().toString()).successValue().purpose.id
    }
    override suspend fun readyMedia(ownerId: String) = asOwner(ownerId) { store.readyMedia() }
    override suspend fun pendingMedia(ownerId: String) = asOwner(ownerId) { store.pendingMedia() }
    override fun advanceSeconds(seconds: Long) { now += seconds.seconds }

    // The store waits before its session gate; the switch lands during that wait.
    override suspend fun <T> switchingDuring(to: String, call: suspend () -> ClientResult<T>): ClientResult<T> = coroutineScope {
        val apis = listOf(ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08)
        apis.forEach { store.delayNext(it, 100) }
        val pending = async { call() }
        delay(50)
        session.changeAccount(to)
        pending.await().also { apis.forEach { store.delayNext(it, 0) } }
    }
}

/** The client session plus a Remote stack whose MockEngine serves [ScriptedItemMutationServer]. */
private class RemoteMutationFixture : ItemMutationContractFixture {
    var now: Instant = fakeTime
    val server = ScriptedItemMutationServer(Clock { now })
    val session = MutableAuthSession()
    private val tokens = object : AuthTokenProvider {
        override suspend fun getToken(snapshot: SessionSnapshot, forceRefresh: Boolean): ClientResult<String> =
            ClientResult.Success("token-${snapshot.accountId}")
    }
    val repo = RemoteItemMutationRepository(session, transportOf(session, tokens, server.engine))

    override suspend fun repositoryFor(ownerId: String): ItemMutationRepository {
        if (session.state.value.accountId != ownerId) session.changeAccount(ownerId)
        return repo
    }
    override fun snapshot() = session.state.value
    override fun snapshotRepository(): ItemMutationRepository = repo

    override suspend fun place(ownerId: String, item: WishlistItem) = server.asOwner(ownerId) { server.store.putItem(item).successValue() }
    override suspend fun stored(ownerId: String, id: String) = server.asOwner(ownerId) { (server.store.get(id) as? ClientResult.Success)?.value }
    override suspend fun createPurpose(ownerId: String, name: String) = server.asOwner(ownerId) {
        server.store.createPurpose(PurposeCommand(name, null, "coral", "heart"), Uuid.random().toString()).successValue().purpose.id
    }
    override suspend fun readyMedia(ownerId: String) = server.asOwner(ownerId) { server.store.readyMedia() }
    override suspend fun pendingMedia(ownerId: String) = server.asOwner(ownerId) { server.store.pendingMedia() }
    override fun advanceSeconds(seconds: Long) { now += seconds.seconds }

    override suspend fun <T> switchingDuring(to: String, call: suspend () -> ClientResult<T>): ClientResult<T> {
        server.beforeRespond = { session.changeAccount(to) }
        return call()
    }

    override suspend fun close() = server.engine.close()
}

class FakeItemMutationContractTest : ItemMutationContractTest() {
    override fun createFixture(): ItemMutationContractFixture = FakeMutationFixture()
}

class RemoteItemMutationContractTest : ItemMutationContractTest() {
    override fun createFixture(): ItemMutationContractFixture = RemoteMutationFixture()
}
