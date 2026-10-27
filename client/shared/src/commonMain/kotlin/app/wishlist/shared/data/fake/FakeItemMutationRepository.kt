package app.wishlist.shared.data.fake

import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ManualCompletion
import app.wishlist.shared.model.ReviewCommand
import app.wishlist.shared.repository.SnapshotItemMutationRepository

/** ITEM-04~08 over the Fake store's B7 rules; a stale snapshot touches no owner. */
internal class FakeItemMutationRepository(private val store: FakeStore) : SnapshotItemMutationRepository {
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = store.editItem(id, expectedVersion, edit)
    override suspend fun delete(id: String) = store.delete(id)
    override suspend fun reanalyze(id: String, idempotencyKey: String) = store.reanalyze(id, idempotencyKey)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) =
        store.completeManually(id, expectedVersion, completion)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) =
        store.decideReview(id, expectedVersion, command)
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot) =
        store.editItem(id, expectedVersion, edit, expected)
    override suspend fun delete(id: String, expected: SessionSnapshot) = store.delete(id, expected)
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot) =
        store.reanalyze(id, idempotencyKey, expected)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot) =
        store.completeManually(id, expectedVersion, completion, expected)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        store.decideReview(id, expectedVersion, command, expected)
}
