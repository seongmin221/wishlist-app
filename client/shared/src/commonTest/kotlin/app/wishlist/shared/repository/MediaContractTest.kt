@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.repository

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.FakeMediaObjectStore
import app.wishlist.shared.data.fake.FakeMediaRepository
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.fakeTime
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.data.remote.AuthTokenProvider
import app.wishlist.shared.data.remote.RemoteMediaObjectStore
import app.wishlist.shared.data.remote.RemoteMediaRepository
import app.wishlist.shared.data.remote.ScriptedMediaServer
import app.wishlist.shared.data.remote.createUploadHttpClient
import app.wishlist.shared.data.remote.transportOf
import app.wishlist.shared.domain.JpegFixtures
import app.wishlist.shared.model.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** One media backend shared by every owner of a scenario. */
internal interface MediaContractFixture {
    /** The client repository, signed in as [ownerId]. */
    suspend fun repositoryFor(ownerId: String): SnapshotMediaRepository
    val objects: MediaObjectStore
    fun snapshot(): SessionSnapshot
    val now: Instant
    fun advanceSeconds(seconds: Long)
    /** The backend's next [api] call fails with [error] (a server-side 503, for instance). */
    fun failNext(api: ApiId, error: ClientError)
    suspend fun close() {}
}

/** MEDIA-01/02 (B6) and the signed PUT, run on Fake and on Remote (MockEngine). Client wire handling, not a server check. */
abstract class MediaContractTest {
    internal abstract fun createFixture(): MediaContractFixture

    private val ownerA = "00000000-0000-4000-8000-00000000000a"
    private val ownerB = "00000000-0000-4000-8000-00000000000b"
    private val photo = JpegFixtures.jpeg(width = 8, height = 6)
    private val spec = MediaUploadSpec("image/jpeg", photo.size, 8, 6)
    private fun key() = Uuid.random().toString()

    private suspend fun scenario(block: suspend (MediaContractFixture) -> Unit) {
        val fixture = createFixture()
        try { block(fixture) } finally { fixture.close() }
    }

    private fun ClientError.assert(kind: ErrorKind, code: String?, reason: String? = null) {
        assertEquals(kind, this.kind, "$this")
        assertEquals(code, this.code, "$this")
        assertEquals(reason, this.reason, "$this")
    }

    private suspend fun MediaContractFixture.ready(repo: MediaRepository, bytes: ByteArray = photo, w: Int = 8, h: Int = 6): MediaAsset {
        val pending = repo.createUploadIntent(MediaUploadSpec("image/jpeg", bytes.size, w, h), key()).successValue()
        objects.put(pending.upload!!, bytes).successValue()
        return repo.complete(pending.id).successValue()
    }

    @Test fun newIntentIsPendingWithTheSignedTargetAndTheSameKeyReplaysIt() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val key = key()
            val created = repo.createUploadIntent(spec, key).successValue()
            assertEquals(MediaStatus.PENDING, created.status)
            assertNotNull(canonicalUuidOrNull(created.id))
            assertEquals(Triple(photo.size, 8, 6), Triple(created.byteSize, created.width, created.height))
            assertNull(created.displayUrl)
            val upload = assertNotNull(created.upload)
            assertEquals(mapOf("Content-Type" to "image/jpeg", "x-goog-if-generation-match" to "0",
                "x-goog-content-length-range" to "1,5242880"), upload.headers)
            assertEquals(f.now + 15.minutes, upload.expiresAt)
            f.advanceSeconds(60)
            val replay = repo.createUploadIntent(spec, key).successValue()
            assertEquals(created.id, replay.id)
            assertEquals(MediaStatus.PENDING, replay.status)
            // A replay re-signs but never extends the deadline.
            assertEquals(upload.expiresAt, replay.upload!!.expiresAt)
            repo.createUploadIntent(spec.copy(width = 9), key).error().assert(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
        }
    }

    @Test fun putThenCompletionIsReadyWithADisplayUrlAndReplaysWithoutUpload() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val key = key()
            val pending = repo.createUploadIntent(spec, key).successValue()
            f.objects.put(pending.upload!!, photo).successValue()
            val ready = repo.complete(pending.id).successValue()
            assertEquals(MediaAsset(pending.id, MediaStatus.READY, photo.size, 8, 6, null, ready.displayUrl), ready)
            assertNotNull(ready.displayUrl)
            assertEquals(ready, repo.complete(pending.id).successValue())
            val replay = repo.createUploadIntent(spec, key).successValue()
            assertEquals(MediaStatus.READY, replay.status)
            assertNull(replay.upload)
            assertNotNull(replay.displayUrl)
            // A second PUT to the same target finds the object there (412): counted as uploaded.
            f.objects.put(pending.upload!!, photo).successValue()
        }
    }

    @Test fun completionWithoutTheObjectIsObjectMissingUntilThePut() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val pending = repo.createUploadIntent(spec, key()).successValue()
            repo.complete(pending.id).error().assert(ErrorKind.CONFLICT, "MEDIA_OBJECT_MISSING")
            f.objects.put(pending.upload!!, photo).successValue()
            assertEquals(MediaStatus.READY, repo.complete(pending.id).successValue().status)
        }
    }

    @Test fun expiredIntentIs410ForCompletionAndReplay() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val key = key()
            val pending = repo.createUploadIntent(spec, key).successValue()
            f.objects.put(pending.upload!!, photo).successValue()
            f.advanceSeconds(15 * 60)
            repo.complete(pending.id).error().assert(ErrorKind.CONFLICT, "MEDIA_UPLOAD_EXPIRED")
            repo.createUploadIntent(spec, key).error().assert(ErrorKind.CONFLICT, "MEDIA_UPLOAD_EXPIRED")
            // A new key starts over.
            assertEquals(MediaStatus.PENDING, repo.createUploadIntent(spec, key()).successValue().status)
        }
    }

    @Test fun invalidImageIs422WithTheReasonAndTheKeyKeepsAnsweringIt() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val exif = JpegFixtures.jpeg(width = 8, height = 6, before = listOf(JpegFixtures.app1Exif()))
            val key = key()
            val pending = repo.createUploadIntent(MediaUploadSpec("image/jpeg", exif.size, 8, 6), key).successValue()
            f.objects.put(pending.upload!!, exif).successValue()
            repo.complete(pending.id).error().assert(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", "METADATA_PRESENT")
            repo.complete(pending.id).error().assert(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", "METADATA_PRESENT")
            repo.createUploadIntent(MediaUploadSpec("image/jpeg", exif.size, 8, 6), key).error()
                .assert(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", "METADATA_PRESENT")

            val mismatch = repo.createUploadIntent(MediaUploadSpec("image/jpeg", photo.size, 6, 8), key()).successValue()
            f.objects.put(mismatch.upload!!, photo).successValue()
            repo.complete(mismatch.id).error().assert(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", "DIMENSIONS_MISMATCH")
            val size = repo.createUploadIntent(MediaUploadSpec("image/jpeg", photo.size + 1, 8, 6), key()).successValue()
            f.objects.put(size.upload!!, photo).successValue()
            repo.complete(size.id).error().assert(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", "SIZE_MISMATCH")
        }
    }

    @Test fun intentInputErrorsInThePublicPriority() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            repo.createUploadIntent(spec, "not-a-key").error().assert(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
            val shape = repo.createUploadIntent(MediaUploadSpec("image/jpeg", 0, -1, 6), key()).error()
            shape.assert(ErrorKind.VALIDATION, "INVALID_MEDIA_REQUEST")
            assertEquals(setOf("byteSize", "width"), shape.fields)
            repo.createUploadIntent(MediaUploadSpec("image/png", 6_000_000, 4096, 6), key()).error()
                .assert(ErrorKind.VALIDATION, "UNSUPPORTED_MEDIA_TYPE")
            repo.createUploadIntent(MediaUploadSpec("image/jpeg", 5_242_881, 4096, 6), key()).error()
                .assert(ErrorKind.VALIDATION, "MEDIA_TOO_LARGE")
            repo.createUploadIntent(MediaUploadSpec("image/jpeg", 5_242_880, 2049, 6), key()).error()
                .assert(ErrorKind.VALIDATION, "MEDIA_DIMENSIONS_EXCEEDED")
        }
    }

    @Test fun completionOfMissingOrOtherOwnersMediaIs404AndAMalformedIdIs400() = runTest {
        scenario { f ->
            val pending = f.repositoryFor(ownerB).createUploadIntent(spec, key()).successValue()
            val repo = f.repositoryFor(ownerA)
            repo.complete(pending.id).error().assert(ErrorKind.NOT_FOUND, "MEDIA_NOT_FOUND")
            repo.complete(Uuid.random().toString()).error().assert(ErrorKind.NOT_FOUND, "MEDIA_NOT_FOUND")
            repo.complete("nope").error().assert(ErrorKind.VALIDATION, "INVALID_MEDIA_ID")
        }
    }

    @Test fun storageUnavailableIsRetriedWithTheSameKeyAndCreatesOneIntent() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val key = key()
            f.failNext(ApiId.MEDIA_01, ClientError(ErrorKind.SERVER, "MEDIA_STORAGE_UNAVAILABLE"))
            repo.createUploadIntent(spec, key).error().assert(ErrorKind.SERVER, "MEDIA_STORAGE_UNAVAILABLE")
            val created = repo.createUploadIntent(spec, key).successValue()
            assertEquals(created.id, repo.createUploadIntent(spec, key).successValue().id)
            // Only that one intent holds a PENDING slot: nine more fit.
            repeat(9) { repo.createUploadIntent(spec, key()).successValue() }
            repo.createUploadIntent(spec, key()).error().assert(ErrorKind.RATE_LIMITED, "MEDIA_UPLOAD_LIMIT_REACHED")
        }
    }

    @Test fun busyCompletionCarriesRetryAfter() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val pending = repo.createUploadIntent(spec, key()).successValue()
            f.objects.put(pending.upload!!, photo).successValue()
            f.failNext(ApiId.MEDIA_02, ClientError(ErrorKind.SERVER, "MEDIA_BUSY", retryAfterSeconds = 1))
            val busy = repo.complete(pending.id).error()
            busy.assert(ErrorKind.SERVER, "MEDIA_BUSY")
            assertEquals(1L, busy.retryAfterSeconds)
            assertEquals(MediaStatus.READY, repo.complete(pending.id).successValue().status)
        }
    }

    @Test fun tenLivePendingIntentsPerOwnerThen429UntilTheOldestExpires() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val first = repo.createUploadIntent(spec, key()).successValue()
            f.advanceSeconds(60)
            repeat(9) { repo.createUploadIntent(spec, key()).successValue() }
            val limited = repo.createUploadIntent(spec, key()).error()
            limited.assert(ErrorKind.RATE_LIMITED, "MEDIA_UPLOAD_LIMIT_REACHED")
            assertEquals(14L * 60, limited.retryAfterSeconds)
            // Another owner has its own budget.
            f.repositoryFor(ownerB).createUploadIntent(spec, key()).successValue()
            // A settled intent leaves the budget.
            val again = f.repositoryFor(ownerA)
            f.objects.put(first.upload!!, photo).successValue()
            assertEquals(MediaStatus.READY, again.complete(first.id).successValue().status)
            again.createUploadIntent(spec, key()).successValue()
            again.createUploadIntent(spec, key()).error().assert(ErrorKind.RATE_LIMITED, "MEDIA_UPLOAD_LIMIT_REACHED")
            // The rest were created a minute later and expire 15 minutes after that.
            f.advanceSeconds(15L * 60)
            again.createUploadIntent(spec, key()).successValue()
        }
    }

    @Test fun staleSnapshotSendsNothing() = runTest {
        scenario { f ->
            val repo = f.repositoryFor(ownerA)
            val before = f.snapshot()
            val pending = repo.createUploadIntent(spec, key()).successValue()
            f.objects.put(pending.upload!!, photo).successValue()
            f.repositoryFor(ownerB)
            assertEquals(ErrorKind.SESSION_CHANGED, repo.createUploadIntent(spec, key(), before).error().kind)
            assertEquals(ErrorKind.SESSION_CHANGED, repo.complete(pending.id, before).error().kind)
            val a = f.repositoryFor(ownerA)
            // Nothing was completed for A meanwhile.
            assertEquals(MediaStatus.READY, a.complete(pending.id).successValue().status)
        }
    }
}

private class FakeMediaFixture : MediaContractFixture {
    override var now: Instant = fakeTime
    val session = MutableAuthSession()
    val store = FakeStore(session, Clock { now }, IdGenerator { Uuid.random().toString() })
    val repo = FakeMediaRepository(store)
    override val objects: MediaObjectStore = FakeMediaObjectStore(store)

    override suspend fun repositoryFor(ownerId: String): SnapshotMediaRepository {
        if (session.state.value.accountId != ownerId) session.changeAccount(ownerId)
        return repo
    }
    override fun snapshot() = session.state.value
    override fun advanceSeconds(seconds: Long) { now += seconds.seconds }
    override fun failNext(api: ApiId, error: ClientError) = store.failNext(api, error)
}

private class RemoteMediaFixture : MediaContractFixture {
    override var now: Instant = fakeTime
    val server = ScriptedMediaServer(Clock { now })
    val session = MutableAuthSession()
    private val tokens = object : AuthTokenProvider {
        override suspend fun getToken(snapshot: SessionSnapshot, forceRefresh: Boolean): ClientResult<String> =
            ClientResult.Success("token-${snapshot.accountId}")
    }
    val repo = RemoteMediaRepository(session, transportOf(session, tokens, server.engine))
    override val objects: MediaObjectStore = RemoteMediaObjectStore(createUploadHttpClient(server.engine))

    override suspend fun repositoryFor(ownerId: String): SnapshotMediaRepository {
        if (session.state.value.accountId != ownerId) session.changeAccount(ownerId)
        return repo
    }
    override fun snapshot() = session.state.value
    override fun advanceSeconds(seconds: Long) { now += seconds.seconds }
    override fun failNext(api: ApiId, error: ClientError) = server.store.failNext(api, error)
    override suspend fun close() = server.engine.close()
}

class FakeMediaContractTest : MediaContractTest() {
    override fun createFixture(): MediaContractFixture = FakeMediaFixture()
}

class RemoteMediaContractTest : MediaContractTest() {
    override fun createFixture(): MediaContractFixture = RemoteMediaFixture()
}
