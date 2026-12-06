@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.MediaUploadSpec
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/**
 * B6 MEDIA-01/02 and the signed PUT over a Fake store: paths, the strict intent body (server
 * `parseMediaIntentRequest`: unknown keys and non-integers are INVALID_MEDIA_REQUEST + fields),
 * 201 / 200 + `Idempotency-Replayed`, the error envelope with `details.reason`, `Retry-After`, and
 * the storage PUT (no Authorization, the signed headers, 412 for an existing object). State rules
 * come from [FakeStore]. The owner is the Bearer token `token-<owner>`.
 */
internal class ScriptedMediaServer(private val clock: Clock) {
    private val serverSession = MutableAuthSession()
    val store = FakeStore(serverSession, clock, IdGenerator { Uuid.random().toString() })
    private val lock = Mutex()
    val requests = mutableListOf<HttpRequestData>()
    val statuses = mutableListOf<Int>()
    var beforeRespond: (suspend () -> Unit)? = null

    val engine = MockEngine { request ->
        requests += request
        val response = lock.withLock { handle(request) }
        statuses += response.statusCode.value
        beforeRespond?.let { hook -> beforeRespond = null; hook() }
        response
    }

    suspend fun <T> asOwner(owner: String, block: suspend () -> T): T = lock.withLock {
        if (serverSession.state.value.accountId != owner) serverSession.changeAccount(owner)
        block()
    }

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData) = run {
        if (request.url.host == "media.wishlist.invalid") return@run put(request)
        val owner = request.headers["Authorization"]?.removePrefix("Bearer token-")
            ?: return@run error(HttpStatusCode.Unauthorized, "UNAUTHORIZED")
        if (serverSession.state.value.accountId != owner) serverSession.changeAccount(owner)
        val path = request.url.encodedPath
        when {
            request.method == HttpMethod.Post && path == "/v1/media/upload-intents" -> {
                val key = request.headers["Idempotency-Key"]
                if (key == null || canonicalUuidOrNull(key) == null) return@run error(HttpStatusCode.BadRequest, "INVALID_IDEMPOTENCY_KEY")
                val body = runCatching { Json.parseToJsonElement(request.bodyText()) as? JsonObject }.getOrNull()
                    ?: return@run failure(ClientError(ErrorKind.VALIDATION, "INVALID_MEDIA_REQUEST"))
                val unknown = body.keys - INTENT_FIELDS
                if (unknown.isNotEmpty()) return@run failure(ClientError(ErrorKind.VALIDATION, "INVALID_MEDIA_REQUEST", fields = unknown))
                val contentType = (body["contentType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val numbers = listOf("byteSize", "width", "height").associateWith { field ->
                    (body[field] as? JsonPrimitive)?.takeIf { !it.isString && it.content.matches(Regex("-?[0-9]+")) }?.content?.toIntOrNull()
                }
                val shape = buildSet {
                    if (contentType == null) add("contentType")
                    numbers.forEach { (field, value) -> if (value == null || value <= 0) add(field) }
                }
                if (shape.isNotEmpty()) return@run failure(ClientError(ErrorKind.VALIDATION, "INVALID_MEDIA_REQUEST", fields = shape))
                val spec = MediaUploadSpec(contentType!!, numbers.getValue("byteSize")!!, numbers.getValue("width")!!, numbers.getValue("height")!!)
                when (val result = store.createMediaIntent(spec, key)) {
                    is ClientResult.Failure -> failure(result.error)
                    is ClientResult.Success -> if (result.value.replayed) {
                        json(HttpStatusCode.OK, wireMedia(result.value.asset).toString(), "Idempotency-Replayed" to "true")
                    } else {
                        json(HttpStatusCode.Created, wireMedia(result.value.asset).toString())
                    }
                }
            }
            request.method == HttpMethod.Post && COMPLETION.matches(path) -> {
                val id = COMPLETION.matchEntire(path)!!.groupValues[1]
                if (canonicalUuidOrNull(id) == null) return@run error(HttpStatusCode.BadRequest, "INVALID_MEDIA_ID")
                when (val result = store.completeMedia(id)) {
                    is ClientResult.Failure -> failure(result.error)
                    is ClientResult.Success -> json(HttpStatusCode.OK, wireMedia(result.value).toString())
                }
            }
            else -> error(HttpStatusCode.NotFound, "NOT_FOUND")
        }
    }

    /** Storage PUT: GCS refuses a request carrying both a signature and Authorization (400). */
    private suspend fun MockRequestHandleScope.put(request: HttpRequestData) = run {
        if (request.method != HttpMethod.Put) return@run respond("", HttpStatusCode.MethodNotAllowed)
        if (request.headers["Authorization"] != null) return@run respond("", HttpStatusCode.BadRequest)
        val contentType = request.body.contentType?.toString()
        val signed = request.headers["x-goog-if-generation-match"] == "0" &&
            request.headers["x-goog-content-length-range"] == "1,5242880" && contentType == "image/jpeg"
        if (!signed) return@run respond("<Error><Code>SignatureDoesNotMatch</Code></Error>", HttpStatusCode.Forbidden)
        val bytes = (request.body as OutgoingContent.ByteArrayContent).bytes()
        when (val stored = store.putMediaObject(request.url.toString(), contentType, bytes)) {
            is ClientResult.Success -> respond("", HttpStatusCode.OK)
            is ClientResult.Failure -> respond("", when (stored.error.kind) {
                ErrorKind.VALIDATION -> HttpStatusCode.BadRequest
                ErrorKind.NOT_FOUND -> HttpStatusCode.NotFound
                ErrorKind.CONFLICT -> HttpStatusCode.PreconditionFailed
                else -> HttpStatusCode.Forbidden
            })
        }
    }

    private fun wireMedia(asset: MediaAsset): JsonObject = buildJsonObject {
        put("media", buildJsonObject {
            put("id", asset.id); put("status", asset.status.name); put("contentType", "image/jpeg")
            put("byteSize", asset.byteSize); put("width", asset.width); put("height", asset.height)
            put("expiresAt", asset.upload?.expiresAt?.toString())
        })
        put("upload", asset.upload?.let { upload ->
            buildJsonObject {
                put("method", "PUT"); put("url", upload.url)
                put("headers", buildJsonObject { upload.headers.forEach { (k, v) -> put(k, v) } })
                put("expiresAt", upload.expiresAt.toString())
            }
        } ?: JsonNull)
        put("display", asset.displayUrl?.let { url ->
            buildJsonObject { put("url", url); put("expiresAt", (clock.now() + 1.hours).toString()) }
        } ?: JsonNull)
        put("limits", buildJsonObject {
            put("contentTypes", JsonArray(listOf(JsonPrimitive("image/jpeg")))); put("maxBytes", 5_242_880); put("maxLongEdge", 2048)
        })
    }

    private fun MockRequestHandleScope.failure(error: ClientError) = json(
        when (error.kind) {
            ErrorKind.NOT_FOUND -> HttpStatusCode.NotFound
            ErrorKind.CONFLICT -> if (error.code == "MEDIA_UPLOAD_EXPIRED") HttpStatusCode.Gone else HttpStatusCode.Conflict
            ErrorKind.RATE_LIMITED -> HttpStatusCode.TooManyRequests
            ErrorKind.UNAUTHENTICATED -> HttpStatusCode.Unauthorized
            ErrorKind.VALIDATION -> if (error.code == "INVALID_IDEMPOTENCY_KEY" || error.code == "INVALID_MEDIA_ID") HttpStatusCode.BadRequest
                else HttpStatusCode.UnprocessableEntity
            ErrorKind.SERVER -> if (error.code == "MEDIA_STORAGE_UNAVAILABLE" || error.code == "MEDIA_BUSY") HttpStatusCode.ServiceUnavailable
                else HttpStatusCode.InternalServerError
            else -> HttpStatusCode.InternalServerError
        },
        buildJsonObject {
            put("error", buildJsonObject {
                put("code", error.code); put("requestId", "media-request")
                put("details", buildJsonObject {
                    if (error.fields.isNotEmpty()) put("fields", JsonArray(error.fields.sorted().map(::JsonPrimitive)))
                    error.reason?.let { put("reason", it) }
                })
            })
        }.toString(),
        *listOfNotNull(error.retryAfterSeconds?.let { "Retry-After" to "$it" }).toTypedArray(),
    )

    private fun MockRequestHandleScope.error(status: HttpStatusCode, code: String) =
        respond("""{"error":{"code":"$code","requestId":"media-request","details":{}}}""", status, headersOf("Content-Type", "application/json"))

    private companion object {
        val COMPLETION = Regex("^/v1/media/([^/]+)/completion$")
        val INTENT_FIELDS = setOf("contentType", "byteSize", "width", "height")
    }
}
