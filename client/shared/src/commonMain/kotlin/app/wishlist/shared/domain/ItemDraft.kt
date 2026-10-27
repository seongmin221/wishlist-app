package app.wishlist.shared.domain

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.PurposeStyleKeys
import app.wishlist.shared.model.ValueSource
import app.wishlist.shared.model.WishlistItem

/** A category chosen in the edit draft; [name] is for display only (only the id is sent). */
data class CategoryRef(val id: String, val name: String?)

/** A purpose chosen in the edit draft; [colorKey]/[iconKey] are UI keys (`coral`, `music`) like [app.wishlist.shared.model.PurposeOption]'s. */
data class PurposeRef(val id: String, val name: String?, val colorKey: String?, val iconKey: String?)

enum class PhotoUploadStatus { PREPARING, UPLOADING, READY, FAILED }

/**
 * The photo part of an edit draft. [Keep]: the item's photo stays. [Removed]: the user photo is
 * released (`mediaId: null`; the analysis image or none comes back). [Picked]: a photo the user just
 * chose; [token] identifies this pick (a newer pick or a retry gets a new one), [mediaId] is set once
 * READY, [error] once FAILED. The platform shows its own local preview of the pick.
 */
sealed interface PhotoDraft {
    data object Keep : PhotoDraft
    data object Removed : PhotoDraft
    data class Picked(val token: Long, val status: PhotoUploadStatus, val mediaId: String?, val error: ClientError?) : PhotoDraft
}

/** An edit draft of one item (FProductEdit / FProductFillEdit). Text is kept exactly as typed. */
data class ItemDraft(
    val name: String,
    val brand: String,
    val category: CategoryRef?,
    val purpose: PurposeRef?,
    val photo: PhotoDraft,
)

/** The edit screen's fields, for changes and input errors. */
enum class DraftField { NAME, BRAND, CATEGORY, PURPOSE, PHOTO }

/**
 * B7 draft rules: what changed against the stored item (only that is sent), which changed values are
 * invalid (B7 decision 1, the server's `UserTextRules` via [CategoryInputRules]: 1~200 code points, one
 * line, no control or invisible direction characters, whitespace only = empty), which command saves it
 * (decision 5) and how a draft follows a newer item after a 409.
 */
object ItemDraftRules {
    /** Name and brand limit in Unicode code points. */
    const val TEXT_LIMIT = 200

    fun from(item: WishlistItem): ItemDraft = ItemDraft(
        name = item.product.name ?: "",
        brand = item.product.brand ?: "",
        category = item.category.id?.let { CategoryRef(it, item.category.name) },
        purpose = item.purpose.id?.let { id ->
            PurposeRef(id, item.purpose.name, item.purpose.colorKey?.let(PurposeStyleKeys::colorFromWire),
                item.purpose.iconKey?.let(PurposeStyleKeys::iconFromWire))
        },
        photo = PhotoDraft.Keep,
    )

    fun changedFields(item: WishlistItem, draft: ItemDraft): Set<DraftField> = buildSet {
        if (textChanged(item.product.name, draft.name)) add(DraftField.NAME)
        if (textChanged(item.product.brand, draft.brand)) add(DraftField.BRAND)
        if (draft.category?.id != item.category.id) add(DraftField.CATEGORY)
        if (draft.purpose?.id != item.purpose.id) add(DraftField.PURPOSE)
        if (photoChanged(item, draft.photo)) add(DraftField.PHOTO)
    }

    /**
     * Changed name/brand values that break the text rules (a brand emptied to whitespace is a clear, not
     * text). The name can never be emptied. [completing] (ITEM-07) also needs a name and a category, even
     * unchanged; an unchanged stored name is never re-checked for length or lines.
     */
    fun invalidFields(item: WishlistItem, draft: ItemDraft, completing: Boolean): Set<DraftField> = buildSet {
        val changed = changedFields(item, draft)
        if (DraftField.NAME in changed && !isValidText(draft.name)) add(DraftField.NAME)
        if (completing && CategoryInputRules.isBlank(draft.name)) add(DraftField.NAME)
        if (DraftField.BRAND in changed && !CategoryInputRules.isBlank(draft.brand) && !isValidText(draft.brand)) add(DraftField.BRAND)
        if (completing && draft.category == null) add(DraftField.CATEGORY)
    }

    /** ITEM-07 (manual completion) instead of ITEM-04: the server allows it and the item still needs completing. */
    fun usesManualCompletion(item: WishlistItem): Boolean =
        ItemAction.MANUAL_COMPLETE in item.allowedActions && DetailKinds.of(item).kind == DetailKind.INCOMPLETE

    /**
     * [draft] (made over [original]) moved onto [latest]: the fields the user changed keep the user's
     * value, every other field takes [latest]'s. A photo removal whose user photo is gone becomes [PhotoDraft.Keep].
     */
    fun rebase(original: WishlistItem, latest: WishlistItem, draft: ItemDraft): ItemDraft {
        val changed = changedFields(original, draft)
        val fresh = from(latest)
        return ItemDraft(
            name = if (DraftField.NAME in changed) draft.name else fresh.name,
            brand = if (DraftField.BRAND in changed) draft.brand else fresh.brand,
            category = if (DraftField.CATEGORY in changed) draft.category else fresh.category,
            purpose = if (DraftField.PURPOSE in changed) draft.purpose else fresh.purpose,
            photo = when {
                DraftField.PHOTO !in changed -> PhotoDraft.Keep
                draft.photo == PhotoDraft.Removed && !hasUserPhoto(latest) -> PhotoDraft.Keep
                else -> draft.photo
            },
        )
    }

    /** True when the item shows the user's own photo (B6), which `고른 사진 빼기` can release. */
    fun hasUserPhoto(item: WishlistItem): Boolean =
        item.product.imageMediaId != null || item.product.imageSource == ValueSource.USER

    /** The B7 item text rule for a value that is checked: not empty, at most [TEXT_LIMIT] code points, one line. */
    fun isValidText(text: String): Boolean = !CategoryInputRules.isBlank(text) &&
        CategoryInputRules.codePoints(text) <= TEXT_LIMIT && !CategoryInputRules.hasForbidden(text, allowLineBreaks = false)

    /** Whitespace only counts as empty, on both sides. */
    private fun textChanged(stored: String?, typed: String): Boolean {
        val before = stored ?: ""
        if (CategoryInputRules.isBlank(before) && CategoryInputRules.isBlank(typed)) return false
        return before != typed
    }

    private fun photoChanged(item: WishlistItem, photo: PhotoDraft): Boolean = when (photo) {
        PhotoDraft.Keep -> false
        PhotoDraft.Removed -> hasUserPhoto(item)
        is PhotoDraft.Picked -> true
    }
}
