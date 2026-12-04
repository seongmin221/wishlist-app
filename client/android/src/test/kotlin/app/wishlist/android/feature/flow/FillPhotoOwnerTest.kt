@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.wishlist.android.feature.flow

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.wishlist.android.testing.TestItems
import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.model.HomeSummary
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.ItemPage
import app.wishlist.shared.model.RequiredAction
import app.wishlist.shared.presentation.HomeFlowPresenter
import app.wishlist.shared.repository.HomeRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PR #29 review: the fill card's platform pick belongs to its card. The card memory lives in the entry-scoped owner,
 * so a screen composed again (rotation) keeps the pick (P1), and a pick that lands after its card was skipped never
 * reaches the next card (P2). JVM only: the owner runs on a test Main dispatcher.
 */
class FillPhotoOwnerTest {
    private class Session : AuthSession {
        override val state: StateFlow<SessionSnapshot> = MutableStateFlow(SessionSnapshot("account-a", 1))
        override suspend fun <T> withCurrent(snapshot: SessionSnapshot, operation: suspend () -> ClientResult<T>): ClientResult<T> =
            if (snapshot == state.value) operation() else ClientResult.Failure(ClientError(ErrorKind.SESSION_CHANGED))
    }

    private class FillHome : HomeRepository {
        private val items = listOf("1", "2").map {
            TestItems.item(it, name = null, requiredAction = RequiredAction.INFORMATION_COMPLETION)
                .copy(allowedActions = setOf(ItemAction.EDIT, ItemAction.MANUAL_COMPLETE))
        }
        override suspend fun summary(): ClientResult<HomeSummary> = error("not used")
        private fun page() = ClientResult.Success(ItemPage(items, totalCount = items.size, nextCursor = null, anchorCursors = items.associate { it.id to "a-${it.id}" }))
        override suspend fun group(group: HomeActionGroup, cursor: String?, limit: Int) = page()
        override suspend fun groupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int) = page()
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.owner(): HomeFlowOwner {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val presenter = HomeFlowPresenter::class.java
            .getDeclaredConstructor(HomeRepository::class.java, AuthSession::class.java, CoroutineDispatcher::class.java)
            .apply { isAccessible = true }
            .newInstance(FillHome(), Session(), dispatcher)
        val factory = viewModelFactory { initializer { HomeFlowOwner(presenter, encodeContext = dispatcher) } }
        return ViewModelProvider.create(ViewModelStore(), factory)[HomeFlowOwner::class]
    }

    /** What the screen does on each state: report the card in front and its photo draft. */
    private fun HomeFlowOwner.screenObserves() {
        val s = presenter.state.value
        observeCard(s.current?.item?.id, s.fill?.photo)
        observeDraftPhoto((s.fill?.photo as? PhotoDraft.Picked)?.token, s.saving, s.reanalyzing)
    }

    @Test fun aScreenComposedAgainKeepsThePickOfTheSameCard() = runTest {
        val owner = owner()
        owner.startOnce(HomeActionGroup.INFORMATION_COMPLETION, startAnchor = null)
        advanceUntilIdle()
        owner.screenObserves()
        val encoded = CompletableDeferred<ByteArray?>()
        owner.pickPhoto(preview = null, beforeToken = null) { encoded.await() }
        advanceUntilIdle()
        assertTrue(owner.photoPick.value.encoding)

        // Rotation: a new screen reports the same card again while the photo still encodes.
        owner.screenObserves()
        assertTrue(owner.photoPick.value.encoding)
        encoded.complete(ByteArray(4))
        advanceUntilIdle()
        owner.screenObserves()
        assertTrue(owner.presenter.state.value.fill?.photo is PhotoDraft.Picked)
        assertFalse(owner.photoPick.value.waiting)
    }

    @Test fun aPickLandingAfterItsCardWasSkippedNeverReachesTheNextCard() = runTest {
        val owner = owner()
        owner.startOnce(HomeActionGroup.INFORMATION_COMPLETION, startAnchor = null)
        advanceUntilIdle()
        owner.screenObserves()
        val encoded = CompletableDeferred<ByteArray?>()
        owner.pickPhoto(preview = null, beforeToken = null) { encoded.await() }
        advanceUntilIdle()

        owner.presenter.skip()
        advanceUntilIdle()
        assertEquals("2", owner.presenter.state.value.current?.item?.id)
        // The encode ends before the screen saw the next card.
        encoded.complete(ByteArray(4))
        advanceUntilIdle()
        assertFalse(owner.presenter.state.value.fill?.photo is PhotoDraft.Picked)
        assertFalse(owner.photoPick.value.waiting)
        assertEquals(0, owner.photoPick.value.dropped)
        owner.screenObserves()
        assertFalse(owner.presenter.state.value.fill?.photo is PhotoDraft.Picked)
    }
}
