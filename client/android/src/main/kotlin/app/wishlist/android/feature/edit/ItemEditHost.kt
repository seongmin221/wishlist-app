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
import app.wishlist.android.WishlistApplication
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.overlay.LocalOverlayHostState
import app.wishlist.android.designsystem.overlay.WLMenuAnchor
import app.wishlist.android.designsystem.overlay.WLMenuItem
import app.wishlist.android.feature.category.CategoryFormSlot
import app.wishlist.android.feature.category.CategoryPresenterOwner
import app.wishlist.android.feature.category.PickerPage
import app.wishlist.android.feature.category.rememberDiscardSpec
import app.wishlist.android.feature.category.showCategoryPicker
import app.wishlist.android.feature.detail.ItemDetailPresenterOwner
import app.wishlist.android.feature.home.resolve
import app.wishlist.android.navigation.LocalWLEntryViewModelStoreOwner
import app.wishlist.shared.domain.ItemDraftRules
import app.wishlist.shared.domain.PhotoDraft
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
    val storeOwner = LocalWLEntryViewModelStoreOwner.current
    val context = LocalContext.current
    val runtime = (context.applicationContext as WishlistApplication).runtime
    val pick by owner.photoPick.collectAsState()

    // Category sheet (C5 FProductCategoryPicker/Create).
    val categoryPicker = remember(storeOwner) { CategoryPresenterOwner.of(storeOwner, "detail.categoryPicker") { runtime.categoryPickerPresenter() } }.presenter
    val categoryForms = remember(storeOwner) { CategoryFormSlot.of(storeOwner, "detail.categoryForm") { runtime.categoryFormPresenter() } }
    val categoryPage = remember { PickerPage() }
    val toChips = rememberDiscardSpec { categoryPage.creating = false }
    val closeCategory = rememberDiscardSpec { overlay.dismissAll() }
    val categoryState by categoryPicker.state.collectAsState()
    LaunchedEffect(categoryState.result) {
        val result = categoryState.result ?: return@LaunchedEffect
        presenter.setCategory(result.id, result.name)
        categoryPicker.consumeResult()
    }

    // Purpose sheet (FProductPurposeSheet, C6 create form inside).
    val purposePicker = remember(storeOwner) { CategoryPresenterOwner.of(storeOwner, "detail.purposePicker") { runtime.purposePickerPresenter() } }.presenter
    val purposeForms = remember(storeOwner) { CategoryFormSlot.of(storeOwner, "detail.purposeForm") { runtime.purposeFormPresenter() } }
    val purposePage = remember { PurposeSheetPage() }
    val toList = rememberDiscardSpec { purposePage.creating = false }
    val closePurpose = rememberDiscardSpec { overlay.dismissAll() }
    val purposeState by purposePicker.state.collectAsState()
    LaunchedEffect(purposeState.result) {
        val result = purposeState.result ?: return@LaunchedEffect
        presenter.setPurpose(result.purpose)
        purposePicker.consumeResult()
    }

    // Photo: Android Photo Picker (images only) → re-encode off the main thread → pickPhoto.
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) owner.pickPhoto(context.contentResolver, uri)
    }
    val pickImage = { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val photoAnchor = remember { WLMenuAnchor() }
    val pickText = stringResource(R.string.edit_photo_pick)
    val removeText = stringResource(R.string.edit_photo_remove)
    val latestState by rememberUpdatedState(state)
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
            deleteConfirmed.value = false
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

    // Brief notices: the presenter's, and a pick that did not read as an image.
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
        openCategory = {
            overlay.showCategoryPicker(categoryPicker, categoryForms, latestState.draft?.category?.id, categoryPage, toChips, closeCategory)
        },
        openPurpose = {
            overlay.showPurposeSheet(purposePicker, purposeForms, latestState.draft?.purpose?.id, purposePage, toList, closePurpose)
        },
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
