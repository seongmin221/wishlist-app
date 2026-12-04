@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.wishlist.shared.presentation

import app.cash.turbine.test
import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.MutableAuthSession
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.model.itemFixture
import app.wishlist.shared.repository.GetItemRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.assertIs
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.domain.CategoryRef
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.JpegFixtures
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import app.wishlist.shared.domain.PreparedPhoto
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.AnalysisStatus
import app.wishlist.shared.model.CategoryMissingReason
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.DeletionImpact
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.ItemCategory
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ManualCompletion
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaStatus
import app.wishlist.shared.model.ProductSnapshot
import app.wishlist.shared.model.PurposeImpact
import app.wishlist.shared.model.RequiredAction
import app.wishlist.shared.model.ReviewCommand
import app.wishlist.shared.model.ValueSource
import app.wishlist.shared.repository.SnapshotItemMutationRepository

/** Scripted ITEM-03 repository: every call waits until the test answers it. */
private class ScriptedGetRepository : GetItemRepository {
    inner class Call(val id: String) {
        val response = CompletableDeferred<ClientResult<WishlistItem>>()
        var cancelled = false
        var dispatcher: CoroutineDispatcher? = null
        fun succeed(item: WishlistItem) = response.complete(ClientResult.Success(item))
        fun fail(kind: ErrorKind) = response.complete(ClientResult.Failure(ClientError(kind)))
    }

    val calls = mutableListOf<Call>()

    /** A repository that ignores cancellation and answers late (exercises the publish guards). */
    var ignoreCancellation = false

    /** Runs inside the call before it waits for the scripted response. */
    var onCall: suspend (Call) -> Unit = {}

    override suspend fun get(id: String): ClientResult<WishlistItem> {
        val call = Call(id).also { calls += it }
        call.dispatcher = currentCoroutineContext()[CoroutineDispatcher]
        onCall(call)
        return try {
            if (ignoreCancellation) withContext(NonCancellable) { call.response.await() } else call.response.await()
        } catch (e: CancellationException) {
            call.cancelled = true
            throw e
        }
    }
}

/**
 * Models a cross-thread race deterministically: [value] (what withCurrent and the Presenter's
 * checks read) changes at once, but collectors observe the change only when the test calls
 * [deliver]. Commit gating is the real [MutableAuthSession]'s.
 */
private class LaggingSession : AuthSession {
    val real = MutableAuthSession()
    private val observed = MutableStateFlow(real.state.value)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val state: StateFlow<SessionSnapshot> = object : StateFlow<SessionSnapshot> {
        override val value: SessionSnapshot get() = real.state.value
        override val replayCache: List<SessionSnapshot> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<SessionSnapshot>): Nothing = observed.collect(collector)
    }

    fun deliver() {
        observed.value = real.state.value
    }

    override suspend fun <T> withCurrent(
        snapshot: SessionSnapshot,
        operation: suspend () -> ClientResult<T>,
    ): ClientResult<T> = real.withCurrent(snapshot, operation)
}

class ItemDetailPresenterTest {
    private val itemId = "00000000-0000-4000-8000-000000000001"
    private val otherId = "00000000-0000-4000-8000-000000000002"
    private val item = itemFixture().copy(id = itemId)
    private val refreshed = item.copy(version = 2)
    private val other = itemFixture(name = "다른 상품").copy(id = otherId)

    private val repository = ScriptedGetRepository()
    private val session = MutableAuthSession()
    private val presenters = mutableListOf<ItemDetailPresenter>()

    private fun TestScope.newPresenter(): ItemDetailPresenter =
        ItemDetailPresenter(repository, session, StandardTestDispatcher(testScheduler)).also { presenters += it }

    private fun TestScope.signedIn(account: String = "account-a"): ItemDetailPresenter {
        launch { session.changeAccount(account) }
        advanceUntilIdle()
        return newPresenter()
    }

    @AfterTest fun closePresenters() = presenters.forEach { it.close() }

    private fun loaded(item: WishlistItem) = ItemDetailState(item = item, loading = false, error = null)
    private fun failed(kind: ErrorKind, item: WishlistItem? = null) =
        ItemDetailState(item = item, loading = false, error = ClientError(kind))

    // --- Load and retry ---------------------------------------------------------------------------

    @Test fun initial_then_loading_then_item() = runTest {
        val presenter = signedIn()
        presenter.state.test {
            assertEquals(ItemDetailState.Initial, awaitItem())
            presenter.load(itemId)
            assertEquals(ItemDetailState(item = null, loading = true, error = null), awaitItem())
            repository.calls.single().succeed(item)
            assertEquals(loaded(item), awaitItem())
        }
        assertEquals(listOf(itemId), repository.calls.map { it.id })
    }

    @Test fun error_then_retry_then_item() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[0].fail(ErrorKind.NETWORK)
        advanceUntilIdle()
        assertEquals(failed(ErrorKind.NETWORK), presenter.state.value)

        presenter.retry()
        advanceUntilIdle()
        assertEquals(ItemDetailState(item = null, loading = true, error = null), presenter.state.value)
        assertEquals(listOf(itemId, itemId), repository.calls.map { it.id })
        repository.calls[1].succeed(item)
        advanceUntilIdle()
        assertEquals(loaded(item), presenter.state.value)
    }

    @Test fun retry_before_any_load_does_nothing() = runTest {
        val presenter = signedIn()
        presenter.retry()
        advanceUntilIdle()
        assertTrue(repository.calls.isEmpty())
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun refresh_general_error_keeps_the_existing_item() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[0].succeed(item)
        advanceUntilIdle()

        presenter.retry()
        advanceUntilIdle()
        assertEquals(ItemDetailState(item = item, loading = true, error = null), presenter.state.value)
        repository.calls[1].fail(ErrorKind.SERVER)
        advanceUntilIdle()
        assertEquals(failed(ErrorKind.SERVER, item), presenter.state.value)

        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[2].succeed(refreshed)
        advanceUntilIdle()
        assertEquals(loaded(refreshed), presenter.state.value)
    }

    @Test fun refresh_not_found_removes_the_item() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[0].succeed(item)
        advanceUntilIdle()

        presenter.retry()
        advanceUntilIdle()
        repository.calls[1].fail(ErrorKind.NOT_FOUND)
        advanceUntilIdle()
        assertEquals(failed(ErrorKind.NOT_FOUND), presenter.state.value)
    }

    @Test fun loading_another_id_does_not_show_the_previous_item() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[0].succeed(item)
        advanceUntilIdle()

        presenter.load(otherId)
        advanceUntilIdle()
        assertEquals(ItemDetailState(item = null, loading = true, error = null), presenter.state.value)
        repository.calls[1].fail(ErrorKind.SERVER)
        advanceUntilIdle()
        assertEquals(failed(ErrorKind.SERVER), presenter.state.value)
    }

    // --- Account change, refresh, normalization and the success hook ------------------------------

    @Test fun retryAfterAnAccountChangeDoesNothing() = runTest {
        val p = signedIn()
        p.load(itemId); runCurrent(); repository.calls.last().succeed(item); runCurrent()
        launch { session.changeAccount("account-b") }; runCurrent()
        p.retry(); p.refresh(); runCurrent()
        assertEquals(1, repository.calls.size)
        assertEquals(ItemDetailState.Initial, p.state.value)
    }

    @Test fun retryAndRefreshRacingAnUnobservedAccountChangeDoNotRequestThePreviousItem() = runTest {
        val lagging = LaggingSession()
        lagging.real.changeAccount("account-a")
        lagging.deliver()
        val presenter = ItemDetailPresenter(repository, lagging, StandardTestDispatcher(testScheduler))
            .also { presenters += it }
        presenter.load(itemId)
        runCurrent()
        repository.calls.single().succeed(item)
        runCurrent()
        assertEquals(loaded(item), presenter.state.value)

        // The account changes on "another thread"; retry/refresh reach the lane before the observer.
        lagging.real.changeAccount("account-b")
        presenter.retry()
        presenter.refresh()
        runCurrent()
        assertEquals(1, repository.calls.size)
        assertEquals(ItemDetailState.Initial, presenter.state.value)

        lagging.deliver()
        runCurrent()
        assertEquals(1, repository.calls.size)
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun refreshNowReturnsWhenThatRequestEnds() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        runCurrent()
        repository.calls[0].succeed(item)
        runCurrent()

        var done = false
        launch { presenter.refreshNow(); done = true }
        runCurrent()
        assertFalse(done)
        // The same item again: nothing in the state differs from before, yet the wait still ends.
        repository.calls[1].succeed(item)
        runCurrent()
        assertTrue(done)
        assertEquals(loaded(item), presenter.state.value)
    }

    @Test fun refreshNowBeforeTheFirstLoadReturnsAtOnce() = runTest {
        val presenter = signedIn()
        presenter.refreshNow()
        assertTrue(repository.calls.isEmpty())
    }

    @Test fun refreshKeepsTheShownItemAndRepeatsTheLastId() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        runCurrent()
        repository.calls[0].succeed(item)
        runCurrent()

        presenter.refresh()
        runCurrent()
        assertEquals(listOf(itemId, itemId), repository.calls.map { it.id })
        assertEquals(ItemDetailState(item = item, loading = true, error = null), presenter.state.value)
        repository.calls[1].succeed(refreshed)
        runCurrent()
        assertEquals(loaded(refreshed), presenter.state.value)
    }

    @Test fun refreshBeforeTheFirstLoadDoesNothing() = runTest {
        val presenter = signedIn()
        presenter.refresh()
        runCurrent()
        assertEquals(0, repository.calls.size)
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun uppercaseIdRefreshKeepsTheShownItem() = runTest {
        val lowerId = "abcdef00-0000-4000-8000-00000000000a"
        val lettered = item.copy(id = lowerId)
        val presenter = signedIn()
        presenter.load(lowerId.uppercase())
        runCurrent()
        assertEquals(lowerId, repository.calls.single().id)
        repository.calls[0].succeed(lettered)
        runCurrent()

        presenter.refresh()
        runCurrent()
        assertEquals(ItemDetailState(item = lettered, loading = true, error = null), presenter.state.value)
        presenter.load(lowerId.uppercase())
        runCurrent()
        assertEquals(ItemDetailState(item = lettered, loading = true, error = null), presenter.state.value)
    }

    @Test fun onLoadedRunsOnceForNotFoundButNotForOtherFailures() = runTest {
        launch { session.changeAccount("account-a") }
        advanceUntilIdle()
        var hooks = 0
        val presenter = ItemDetailPresenter(repository, session, StandardTestDispatcher(testScheduler)) { hooks++ }
            .also { presenters += it }
        presenter.load(itemId)
        runCurrent()
        repository.calls[0].fail(ErrorKind.SERVER)
        runCurrent()
        presenter.retry()
        runCurrent()
        repository.calls[1].fail(ErrorKind.NETWORK)
        runCurrent()
        assertEquals(0, hooks)
        presenter.retry()
        runCurrent()
        repository.calls[2].fail(ErrorKind.NOT_FOUND)
        runCurrent()
        assertEquals(1, hooks)
    }

    @Test fun onLoadedRunsAfterEverySuccessfulLoad() = runTest {
        launch { session.changeAccount("account-a") }
        advanceUntilIdle()
        var hooks = 0
        val seen = mutableListOf<ItemDetailState>()
        lateinit var presenter: ItemDetailPresenter
        presenter = ItemDetailPresenter(repository, session, StandardTestDispatcher(testScheduler)) {
            hooks++
            seen += presenter.state.value
        }.also { presenters += it }

        presenter.load(itemId)
        runCurrent()
        repository.calls[0].fail(ErrorKind.SERVER)
        runCurrent()
        assertEquals(0, hooks)

        presenter.retry()
        runCurrent()
        repository.calls[1].succeed(item)
        runCurrent()
        presenter.refresh()
        runCurrent()
        repository.calls[2].succeed(refreshed)
        runCurrent()
        assertEquals(2, hooks)
        // The hook runs after the success state is published.
        assertEquals(listOf(loaded(item), loaded(refreshed)), seen)
    }

    // --- Last request wins ------------------------------------------------------------------------

    @Test fun a_new_load_cancels_the_previous_request() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        presenter.load(otherId)
        advanceUntilIdle()
        assertTrue(repository.calls[0].cancelled)
        assertFalse(repository.calls[1].cancelled)
        repository.calls[1].succeed(other)
        advanceUntilIdle()
        assertEquals(loaded(other), presenter.state.value)
    }

    @Test fun when_b_completes_first_a_late_answer_is_ignored() = runTest {
        repository.ignoreCancellation = true
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        presenter.load(otherId)
        advanceUntilIdle()

        repository.calls[1].succeed(other)
        advanceUntilIdle()
        assertEquals(loaded(other), presenter.state.value)
        repository.calls[0].succeed(item)
        advanceUntilIdle()
        assertEquals(loaded(other), presenter.state.value)
    }

    @Test fun a_late_error_of_a_replaced_request_is_ignored() = runTest {
        repository.ignoreCancellation = true
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        presenter.retry()
        advanceUntilIdle()
        repository.calls[1].succeed(item)
        advanceUntilIdle()
        repository.calls[0].fail(ErrorKind.NOT_FOUND)
        advanceUntilIdle()
        assertEquals(loaded(item), presenter.state.value)
    }

    // --- Close ------------------------------------------------------------------------------------

    @Test fun close_cancels_in_flight_work_and_ignores_later_intents() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        val before = presenter.state.value

        presenter.close()
        advanceUntilIdle()
        assertTrue(repository.calls.single().cancelled)

        presenter.load(otherId)
        presenter.retry()
        presenter.close() // idempotent
        advanceUntilIdle()
        assertEquals(1, repository.calls.size)
        assertEquals(before, presenter.state.value)
    }

    @Test fun close_drops_a_late_answer() = runTest {
        repository.ignoreCancellation = true
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        val before = presenter.state.value
        presenter.close()
        repository.calls.single().succeed(item)
        advanceUntilIdle()
        assertEquals(before, presenter.state.value)
        assertNull(presenter.state.value.item)
    }

    @Test fun close_stops_following_the_session() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls.single().succeed(item)
        advanceUntilIdle()
        presenter.close()
        session.changeAccount("account-b")
        advanceUntilIdle()
        assertEquals(loaded(item), presenter.state.value)
    }

    // --- Session ----------------------------------------------------------------------------------

    @Test fun account_change_clears_previous_item() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls.single().succeed(item)
        advanceUntilIdle()
        assertNotNull(presenter.state.value.item)
        session.changeAccount("account-b")
        advanceUntilIdle()
        assertNull(presenter.state.value.item)
        assertNull(presenter.state.value.error)
    }

    @Test fun account_change_clears_the_error_and_cancels_the_request() = runTest {
        val presenter = signedIn()
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[0].fail(ErrorKind.SERVER)
        advanceUntilIdle()
        presenter.retry()
        advanceUntilIdle()

        session.changeAccount("account-b")
        advanceUntilIdle()
        assertTrue(repository.calls[1].cancelled)
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun same_account_relogin_clears_and_drops_the_late_answer() = runTest {
        repository.ignoreCancellation = true
        val presenter = signedIn("account-a")
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls[0].succeed(item)
        advanceUntilIdle()
        presenter.retry()
        advanceUntilIdle()

        session.changeAccount("account-a") // relogin: same account, new generation
        advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, presenter.state.value)
        repository.calls[1].succeed(refreshed)
        advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun an_answer_for_a_stale_snapshot_is_never_published() = runTest {
        val presenter = signedIn("account-a")
        val history = mutableListOf<ItemDetailState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { presenter.state.toList(history) }
        // The account changes while the request runs, then the repository answers immediately.
        repository.onCall = { call ->
            session.changeAccount("account-b")
            call.succeed(item)
        }
        presenter.load(itemId)
        advanceUntilIdle()

        assertTrue(history.none { it.item != null }, "stale item was published: $history")
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun an_answer_racing_an_unobserved_account_change_is_refused_at_publication() = runTest {
        val lagging = LaggingSession()
        lagging.real.changeAccount("account-a")
        lagging.deliver()
        val presenter = ItemDetailPresenter(repository, lagging, StandardTestDispatcher(testScheduler))
            .also { presenters += it }
        val history = mutableListOf<ItemDetailState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { presenter.state.toList(history) }
        presenter.load(itemId)
        advanceUntilIdle()

        // The account changes on "another thread"; the observer has not run when the answer lands.
        lagging.real.changeAccount("account-b")
        repository.calls.single().succeed(item)
        advanceUntilIdle()
        assertTrue(history.none { it.item != null }, "stale item was published: $history")

        lagging.deliver()
        advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, presenter.state.value)
    }

    @Test fun a_load_right_after_an_account_change_belongs_to_the_new_account() = runTest {
        val lagging = LaggingSession()
        lagging.real.changeAccount("account-a")
        lagging.deliver()
        val presenter = ItemDetailPresenter(repository, lagging, StandardTestDispatcher(testScheduler))
            .also { presenters += it }
        advanceUntilIdle()

        // The load arrives before the Presenter's session observer has seen the change.
        lagging.real.changeAccount("account-b")
        presenter.load(itemId)
        advanceUntilIdle()
        repository.calls.single().succeed(item)
        advanceUntilIdle()
        assertEquals(loaded(item), presenter.state.value)

        // The late observation of that same change must not cancel or clear the new account's item.
        lagging.deliver()
        advanceUntilIdle()
        assertFalse(repository.calls.single().cancelled)
        assertEquals(loaded(item), presenter.state.value)
    }

    // --- Cancellation, dispatcher and state surface ----------------------------------------------

    @Test fun aStrayCancellationBecomesAnError() = runTest {
        val presenter = signedIn()
        repository.onCall = { throw CancellationException("stray") }
        presenter.load(itemId)
        runCurrent()
        assertEquals(
            ItemDetailState(item = null, loading = false, error = ClientError(ErrorKind.UNAVAILABLE, DETAIL_STEP_FAILURE)),
            presenter.state.value,
        )

        // The lane survives: the next load works.
        repository.onCall = {}
        presenter.retry()
        runCurrent()
        repository.calls[1].succeed(item)
        runCurrent()
        assertEquals(loaded(item), presenter.state.value)
    }

    /**
     * A replaced request is cancelled without an error state. Note: the requestId guard drops a
     * replaced request's answer anyway, so this test does not discriminate `ensureActive()`; the
     * close tests ([close_cancels_in_flight_work_and_ignores_later_intents], [close_drops_a_late_answer]) do.
     */
    @Test fun aRealCancellationStillPropagates() = runTest {
        val presenter = signedIn()
        val history = mutableListOf<ItemDetailState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { presenter.state.toList(history) }
        presenter.load(itemId)
        runCurrent()
        presenter.load(otherId)
        runCurrent()
        assertTrue(repository.calls[0].cancelled)
        assertTrue(history.none { it.error != null }, "a real cancellation became an error: $history")
        repository.calls[1].succeed(other)
        runCurrent()
        assertEquals(loaded(other), presenter.state.value)
    }

    @Test fun repository_runs_on_the_injected_dispatcher() = runTest {
        session.changeAccount("account-a")
        val dispatcher = StandardTestDispatcher(testScheduler, name = "injected")
        val presenter = ItemDetailPresenter(repository, session, dispatcher).also { presenters += it }
        presenter.load(itemId)
        advanceUntilIdle()
        assertSame(dispatcher, repository.calls.single().dispatcher)
    }

    @Test fun state_is_read_only() = runTest {
        val presenter = signedIn()
        assertFalse(presenter.state is MutableStateFlow<*>)
    }
}

// --- C8: edit, manual completion, photo, delete, reanalyze ---------------------------------------

/** Scripted ITEM-03 with queued answers (or held ones). */
private class QueuedGet : GetItemRepository {
    val gets = Script<WishlistItem> { ClientResult.Failure(ClientError(ErrorKind.SERVER)) }
    override suspend fun get(id: String) = gets.next(id)
}

/** What a scripted B7 command was sent with. */
private data class Sent(val api: String, val id: String, val version: Int?, val body: Any?, val snapshot: SessionSnapshot)

private class ScriptedMutations : SnapshotItemMutationRepository {
    val edits = Script<WishlistItem> { ClientResult.Failure(ClientError(ErrorKind.SERVER)) }
    val completions = Script<WishlistItem> { ClientResult.Failure(ClientError(ErrorKind.SERVER)) }
    val deletes = Script<Unit> { ClientResult.Success(Unit) }
    val reanalyses = Script<WishlistItem> { ClientResult.Failure(ClientError(ErrorKind.SERVER)) }
    val sent = mutableListOf<Sent>()

    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = error("snapshot-bound only")
    override suspend fun delete(id: String) = error("snapshot-bound only")
    override suspend fun reanalyze(id: String, idempotencyKey: String) = error("snapshot-bound only")
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) = error("snapshot-bound only")
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) = error("snapshot-bound only")
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot): ClientResult<WishlistItem> {
        sent += Sent("ITEM-04", id, expectedVersion, edit, expected); return edits.next(edit)
    }
    override suspend fun delete(id: String, expected: SessionSnapshot): ClientResult<Unit> {
        sent += Sent("ITEM-05", id, null, null, expected); return deletes.next(id)
    }
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot): ClientResult<WishlistItem> {
        sent += Sent("ITEM-06", id, null, idempotencyKey, expected); return reanalyses.next(idempotencyKey)
    }
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot): ClientResult<WishlistItem> {
        sent += Sent("ITEM-07", id, expectedVersion, completion, expected); return completions.next(completion)
    }
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        error("not used by the detail")
}

class ItemDetailEditingTest {
    private val itemId = "00000000-0000-4000-8000-000000000001"
    private val purposeId = "22222222-2222-4222-8222-222222222222"
    private val item = itemFixture(actions = setOf(ItemAction.EDIT, ItemAction.DELETE)).copy(
        id = itemId,
        product = ProductSnapshot(name = "헤드폰", brand = "소니", imageUrl = "https://img.example/a.jpg", imageSource = ValueSource.AI),
        category = ItemCategory(id = "C026", source = ValueSource.AI, name = "헤드폰"),
    )
    private val incomplete = itemFixture(
        analysis = AnalysisStatus.PARTIAL, name = null, categoryId = null, missingReason = CategoryMissingReason.EXTRACTION_UNRESOLVED,
        required = RequiredAction.INFORMATION_COMPLETION, actions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE),
    ).copy(id = itemId)
    private val photo = PhotoBytes(JpegFixtures.jpeg(width = 8, height = 6))
    private fun ready(id: String) = MediaAsset(id, MediaStatus.READY, 100, 8, 6, null, "https://media.example/$id")

    private class H(scope: TestScope) {
        val session = MutableAuthSession()
        val get = QueuedGet()
        val mutations = ScriptedMutations()
        val uploads = Script<MediaAsset> { ClientResult.Failure(ClientError(ErrorKind.SERVER)) }
        val uploadSnapshots = mutableListOf<SessionSnapshot>()
        var uploadsCancelled = 0
        var loaded = 0
        private var keys = 0
        val presenter = ItemDetailPresenter(
            repository = get, session = session, dispatcher = StandardTestDispatcher(scope.testScheduler), onLoaded = { loaded++ },
            mutations = mutations,
            uploadPhoto = { _: PreparedPhoto, snapshot: SessionSnapshot ->
                uploadSnapshots += snapshot
                try { uploads.next(snapshot) } catch (e: CancellationException) { uploadsCancelled++; throw e }
            },
            ids = IdGenerator { "key-${++keys}" },
        )
        val state get() = presenter.state.value
        val draft get() = assertNotNull(state.draft)
    }

    private fun scenario(start: WishlistItem? = item, block: suspend TestScope.(H) -> Unit) = runTest {
        val h = H(this)
        h.session.changeAccount("A")
        if (start != null) {
            h.get.gets.answer(ClientResult.Success(start))
            h.presenter.load(start.id); advanceUntilIdle()
        }
        try { block(h) } finally { h.presenter.close() }
    }

    private fun conflict(code: String, version: Int) =
        ClientResult.Failure(ClientError(ErrorKind.CONFLICT, code, currentVersion = version))

    // --- draft and exit ---------------------------------------------------------------------------

    @Test fun startEditMakesTheDraftAndACleanCancelExitsAtOnce() = scenario { h ->
        h.presenter.startEdit(); advanceUntilIdle()
        assertEquals(ItemDraftRules.from(item), h.state.draft)
        h.presenter.cancelEdit(); advanceUntilIdle()
        assertNull(h.state.draft)
        assertFalse(h.state.discardPrompt)
        assertTrue(h.mutations.sent.isEmpty())
    }

    @Test fun aDirtyCancelAsksFirstAndDiscardDropsTheDraft() = scenario { h ->
        h.presenter.startEdit(); h.presenter.setName("새 이름"); advanceUntilIdle()
        h.presenter.cancelEdit(); advanceUntilIdle()
        assertTrue(h.state.discardPrompt)
        assertEquals("새 이름", h.draft.name)
        h.presenter.keepEditing(); advanceUntilIdle()
        assertFalse(h.state.discardPrompt)
        assertEquals("새 이름", h.draft.name)
        h.presenter.cancelEdit(); h.presenter.discardEdit(); advanceUntilIdle()
        assertNull(h.state.draft)
        assertFalse(h.state.discardPrompt)
        assertTrue(h.mutations.sent.isEmpty())
    }

    /** m3: the decision is made on the lane, after a change queued before the cancel. */
    @Test fun cancelDecidesAfterTheChangesQueuedBeforeIt() = scenario { h ->
        h.presenter.startEdit(); advanceUntilIdle()
        h.presenter.setName("방금 입력"); h.presenter.cancelEdit(); advanceUntilIdle()
        assertTrue(h.state.discardPrompt)
        assertEquals("방금 입력", h.draft.name)
    }

    @Test fun editIsNotOfferedWhenTheServerDoesNotAllowIt() = scenario(start = item.copy(allowedActions = setOf(ItemAction.DELETE))) { h ->
        h.presenter.startEdit(); advanceUntilIdle()
        assertNull(h.state.draft)
    }

    // --- save ------------------------------------------------------------------------------------

    @Test fun saveSendsOnlyTheChangedFieldsWithTheShownVersion() = scenario { h ->
        val saved = item.copy(version = 2, product = item.product.copy(brand = null))
        h.mutations.edits.answer(ClientResult.Success(saved))
        h.presenter.startEdit()
        h.presenter.setBrand("  ")
        h.presenter.setPurpose(PurposeRef(purposeId, "출근길", "coral", "music"))
        h.presenter.save(); advanceUntilIdle()
        val sent = h.mutations.sent.single()
        assertEquals(Sent("ITEM-04", itemId, 1, ItemEdit(brand = Change.Clear, purposeId = Change.Set(purposeId)), h.session.state.value), sent)
        assertEquals(ItemDetailState(item = saved, loading = false, error = null), h.state)
        assertEquals(2, h.loaded) // load + save republish the cached view
    }

    @Test fun anUnchangedSaveSendsNothingAndLeavesEditing() = scenario { h ->
        h.presenter.startEdit(); h.presenter.setName("헤드폰"); h.presenter.setCategory("C026", "헤드폰")
        h.presenter.save(); advanceUntilIdle()
        assertTrue(h.mutations.sent.isEmpty())
        assertNull(h.state.draft)
        assertFalse(h.state.saving)
    }

    @Test fun anInvalidChangedNameIsMarkedWithoutARequest() = scenario { h ->
        h.presenter.startEdit(); h.presenter.setName("두\n줄"); h.presenter.save(); advanceUntilIdle()
        assertEquals(setOf(DraftField.NAME), h.state.fieldErrors)
        assertTrue(h.mutations.sent.isEmpty())
        assertEquals("두\n줄", h.draft.name)
        h.presenter.setName("한 줄"); advanceUntilIdle()
        assertTrue(h.state.fieldErrors.isEmpty())
    }

    @Test fun anIncompleteItemSavesWithManualCompletion() = scenario(start = incomplete) { h ->
        h.presenter.startEdit(); h.presenter.save(); advanceUntilIdle()
        assertEquals(setOf(DraftField.NAME, DraftField.CATEGORY), h.state.fieldErrors)
        assertTrue(h.mutations.sent.isEmpty())

        val completed = incomplete.copy(version = 2, product = ProductSnapshot(name = "이어폰"), category = ItemCategory("C026", ValueSource.USER),
            requiredAction = RequiredAction.NONE, allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE))
        h.mutations.completions.answer(ClientResult.Success(completed))
        h.presenter.setName("이어폰"); h.presenter.setCategory("C026", "헤드폰"); h.presenter.save(); advanceUntilIdle()
        assertEquals(Sent("ITEM-07", itemId, 1, ManualCompletion("이어폰", "C026"), h.session.state.value), h.mutations.sent.single())
        assertEquals(completed, h.state.item)
        assertNull(h.state.draft)
    }

    /** Review Focus 1: 409 VERSION → ITEM-03 → only the user's fields stay; saving again sends the new version. */
    @Test fun editConflictRebasesDraft() = scenario { h ->
        val latest = item.copy(version = 3, product = item.product.copy(brand = "다른 곳 브랜드"),
            category = ItemCategory("C024", ValueSource.USER, name = "키보드"))
        h.mutations.edits.answer(conflict("WISHLIST_ITEM_VERSION_CONFLICT", 3))
        h.get.gets.answer(ClientResult.Success(latest))
        h.presenter.startEdit(); h.presenter.setName("내 이름"); h.presenter.save(); advanceUntilIdle()

        assertEquals(latest, h.state.item)
        assertEquals(ItemDraftRules.from(latest).copy(name = "내 이름"), h.state.draft)
        assertEquals(DetailNoticeKind.CHANGED_ELSEWHERE, h.state.notice)
        assertEquals("WISHLIST_ITEM_VERSION_CONFLICT", h.state.noticeError?.code)
        assertFalse(h.state.saving)
        assertEquals(listOf<Any?>(itemId, itemId), h.get.gets.calls)

        h.presenter.consumeNotice()
        val saved = latest.copy(version = 4, product = latest.product.copy(name = "내 이름"))
        h.mutations.edits.answer(ClientResult.Success(saved))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(Sent("ITEM-04", itemId, 3, ItemEdit(name = Change.Set("내 이름")), h.session.state.value), h.mutations.sent.last())
        assertEquals(saved, h.state.item)
        assertNull(h.state.notice)
    }

    @Test fun aStateConflictThatEndsEditingDropsTheDraftWithANotice() = scenario { h ->
        val processing = item.copy(version = 2, analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.PROCESSING),
            requiredAction = RequiredAction.ANALYSIS_IN_PROGRESS, allowedActions = setOf(ItemAction.DELETE))
        h.mutations.edits.answer(conflict("WISHLIST_ITEM_STATE_CONFLICT", 2))
        h.get.gets.answer(ClientResult.Success(processing))
        h.presenter.startEdit(); h.presenter.setName("내 이름"); h.presenter.save(); advanceUntilIdle()
        assertEquals(processing, h.state.item)
        assertNull(h.state.draft)
        assertEquals(DetailNoticeKind.SAVE_FAILED, h.state.notice)
        assertEquals("WISHLIST_ITEM_STATE_CONFLICT", h.state.noticeError?.code)
    }

    @Test fun referenceAndInputErrorsMarkTheirFieldsAndOtherFailuresKeepTheDraft() = scenario { h ->
        h.presenter.startEdit(); h.presenter.setCategory("C024", "키보드"); h.presenter.setName("새 이름")
        h.mutations.edits.answer(ClientResult.Failure(ClientError(ErrorKind.CONFLICT, "CATEGORY_NOT_AVAILABLE")))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(setOf(DraftField.CATEGORY), h.state.fieldErrors)

        h.mutations.edits.answer(ClientResult.Failure(ClientError(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_INPUT", fields = setOf("name", "brand"))))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(setOf(DraftField.NAME, DraftField.BRAND), h.state.fieldErrors)

        h.mutations.edits.answer(ClientResult.Failure(ClientError(ErrorKind.CONFLICT, "PURPOSE_NOT_AVAILABLE")))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(setOf(DraftField.PURPOSE), h.state.fieldErrors)

        h.mutations.edits.answer(ClientResult.Failure(ClientError(ErrorKind.NETWORK)))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(DetailNoticeKind.SAVE_FAILED, h.state.notice)
        assertEquals(ErrorKind.NETWORK, h.state.noticeError?.kind)
        assertEquals("새 이름", h.draft.name)
        assertEquals(item, h.state.item)
        assertFalse(h.state.saving)
    }

    // --- photo -----------------------------------------------------------------------------------

    @Test fun saveWaitsForTheUploadThenSendsTheMedia() = scenario { h ->
        val upload = h.uploads.hold()
        h.presenter.startEdit(); h.presenter.pickPhoto(photo); advanceUntilIdle()
        val picked = assertIs<PhotoDraft.Picked>(h.draft.photo)
        assertEquals(PhotoUploadStatus.UPLOADING, picked.status)
        assertEquals(listOf(h.session.state.value), h.uploadSnapshots)

        h.presenter.save(); advanceUntilIdle()
        assertTrue(h.state.saving)
        assertTrue(h.mutations.sent.isEmpty())

        val saved = item.copy(version = 2, product = item.product.copy(imageMediaId = "m1", imageSource = ValueSource.USER))
        h.mutations.edits.answer(ClientResult.Success(saved))
        upload.complete(ClientResult.Success(ready("m1"))); advanceUntilIdle()
        assertEquals(ItemEdit(mediaId = Change.Set("m1")), h.mutations.sent.single().body)
        assertEquals(saved, h.state.item)
        assertNull(h.state.draft)
    }

    /** Task 2 m3: a PUT TIMEOUT (or an expired URL) fails the photo; save refuses with PHOTO_FAILED; retry is a fresh upload. */
    @Test fun aFailedPhotoBlocksSaveAndRetryStartsAFreshUpload() = scenario { h ->
        h.uploads.answer(ClientResult.Failure(ClientError(ErrorKind.TIMEOUT)))
        h.presenter.startEdit(); h.presenter.pickPhoto(photo); advanceUntilIdle()
        val failed = assertIs<PhotoDraft.Picked>(h.draft.photo)
        assertEquals(PhotoUploadStatus.FAILED to ErrorKind.TIMEOUT, failed.status to failed.error?.kind)

        h.presenter.save(); advanceUntilIdle()
        assertEquals(DetailNoticeKind.PHOTO_FAILED, h.state.notice)
        assertTrue(h.mutations.sent.isEmpty())
        assertFalse(h.state.saving)

        h.uploads.answer(ClientResult.Success(ready("m2")))
        h.presenter.retryPhoto(); advanceUntilIdle()
        val retried = assertIs<PhotoDraft.Picked>(h.draft.photo)
        assertEquals(PhotoUploadStatus.READY to "m2", retried.status to retried.mediaId)
        assertTrue(retried.token > failed.token)
        assertEquals(2, h.uploads.calls.size)

        h.presenter.revertPhoto(); advanceUntilIdle()
        assertEquals(PhotoDraft.Keep, h.draft.photo)
    }

    @Test fun anUnusableJpegFailsWithoutAnUpload() = scenario { h ->
        h.presenter.startEdit(); h.presenter.pickPhoto(PhotoBytes(byteArrayOf(1, 2, 3))); advanceUntilIdle()
        val failed = assertIs<PhotoDraft.Picked>(h.draft.photo)
        assertEquals(PhotoUploadStatus.FAILED, failed.status)
        assertEquals("PHOTO_UNSUPPORTED", failed.error?.code)
        assertTrue(h.uploads.calls.isEmpty())
    }

    @Test fun removePhotoReleasesOnlyAUserPhoto() = scenario(start = item.copy(product = item.product.copy(imageMediaId = "m0", imageSource = ValueSource.USER))) { h ->
        h.presenter.startEdit(); h.presenter.removePhoto(); advanceUntilIdle()
        assertEquals(PhotoDraft.Removed, h.draft.photo)
        h.mutations.edits.answer(ClientResult.Success(item.copy(version = 2)))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(ItemEdit(mediaId = Change.Clear), h.mutations.sent.single().body)

        // The item now shows the analysis image: removing a fresh pick only goes back to it.
        h.uploads.answer(ClientResult.Success(ready("m3")))
        h.presenter.startEdit(); h.presenter.pickPhoto(photo); h.presenter.removePhoto(); advanceUntilIdle()
        assertEquals(PhotoDraft.Keep, h.draft.photo)
    }

    /** Review Focus 4: an account switch during the upload and during the save publishes nothing and cancels the upload. */
    @Test fun staleSessionSaveDropped() = scenario { h ->
        h.uploads.hold()
        h.presenter.startEdit(); h.presenter.setName("새 이름"); h.presenter.pickPhoto(photo); advanceUntilIdle()
        h.presenter.save(); advanceUntilIdle()
        assertTrue(h.state.saving)
        h.session.changeAccount("B"); advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, h.state)
        assertEquals(1, h.uploadsCancelled)
        assertTrue(h.mutations.sent.isEmpty())

        h.get.gets.answer(ClientResult.Success(item))
        h.presenter.load(itemId); advanceUntilIdle()
        val loads = h.loaded
        val late = h.mutations.edits.hold()
        h.presenter.startEdit(); h.presenter.setName("새 이름"); h.presenter.save(); advanceUntilIdle()
        assertEquals(SessionSnapshot("B", 2), h.mutations.sent.single().snapshot)
        h.session.changeAccount("C"); advanceUntilIdle()
        late.complete(ClientResult.Success(item.copy(version = 2))); advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, h.state)
        assertEquals(loads, h.loaded)
        h.presenter.save(); h.presenter.refresh(); advanceUntilIdle()
        assertEquals(1, h.mutations.sent.size)
    }

    @Test fun aRefreshWhileEditingKeepsOnlyTheUsersFields() = scenario { h ->
        h.presenter.startEdit(); h.presenter.setName("내 이름"); advanceUntilIdle()
        val latest = item.copy(version = 2, product = item.product.copy(brand = "새 브랜드"))
        h.get.gets.answer(ClientResult.Success(latest))
        h.presenter.refresh(); advanceUntilIdle()
        assertEquals(latest, h.state.item)
        assertEquals(ItemDraftRules.from(latest).copy(name = "내 이름"), h.state.draft)
    }

    // --- delete ----------------------------------------------------------------------------------

    /** Review Focus 6: no deletionImpact → ITEM-03 first; success (and an already deleted item) closes. */
    @Test fun deleteLoadsImpactThenRemoves() = scenario { h ->
        val impact = DeletionImpact(PurposeImpact(purposeId, "출근길", 1, 0))
        val reading = h.get.gets.hold()
        h.presenter.requestDelete(); advanceUntilIdle()
        assertEquals(DeleteConfirmState(DeletePhase.LOADING_IMPACT, null), h.state.delete)
        val loads = h.loaded
        reading.complete(ClientResult.Success(item.copy(deletionImpact = impact))); advanceUntilIdle()
        assertEquals(DeleteConfirmState(DeletePhase.CONFIRM, impact), h.state.delete)
        assertEquals(loads + 1, h.loaded) // the impact read refreshed the cache: the view is republished

        val deleting = h.mutations.deletes.hold()
        h.presenter.confirmDelete(); advanceUntilIdle()
        assertEquals(DeletePhase.DELETING, h.state.delete?.phase)
        h.presenter.dismissDelete(); advanceUntilIdle()
        assertEquals(DeletePhase.DELETING, h.state.delete?.phase) // the request is out: it cannot be dismissed
        deleting.complete(ClientResult.Success(Unit)); advanceUntilIdle()
        assertTrue(h.state.deleted)
        assertNull(h.state.delete)
        assertEquals(Sent("ITEM-05", itemId, null, null, h.session.state.value), h.mutations.sent.single())
    }

    @Test fun aKnownImpactAsksAtOnceAndNotFoundCountsAsDeleted() = scenario(start = item.copy(deletionImpact = DeletionImpact(null))) { h ->
        h.presenter.requestDelete(); advanceUntilIdle()
        assertEquals(DeleteConfirmState(DeletePhase.CONFIRM, DeletionImpact(null)), h.state.delete)
        assertEquals(1, h.get.gets.calls.size)
        h.presenter.dismissDelete(); advanceUntilIdle()
        assertNull(h.state.delete)

        h.mutations.deletes.answer(ClientResult.Failure(ClientError(ErrorKind.NETWORK)))
        h.presenter.requestDelete(); h.presenter.confirmDelete(); advanceUntilIdle()
        assertNull(h.state.delete)
        assertEquals(DetailNoticeKind.ACTION_FAILED, h.state.notice)
        assertFalse(h.state.deleted)

        h.mutations.deletes.answer(ClientResult.Failure(ClientError(ErrorKind.NOT_FOUND, "WISHLIST_ITEM_NOT_FOUND")))
        h.presenter.requestDelete(); h.presenter.confirmDelete(); advanceUntilIdle()
        assertTrue(h.state.deleted)
    }

    // --- reanalyze -------------------------------------------------------------------------------

    /** Review Focus 3: the same key after NETWORK/TIMEOUT/SERVER; a new action after success gets a new key. */
    @Test fun reanalyzeRetryReusesKey() = scenario(start = incomplete.copy(analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE),
        allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE, ItemAction.REANALYZE))) { h ->
        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.NETWORK)))
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(DetailNoticeKind.REANALYZE_FAILED, h.state.notice)
        assertFalse(h.state.reanalyzing)

        val started = h.state.item!!.copy(version = 2)
        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.TIMEOUT)))
        h.mutations.reanalyses.answer(ClientResult.Success(started))
        h.presenter.reanalyze(); advanceUntilIdle()
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(started, h.state.item)

        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.RATE_LIMITED, "WISHLIST_ITEM_REANALYSIS_RATE_LIMITED", retryAfterSeconds = 30)))
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(DetailNoticeKind.REANALYZE_LIMITED, h.state.notice)
        assertEquals(30L, h.state.noticeError?.retryAfterSeconds)
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(listOf<Any?>("key-1", "key-1", "key-1", "key-2", "key-3"), h.mutations.sent.map { it.body })
    }

    /**
     * PR #29 review: a TIMEOUT may have started the analysis on the server. Once the shown item moved on (another
     * version), the kept key is not sent again — a replay would answer for the old action and start nothing.
     */
    @Test fun aKeptReanalyzeKeyIsNotReusedOnceTheItemMovedOn() = scenario(start = incomplete.copy(analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE),
        allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE, ItemAction.REANALYZE))) { h ->
        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.TIMEOUT)))
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(DetailNoticeKind.REANALYZE_FAILED, h.state.notice)

        // The analysis ran on the server and failed again: the item comes back retryable at a newer version.
        val failedAgain = h.state.item!!.copy(version = h.state.item!!.version + 2)
        h.get.gets.answer(ClientResult.Success(failedAgain))
        h.presenter.load(itemId); advanceUntilIdle()
        assertEquals(failedAgain, h.state.item)

        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.SERVER)))
        h.presenter.reanalyze(); advanceUntilIdle()
        // Still the same item version: a retry of that action keeps its key.
        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.SERVER)))
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(listOf<Any?>("key-1", "key-2", "key-2"), h.mutations.sent.map { it.body })
    }

    /** Code review: a 409 means the shown item is stale; the latest one is shown with the notice (like the flow's card). */
    @Test fun aReanalyzeConflictShowsTheLatestItem() = scenario(start = incomplete.copy(analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE),
        allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE, ItemAction.REANALYZE))) { h ->
        val processing = h.state.item!!.copy(version = 2, analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.PROCESSING),
            requiredAction = RequiredAction.ANALYSIS_IN_PROGRESS, allowedActions = setOf(ItemAction.DELETE))
        h.mutations.reanalyses.answer(conflict("WISHLIST_ITEM_STATE_CONFLICT", 2))
        h.get.gets.answer(ClientResult.Success(processing))
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(processing, h.state.item)
        assertFalse(h.state.reanalyzing)
        assertEquals(DetailNoticeKind.REANALYZE_FAILED, h.state.notice)
        assertEquals("WISHLIST_ITEM_STATE_CONFLICT", h.state.noticeError?.code)

        // Another failure keeps the item and reads nothing.
        val retryable = h.state.item!!.copy(allowedActions = setOf(ItemAction.REANALYZE))
        h.get.gets.answer(ClientResult.Success(retryable))
        h.presenter.load(itemId); advanceUntilIdle()
        val reads = h.get.gets.calls.size
        h.mutations.reanalyses.answer(ClientResult.Failure(ClientError(ErrorKind.SERVER)))
        h.presenter.reanalyze(); advanceUntilIdle()
        assertEquals(reads, h.get.gets.calls.size)
        assertEquals(retryable, h.state.item)
        assertEquals(DetailNoticeKind.REANALYZE_FAILED, h.state.notice)
    }

    @Test fun reanalyzeIsIgnoredWhenNotAllowed() = scenario { h ->
        h.presenter.reanalyze(); advanceUntilIdle()
        assertTrue(h.mutations.sent.isEmpty())
        assertFalse(h.state.reanalyzing)
    }

    // --- review follow-ups (m2, m4, m5, m8) --------------------------------------------------------

    /** m8: the first pick's late answer is dropped; revert goes back to the photo before the first pick. */
    @Test fun aSecondPickReplacesTheFirstUploadAndRevertGoesBackBeforeBoth() = scenario { h ->
        val first = h.uploads.hold()
        val second = h.uploads.hold()
        h.presenter.startEdit(); h.presenter.pickPhoto(photo); advanceUntilIdle()
        h.presenter.pickPhoto(photo); advanceUntilIdle()
        assertEquals(1, h.uploadsCancelled)
        second.complete(ClientResult.Success(ready("m2"))); advanceUntilIdle()
        first.complete(ClientResult.Success(ready("m1"))); advanceUntilIdle()
        val shown = assertIs<PhotoDraft.Picked>(h.draft.photo)
        assertEquals(PhotoUploadStatus.READY to "m2", shown.status to shown.mediaId)
        h.presenter.revertPhoto(); advanceUntilIdle()
        assertEquals(PhotoDraft.Keep, h.draft.photo)
    }

    /** m8: a save still waiting for its upload stops on discard; nothing is sent and the upload is dropped. */
    @Test fun discardWhileTheSaveWaitsForTheUpload() = scenario { h ->
        val upload = h.uploads.hold()
        h.presenter.startEdit(); h.presenter.pickPhoto(photo); h.presenter.save(); advanceUntilIdle()
        assertTrue(h.state.saving)
        h.presenter.cancelEdit(); advanceUntilIdle()
        assertTrue(h.state.discardPrompt)
        h.presenter.discardEdit(); advanceUntilIdle()
        assertNull(h.state.draft)
        assertFalse(h.state.saving)
        assertEquals(1, h.uploadsCancelled)
        upload.complete(ClientResult.Success(ready("m1"))); advanceUntilIdle()
        assertTrue(h.mutations.sent.isEmpty())
        h.presenter.startEdit(); advanceUntilIdle()
        assertEquals(ItemDraftRules.from(item), h.state.draft) // a new edit can start
    }

    /** m8: a 409 during ITEM-07 rebases the same way, and saving again completes with the new version. */
    @Test fun aConflictDuringManualCompletionRebasesAndCompletesAgain() = scenario(start = incomplete) { h ->
        val latest = incomplete.copy(version = 2, product = ProductSnapshot(brand = "다른 곳 브랜드"))
        h.mutations.completions.answer(conflict("WISHLIST_ITEM_VERSION_CONFLICT", 2))
        h.get.gets.answer(ClientResult.Success(latest))
        h.presenter.startEdit(); h.presenter.setName("이어폰"); h.presenter.setCategory("C026", "헤드폰"); h.presenter.save(); advanceUntilIdle()
        assertEquals(DetailNoticeKind.CHANGED_ELSEWHERE, h.state.notice)
        assertEquals(ItemDraftRules.from(latest).copy(name = "이어폰", category = CategoryRef("C026", "헤드폰")), h.state.draft)

        h.mutations.completions.answer(ClientResult.Success(latest.copy(version = 3)))
        h.presenter.save(); advanceUntilIdle()
        assertEquals(Sent("ITEM-07", itemId, 2, ManualCompletion("이어폰", "C026"), h.session.state.value), h.mutations.sent.last())
        assertEquals(listOf("ITEM-07", "ITEM-07"), h.mutations.sent.map { it.api })
    }

    /** m4: the delete dialog is modal: save does nothing while it is open. */
    @Test fun saveIsRefusedWhileTheDeleteDialogIsOpen() = scenario(start = item.copy(deletionImpact = DeletionImpact(null))) { h ->
        h.presenter.startEdit(); h.presenter.setName("새 이름"); h.presenter.requestDelete(); h.presenter.save(); advanceUntilIdle()
        assertEquals(DeletePhase.CONFIRM, h.state.delete?.phase)
        assertFalse(h.state.saving)
        assertTrue(h.mutations.sent.isEmpty())
        h.presenter.dismissDelete(); h.presenter.save(); advanceUntilIdle()
        assertEquals(listOf("ITEM-04"), h.mutations.sent.map { it.api })
    }

    /** m5: 다시 분석 is a view-mode action; a refresh that removes EDIT ends the edit with a notice. */
    @Test fun reanalyzeWaitsForViewModeAndARefreshThatEndsEditingSaysSo() = scenario(start = incomplete.copy(
        analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE),
        allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE, ItemAction.REANALYZE))) { h ->
        h.presenter.startEdit(); h.presenter.setName("이어폰"); h.presenter.reanalyze(); advanceUntilIdle()
        assertTrue(h.mutations.sent.isEmpty())
        assertFalse(h.state.reanalyzing)

        val processing = h.state.item!!.copy(version = 2, analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.PROCESSING),
            requiredAction = RequiredAction.ANALYSIS_IN_PROGRESS, allowedActions = setOf(ItemAction.DELETE))
        h.get.gets.answer(ClientResult.Success(processing))
        h.presenter.refresh(); advanceUntilIdle()
        assertEquals(processing, h.state.item)
        assertNull(h.state.draft)
        assertEquals(DetailNoticeKind.SAVE_FAILED, h.state.notice)
        assertEquals("WISHLIST_ITEM_STATE_CONFLICT", h.state.noticeError?.code)
    }

    /** m2: every NOT_FOUND path republishes the submission view like the C4 load does. */
    @Test fun everyNotFoundPathRepublishesTheView() = scenario(start = incomplete.copy(
        analysis = app.wishlist.shared.model.ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE),
        allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE, ItemAction.REANALYZE))) { h ->
        val shown = h.state.item!!
        val notFound = ClientResult.Failure(ClientError(ErrorKind.NOT_FOUND, "WISHLIST_ITEM_NOT_FOUND"))
        fun TestScope.reload() { h.get.gets.answer(ClientResult.Success(shown)); h.presenter.load(itemId); advanceUntilIdle() }

        var before = h.loaded
        h.mutations.reanalyses.answer(notFound)
        h.presenter.reanalyze(); advanceUntilIdle()
        assertNull(h.state.item)
        assertEquals(before + 1, h.loaded)

        reload(); before = h.loaded
        h.mutations.completions.answer(notFound)
        h.presenter.startEdit(); h.presenter.setName("이어폰"); h.presenter.setCategory("C026", "헤드폰"); h.presenter.save(); advanceUntilIdle()
        assertNull(h.state.item)
        assertEquals(before + 1, h.loaded)

        reload(); before = h.loaded
        h.get.gets.answer(notFound)
        h.presenter.requestDelete(); advanceUntilIdle()
        assertTrue(h.state.deleted)
        assertEquals(before + 1, h.loaded)
    }

    /** Task 3 re-review: a refresh that ends editing while the save waits for its upload leaves no spinner behind. */
    @Test fun aRefreshThatEndsEditingWhileTheSaveWaitsClearsSaving() = scenario { h ->
        val upload = h.uploads.hold()
        h.presenter.startEdit(); h.presenter.pickPhoto(photo); h.presenter.save(); advanceUntilIdle()
        assertTrue(h.state.saving)
        val locked = item.copy(version = 2, allowedActions = setOf(ItemAction.DELETE))
        h.get.gets.answer(ClientResult.Success(locked))
        h.presenter.refresh(); advanceUntilIdle()
        assertNull(h.state.draft)
        assertFalse(h.state.saving)
        assertEquals(1, h.uploadsCancelled)
        upload.complete(ClientResult.Success(ready("m1"))); advanceUntilIdle()
        assertTrue(h.mutations.sent.isEmpty())
        assertFalse(h.state.saving)
    }

    /** Task 3 re-review: the discard prompt never outlives the changes it asks about. */
    @Test fun aDiscardPromptWhoseDraftBecomesCleanEndsTheEdit() = scenario { h ->
        h.presenter.startEdit(); h.presenter.setName("내 이름"); h.presenter.cancelEdit(); advanceUntilIdle()
        assertTrue(h.state.discardPrompt)
        // The same name was saved elsewhere: after the refresh nothing is left to discard, so the cancel completes.
        val latest = item.copy(version = 2, product = item.product.copy(name = "내 이름"))
        h.get.gets.answer(ClientResult.Success(latest))
        h.presenter.refresh(); advanceUntilIdle()
        assertEquals(latest, h.state.item)
        assertNull(h.state.draft)
        assertFalse(h.state.discardPrompt)

        h.presenter.startEdit(); h.presenter.setName("또 다른 이름"); h.presenter.cancelEdit(); advanceUntilIdle()
        assertTrue(h.state.discardPrompt)
        h.presenter.setName("내 이름"); advanceUntilIdle()
        assertNull(h.state.draft)
        assertFalse(h.state.discardPrompt)
    }
}
