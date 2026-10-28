package app.wishlist.android.feature.flow

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.wishlist.android.feature.edit.PhotoPick
import app.wishlist.android.feature.edit.PhotoPicks
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.presentation.HomeFlowPresenter
import kotlinx.coroutines.flow.StateFlow

/**
 * Entry-scoped owner of one flow screen's [HomeFlowPresenter] (C4 칸별 ViewModelStore). A session is
 * this owner's lifetime: rotation and the screen coming back keep the passes, a pop or an account change
 * clears the store and closes the Presenter.
 */
internal class HomeFlowOwner(val presenter: HomeFlowPresenter) : ViewModel() {
    private var started = false

    /**
     * C8 정보 보완: the picked photo's preview and its JPEG re-encode, handed to `pickFillPhoto` (outlives a rotation).
     * A pick that arrives while the card saves or is sent to analysis is not taken (the Presenter would drop it).
     */
    private val photos = PhotoPicks(viewModelScope) {
        val now = presenter.state.value
        if (now.saving || now.reanalyzing) return@PhotoPicks false
        presenter.pickFillPhoto(it)
        true
    }
    val photoPick: StateFlow<PhotoPick> get() = photos.state

    /** [beforeToken]: the fill draft's pick token at the tap; the pick waits until the draft shows a newer one. */
    fun pickPhoto(resolver: ContentResolver, uri: Uri, beforeToken: Long?) = photos.pick(resolver, uri, beforeToken)

    fun observeDraftPhoto(token: Long?, saving: Boolean, reanalyzing: Boolean) = photos.observeDraft(token, saving, reanalyzing)

    fun forgetPhoto() = photos.forget()

    fun consumeUnreadable() = photos.consumeUnreadable()

    fun consumeDropped() = photos.consumeDropped()

    /** The card the open category / purpose sheet belongs to (outlives a rotation with the sheet). */
    val sheetCard = SheetCardGate()

    /** Starts the flow on the screen's first composition only (not again after rotation or a covered route). */
    fun startOnce(group: HomeActionGroup, startAnchor: String?) {
        if (started) return
        started = true
        presenter.start(group, startAnchor)
    }

    override fun onCleared() {
        photos.forget()
        presenter.close()
    }

    companion object {
        fun of(store: ViewModelStoreOwner, make: () -> HomeFlowPresenter): HomeFlowOwner =
            ViewModelProvider(store, viewModelFactory { initializer { HomeFlowOwner(make()) } })["home.flow", HomeFlowOwner::class.java]
    }
}
