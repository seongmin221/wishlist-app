@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package app.wishlist.shared.di

import app.wishlist.shared.core.ApiId
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.Clock
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.model.LocalSubmission
import app.wishlist.shared.repository.LocalStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * **DEBUG-only demo hooks** for on-device verification (Android debug intent extras and iOS DEBUG
 * launch arguments `wl.fake.delayItem01` / `wl.fake.pendingCount`). Not app logic: only
 * [SharedRuntime.debugControls] creates one, and it returns null in RELEASE. The class is still in
 * the framework header because DEBUG and RELEASE apps link the same Kotlin binary.
 */
class DebugControls internal constructor(
    private val fake: FakeStore,
    private val store: LocalStore,
    private val ready: StateFlow<Boolean>,
    private val clock: Clock,
    private val ids: IdGenerator,
    /** The runtime's io dispatcher: the store work never runs on the caller's (main) thread. */
    private val io: CoroutineDispatcher,
    private val onPendingCreated: () -> Unit,
) {
    /**
     * The next Fake ITEM-08 review decision waits [millis] (FakeStore.delayNext): shows the flow's "saving the
     * last decisions" state on a device, and lets a decision outlive its screen.
     */
    fun delayNextReviewDecision(millis: Long) {
        fake.delayNext(ApiId.ITEM_08, millis.coerceAtLeast(0))
    }

    /** The next Fake ITEM-01 request waits [millis] before its session check (FakeStore.delayNext). */
    fun delayNextItem01(millis: Long) {
        fake.delayNext(ApiId.ITEM_01, millis.coerceAtLeast(0))
    }

    /**
     * Waits for ready, then saves [count] unbound PENDING shares (new keys, distinct URLs, sharedAt
     * one minute apart ending now, oldest first) and asks for a flush so the home view shows them.
     * Signed in, that flush binds and sends them like any unbound share. The value is the count saved.
     * The saves run on the runtime's io dispatcher.
     */
    suspend fun createUnboundPending(count: Int): ClientResult<Int> = withContext(io) {
        savePending(count)
    }

    private suspend fun savePending(count: Int): ClientResult<Int> {
        if (withTimeoutOrNull(READY_WAIT) { ready.first { it } } == null) {
            return ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, RUNTIME_NOT_READY))
        }
        val now = clock.now()
        val total = count.coerceAtLeast(0)
        for (index in 0 until total) {
            val row = LocalSubmission(
                clientSubmissionId = ids.newId(),
                sourceUrl = "https://example.com/debug/pending-${index + 1}",
                sharedAt = now - (total - 1 - index).minutes,
                accountBinding = null,
            )
            val saved = store.saveSubmission(row)
            if (saved is ClientResult.Failure) return saved
        }
        if (total > 0) onPendingCreated()
        return ClientResult.Success(total)
    }

    /** C5: the next Fake CAT-03 waits [millis] (to time a "lost answer": cut the network meanwhile). */
    fun delayNextCategoryCreate(millis: Long) {
        fake.delayNext(ApiId.CAT_03, millis.coerceAtLeast(0))
    }

    /** C5: [count] items in [categoryId] for the 40-item page boundary, tall and slow photos included. */
    suspend fun seedLongCategory(categoryId: String, count: Int = 120): ClientResult<Int> = withContext(io) {
        if (withTimeoutOrNull(READY_WAIT) { ready.first { it } } == null) {
            return@withContext ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, RUNTIME_NOT_READY))
        }
        app.wishlist.shared.data.fake.FakeControls(fake).seedLongCategory(categoryId, clock.now(), count)
    }

    /**
     * C5: changes a custom category's name as another device would (version + 1), so the open edit
     * sheet's save meets CATEGORY_VERSION_CONFLICT.
     */
    suspend fun editCategoryElsewhere(customId: String, name: String): ClientResult<Unit> = withContext(io) {
        when (val current = fake.customCategory(customId, control = true)) {
            is ClientResult.Failure -> current
            is ClientResult.Success -> when (val updated = fake.updateCategory(customId, current.value.version,
                app.wishlist.shared.model.CategoryPatch(name = name), control = true)) {
                is ClientResult.Failure -> updated
                is ClientResult.Success -> ClientResult.Success(Unit)
            }
        }
    }

    /**
     * C8: changes an item's name as another device would (version + 1, Fake ITEM-04 rules), so the
     * open edit's save meets WISHLIST_ITEM_VERSION_CONFLICT. A pending [failNextItemMutation] stays
     * for the app's own next call.
     */
    suspend fun editItemElsewhere(itemId: String, name: String): ClientResult<Unit> = withContext(io) {
        when (val current = fake.get(itemId, control = true)) {
            is ClientResult.Failure -> current
            is ClientResult.Success -> when (val updated = fake.editItem(itemId, current.value.version,
                app.wishlist.shared.model.ItemEdit(name = app.wishlist.shared.model.Change.Set(name)), control = true)) {
                is ClientResult.Failure -> updated
                is ClientResult.Success -> ClientResult.Success(Unit)
            }
        }
    }

    /**
     * C8: the next Fake [api] call (ITEM-04~08, MEDIA-01 or MEDIA-02 only) fails with [kind]/[code]
     * (save failure, offline, 409 paths, photo upload failure). Consumed by that one call.
     */
    fun failNextItemMutation(api: ApiId, kind: ErrorKind, code: String? = null) {
        require(api in FAILABLE) { "Only ITEM-04~08 and MEDIA-01/02 can be failed here" }
        fake.failNext(api, ClientError(kind, code))
    }

    /**
     * C8: sets the Fake item's analysis to FAILED_RETRYABLE (other fields kept, policy recomputed,
     * version + 1) so REANALYZE is allowed and ITEM-06 can run. Pending injections stay. A deleted or
     * unknown item fails; an item with a manual completion stays non-reanalyzable.
     */
    suspend fun makeReanalyzable(itemId: String): ClientResult<Unit> = withContext(io) {
        app.wishlist.shared.data.fake.FakeControls(fake).makeReanalyzable(itemId)
    }

    /**
     * C8: the stored bytes of a Fake photo's display URL (`https://media.wishlist.invalid/display/{id}`),
     * for the platform DEBUG image hosts; null for any other URL or a photo that is not READY.
     */
    fun fakeMediaBytes(url: String): ByteArray? = fake.mediaBytes(url)

    private companion object {
        val READY_WAIT = 30.seconds
        val FAILABLE = setOf(ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08, ApiId.MEDIA_01, ApiId.MEDIA_02)
    }
}
