@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.fakeTime
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.domain.JpegFixtures
import app.wishlist.shared.model.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

/** Exact B6 wire of [RemoteMediaRepository] and [RemoteMediaObjectStore]. */
class RemoteMediaRepositoryTest {
    private val owner = "00000000-0000-4000-8000-00000000000a"
    private val photo = JpegFixtures.jpeg(width = 8, height = 6)
    private val spec = MediaUploadSpec("image/jpeg", photo.size, 8, 6)
    private val key = "6f1c8b0e-1d52-4a4f-9a58-0b7b1f6a2c11"
    private val mediaId = "7a1c8b0e-1d52-4a4f-9a58-0b7b1f6a2c22"

    private class Stack {
        val session = MutableAuthSession()
        val server = ScriptedMediaServer(Clock { fakeTime })
        val repo = RemoteMediaRepository(session, purposeTransport(session, server.engine))
        val objects = RemoteMediaObjectStore(createUploadHttpClient(server.engine))
    }

    @Test fun intentCompletionAndPutUseTheB6Wire() = runTest {
        val s = Stack(); s.session.changeAccount(owner)
        val created = s.repo.createUploadIntent(spec, key).successValue()
        val replay = s.repo.createUploadIntent(spec, key).successValue()
        assertEquals(created.id, replay.id)
        s.objects.put(created.upload!!, photo).successValue()
        val ready = s.repo.complete(created.id).successValue()
        assertEquals(MediaStatus.READY, ready.status)
        assertEquals(listOf(201, 200, 200, 200), s.server.statuses)

        val (intent, again, put, completion) = s.server.requests
        assertEquals(HttpMethod.Post, intent.method)
        assertEquals("/v1/media/upload-intents", intent.url.encodedPath)
        assertEquals(key, intent.headers["Idempotency-Key"])
        assertEquals("""{"contentType":"image/jpeg","byteSize":${photo.size},"width":8,"height":6}""", intent.bodyText())
        assertEquals("Bearer token-$owner", intent.authorization())
        assertEquals(intent.bodyText(), again.bodyText())
        assertEquals(key, again.headers["Idempotency-Key"])

        assertEquals(HttpMethod.Put, put.method)
        assertEquals(created.upload!!.url, put.url.toString())
        assertNull(put.authorization())
        assertEquals("0", put.headers["x-goog-if-generation-match"])
        assertEquals("1,5242880", put.headers["x-goog-content-length-range"])
        assertEquals("image/jpeg", put.body.contentType?.toString())
        assertContentEquals(photo, (put.body as OutgoingContent.ByteArrayContent).bytes())

        assertEquals(HttpMethod.Post, completion.method)
        assertEquals("/v1/media/${created.id}/completion", completion.url.encodedPath)
        assertEquals("Bearer token-$owner", completion.authorization())
        assertNull(completion.headers["Idempotency-Key"])
        assertTrue(completion.body.contentLength == 0L || completion.body is OutgoingContent.NoContent)
    }

    @Test fun staleOrSignedOutSessionSendsNothing() = runTest {
        val s = Stack()
        assertEquals(ErrorKind.UNAUTHENTICATED, s.repo.createUploadIntent(spec, key).error().kind)
        s.session.changeAccount(owner)
        val before = s.session.state.value
        s.session.changeAccount("other")
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.createUploadIntent(spec, key, before).error().kind)
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.complete(mediaId, before).error().kind)
        assertTrue(s.server.requests.isEmpty())
    }

    private fun mediaJson(status: String = "PENDING", upload: String? = UPLOAD, display: String? = null, id: String = mediaId, byteSize: String = "120") =
        """{"media":{"id":"$id","status":"$status","contentType":"image/jpeg","byteSize":$byteSize,"width":8,"height":6,"expiresAt":null},
           "upload":${upload ?: "null"},"display":${display ?: "null"},"extra":1,
           "limits":{"contentTypes":["image/jpeg"],"maxBytes":5242880,"maxLongEdge":2048}}"""

    private suspend fun answer(body: String, status: HttpStatusCode = HttpStatusCode.Created): ClientResult<MediaAsset> {
        val session = MutableAuthSession(); session.changeAccount(owner)
        val engine = MockEngine { respond(body, status, io.ktor.http.headersOf("Content-Type", "application/json")) }
        return RemoteMediaRepository(session, purposeTransport(session, engine)).createUploadIntent(spec, key)
    }

    @Test fun mapsPendingAndReadyAnswers() = runTest {
        val pending = answer(mediaJson()).successValue()
        assertEquals(MediaAsset(mediaId, MediaStatus.PENDING, 120, 8, 6,
            MediaUploadTarget("https://storage.example/o?sig=1", mapOf("Content-Type" to "image/jpeg", "x-goog-if-generation-match" to "0"),
                fakeTime + 15.minutes), null), pending)
        val ready = answer(mediaJson("READY", upload = null, display = """{"url":"https://storage.example/r","expiresAt":"2026-10-07T01:00:00Z"}"""),
            HttpStatusCode.OK).successValue()
        assertEquals(MediaAsset(mediaId, MediaStatus.READY, 120, 8, 6, null, "https://storage.example/r"), ready)
        // A display signing failure leaves only the URL out.
        assertNull(answer(mediaJson("READY", upload = null)).successValue().displayUrl)
        // Ids are canonical lowercase.
        assertEquals(mediaId, answer(mediaJson(id = mediaId.uppercase())).successValue().id)
    }

    @Test fun malformedAnswersAreInvalidResponse() = runTest {
        val invalid = listOf(
            mediaJson(status = "FAILED"),
            mediaJson(upload = null),
            mediaJson("READY"),
            mediaJson(id = "not-a-uuid"),
            mediaJson(byteSize = "\"120\""),
            mediaJson(byteSize = "0"),
            mediaJson(upload = """{"method":"POST","url":"https://storage.example/o","headers":{},"expiresAt":"2026-10-07T00:15:00Z"}"""),
            mediaJson(upload = """{"method":"PUT","url":"https://storage.example/o","headers":{"a":1},"expiresAt":"2026-10-07T00:15:00Z"}"""),
            mediaJson(upload = """{"method":"PUT","url":"https://storage.example/o","headers":{},"expiresAt":"soon"}"""),
            mediaJson(upload = """{"method":"PUT","url":"not a url","headers":{},"expiresAt":"2026-10-07T00:15:00Z"}"""),
            "[]",
            "",
        )
        invalid.forEach { body -> assertEquals(ErrorKind.INVALID_RESPONSE, answer(body).error().kind, body) }
    }

    @Test fun mediaErrorsKeepCodeReasonAndRetryAfter() = runTest {
        val gone = answer("""{"error":{"code":"MEDIA_UPLOAD_EXPIRED","details":{}}}""", HttpStatusCode.Gone).error()
        assertEquals(ErrorKind.CONFLICT to "MEDIA_UPLOAD_EXPIRED", gone.kind to gone.code)
        val invalid = answer("""{"error":{"code":"MEDIA_INVALID_IMAGE","details":{"reason":"DECODE_FAILED"}}}""", HttpStatusCode.UnprocessableEntity).error()
        assertEquals(Triple(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", "DECODE_FAILED"), Triple(invalid.kind, invalid.code, invalid.reason))
    }

    @Test fun putTreatsAnExistingObjectAsUploadedAndOtherStatusesAsFailures() = runTest {
        val target = MediaUploadTarget("https://storage.example/o?sig=1", mapOf("Content-Type" to "image/jpeg", "x-goog-if-generation-match" to "0"),
            fakeTime + 15.minutes)
        suspend fun putAnswering(status: HttpStatusCode): ClientResult<Unit> {
            val engine = MockEngine { respond("<Error/>", status) }
            return RemoteMediaObjectStore(createUploadHttpClient(engine)).put(target, photo)
        }
        putAnswering(HttpStatusCode.OK).successValue()
        putAnswering(HttpStatusCode.PreconditionFailed).successValue()
        assertEquals(ErrorKind.SERVER, putAnswering(HttpStatusCode.ServiceUnavailable).error().kind)
        assertEquals(ErrorKind.INVALID_RESPONSE, putAnswering(HttpStatusCode.Forbidden).error().kind)
        val offline = MockEngine { throw kotlinx.io.IOException("offline") }
        assertEquals(ErrorKind.NETWORK, RemoteMediaObjectStore(createUploadHttpClient(offline)).put(target, photo).error().kind)
    }

    private companion object {
        const val UPLOAD = """{"method":"PUT","url":"https://storage.example/o?sig=1","headers":{"Content-Type":"image/jpeg","x-goog-if-generation-match":"0"},"expiresAt":"2026-10-07T00:15:00Z"}"""
    }
}
