package app.wishlist.android.feature.edit

import android.content.ContentResolver
import android.net.Uri
import app.wishlist.shared.presentation.PhotoBytes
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
 * prepares and uploads it; [encoding] is true while [PhotoEncoder] runs; [unreadable] counts picks that
 * could not be read as an image (each one is a brief notice).
 */
internal data class PhotoPick(val preview: Uri? = null, val encoding: Boolean = false, val unreadable: Int = 0)

/**
 * Re-encodes each pick off the main thread on [scope] (the detail owner's), then hands the JPEG to
 * [deliver] (`ItemDetailPresenter.pickPhoto`). A newer pick cancels the older encode.
 */
internal class PhotoPicks(private val scope: CoroutineScope, private val deliver: (PhotoBytes) -> Unit) {
    private val mutable = MutableStateFlow(PhotoPick())
    val state: StateFlow<PhotoPick> = mutable.asStateFlow()
    private var job: Job? = null

    fun pick(resolver: ContentResolver, uri: Uri) {
        job?.cancel()
        mutable.value = mutable.value.copy(preview = uri, encoding = true)
        job = scope.launch {
            val bytes = withContext(Dispatchers.Default) {
                runCatching { PhotoEncoder.encode(resolver, uri) }.onFailure { android.util.Log.w("WishlistPhoto", "picked photo not encoded", it) }.getOrNull()
            }
            if (bytes == null) {
                mutable.value = PhotoPick(unreadable = mutable.value.unreadable + 1)
                return@launch
            }
            EditPhotoDebug.takeHold().takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
            mutable.value = mutable.value.copy(encoding = false)
            deliver(PhotoBytes(EditPhotoDebug.take(bytes)))
        }
    }

    fun forget() {
        job?.cancel(); job = null
        mutable.value = PhotoPick(unreadable = mutable.value.unreadable)
    }
}

/**
 * DEBUG device-check hooks (set only from `src/debug`): the next encoded photo is cut short, so KMP's
 * JPEG check fails it and the photo slot shows its failed state (`다시 시도` · `되돌리기`). DebugControls
 * has no MEDIA-01 failure hook for the app; see the C8 task 5a report.
 */
object EditPhotoDebug {
    @Volatile var failNextPhoto = false

    /** The next pick waits this long before it is handed over (the uploading state on a device). */
    @Volatile var holdNextMs = 0L

    internal fun takeHold(): Long = holdNextMs.also { holdNextMs = 0L }

    internal fun take(bytes: ByteArray): ByteArray {
        if (!failNextPhoto) return bytes
        failNextPhoto = false
        return bytes.copyOf(minOf(bytes.size, 64))
    }
}
