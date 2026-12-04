package app.wishlist.android.feature.edit

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.annotation.SuppressLint
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Re-encodes a picked photo for the C8 upload ([PhotoEncoding] has the rules): BitmapFactory never applies
 * EXIF orientation, so the rotation and mirror are drawn into the pixels here, together with the scale to
 * the target size, in one matrix pass. Decoded as sRGB ARGB_8888; transparent pixels are laid on white
 * (JPEG has no alpha). Blocking: call it off the main thread. Null when the URI does not read as an image.
 */
internal object PhotoEncoder {
    fun encode(resolver: ContentResolver, uri: Uri): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // A bounds-only decode always answers null; only a missing stream means the URI is unreadable.
        val stream = resolver.openInputStream(uri) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        val orientation = PhotoEncoding.orientation(exifOrientation(resolver, uri))
        val oriented = PhotoEncoding.orientedSize(width, height, orientation)
        val target = PhotoEncoding.targetSize(oriented.width, oriented.height)

        val options = BitmapFactory.Options().apply {
            inSampleSize = PhotoEncoding.sampleSize(width, height)
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val shaped = shape(decoded, orientation, max(target.width, target.height))
        if (shaped !== decoded) decoded.recycle()
        val sized = if (shaped.width == target.width && shaped.height == target.height) {
            shaped
        } else {
            shaped.scale(target.width, target.height).also { if (it !== shaped) shaped.recycle() }
        }
        val opaque = if (sized.hasAlpha()) onWhite(sized).also { sized.recycle() } else sized
        return try {
            PhotoEncoding.encodeWithinLimit { quality ->
                ByteArrayOutputStream().use { out ->
                    opaque.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    out.toByteArray()
                }
            }
        } finally {
            opaque.recycle()
        }
    }

    // The framework reader is fine from API 26 (minSdk): it only reads the orientation tag of a stream.
    @SuppressLint("ExifInterface")
    private fun exifOrientation(resolver: ContentResolver, uri: Uri): Int = try {
        resolver.openInputStream(uri)?.use { android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, NORMAL) }
            ?: NORMAL
    } catch (e: Exception) {
        // No readable EXIF (PNG, WebP, a broken block): the pixels are shown as stored.
        NORMAL
    }

    private const val NORMAL = 1

    /** Scale (long edge → [targetLong], never up), rotate, mirror. Returns [source] itself when nothing changes. */
    private fun shape(source: Bitmap, orientation: PhotoEncoding.Orientation, targetLong: Int): Bitmap {
        val scale = (targetLong.toFloat() / max(source.width, source.height)).coerceAtMost(1f)
        if (scale == 1f && orientation.degrees == 0 && !orientation.mirror) return source
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postRotate(orientation.degrees.toFloat())
            if (orientation.mirror) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun onWhite(source: Bitmap): Bitmap {
        val out = createBitmap(source.width, source.height)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(source, 0f, 0f, null)
        }
        return out
    }
}
