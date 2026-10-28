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
 * [unreadable] counts picks that could not be read as an image, [dropped] picks the Presenter did not take
 * (each one is a brief notice).
 */
internal data class PhotoPick(
    val preview: Uri? = null,
    val encoding: Boolean = false,
    val waiting: Boolean = false,
    val unreadable: Int = 0,
    val dropped: Int = 0,
)

/**
 * Re-encodes each pick off the main thread ([encodeContext]) on [scope] (the screen owner's), then hands the JPEG
 * to [deliver] (`pickPhoto` / `pickFillPhoto`; false: the Presenter cannot take a pick now — saving or 다시 분석).
 * A newer pick cancels the older encode.
 *
 * The wait (review 5b I1, final review I-1): a pick starts it with the draft's pick token at that moment; it ends
 * when the draft shows another token ([observeDraft]: the Presenter took this pick), when the encode fails, on
 * [forget] (the card changed or the edit ended), or as a drop with a notice when the Presenter did not take the sent
 * pick (refused at delivery, 다시 분석 started, or a save ran and ended without its token). Main thread only, except
 * the encode itself.
 */
internal class PhotoPicks(
    private val scope: CoroutineScope,
    private val encodeContext: CoroutineContext = Dispatchers.Default,
    private val logFailure: (String, Throwable) -> Unit = { message, e -> android.util.Log.w("WishlistPhoto", message, e) },
    private val deliver: (PhotoBytes) -> Boolean,
) {
    private val mutable = MutableStateFlow(PhotoPick())
    val state: StateFlow<PhotoPick> = mutable.asStateFlow()
    private var job: Job? = null
    private var tokenBefore: Long? = null
    private var previewBefore: Uri? = null
    private var sawBusy = false

    /** A picked image: [encode] (blocking, run on [encodeContext]) gives the JPEG or null when unreadable. */
    fun pick(preview: Uri?, beforeToken: Long?, encode: suspend () -> ByteArray?) {
        job?.cancel()
        tokenBefore = beforeToken
        // The preview of the pick the draft holds (a pick replacing a still pending one keeps the earlier one).
        if (!mutable.value.waiting) previewBefore = mutable.value.preview
        sawBusy = false
        mutable.value = mutable.value.copy(preview = preview, encoding = true, waiting = true)
        job = scope.launch {
            val bytes = withContext(encodeContext) {
                try {
                    encode()
                } catch (e: CancellationException) {
                    throw e // a newer pick or forget(): nothing to report
                } catch (e: Exception) {
                    logFailure("picked photo not encoded", e)
                    null
                } catch (e: OutOfMemoryError) {
                    // Final review M1: a decode too large for the heap is an unreadable photo, not a crash.
                    logFailure("picked photo too large to decode", e)
                    null
                }
            }
            if (bytes == null) {
                mutable.value = PhotoPick(preview = previewBefore, unreadable = mutable.value.unreadable + 1, dropped = mutable.value.dropped)
                return@launch
            }
            EditPhotoDebug.takeHold().takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
            mutable.value = mutable.value.copy(encoding = false)
            if (!deliver(PhotoBytes(bytes))) drop()
        }
    }

    /** A picked image from the Photo Picker, re-encoded by [PhotoEncoder]. */
    fun pick(resolver: ContentResolver, uri: Uri, beforeToken: Long?) = pick(uri, beforeToken) { PhotoEncoder.encode(resolver, uri) }

    /**
     * One Presenter state for a sent pick: the draft's pick token (null: no pick in the draft), [saving] and
     * [reanalyzing]. A new token means the Presenter took the pick. Without it, 다시 분석 starting, or the Presenter idle
     * again after a save, means it did not (it refuses picks while busy): the wait ends with a drop notice.
     */
    fun observeDraft(token: Long?, saving: Boolean, reanalyzing: Boolean) {
        val now = mutable.value
        if (!now.waiting || now.encoding) return
        when {
            token != null && token != tokenBefore -> mutable.value = now.copy(waiting = false)
            reanalyzing -> drop()
            saving -> sawBusy = true
            sawBusy -> drop()
        }
    }

    /** The unreadable notice was shown: it does not come back when the screen composes again. */
    fun consumeUnreadable() {
        mutable.value = mutable.value.copy(unreadable = 0)
    }

    /** The "photo not applied" notice was shown. */
    fun consumeDropped() {
        mutable.value = mutable.value.copy(dropped = 0)
    }

    fun forget() {
        job?.cancel(); job = null
        previewBefore = null
        mutable.value = PhotoPick(unreadable = mutable.value.unreadable, dropped = mutable.value.dropped)
    }

    /** The Presenter did not take the sent pick: the slot goes back to the photo the draft still holds. */
    private fun drop() {
        val now = mutable.value
        mutable.value = PhotoPick(preview = previewBefore, unreadable = now.unreadable, dropped = now.dropped + 1)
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
