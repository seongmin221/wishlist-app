package app.wishlist.android.feature.edit

import android.content.ContentResolver
import android.net.Uri
import app.wishlist.shared.presentation.PhotoBytes
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The platform side of a photo pick: [preview] is the picked image shown in the photo slot while KMP
 * prepares and uploads it; [encoding] is true while [PhotoEncoder] runs; [waiting] is true from the pick until
 * the Presenter's draft shows it (the encode is part of the upload: 저장 waits and the photo controls lock);
 * [unreadable] counts picks that could not be read as an image (each one is a brief notice).
 */
internal data class PhotoPick(
    val preview: Uri? = null,
    val encoding: Boolean = false,
    val waiting: Boolean = false,
    val unreadable: Int = 0,
)

/**
 * Re-encodes each pick off the main thread ([encodeContext]) on [scope] (the screen owner's), then hands the JPEG
 * to [deliver] (`pickPhoto` / `pickFillPhoto`). A newer pick cancels the older encode.
 *
 * The wait (review 5b I1): a pick starts it with the draft's pick token at that moment; it ends when the draft
 * shows another token ([observeDraftToken]: the Presenter took this pick), when the encode fails, or on [forget]
 * (the card changed or the edit ended). Main thread only, except the encode itself.
 */
internal class PhotoPicks(
    private val scope: CoroutineScope,
    private val encodeContext: CoroutineContext = Dispatchers.Default,
    private val deliver: (PhotoBytes) -> Unit,
) {
    private val mutable = MutableStateFlow(PhotoPick())
    val state: StateFlow<PhotoPick> = mutable.asStateFlow()
    private var job: Job? = null
    private var tokenBefore: Long? = null

    /** A picked image: [encode] (blocking, run on [encodeContext]) gives the JPEG or null when unreadable. */
    fun pick(preview: Uri?, beforeToken: Long?, encode: suspend () -> ByteArray?) {
        job?.cancel()
        tokenBefore = beforeToken
        mutable.value = mutable.value.copy(preview = preview, encoding = true, waiting = true)
        job = scope.launch {
            val bytes = withContext(encodeContext) {
                try {
                    encode()
                } catch (e: CancellationException) {
                    throw e // a newer pick or forget(): nothing to report
                } catch (e: Exception) {
                    android.util.Log.w("WishlistPhoto", "picked photo not encoded", e)
                    null
                }
            }
            if (bytes == null) {
                mutable.value = PhotoPick(unreadable = mutable.value.unreadable + 1)
                return@launch
            }
            EditPhotoDebug.takeHold().takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
            mutable.value = mutable.value.copy(encoding = false)
            deliver(PhotoBytes(bytes))
        }
    }

    /** A picked image from the Photo Picker, re-encoded by [PhotoEncoder]. */
    fun pick(resolver: ContentResolver, uri: Uri, beforeToken: Long?) = pick(uri, beforeToken) { PhotoEncoder.encode(resolver, uri) }

    /** The draft's pick token now (null: no pick in the draft). A new one means the Presenter took the sent pick. */
    fun observeDraftToken(token: Long?) {
        val now = mutable.value
        if (!now.waiting || now.encoding || token == null || token == tokenBefore) return
        mutable.value = now.copy(waiting = false)
    }

    /** The unreadable notice was shown: it does not come back when the screen composes again. */
    fun consumeUnreadable() {
        mutable.value = mutable.value.copy(unreadable = 0)
    }

    fun forget() {
        job?.cancel(); job = null
        mutable.value = PhotoPick(unreadable = mutable.value.unreadable)
    }
}

/**
 * DEBUG device-check hook (set only from `src/debug`): the next pick waits [holdNextMs] before it is handed over,
 * so the uploading state can be seen on a device. Upload failures use `DebugControls.failNextItemMutation(MEDIA_01)`.
 */
object EditPhotoDebug {
    @Volatile var holdNextMs = 0L

    internal fun takeHold(): Long = holdNextMs.also { holdNextMs = 0L }
}
