package app.wishlist.shared.presentation

import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.core.canonicalUuidOrNull
import app.wishlist.shared.di.UnavailableItemMutationRepository
import app.wishlist.shared.di.UnavailableItemRepository
import app.wishlist.shared.di.randomIds
import app.wishlist.shared.domain.CategoryRef
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.domain.PhotoUploadStatus
import app.wishlist.shared.domain.PreparedPhoto
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.domain.homeActionGroup
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.ItemPage
import app.wishlist.shared.model.LifecycleStatus
import app.wishlist.shared.model.MediaAsset
import app.wishlist.shared.model.ReviewCommand
import app.wishlist.shared.model.ReviewDecision
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.repository.GetItemRepository
import app.wishlist.shared.repository.HomeRepository
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private val REVIEW_GROUP = HomeActionGroup.CLASSIFICATION_REVIEW
private val FILL_GROUP = HomeActionGroup.INFORMATION_COMPLETION

/** The groups that open a continuous-processing flow; ANALYSIS_IN_PROGRESS has none. */
private val FLOW_GROUPS = setOf(REVIEW_GROUP, FILL_GROUP)

/** Cards kept ready behind the current one; at this many or fewer left, the next HOME-02 page is read. */
private const val STACK = 2

/** Page size for reading back the cards in front of a window (HOME-02 allows 1~100). */
private const val FRONT_PAGE = 100

/** At most this many read-back pages per window; past that the session's ids stand in for the rest. */
private const val FRONT_PAGES_MAX = 20

/** A window or first page, with the ids in front of it read back page by page (null: not read). */
private class FlowRead(val page: ItemPage, val frontIds: List<String>?)

/** How a command on one card ended, decided off the lane (the 409 re-read included). */
private sealed interface CardOutcome {
    /** Saved: the card is handled. */
    data class Done(val item: WishlistItem) : CardOutcome
    /** The card stays (or comes back) with [item], and [notice] tells why. */
    data class Back(val item: WishlistItem?, val notice: FlowNotice, val error: ClientError) : CardOutcome
    /** A save failure that marks the 정보 보완 fields. */
    data class Fields(val fields: Set<DraftField>) : CardOutcome
    /** A rate-limited 다시 분석. */
    data class Limited(val error: ClientError) : CardOutcome
    /** Gone or already handled elsewhere: the card leaves without a count. */
    data object Gone : CardOutcome
}

/**
 * The home continuous-processing flow over HOME-02 (C7) with its commands (C8). A session is one flow
 * screen's lifetime: the counts and handled cards live in memory, [restart] forgets them and reads the
 * first page again (not while decisions are on their way), and an account change drops everything (in-flight answers included).
 *
 * Queue (C7):
 * - [start] reads the first page, or with a carousel preview's anchor the window around it: the
 *   newer cards in front of that preview count as already behind this session (not as handled).
 * - [foreground] rebuilds the queue from the window around the current card's anchor (the first card
 *   that did not come back from a failed decision). The current card stays when it is still in the
 *   group; otherwise the queue continues from the fallback card, and a fallback newer than the current
 *   card means nothing older is left. Handled, skipped and in-flight cards never come back; cards that
 *   came back from a failed decision stay in front; review card drafts are kept.
 * - `total` = handled + cards left, where cards left = `totalCount −` the items in front of the
 *   current card. A window with a previous cursor has more in front than it shows: those pages are
 *   read back so the count is exact. A next page keeps the total, and the last page fixes it to the
 *   cards left. Other devices' changes are corrected on the next foreground or start.
 * - Reads happen only on these intents (and the next page near the end), never on a timer. A failed
 *   first read is [HomeFlowPhase.ERROR] ([retry] repeats it); a failed foreground or next-page read
 *   keeps the queue without a notice, and the next signal reads again.
 *
 * 분류·목적 확인 (spec answers 1 and 2):
 * - [changeCategory] / [changePurpose] edit the current card's [FlowCardDraft] only.
 * - [confirm] / [defer] are optimistic: the card leaves at once and ITEM-08 (`expectedVersion` = the
 *   card item's version, the draft's category/purpose) runs behind, in the runtime's scope: [close]
 *   stops waiting for it, not the request (an account change still refuses it by its snapshot).
 *   Decisions on different cards may be in flight together. Success counts [HomeFlowState.confirmed] / [HomeFlowState.deferred]. A
 *   failure puts the card back in front (one publication) with [FlowNotice.SAVE_FAILED]; a 409 reads
 *   ITEM-03: still CLASSIFICATION_REVIEW → back with the latest item and the same draft
 *   ([FlowNotice.CHANGED_ELSEWHERE]), otherwise (or NOT_FOUND) the card leaves silently.
 *
 * 정보 보완:
 * - [HomeFlowState.fill] is the current card's [ItemDraft] (a new card starts a new draft; a newer
 *   version of the same card keeps the user's changed fields). Photos follow the detail edit's rules.
 * - [saveFill] waits for the result: ITEM-07 when [ItemDraftRules.usesManualCompletion], else ITEM-04
 *   with the changed fields; a name and a category are required either way. Success counts
 *   [HomeFlowState.saved] and moves on; a failure keeps the card (fields, or [FlowNotice.SAVE_FAILED]);
 *   a 409 re-reads ITEM-03 and rebases the draft ([FlowNotice.CHANGED_ELSEWHERE]) or drops a card that
 *   left the group.
 * - [reanalyze] (REANALYZE allowed) sends ITEM-06 with one Idempotency-Key per user action, reused only
 *   when the same card at the same version retries after NETWORK/TIMEOUT/SERVER (a newer version gets a new
 *   key: the kept action may have run). Success counts [HomeFlowState.reanalyzed]
 *   and moves on (the item is PROCESSING again); 429 is [FlowNotice.REANALYZE_LIMITED], any other failure
 *   [FlowNotice.REANALYZE_FAILED] (a 409 also brings in the latest item).
 * - One 정보 보완 command at a time; it locks the card.
 *
 * [skip] (and its old name [pass]) moves on without saving, in either flow.
 */
class HomeFlowPresenter internal constructor(
    private val home: HomeRepository,
    session: AuthSession,
    dispatcher: CoroutineDispatcher,
    private val items: GetItemRepository,
    private val mutations: SnapshotItemMutationRepository,
    uploadPhoto: suspend (PreparedPhoto, SessionSnapshot) -> ClientResult<MediaAsset>,
    private val ids: IdGenerator,
    /**
     * Where ITEM-08 runs: the runtime's scope, so a thrown card's decision outlives this screen ([close]
     * stops only its answer). Null: this Presenter's own scope.
     */
    decisions: CoroutineScope?,
) : SessionLane(session, dispatcher) {
    /** The C7 read-only flow: every command answers UNAVAILABLE. The runtime builds the full one. */
    internal constructor(home: HomeRepository, session: AuthSession, dispatcher: CoroutineDispatcher) :
        this(home, session, dispatcher, UnavailableItemRepository, UnavailableItemMutationRepository,
            { _, _ -> ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE)) }, randomIds, decisions = null)

    private val decisionScope: CoroutineScope = decisions ?: scope
    private val commandDispatcher = dispatcher

    private val mutable = MutableStateFlow(HomeFlowState())

    /** Read-only and thread-safe; platform owners collect it and render on the main thread. */
    val state: StateFlow<HomeFlowState> = mutable.asStateFlow()

    // Confined to the lane.
    private var group: HomeActionGroup? = null
    /** Cards this session handled (decided, saved, reanalyzed, skipped); they never come back. */
    private val handledIds = linkedSetOf<String>()
    /** The handled cards that stay in the group (skipped): the fallback estimate of the cards in front. */
    private val skippedIds = mutableSetOf<String>()
    /** Review decisions on their way, by card id. */
    private val pending = linkedMapOf<String, Job>()
    /** Cards back in front after a failed decision; always a prefix of [queue]. */
    private val returned = mutableSetOf<String>()
    /** Cards that left because they were gone or handled elsewhere (never counted). */
    private val dropped = mutableSetOf<String>()
    private val skippedBefore = mutableSetOf<String>()
    private var confirmed = 0
    private var deferred = 0
    private var saved = 0
    private var reanalyzed = 0
    private var skipped = 0
    private var queue: List<HomeFlowCard> = emptyList()
    private var next: String? = null
    private var remaining = 0
    private var phase = HomeFlowPhase.LOADING
    private var error: ClientError? = null
    private var refreshing = false
    private var loadJob: Job? = null
    private var appendJob: Job? = null
    private var retryLast: (() -> Unit)? = null
    private var notice: FlowNotice? = null
    private var noticeError: ClientError? = null

    // The 정보 보완 card's draft (the card [fillId] as [fillItem] when the draft was last moved onto it).
    private var fillId: String? = null
    private var fillItem: WishlistItem? = null
    private var fillDraft: ItemDraft? = null
    private var fieldErrors: Set<DraftField> = emptySet()
    private var saving = false
    private var reanalyzing = false
    private var command: Job? = null
    /** The kept ITEM-06 key and the card version it was issued at. */
    private var reanalyzeKey: Pair<String, Int>? = null
    private val lane = object : LaneSteps {
        override suspend fun <T> step(call: suspend () -> ClientResult<T>) = this@HomeFlowPresenter.step(call)
        override suspend fun commit(snapshot: SessionSnapshot, publish: () -> Unit) = this@HomeFlowPresenter.commit(snapshot, publish)
    }
    private val photos = DraftPhotoUploads(scope, lane, uploadPhoto,
        photo = { fillDraft?.photo },
        setPhoto = { photo -> fillDraft?.let { fillDraft = it.copy(photo = photo); publish() } },
    )

    /** Opens the flow of [group] (review or completion only), at [startAnchor]'s card when given. Returns at once. */
    fun start(group: HomeActionGroup, startAnchor: String?) {
        intent {
            if (group !in FLOW_GROUPS) return@intent
            reset()
            this.group = group
            initialLoad(startAnchor)
        }
    }

    /** 건너뛰기: the current card is behind this session without saving. Ignored while a 정보 보완 command runs. Returns at once. */
    fun skip() {
        intent {
            if (phase != HomeFlowPhase.ACTIVE || saving || reanalyzing) return@intent
            val id = queue.firstOrNull()?.item?.id ?: return@intent
            handledIds += id
            skippedIds += id
            skipped++
            leaveFront()
        }
    }

    /** The C7 name of [skip], kept for compatibility (the review flow now calls [confirm] / [defer]). */
    fun pass() = skip()

    /** 확정 (review flow): the card leaves at once, ITEM-08 CONFIRM runs behind. Returns at once. */
    fun confirm() = decide(ReviewDecision.CONFIRM)

    /** 보류 (review flow): the card leaves at once, ITEM-08 DEFER runs behind. Returns at once. */
    fun defer() = decide(ReviewDecision.DEFER)

    /** The category sheet's result for the current review card's draft ([CategoryPickerPresenter]). */
    fun changeCategory(id: String, name: String?) =
        editCard { it.copy(category = Change.Set(CategoryRef(canonicalUuidOrNull(id) ?: id, name))) }

    /** The purpose sheet's result for the current review card's draft; null = `목적 연결 해제` (`purposeId: null`). */
    fun changePurpose(purpose: PurposeRef?) = editCard { draft ->
        draft.copy(purpose = purpose?.let { Change.Set(it.copy(id = canonicalUuidOrNull(it.id) ?: it.id)) } ?: Change.Clear)
    }

    fun setFillName(value: String) = editFill(DraftField.NAME) { it.copy(name = value) }

    /** The category sheet's result for the 정보 보완 draft. */
    fun setFillCategory(id: String, name: String?) =
        editFill(DraftField.CATEGORY) { it.copy(category = CategoryRef(canonicalUuidOrNull(id) ?: id, name)) }

    /** A photo the platform picked and encoded: prepared and uploaded at once; the platform previews its own copy. */
    fun pickFillPhoto(photo: PhotoBytes) {
        intent { if (editableFill() != null) photos.pick(photo, observed) }
    }

    /** After a FAILED photo: a fresh upload of the same picked photo (a new MEDIA-01 key). */
    fun retryFillPhoto() {
        intent { if (editableFill() != null) photos.retry(observed) }
    }

    /** Back to the photo before the last pick (its upload, if any, is dropped). */
    fun revertFillPhoto() {
        intent { if (editableFill() != null) photos.revert() }
    }

    /** `저장하고 다음` (see the class rules). Returns at once; [HomeFlowState.saving] shows the wait. */
    fun saveFill() {
        intent {
            if (editableFill() == null || group != FILL_GROUP) return@intent
            val id = fillId ?: return@intent
            val snapshot = observed
            saving = true
            fieldErrors = emptySet()
            clearNotice()
            publish()
            command = scope.launch { runFillSave(id, snapshot) }
        }
    }

    /** `다시 분석하기` for the current 정보 보완 card (REANALYZE allowed). Returns at once. */
    fun reanalyze() {
        intent {
            if (editableFill() == null || group != FILL_GROUP) return@intent
            val item = fillItem ?: return@intent
            if (ItemAction.REANALYZE !in item.allowedActions) return@intent
            // A key kept after NETWORK/TIMEOUT/SERVER is for that action on that card version: once the card moved on
            // (the action may have run), a replay would answer for it and start nothing (PR #29 review, like the detail).
            val key = reanalyzeKey?.takeIf { it.second == item.version }?.first
                ?: ids.newId().also { reanalyzeKey = it to item.version }
            val snapshot = observed
            reanalyzing = true
            clearNotice()
            publish()
            command = scope.launch {
                val result = step { mutations.reanalyze(item.id, key, snapshot) }
                val outcome = when (result) {
                    is ClientResult.Success -> CardOutcome.Done(result.value)
                    is ClientResult.Failure -> when (result.error.kind) {
                        ErrorKind.RATE_LIMITED -> CardOutcome.Limited(result.error)
                        // The card stays (with the latest item after a 409): the platform says the reanalysis did not start.
                        else -> failedStep(item, result.error, FILL_GROUP).let { if (it is CardOutcome.Back) it.copy(notice = FlowNotice.REANALYZE_FAILED) else it }
                    }
                }
                commit(snapshot) {
                    reanalyzing = false
                    if (reanalyzeKey?.first == key && (result is ClientResult.Success || (result as ClientResult.Failure).error.kind !in DraftCommands.RETRY_SAME_KEY)) {
                        reanalyzeKey = null
                    }
                    landFill(item.id, outcome) { reanalyzed++ }
                }
            }
        }
    }

    /** The platform showed [HomeFlowState.notice]. */
    fun consumeNotice() {
        intent {
            clearNotice()
            publish()
        }
    }

    /**
     * 처음부터 다시 보기: forgets this session's handled cards and counts and reads the first page.
     * Ignored while review decisions are on their way (the summary is not shown then). Returns at once.
     */
    fun restart() {
        intent {
            val g = group ?: return@intent
            if (pending.isNotEmpty()) return@intent
            reset()
            group = g
            initialLoad(null)
        }
    }

    /** App foreground: rebuilds the queue around the current card. Nothing on the summary. Returns at once. */
    fun foreground() {
        intent {
            val g = group ?: return@intent
            if (phase != HomeFlowPhase.ACTIVE) return@intent
            // Cards back from a failed decision stay in front; the window is around the first card after them.
            val rest = queue.filterNot { it.item.id in returned }
            val keep = rest.firstOrNull() ?: return@intent
            // A card without an anchor cannot anchor the window: the next one with an anchor, else the first page.
            // Anchor-less cards between the current card and that anchor stay only if they are in the window.
            val anchor = rest.firstNotNullOfOrNull { it.anchorCursor }
            loadJob?.cancel()
            appendJob?.cancel(); appendJob = null
            refreshing = true
            publish()
            loadJob = request({ read(g, anchor) }) { result ->
                loadJob = null
                refreshing = false
                if (result is ClientResult.Success) rebuild(result.value, keep.item)
                settle()
            }
        }
    }

    /** Repeats the read that left the flow in [HomeFlowPhase.ERROR]. Returns at once. */
    fun retry() {
        intent {
            if (phase != HomeFlowPhase.ERROR) return@intent
            val again = retryLast ?: return@intent
            // Back to LOADING first: settle derives the phase again only outside ERROR.
            phase = HomeFlowPhase.LOADING
            error = null
            retryLast = null
            publish()
            again()
        }
    }

    override fun onSessionChanged(current: SessionSnapshot) {
        reset()
        publish()
    }

    /** Drops everything of this session; decisions already sent still reach the server, their answers are not awaited. */
    private fun reset() {
        loadJob?.cancel(); loadJob = null
        appendJob?.cancel(); appendJob = null
        command?.cancel(); command = null
        pending.values.forEach { it.cancel() }
        pending.clear()
        group = null
        handledIds.clear(); skippedIds.clear(); returned.clear(); dropped.clear(); skippedBefore.clear()
        confirmed = 0; deferred = 0; saved = 0; reanalyzed = 0; skipped = 0
        queue = emptyList(); next = null; remaining = 0
        phase = HomeFlowPhase.LOADING; error = null; refreshing = false
        retryLast = null
        clearNotice()
        photos.reset()
        fillId = null; fillItem = null; fillDraft = null; fieldErrors = emptySet()
        saving = false; reanalyzing = false; reanalyzeKey = null
    }

    // --- review decisions ------------------------------------------------------------------------

    private fun decide(decision: ReviewDecision) {
        intent {
            if (group != REVIEW_GROUP || phase != HomeFlowPhase.ACTIVE) return@intent
            val card = queue.firstOrNull() ?: return@intent
            val id = card.item.id
            val command = ReviewCommand(
                decision,
                categoryId = (card.draft.category as? Change.Set)?.let { Change.Set(it.value.id) } ?: Change.Keep,
                purposeId = when (val purpose = card.draft.purpose) {
                    Change.Keep -> Change.Keep
                    Change.Clear -> Change.Clear
                    is Change.Set -> Change.Set(purpose.value.id)
                },
            )
            val snapshot = observed
            // ITEM-08 itself runs in the runtime's scope (bound to [snapshot]), so closing the screen does not
            // cancel it; the cache decorator's change event keeps home in sync. Only the wait, the 409 re-read and
            // the publication belong to this Presenter.
            val sent = decisionScope.async(commandDispatcher) {
                try {
                    mutations.decideReview(id, card.item.version, command, snapshot)
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // a real cancel propagates
                    ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, CATEGORY_STEP_FAILURE))
                }
            }
            // The lane runs this intent to its end before the wait starts, so it is pending before it can land.
            pending[id] = scope.launch {
                val result = try {
                    sent.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // this Presenter closed or reset: nothing to publish
                    ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, CATEGORY_STEP_FAILURE)) // the runtime closed
                }
                val outcome = when (result) {
                    is ClientResult.Success -> CardOutcome.Done(result.value)
                    is ClientResult.Failure -> failedStep(card.item, result.error, REVIEW_GROUP)
                }
                commit(snapshot) { landDecision(card, decision, outcome) }
            }
            leaveFront()
        }
    }

    private fun landDecision(card: HomeFlowCard, decision: ReviewDecision, outcome: CardOutcome) {
        val id = card.item.id
        if (pending.remove(id) == null) return
        when (outcome) {
            is CardOutcome.Done -> {
                handledIds += id
                if (decision == ReviewDecision.CONFIRM) confirmed++ else deferred++
            }
            is CardOutcome.Back -> {
                // Back in front in one publication, with the same draft (on the latest item after a 409).
                queue = listOf(card.copy(item = outcome.item ?: card.item)) + queue.filterNot { it.item.id == id }
                returned += id
                remaining = (remaining + 1).coerceAtLeast(queue.size)
                if (phase == HomeFlowPhase.ERROR) {
                    phase = HomeFlowPhase.LOADING
                    error = null
                    retryLast = null
                }
                notice = outcome.notice
                noticeError = outcome.error
            }
            else -> dropped += id
        }
        settle()
    }

    // --- 정보 보완 ----------------------------------------------------------------------------------

    private suspend fun runFillSave(id: String, snapshot: SessionSnapshot) {
        photos.awaitUpload()
        val draft = fillDraft
        val item = fillItem
        if (fillId != id || draft == null || item == null) {
            commit(snapshot) {
                saving = false
                publish()
            }
            return
        }
        val photo = draft.photo
        if (photo is PhotoDraft.Picked && photo.status != PhotoUploadStatus.READY) {
            commit(snapshot) {
                saving = false
                notice = FlowNotice.PHOTO_FAILED
                noticeError = photo.error
                publish()
            }
            return
        }
        val completing = ItemDraftRules.usesManualCompletion(item)
        // A 정보 보완 save always needs a name and a category, whichever command carries it.
        val invalid = ItemDraftRules.invalidFields(item, draft, completing = true)
        val changed = ItemDraftRules.changedFields(item, draft)
        if (invalid.isNotEmpty() || (!completing && changed.isEmpty())) {
            commit(snapshot) {
                saving = false
                fieldErrors = invalid
                publish()
            }
            return
        }
        val result = step {
            if (completing) mutations.completeManually(item.id, item.version, DraftCommands.completion(draft, changed), snapshot)
            else mutations.edit(item.id, item.version, DraftCommands.edit(draft, changed), snapshot)
        }
        val outcome = when (result) {
            is ClientResult.Success -> CardOutcome.Done(result.value)
            is ClientResult.Failure -> DraftCommands.fieldsOf(result.error).takeIf { it.isNotEmpty() }?.let { CardOutcome.Fields(it) }
                ?: failedStep(item, result.error, FILL_GROUP)
        }
        commit(snapshot) {
            saving = false
            landFill(id, outcome) { saved++ }
        }
    }

    /** A 정보 보완 command's answer for card [id]; [count] records a success. Then settles. */
    private fun landFill(id: String, outcome: CardOutcome, count: () -> Unit) {
        val shown = fillId == id
        when (outcome) {
            is CardOutcome.Done -> {
                handledIds += id
                count()
                removeCard(id)
            }
            CardOutcome.Gone -> {
                dropped += id
                removeCard(id)
            }
            is CardOutcome.Back -> {
                // The latest item replaces the card; the draft follows it with the user's fields (syncFill).
                outcome.item?.let { latest -> queue = queue.map { if (it.item.id == id) it.copy(item = latest) else it } }
                if (shown) {
                    notice = outcome.notice
                    noticeError = outcome.error
                }
            }
            is CardOutcome.Fields -> if (shown) fieldErrors = outcome.fields
            is CardOutcome.Limited -> if (shown) {
                notice = FlowNotice.REANALYZE_LIMITED
                noticeError = outcome.error
            }
        }
        settle()
    }

    // --- shared command answers ------------------------------------------------------------------

    /**
     * A failed command on [item] of [flow]: NOT_FOUND is gone; a 409 VERSION/STATE reads ITEM-03 (still
     * in [flow] → back with the latest item, [FlowNotice.CHANGED_ELSEWHERE]; left it or gone → gone; the
     * re-read failed → back as it was); anything else is back with [FlowNotice.SAVE_FAILED]. Off the lane.
     */
    private suspend fun failed(item: WishlistItem, cause: ClientError, flow: HomeActionGroup): CardOutcome {
        if (cause.kind == ErrorKind.NOT_FOUND) return CardOutcome.Gone
        if (cause.code !in DraftCommands.EDIT_CONFLICTS) return CardOutcome.Back(null, FlowNotice.SAVE_FAILED, cause)
        return when (val latest = items.get(item.id)) {
            is ClientResult.Success -> {
                val fresh = latest.value
                if (fresh.lifecycleStatus == LifecycleStatus.ACTIVE && homeActionGroup(fresh.requiredAction) == flow) {
                    CardOutcome.Back(fresh, FlowNotice.CHANGED_ELSEWHERE, cause)
                } else {
                    CardOutcome.Gone
                }
            }
            is ClientResult.Failure ->
                if (latest.error.kind == ErrorKind.NOT_FOUND) CardOutcome.Gone else CardOutcome.Back(null, FlowNotice.SAVE_FAILED, cause)
        }
    }

    /** [failed] from the lane: its ITEM-03 re-read runs on the dispatcher. */
    private suspend fun failedStep(item: WishlistItem, cause: ClientError, flow: HomeActionGroup): CardOutcome =
        when (val r = step { ClientResult.Success(failed(item, cause, flow)) }) {
            is ClientResult.Success -> r.value
            is ClientResult.Failure -> CardOutcome.Back(null, FlowNotice.SAVE_FAILED, cause)
        }

    /** Removes card [id] wherever it is (a foreground may have moved or dropped it meanwhile). */
    private fun removeCard(id: String) {
        val index = queue.indexOfFirst { it.item.id == id }
        returned -= id
        if (index < 0) return
        queue = queue.filterIndexed { i, _ -> i != index }
        remaining = (remaining - 1).coerceAtLeast(queue.size)
    }

    /** The current card left (a decision or a skip). */
    private fun leaveFront() {
        queue.firstOrNull()?.let { returned -= it.item.id }
        queue = queue.drop(1)
        remaining = (remaining - 1).coerceAtLeast(queue.size)
        settle()
    }

    private fun editCard(change: (FlowCardDraft) -> FlowCardDraft) {
        intent {
            if (group != REVIEW_GROUP || phase != HomeFlowPhase.ACTIVE) return@intent
            val card = queue.firstOrNull() ?: return@intent
            queue = listOf(card.copy(draft = change(card.draft))) + queue.drop(1)
            publish()
        }
    }

    private fun editFill(field: DraftField, change: (ItemDraft) -> ItemDraft) {
        intent {
            val draft = editableFill() ?: return@intent
            fillDraft = change(draft)
            fieldErrors = fieldErrors - field
            publish()
        }
    }

    /** The 정보 보완 draft when it may change now (a card shows, no command runs). */
    private fun editableFill(): ItemDraft? =
        fillDraft?.takeIf { phase == HomeFlowPhase.ACTIVE && !saving && !reanalyzing }

    private fun clearNotice() {
        notice = null
        noticeError = null
    }

    // --- queue (C7) ------------------------------------------------------------------------------

    private fun initialLoad(anchor: String?) {
        val g = group ?: return
        phase = HomeFlowPhase.LOADING
        error = null
        publish()
        loadJob = request({ read(g, anchor) }) { result ->
            loadJob = null
            when (result) {
                is ClientResult.Success -> rebuild(result.value, keep = null)
                is ClientResult.Failure -> fail(result.error) { initialLoad(anchor) }
            }
            settle()
        }
    }

    /** Reads the page after the queue; with the queue already empty a failure is an ERROR. */
    private fun append() {
        val g = group ?: return
        val cursor = next ?: return
        appendJob = request({ home.group(g, cursor) }) { result ->
            appendJob = null
            when (result) {
                is ClientResult.Success -> {
                    val page = result.value
                    val known = queue.mapTo(hashSetOf()) { it.item.id }
                    queue = queue + page.items.filter { it.id !in known && seen(it.id).not() }.map { card(it, page) }
                    next = page.nextCursor
                    // Its totalCount also counts cards saved in front since the last window: keep the total,
                    // and on the last page the queue is exactly what is left.
                    remaining = if (next == null) queue.size else remaining.coerceAtLeast(queue.size)
                }
                is ClientResult.Failure -> if (queue.isEmpty()) fail(result.error) { append() }
            }
            // A failed read waits for the next signal (a skip, a decision or foreground) instead of looping.
            settle(readAhead = result is ClientResult.Success)
        }
    }

    /**
     * Replaces the queue from a first page or window. [keep]: the card shown when a foreground read
     * started. The cards in front of the start card are behind this session (an anchored start, or
     * cards saved elsewhere since): they join [skippedBefore] so a later page still counts them in front.
     * Cards back from a failed decision stay in front (with the window's newer copy when it has one), and
     * every card keeps its review draft.
     */
    private fun rebuild(read: FlowRead, keep: WishlistItem?) {
        val page = read.page
        val ids = page.items.map { it.id }
        val drafts = queue.associate { it.item.id to it.draft }
        val pinned = queue.filter { it.item.id in returned }.map { c ->
            page.items.firstOrNull { it.id == c.item.id }?.let { c.copy(item = it, anchorCursor = page.anchorCursors[it.id] ?: c.anchorCursor) } ?: c
        }
        val from = startIndex(page, ids, keep)
        val before = read.frontIds.orEmpty() + ids.take(from)
        skippedBefore += before.filterNot { it in handledIds || it in pending || it in returned }
        val rest = page.items.drop(from).filterNot { seen(it.id) || it.id in returned }
            .map { card(it, page).copy(draft = drafts[it.id] ?: FlowCardDraft()) }
        queue = pinned + rest
        next = page.nextCursor
        val inWindow = rest.firstOrNull()?.let { ids.indexOf(it.item.id) } ?: ids.size
        val front = when {
            page.previousCursor == null -> inWindow
            read.frontIds != null -> read.frontIds.size + inWindow
            // The read-back failed or was cut off: this session's ids still in the group stand in for the cards in front.
            else -> skippedIds.size + skippedBefore.size + pending.size + pinned.size
        }
        // The pinned cards are counted in front above, yet they are still to do.
        remaining = (page.totalCount - front + pinned.size).coerceAtLeast(queue.size)
        phase = HomeFlowPhase.ACTIVE
        error = null
        retryLast = null
    }

    /**
     * The window around [anchor] (or the first page), then the pages in front of it while it has a
     * previous cursor. A failed or overlong read-back leaves [FlowRead.frontIds] null; only the window's
     * own failure fails the read.
     */
    private suspend fun read(g: HomeActionGroup, anchor: String?): ClientResult<FlowRead> {
        val page = when (val r = if (anchor != null) home.groupAround(g, anchor) else home.group(g)) {
            is ClientResult.Failure -> return r
            is ClientResult.Success -> r.value
        }
        var cursor = page.previousCursor ?: return ClientResult.Success(FlowRead(page, emptyList()))
        val front = ArrayDeque<String>()
        repeat(FRONT_PAGES_MAX) {
            val back = home.group(g, cursor, FRONT_PAGE) as? ClientResult.Success ?: return ClientResult.Success(FlowRead(page, null))
            // Newest first, each page newer than the one read before it.
            back.value.items.asReversed().forEach { front.addFirst(it.id) }
            cursor = back.value.previousCursor ?: return ClientResult.Success(FlowRead(page, front.toList()))
        }
        return ClientResult.Success(FlowRead(page, null))
    }

    private fun startIndex(page: ItemPage, ids: List<String>, keep: WishlistItem?): Int {
        keep?.let { k -> ids.indexOf(k.id).takeIf { it >= 0 }?.let { return it } }
        val anchor = page.anchor ?: return 0
        val resolved = anchor.resolvedItemId?.let(ids::indexOf)?.takeIf { it >= 0 } ?: return ids.size
        // The kept card left the group and the fallback is newer: everything from there on is behind us.
        return if (keep != null && !anchor.resolved && isNewer(page.items[resolved], keep)) resolved + 1 else resolved
    }

    /** The group order: newest first, then id. */
    private fun isNewer(a: WishlistItem, b: WishlistItem) =
        a.createdAt > b.createdAt || (a.createdAt == b.createdAt && a.id > b.id)

    private fun seen(id: String) = id in handledIds || id in pending || id in skippedBefore || id in dropped

    private fun card(item: WishlistItem, page: ItemPage) = HomeFlowCard(item, page.anchorCursors[item.id])

    private fun fail(cause: ClientError, again: () -> Unit) {
        phase = HomeFlowPhase.ERROR
        error = cause
        retryLast = again
    }

    /** Reads ahead near the end of the queue and derives the phase, then publishes. */
    private fun settle(readAhead: Boolean = true) {
        if (phase != HomeFlowPhase.ERROR) {
            // A running window read replaces the queue anyway; the page after it is read once it lands.
            if (readAhead && loadJob == null && queue.size <= STACK && next != null && appendJob == null) append()
            phase = when {
                queue.isNotEmpty() -> HomeFlowPhase.ACTIVE
                // Decisions still on their way may bring a card back: the summary waits for them.
                loadJob != null || appendJob != null || pending.isNotEmpty() -> HomeFlowPhase.LOADING
                else -> HomeFlowPhase.DONE.also { remaining = 0 }
            }
        }
        publish()
    }

    /**
     * Keeps the 정보 보완 draft on the current card: a new card starts a new draft (the previous photo
     * upload and reanalysis key are dropped); a newer copy of the same card keeps the user's fields.
     */
    private fun syncFill() {
        val card = queue.firstOrNull()?.takeIf { group == FILL_GROUP && phase == HomeFlowPhase.ACTIVE }
        val id = card?.item?.id
        if (id != fillId) {
            photos.reset()
            fieldErrors = emptySet()
            reanalyzeKey = null
            fillId = id
            fillItem = card?.item
            fillDraft = card?.let { ItemDraftRules.from(it.item) }
        } else if (card != null && card.item != fillItem) {
            fillDraft = fillDraft?.let { ItemDraftRules.rebase(fillItem ?: card.item, card.item, it) }
            fillItem = card.item
        }
    }

    private fun publish() {
        syncFill()
        val current = queue.firstOrNull()?.takeIf { phase == HomeFlowPhase.ACTIVE }
        val passed = handledIds.size + pending.size
        mutable.value = HomeFlowState(
            group = group,
            phase = phase,
            current = current,
            upcoming = if (current != null) queue.drop(1).take(STACK) else emptyList(),
            position = if (current != null) passed + 1 else passed,
            total = passed + remaining,
            passed = passed,
            error = error,
            refreshing = refreshing,
            confirmed = confirmed,
            deferred = deferred,
            saved = saved,
            reanalyzed = reanalyzed,
            skipped = skipped,
            fill = fillDraft.takeIf { current != null },
            fieldErrors = fieldErrors,
            saving = saving,
            reanalyzing = reanalyzing,
            notice = notice,
            noticeError = noticeError,
        )
    }
}
