package app.wishlist.shared.presentation

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.model.DeletionImpact
import app.wishlist.shared.model.WishlistItem

/**
 * A one-time message of the detail screen; the platform owns the text and calls
 * [ItemDetailPresenter.consumeNotice] once shown.
 *
 * - [SAVE_FAILED]: the save did not go through (network, server, ...) and the draft is kept; or the item
 *   can no longer be edited (a 409 STATE re-read, or a refresh while editing, showed no EDIT): the draft is
 *   dropped and [ItemDetailState.noticeError] is `WISHLIST_ITEM_STATE_CONFLICT` ("지금은 편집할 수 없어요").
 * - [CHANGED_ELSEWHERE]: a 409 brought in the latest item; the user's changed fields stay on top of it
 *   ("다른 곳에서 바뀐 내용을 불러왔어요. 확인한 뒤 다시 저장해 주세요"). Saving again sends the new version.
 * - [PHOTO_FAILED]: save was pressed while the picked photo had failed to upload ("사진을 올리지 못했어요").
 * - [REANALYZE_LIMITED]: 429 `WISHLIST_ITEM_REANALYSIS_RATE_LIMITED`; [ItemDetailState.noticeError] has `retryAfterSeconds`.
 * - [REANALYZE_FAILED]: `다시 분석` did not start (any other failure).
 * - [ACTION_FAILED]: delete or its impact lookup failed.
 */
enum class DetailNoticeKind { SAVE_FAILED, CHANGED_ELSEWHERE, PHOTO_FAILED, REANALYZE_LIMITED, REANALYZE_FAILED, ACTION_FAILED }

/** [LOADING_IMPACT]: ITEM-03 is read for the impact; [CONFIRM]: the dialog asks; [DELETING]: ITEM-05 is on the way. */
enum class DeletePhase { LOADING_IMPACT, CONFIRM, DELETING }

/**
 * The delete confirmation. [impact] (null, or its `purpose` null) hides the purpose line; a
 * `remainingCount` of 0 is the "마지막 후보를 지워도 목적은 남아요" emphasis.
 */
data class DeleteConfirmState(val phase: DeletePhase, val impact: DeletionImpact?)

/**
 * Item detail screen state. UI/navigation callbacks never live here. The C4 item/loading/error axes
 * stay; C8 adds the edit draft and the command states.
 *
 * - [draft]: non-null while editing (FProductEdit / FProductFillEdit); [fieldErrors]: fields to mark.
 * - [discardPrompt]: `취소` found changes; show "변경 사항을 버릴까요?" while [draft] is non-null. Once the draft
 *   has no changes left (undone, or a refresh brought the same values) the cancel completes: [draft] becomes null.
 * - [saving]: the save runs (it may first wait for the picked photo's upload); the draft is locked.
 * - [notice] / [noticeError]: see [DetailNoticeKind].
 * - [delete]: the delete confirmation; [deleted]: the item is gone (ITEM-05 204, or it was already
 *   gone); the platform closes the screen.
 * - [reanalyzing]: ITEM-06 is on the way.
 */
data class ItemDetailState(
    val item: WishlistItem?,
    val loading: Boolean,
    val error: ClientError?,
    val draft: ItemDraft? = null,
    val fieldErrors: Set<DraftField> = emptySet(),
    val discardPrompt: Boolean = false,
    val saving: Boolean = false,
    val notice: DetailNoticeKind? = null,
    val noticeError: ClientError? = null,
    val delete: DeleteConfirmState? = null,
    val deleted: Boolean = false,
    val reanalyzing: Boolean = false,
) {
    companion object {
        /** Nothing loaded: before the first load and right after an account/generation change. */
        val Initial = ItemDetailState(item = null, loading = false, error = null)
    }
}
