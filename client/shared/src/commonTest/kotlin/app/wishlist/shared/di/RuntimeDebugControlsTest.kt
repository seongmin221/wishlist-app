@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package app.wishlist.shared.di

import app.wishlist.shared.core.ApiId
import app.wishlist.shared.core.AuthProvider
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.ItemEdit
import app.wishlist.shared.core.Clock
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.RuntimeDispatchers
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.model.SubmissionStatus
import app.wishlist.shared.submission.ShareCardKind
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** SharedRuntime.debugControls(): DEBUG-only demo hooks (launch argument / intent extra). */
class RuntimeDebugControlsTest {
    @Test fun releaseRuntimeHasNoDebugControls() = runTest {
        val runtime = createRuntime(releaseBindings())
        assertNull(runtime.debugControls())
        runtime.close()
    }

    @Test fun closedDebugRuntimeHasNoDebugControls() = runTest {
        val runtime = createRuntime(debugBindings())
        runtime.startDebugSession()
        assertNotNull(runtime.debugControls())
        runtime.close()
        assertNull(runtime.debugControls())
    }

    @Test fun pendingCountCreatesUnboundRowsInSharedOrderOnceReady() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        val controls = assertNotNull(runtime.debugControls())
        // Asked before the bootstrap, as the apps do right after assembly: it waits for ready.
        val created = async { controls.createUnboundPending(3) }
        runtime.startDebugSession()
        advanceUntilIdle()
        assertEquals(3, created.await().successValue())

        val rows = runtime.localStore().pending().successValue()
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.accountBinding == null && it.submissionStatus == SubmissionStatus.PENDING })
        assertEquals(3, rows.map { it.clientSubmissionId }.toSet().size)
        assertEquals(3, rows.map { it.sourceUrl }.toSet().size)
        assertEquals(rows.map { it.sharedAt }.sorted(), rows.map { it.sharedAt })
        assertTrue(rows.zipWithNext().all { (a, b) -> a.sharedAt < b.sharedAt })
        assertTrue(rows.last().sharedAt <= runtimeTime)
        // The home view picks them up without another signal.
        assertEquals(rows, runtime.submissions().view.value!!.local)
        runtime.close()
    }

    @Test fun pendingCountSavesOnTheIoDispatcher() = runTest {
        val io = RecordingDispatcher()
        val probe = RuntimeResourcesProbe()
        val runtime = assembleSharedRuntime(
            bindings = debugBindings(), remote = null, platform = probe.platform,
            clock = Clock { runtimeTime }, ids = IdGenerator { Uuid.random().toString() },
            dispatchers = RuntimeDispatchers(default = StandardTestDispatcher(testScheduler), io = io),
        )
        runtime.startDebugSession()
        advanceUntilIdle()
        assertTrue(runtime.ready.value)
        // The key guard's lookup inside each save: record whether it ran on the io dispatcher.
        val savedOnIo = mutableListOf<Boolean>()
        probe.drivers.single().beforeQuery = { sql ->
            if ("WHERE client_submission_id = ?" in sql) savedOnIo += io.inside
        }
        assertEquals(2, assertNotNull(runtime.debugControls()).createUnboundPending(2).successValue())
        assertEquals(listOf(true, true), savedOnIo)
        runtime.close()
    }

    @Test fun zeroPendingCountCreatesNothing() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession()
        advanceUntilIdle()
        assertEquals(0, assertNotNull(runtime.debugControls()).createUnboundPending(0).successValue())
        assertTrue(runtime.localStore().pending().successValue().isEmpty())
        runtime.close()
    }

    @Test fun delayItem01HoldsTheNextSendOnly() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession()
        advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        advanceUntilIdle()
        assertNotNull(runtime.debugControls()).delayNextItem01(5_000)
        val submissions = runtime.submissions()

        assertEquals(ShareCardKind.SAVED, submissions.receiveShared("https://shop.example/p/1", online = true))
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(SubmissionStatus.SUBMITTING, runtime.localStore().pending().successValue().single().submissionStatus)
        advanceTimeBy(1_001)
        advanceUntilIdle()
        assertTrue(runtime.localStore().pending().successValue().isEmpty())
        assertEquals(1, submissions.view.value!!.processing.size)

        // Consumed: the next share is sent at once.
        assertEquals(ShareCardKind.SAVED, submissions.receiveShared("https://shop.example/p/2", online = true))
        runCurrent()
        assertTrue(runtime.localStore().pending().successValue().isEmpty())
        assertEquals(2, submissions.view.value!!.processing.size)
        runtime.close()
    }

    @Test fun itemControlsChangeTheItemElsewhereAndFailTheNextMutation() = runTest {
        val apis = listOf(ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08)
        val runtime = createRuntime(debugBindings(*apis.map { it to Backend.FAKE }.toTypedArray()), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val controls = assertNotNull(runtime.debugControls())
        val seeded = runtime.catalogRepository().items(null, null).successValue().first()
        controls.editItemElsewhere(seeded.id, "다른 기기에서 바꾼 이름").successValue()
        val conflict = runtime.itemMutationRepository().edit(seeded.id, seeded.version, ItemEdit(brand = Change.Clear)).error()
        assertEquals("WISHLIST_ITEM_VERSION_CONFLICT" to seeded.version + 1, conflict.code to conflict.currentVersion)

        controls.failNextItemMutation(ApiId.ITEM_05, ErrorKind.NETWORK)
        assertEquals(ErrorKind.NETWORK, runtime.itemMutationRepository().delete(seeded.id).error().kind)
        runtime.itemMutationRepository().delete(seeded.id).successValue()
        runtime.close()
    }

    @Test fun editElsewhereLeavesAPendingFailureForTheAppsNextSave() = runTest {
        val apis = listOf(ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08)
        val runtime = createRuntime(debugBindings(*apis.map { it to Backend.FAKE }.toTypedArray()), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val controls = assertNotNull(runtime.debugControls())
        val seeded = runtime.catalogRepository().items(null, null).successValue().first()
        controls.failNextItemMutation(ApiId.ITEM_04, ErrorKind.NETWORK)
        controls.editItemElsewhere(seeded.id, "다른 기기에서 바꾼 이름").successValue()
        val edit = ItemEdit(brand = Change.Clear)
        assertEquals(ErrorKind.NETWORK, runtime.itemMutationRepository().edit(seeded.id, seeded.version + 1, edit).error().kind)
        assertEquals(seeded.version + 2, runtime.itemMutationRepository().edit(seeded.id, seeded.version + 1, edit).successValue().version)
        runtime.close()
    }

    @Test fun failedMedia01SurfacesThroughTheGatedMediaRepositoryOnce() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.MEDIA_01 to Backend.FAKE, ApiId.MEDIA_02 to Backend.FAKE),
            dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val controls = assertNotNull(runtime.debugControls())
        val spec = app.wishlist.shared.model.MediaUploadSpec("image/jpeg", 1_000, 8, 6)
        val snapshot = runtime.session.state.value
        controls.failNextItemMutation(ApiId.MEDIA_01, ErrorKind.NETWORK)
        assertEquals(ErrorKind.NETWORK, runtime.gatedMedia().createUploadIntent(spec, Uuid.random().toString(), snapshot).error().kind)
        runtime.gatedMedia().createUploadIntent(spec, Uuid.random().toString(), snapshot).successValue()
        assertEquals(true, runCatching { controls.failNextItemMutation(ApiId.ITEM_01, ErrorKind.NETWORK) }.isFailure)
        runtime.close()
    }

    @Test fun makeReanalyzableAllowsReanalyzeAndItem06Succeeds() = runTest {
        val apis = listOf(ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08)
        val runtime = createRuntime(debugBindings(*apis.map { it to Backend.FAKE }.toTypedArray()), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val controls = assertNotNull(runtime.debugControls())
        val seeded = runtime.catalogRepository().items(null, null).successValue().first { it.manualCompletionAt == null }
        controls.failNextItemMutation(ApiId.ITEM_06, ErrorKind.NETWORK)
        controls.makeReanalyzable(seeded.id).successValue()
        val item = runtime.catalogRepository().items(null, null).successValue().first { it.id == seeded.id }
        assertEquals(app.wishlist.shared.model.AnalysisStatus.FAILED_RETRYABLE, item.analysis.status)
        assertEquals(seeded.version + 1, item.version)
        assertTrue(app.wishlist.shared.model.ItemAction.REANALYZE in item.allowedActions)
        // The pending injection was not consumed by the control: it fails the app's first call only.
        val key = Uuid.random().toString()
        assertEquals(ErrorKind.NETWORK, runtime.itemMutationRepository().reanalyze(seeded.id, key).error().kind)
        assertEquals(app.wishlist.shared.model.AnalysisStatus.PROCESSING,
            runtime.itemMutationRepository().reanalyze(seeded.id, key).successValue().analysis.status)
        runtime.close()
    }

    @Test fun fakeMediaBytesAnswersTheDisplayUrlOfAnUploadedPhoto() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.MEDIA_01 to Backend.FAKE, ApiId.MEDIA_02 to Backend.FAKE),
            dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val controls = assertNotNull(runtime.debugControls())
        val photo = app.wishlist.shared.domain.JpegPhoto.prepare(app.wishlist.shared.domain.JpegFixtures.jpeg(width = 8, height = 6)).successValue()
        val asset = runtime.photoUploader().upload(photo, runtime.session.state.value).successValue()
        val url = assertNotNull(asset.displayUrl)
        kotlin.test.assertContentEquals(photo.bytes, controls.fakeMediaBytes(url))
        assertNull(controls.fakeMediaBytes("https://media.wishlist.invalid/display/${Uuid.random()}"))
        assertNull(controls.fakeMediaBytes("https://seed.wishlist.invalid/a.jpg"))
        runtime.close()
    }
}
