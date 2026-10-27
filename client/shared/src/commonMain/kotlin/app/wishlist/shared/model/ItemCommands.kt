package app.wishlist.shared.model

/**
 * One field of a B7 item command: [Keep] omits the key (the stored value stays), [Set] sends the
 * value and [Clear] sends an explicit `null` (an optional value is cleared).
 */
sealed interface Change<out T> {
    data object Keep : Change<Nothing>
    data class Set<T>(val value: T) : Change<T>
    data object Clear : Change<Nothing>
}

/**
 * ITEM-04 edit. Only changed fields are sent (Keep is omitted). The name and the category can never
 * be cleared (the server rejects their `null`), so [Change.Clear] there is a programming error.
 */
data class ItemEdit(
    val name: Change<String> = Change.Keep,
    val brand: Change<String> = Change.Keep,
    val categoryId: Change<String> = Change.Keep,
    val purposeId: Change<String> = Change.Keep,
    val mediaId: Change<String> = Change.Keep,
) {
    init {
        require(name != Change.Clear) { "The item name cannot be cleared" }
        require(categoryId != Change.Clear) { "The category cannot be cleared" }
    }

    /** No field to send: the server answers 422 for such a PATCH. */
    val isEmpty: Boolean
        get() = name == Change.Keep && brand == Change.Keep && categoryId == Change.Keep &&
            purposeId == Change.Keep && mediaId == Change.Keep
}

/** ITEM-07 manual completion: [name] and [categoryId] are always sent (even when unchanged). */
data class ManualCompletion(
    val name: String,
    val categoryId: String,
    val brand: Change<String> = Change.Keep,
    val purposeId: Change<String> = Change.Keep,
    val mediaId: Change<String> = Change.Keep,
)

enum class ReviewDecision { CONFIRM, DEFER }

/** ITEM-08 review decision, optionally with the card's category/purpose draft (purpose Clear = unassigned). */
data class ReviewCommand(
    val decision: ReviewDecision,
    val categoryId: Change<String> = Change.Keep,
    val purposeId: Change<String> = Change.Keep,
) {
    init { require(categoryId != Change.Clear) { "The category cannot be cleared" } }
}

/**
 * What deleting the item changes for its purpose. Only single-item responses (ITEM-03, ITEM-04/06/07/08)
 * carry it; list and home cards never do. [purpose] is null when the item has no purpose.
 */
data class DeletionImpact(val purpose: PurposeImpact?)

/** [candidateCount] counts every ACTIVE item of the purpose, this one included; [remainingCount] = count - 1. */
data class PurposeImpact(val id: String, val name: String, val candidateCount: Int, val remainingCount: Int)
