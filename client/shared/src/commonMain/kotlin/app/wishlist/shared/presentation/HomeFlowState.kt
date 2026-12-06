package app.wishlist.shared.presentation

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.domain.CategoryRef
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.model.WishlistItem

/**
 * A review card's draft (분류·목적 확인 `변경`, spec answer 1): only the card shows it until 확정·보류
 * sends it with ITEM-08. [Change.Keep] sends nothing for that field; a purpose [Change.Clear] is
 * `목적 연결 해제` (`purposeId: null`). A category is never cleared.
 */
data class FlowCardDraft(
    val category: Change<CategoryRef> = Change.Keep,
    val purpose: Change<PurposeRef> = Change.Keep,
)

/**
 * One card of the continuous-processing queue. [anchorCursor] is the card's HOME-02 anchor token; a
 * card without one still shows, it just cannot anchor a foreground window. [draft]: the review card's
 * category/purpose draft (always empty in the 정보 보완 flow, whose draft is [HomeFlowState.fill]).
 */
data class HomeFlowCard(val item: WishlistItem, val anchorCursor: String?, val draft: FlowCardDraft = FlowCardDraft())

enum class HomeFlowPhase { LOADING, ACTIVE, DONE, ERROR }

/**
 * A one-time message of the flow; the platform owns the text and calls [HomeFlowPresenter.consumeNotice]
 * once shown. [HomeFlowState.noticeError] carries the failure.
 *
 * - [SAVE_FAILED]: a review decision failed and its card is back in front; or a 정보 보완 save failed
 *   and the card stays with its draft.
 * - [CHANGED_ELSEWHERE]: a 409 brought in the latest item; the card shows it with the user's draft kept
 *   (review: the card is back in front; 정보 보완: only the user's changed fields stay).
 * - [PHOTO_FAILED]: `저장하고 다음` was pressed while the picked photo had failed to upload.
 * - [REANALYZE_LIMITED]: 429 `WISHLIST_ITEM_REANALYSIS_RATE_LIMITED`; [HomeFlowState.noticeError] has `retryAfterSeconds`.
 * - [REANALYZE_FAILED]: `다시 분석하기` did not start (any other failure); the card stays, with the latest
 *   item after a 409.
 */
enum class FlowNotice { SAVE_FAILED, CHANGED_ELSEWHERE, PHOTO_FAILED, REANALYZE_LIMITED, REANALYZE_FAILED }

/**
 * The 분류·목적 확인 / 정보 보완 flow (C7, saving since C8). [upcoming] is at most the two cards stacked
 * behind [current]. The counter reads `position / total`: [position] = [passed] + 1 while a card shows
 * ([passed] otherwise), [total] = [passed] + the cards left from the current one.
 *
 * - [passed]: the cards this session has handled: decided, saved, reanalyzed or skipped, and the review
 *   decisions still on their way (a failed one comes back to the front and leaves this count again).
 * - Summary counts (successes only): review [confirmed] · [deferred]; 정보 보완 [saved] · [skipped],
 *   plus [reanalyzed] when it is above zero. [skipped] also counts `skip()` in the review flow.
 * - [fill]: the 정보 보완 draft of [current] (null in the review flow and without a card);
 *   [fieldErrors] marks its fields. [saving]: `저장하고 다음` runs (it may first wait for the photo
 *   upload); [reanalyzing]: `다시 분석하기` runs. Both lock the card.
 * - [notice] / [noticeError]: see [FlowNotice].
 * - [error] belongs to [HomeFlowPhase.ERROR] only; a failed foreground or next-page read keeps the queue
 *   silently. [refreshing]: a foreground window is in flight. With no card left the phase is LOADING
 *   while review decisions are still on their way, so the summary shows only settled counts.
 */
data class HomeFlowState(
    val group: HomeActionGroup? = null,
    val phase: HomeFlowPhase = HomeFlowPhase.LOADING,
    val current: HomeFlowCard? = null,
    val upcoming: List<HomeFlowCard> = emptyList(),
    val position: Int = 0,
    val total: Int = 0,
    val passed: Int = 0,
    val error: ClientError? = null,
    val refreshing: Boolean = false,
    val confirmed: Int = 0,
    val deferred: Int = 0,
    val saved: Int = 0,
    val reanalyzed: Int = 0,
    val skipped: Int = 0,
    val fill: ItemDraft? = null,
    val fieldErrors: Set<DraftField> = emptySet(),
    val saving: Boolean = false,
    val reanalyzing: Boolean = false,
    val notice: FlowNotice? = null,
    val noticeError: ClientError? = null,
)
