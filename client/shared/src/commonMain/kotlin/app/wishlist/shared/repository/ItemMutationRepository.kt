package app.wishlist.shared.repository

import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ManualCompletion
import app.wishlist.shared.model.ReviewCommand
import app.wishlist.shared.model.WishlistItem

/**
 * B7 user changes of one saved item. Error codes are the server strings verbatim
 * (`WISHLIST_ITEM_VERSION_CONFLICT`/`WISHLIST_ITEM_STATE_CONFLICT` with currentVersion,
 * `INVALID_WISHLIST_ITEM_INPUT` with fields, `*_NOT_AVAILABLE`, `WISHLIST_ITEM_NOT_FOUND`, ...).
 */
interface ItemMutationRepository {
    /** ITEM-04 `PATCH /v1/wishlist-items/{id}`: only changed fields; no real change keeps the version. */
    suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit): ClientResult<WishlistItem>

    /** ITEM-05 `DELETE /v1/wishlist-items/{id}` (no version); deleting an already deleted item also succeeds. */
    suspend fun delete(id: String): ClientResult<Unit>

    /** ITEM-06 `POST .../analysis-attempts`: one new UUID key per user action, the same key for its retries. */
    suspend fun reanalyze(id: String, idempotencyKey: String): ClientResult<WishlistItem>

    /** ITEM-07 `PUT .../manual-completion`. */
    suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion): ClientResult<WishlistItem>

    /** ITEM-08 `PUT .../review-decision`. */
    suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand): ClientResult<WishlistItem>
}

/**
 * The B7 commands for one session snapshot (Kotlin-internal; the public facade stays
 * [ItemMutationRepository]). A command made for [expected] is never sent for another account: if the
 * session is no longer [expected], the result is SESSION_CHANGED and nothing is sent or stored.
 */
internal interface SnapshotItemMutationRepository : ItemMutationRepository {
    suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot): ClientResult<WishlistItem>
    suspend fun delete(id: String, expected: SessionSnapshot): ClientResult<Unit>
    suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot): ClientResult<WishlistItem>
    suspend fun completeManually(
        id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot,
    ): ClientResult<WishlistItem>
    suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot): ClientResult<WishlistItem>
}
