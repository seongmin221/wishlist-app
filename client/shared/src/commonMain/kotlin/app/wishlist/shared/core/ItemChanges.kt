package app.wishlist.shared.core

import app.wishlist.shared.model.WishlistItem
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** A saved user change of one item, for the account of [snapshot] (consumers drop other snapshots). */
internal sealed interface ItemChange {
    val snapshot: SessionSnapshot

    data class Updated(override val snapshot: SessionSnapshot, val item: WishlistItem) : ItemChange
    data class Deleted(override val snapshot: SessionSnapshot, val id: String) : ItemChange
}

/**
 * The runtime's in-memory change bus: the mutation cache decorator publishes every successful B7
 * result here so other screens can patch their windows or re-read once. No replay (a screen opened
 * later reads fresh data) and never a timer. [emit] never suspends, so it is safe inside the session
 * gate; when collectors lag far behind, the oldest events are dropped (each one only triggers a re-read).
 */
internal class ItemChanges {
    private val flow = MutableSharedFlow<ItemChange>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<ItemChange> = flow.asSharedFlow()

    fun emit(change: ItemChange) {
        flow.tryEmit(change)
    }

    private companion object {
        const val BUFFER = 64
    }
}
