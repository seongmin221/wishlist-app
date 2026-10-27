package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaStatus
import app.wishlist.shared.model.MediaUploadSpec
import app.wishlist.shared.model.MediaUploadTarget
import app.wishlist.shared.repository.SnapshotMediaRepository
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.time.Instant

/**
 * B6 MEDIA-01/02 over the session-guarded transport, each call sent for its snapshot. A MEDIA-01
 * replay (200 + `Idempotency-Replayed`) is an ordinary success like the first answer (201).
 */
internal class RemoteMediaRepository(
    private val session: AuthSession,
    private val transport: AuthenticatedTransport,
) : SnapshotMediaRepository {
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String) =
        createUploadIntent(spec, idempotencyKey, session.state.value)
    override suspend fun complete(mediaId: String) = complete(mediaId, session.state.value)

    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot): ClientResult<MediaAsset> {
        val body = buildJsonObject {
            put("contentType", spec.contentType)
            put("byteSize", spec.byteSize)
            put("width", spec.width)
            put("height", spec.height)
        }.toString()
        return transport.callFor(session, expected, ApiId.MEDIA_01, ::parseMediaResponse) {
            method = HttpMethod.Post
            url("/v1/media/upload-intents")
            header("Idempotency-Key", idempotencyKey)
            setBody(TextContent(body, ContentType.Application.Json))
        }
    }

    override suspend fun complete(mediaId: String, expected: SessionSnapshot): ClientResult<MediaAsset> =
        transport.callFor(session, expected, ApiId.MEDIA_02, ::parseMediaResponse) {
            method = HttpMethod.Post
            url("/v1/media/${mediaId.encodeURLPathPart()}/completion")
        }
}

private val invalidMedia = ClientResult.Failure(ClientError(ErrorKind.INVALID_RESPONSE))

/**
 * The MEDIA-01/02 answer (server `MediaResponseDto`). Unknown keys (`limits`, ...) are ignored. Any
 * other shape is INVALID_RESPONSE: a canonical UUID id; PENDING or READY; positive JSON integers;
 * PENDING with a `PUT` upload whose headers are strings, READY without one (`display` may be null).
 */
internal fun parseMediaResponse(body: String): ClientResult<MediaAsset> {
    val root = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (e: IllegalArgumentException) { // SerializationException is one
        null
    } ?: return invalidMedia
    val media = root["media"] as? JsonObject ?: return invalidMedia
    val id = media.string("id")?.let(::canonicalUuidOrNull) ?: return invalidMedia
    val status = when (media.string("status")) {
        "PENDING" -> MediaStatus.PENDING
        "READY" -> MediaStatus.READY
        else -> return invalidMedia
    }
    val byteSize = media.count("byteSize") ?: return invalidMedia
    val width = media.count("width") ?: return invalidMedia
    val height = media.count("height") ?: return invalidMedia
    val upload = when (val raw = root["upload"]) {
        null, JsonNull -> null
        is JsonObject -> uploadTarget(raw) ?: return invalidMedia
        else -> return invalidMedia
    }
    val displayUrl = when (val raw = root["display"]) {
        null, JsonNull -> null
        is JsonObject -> raw.string("url") ?: return invalidMedia
        else -> return invalidMedia
    }
    if ((status == MediaStatus.PENDING) != (upload != null)) return invalidMedia
    return ClientResult.Success(MediaAsset(id, status, byteSize, width, height, upload, displayUrl.takeIf { status == MediaStatus.READY }))
}

private fun uploadTarget(raw: JsonObject): MediaUploadTarget? {
    if (raw.string("method") != "PUT") return null
    val url = raw.string("url")?.takeIf(::isHttpUrl) ?: return null
    val headers = (raw["headers"] as? JsonObject)?.mapValues { (_, value) ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    } ?: return null
    val expiresAt = raw.string("expiresAt")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    return MediaUploadTarget(url, headers, expiresAt)
}

/** An absolute http(s) URL (local development storage is plain http). */
private fun isHttpUrl(value: String): Boolean =
    (value.startsWith("https://") || value.startsWith("http://")) && value.none { it.isWhitespace() } &&
        try { Url(value).host.isNotEmpty() } catch (e: Exception) { false }

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A positive JSON integer (a quoted number is not one). */
private fun JsonObject.count(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it > 0 }
