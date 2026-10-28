package app.wishlist.android.feature.detail

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.wishlist.shared.core.ClientError
import app.wishlist.android.feature.edit.PhotoPick
import app.wishlist.android.feature.edit.PhotoPicks
import app.wishlist.shared.di.SharedRuntime
import app.wishlist.shared.presentation.ItemDetailPresenter
import app.wishlist.shared.presentation.ItemDetailState
import kotlinx.coroutines.flow.StateFlow

/**
 * Lifetime owner of one [ItemDetailPresenter] (no UI). The ViewModel keeps the Presenter across
 * configuration changes and closes it in [onCleared], i.e. when the screen's ViewModelStore is
 * cleared for good. C4's detail screen collects [state] on the main thread and forwards intents.
 */
class ItemDetailPresenterOwner(val presenter: ItemDetailPresenter) : ViewModel() {
    /** Thread-safe; repository work runs on the runtime's background dispatcher. */
    val state: StateFlow<ItemDetailState> get() = presenter.state

    /** C8: the picked photo's local preview and its JPEG re-encode (off the main thread, outlives a rotation). */
    private val photos = PhotoPicks(viewModelScope) {
        // A pick that arrives while the edit saves is not taken (the Presenter would drop it).
        if (presenter.state.value.saving) return@PhotoPicks false
        presenter.pickPhoto(it)
        true
    }
    internal val photoPick: StateFlow<PhotoPick> get() = photos.state

    /** [beforeToken]: the draft's pick token at the tap; the pick waits until the draft shows a newer one. */
    internal fun pickPhoto(resolver: ContentResolver, uri: Uri, beforeToken: Long?) = photos.pick(resolver, uri, beforeToken)

    internal fun observeDraftPhoto(token: Long?, saving: Boolean, reanalyzing: Boolean) = photos.observeDraft(token, saving, reanalyzing)

    fun consumeUnreadable() = photos.consumeUnreadable()

    fun consumeDropped() = photos.consumeDropped()

    /** The preview is dropped when the draft no longer shows a pick (revert, remove, cancel, save). */
    fun forgetPhoto() = photos.forget()

    fun load(id: String) = presenter.load(id)

    fun retry() = presenter.retry()

    /** Pull to refresh and the screen's later resumes; keeps the shown item. */
    fun refresh() = presenter.refresh()

    private var started = false

    /** The screen's first composition loads; a recomposition after a configuration change does not. */
    fun loadOnce(id: String) {
        if (started) return
        started = true
        load(id)
    }

    // Main thread only (the screen's effects); survives configuration changes with the owner.
    private var noticedError: ClientError? = null

    /**
     * Whether [state] carries a failed refresh the screen has not announced yet: an item is shown, the
     * load ended with an error, and that error instance is new. A recomposition after a configuration
     * change re-reads the same state and gets false, so the short notice does not come back.
     */
    fun takeRefreshNotice(state: ItemDetailState): Boolean {
        val error = state.error
        if (state.item == null || error == null || state.loading || error === noticedError) return false
        noticedError = error
        return true
    }

    override fun onCleared() {
        photos.forget()
        presenter.close()
    }

    companion object {
        /** Each owner gets its own Presenter from the process's single runtime. */
        fun factory(runtime: SharedRuntime): ViewModelProvider.Factory = viewModelFactory {
            initializer { ItemDetailPresenterOwner(runtime.itemDetailPresenter()) }
        }
    }
}
