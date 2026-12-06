package app.wishlist.shared.presentation

import app.wishlist.shared.model.ItemPage
import app.wishlist.shared.model.WishlistItem

/**
 * Applied once by the platform when [token] changes: scroll so [resolvedItemId] is the first visible
 * card (null: the top of the list). [sameItem] is false when the requested card left the list and the
 * server resolved a fallback; that is not an error.
 */
data class AnchorRestore(val resolvedItemId: String?, val sameItem: Boolean, val token: Long)

/**
 * The cards a list screen holds (C7 목록 window), newest first: [previousCursor] reads newer cards
 * in front, [nextCursor] older cards behind, and [anchorOf] gives a card's anchor token for the next
 * foreground/pull-to-refresh window. Immutable; the owning Presenter keeps it on its lane.
 */
internal data class ItemWindow(
    val items: List<WishlistItem>,
    val totalCount: Int?,
    val nextCursor: String?,
    val previousCursor: String?,
    private val anchors: Map<String, String>,
) {
    fun anchorOf(itemId: String): String? = anchors[itemId]

    /** A first page or an anchor window: everything held before is dropped. */
    fun replace(page: ItemPage) = ItemWindow(page.items, page.totalCount, page.nextCursor, page.previousCursor, page.anchorCursors)

    /** An older page behind: the newer edge stays; cards already held are not repeated. */
    fun append(page: ItemPage): ItemWindow {
        val known = items.mapTo(hashSetOf()) { it.id }
        return copy(items = items + page.items.filter { it.id !in known }, totalCount = page.totalCount,
            nextCursor = page.nextCursor, anchors = anchors + page.anchorCursors)
    }

    /** A newer page in front: the older edge stays; cards already held are not repeated. */
    fun prepend(page: ItemPage): ItemWindow {
        val known = items.mapTo(hashSetOf()) { it.id }
        return copy(items = page.items.filter { it.id !in known } + items, totalCount = page.totalCount,
            previousCursor = page.previousCursor, anchors = anchors + page.anchorCursors)
    }

    /**
     * A saved change of [item] (C8 [app.wishlist.shared.core.ItemChanges]): a held card is replaced when
     * [member] (it still belongs to this scope) or removed when it left. A card not held is inserted only
     * when its `createdAt DESC, id DESC` position falls inside this window (an edge with a cursor beyond it
     * is outside: that card belongs to a page not read yet). [totalCount] follows the known membership change.
     */
    fun patch(item: WishlistItem, member: Boolean): ItemWindow {
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) {
            if (member) return copy(items = items.toMutableList().also { it[index] = item })
            return remove(item.id)
        }
        if (!member) return this
        val position = items.indexOfFirst { newerFirst.compare(item, it) < 0 }.let { if (it < 0) items.size else it }
        if (position == 0 && previousCursor != null) return this
        if (position == items.size && nextCursor != null) return this
        return copy(items = items.toMutableList().also { it.add(position, item) }, totalCount = totalCount?.plus(1))
    }

    /** A deleted (or departed) card leaves the window; unknown ids change nothing. */
    fun remove(itemId: String): ItemWindow {
        if (items.none { it.id == itemId }) return this
        return copy(items = items.filter { it.id != itemId }, totalCount = totalCount?.let { maxOf(0, it - 1) })
    }

    companion object {
        val Empty = ItemWindow(emptyList(), null, null, null, emptyMap())

        /** The ITEM-02 order: `createdAt DESC, id DESC` (canonical UUID strings compare like UUIDs). */
        private val newerFirst = compareByDescending<WishlistItem> { it.createdAt }.thenByDescending { it.id }
    }
}
