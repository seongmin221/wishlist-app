package app.wishlist.android.feature.edit

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.wishlist.android.R
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.overlay.LocalOverlayHostState
import app.wishlist.android.designsystem.overlay.WLMenuAnchor
import app.wishlist.android.designsystem.overlay.WLMenuItem
import app.wishlist.android.feature.detail.ItemDetailPresenterOwner
import app.wishlist.android.feature.home.resolve
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.presentation.DeletePhase
import app.wishlist.shared.presentation.DetailNoticeKind
import app.wishlist.shared.presentation.ItemDetailState

/**
 * The C8 edit wiring of one detail screen: the category and purpose sheets (their presenters live in the
 * screen entry's ViewModelStore), the photo picker and its re-encode, the discard and delete confirmations
 * (shown while the presenter state asks for them) and the brief notices. Screens read [pick], [editKey]
 * and [reseedKey] and call the open* functions; every rule stays in [app.wishlist.shared.presentation.ItemDetailPresenter].
 */
internal class ItemEditHost(
    val owner: ItemDetailPresenterOwner,
    val photoAnchor: WLMenuAnchor,
    val pick: PhotoPick,
    /** Changes with each edit session (a new draft): the text fields re-seed. */
    val editKey: Int,
    /** Changes with each CHANGED_ELSEWHERE notice: the text fields take the rebased draft. */
    val reseedKey: Int,
    /** A presenter notice to show (seq, text); the screen merges it with its own brief line. */
    val notice: Pair<Int, String>?,
    val openCategory: () -> Unit,
    val openPurpose: () -> Unit,
    /** `사진 변경` / the fill photo slot: a choice (pick · remove) with a user photo, otherwise the picker at once. */
    val changePhoto: () -> Unit,
) {
    val presenter get() = owner.presenter
}

@Composable
internal fun rememberItemEditHost(owner: ItemDetailPresenterOwner, state: ItemDetailState): ItemEditHost {
    val presenter = owner.presenter
    val overlay = LocalOverlayHostState.current
    val context = LocalContext.current
    val pick by owner.photoPick.collectAsState()

    // Category sheet (C5) and purpose sheet (FProductPurposeSheet); keys kept from phase A.
    val sheets = rememberPickerSheets("detail", onCategory = presenter::setCategory, onPurpose = presenter::setPurpose)

    val latestState by rememberUpdatedState(state)
    // Photo: Android Photo Picker (images only) → re-encode off the main thread → pickPhoto. The pick waits (저장 and
    // 사진 변경 locked) until the draft shows its new token.
    val draftToken = (state.draft?.photo as? PhotoDraft.Picked)?.token
    LaunchedEffect(draftToken, pick.waiting, pick.encoding, state.saving, state.reanalyzing) {
        owner.observeDraftPhoto(draftToken, state.saving, state.reanalyzing)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) owner.pickPhoto(context.contentResolver, uri, (latestState.draft?.photo as? PhotoDraft.Picked)?.token)
    }
    val pickImage = { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val photoAnchor = remember { WLMenuAnchor() }
    val pickText = stringResource(R.string.edit_photo_pick)
    val removeText = stringResource(R.string.edit_photo_remove)
    // The preview goes once the draft no longer shows a pick (revert, remove, discard, saved) — not while it is still encoding.
    var lastPhoto by remember { mutableStateOf<PhotoDraft?>(null) }
    LaunchedEffect(state.draft?.photo, state.draft == null) {
        val now = state.draft?.photo
        if (state.draft == null || (lastPhoto is PhotoDraft.Picked && now !is PhotoDraft.Picked)) owner.forgetPhoto()
        lastPhoto = now
    }

    // Confirmations follow the presenter state (also after a rotation).
    val texts = rememberEditDialogTexts()
    val discard = remember(presenter, texts) { discardSpec(presenter, texts) }
    // Whether the user pressed 삭제 in the open dialog: an ACTION_FAILED before that is the impact read failing.
    val deleteConfirmed = remember { DeleteConfirmed() }
    val delete = remember(presenter, texts) { deleteSpec(presenter, texts) { deleteConfirmed.value = true } }
    val asksDiscard = state.discardPrompt && state.draft != null
    LaunchedEffect(asksDiscard) { if (asksDiscard) overlay.showDialogWhenPossible(discard) else overlay.dismissDialog(discard) }
    val asksDelete = state.delete != null && !state.deleted
    LaunchedEffect(asksDelete) {
        if (asksDelete) {
            // A screen composed again while the delete runs (rotation) keeps the 삭제 the user pressed: the presenter
            // (in the ViewModel) is still DELETING, so a failure says the delete failed, not the impact read (PR #29 review).
            deleteConfirmed.value = state.delete?.phase == DeletePhase.DELETING
            overlay.showDialogWhenPossible(delete)
        } else {
            overlay.dismissDialog(delete)
        }
    }
    DisposableEffect(overlay, discard, delete) {
        onDispose {
            overlay.dismissDialog(discard)
            overlay.dismissDialog(delete)
        }
    }

    // Brief notices: the presenter's, a pick that did not read as an image, and a pick that was not taken.
    var noticeSeq by remember { mutableIntStateOf(0) }
    var noticeText by remember { mutableStateOf<String?>(null) }
    var reseedKey by remember { mutableIntStateOf(0) }
    val noticeKind = state.notice
    val resolved = noticeKind?.let { EditText.notice(it, state.noticeError, editing = state.draft != null, deleteConfirmed = deleteConfirmed.value).resolve() }
    LaunchedEffect(noticeKind, state.noticeError) {
        if (noticeKind == null || resolved == null) return@LaunchedEffect
        if (noticeKind == DetailNoticeKind.CHANGED_ELSEWHERE) reseedKey++
        noticeText = resolved
        noticeSeq++
        presenter.consumeNotice()
    }
    val unreadable = stringResource(R.string.edit_notice_photo_unreadable)
    LaunchedEffect(pick.unreadable) {
        if (pick.unreadable == 0) return@LaunchedEffect
        noticeText = unreadable
        noticeSeq++
        owner.consumeUnreadable()
    }
    // A pick the Presenter did not take (final review I-1): said, never silently lost.
    val dropped = stringResource(R.string.edit_notice_photo_failed)
    LaunchedEffect(pick.dropped) {
        if (pick.dropped == 0) return@LaunchedEffect
        noticeText = dropped
        noticeSeq++
        owner.consumeDropped()
    }

    // A new draft (null → draft) is a new edit session.
    val sessions = remember { EditSessions() }
    val editKey = sessions.keyFor(state.draft != null)

    return ItemEditHost(
        owner = owner,
        photoAnchor = photoAnchor,
        pick = pick,
        editKey = editKey,
        reseedKey = reseedKey,
        notice = noticeText?.let { noticeSeq to it },
        openCategory = { sheets.openCategory(latestState.draft?.category?.id) },
        openPurpose = { sheets.openPurpose(latestState.draft?.purpose?.id) },
        changePhoto = {
            val item = latestState.item
            val bounds = photoAnchor.boundsInWindow()
            if (item != null && ItemDraftRules.hasUserPhoto(item) && bounds != null) {
                overlay.showMenu(bounds, listOf(
                    WLMenuItem(pickText, icon = { WLIcon(WLLineIcon.Image, size = 18.dp) }) { pickImage() },
                    WLMenuItem(removeText, icon = { WLIcon(WLLineIcon.Trash, size = 18.dp) }) { presenter.removePhoto() },
                ))
            } else {
                pickImage()
            }
        },
    )
}

/** Counts edit sessions in composition (no snapshot state: the key is read in the same pass that moved it). */
private class EditSessions {
    private var key = 0
    private var editing = false

    fun keyFor(editingNow: Boolean): Int {
        if (editingNow && !editing) key++
        editing = editingNow
        return key
    }
}

/** Main-thread flag of the open delete dialog (plain field: read when the notice arrives, never drawn). */
private class DeleteConfirmed {
    var value = false
}
