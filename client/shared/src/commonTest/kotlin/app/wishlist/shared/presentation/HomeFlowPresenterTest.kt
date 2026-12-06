@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package app.wishlist.shared.presentation

import app.wishlist.shared.core.ApiId
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.Clock
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.MutableAuthSession
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.data.fake.FakeHomeRepository
import app.wishlist.shared.data.fake.FakeItemMutationRepository
import app.wishlist.shared.data.fake.FakeItemRepository
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.data.fake.fakeTime
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.domain.CategoryRef
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.JpegFixtures
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.AnalysisStatus
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.model.ItemAnalysis
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ItemPage
import app.wishlist.shared.model.ManualCompletion
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaStatus
import app.wishlist.shared.model.RequiredAction
import app.wishlist.shared.model.ReviewCommand
import app.wishlist.shared.model.ReviewDecision
import app.wishlist.shared.model.ReviewStatus
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.repository.GetItemRepository
import app.wishlist.shared.repository.HomeKind
import app.wishlist.shared.repository.HomeRepository
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import app.wishlist.shared.repository.homeItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

private const val OWNER_A = "00000000-0000-4000-8000-00000000000a"
private const val OWNER_B = "00000000-0000-4000-8000-00000000000b"
private val REVIEW = HomeActionGroup.CLASSIFICATION_REVIEW

/**
 * The Fake HOME-02 behind a recorder: every call is logged. [gate] holds a call before it reaches the
 * Fake (a failNext set meanwhile still applies); [hold] keeps a ready answer back until completed.
 */
private class RecordingHome(private val fake: HomeRepository) : HomeRepository {
    val calls = mutableListOf<String>()
    var gate: CompletableDeferred<Unit>? = null
    var hold: CompletableDeferred<Unit>? = null
    /** Fails the read-back of the cards in front of a window (the 100-card pages). */
    var failFrontPages = false
    override suspend fun summary() = error("not used")
    override suspend fun group(group: HomeActionGroup, cursor: String?, limit: Int): ClientResult<ItemPage> {
        calls += "group:${group.name}:${if (cursor == null) "first" else "next"}:$limit"
        if (failFrontPages && limit == 100) return ClientResult.Failure(ClientError(ErrorKind.NETWORK))
        gate?.await()
        return fake.group(group, cursor, limit).also { hold?.await() }
    }
    override suspend fun groupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int): ClientResult<ItemPage> {
        calls += "around:${group.name}:$before:$after"
        gate?.await()
        return fake.groupAround(group, anchor, before, after).also { hold?.await() }
    }
}

class HomeFlowPresenterTest {
    private val session = MutableAuthSession()
    private val store = FakeStore(session, Clock { fakeTime }, IdGenerator { Uuid.random().toString() })
    private val home = RecordingHome(FakeHomeRepository(store))
    private var seq = 0

    private suspend fun signIn(owner: String = OWNER_A) = session.changeAccount(owner)

    /** Places [count] REVIEW items; returns their ids newest first (the group order). */
    private suspend fun placeReview(count: Int): List<String> =
        (1..count).map { store.putItem(homeItem(++seq, HomeKind.REVIEW)).successValue().id }.reversed()

    private fun TestScope.presenter() = HomeFlowPresenter(home, session, StandardTestDispatcher(testScheduler))

    private val HomeFlowPresenter.ids get() = state.value.let { s -> listOfNotNull(s.current?.item?.id) + s.upcoming.map { it.item.id } }
    private val HomeFlowPresenter.counter get() = state.value.position to state.value.total

    @Test
    fun startShowsFirstWithStackOfTwo() = runTest {
        signIn()
        val items = placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(REVIEW, s.group)
        assertEquals(HomeFlowPhase.ACTIVE, s.phase)
        assertEquals(items, p.ids)
        assertEquals(items.drop(1), s.upcoming.map { it.item.id })
        assertEquals(1 to 3, p.counter)
        assertEquals(0, s.passed)
        assertNull(s.error)
        assertEquals(false, s.refreshing)
        assertEquals(listOf("group:CLASSIFICATION_REVIEW:first:20"), home.calls)
        p.close()
    }

    @Test
    fun passAdvancesAndCounts() = runTest {
        signIn()
        val items = placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass()
        advanceUntilIdle()
        assertEquals(items.drop(1), p.ids)
        assertEquals(2 to 3, p.counter)
        assertEquals(1, p.state.value.passed)
        assertEquals(HomeFlowPhase.ACTIVE, p.state.value.phase)
        // A temporary pass saves nothing and reads nothing.
        assertEquals(1, home.calls.size)
        p.close()
    }

    @Test
    fun lastPassEndsDone() = runTest {
        signIn()
        placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        repeat(3) { p.pass(); advanceUntilIdle() }
        val s = p.state.value
        assertEquals(HomeFlowPhase.DONE, s.phase)
        assertNull(s.current)
        assertEquals(emptyList(), s.upcoming)
        assertEquals(3, s.passed)
        assertEquals(3 to 3, p.counter)
        // Passing on the summary does nothing.
        p.pass()
        advanceUntilIdle()
        assertEquals(3, p.state.value.passed)
        p.close()
    }

    @Test
    fun startFromAnchorCountsFromThere() = runTest {
        signIn()
        val items = placeReview(5)
        val anchor = store.homeGroup(REVIEW, null, 20).successValue().anchorCursors.getValue(items[1])
        val p = presenter()
        p.start(REVIEW, anchor)
        advanceUntilIdle()
        assertEquals(items[1], p.state.value.current?.item?.id)
        assertEquals(items.subList(2, 4), p.state.value.upcoming.map { it.item.id })
        assertEquals(1 to 4, p.counter)
        assertEquals(0, p.state.value.passed)
        p.pass()
        advanceUntilIdle()
        assertEquals(2 to 4, p.counter)
        p.restart()
        advanceUntilIdle()
        assertEquals(items[0], p.state.value.current?.item?.id)
        assertEquals(1 to 5, p.counter)
        assertEquals(0, p.state.value.passed)
        assertEquals(listOf("around:CLASSIFICATION_REVIEW:20:20", "group:CLASSIFICATION_REVIEW:first:20"), home.calls)
        p.close()
    }

    @Test
    fun restartClearsOnlySession() = runTest {
        signIn()
        val items = placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        assertEquals(3 to 3, p.counter)
        p.restart()
        advanceUntilIdle()
        assertEquals(items, p.ids)
        assertEquals(1 to 3, p.counter)
        assertEquals(0, p.state.value.passed)
        // Only reads reached the backend, and the group is as it was.
        assertEquals(listOf("group:CLASSIFICATION_REVIEW:first:20", "group:CLASSIFICATION_REVIEW:first:20"), home.calls)
        assertEquals(items, store.homeGroup(REVIEW, null, 20).successValue().items.map { it.id })
        p.close()
    }

    @Test
    fun foregroundKeepsCurrentByAnchor() = runTest {
        signIn()
        val items = placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        // Saved elsewhere meanwhile: newer than every card, so it lands in front.
        val newer = placeReview(1).single()
        p.foreground()
        advanceUntilIdle()
        assertEquals(items.drop(1), p.ids)
        assertEquals(2 to 3, p.counter)
        assertEquals(1, p.state.value.passed)
        assertEquals(false, p.state.value.refreshing)
        assertEquals(false, newer in p.ids)
        assertEquals(listOf("group:CLASSIFICATION_REVIEW:first:20", "around:CLASSIFICATION_REVIEW:20:20"), home.calls)
        p.close()
    }

    @Test
    fun foregroundFallbackSkipsPassed() = runTest {
        signIn()
        val items = placeReview(5)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        // The current card was handled elsewhere: the window falls back to the next older one.
        store.delete(items[2]).successValue()
        p.foreground()
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.ACTIVE, p.state.value.phase)
        assertNull(p.state.value.error)
        assertEquals(items.drop(3), p.ids)
        assertEquals(3 to 4, p.counter)
        assertEquals(2, p.state.value.passed)
        // Nothing older is left: the fallback is a newer card this session passed, so the flow ends.
        store.delete(items[3]).successValue()
        store.delete(items[4]).successValue()
        p.foreground()
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.DONE, p.state.value.phase)
        assertEquals(emptyList(), p.ids)
        assertEquals(2 to 2, p.counter)
        assertEquals(2, p.state.value.passed)
        p.close()
    }

    @Test
    fun appendsNextPageNearEnd() = runTest {
        signIn()
        val items = placeReview(25)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        assertEquals(1 to 25, p.counter)
        repeat(17) { p.pass(); advanceUntilIdle() }
        assertEquals(1, home.calls.size)
        // Two cards left on the page: the next one is fetched.
        p.pass(); advanceUntilIdle()
        assertEquals(listOf("group:CLASSIFICATION_REVIEW:first:20", "group:CLASSIFICATION_REVIEW:next:20"), home.calls)
        assertEquals(items.subList(18, 21), p.ids)
        assertEquals(19 to 25, p.counter)
        repeat(2) { p.pass(); advanceUntilIdle() }
        assertEquals(items[20], p.state.value.current?.item?.id)
        assertEquals(items.subList(21, 23), p.state.value.upcoming.map { it.item.id })
        assertEquals(21 to 25, p.counter)
        assertEquals(2, home.calls.size)
        p.close()
    }

    @Test
    fun foregroundFailureKeepsQueue() = runTest {
        signIn()
        val items = placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        store.failNext(ApiId.HOME_02, ClientError(ErrorKind.NETWORK))
        val gate = CompletableDeferred<Unit>().also { home.gate = it }
        p.foreground()
        advanceUntilIdle()
        assertEquals(true, p.state.value.refreshing)
        gate.complete(Unit)
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(HomeFlowPhase.ACTIVE, s.phase)
        assertEquals(items.drop(1), p.ids)
        assertEquals(2 to 3, p.counter)
        assertEquals(1, s.passed)
        assertNull(s.error)
        assertEquals(false, s.refreshing)
        p.close()
    }

    @Test
    fun appendFailureKeepsQueueAndRetriesOnNextPass() = runTest {
        signIn()
        val items = placeReview(25)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        repeat(17) { p.pass(); advanceUntilIdle() }
        store.failNext(ApiId.HOME_02, ClientError(ErrorKind.NETWORK))
        p.pass(); advanceUntilIdle()
        assertEquals(HomeFlowPhase.ACTIVE, p.state.value.phase)
        assertNull(p.state.value.error)
        assertEquals(items.subList(18, 20), p.ids)
        assertEquals(19 to 25, p.counter)
        // The next signal (a pass near the end) reads the page again.
        p.pass(); advanceUntilIdle()
        assertEquals(items.subList(19, 22), p.ids)
        assertEquals(20 to 25, p.counter)
        assertEquals(listOf("group:CLASSIFICATION_REVIEW:first:20", "group:CLASSIFICATION_REVIEW:next:20", "group:CLASSIFICATION_REVIEW:next:20"), home.calls)
        p.close()
    }

    @Test
    fun retryAfterFailedNextPageOnEmptyQueue() = runTest {
        signIn()
        val items = placeReview(22)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        repeat(17) { p.pass(); advanceUntilIdle() }
        val gate = CompletableDeferred<Unit>().also { home.gate = it }
        p.pass(); advanceUntilIdle() // the next page is read and held
        p.pass(); advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        assertEquals(HomeFlowPhase.LOADING, p.state.value.phase)
        assertNull(p.state.value.current)
        store.failNext(ApiId.HOME_02, ClientError(ErrorKind.NETWORK))
        home.gate = null
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.ERROR, p.state.value.phase)
        assertEquals(ClientError(ErrorKind.NETWORK), p.state.value.error)
        p.retry()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(HomeFlowPhase.ACTIVE, s.phase)
        assertNull(s.error)
        assertEquals(items.drop(20), p.ids)
        assertEquals(21 to 22, p.counter)
        assertEquals(20, s.passed)
        p.close()
    }

    @Test
    fun appendKeepsNewerItemsExcludedByForeground() = runTest {
        signIn()
        val items = placeReview(60)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        // Saved elsewhere meanwhile: in front of the current card, so this session never shows it.
        val newer = placeReview(1).single()
        p.foreground()
        advanceUntilIdle()
        assertEquals(2 to 60, p.counter)
        // The window holds 20 cards after the current one; passing down to the stack reads the next page.
        repeat(19) { p.pass(); advanceUntilIdle() }
        assertEquals("group:CLASSIFICATION_REVIEW:next:20", home.calls.last())
        assertEquals(items[20], p.state.value.current?.item?.id)
        assertEquals(21 to 60, p.counter)
        assertEquals(false, newer in p.ids)
        p.close()
    }

    @Test
    fun foregroundCountsNewerItemsOutsideTheWindow() = runTest {
        signIn()
        val items = placeReview(60)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        repeat(30) { p.pass(); advanceUntilIdle() }
        assertEquals(31 to 60, p.counter)
        // Saved elsewhere: more than 20 cards in front of the current one, so outside the window.
        val newer = placeReview(1).single()
        home.calls.clear()
        p.foreground()
        advanceUntilIdle()
        assertEquals(items[30], p.state.value.current?.item?.id)
        assertEquals(31 to 60, p.counter)
        // The cards in front beyond the window are read back once (11 of them in one page of 100).
        assertEquals(listOf("around:CLASSIFICATION_REVIEW:20:20", "group:CLASSIFICATION_REVIEW:next:100"), home.calls)
        repeat(29) { p.pass(); advanceUntilIdle() }
        assertEquals(60 to 60, p.counter)
        assertEquals(false, newer in p.ids)
        p.close()
    }

    @Test
    fun failedFrontReadBackKeepsTheQueue() = runTest {
        signIn()
        val items = placeReview(60)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        repeat(30) { p.pass(); advanceUntilIdle() }
        placeReview(1)
        home.failFrontPages = true
        p.foreground()
        advanceUntilIdle()
        // The window still lands; without the read-back this session's ids stand in for the cards in front.
        assertEquals(HomeFlowPhase.ACTIVE, p.state.value.phase)
        assertNull(p.state.value.error)
        assertEquals(items[30], p.state.value.current?.item?.id)
        assertEquals(31 to 61, p.counter)
        p.close()
    }

    @Test
    fun appendWithoutForegroundKeepsTheTotal() = runTest {
        signIn()
        val items = placeReview(60)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        // Saved elsewhere with no foreground: the next page must not count it in front.
        placeReview(1)
        repeat(18) { p.pass(); advanceUntilIdle() }
        assertEquals("group:CLASSIFICATION_REVIEW:next:20", home.calls.last())
        assertEquals(items[19], p.state.value.current?.item?.id)
        assertEquals(20 to 60, p.counter)
        p.close()
    }

    @Test
    fun foregroundWindowNextCursorAppendsPage() = runTest {
        signIn()
        val items = placeReview(45)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.pass(); advanceUntilIdle()
        // The window around the 2nd card: 1 in front, 20 after, so it ends with a next cursor.
        p.foreground()
        advanceUntilIdle()
        assertEquals(2 to 45, p.counter)
        repeat(19) { p.pass(); advanceUntilIdle() }
        assertEquals(listOf("group:CLASSIFICATION_REVIEW:first:20", "around:CLASSIFICATION_REVIEW:20:20", "group:CLASSIFICATION_REVIEW:next:20"), home.calls)
        assertEquals(items.subList(20, 23), p.ids)
        repeat(2) { p.pass(); advanceUntilIdle() }
        assertEquals(items[22], p.state.value.current?.item?.id)
        assertEquals(items.subList(23, 25), p.state.value.upcoming.map { it.item.id })
        assertEquals(23 to 45, p.counter)
        assertEquals(3, home.calls.size)
        p.close()
    }

    @Test
    fun emptyGroupIsDone() = runTest {
        signIn()
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(HomeFlowPhase.DONE, s.phase)
        assertNull(s.current)
        assertEquals(0, s.passed)
        assertEquals(0 to 0, p.counter)
        p.close()
    }

    @Test
    fun startFailureThenRetry() = runTest {
        signIn()
        val items = placeReview(2)
        store.failNext(ApiId.HOME_02, ClientError(ErrorKind.NETWORK))
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.ERROR, p.state.value.phase)
        assertEquals(ClientError(ErrorKind.NETWORK), p.state.value.error)
        assertNull(p.state.value.current)
        p.retry()
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.ACTIVE, p.state.value.phase)
        assertNull(p.state.value.error)
        assertEquals(items, p.ids)
        assertEquals(1 to 2, p.counter)
        assertEquals(2, home.calls.size)
        p.close()
    }

    @Test
    fun staleSessionFlowDropped() = runTest {
        signIn()
        placeReview(3)
        val p = presenter()
        p.pass() // nothing started yet
        val gate = CompletableDeferred<Unit>().also { home.hold = it }
        p.start(REVIEW, null)
        advanceUntilIdle()
        // A's answer is ready but held while the account changes to B.
        signIn(OWNER_B)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeFlowState(), p.state.value)
        assertEquals(1, home.calls.size)
        p.close()
    }

    @Test
    fun ignoresOtherGroups() = runTest {
        signIn()
        val p = presenter()
        p.start(HomeActionGroup.ANALYSIS_IN_PROGRESS, null)
        advanceUntilIdle()
        assertEquals(HomeFlowState(), p.state.value)
        assertEquals(emptyList(), home.calls)
        p.close()
    }

    @Test
    fun noRequestWithoutSignal() = runTest {
        signIn()
        placeReview(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        advanceTimeBy(5.hours)
        advanceUntilIdle()
        assertEquals(1, home.calls.size)
        p.close()
    }
}

private val FILL = HomeActionGroup.INFORMATION_COMPLETION
private const val PURPOSE = "22222222-2222-4222-8222-222222222222"

/** ITEM-03 over the Fake, with every requested id logged. */
private class RecordingGet(private val fake: GetItemRepository) : GetItemRepository {
    val calls = mutableListOf<String>()
    override suspend fun get(id: String): ClientResult<WishlistItem> {
        calls += id
        return fake.get(id)
    }
}

/**
 * ITEM-04/06/07/08 over the Fake, logged. [hold] keeps the next call back until completed; [script]
 * answers the next call of that API instead of the Fake (both are taken in call order, when the call starts).
 */
private class RecordingMutations(private val fake: SnapshotItemMutationRepository) : SnapshotItemMutationRepository {
    data class Call(val api: String, val id: String, val version: Int?, val body: Any?, val snapshot: SessionSnapshot)
    val calls = mutableListOf<Call>()
    private val holds = ArrayDeque<CompletableDeferred<Unit>>()
    private val scripted = mutableMapOf<String, ArrayDeque<ClientResult<WishlistItem>>>()

    fun hold(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { holds.addLast(it) }
    fun script(api: String, result: ClientResult<WishlistItem>) { scripted.getOrPut(api) { ArrayDeque() }.addLast(result) }

    private suspend fun run(call: Call, real: suspend () -> ClientResult<WishlistItem>): ClientResult<WishlistItem> {
        calls += call
        val answer = scripted[call.api]?.removeFirstOrNull()
        holds.removeFirstOrNull()?.await()
        return answer ?: real()
    }

    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = error("snapshot-bound only")
    override suspend fun delete(id: String) = error("snapshot-bound only")
    override suspend fun reanalyze(id: String, idempotencyKey: String) = error("snapshot-bound only")
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) = error("snapshot-bound only")
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) = error("snapshot-bound only")
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot) =
        run(Call("ITEM-04", id, expectedVersion, edit, expected)) { fake.edit(id, expectedVersion, edit, expected) }
    override suspend fun delete(id: String, expected: SessionSnapshot) = fake.delete(id, expected)
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot) =
        run(Call("ITEM-06", id, null, idempotencyKey, expected)) { fake.reanalyze(id, idempotencyKey, expected) }
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot) =
        run(Call("ITEM-07", id, expectedVersion, completion, expected)) { fake.completeManually(id, expectedVersion, completion, expected) }
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        run(Call("ITEM-08", id, expectedVersion, command, expected)) { fake.decideReview(id, expectedVersion, command, expected) }
}

/** C8: the flow saves (ITEM-08 review decisions, ITEM-07/04 completion with a photo, ITEM-06). */
class HomeFlowSavingTest {
    private val session = MutableAuthSession()
    private val store = FakeStore(session, Clock { fakeTime }, IdGenerator { Uuid.random().toString() })
    private val home = RecordingHome(FakeHomeRepository(store))
    private val gets = RecordingGet(FakeItemRepository(store))
    private val mutations = RecordingMutations(FakeItemMutationRepository(store))
    private val uploads = Script<MediaAsset> { ClientResult.Failure(ClientError(ErrorKind.SERVER)) }
    private val photo = PhotoBytes(JpegFixtures.jpeg(width = 8, height = 6))
    private var seq = 0
    private var keys = 0
    private var uploadsCancelled = 0

    private fun key(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
    private fun ready(id: String) = MediaAsset(id, MediaStatus.READY, 100, 8, 6, null, "https://media.example/$id")

    private suspend fun signIn(owner: String = OWNER_A) = session.changeAccount(owner)

    /** Places [count] items of [kind]; returns their ids newest first (the group order). */
    private suspend fun place(count: Int, kind: HomeKind = HomeKind.REVIEW, change: (WishlistItem) -> WishlistItem = { it }): List<String> =
        (1..count).map { store.putItem(change(homeItem(++seq, kind))).successValue().id }.reversed()

    private fun TestScope.presenter() = HomeFlowPresenter(
        home, session, StandardTestDispatcher(testScheduler),
        items = gets, mutations = mutations,
        uploadPhoto = { _, snapshot ->
            try { uploads.next(snapshot) } catch (e: CancellationException) { uploadsCancelled++; throw e }
        },
        ids = IdGenerator { key(++keys) },
        // Stands in for the runtime's scope: decisions outlive the Presenter (not backgroundScope, which
        // advanceUntilIdle does not run).
        decisions = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
    )

    private val HomeFlowPresenter.ids get() = state.value.let { s -> listOfNotNull(s.current?.item?.id) + s.upcoming.map { it.item.id } }
    private val HomeFlowPresenter.counter get() = state.value.position to state.value.total
    private val HomeFlowPresenter.fill get() = checkNotNull(state.value.fill)

    private fun failure(kind: ErrorKind, code: String? = null) = ClientResult.Failure(ClientError(kind, code))

    // --- 분류·목적 확인 ---------------------------------------------------------------------------

    @Test
    fun confirmSendsTheCardDraftAndLeavesAtOnce() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        val purpose = PurposeRef(PURPOSE, "출근길", "coral", "music")
        p.changeCategory("C024", "키보드")
        p.changePurpose(purpose)
        advanceUntilIdle()
        assertEquals(FlowCardDraft(Change.Set(CategoryRef("C024", "키보드")), Change.Set(purpose)), p.state.value.current?.draft)
        val first = store.get(items[0]).successValue()
        mutations.script("ITEM-08", ClientResult.Success(first.copy(version = 2, reviewStatus = ReviewStatus.CONFIRMED, requiredAction = RequiredAction.NONE)))
        val sending = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        // Optimistic: the card left at once while ITEM-08 is on its way.
        assertEquals(items.drop(1), p.ids)
        assertEquals(2 to 3, p.counter)
        assertEquals(1, p.state.value.passed)
        assertEquals(0, p.state.value.confirmed)
        assertEquals(
            RecordingMutations.Call("ITEM-08", items[0], 1, ReviewCommand(ReviewDecision.CONFIRM, Change.Set("C024"), Change.Set(PURPOSE)), session.state.value),
            mutations.calls.single(),
        )
        sending.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, p.state.value.confirmed)
        assertEquals(2 to 3, p.counter)
        assertNull(p.state.value.notice)
        p.close()
    }

    @Test
    fun deferUnlinksThePurposeAndTheSummaryCountsDecisions() = runTest {
        signIn()
        place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.changePurpose(null)
        p.defer()
        advanceUntilIdle()
        p.confirm()
        advanceUntilIdle()
        assertEquals(listOf(ReviewCommand(ReviewDecision.DEFER, purposeId = Change.Clear), ReviewCommand(ReviewDecision.CONFIRM)), mutations.calls.map { it.body })
        val s = p.state.value
        assertEquals(HomeFlowPhase.DONE, s.phase)
        assertEquals(1 to 1, s.confirmed to s.deferred)
        assertEquals(0, s.skipped)
        assertEquals(2, s.passed)
        assertEquals(2 to 2, p.counter)
        // Both left the group on the server.
        assertEquals(emptyList(), store.homeGroup(REVIEW, null, 20).successValue().items)
        p.close()
    }

    /** Review Focus: a failed decision brings its card back to the front (one publication), with its draft and a notice. */
    @Test
    fun confirmFailureReturnsCard() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.changeCategory("C024", "키보드")
        mutations.script("ITEM-08", failure(ErrorKind.NETWORK))
        val first = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        p.confirm() // another card: both decisions are in flight at once, the second one lands
        advanceUntilIdle()
        assertEquals(listOf(items[2]), p.ids)
        assertEquals(3 to 3, p.counter)
        assertEquals(1, p.state.value.confirmed)

        val published = mutableListOf<HomeFlowState>()
        val watch = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.state.collect { published += it } }
        first.complete(Unit)
        advanceUntilIdle()
        watch.cancel()
        val s = p.state.value
        assertEquals(listOf(items[0], items[2]), p.ids)
        assertEquals(FlowCardDraft(category = Change.Set(CategoryRef("C024", "키보드"))), s.current?.draft)
        assertEquals(2 to 3, p.counter)
        assertEquals(1, s.passed)
        assertEquals(1, s.confirmed)
        assertEquals(FlowNotice.SAVE_FAILED, s.notice)
        assertEquals(ClientError(ErrorKind.NETWORK), s.noticeError)
        // No state between "left the in-flight count" and "back in front" was ever published.
        assertTrue(published.none { it.current?.item?.id == items[2] && it.passed == 1 })

        p.consumeNotice()
        advanceUntilIdle()
        assertNull(p.state.value.notice)
        assertNull(p.state.value.noticeError)
        p.confirm()
        advanceUntilIdle()
        assertEquals(items[0], mutations.calls.last().id)
        assertEquals(ReviewCommand(ReviewDecision.CONFIRM, Change.Set("C024")), mutations.calls.last().body)
        assertEquals(2, p.state.value.confirmed)
        assertEquals(listOf(items[2]), p.ids)
        assertEquals(3 to 3, p.counter)
        p.close()
    }

    /** Review Focus: a 409 for an item already handled elsewhere drops the card silently. */
    @Test
    fun confirmConflictAlreadyDoneDrops() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        // Decided on another device meanwhile.
        store.decideReview(items[0], 1, ReviewCommand(ReviewDecision.CONFIRM)).successValue()
        p.confirm()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(items.drop(1), p.ids)
        assertNull(s.notice)
        assertEquals(0, s.confirmed)
        assertEquals(0, s.passed)
        assertEquals(1 to 2, p.counter)
        assertEquals(listOf(items[0]), gets.calls)
        assertEquals(listOf("ITEM-08"), mutations.calls.map { it.api })
        p.close()
    }

    @Test
    fun confirmConflictStillReviewableReturnsTheLatestWithTheDraft() = runTest {
        signIn()
        val items = place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.changeCategory("C024", "키보드")
        store.editItem(items[0], 1, ItemEdit(brand = Change.Set("다른 곳 브랜드"))).successValue()
        p.confirm()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(items, p.ids)
        assertEquals(2, s.current?.item?.version)
        assertEquals("다른 곳 브랜드", s.current?.item?.product?.brand)
        assertEquals(FlowCardDraft(category = Change.Set(CategoryRef("C024", "키보드"))), s.current?.draft)
        assertEquals(FlowNotice.CHANGED_ELSEWHERE, s.notice)
        assertEquals("WISHLIST_ITEM_VERSION_CONFLICT", s.noticeError?.code)
        assertEquals(1 to 2, p.counter)
        p.confirm()
        advanceUntilIdle()
        assertEquals(2, mutations.calls.last().version)
        assertEquals(1, p.state.value.confirmed)
        assertEquals(listOf(items[1]), p.ids)
        assertEquals(2 to 2, p.counter)
        p.close()
    }

    @Test
    fun aFailedDecisionOfAnItemDeletedMeanwhileIsDropped() = runTest {
        signIn()
        val items = place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        store.delete(items[0]).successValue()
        p.confirm()
        advanceUntilIdle()
        assertEquals(listOf(items[1]), p.ids)
        assertNull(p.state.value.notice)
        assertEquals(1 to 1, p.counter)
        p.close()
    }

    @Test
    fun foregroundBringsBackNeitherDecisionsInFlightNorDone() = runTest {
        signIn()
        val items = place(4)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.confirm() // lands at once
        advanceUntilIdle()
        val holding = mutations.hold()
        p.confirm() // still in flight during the foreground read
        advanceUntilIdle()
        p.foreground()
        advanceUntilIdle()
        assertEquals(items.drop(2), p.ids)
        assertEquals(3 to 4, p.counter)
        assertEquals(2, p.state.value.passed)
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, p.state.value.confirmed)
        assertEquals(items.drop(2), p.ids)
        assertEquals(3 to 4, p.counter)
        p.close()
    }

    @Test
    fun aReturnedCardStaysInFrontThroughAForeground() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        mutations.script("ITEM-08", failure(ErrorKind.SERVER))
        val failing = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>().also { home.gate = it }
        p.foreground() // the window around the second card is held
        advanceUntilIdle()
        failing.complete(Unit)
        advanceUntilIdle()
        assertEquals(items, p.ids)
        assertEquals(1 to 3, p.counter)
        home.gate = null
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(items, p.ids)
        assertEquals(1 to 3, p.counter)
        assertFalse(p.state.value.refreshing)
        // Again with the returned card in front: the window anchors on the first card that did not return.
        p.foreground()
        advanceUntilIdle()
        assertEquals(items, p.ids)
        assertEquals(1 to 3, p.counter)
        assertEquals("around:CLASSIFICATION_REVIEW:20:20", home.calls.last())
        p.close()
    }

    @Test
    fun foregroundKeepsTheReviewCardDraft() = runTest {
        signIn()
        place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.changePurpose(null)
        p.foreground()
        advanceUntilIdle()
        assertEquals(FlowCardDraft(purpose = Change.Clear), p.state.value.current?.draft)
        p.close()
    }

    @Test
    fun restartIsIgnoredWhileDecisionsAreInFlight() = runTest {
        signIn()
        val items = place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.skip()
        advanceUntilIdle()
        val holding = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        p.restart()
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.LOADING, p.state.value.phase)
        assertEquals(1, p.state.value.skipped)
        assertEquals(1, home.calls.size)
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.DONE, p.state.value.phase)
        p.restart() // the summary: now it reads the first page again
        advanceUntilIdle()
        assertEquals(listOf(items[0]), p.ids)
        assertEquals(1 to 1, p.counter)
        assertEquals(0, p.state.value.skipped)
        p.close()
    }

    /** Ruling ⚠️1: a thrown card's ITEM-08 is not cancelled when the screen closes. */
    @Test
    fun aThrowOutlivesTheClosedScreen() = runTest {
        signIn()
        val items = place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        val holding = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        p.close()
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(ReviewStatus.CONFIRMED, store.get(items[0]).successValue().reviewStatus)
        assertEquals(listOf(items[1]), store.homeGroup(REVIEW, null, 20).successValue().items.map { it.id })
        // Nothing is re-read or published for a closed screen.
        assertTrue(gets.calls.isEmpty())
    }

    @Test
    fun aFailureWhileAnotherDecisionIsInFlightThenThatOneLands() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        mutations.script("ITEM-08", failure(ErrorKind.NETWORK))
        val a = mutations.hold()
        val b = mutations.hold()
        p.confirm(); advanceUntilIdle()
        p.confirm(); advanceUntilIdle()
        assertEquals(3 to 3, p.counter)
        a.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(items[0], items[2]), p.ids)
        assertEquals(2 to 3, p.counter)
        assertEquals(FlowNotice.SAVE_FAILED, p.state.value.notice)
        b.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(items[0], items[2]), p.ids)
        assertEquals(2 to 3, p.counter)
        assertEquals(1, p.state.value.confirmed)
        p.close()
    }

    @Test
    fun aFailureWhileAnotherDecisionIsInFlightThenThatOneFailsToo() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        mutations.script("ITEM-08", failure(ErrorKind.NETWORK))
        mutations.script("ITEM-08", failure(ErrorKind.SERVER))
        val a = mutations.hold()
        val b = mutations.hold()
        p.confirm(); advanceUntilIdle()
        p.confirm(); advanceUntilIdle()
        a.complete(Unit); advanceUntilIdle()
        b.complete(Unit); advanceUntilIdle()
        // The latest failure is in front; both are left to do again.
        assertEquals(listOf(items[1], items[0], items[2]), p.ids)
        assertEquals(1 to 3, p.counter)
        assertEquals(0, p.state.value.passed)
        assertEquals(ClientError(ErrorKind.SERVER), p.state.value.noticeError)
        p.foreground(); advanceUntilIdle()
        assertEquals(listOf(items[1], items[0], items[2]), p.ids)
        assertEquals(1 to 3, p.counter)
        p.close()
    }

    @Test
    fun aReviewConflictWhoseReReadFailsComesBackAsItWas() = runTest {
        signIn()
        val items = place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        store.editItem(items[0], 1, ItemEdit(brand = Change.Set("다른 곳 브랜드"))).successValue()
        store.failNext(ApiId.ITEM_03, ClientError(ErrorKind.NETWORK))
        p.confirm()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(items, p.ids)
        assertEquals(1, s.current?.item?.version)
        assertEquals(FlowNotice.SAVE_FAILED, s.notice)
        assertEquals("WISHLIST_ITEM_VERSION_CONFLICT", s.noticeError?.code)
        assertEquals(1 to 2, p.counter)
        assertEquals(listOf(items[0]), gets.calls)
        p.close()
    }

    @Test
    fun theSummaryWaitsForDecisionsInFlight() = runTest {
        signIn()
        place(1)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        val holding = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.LOADING, p.state.value.phase)
        assertNull(p.state.value.current)
        assertEquals(1 to 1, p.counter)
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.DONE, p.state.value.phase)
        assertEquals(1, p.state.value.confirmed)
        p.close()
    }

    @Test
    fun skipIsTheOldPassAndCountsSkipped() = runTest {
        signIn()
        val items = place(3)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        p.skip()
        advanceUntilIdle()
        p.pass()
        advanceUntilIdle()
        assertEquals(listOf(items[2]), p.ids)
        assertEquals(2, p.state.value.skipped)
        assertEquals(2, p.state.value.passed)
        assertEquals(3 to 3, p.counter)
        assertTrue(mutations.calls.isEmpty())
        p.close()
    }

    @Test
    fun staleSessionDecisionDropped() = runTest {
        signIn()
        place(2)
        val p = presenter()
        p.start(REVIEW, null)
        advanceUntilIdle()
        val a = session.state.value
        mutations.script("ITEM-08", failure(ErrorKind.NETWORK))
        val holding = mutations.hold()
        p.confirm()
        advanceUntilIdle()
        signIn(OWNER_B)
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeFlowState(), p.state.value)
        assertEquals(listOf(a), mutations.calls.map { it.snapshot })
        p.close()
    }

    // --- 정보 보완 ---------------------------------------------------------------------------------

    @Test
    fun fillSaveCompletesManuallyAndMovesOn() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        assertEquals(ItemDraftRules.from(p.state.value.current!!.item), p.state.value.fill)
        p.saveFill()
        advanceUntilIdle()
        assertEquals(setOf(DraftField.NAME, DraftField.CATEGORY), p.state.value.fieldErrors)
        assertTrue(mutations.calls.isEmpty())
        p.setFillName("이어폰")
        advanceUntilIdle()
        assertEquals(setOf(DraftField.CATEGORY), p.state.value.fieldErrors)
        p.setFillCategory("C026", "헤드폰")
        val sending = mutations.hold()
        p.saveFill()
        advanceUntilIdle()
        assertTrue(p.state.value.saving)
        assertEquals(items[0], p.state.value.current?.item?.id)
        // Locked while saving.
        p.skip(); p.setFillName("바뀜"); p.reanalyze()
        advanceUntilIdle()
        assertEquals(items[0], p.state.value.current?.item?.id)
        assertEquals("이어폰", p.fill.name)
        sending.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            RecordingMutations.Call("ITEM-07", items[0], 1, ManualCompletion("이어폰", "C026"), session.state.value),
            mutations.calls.single(),
        )
        val s = p.state.value
        assertEquals(items[1], s.current?.item?.id)
        assertEquals(1, s.saved)
        assertFalse(s.saving)
        assertEquals(ItemDraftRules.from(s.current!!.item), s.fill)
        assertTrue(s.fieldErrors.isEmpty())
        assertEquals(2 to 2, p.counter)
        p.close()
    }

    @Test
    fun fillSaveWithoutManualCompletionSendsTheChangedFields() = runTest {
        signIn()
        val items = place(1, HomeKind.CATEGORY_REASSIGNMENT)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillCategory("C024", "키보드")
        p.saveFill()
        advanceUntilIdle()
        assertEquals(
            RecordingMutations.Call("ITEM-04", items[0], 1, ItemEdit(categoryId = Change.Set("C024")), session.state.value),
            mutations.calls.single(),
        )
        assertEquals(HomeFlowPhase.DONE, p.state.value.phase)
        assertEquals(1, p.state.value.saved)
        assertEquals(1 to 1, p.counter)
        p.close()
    }

    @Test
    fun fillSaveFailureKeepsTheCardAndItsDraft() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        mutations.script("ITEM-07", failure(ErrorKind.NETWORK))
        p.saveFill()
        advanceUntilIdle()
        var s = p.state.value
        assertEquals(items[0], s.current?.item?.id)
        assertEquals("이어폰", s.fill?.name)
        assertEquals(FlowNotice.SAVE_FAILED, s.notice)
        assertEquals(ClientError(ErrorKind.NETWORK), s.noticeError)
        assertFalse(s.saving)
        assertEquals(0, s.saved)
        assertEquals(1 to 2, p.counter)

        mutations.script("ITEM-07", fail(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_INPUT", fields = setOf("name")))
        p.saveFill()
        advanceUntilIdle()
        s = p.state.value
        assertEquals(setOf(DraftField.NAME), s.fieldErrors)
        assertNull(s.notice)
        mutations.script("ITEM-07", fail(ErrorKind.CONFLICT, "CATEGORY_NOT_AVAILABLE"))
        p.saveFill()
        advanceUntilIdle()
        assertEquals(setOf(DraftField.CATEGORY), p.state.value.fieldErrors)
        assertEquals(items[0], p.state.value.current?.item?.id)
        p.close()
    }

    @Test
    fun fillConflictRebasesTheDraftOrDropsAHandledCard() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        store.editItem(items[0], 1, ItemEdit(brand = Change.Set("다른 곳 브랜드"))).successValue()
        p.saveFill()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(FlowNotice.CHANGED_ELSEWHERE, s.notice)
        assertEquals(2, s.current?.item?.version)
        assertEquals(Triple("이어폰", CategoryRef("C026", "헤드폰"), "다른 곳 브랜드"), Triple(p.fill.name, p.fill.category, p.fill.brand))
        p.saveFill()
        advanceUntilIdle()
        assertEquals(2, mutations.calls.last().version)
        assertEquals(1, p.state.value.saved)
        assertEquals(items[1], p.state.value.current?.item?.id)

        // The second card was completed on another device meanwhile: it leaves without a count.
        store.completeManually(items[1], 1, ManualCompletion("다른 이름", "C026")).successValue()
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        p.saveFill()
        advanceUntilIdle()
        assertEquals(HomeFlowPhase.DONE, p.state.value.phase)
        assertEquals(1, p.state.value.saved)
        assertNull(p.state.value.notice)
        assertEquals(1 to 1, p.counter)
        p.close()
    }

    @Test
    fun aFillSaveOfAGoneItemOrOfOneThatLeftTheGroupDrops() = runTest {
        signIn()
        val items = place(3, HomeKind.NAME_MISSING) { it.copy(analysis = ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE)) }
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        store.delete(items[0]).successValue()
        p.setFillName("이어폰"); p.setFillCategory("C026", "헤드폰"); p.saveFill()
        advanceUntilIdle()
        assertEquals(listOf(items[1], items[2]), p.ids)
        assertEquals(1 to 2, p.counter)
        // Reanalyzed on another device: the 409 re-read shows it PROCESSING, out of the group.
        store.reanalyze(items[1], Uuid.random().toString()).successValue()
        p.setFillName("이어폰"); p.setFillCategory("C026", "헤드폰"); p.saveFill()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(listOf(items[2]), p.ids)
        assertEquals(1 to 1, p.counter)
        assertEquals(0, s.saved)
        assertNull(s.notice)
        assertEquals(listOf(items[1]), gets.calls)
        p.close()
    }

    @Test
    fun aReanalyzeConflictKeepsTheCardOrDropsItWhenItLeftTheGroup() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING) { it.copy(analysis = ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE)) }
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        mutations.script("ITEM-06", fail(ErrorKind.CONFLICT, "WISHLIST_ITEM_STATE_CONFLICT", currentVersion = 1))
        p.reanalyze()
        advanceUntilIdle()
        assertEquals(items[0], p.state.value.current?.item?.id)
        assertEquals(FlowNotice.REANALYZE_FAILED, p.state.value.notice)
        assertEquals("WISHLIST_ITEM_STATE_CONFLICT", p.state.value.noticeError?.code)
        assertFalse(p.state.value.reanalyzing)
        // Reanalyzed elsewhere meanwhile: ours is a STATE 409, and the re-read shows it left the group.
        store.reanalyze(items[0], Uuid.random().toString()).successValue()
        p.reanalyze()
        advanceUntilIdle()
        assertEquals(listOf(items[1]), p.ids)
        assertEquals(0, p.state.value.reanalyzed)
        assertNull(p.state.value.notice)
        assertEquals(1 to 1, p.counter)
        assertEquals(listOf(key(1), key(2)), mutations.calls.map { it.body })
        p.close()
    }

    @Test
    fun anAccountChangeCancelsTheFillPhotoUpload() = runTest {
        signIn()
        place(1, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        val upload = uploads.hold()
        p.pickFillPhoto(photo)
        advanceUntilIdle()
        assertEquals(PhotoUploadStatus.UPLOADING, assertIs<PhotoDraft.Picked>(p.fill.photo).status)
        signIn(OWNER_B)
        advanceUntilIdle()
        assertEquals(1, uploadsCancelled)
        upload.complete(ClientResult.Success(ready("m1")))
        advanceUntilIdle()
        assertEquals(HomeFlowState(), p.state.value)
        p.close()
    }

    @Test
    fun aForegroundThatReplacesTheFillCardWhileASaveRuns() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillName("이어폰"); p.setFillCategory("C026", "헤드폰")
        val card = p.state.value.current!!.item
        mutations.script("ITEM-07", ClientResult.Success(card.copy(version = 2, requiredAction = RequiredAction.NONE)))
        val sending = mutations.hold()
        p.saveFill()
        advanceUntilIdle()
        // The card is gone elsewhere meanwhile: the foreground falls back to the next card.
        store.delete(items[0]).successValue()
        p.foreground()
        advanceUntilIdle()
        assertEquals(listOf(items[1]), p.ids)
        assertEquals(ItemDraftRules.from(p.state.value.current!!.item), p.state.value.fill)
        assertTrue(p.state.value.saving)
        p.setFillName("잠김") // still locked until the sent save lands
        advanceUntilIdle()
        assertEquals("", p.fill.name)
        assertEquals(1 to 1, p.counter)
        sending.complete(Unit)
        advanceUntilIdle()
        val s = p.state.value
        assertFalse(s.saving)
        assertEquals(1, s.saved)
        assertEquals(listOf(items[1]), p.ids)
        assertEquals(ItemDraftRules.from(s.current!!.item), s.fill)
        assertEquals(2 to 2, p.counter)
        p.close()
    }

    @Test
    fun fillSaveWaitsForThePhotoUpload() = runTest {
        signIn()
        val items = place(1, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        val upload = uploads.hold()
        p.pickFillPhoto(photo)
        advanceUntilIdle()
        assertEquals(PhotoUploadStatus.UPLOADING, assertIs<PhotoDraft.Picked>(p.fill.photo).status)
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        val card = p.state.value.current!!.item
        mutations.script("ITEM-07", ClientResult.Success(card.copy(version = 2, requiredAction = RequiredAction.NONE)))
        p.saveFill()
        advanceUntilIdle()
        assertTrue(p.state.value.saving)
        assertTrue(mutations.calls.isEmpty())
        upload.complete(ClientResult.Success(ready("m1")))
        advanceUntilIdle()
        assertEquals(ManualCompletion("이어폰", "C026", mediaId = Change.Set("m1")), mutations.calls.single().body)
        assertEquals(items[0], mutations.calls.single().id)
        assertEquals(1, p.state.value.saved)
        assertEquals(HomeFlowPhase.DONE, p.state.value.phase)
        p.close()
    }

    @Test
    fun aFailedFillPhotoBlocksTheSaveAndCanBeRetriedOrReverted() = runTest {
        signIn()
        place(1, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        uploads.answer(ClientResult.Failure(ClientError(ErrorKind.TIMEOUT)))
        p.pickFillPhoto(photo)
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        advanceUntilIdle()
        assertEquals(PhotoUploadStatus.FAILED, assertIs<PhotoDraft.Picked>(p.fill.photo).status)
        p.saveFill()
        advanceUntilIdle()
        assertEquals(FlowNotice.PHOTO_FAILED, p.state.value.notice)
        assertEquals(ErrorKind.TIMEOUT, p.state.value.noticeError?.kind)
        assertFalse(p.state.value.saving)
        assertTrue(mutations.calls.isEmpty())

        val again = uploads.hold()
        p.retryFillPhoto()
        advanceUntilIdle()
        assertEquals(PhotoUploadStatus.UPLOADING, assertIs<PhotoDraft.Picked>(p.fill.photo).status)
        assertEquals(2, uploads.calls.size)
        p.revertFillPhoto()
        advanceUntilIdle()
        assertEquals(PhotoDraft.Keep, p.fill.photo)
        again.complete(ClientResult.Success(ready("m2")))
        advanceUntilIdle()
        assertEquals(PhotoDraft.Keep, p.fill.photo)
        assertEquals("이어폰", p.fill.name)
        p.close()
    }

    @Test
    fun reanalyzeMovesOnAndReusesItsKeyOnlyForTheSameAction() = runTest {
        signIn()
        val items = place(3, HomeKind.NAME_MISSING) { it.copy(analysis = ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE)) }
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        mutations.script("ITEM-06", failure(ErrorKind.NETWORK))
        p.reanalyze()
        advanceUntilIdle()
        assertEquals(FlowNotice.REANALYZE_FAILED, p.state.value.notice)
        assertEquals(ClientError(ErrorKind.NETWORK), p.state.value.noticeError)
        assertEquals(items[0], p.state.value.current?.item?.id)
        assertFalse(p.state.value.reanalyzing)
        val holding = mutations.hold()
        p.reanalyze()
        advanceUntilIdle()
        assertTrue(p.state.value.reanalyzing)
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(key(1), key(1)), mutations.calls.map { it.body })
        assertEquals(1, p.state.value.reanalyzed)
        assertEquals(items[1], p.state.value.current?.item?.id)
        assertEquals(2 to 3, p.counter)

        mutations.script("ITEM-06", ClientResult.Failure(ClientError(ErrorKind.RATE_LIMITED, "WISHLIST_ITEM_REANALYSIS_RATE_LIMITED", retryAfterSeconds = 30)))
        p.reanalyze()
        advanceUntilIdle()
        assertEquals(FlowNotice.REANALYZE_LIMITED, p.state.value.notice)
        assertEquals(30L, p.state.value.noticeError?.retryAfterSeconds)
        p.reanalyze()
        advanceUntilIdle()
        // A new card is a new action, and a 429 does not keep the key either.
        assertEquals(listOf(key(1), key(1), key(2), key(3)), mutations.calls.map { it.body })
        assertEquals(2, p.state.value.reanalyzed)
        assertEquals(items[2], p.state.value.current?.item?.id)
        p.close()
    }

    /** PR #29 review: a key kept after TIMEOUT belongs to that card version; a newer copy of the card gets a new key. */
    @Test
    fun aKeptReanalyzeKeyIsNotReusedOnceTheCardMovedOn() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING) { it.copy(analysis = ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE)) }
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        mutations.script("ITEM-06", failure(ErrorKind.TIMEOUT))
        p.reanalyze()
        advanceUntilIdle()
        assertEquals(FlowNotice.REANALYZE_FAILED, p.state.value.notice)
        val before = p.state.value.current!!.item.version
        // The timed-out reanalysis ran on the server and failed again: the card comes back retryable at a newer version.
        store.makeReanalyzable(items[0]).successValue()
        p.foreground()
        advanceUntilIdle()
        assertEquals(items[0], p.state.value.current?.item?.id)
        assertTrue(p.state.value.current!!.item.version > before)
        mutations.script("ITEM-06", failure(ErrorKind.SERVER))
        p.reanalyze()
        advanceUntilIdle()
        // Same card version: a retry of that action keeps its key.
        mutations.script("ITEM-06", failure(ErrorKind.SERVER))
        p.reanalyze()
        advanceUntilIdle()
        assertEquals(listOf(key(1), key(2), key(2)), mutations.calls.map { it.body })
        p.close()
    }

    @Test
    fun fillSummaryCountsSavedSkippedAndReanalyzed() = runTest {
        signIn()
        place(3, HomeKind.NAME_MISSING) { it.copy(analysis = ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE)) }
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        p.saveFill()
        advanceUntilIdle()
        p.skip()
        advanceUntilIdle()
        p.reanalyze()
        advanceUntilIdle()
        val s = p.state.value
        assertEquals(HomeFlowPhase.DONE, s.phase)
        assertEquals(Triple(1, 1, 1), Triple(s.saved, s.skipped, s.reanalyzed))
        assertEquals(0 to 0, s.confirmed to s.deferred)
        assertEquals(3, s.passed)
        assertEquals(3 to 3, p.counter)
        assertNull(s.fill)
        p.close()
    }

    @Test
    fun foregroundKeepsTheFillDraftOfTheSameCard() = runTest {
        signIn()
        val items = place(2, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillName("이어폰")
        store.editItem(items[0], 1, ItemEdit(brand = Change.Set("다른 곳 브랜드"))).successValue()
        p.foreground()
        advanceUntilIdle()
        assertEquals(2, p.state.value.current?.item?.version)
        assertEquals("이어폰" to "다른 곳 브랜드", p.fill.name to p.fill.brand)
        p.close()
    }

    @Test
    fun staleSessionFillSaveDropped() = runTest {
        signIn()
        place(1, HomeKind.NAME_MISSING)
        val p = presenter()
        p.start(FILL, null)
        advanceUntilIdle()
        p.setFillName("이어폰")
        p.setFillCategory("C026", "헤드폰")
        val holding = mutations.hold()
        p.saveFill()
        advanceUntilIdle()
        signIn(OWNER_B)
        holding.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeFlowState(), p.state.value)
        p.close()
    }
}
