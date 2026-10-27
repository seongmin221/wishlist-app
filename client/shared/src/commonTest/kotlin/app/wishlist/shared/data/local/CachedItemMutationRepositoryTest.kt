package app.wishlist.shared.data.local

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** Answers every command with the queued result; [during] runs inside the call (an account switch in flight). */
private class ScriptedMutations : SnapshotItemMutationRepository {
    val results = ArrayDeque<ClientResult<*>>()
    val snapshots = mutableListOf<SessionSnapshot>()
    var during: suspend () -> Unit = {}

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> next(expected: SessionSnapshot): ClientResult<T> {
        snapshots += expected
        during()
        return results.removeFirst() as ClientResult<T>
    }

    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = error("snapshot variant expected")
    override suspend fun delete(id: String) = error("snapshot variant expected")
    override suspend fun reanalyze(id: String, idempotencyKey: String) = error("snapshot variant expected")
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) = error("snapshot variant expected")
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) = error("snapshot variant expected")
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot) = next<WishlistItem>(expected)
    override suspend fun delete(id: String, expected: SessionSnapshot) = next<Unit>(expected)
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot) = next<WishlistItem>(expected)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot) =
        next<WishlistItem>(expected)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        next<WishlistItem>(expected)
}

class CachedItemMutationRepositoryTest {
    /** The decorator over [ScriptedMutations]; [events] collects the bus from the test's background scope. */
    private class Harness(h: StoreHarness, scope: TestScope) {
        val delegate = ScriptedMutations()
        val changes = ItemChanges()
        val events = mutableListOf<ItemChange>()
        val repo = CachedItemMutationRepository(delegate, h.store, h.session, changes)

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { changes.events.collect { events += it } }
        }
    }

    @Test fun successfulCommandsUpsertTheCacheAndPublishOneUpdate() = runTest {
        withHarness { h ->
            h.session.changeAccount("A")
            val a = h.session.state.value
            val t = Harness(h, this)
            h.store.upsertItem(a, item(version = 1)).successValue()
            val edited = item(version = 2, name = "새 이름").copy(deletionImpact = DeletionImpact(null))
            t.delegate.results += ClientResult.Success(edited)
            assertEquals(edited, t.repo.edit(itemId, 1, ItemEdit(name = Change.Set("새 이름"))).successValue())
            assertEquals(listOf(a), t.delegate.snapshots)
            assertEquals("새 이름", h.store.cachedItem(a, itemId).successValue()!!.product.name)
            assertEquals(listOf<ItemChange>(ItemChange.Updated(a, edited)), t.events)

            for (call in listOf<suspend () -> ClientResult<WishlistItem>>(
                { t.repo.reanalyze(itemId, "k") },
                { t.repo.completeManually(itemId, 3, ManualCompletion("a", "C026")) },
                { t.repo.decideReview(itemId, 4, ReviewCommand(ReviewDecision.CONFIRM)) },
            )) {
                val next = item(version = t.events.size + 2)
                t.delegate.results += ClientResult.Success(next)
                call().successValue()
                assertEquals(next.version, h.store.cachedItem(a, itemId).successValue()!!.version)
                assertEquals(ItemChange.Updated(a, next), t.events.last())
            }
            assertEquals(4, t.events.size)
        }
    }

    @Test fun deleteRemovesEveryCachedVersionAndPublishesDeleted() = runTest {
        withHarness { h ->
            h.session.changeAccount("A")
            val a = h.session.state.value
            val t = Harness(h, this)
            h.store.upsertItem(a, item(version = 9)).successValue()
            t.delegate.results += ClientResult.Success(Unit)
            t.repo.delete(itemId).successValue()
            assertNull(h.store.cachedItem(a, itemId).successValue())
            assertEquals(listOf<ItemChange>(ItemChange.Deleted(a, itemId)), t.events)
        }
    }

    @Test fun failuresTouchNothing() = runTest {
        withHarness { h ->
            h.session.changeAccount("A")
            val a = h.session.state.value
            val t = Harness(h, this)
            h.store.upsertItem(a, item(version = 1)).successValue()
            val conflict = ClientError(ErrorKind.CONFLICT, "WISHLIST_ITEM_VERSION_CONFLICT", currentVersion = 3)
            t.delegate.results += ClientResult.Failure(conflict)
            assertEquals(conflict, t.repo.edit(itemId, 1, ItemEdit(brand = Change.Clear)).error())
            t.delegate.results += ClientResult.Failure(ClientError(ErrorKind.NOT_FOUND, "WISHLIST_ITEM_NOT_FOUND"))
            assertEquals(ErrorKind.NOT_FOUND, t.repo.delete(itemId).error().kind)
            assertEquals(1, h.store.cachedItem(a, itemId).successValue()!!.version)
            assertTrue(t.events.isEmpty())
        }
    }

    @Test fun staleSessionMutationNotPublished() = runTest {
        withHarness { h ->
            h.session.changeAccount("A")
            val a = h.session.state.value
            val t = Harness(h, this)
            h.store.upsertItem(a, item(version = 1)).successValue()
            // The server answered for A, but the account switched while the answer was on its way.
            t.delegate.during = { h.session.changeAccount("B") }
            t.delegate.results += ClientResult.Success(item(version = 2, name = "늦은 응답"))
            assertEquals(ErrorKind.SESSION_CHANGED, t.repo.edit(itemId, 1, ItemEdit(brand = Change.Clear)).error().kind)
            t.delegate.results += ClientResult.Success(Unit)
            assertEquals(ErrorKind.SESSION_CHANGED, t.repo.delete(itemId, a).error().kind)
            assertTrue(t.events.isEmpty())
            h.session.changeAccount("A")
            assertEquals(1, h.store.cachedItem(h.session.state.value, itemId).successValue()!!.version)
            assertNull(h.store.cachedItem(h.session.state.value, itemId).successValue()!!.deletionImpact)
        }
    }

    @Test fun busDeliversToCollectorsWithoutReplay() = runTest {
        val changes = ItemChanges()
        val snapshot = SessionSnapshot("A", 1)
        changes.emit(ItemChange.Deleted(snapshot, "early"))
        val seen = mutableListOf<ItemChange>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { changes.events.collect { seen += it } }
        changes.emit(ItemChange.Deleted(snapshot, "late"))
        assertEquals(listOf<ItemChange>(ItemChange.Deleted(snapshot, "late")), seen)
        job.cancel()
    }
}
