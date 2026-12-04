@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package app.wishlist.shared.presentation

import app.wishlist.shared.core.*
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class PurposePickerPresenterTest {
    private val trip = PurposeOption("33333333-3333-4333-8333-333333333333", "여행", "mint", "plane", 1)
    private val gift = PurposeOption("44444444-4444-4444-8444-444444444444", "선물", "pink", "gift", 2)

    private class H(scope: TestScope) {
        val session = MutableAuthSession()
        val repo = ScriptedPurposes()
        val picker = PurposePickerPresenter(repo, session, StandardTestDispatcher(scope.testScheduler))
        val state get() = picker.state.value
    }

    private fun scenario(block: suspend TestScope.(H) -> Unit) = runTest {
        val h = H(this)
        h.session.changeAccount("A")
        try { block(h) } finally { h.picker.close() }
    }

    @Test fun openReadsSelectAndMarksTheDraftPurpose() = scenario { h ->
        h.repo.options.answer(ok(listOf(trip, gift)))
        h.picker.open(gift.id.uppercase()); advanceUntilIdle()
        assertEquals(PurposePickerState(options = listOf(trip, gift), selectedId = gift.id), h.state)
        assertEquals(1, h.repo.options.calls.size)
    }

    @Test fun selectGivesTheRowAsAResultAndClearGivesNone() = scenario { h ->
        h.repo.options.answer(ok(listOf(trip, gift)))
        h.picker.open(null); advanceUntilIdle()
        h.picker.select("unknown"); advanceUntilIdle()
        assertNull(h.state.result)
        h.picker.select(trip.id); advanceUntilIdle()
        assertEquals(PurposePick(PurposeRef(trip.id, "여행", "mint", "plane")), h.state.result)
        assertEquals(trip.id, h.state.selectedId)
        h.picker.consumeResult(); advanceUntilIdle()
        assertNull(h.state.result)
        h.picker.clear(); advanceUntilIdle()
        assertEquals(PurposePick(null), h.state.result)
        assertNull(h.state.selectedId)
    }

    /** A purpose that moved between PUR-01 pages (activity order changed mid-read) is listed once. */
    @Test fun aPurposeReadTwiceIsListedOnce() = scenario { h ->
        h.repo.options.answer(ok(listOf(trip, gift, trip)))
        h.picker.open(null); advanceUntilIdle()
        assertEquals(listOf(trip, gift), h.state.options)
    }

    @Test fun aFailedReadCanBeRetried() = scenario { h ->
        h.repo.options.answer(fail(ErrorKind.NETWORK))
        h.picker.open(null); advanceUntilIdle()
        assertEquals(ErrorKind.NETWORK, h.state.error?.kind)
        assertFalse(h.state.loading)
        h.repo.options.answer(ok(listOf(trip)))
        h.picker.retry(); advanceUntilIdle()
        assertEquals(listOf(trip), h.state.options)
        assertNull(h.state.error)
        assertEquals(2, h.repo.options.calls.size)
    }

    @Test fun aPurposeMadeInTheSheetIsPickedAndStaysOnTop() = scenario { h ->
        val reading = h.repo.options.hold()
        h.picker.open(null); advanceUntilIdle()
        val made = purposeDetail("새 목적")
        h.picker.onCreated(made); advanceUntilIdle()
        assertEquals(PurposePick(PurposeRef(made.id, "새 목적", "coral", "music")), h.state.result)
        // The read that was already in flight does not know it yet: it is kept on top.
        reading.complete(ok(listOf(trip)))
        advanceUntilIdle()
        assertEquals(listOf(made.id, trip.id), h.state.options.map { it.id })
        assertEquals(made.id, h.state.selectedId)
    }

    @Test fun nothingBeforeOpenAndASessionChangeResets() = scenario { h ->
        h.picker.select(trip.id); h.picker.clear(); advanceUntilIdle()
        assertEquals(PurposePickerState(), h.state)
        assertTrue(h.repo.options.calls.isEmpty())
        val late = h.repo.options.hold()
        h.picker.open(trip.id); advanceUntilIdle()
        h.session.changeAccount("B"); advanceUntilIdle()
        late.complete(ok(listOf(trip))); advanceUntilIdle()
        assertEquals(PurposePickerState(), h.state)
        h.picker.clear(); advanceUntilIdle()
        assertNull(h.state.result)
    }
}
