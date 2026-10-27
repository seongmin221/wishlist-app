@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.domain

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.FakeMediaObjectStore
import app.wishlist.shared.data.fake.FakeMediaRepository
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.fakeTime
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.MediaObjectStore
import app.wishlist.shared.repository.SnapshotMediaRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** B6 client retry rules over scripted MEDIA answers; no real sleeping (the delay is injected). */
class PhotoUploaderTest {
    private val snapshot = SessionSnapshot("owner", 1)
    private val photo = JpegPhoto.prepare(JpegFixtures.jpeg(width = 8, height = 6)).successValue()
    private val mediaId = "00000000-0000-4000-8000-0000000000c1"
    private val target = MediaUploadTarget("https://storage.example/put", mapOf("Content-Type" to "image/jpeg"), fakeTime + 15.minutes)
    private val pending = MediaAsset(mediaId, MediaStatus.PENDING, photo.bytes.size, 8, 6, target, null)
    private val ready = MediaAsset(mediaId, MediaStatus.READY, photo.bytes.size, 8, 6, null, "https://display.example/$mediaId")

    private fun fail(kind: ErrorKind, code: String?, reason: String? = null, retryAfter: Long? = null) =
        ClientResult.Failure(ClientError(kind, code, retryAfterSeconds = retryAfter, reason = reason))

    private class Scripted : SnapshotMediaRepository, MediaObjectStore {
        val intents = ArrayDeque<ClientResult<MediaAsset>>()
        val completions = ArrayDeque<ClientResult<MediaAsset>>()
        val puts = ArrayDeque<ClientResult<Unit>>()
        val calls = mutableListOf<String>()
        val snapshots = mutableListOf<SessionSnapshot?>()
        var lastSpec: MediaUploadSpec? = null

        override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String): ClientResult<MediaAsset> =
            throw AssertionError("snapshot-bound only")
        override suspend fun complete(mediaId: String): ClientResult<MediaAsset> = throw AssertionError("snapshot-bound only")
        override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot): ClientResult<MediaAsset> {
            calls += "intent:$idempotencyKey"; snapshots += expected; lastSpec = spec
            return intents.removeFirst()
        }
        override suspend fun complete(mediaId: String, expected: SessionSnapshot): ClientResult<MediaAsset> {
            calls += "complete:$mediaId"; snapshots += expected
            return completions.removeFirst()
        }
        override suspend fun put(target: MediaUploadTarget, bytes: ByteArray): ClientResult<Unit> {
            calls += "put:${bytes.size}"
            return puts.removeFirstOrNull() ?: ClientResult.Success(Unit)
        }
    }

    private var keyCount = 0
    private val delays = mutableListOf<Long>()
    private var current = snapshot
    private fun uploader(s: Scripted) =
        PhotoUploader(s, s, IdGenerator { "key-${++keyCount}" }, delay = { delays += it }, currentSession = { current })

    @Test fun createsPutsAndCompletesWithTheSnapshotAndTheCleanedValues() = runTest {
        val s = Scripted().apply { intents += ClientResult.Success(pending); completions += ClientResult.Success(ready) }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(listOf("intent:key-1", "put:${photo.bytes.size}", "complete:$mediaId"), s.calls)
        assertEquals(MediaUploadSpec("image/jpeg", photo.bytes.size, 8, 6), s.lastSpec)
        assertEquals(listOf<SessionSnapshot?>(snapshot, snapshot), s.snapshots)
        assertTrue(delays.isEmpty())
    }

    @Test fun storageUnavailableRetriesTheSameKeyTwiceAfterOneAndTwoSeconds() = runTest {
        val unavailable = fail(ErrorKind.SERVER, "MEDIA_STORAGE_UNAVAILABLE")
        val s = Scripted().apply {
            intents += unavailable; intents += unavailable; intents += ClientResult.Success(pending)
            completions += ClientResult.Success(ready)
        }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(listOf("intent:key-1", "intent:key-1", "intent:key-1"), s.calls.filter { it.startsWith("intent") })
        assertEquals(listOf(1_000L, 2_000L), delays)

        val exhausted = Scripted().apply { repeat(3) { intents += unavailable } }
        assertEquals("MEDIA_STORAGE_UNAVAILABLE", uploader(exhausted).upload(photo, snapshot).error().code)
        assertEquals(3, exhausted.calls.size)
    }

    @Test fun expiredOrInvalidImageStartsOverOnceWithANewKey() = runTest {
        val s = Scripted().apply {
            intents += fail(ErrorKind.CONFLICT, "MEDIA_UPLOAD_EXPIRED")
            intents += ClientResult.Success(pending)
            completions += fail(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", reason = "DECODE_FAILED")
        }
        val failed = uploader(s).upload(photo, snapshot).error()
        assertEquals("MEDIA_INVALID_IMAGE" to "DECODE_FAILED", failed.code to failed.reason)
        // The 410 used the one restart, so the 422 that follows is final.
        assertEquals(listOf("intent:key-1", "intent:key-2", "put:${photo.bytes.size}", "complete:$mediaId"), s.calls)

        val restarted = Scripted().apply {
            intents += ClientResult.Success(pending)
            completions += fail(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", reason = "METADATA_PRESENT")
            intents += ClientResult.Success(pending.copy(id = "m2"))
            completions += ClientResult.Success(ready.copy(id = "m2"))
        }
        assertEquals("m2", uploader(restarted).upload(photo, snapshot).successValue().id)
        assertEquals(listOf("intent:key-3", "put:${photo.bytes.size}", "complete:$mediaId", "intent:key-4", "put:${photo.bytes.size}", "complete:m2"),
            restarted.calls)

        val twice = Scripted().apply { intents += fail(ErrorKind.CONFLICT, "MEDIA_UPLOAD_EXPIRED"); intents += fail(ErrorKind.CONFLICT, "MEDIA_UPLOAD_EXPIRED") }
        assertEquals("MEDIA_UPLOAD_EXPIRED", uploader(twice).upload(photo, snapshot).error().code)
        assertEquals(2, twice.calls.size)
    }

    @Test fun putRetriesNetworkAndServerFailuresTwiceOnly() = runTest {
        val s = Scripted().apply {
            intents += ClientResult.Success(pending)
            puts += fail(ErrorKind.NETWORK, null); puts += fail(ErrorKind.SERVER, null)
            completions += ClientResult.Success(ready)
        }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(3, s.calls.count { it.startsWith("put") })
        assertEquals(listOf(1_000L, 2_000L), delays)

        val exhausted = Scripted().apply { intents += ClientResult.Success(pending); repeat(3) { puts += fail(ErrorKind.NETWORK, null) } }
        assertEquals(ErrorKind.NETWORK, uploader(exhausted).upload(photo, snapshot).error().kind)
        assertEquals(3, exhausted.calls.count { it.startsWith("put") })
        assertTrue(exhausted.calls.none { it.startsWith("complete") })

        val refused = Scripted().apply { intents += ClientResult.Success(pending); puts += fail(ErrorKind.INVALID_RESPONSE, null) }
        assertEquals(ErrorKind.INVALID_RESPONSE, uploader(refused).upload(photo, snapshot).error().kind)
        assertEquals(1, refused.calls.count { it.startsWith("put") })
    }

    @Test fun objectMissingPutsAgainAndCompletesOnceMore() = runTest {
        val missing = fail(ErrorKind.CONFLICT, "MEDIA_OBJECT_MISSING")
        val s = Scripted().apply { intents += ClientResult.Success(pending); completions += missing; completions += ClientResult.Success(ready) }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(listOf("intent:key-1", "put:${photo.bytes.size}", "complete:$mediaId", "put:${photo.bytes.size}", "complete:$mediaId"), s.calls)

        val again = Scripted().apply { intents += ClientResult.Success(pending); completions += missing; completions += missing }
        assertEquals("MEDIA_OBJECT_MISSING", uploader(again).upload(photo, snapshot).error().code)
        assertEquals(2, again.calls.count { it.startsWith("complete") })
    }

    @Test fun busyWaitsRetryAfterOrOneSecondAtMostTwice() = runTest {
        val s = Scripted().apply {
            intents += ClientResult.Success(pending)
            completions += fail(ErrorKind.SERVER, "MEDIA_BUSY", retryAfter = 3)
            completions += fail(ErrorKind.SERVER, "MEDIA_BUSY")
            completions += ClientResult.Success(ready)
        }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(listOf(3_000L, 1_000L), delays)

        val exhausted = Scripted().apply { intents += ClientResult.Success(pending); repeat(3) { completions += fail(ErrorKind.SERVER, "MEDIA_BUSY", retryAfter = 1) } }
        assertEquals("MEDIA_BUSY", uploader(exhausted).upload(photo, snapshot).error().code)
        assertEquals(3, exhausted.calls.count { it.startsWith("complete") })
    }

    /** Task 2 m2: a huge or zero Retry-After never stalls the save; the wait stays within 1..10 s. */
    @Test fun busyWaitIsCappedToOneToTenSeconds() = runTest {
        val s = Scripted().apply {
            intents += ClientResult.Success(pending)
            completions += fail(ErrorKind.SERVER, "MEDIA_BUSY", retryAfter = 600)
            completions += fail(ErrorKind.SERVER, "MEDIA_BUSY", retryAfter = 0)
            completions += ClientResult.Success(ready)
        }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(listOf(10_000L, 1_000L), delays)
    }

    /** Task 2 m1: the signed PUT (no account token) is never sent, nor retried, once the account changed. */
    @Test fun putIsNotSentOrRetriedAfterTheSessionChanged() = runTest {
        val before = Scripted().apply { intents += ClientResult.Success(pending) }
        current = SessionSnapshot("other", 2)
        assertEquals(ErrorKind.SESSION_CHANGED, uploader(before).upload(photo, snapshot).error().kind)
        assertEquals(listOf("intent:key-1"), before.calls)

        current = snapshot
        val during = Scripted().apply { intents += ClientResult.Success(pending); puts += fail(ErrorKind.NETWORK, null) }
        val switching = PhotoUploader(during, during, IdGenerator { "key" }, delay = { delays += it; current = SessionSnapshot("other", 2) },
            currentSession = { current })
        assertEquals(ErrorKind.SESSION_CHANGED, switching.upload(photo, snapshot).error().kind)
        assertEquals(1, during.calls.count { it.startsWith("put") })
        assertTrue(during.calls.none { it.startsWith("complete") })
    }

    @Test fun limitAndOtherFailuresReturnAsIs() = runTest {
        val s = Scripted().apply { intents += fail(ErrorKind.RATE_LIMITED, "MEDIA_UPLOAD_LIMIT_REACHED", retryAfter = 120) }
        val limited = uploader(s).upload(photo, snapshot).error()
        assertEquals("MEDIA_UPLOAD_LIMIT_REACHED" to 120L, limited.code to limited.retryAfterSeconds)
        assertEquals(1, s.calls.size)

        val storageOnCompletion = Scripted().apply { intents += ClientResult.Success(pending); completions += fail(ErrorKind.SERVER, "MEDIA_STORAGE_UNAVAILABLE") }
        assertEquals("MEDIA_STORAGE_UNAVAILABLE", uploader(storageOnCompletion).upload(photo, snapshot).error().code)
        assertEquals(1, storageOnCompletion.calls.count { it.startsWith("complete") })
        assertTrue(delays.isEmpty())
    }

    @Test fun aReadyReplayNeedsNoUpload() = runTest {
        val s = Scripted().apply { intents += ClientResult.Success(ready) }
        assertEquals(ready, uploader(s).upload(photo, snapshot).successValue())
        assertEquals(listOf("intent:key-1"), s.calls)
    }

    @Test fun staleSessionStopsWithoutRetry() = runTest {
        val s = Scripted().apply { intents += ClientResult.Success(pending); completions += fail(ErrorKind.SESSION_CHANGED, null) }
        assertEquals(ErrorKind.SESSION_CHANGED, uploader(s).upload(photo, snapshot).error().kind)
        assertEquals(1, s.calls.count { it.startsWith("complete") })
        val early = Scripted().apply { intents += fail(ErrorKind.SESSION_CHANGED, null) }
        assertEquals(ErrorKind.SESSION_CHANGED, uploader(early).upload(photo, snapshot).error().kind)
        assertEquals(listOf("intent:key-2"), early.calls)
    }

    @Test fun cancellationDuringABackoffPropagates() = runTest {
        val s = Scripted().apply { intents += fail(ErrorKind.SERVER, "MEDIA_STORAGE_UNAVAILABLE"); intents += ClientResult.Success(pending) }
        val uploader = PhotoUploader(s, s, IdGenerator { "key" }, delay = { kotlinx.coroutines.delay(it) }, currentSession = { snapshot })
        val job = async { uploader.upload(photo, snapshot) }
        runCurrent()
        advanceTimeBy(500)
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(listOf("intent:key"), s.calls)
    }

    @Test fun uploadsThroughTheFakeToAReadyMediaWithStoredBytes() = runTest {
        val session = MutableAuthSession()
        val store = FakeStore(session, Clock { fakeTime }, IdGenerator { Uuid.random().toString() })
        session.changeAccount("owner-a")
        val uploader = PhotoUploader(FakeMediaRepository(store), FakeMediaObjectStore(store), IdGenerator { Uuid.random().toString() }, delay = {},
            currentSession = { session.state.value })
        val asset = uploader.upload(photo, session.state.value).successValue()
        assertEquals(MediaStatus.READY, asset.status)
        assertEquals("https://media.wishlist.invalid/display/${asset.id}", asset.displayUrl)
        assertContentEquals(photo.bytes, store.mediaBytes(asset.displayUrl!!))
        assertNull(store.mediaBytes("https://media.wishlist.invalid/display/${Uuid.random()}"))
    }
}
