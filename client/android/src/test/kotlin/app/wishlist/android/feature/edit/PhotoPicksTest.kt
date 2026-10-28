@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.wishlist.android.feature.edit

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

    private fun TestScope.picks() = PhotoPicks(this, encodeContext = StandardTestDispatcher(testScheduler)) { delivered += it.size }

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
        picks.observeDraftToken(3L) // the old pick's token
        assertTrue(picks.state.value.waiting)
        picks.observeDraftToken(4L)
        assertFalse(picks.state.value.waiting)
    }

    @Test fun aPickOverNoPhotoLandsWithAnyToken() = runTest {
        val picks = picks()
        picks.pick(preview = null, beforeToken = null) { ByteArray(1) }
        advanceUntilIdle()
        picks.observeDraftToken(null)
        assertTrue(picks.state.value.waiting)
        picks.observeDraftToken(1L)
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
        picks.observeDraftToken(1L)
        picks.pick(preview = null, beforeToken = 1L) { ByteArray(2) }
        advanceUntilIdle()
        assertTrue(picks.state.value.waiting)
        picks.observeDraftToken(2L)
        assertFalse(picks.state.value.waiting)
        assertEquals(listOf(1, 2), delivered)
    }
}
