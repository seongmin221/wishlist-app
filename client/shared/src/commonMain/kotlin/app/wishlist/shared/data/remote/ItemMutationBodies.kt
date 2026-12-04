package app.wishlist.shared.data.remote

import app.wishlist.shared.model.Change
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ManualCompletion
import app.wishlist.shared.model.ReviewCommand
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * B7 request bodies, built field by field so the wire is exact: Keep omits the key, Set sends the
 * value, Clear sends an explicit null (server `WishlistItemMutationRequestParser`).
 */

private fun JsonObjectBuilder.change(key: String, change: Change<String>) {
    when (change) {
        Change.Keep -> Unit
        is Change.Set -> put(key, change.value)
        Change.Clear -> put(key, JsonNull)
    }
}

/** ITEM-04 `PATCH /v1/wishlist-items/{id}`. */
internal fun itemEditBody(expectedVersion: Int, edit: ItemEdit): String = buildJsonObject {
    put("expectedVersion", expectedVersion)
    change("name", edit.name)
    change("brand", edit.brand)
    change("categoryId", edit.categoryId)
    change("purposeId", edit.purposeId)
    change("mediaId", edit.mediaId)
}.toString()

/** ITEM-07 `PUT .../manual-completion`: name and categoryId always, even when unchanged. */
internal fun manualCompletionBody(expectedVersion: Int, completion: ManualCompletion): String = buildJsonObject {
    put("expectedVersion", expectedVersion)
    put("name", completion.name)
    put("categoryId", completion.categoryId)
    change("brand", completion.brand)
    change("purposeId", completion.purposeId)
    change("mediaId", completion.mediaId)
}.toString()

/** ITEM-08 `PUT .../review-decision`. */
internal fun reviewDecisionBody(expectedVersion: Int, command: ReviewCommand): String = buildJsonObject {
    put("expectedVersion", expectedVersion)
    put("decision", command.decision.name)
    change("categoryId", command.categoryId)
    change("purposeId", command.purposeId)
}.toString()

/** ITEM-06 carries its intent in the path and the Idempotency-Key header; the body is `{}`. */
internal const val REANALYSIS_BODY = "{}"
