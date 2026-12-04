package app.wishlist.android.feature.edit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.wishlist.android.R
import app.wishlist.android.designsystem.DISABLED_ALPHA
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.feature.detail.DetailStyles
import app.wishlist.android.feature.detail.NoticeCard
import app.wishlist.android.feature.detail.PhotoFrame
import app.wishlist.android.feature.detail.PhotoSource
import app.wishlist.android.feature.detail.ProductPhoto
import app.wishlist.android.feature.detail.SavedLine
import app.wishlist.android.feature.detail.photoSourceFor
import app.wishlist.android.feature.detail.rememberMinuteClock
import app.wishlist.shared.domain.DisplayFormat
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.presentation.ItemDetailState

/**
 * FProductFill (view) / FProductFillEdit (edit) for an INCOMPLETE item: the photo slot (dashed `사진 추가 · 선택`
 * without a photo), the notice card with `다시 분석` (view, REANALYZE allowed only), the guidance line, then
 * dashed 제품명 / 카테고리 rows (view: a tap starts the edit) or the edit card (name input, category, purpose).
 * [showPhoto] is false when the screen already drew the shared photo slot (C5 card → detail).
 */
@Composable
internal fun FillContent(item: WishlistItem, noticeRes: Int, state: ItemDetailState, host: ItemEditHost, showPhoto: Boolean) {
    val c = LocalWLColors.current
    val presenter = host.presenter
    val draft = state.draft
    val editing = draft != null
    val enabled = editing && !state.saving
    val now = rememberMinuteClock()
    if (showPhoto) {
        val hasPhoto = photoSourceFor(item.product.imageUrl) is PhotoSource.Remote
        val previewing = editing && photoSlotShow(draft.photo, host.pick.waiting, host.pick.preview != null) != PhotoSlotShow.ItemPhoto
        if (hasPhoto || previewing) {
            PhotoFrame {
                ProductPhoto(item.product.imageUrl, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, imagePadding = 56.dp, cacheKey = item.product.imageKey)
                if (editing) {
                    EditPhotoLayer(draft.photo, host.pick, enabled, host.photoAnchor, host.changePhoto, presenter::retryPhoto, presenter::revertPhoto)
                } else {
                    Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = presenter::startEdit))
                }
            }
        } else {
            Box(Modifier.padding(horizontal = WishlistTokens.Space.screenMargin)) {
                FillPhotoButton(onClick = if (editing) host.changePhoto else presenter::startEdit, enabled = !state.saving && !host.pick.waiting)
            }
        }
    }
    Column(
        Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp),
        verticalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s20),
    ) {
        val reanalyze = !editing && ItemAction.REANALYZE in item.allowedActions
        NoticeCard(stringResource(noticeRes), DisplayFormat.host(item.sourceUrl), action = if (reanalyze) {
            // Not while a picked photo is still on its way (final review I-1; the view has no draft, so normally never).
            { ReanalyzeButton(state.reanalyzing, enabled = !host.pick.waiting, presenter::reanalyze) }
        } else null)
        WLText(stringResource(R.string.edit_fill_guide), WLType.body.copy(lineHeight = 1.5.em), color = c.textSecondary)
        if (draft == null) {
            Column(verticalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s8)) {
                FillRow(stringResource(R.string.edit_name), item.product.name?.takeIf { it.isNotBlank() }, stringResource(R.string.edit_fill_name_empty), presenter::startEdit)
                FillRow(stringResource(R.string.detail_category), item.category.name?.takeIf { it.isNotBlank() && item.category.id != null },
                    stringResource(R.string.detail_category_empty), presenter::startEdit)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(WishlistTokens.Radius.l)).background(c.card).padding(vertical = WishlistTokens.Space.s4)) {
                    var name by rememberDraftText(draft.name, host.editKey, host.reseedKey)
                    FillNameRow(name, enabled) { name = limitDraftText(it); presenter.setName(name.text) }
                    EditRow(stringResource(R.string.detail_category), enabled, host.openCategory) {
                        EditValue(draft.category?.name?.takeIf { it.isNotBlank() }, stringResource(R.string.detail_category_empty))
                    }
                    EditRow(stringResource(R.string.detail_purpose), enabled, host.openPurpose) { PurposeValue(draft.purpose) }
                }
                EditErrors(state.fieldErrors, listOf(DraftField.NAME, DraftField.CATEGORY, DraftField.PURPOSE, DraftField.PHOTO), draft.name)
            }
        }
        SavedLine(item, now)
    }
}

/** 보기의 빈 줄(보드): 최소 56, 모서리 20 점선 1.5 보조색, 라벨 60 + 값(없으면 보조색 안내) + 화살표. */
@Composable
private fun FillRow(label: String, value: String?, empty: String, onClick: () -> Unit) {
    val c = LocalWLColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(WishlistTokens.Radius.m))
            .editDashed(c.textSecondary, WishlistTokens.Radius.m)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = WishlistTokens.Space.s16, end = WishlistTokens.Space.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12),
    ) {
        WLText(label, WLType.body, Modifier.width(60.dp), color = c.textSecondary, maxLines = 1)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { EditValue(value, empty) }
        WLIcon(WLLineIcon.ChevronRight, size = 18.dp, color = c.text)
    }
}

/** FProductFillEdit 제품명 줄: 라벨 60 + 오른쪽 정렬 15/700 입력(높이 40, 밑줄 1.5 글자색), 안내 "예: 소니 WH-1000XM6". */
@Composable
private fun FillNameRow(value: TextFieldValue, enabled: Boolean, onValueChange: (TextFieldValue) -> Unit) {
    val c = LocalWLColors.current
    val label = stringResource(R.string.edit_name)
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = WishlistTokens.Space.s16),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12),
    ) {
        WLText(label, WLType.body, Modifier.width(60.dp), color = c.textSecondary, maxLines = 1)
        val style = DetailStyles.infoValue.copy(color = c.text, textAlign = TextAlign.End)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = style,
            cursorBrush = SolidColor(c.text),
            interactionSource = source,
            modifier = Modifier
                .weight(1f)
                .height(40.dp)
                .alpha(if (enabled || value.text.isNotEmpty()) 1f else DISABLED_ALPHA)
                .semantics { contentDescription = label }
                .drawBehind {
                    val stroke = 1.5.dp.toPx()
                    val color = if (focused || enabled) c.text else c.underline
                    drawLine(color, Offset(0f, size.height - stroke / 2), Offset(size.width, size.height - stroke / 2), stroke)
                },
            decorationBox = { inner ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                    if (value.text.isEmpty()) BasicText(stringResource(R.string.edit_fill_name_placeholder), style = style.copy(color = c.textSecondary))
                    inner()
                }
            },
        )
    }
}

/** `다시 분석`: 높이 40 pill(sheetField), 다시 아이콘 16 + 13/500. 요청 중에는 진행 표시. */
@Composable
private fun ReanalyzeButton(running: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = LocalWLColors.current
    Row(
        Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(WishlistTokens.Radius.pill))
            .background(c.sheetField)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clickable(enabled = enabled && !running, role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (running) CircularProgressIndicator(Modifier.size(16.dp), color = c.text, strokeWidth = 2.dp) else WLIcon(WLLineIcon.Reload, size = 16.dp, color = c.text)
        WLText(stringResource(R.string.edit_fill_reanalyze), WLType.bodyStrong.copy(fontSize = 13.sp), color = c.text, maxLines = 1)
    }
}
