package app.wishlist.shared.data.local

import app.wishlist.shared.core.*
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.LocalStore
import app.wishlist.shared.repository.SnapshotItemMutationRepository

/**
 * Sole owner of B7 result propagation. Flow per command: snapshot -> delegate (sent for that
 * snapshot) -> cache write for the snapshot's account (an item is upserted with the GET rule, a
 * delete removes every cached version) -> [ItemChanges] event, published inside that snapshot's
 * session gate. A late answer after an account switch is SESSION_CHANGED: nothing is cached or
 * published. Failures change nothing. A cache write that fails for another reason does not turn
 * the server's success into a failure (the change happened; the next read repairs the cache), but
 * the change is still published so open screens follow it.
 */
internal class CachedItemMutationRepository(
    internal val delegate: SnapshotItemMutationRepository,
    private val store: LocalStore,
    private val session: AuthSession,
    private val changes: ItemChanges,
) : SnapshotItemMutationRepository {
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = edit(id, expectedVersion, edit, session.state.value)
    override suspend fun delete(id: String) = delete(id, session.state.value)
    override suspend fun reanalyze(id: String, idempotencyKey: String) = reanalyze(id, idempotencyKey, session.state.value)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) =
        completeManually(id, expectedVersion, completion, session.state.value)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) =
        decideReview(id, expectedVersion, command, session.state.value)

    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot) =
        updated(expected, delegate.edit(id, expectedVersion, edit, expected))

    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot) =
        updated(expected, delegate.reanalyze(id, idempotencyKey, expected))

    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot) =
        updated(expected, delegate.completeManually(id, expectedVersion, completion, expected))

    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        updated(expected, delegate.decideReview(id, expectedVersion, command, expected))

    override suspend fun delete(id: String, expected: SessionSnapshot): ClientResult<Unit> {
        val result = delegate.delete(id, expected)
        if (result is ClientResult.Failure) return result
        val key = canonicalUuidOrNull(id) ?: id
        return publish(expected, store.removeCachedItem(expected, key, Int.MAX_VALUE), ItemChange.Deleted(expected, key), Unit)
    }

    private suspend fun updated(snapshot: SessionSnapshot, result: ClientResult<WishlistItem>): ClientResult<WishlistItem> {
        if (result !is ClientResult.Success) return result
        val item = result.value
        return publish(snapshot, store.upsertItem(snapshot, item), ItemChange.Updated(snapshot, item), item)
    }

    private suspend fun <T> publish(snapshot: SessionSnapshot, write: ClientResult<Unit>, change: ItemChange, value: T): ClientResult<T> {
        if (write is ClientResult.Failure && write.error.kind == ErrorKind.SESSION_CHANGED) return write
        // Publication and the account check are atomic: no event ever reaches another account's screens.
        return session.withCurrent(snapshot) {
            changes.emit(change)
            ClientResult.Success(value)
        }
    }
}
