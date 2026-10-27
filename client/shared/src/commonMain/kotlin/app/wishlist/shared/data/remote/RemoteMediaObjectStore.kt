package app.wishlist.shared.data.remote

import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.model.MediaUploadTarget
import app.wishlist.shared.repository.MediaObjectStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A 5 MiB body on a slow mobile link needs more than the API client's 30 seconds. */
internal const val UPLOAD_REQUEST_TIMEOUT_MILLIS = 120_000L

/**
 * The plain client of signed storage PUTs: no Authorization (it is not an account request, and
 * storage refuses a signed request that also carries one), no JSON, no redirects, statuses returned.
 */
internal fun createUploadHttpClient(engine: HttpClientEngine): HttpClient = HttpClient(engine) {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) {
        requestTimeoutMillis = UPLOAD_REQUEST_TIMEOUT_MILLIS
        connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS
        socketTimeoutMillis = SOCKET_TIMEOUT_MILLIS
    }
}

/**
 * The B6 signed PUT. The target's headers are signed, so they are sent exactly as given; Content-Type
 * travels as the body's content type (Ktor refuses it as a raw header) and Content-Length is the
 * body's own. 2xx and 412 (the create-only precondition: the object is already there, e.g. after a
 * lost answer) are uploaded; MEDIA-02 verifies the stored object either way. Other statuses map
 * like API errors (5xx SERVER, 403 INVALID_RESPONSE, ...), transport failures to NETWORK/TIMEOUT.
 */
internal class RemoteMediaObjectStore(private val client: HttpClient) : MediaObjectStore {
    override suspend fun put(target: MediaUploadTarget, bytes: ByteArray): ClientResult<Unit> {
        val contentType = target.headers.entries.firstOrNull { it.key.equals(HttpHeaders.ContentType, ignoreCase = true) }?.value
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() } ?: ContentType.Image.JPEG
        val response = try {
            client.request(target.url) {
                method = HttpMethod.Put
                target.headers.forEach { (name, value) ->
                    if (!name.equals(HttpHeaders.ContentType, ignoreCase = true) && !name.equals(HttpHeaders.ContentLength, ignoreCase = true)) {
                        header(name, value)
                    }
                }
                setBody(ByteArrayContent(bytes, contentType))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return ClientResult.Failure(ApiErrorMapper.fromThrowable(e))
        }
        return when (response.status.value) {
            in 200..299, 412 -> ClientResult.Success(Unit)
            else -> ClientResult.Failure(ApiErrorMapper.fromResponse(response))
        }
    }
}
