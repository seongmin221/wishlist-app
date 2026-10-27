package app.wishlist.shared.presentation

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.domain.CategoryInputRules
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.model.ManualCompletion

/**
 * The B7 commands an [ItemDraft] saves with (ITEM-04 changed fields only, ITEM-07 with name and category
 * always) and how their answers map back to the screen, shared by the detail edit and the 정보 보완 flow.
 */
internal object DraftCommands {
    const val STATE_CONFLICT = "WISHLIST_ITEM_STATE_CONFLICT"

    /** 409s answered by reading ITEM-03 again. */
    val EDIT_CONFLICTS = setOf("WISHLIST_ITEM_VERSION_CONFLICT", STATE_CONFLICT)

    /** Failures after which the same ITEM-06 action retries with the same Idempotency-Key. */
    val RETRY_SAME_KEY = setOf(ErrorKind.NETWORK, ErrorKind.TIMEOUT, ErrorKind.SERVER)

    /** Server `details.fields` of ITEM-04/07 → the screen's fields. */
    private val WIRE_FIELDS = mapOf(
        "name" to DraftField.NAME, "brand" to DraftField.BRAND, "categoryId" to DraftField.CATEGORY,
        "purposeId" to DraftField.PURPOSE, "mediaId" to DraftField.PHOTO,
    )

    fun edit(draft: ItemDraft, changed: Set<DraftField>) = ItemEdit(
        name = if (DraftField.NAME in changed) Change.Set(draft.name) else Change.Keep,
        brand = brand(draft, changed),
        categoryId = draft.category?.takeIf { DraftField.CATEGORY in changed }?.let { Change.Set(it.id) } ?: Change.Keep,
        purposeId = purpose(draft, changed),
        mediaId = media(draft, changed),
    )

    /** ITEM-07 always sends the name and the category (checked present by [ItemDraftRules.invalidFields]). */
    fun completion(draft: ItemDraft, changed: Set<DraftField>) = ManualCompletion(
        name = draft.name,
        categoryId = checkNotNull(draft.category).id,
        brand = brand(draft, changed),
        purposeId = purpose(draft, changed),
        mediaId = media(draft, changed),
    )

    /** The fields a save failure marks (`*_NOT_AVAILABLE` 409, 422 `details.fields`); empty for any other failure. */
    fun fieldsOf(error: ClientError): Set<DraftField> = when (error.code) {
        "CATEGORY_NOT_AVAILABLE" -> setOf(DraftField.CATEGORY)
        "PURPOSE_NOT_AVAILABLE" -> setOf(DraftField.PURPOSE)
        "MEDIA_NOT_AVAILABLE" -> setOf(DraftField.PHOTO)
        "INVALID_WISHLIST_ITEM_INPUT" -> error.fields.mapNotNullTo(mutableSetOf()) { WIRE_FIELDS[it] }
        else -> emptySet()
    }

    private fun brand(draft: ItemDraft, changed: Set<DraftField>): Change<String> = when {
        DraftField.BRAND !in changed -> Change.Keep
        CategoryInputRules.isBlank(draft.brand) -> Change.Clear
        else -> Change.Set(draft.brand)
    }

    private fun purpose(draft: ItemDraft, changed: Set<DraftField>): Change<String> = when {
        DraftField.PURPOSE !in changed -> Change.Keep
        else -> draft.purpose?.let { Change.Set(it.id) } ?: Change.Clear
    }

    private fun media(draft: ItemDraft, changed: Set<DraftField>): Change<String> {
        if (DraftField.PHOTO !in changed) return Change.Keep
        return when (val photo = draft.photo) {
            PhotoDraft.Keep -> Change.Keep
            PhotoDraft.Removed -> Change.Clear
            is PhotoDraft.Picked -> photo.mediaId?.let { Change.Set(it) } ?: Change.Keep
        }
    }
}
