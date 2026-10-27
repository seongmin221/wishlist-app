package app.wishlist.shared.presentation

import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.domain.JpegPhoto
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import app.wishlist.shared.domain.PreparedPhoto
import app.wishlist.shared.model.MediaAsset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The photo of one edit draft (C8 detail edit and the 정보 보완 flow card): a pick is prepared (KMP
 * JPEG clean-up, off the lane) and uploaded at once for the snapshot it was picked under.
 *
 * - Each pick or retry gets a new token; an answer is published only while the draft still shows that
 *   token, so a second pick supersedes the first and a dropped pick never comes back.
 * - [retry] uploads the same picked bytes again (a fresh upload: the uploader makes a new MEDIA-01 key).
 * - [revert] goes back to the photo before the pick. [drop] stops the upload (the server cleans an
 *   unused media); [reset] also forgets the photo before the pick.
 * - Publications run on [scope] (the owner's lane) inside [AuthSession.withCurrent] for the pick's
 *   snapshot and only while the job is active.
 *
 * Confined to the owner's lane. [photo] reads the draft's photo now (null: no draft); [setPhoto] writes
 * it into the draft and publishes.
 */
internal class DraftPhotoUploads(
    private val scope: CoroutineScope,
    private val session: AuthSession,
    private val dispatcher: CoroutineDispatcher,
    /** Error code of a repository step that ended in a cancellation the owner did not ask for. */
    private val stepFailure: String,
    private val upload: suspend (PreparedPhoto, SessionSnapshot) -> ClientResult<MediaAsset>,
    private val photo: () -> PhotoDraft?,
    private val setPhoto: (PhotoDraft) -> Unit,
) {
    private var job: Job? = null
    private var token = 0L
    private var bytes: PhotoBytes? = null
    private var beforePick: PhotoDraft = PhotoDraft.Keep

    /** A newly picked photo: prepared and uploaded at once. */
    fun pick(picked: PhotoBytes, snapshot: SessionSnapshot) {
        val current = photo() ?: return
        if (current !is PhotoDraft.Picked || current.status == PhotoUploadStatus.READY) beforePick = current
        bytes = picked
        start(snapshot)
    }

    /** After a FAILED photo: a fresh upload of the same picked bytes. */
    fun retry(snapshot: SessionSnapshot) {
        val current = photo() as? PhotoDraft.Picked ?: return
        if (current.status == PhotoUploadStatus.FAILED && bytes != null) start(snapshot)
    }

    /** Back to the photo before the last pick (its upload, if any, is dropped). */
    fun revert() {
        if (photo() !is PhotoDraft.Picked) return
        drop()
        setPhoto(beforePick)
        beforePick = PhotoDraft.Keep
    }

    /** Stops the upload of the current pick; its answer is dropped. */
    fun drop() {
        job?.cancel(); job = null
        bytes = null
        token++
    }

    /** [drop], and the next pick starts from [PhotoDraft.Keep]. */
    fun reset() {
        drop()
        beforePick = PhotoDraft.Keep
    }

    /** Waits for a photo still being prepared or uploaded (its job ends after it published its status). */
    suspend fun awaitUpload() {
        job?.join()
    }

    private fun start(snapshot: SessionSnapshot) {
        val picked = bytes ?: return
        job?.cancel()
        val mine = ++token
        if (photo() != null) setPhoto(PhotoDraft.Picked(mine, PhotoUploadStatus.PREPARING, null, null))
        job = scope.launch {
            val prepared = when (val r = call { JpegPhoto.prepare(picked.bytes) }) {
                is ClientResult.Failure -> {
                    commit(snapshot) { publish(mine, PhotoDraft.Picked(mine, PhotoUploadStatus.FAILED, null, r.error)) }
                    return@launch
                }
                is ClientResult.Success -> r.value
            }
            commit(snapshot) { publish(mine, PhotoDraft.Picked(mine, PhotoUploadStatus.UPLOADING, null, null)) }
            val result = call { upload(prepared, snapshot) }
            commit(snapshot) {
                publish(mine, when (result) {
                    is ClientResult.Success -> PhotoDraft.Picked(mine, PhotoUploadStatus.READY, result.value.id, null)
                    is ClientResult.Failure -> PhotoDraft.Picked(mine, PhotoUploadStatus.FAILED, null, result.error)
                })
            }
        }
    }

    /** Publishes [next] only while the draft still shows this pick ([mine]). */
    private fun publish(mine: Long, next: PhotoDraft.Picked) {
        if ((photo() as? PhotoDraft.Picked)?.token != mine) return
        setPhoto(next)
    }

    private suspend fun <T> call(block: suspend () -> ClientResult<T>): ClientResult<T> = try {
        withContext(dispatcher) { block() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive() // a real cancel propagates
        ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, stepFailure))
    }

    private suspend fun commit(snapshot: SessionSnapshot, block: () -> Unit) {
        session.withCurrent(snapshot) {
            // The lane is single-threaded: nothing can cancel this job between the check and the publish.
            if (currentCoroutineContext().isActive) block()
            ClientResult.Success(Unit)
        }
    }
}
