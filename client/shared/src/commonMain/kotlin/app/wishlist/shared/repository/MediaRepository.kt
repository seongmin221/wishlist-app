package app.wishlist.shared.repository

import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaUploadSpec
import app.wishlist.shared.model.MediaUploadTarget

/**
 * B6 user photo upload (docs/architecture/server/media-upload-api.md). Error codes are the server
 * strings verbatim: `MEDIA_UPLOAD_EXPIRED` (410, kind CONFLICT), `MEDIA_INVALID_IMAGE` (+ reason),
 * `MEDIA_OBJECT_MISSING`, `MEDIA_UPLOAD_LIMIT_REACHED` (+ retryAfter), `MEDIA_STORAGE_UNAVAILABLE`,
 * `MEDIA_BUSY` (+ retryAfter), ... The client never deletes media: the server cleans up unreferenced
 * media 24 hours after they lose (or never get) an item.
 */
interface MediaRepository {
    /**
     * MEDIA-01 `POST /v1/media/upload-intents`. 201 for a new intent, 200 for a replay of the same
     * canonical UUID [idempotencyKey] (a fresh signature, the first deadline; READY: no upload).
     */
    suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String): ClientResult<MediaAsset>

    /** MEDIA-02 `POST /v1/media/{id}/completion` (no body): verifies the uploaded object, READY on success. */
    suspend fun complete(mediaId: String): ClientResult<MediaAsset>
}

/**
 * The MEDIA commands for one session snapshot (Kotlin-internal): a stale [expected] is
 * SESSION_CHANGED and nothing is sent, so one upload never continues under another account.
 */
internal interface SnapshotMediaRepository : MediaRepository {
    suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot): ClientResult<MediaAsset>
    suspend fun complete(mediaId: String, expected: SessionSnapshot): ClientResult<MediaAsset>
}

/**
 * The signed PUT to object storage. It is not an account request: no Authorization header, the
 * target's headers verbatim. An object already stored at the target (HTTP 412 from the create-only
 * precondition) counts as uploaded, because MEDIA-02 verifies whatever is there.
 */
internal interface MediaObjectStore {
    suspend fun put(target: MediaUploadTarget, bytes: ByteArray): ClientResult<Unit>
}
