package app.wishlist.android.feature.edit

import androidx.annotation.StringRes
import app.wishlist.android.R
import app.wishlist.android.feature.home.ResText
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.domain.DisplayFormat
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.model.DeletionImpact
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.presentation.DetailNoticeKind

/** The detail ⋯ menu entries (FProductDetail: 편집 · 삭제, FProductProcessing: 삭제). */
internal enum class MenuAction { EDIT, DELETE }

/** Which help line the delete confirmation's `?` opens (FProductDeleteConfirm / Processing / Fill boards). */
internal sealed interface DeleteHelp {
    /** Linked to a purpose that keeps [count] (> 0) candidates. */
    data class Remaining(val count: Int) : DeleteHelp
    /** The last candidate of its purpose: "마지막 후보를 지워도 목적은 남아요" is the emphasis. */
    data object Last : DeleteHelp
    data object NoPurpose : DeleteHelp
    /** An analysing item without a purpose ("아직 목적에 연결되지 않은 …"). */
    data object Processing : DeleteHelp
}

/** The delete confirmation's item row: the product's own words, or a sentence about where it came from. */
internal sealed interface DeleteTarget {
    data class Text(val text: String) : DeleteTarget
    data class Res(val text: ResText) : DeleteTarget
}

/** C8 edit · delete wording keys and small UI rules (pure; KMP owns every rule about commands). */
internal object EditText {
    /** 편집 when the server allows EDIT or MANUAL_COMPLETE (never while analysing), 삭제 when it allows DELETE. */
    fun menuActions(item: WishlistItem, processing: Boolean): List<MenuAction> = buildList {
        val actions = item.allowedActions
        if (!processing && (ItemAction.EDIT in actions || ItemAction.MANUAL_COMPLETE in actions)) add(MenuAction.EDIT)
        if (ItemAction.DELETE in actions) add(MenuAction.DELETE)
    }

    /**
     * The brief line of a presenter notice. A SAVE_FAILED that ended editing (no draft, STATE conflict) is
     * "지금은 편집할 수 없어요"; a connection failure says so; the reanalysis limit carries its wait.
     */
    fun notice(kind: DetailNoticeKind, error: ClientError?, editing: Boolean, deleteConfirmed: Boolean = true): ResText = when (kind) {
        DetailNoticeKind.SAVE_FAILED -> when {
            !editing && error?.code == STATE_CONFLICT -> ResText(R.string.edit_notice_not_editable)
            error?.kind == ErrorKind.NETWORK || error?.kind == ErrorKind.TIMEOUT -> ResText(R.string.edit_notice_save_offline)
            else -> ResText(R.string.edit_notice_save_failed)
        }
        DetailNoticeKind.CHANGED_ELSEWHERE -> ResText(R.string.edit_notice_changed_elsewhere)
        DetailNoticeKind.PHOTO_FAILED -> ResText(R.string.edit_notice_photo_failed)
        DetailNoticeKind.REANALYZE_LIMITED -> error?.retryAfterSeconds?.takeIf { it > 0 }
            ?.let { ResText(R.string.edit_notice_reanalyze_limited, it) }
            ?: ResText(R.string.edit_notice_reanalyze_limited_soon)
        DetailNoticeKind.REANALYZE_FAILED -> ResText(R.string.edit_notice_reanalyze_failed)
        // ACTION_FAILED is also the deletion-impact read (ITEM-03) failing before the user confirmed anything.
        DetailNoticeKind.ACTION_FAILED -> ResText(if (deleteConfirmed) R.string.edit_notice_delete_failed else R.string.edit_notice_delete_impact_failed)
    }

    /** [name]: the draft's name; an empty (whitespace-only) required name asks for one instead of quoting the limit. */
    @StringRes
    fun fieldError(field: DraftField, name: String? = null): Int = when (field) {
        DraftField.NAME -> if (name != null && name.isBlank()) R.string.edit_error_name_empty else R.string.edit_error_name
        DraftField.BRAND -> R.string.edit_error_brand
        DraftField.CATEGORY -> R.string.edit_error_category
        DraftField.PURPOSE -> R.string.edit_error_purpose
        DraftField.PHOTO -> R.string.edit_error_photo
    }

    fun deleteHelp(impact: DeletionImpact?, processing: Boolean): DeleteHelp {
        val purpose = impact?.purpose ?: return if (processing) DeleteHelp.Processing else DeleteHelp.NoPurpose
        return if (purpose.remainingCount <= 0) DeleteHelp.Last else DeleteHelp.Remaining(purpose.remainingCount)
    }

    /** The help box sentences in order (the boards' copy; [DeleteHelp.Last] keeps the "목적은 남아요" sentence). */
    fun helpLines(help: DeleteHelp): List<ResText> = when (help) {
        is DeleteHelp.Remaining -> listOf(
            ResText(R.string.delete_help_remaining, args = listOf(help.count)),
            ResText(R.string.delete_help_purpose_stays),
            ResText(R.string.delete_help_archive),
        )
        DeleteHelp.Last -> listOf(
            ResText(R.string.delete_help_last),
            ResText(R.string.delete_help_purpose_stays),
            ResText(R.string.delete_help_archive),
        )
        DeleteHelp.NoPurpose -> listOf(ResText(R.string.delete_help_no_purpose))
        DeleteHelp.Processing -> listOf(ResText(R.string.delete_help_processing))
    }

    /** "‘{purpose}’ 후보에서 빠져요" only when the item is linked to a purpose. */
    fun purposeLine(impact: DeletionImpact?): ResText? = impact?.purpose?.let { ResText(R.string.delete_purpose_line, it.name) }

    fun deleteTarget(item: WishlistItem, processing: Boolean): DeleteTarget {
        val host = DisplayFormat.host(item.sourceUrl)
        if (processing) return DeleteTarget.Res(ResText(R.string.delete_target_processing, host))
        val name = item.product.name?.takeIf { it.isNotBlank() } ?: return DeleteTarget.Res(ResText(R.string.delete_target_unnamed, host))
        val brand = item.product.brand?.takeIf { it.isNotBlank() && !name.startsWith(it.trim()) }
        return DeleteTarget.Text(listOfNotNull(brand, name).joinToString(" "))
    }

    private const val STATE_CONFLICT = "WISHLIST_ITEM_STATE_CONFLICT"
}

/**
 * The edit fields keep their own text while typing (the presenter's draft follows on its lane). A newer
 * draft value (a refresh rebase) replaces the field only when the user has not typed in it since it was
 * seeded; a 409 (CHANGED_ELSEWHERE) re-seeds every field from the draft instead.
 */
internal object DraftTextSync {
    /** The new field text, or null to keep [local]. */
    fun follow(local: String, seeded: String, draft: String): String? = draft.takeIf { local == seeded && draft != local }
}
