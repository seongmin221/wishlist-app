@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package app.wishlist.shared.presentation

import app.wishlist.shared.core.*
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.HomeRepository
import app.wishlist.shared.repository.ItemListRepository
import app.wishlist.shared.submission.SubmissionView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

/**
 * C8 change propagation: list windows patch (replace / remove / insert only inside the window), and
 * summary screens re-read once per burst of [ItemChanges] (one in flight plus one pending), never on a timer.
 */
class ItemChangePropagationTest {
    private val purposeId = "11111111-1111-4111-8111-111111111111"
    private val headphones = CategoryListHint("C026", "헤드폰", "G003", "디지털·IT", CategoryKind.PUBLIC)

    private fun id(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
    /** Card [n]: smaller n is newer (createdAt DESC order). */
    private fun card(n: Int, categoryId: String? = "C026", purpose: String? = null) =
        itemFixture(id = id(n), name = "상품 $n", categoryId = categoryId).copy(
            createdAt = fixtureTime - n.minutes, purpose = ItemPurpose(purpose, if (purpose == null) ValueSource.UNASSIGNED else ValueSource.USER),
        )
    private fun page(vararg n: Int, total: Int, next: String? = null, previous: String? = null) =
        ok(ItemPage(n.map { card(it, purpose = purposeId) }, total, next, previous))

    private class Bus(val session: MutableAuthSession) {
        val changes = ItemChanges()
        fun updated(item: WishlistItem, snapshot: SessionSnapshot = session.state.value) = changes.emit(ItemChange.Updated(snapshot, item))
        fun deleted(id: String, snapshot: SessionSnapshot = session.state.value) = changes.emit(ItemChange.Deleted(snapshot, id))
    }

    @Test fun categoryListPatchesItsWindowAndReReadsTheHeaderOncePerBurst() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val categories = ScriptedCategories()
        val list = ScriptedItemList()
        val presenter = CategoryListPresenter(categories, list, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            list.pages.answer(ok(ItemPage(listOf(card(2), card(3), card(4)), 10, "next")))
            presenter.load(headphones); advanceUntilIdle()
            assertEquals(1, categories.catalog.calls.size)

            bus.updated(card(3).copy(product = ProductSnapshot(name = "새 이름")))   // replaced in place
            bus.updated(card(2, categoryId = "C024"))                               // left the category
            bus.updated(card(1))                                                   // newer than all, no newer page: inserted
            bus.updated(card(9))                                                   // older than the window with a next page: not inserted
            bus.deleted(id(4))                                                     // removed
            bus.updated(card(5), snapshot = SessionSnapshot("other", 9))           // another session: ignored
            advanceUntilIdle()

            val state = presenter.state.value
            assertEquals(listOf(id(1), id(3)), state.items.map { it.id })
            assertEquals("새 이름", state.items[1].product.name)
            assertEquals(9, state.totalCount) // -1 left, +1 joined, -1 deleted
            assertEquals(2, categories.catalog.calls.size) // one header re-read for the whole burst
            assertTrue(list.pages.calls.size == 1 && list.windows.calls.isEmpty()) // the list itself is never re-read
        } finally { presenter.close() }
    }

    @Test fun aNewCardAtTheNewerEdgeWithAPreviousPageIsNotInserted() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val list = ScriptedItemList()
        val presenter = CategoryListPresenter(ScriptedCategories(), list, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            list.pages.answer(ok(ItemPage(listOf(card(3), card(5)), 6, null, "previous")))
            presenter.load(headphones); advanceUntilIdle()
            bus.updated(card(1)); bus.updated(card(4)); bus.updated(card(8)); advanceUntilIdle()
            // 1 belongs to the newer page not read yet; 4 falls inside; 8 is past the oldest card and nothing is behind it.
            assertEquals(listOf(id(3), id(4), id(5), id(8)), presenter.state.value.items.map { it.id })
            assertEquals(8, presenter.state.value.totalCount)
        } finally { presenter.close() }
    }

    @Test fun purposeDetailPatchesItsCandidatesAndReReadsItsHeader() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val purposes = ScriptedPurposes()
        val pages = Script<ItemPage> { ok(ItemPage(emptyList(), 0, null)) }
        val items = object : ItemListRepository {
            override suspend fun byCategory(categoryId: String, cursor: String?, limit: Int) = error("wrong scope")
            override suspend fun byPurpose(purposeId: String, cursor: String?, limit: Int) = pages.next(purposeId to cursor)
            override suspend fun byPurposeAround(purposeId: String, anchor: String, before: Int, after: Int) = error("not used")
        }
        val presenter = PurposeDetailPresenter(purposes, items, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            pages.answer(page(2, 3, total = 2))
            presenter.load(purposeId); advanceUntilIdle()
            assertEquals(1, purposes.details.calls.size)

            val header = purposes.details.hold()
            bus.updated(card(2, purpose = null))          // the purpose was released: removed
            bus.updated(card(1, purpose = purposeId))     // joined, newest: inserted (any name or category)
            advanceUntilIdle()
            assertEquals(listOf(id(1), id(3)), presenter.state.value.items.map { it.id })
            assertEquals(2, purposes.details.calls.size)
            // A change while the re-read is in flight schedules exactly one more.
            bus.deleted(id(3)); bus.deleted(id(1)); advanceUntilIdle()
            assertEquals(2, purposes.details.calls.size)
            header.complete(ok(purposeDetail().copy(candidateCount = 0, membershipVersion = 5))); advanceUntilIdle()
            assertEquals(3, purposes.details.calls.size)
            assertTrue(presenter.state.value.items.isEmpty())
            assertEquals(1, pages.calls.size)
        } finally { presenter.close() }
    }

    /**
     * PR #29 review: a user refresh made while a change re-read waits for the header read in flight is not
     * cancelled by that re-read (the refresh already sees the change), so its failure shows and loading ends.
     */
    @Test fun aRefreshWhileTheReReadWaitsIsNotCancelledByIt() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val purposes = ScriptedPurposes()
        val pages = Script<ItemPage> { ok(ItemPage(emptyList(), 0, null)) }
        val items = object : ItemListRepository {
            override suspend fun byCategory(categoryId: String, cursor: String?, limit: Int) = error("wrong scope")
            override suspend fun byPurpose(purposeId: String, cursor: String?, limit: Int) = pages.next(purposeId to cursor)
            override suspend fun byPurposeAround(purposeId: String, anchor: String, before: Int, after: Int) = pages.next(purposeId to anchor)
        }
        val presenter = PurposeDetailPresenter(purposes, items, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            pages.answer(page(2, 3, total = 2))
            presenter.load(purposeId); advanceUntilIdle()
            purposes.details.hold()
            presenter.refresh(); advanceUntilIdle()           // header read H1 in flight
            bus.updated(card(2, purpose = purposeId)); advanceUntilIdle() // the re-read waits for H1
            val second = purposes.details.hold()
            presenter.refresh(); advanceUntilIdle()           // H1 cancelled, the user's H2 in flight
            second.complete(fail(ErrorKind.NETWORK)); advanceUntilIdle()
            assertEquals(3, purposes.details.calls.size)        // load, H1, H2: no quiet read on top of H2
            assertFalse(presenter.state.value.loading)
            assertEquals(ErrorKind.NETWORK, presenter.state.value.error?.kind)
        } finally { presenter.close() }
    }

    @Test fun aPurposeTabRefreshWhileTheReReadWaitsIsNotCancelledByIt() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val purposes = ScriptedPurposes()
        val presenter = PurposeHomePresenter(purposes, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            presenter.load(); advanceUntilIdle()
            purposes.summaries.hold()
            presenter.refresh(); advanceUntilIdle()
            bus.updated(card(1)); advanceUntilIdle()
            val second = purposes.summaries.hold()
            presenter.refresh(); advanceUntilIdle()
            second.complete(fail(ErrorKind.NETWORK)); advanceUntilIdle()
            assertEquals(3, purposes.summaries.calls.size)
            assertFalse(presenter.state.value.loading)
        } finally { presenter.close() }
    }

    @Test fun aCategoryListRefreshWhileTheReReadWaitsIsNotCancelledByIt() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val categories = ScriptedCategories()
        val list = ScriptedItemList()
        val presenter = CategoryListPresenter(categories, list, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            list.pages.answer(ok(ItemPage(listOf(card(2), card(3)), 2, null)))
            presenter.load(headphones); advanceUntilIdle()
            categories.catalog.hold()
            presenter.refresh(); advanceUntilIdle()
            bus.updated(card(1)); advanceUntilIdle()
            val second = categories.catalog.hold()
            presenter.refresh(); advanceUntilIdle()
            second.complete(ok(catalog(fashion, digital))); advanceUntilIdle()
            assertEquals(3, categories.catalog.calls.size)
        } finally { presenter.close() }
    }

    @Test fun purposeTabReReadsItsSummaryOncePerBurstAndOnlyAfterLoad() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val purposes = ScriptedPurposes()
        val presenter = PurposeHomePresenter(purposes, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            runCurrent()
            bus.updated(card(1)); advanceUntilIdle()
            assertTrue(purposes.summaries.calls.isEmpty()) // never loaded: nothing to keep fresh
            presenter.load(); advanceUntilIdle()
            bus.updated(card(1)); bus.deleted(id(2)); bus.updated(card(3)); advanceUntilIdle()
            assertEquals(2, purposes.summaries.calls.size)
            // The quiet re-read failing keeps the shown summary without a notice.
            purposes.summaries.answer(fail(ErrorKind.NETWORK))
            bus.updated(card(1)); advanceUntilIdle()
            assertEquals(3, purposes.summaries.calls.size)
            assertEquals(1, presenter.state.value.purposes.size)
            assertFalse(presenter.state.value.refreshFailed)
            assertFalse(presenter.state.value.loading)
        } finally { presenter.close() }
    }

    @Test fun homeReReadsTheSummaryOncePerBurst() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val summaries = Script<HomeSummary> { ok(HomeSummary(emptyList(), emptyList())) }
        val home = object : HomeRepository {
            override suspend fun summary() = summaries.next(Unit)
            override suspend fun group(group: HomeActionGroup, cursor: String?, limit: Int): ClientResult<ItemPage> = error("not used")
            override suspend fun groupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int): ClientResult<ItemPage> = error("not used")
        }
        val presenter = HomePresenter(
            ScriptedAuth(seen = true), MutableStateFlow(SubmissionView("A", emptyList(), emptyList())), MutableStateFlow(0L), {}, home,
            session, Clock { fixtureTime }, { 0 }, StandardTestDispatcher(testScheduler), bus.changes.events,
        )
        try {
            presenter.appeared(); advanceUntilIdle()
            bus.updated(card(1)); bus.updated(card(2)); bus.deleted(id(3)); advanceUntilIdle()
            assertEquals(2, summaries.calls.size)
            bus.updated(card(1), snapshot = SessionSnapshot("other", 7)); advanceUntilIdle()
            assertEquals(2, summaries.calls.size)
        } finally { presenter.close() }
    }

    // --- review follow-ups (m6, m8, m9) ------------------------------------------------------------

    /** m6: an in-place replace or an unrelated card does not re-read the header; a delete or a departure does. */
    @Test fun categoryHeaderIsReReadOnlyWhenMembershipMayHaveChanged() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val categories = ScriptedCategories()
        val list = ScriptedItemList()
        val presenter = CategoryListPresenter(categories, list, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            list.pages.answer(ok(ItemPage(listOf(card(2), card(3)), 2, null)))
            presenter.load(headphones); advanceUntilIdle()
            bus.updated(card(2).copy(product = ProductSnapshot(name = "새 이름"))); bus.updated(card(7, categoryId = "C024")); advanceUntilIdle()
            assertEquals(1, categories.catalog.calls.size)
            bus.deleted(id(9)); advanceUntilIdle()
            assertEquals(2, categories.catalog.calls.size)
            bus.updated(card(3, categoryId = "C024")); advanceUntilIdle()
            assertEquals(3, categories.catalog.calls.size)
            bus.updated(card(8)); advanceUntilIdle() // a member not held: it may have joined
            assertEquals(4, categories.catalog.calls.size)
        } finally { presenter.close() }
    }

    /** m8: a loaded but empty window (totalCount 0, no cursors) takes a joining card. */
    @Test fun aLoadedEmptyListTakesAJoiningCard() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val list = ScriptedItemList()
        val presenter = CategoryListPresenter(ScriptedCategories(), list, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            presenter.load(headphones); advanceUntilIdle()
            assertTrue(presenter.state.value.items.isEmpty())
            assertEquals(0, presenter.state.value.totalCount)
            bus.updated(card(1)); advanceUntilIdle()
            assertEquals(listOf(id(1)), presenter.state.value.items.map { it.id })
            assertEquals(1, presenter.state.value.totalCount)
        } finally { presenter.close() }
    }

    /** m8: a session change drops a re-read in flight and the one pending behind it. */
    @Test fun aSessionChangeCancelsTheScheduledReRead() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val purposes = ScriptedPurposes()
        val pages = Script<ItemPage> { ok(ItemPage(emptyList(), 0, null)) }
        val items = object : ItemListRepository {
            override suspend fun byCategory(categoryId: String, cursor: String?, limit: Int) = error("wrong scope")
            override suspend fun byPurpose(purposeId: String, cursor: String?, limit: Int) = pages.next(purposeId to cursor)
            override suspend fun byPurposeAround(purposeId: String, anchor: String, before: Int, after: Int) = error("not used")
        }
        val presenter = PurposeDetailPresenter(purposes, items, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            pages.answer(page(2, total = 1))
            presenter.load(purposeId); advanceUntilIdle()
            val held = purposes.details.hold()
            bus.updated(card(2, purpose = purposeId)); advanceUntilIdle()
            bus.deleted(id(2)); advanceUntilIdle() // pending behind the held re-read
            assertEquals(2, purposes.details.calls.size)
            session.changeAccount("B"); advanceUntilIdle()
            held.complete(ok(purposeDetail())); advanceUntilIdle()
            assertEquals(2, purposes.details.calls.size)
            assertEquals(PurposeDetailState(), presenter.state.value)
        } finally { presenter.close() }
    }

    /** m9: an uppercase id is canonicalized, so a held candidate's update replaces it instead of removing it. */
    @Test fun purposeDetailCanonicalizesItsId() = runTest {
        val session = MutableAuthSession().apply { changeAccount("A") }
        val bus = Bus(session)
        val pages = Script<ItemPage> { ok(ItemPage(emptyList(), 0, null)) }
        val items = object : ItemListRepository {
            override suspend fun byCategory(categoryId: String, cursor: String?, limit: Int) = error("wrong scope")
            override suspend fun byPurpose(purposeId: String, cursor: String?, limit: Int) = pages.next(purposeId to cursor)
            override suspend fun byPurposeAround(purposeId: String, anchor: String, before: Int, after: Int) = error("not used")
        }
        val presenter = PurposeDetailPresenter(ScriptedPurposes(), items, session, StandardTestDispatcher(testScheduler), bus.changes.events)
        try {
            val lettered = "abcdef00-1111-4111-8111-11111111111f"
            pages.answer(ok(ItemPage(listOf(card(2, purpose = lettered)), 1, null)))
            presenter.load(lettered.uppercase()); advanceUntilIdle()
            assertEquals(listOf<Any?>(lettered to null), pages.calls)
            bus.updated(card(2, purpose = lettered).copy(product = ProductSnapshot(name = "새 이름"))); advanceUntilIdle()
            assertEquals(listOf("새 이름"), presenter.state.value.items.map { it.product.name })
        } finally { presenter.close() }
    }
}
