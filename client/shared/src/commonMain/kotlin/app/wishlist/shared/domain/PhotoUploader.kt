package app.wishlist.shared.domain

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaStatus
import app.wishlist.shared.model.MediaUploadSpec
import app.wishlist.shared.model.MediaUploadTarget
import app.wishlist.shared.repository.MediaObjectStore
import app.wishlist.shared.repository.SnapshotMediaRepository

/**
 * One photo from [PreparedPhoto] to a READY media (B6): MEDIA-01 -> signed PUT -> MEDIA-02, all
 * for the [SessionSnapshot] the upload started under (a later account never continues it).
 *
 * Retries (and nothing else; every other failure, SESSION_CHANGED and 429 included, returns as is):
 * - MEDIA-01 503 `MEDIA_STORAGE_UNAVAILABLE`: the same key, at most twice, after 1 s and 2 s (a new
 *   key would hold one more PENDING slot);
 * - 410 `MEDIA_UPLOAD_EXPIRED` or 422 `MEDIA_INVALID_IMAGE` (from MEDIA-01 or MEDIA-02): once from the
 *   start with a new key;
 * - the PUT on NETWORK or 5xx (SERVER): at most twice, after 1 s and 2 s;
 * - MEDIA-02 409 `MEDIA_OBJECT_MISSING`: the PUT again, then one more completion;
 * - MEDIA-02 503 `MEDIA_BUSY`: after `Retry-After` (1 s when absent, kept within 1..10 s), at most twice.
 *
 * A PUT attempt (first or retry) is sent only while [currentSession] is still the upload's snapshot;
 * otherwise the upload ends with SESSION_CHANGED.
 *
 * Waits go through [delay], so cancelling the caller cancels the upload (no result, no further call).
 * Nothing is ever deleted: media left unused are cleaned up by the server after 24 hours.
 */
internal class PhotoUploader(
    private val media: SnapshotMediaRepository,
    private val store: MediaObjectStore,
    private val ids: IdGenerator,
    private val delay: suspend (Long) -> Unit,
    /** The session now; a PUT attempt for another snapshot is not sent (the signed URL carries no account). */
    private val currentSession: () -> SessionSnapshot,
) {
    suspend fun upload(photo: PreparedPhoto, expected: SessionSnapshot): ClientResult<MediaAsset> {
        val spec = MediaUploadSpec(JpegPhoto.CONTENT_TYPE, photo.bytes.size, photo.width, photo.height)
        val first = attempt(photo, spec, expected)
        return if (first is ClientResult.Failure && first.error.code in RESTART_CODES) attempt(photo, spec, expected) else first
    }

    private suspend fun attempt(photo: PreparedPhoto, spec: MediaUploadSpec, expected: SessionSnapshot): ClientResult<MediaAsset> {
        val asset = when (val intent = createIntent(spec, ids.newId(), expected)) {
            is ClientResult.Failure -> return intent
            is ClientResult.Success -> intent.value
        }
        if (asset.status == MediaStatus.READY) return ClientResult.Success(asset)
        val target = asset.upload ?: return invalidResponse()
        put(target, photo.bytes, expected)?.let { return it }
        return complete(asset.id, target, photo.bytes, expected)
    }

    private suspend fun createIntent(spec: MediaUploadSpec, key: String, expected: SessionSnapshot): ClientResult<MediaAsset> {
        var retries = 0
        while (true) {
            val result = media.createUploadIntent(spec, key, expected)
            if (result !is ClientResult.Failure || result.error.code != STORAGE_UNAVAILABLE || retries == BACKOFF_MILLIS.size) return result
            delay(BACKOFF_MILLIS[retries++])
        }
    }

    /**
     * The PUT with its transport/5xx retries: null when uploaded, else the failure. Each attempt first
     * checks that [expected] is still the session (the signed PUT itself carries no account to refuse).
     */
    private suspend fun put(target: MediaUploadTarget, bytes: ByteArray, expected: SessionSnapshot): ClientResult.Failure? {
        var retries = 0
        while (true) {
            if (currentSession() != expected) return ClientResult.Failure(ClientError(ErrorKind.SESSION_CHANGED))
            val result = store.put(target, bytes) as? ClientResult.Failure ?: return null
            if (result.error.kind !in PUT_RETRY_KINDS || retries == BACKOFF_MILLIS.size) return result
            delay(BACKOFF_MILLIS[retries++])
        }
    }

    private suspend fun complete(id: String, target: MediaUploadTarget, bytes: ByteArray, expected: SessionSnapshot): ClientResult<MediaAsset> {
        var putAgain = false
        var busyRetries = 0
        while (true) {
            val result = media.complete(id, expected)
            val error = when (result) {
                is ClientResult.Success -> return if (result.value.status == MediaStatus.READY) result else invalidResponse()
                is ClientResult.Failure -> result.error
            }
            when {
                error.code == OBJECT_MISSING && !putAgain -> {
                    putAgain = true
                    put(target, bytes, expected)?.let { return it }
                }
                error.code == BUSY && busyRetries < MAX_BUSY_RETRIES -> {
                    busyRetries++
                    delay((error.retryAfterSeconds ?: 1L).coerceIn(MIN_BUSY_WAIT_SECONDS, MAX_BUSY_WAIT_SECONDS) * 1_000)
                }
                else -> return result
            }
        }
    }

    private fun invalidResponse() = ClientResult.Failure(ClientError(ErrorKind.INVALID_RESPONSE))

    private companion object {
        const val STORAGE_UNAVAILABLE = "MEDIA_STORAGE_UNAVAILABLE"
        const val OBJECT_MISSING = "MEDIA_OBJECT_MISSING"
        const val BUSY = "MEDIA_BUSY"
        val RESTART_CODES = setOf("MEDIA_UPLOAD_EXPIRED", "MEDIA_INVALID_IMAGE")
        val PUT_RETRY_KINDS = setOf(ErrorKind.NETWORK, ErrorKind.SERVER)
        val BACKOFF_MILLIS = listOf(1_000L, 2_000L)
        const val MAX_BUSY_RETRIES = 2
        const val MIN_BUSY_WAIT_SECONDS = 1L
        const val MAX_BUSY_WAIT_SECONDS = 10L
    }
}
