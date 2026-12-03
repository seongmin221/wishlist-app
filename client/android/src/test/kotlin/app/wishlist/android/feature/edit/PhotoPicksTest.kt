@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.wishlist.android.feature.edit

import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import app.wishlist.shared.presentation.PhotoBytes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The platform encode is part of the photo upload (review 5b I1): a pick keeps the screen waiting from the tap
 * until the Presenter's draft shows it (a new pick token), so 저장 cannot run without it.
 */
class PhotoPicksTest {
    private val delivered = mutableListOf<Int>()
    /** Whether the Presenter can take a pick right now (false: saving or 다시 분석 running). */
    private var presenterIdle = true

    private fun TestScope.picks() = PhotoPicks(this, encodeContext = StandardTestDispatcher(testScheduler), logFailure = { _, _ -> }) {
        if (presenterIdle) delivered += it.size
        presenterIdle
    }

    @Test fun aPickWaitsUntilTheDraftShowsItsNewToken() = runTest {
        val picks = picks()
        val encoded = CompletableDeferred<ByteArray?>()
        picks.pick(preview = null, beforeToken = 3L) { encoded.await() }
        advanceUntilIdle()
        assertTrue(picks.state.value.encoding)
        assertTrue(picks.state.value.waiting)

        encoded.complete(ByteArray(10))
        advanceUntilIdle()
        assertEquals(listOf(10), delivered)
        // Sent, but the Presenter has not published it yet: still waiting (a save now would go without it).
        assertFalse(picks.state.value.encoding)
        assertTrue(picks.state.value.waiting)
        picks.observeDraft(3L, saving = false, reanalyzing = false) // the old pick's token
        assertTrue(picks.state.value.waiting)
        picks.observeDraft(4L, saving = false, reanalyzing = false)
        assertFalse(picks.state.value.waiting)
    }

    @Test fun aPickOverNoPhotoLandsWithAnyToken() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { ByteArray(1) }
        advanceUntilIdle()
        picks.observeDraft(null, saving = false, reanalyzing = false)
        assertTrue(picks.state.value.waiting)
        picks.observeDraft(1L, saving = false, reanalyzing = false)
        assertFalse(picks.state.value.waiting)
    }

    @Test fun anUnreadablePickEndsTheWait() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { null }
        advanceUntilIdle()
        assertFalse(picks.state.value.waiting)
        assertFalse(picks.state.value.encoding)
        assertEquals(1, picks.state.value.unreadable)
        assertTrue(delivered.isEmpty())
    }

    @Test fun forgettingCancelsTheEncodeAndTheWait() = runTest {
        val picks = picks()
        val encoded = CompletableDeferred<ByteArray?>()
        picks.pick(preview = null, beforeToken = null) { encoded.await() }
        advanceUntilIdle()
        picks.forget() // the card changed, or the edit ended
        encoded.complete(ByteArray(5))
        advanceUntilIdle()
        assertFalse(picks.state.value.waiting)
        assertTrue(delivered.isEmpty())
    }

    @Test fun aSecondPickWaitsForItsOwnToken() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { ByteArray(1) }
        advanceUntilIdle()
        picks.observeDraft(1L, saving = false, reanalyzing = false)
        picks.pick(preview = null, beforeToken = 1L) { ByteArray(2) }
        advanceUntilIdle()
        assertTrue(picks.state.value.waiting)
        picks.observeDraft(2L, saving = false, reanalyzing = false)
        assertFalse(picks.state.value.waiting)
        assertEquals(listOf(1, 2), delivered)
    }

    // Final review M1: a decode that runs out of memory is an unreadable photo, not a crash.
    @Test fun anOutOfMemoryWhileEncodingIsAnUnreadablePick() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { throw OutOfMemoryError("decode") }
        advanceUntilIdle()
        assertFalse(picks.state.value.waiting)
        assertEquals(1, picks.state.value.unreadable)
        assertTrue(delivered.isEmpty())
    }

    // Final review I-1: a pick the Presenter cannot take (saving, 다시 분석) ends the wait with the "not applied" notice.
    @Test fun aPickThePresenterCannotTakeNowIsDroppedWithANotice() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { ByteArray(1) }
        advanceUntilIdle()
        picks.observeDraft(1L, saving = false, reanalyzing = false)
        presenterIdle = false
        picks.pick(preview = null, beforeToken = 1L) { ByteArray(2) }
        advanceUntilIdle()
        assertFalse(picks.state.value.waiting)
        assertEquals(1, picks.state.value.dropped)
        assertEquals(listOf(1), delivered)
        picks.consumeDropped()
        assertEquals(0, picks.state.value.dropped)
    }

    @Test fun aSentPickEndsWhenReanalysisStartsWithoutIt() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = 3L) { ByteArray(1) }
        advanceUntilIdle()
        picks.observeDraft(3L, saving = false, reanalyzing = true)
        assertFalse(picks.state.value.waiting)
        assertEquals(1, picks.state.value.dropped)
    }

    @Test fun aSentPickEndsWhenThePresenterIsIdleAgainWithoutIt() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { ByteArray(1) }
        advanceUntilIdle()
        // Idle before the Presenter has seen the pick: still on its way.
        picks.observeDraft(null, saving = false, reanalyzing = false)
        assertTrue(picks.state.value.waiting)
        picks.observeDraft(null, saving = true, reanalyzing = false)
        assertTrue(picks.state.value.waiting)
        // The save ran and ended without this pick's token.
        picks.observeDraft(null, saving = false, reanalyzing = false)
        assertFalse(picks.state.value.waiting)
        assertEquals(1, picks.state.value.dropped)
    }

    @Test fun aPickThatLandsWhileBusyIsNotDropped() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { ByteArray(1) }
        advanceUntilIdle()
        picks.observeDraft(1L, saving = true, reanalyzing = false)
        assertFalse(picks.state.value.waiting)
        assertEquals(0, picks.state.value.dropped)
    }

    // Code review: 되돌리기 after a failed second pick puts the first (READY) pick back; its preview must come back too.
    @Test fun thePreviewFollowsARevertToAnEarlierPickAndARetryKeepsIt() {
        val previews = PickedPreviews<String>()
        assertEquals("A", previews.follow(1L, "A")) // pick A landed
        assertEquals("B", previews.follow(2L, "B")) // pick B landed, then failed
        assertEquals("B", previews.follow(3L, "B")) // 다시 시도: a new token for the same bytes
        assertEquals("A", previews.follow(1L, "B")) // 되돌리기: the draft holds pick A again
        assertEquals("A", previews.follow(1L, "A"))
        assertEquals(null, previews.follow(null, null)) // Keep / Remove: nothing to show
        assertEquals("C", previews.follow(4L, "C"))
        previews.clear()
        assertEquals("D", previews.follow(1L, "D")) // forgotten: a token is not mapped to an older edit's preview
    }

    @Test fun reanalysisWaitsWhileAPhotoIsOnItsWay() {
        fun picked(status: PhotoUploadStatus) = PhotoDraft.Picked(token = 1, status = status, mediaId = null, error = null)
        assertTrue(photoOnItsWay(null, waiting = true))
        assertTrue(photoOnItsWay(picked(PhotoUploadStatus.PREPARING), waiting = false))
        assertTrue(photoOnItsWay(picked(PhotoUploadStatus.UPLOADING), waiting = false))
        assertFalse(photoOnItsWay(picked(PhotoUploadStatus.READY), waiting = false))
        assertFalse(photoOnItsWay(picked(PhotoUploadStatus.FAILED), waiting = false))
        assertFalse(photoOnItsWay(PhotoDraft.Keep, waiting = false))
        assertFalse(photoOnItsWay(null, waiting = false))
    }
}
