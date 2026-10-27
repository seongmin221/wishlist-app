package app.wishlist.shared.data.fake

import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaUploadSpec
import app.wishlist.shared.model.MediaUploadTarget
import app.wishlist.shared.repository.MediaObjectStore
import app.wishlist.shared.repository.SnapshotMediaRepository
import kotlin.time.Instant

/** Fake signed-PUT targets: `{prefix}{mediaId}`. */
internal const val FAKE_MEDIA_UPLOAD = "https://media.wishlist.invalid/upload/"

/** Fake display URLs: `{prefix}{mediaId}`; the DEBUG image hosts answer them with the stored bytes. */
internal const val FAKE_MEDIA_DISPLAY = "https://media.wishlist.invalid/display/"

internal fun fakeDisplayUrl(mediaId: String) = FAKE_MEDIA_DISPLAY + mediaId

/** Create-only conflict of the Fake object store (storage 412): the object is already there. */
internal const val OBJECT_EXISTS = "OBJECT_EXISTS"

internal enum class FakeMediaStatus { PENDING, READY, FAILED }

/** One media row (server `media_assets`) with its stored object; [declared] is the MEDIA-01 body. */
internal class FakeMediaRow(val id: String, val declared: MediaUploadSpec, val expiresAt: Instant) {
    var status = FakeMediaStatus.PENDING
    var failureReason: String? = null
    var stored: ByteArray? = null
    var storedContentType: String? = null
}

/** A MEDIA-01 answer: [replayed] is the wire's 200 + `Idempotency-Replayed` (201 otherwise). */
internal class FakeMediaIntent(val asset: MediaAsset, val replayed: Boolean)

/** MEDIA-01/02 over the Fake store's B6 rules; a stale snapshot touches no owner. */
internal class FakeMediaRepository(private val store: FakeStore) : SnapshotMediaRepository {
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String) =
        store.createMediaIntent(spec, idempotencyKey).asset()
    override suspend fun complete(mediaId: String) = store.completeMedia(mediaId)
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot) =
        store.createMediaIntent(spec, idempotencyKey, expected).asset()
    override suspend fun complete(mediaId: String, expected: SessionSnapshot) = store.completeMedia(mediaId, expected)

    private fun ClientResult<FakeMediaIntent>.asset(): ClientResult<MediaAsset> = when (this) {
        is ClientResult.Failure -> this
        is ClientResult.Success -> ClientResult.Success(value.asset)
    }
}

/** The Fake signed PUT: the target's content type is stored with the bytes; an existing object counts as uploaded. */
internal class FakeMediaObjectStore(private val store: FakeStore) : MediaObjectStore {
    override suspend fun put(target: MediaUploadTarget, bytes: ByteArray): ClientResult<Unit> {
        val contentType = target.headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        return when (val stored = store.putMediaObject(target.url, contentType, bytes)) {
            is ClientResult.Failure -> if (stored.error.code == OBJECT_EXISTS) ClientResult.Success(Unit) else stored
            is ClientResult.Success -> stored
        }
    }
}
