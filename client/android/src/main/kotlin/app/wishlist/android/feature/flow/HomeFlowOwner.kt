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
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.presentation.HomeFlowPresenter
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow

/**
 * Entry-scoped owner of one flow screen's [HomeFlowPresenter] (C4 칸별 ViewModelStore). A session is
 * this owner's lifetime: rotation and the screen coming back keep the passes, a pop or an account change
 * clears the store and closes the Presenter.
 */
internal class HomeFlowOwner(
    val presenter: HomeFlowPresenter,
    encodeContext: CoroutineContext = Dispatchers.Default,
) : ViewModel() {
    private var started = false

    /** The card a pick was made for: a pick that lands after its card left ends without reaching another card. */
    private var pickCardId: String? = null

    /**
     * C8 정보 보완: the picked photo's preview and its JPEG re-encode, handed to `pickFillPhoto` (outlives a rotation).
     * A pick that arrives while the card saves or is sent to analysis is not taken (the Presenter would drop it).
     * A pick whose card is no longer in front (skipped while it encoded) ends quietly (PR #29 review, like iOS).
     */
    private val photos = PhotoPicks(viewModelScope, encodeContext) {
        val now = presenter.state.value
        if (now.current?.item?.id != pickCardId || now.fill == null) return@PhotoPicks null
        if (now.saving || now.reanalyzing) return@PhotoPicks false
        presenter.pickFillPhoto(it)
        true
    }
    val photoPick: StateFlow<PhotoPick> get() = photos.state

    /** The card and photo draft the screen last showed (kept here so a rotation does not read as another card). */
    private val shown = PreviewFollow()

    /** [beforeToken]: the fill draft's pick token at the tap; the pick waits until the draft shows a newer one. */
    fun pickPhoto(resolver: ContentResolver, uri: Uri, beforeToken: Long?) {
        pickCardId = presenter.state.value.current?.item?.id
        photos.pick(resolver, uri, beforeToken)
    }

    /** [pickPhoto] with its own [encode] (tests). */
    internal fun pickPhoto(preview: Uri?, beforeToken: Long?, encode: suspend () -> ByteArray?) {
        pickCardId = presenter.state.value.current?.item?.id
        photos.pick(preview, beforeToken, encode)
    }

    fun observeDraftPhoto(token: Long?, saving: Boolean, reanalyzing: Boolean) = photos.observeDraft(token, saving, reanalyzing)

    /**
     * The card in front and its photo draft, as the screen shows them: the platform preview goes with its card, or
     * once the draft no longer shows a pick (not while it still encodes). A screen composed again after a rotation
     * reports the same card and keeps the pick (PR #29 review P1).
     */
    fun observeCard(cardId: String?, photo: PhotoDraft?) {
        if (shown.shouldForget(cardId, photo)) photos.forget()
    }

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

/** Main-thread memory of the last card and photo draft seen, for dropping the platform preview at the right time. */
internal class PreviewFollow {
    private var cardId: String? = null
    private var photo: PhotoDraft? = null

    /** True when the card changed, or the draft stopped showing a pick (not while the platform still encodes). */
    fun shouldForget(nowId: String?, nowPhoto: PhotoDraft?): Boolean {
        val forget = nowId != cardId || (photo is PhotoDraft.Picked && nowPhoto !is PhotoDraft.Picked)
        cardId = nowId
        photo = nowPhoto
        return forget
    }
}
