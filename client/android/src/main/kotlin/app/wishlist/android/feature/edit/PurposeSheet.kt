package app.wishlist.android.feature.edit

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wishlist.android.R
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLButton
import app.wishlist.android.designsystem.WLButtonKind
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLIconTile
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.designsystem.overlay.LocalOverlayHostState
import app.wishlist.android.designsystem.overlay.OverlayHostState
import app.wishlist.android.designsystem.overlay.SheetDismiss
import app.wishlist.android.designsystem.overlay.WLDialogSpec
import app.wishlist.android.designsystem.overlay.WLSheetTitleStyle
import app.wishlist.android.feature.category.CategoryFormSlot
import app.wishlist.android.feature.category.SheetTileButton
import app.wishlist.android.feature.category.SkeletonBar
import app.wishlist.android.feature.detail.DetailText
import app.wishlist.android.feature.purpose.PurposeCreateForm
import app.wishlist.android.feature.purpose.purposeColor
import app.wishlist.android.feature.purpose.purposeFormDismiss
import app.wishlist.android.feature.purpose.purposeIcon
import app.wishlist.shared.model.PurposeOption
import app.wishlist.shared.presentation.PurposeFormPresenter
import app.wishlist.shared.presentation.PurposePickerPresenter

/** The purpose sheet's page: the list, or the in-sheet C6 create form (`+ 새 목적 만들기`). */
internal class PurposeSheetPage {
    var creating by mutableStateOf(false)
    var form by mutableStateOf<PurposeFormPresenter?>(null)
}

/**
 * FProductPurposeSheet (spec 구현 판단 · 목적 시트): PUR-01 SELECT rows (icon tile, name, radio); a row picks
 * and closes, `목적 연결 해제` unlinks and closes, `+ 새 목적 만들기` turns the same sheet into the C6 create
 * form (back/취소 return to the list, asking first with input via [discardToList]; the sheet gestures and X
 * ask via [discardAndClose]); a create picks the new purpose and closes. The pick arrives in [picker]'s `result`.
 */
internal fun OverlayHostState.showPurposeSheet(
    picker: PurposePickerPresenter,
    forms: CategoryFormSlot<PurposeFormPresenter>,
    selectedId: String?,
    page: PurposeSheetPage,
    discardToList: WLDialogSpec,
    discardAndClose: WLDialogSpec,
): Boolean {
    picker.open(selectedId)
    page.creating = false
    return showSheet(
        draggable = true,
        dismissGuard = { page.form?.takeIf { page.creating }?.let { purposeFormDismiss(it.state.value) } ?: SheetDismiss.Allow },
        onConfirmDismiss = { showDialog(discardAndClose) },
        selfLaidOut = true,
        accountScoped = true,
    ) { PurposeSheetContent(picker, forms, page, discardToList, discardAndClose) }
}

@Composable
private fun PurposeSheetContent(
    picker: PurposePickerPresenter,
    forms: CategoryFormSlot<PurposeFormPresenter>,
    page: PurposeSheetPage,
    discardToList: WLDialogSpec,
    discardAndClose: WLDialogSpec,
) {
    val overlay = LocalOverlayHostState.current
    val c = LocalWLColors.current
    val state by picker.state.collectAsState()
    Column(Modifier.fillMaxWidth().animateContentSize(tween(WishlistTokens.Motion.headerCollapseScroll, easing = WishlistTokens.Curve.emphasized))) {
        val form = page.form
        if (page.creating && form != null) {
            PurposeCreateForm(
                form, discardToList,
                onCreated = picker::onCreated,
                onBack = { page.creating = false },
                closeDiscard = discardAndClose,
                header = { back, close ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s8)) {
                        SheetTileButton(WLLineIcon.Back, stringResource(R.string.purpose_sheet_back), back)
                        WLText(stringResource(R.string.purpose_create), WLSheetTitleStyle, Modifier.weight(1f))
                        SheetTileButton(WLLineIcon.Close, stringResource(R.string.wl_close), close)
                    }
                },
            )
            return@Column
        }
        Column(
            Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(start = WishlistTokens.Space.screenMargin, end = WishlistTokens.Space.screenMargin, top = 4.dp, bottom = WishlistTokens.Space.s16)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12),
        ) {
            WLText(stringResource(R.string.purpose_sheet_title), WLSheetTitleStyle, color = c.text)
            val error = state.error
            when {
                state.options.isEmpty() && error != null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12)) {
                    WLText(stringResource(DetailText.errorText(error)), WLType.body, Modifier.weight(1f), color = c.textSecondary)
                    WLButton(stringResource(R.string.detail_retry), WLButtonKind.Secondary, onClick = picker::retry)
                }
                state.options.isEmpty() && state.loading -> Column(verticalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s16)) {
                    listOf(180, 140, 160).forEach { SkeletonBar(it.dp, height = 36.dp) }
                }
                else -> Column {
                    state.options.forEach { option ->
                        PurposeRow(option, selected = option.id == state.selectedId) {
                            picker.select(option.id)
                            overlay.dismiss()
                        }
                    }
                }
            }
            CreateButton {
                page.form = forms.fresh().also { it.startCreate() }
                page.creating = true
            }
            WLButton(stringResource(R.string.purpose_sheet_unlink), WLButtonKind.Secondary, onClick = {
                picker.clear()
                overlay.dismiss()
            }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** 줄 최소 56: 목적 아이콘 타일 36(모서리 12, 목적 색) + 15 이름 + 고름 표시 24(고름: 반전색 원 + 체크, 아님: 2 테두리). */
@Composable
private fun PurposeRow(option: PurposeOption, selected: Boolean, onClick: () -> Unit) {
    val c = LocalWLColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12),
    ) {
        WLIconTile(size = 36.dp, radius = 12.dp, color = purposeColor(option.colorKey)) {
            WLIcon(purposeIcon(option.iconKey), size = 18.dp, color = WishlistTokens.Purpose.onPurpose)
        }
        WLText(option.name, WLType.body.copy(fontSize = 15.sp), Modifier.weight(1f), color = c.text, maxLines = 1)
        if (selected) {
            Box(Modifier.size(24.dp).clip(CircleShape).background(c.text), contentAlignment = Alignment.Center) {
                WLIcon(WLLineIcon.CheckBold, size = 14.dp, color = c.onInverse)
            }
        } else {
            Box(Modifier.size(24.dp).border(2.dp, c.underline, CircleShape))
        }
    }
}

/** `+ 새 목적 만들기`: 높이 52 pill, 점선 1.5 보조색, + 18 + 15/700. */
@Composable
private fun CreateButton(onClick: () -> Unit) {
    val c = LocalWLColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(WishlistTokens.Radius.pill))
            .editDashed(c.textSecondary, 26.dp)
            .clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WLIcon(WLLineIcon.Plus, size = 18.dp, color = c.text)
        WLText(stringResource(R.string.purpose_sheet_create), WLType.body.copy(fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), color = c.text)
    }
}
