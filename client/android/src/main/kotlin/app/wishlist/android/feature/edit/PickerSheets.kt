package app.wishlist.android.feature.edit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import app.wishlist.android.WishlistApplication
import app.wishlist.android.designsystem.overlay.LocalOverlayHostState
import app.wishlist.android.feature.category.CategoryFormSlot
import app.wishlist.android.feature.category.CategoryPresenterOwner
import app.wishlist.android.feature.category.PickerPage
import app.wishlist.android.feature.category.rememberDiscardSpec
import app.wishlist.android.feature.category.showCategoryPicker
import app.wishlist.android.navigation.LocalWLEntryViewModelStoreOwner
import app.wishlist.shared.domain.PurposeRef

/** Opens the category sheet (C5) or the purpose sheet (C8) with the given row marked. */
internal class PickerSheets(val openCategory: (selectedId: String?) -> Unit, val openPurpose: (selectedId: String?) -> Unit)

/**
 * The C5 category picker (in-sheet create) and the C8 purpose sheet (in-sheet C6 create) for one screen:
 * their presenters live in the screen entry's ViewModelStore under [keyPrefix]; a pick goes to
 * [onCategory] / [onPurpose] (null = `목적 연결 해제`) and is consumed. Used by the detail edit and the flows.
 */
@Composable
internal fun rememberPickerSheets(
    keyPrefix: String,
    onCategory: (id: String, name: String?) -> Unit,
    onPurpose: (PurposeRef?) -> Unit,
): PickerSheets {
    val overlay = LocalOverlayHostState.current
    val storeOwner = LocalWLEntryViewModelStoreOwner.current
    val runtime = (LocalContext.current.applicationContext as WishlistApplication).runtime
    val latestCategory by rememberUpdatedState(onCategory)
    val latestPurpose by rememberUpdatedState(onPurpose)

    val categoryPicker = remember(storeOwner) { CategoryPresenterOwner.of(storeOwner, "$keyPrefix.categoryPicker") { runtime.categoryPickerPresenter() } }.presenter
    val categoryForms = remember(storeOwner) { CategoryFormSlot.of(storeOwner, "$keyPrefix.categoryForm") { runtime.categoryFormPresenter() } }
    val categoryPage = remember { PickerPage() }
    val toChips = rememberDiscardSpec { categoryPage.creating = false }
    val closeCategory = rememberDiscardSpec { overlay.dismissAll() }
    val categoryState by categoryPicker.state.collectAsState()
    LaunchedEffect(categoryState.result) {
        val result = categoryState.result ?: return@LaunchedEffect
        latestCategory(result.id, result.name)
        categoryPicker.consumeResult()
    }

    val purposePicker = remember(storeOwner) { CategoryPresenterOwner.of(storeOwner, "$keyPrefix.purposePicker") { runtime.purposePickerPresenter() } }.presenter
    val purposeForms = remember(storeOwner) { CategoryFormSlot.of(storeOwner, "$keyPrefix.purposeForm") { runtime.purposeFormPresenter() } }
    val purposePage = remember { PurposeSheetPage() }
    val toList = rememberDiscardSpec { purposePage.creating = false }
    val closePurpose = rememberDiscardSpec { overlay.dismissAll() }
    val purposeState by purposePicker.state.collectAsState()
    LaunchedEffect(purposeState.result) {
        val result = purposeState.result ?: return@LaunchedEffect
        latestPurpose(result.purpose)
        purposePicker.consumeResult()
    }

    return remember(overlay, categoryPicker, purposePicker) {
        PickerSheets(
            openCategory = { selected -> overlay.showCategoryPicker(categoryPicker, categoryForms, selected, categoryPage, toChips, closeCategory) },
            openPurpose = { selected -> overlay.showPurposeSheet(purposePicker, purposeForms, selected, purposePage, toList, closePurpose) },
        )
    }
}
