package app.wishlist.shared.presentation

/**
 * A photo the platform picked and encoded as JPEG (rotation applied, long edge at most 2048 px), handed
 * to [ItemDetailPresenter.pickPhoto]. The bytes are copied in, so later changes by the caller never reach
 * the upload. iOS builds it from `NSData` with `PhotoBytesIosKt.photoBytes(data:)` (one memcpy).
 */
class PhotoBytes internal constructor(internal val bytes: ByteArray, @Suppress("UNUSED_PARAMETER") owned: Boolean) {
    constructor(bytes: ByteArray) : this(bytes.copyOf(), owned = true)

    val size: Int get() = bytes.size
}
