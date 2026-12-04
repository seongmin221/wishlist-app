package app.wishlist.shared.model

import kotlin.time.Instant

/**
 * B6 media state in a successful MEDIA-01/02 answer. FAILED, DELETING and DELETED rows never come
 * back as a value: the server answers them as `MEDIA_INVALID_IMAGE` (422) or `MEDIA_UPLOAD_EXPIRED` (410).
 */
enum class MediaStatus { PENDING, READY }

/**
 * The signed PUT of a PENDING media. [headers] are sent exactly as given (they are part of the
 * signature) and no Authorization header is added. [expiresAt] is the first intent's deadline: a
 * replay re-signs the URL but never extends it.
 */
data class MediaUploadTarget(val url: String, val headers: Map<String, String>, val expiresAt: Instant)

/**
 * One MEDIA-01/02 answer. PENDING carries the declared values and an [upload] target; READY carries
 * the verified values, no [upload], and a [displayUrl] (null when the server could not sign one).
 */
data class MediaAsset(
    val id: String,
    val status: MediaStatus,
    val byteSize: Int,
    val width: Int,
    val height: Int,
    val upload: MediaUploadTarget?,
    val displayUrl: String?,
)

/** The MEDIA-01 body: the prepared bytes' real size and the SOF dimensions (rotation applied). */
data class MediaUploadSpec(val contentType: String, val byteSize: Int, val width: Int, val height: Int)
