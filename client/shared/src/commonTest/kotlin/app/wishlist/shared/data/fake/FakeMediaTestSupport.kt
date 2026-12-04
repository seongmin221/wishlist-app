@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.fake

import app.wishlist.shared.domain.JpegFixtures
import app.wishlist.shared.model.MediaUploadSpec
import kotlin.uuid.Uuid

/** A PENDING photo of the store's current owner (MEDIA-01 only); its id. */
internal suspend fun FakeStore.pendingMedia(bytes: ByteArray = JpegFixtures.jpeg(width = 8, height = 6)): String =
    createMediaIntent(MediaUploadSpec("image/jpeg", bytes.size, 8, 6), Uuid.random().toString()).successValue().asset.id

/** A READY photo of the store's current owner (MEDIA-01, PUT, MEDIA-02); its id. */
internal suspend fun FakeStore.readyMedia(bytes: ByteArray = JpegFixtures.jpeg(width = 8, height = 6)): String {
    val pending = createMediaIntent(MediaUploadSpec("image/jpeg", bytes.size, 8, 6), Uuid.random().toString()).successValue().asset
    putMediaObject(pending.upload!!.url, "image/jpeg", bytes).successValue()
    return completeMedia(pending.id).successValue().id
}
