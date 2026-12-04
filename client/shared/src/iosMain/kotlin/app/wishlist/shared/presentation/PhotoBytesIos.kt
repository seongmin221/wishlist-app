@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package app.wishlist.shared.presentation

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.posix.memcpy

/** The JPEG [data] the iOS app encoded, as [PhotoBytes]: one memcpy, no per-byte Swift loop. */
fun photoBytes(data: NSData): PhotoBytes {
    val length = data.length.toInt()
    val bytes = ByteArray(length)
    val source = data.bytes
    if (length > 0 && source != null) {
        bytes.usePinned { pinned -> memcpy(pinned.addressOf(0), source, data.length) }
    }
    return PhotoBytes(bytes, owned = true)
}
