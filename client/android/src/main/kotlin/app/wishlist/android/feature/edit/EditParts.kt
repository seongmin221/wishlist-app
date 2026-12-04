package app.wishlist.android.feature.edit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.wishlist.android.R
import app.wishlist.android.designsystem.DISABLED_ALPHA
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.PurposeDot
import app.wishlist.android.designsystem.WLButton
import app.wishlist.android.designsystem.WLButtonKind
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.feature.detail.DetailStyles
import app.wishlist.android.feature.detail.DetailText
import app.wishlist.shared.domain.PurposeRef

/** 점선 테두리 1.5(보드 FProductFill 사진 칸·빈 줄, `+ 새 목적 만들기`): 대시 4·간격 3. */
internal fun Modifier.editDashed(color: Color, radius: Dp): Modifier = drawBehind {
    val stroke = 1.5.dp.toPx()
    drawRoundRect(
        color, topLeft = Offset(stroke / 2, stroke / 2), size = Size(size.width - stroke, size.height - stroke),
        cornerRadius = CornerRadius(radius.toPx()),
        style = Stroke(stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
    )
}

/**
 * 편집 하단 바(보드 FProductEdit): 왼쪽 취소(카드색, 1) · 오른쪽 저장(반전색, 2), 높이 56. 저장 중이면 저장에 진행 표시, 둘 다 잠긴다.
 * [photoWaiting]: 고른 사진이 아직 초안에 들어오지 않았다(기기 인코딩 중): 저장만 진행 표시로 기다리고 취소는 된다.
 */
@Composable
internal fun EditBar(saving: Boolean, onCancel: () -> Unit, onSave: () -> Unit, photoWaiting: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        WLButton(stringResource(R.string.edit_cancel), WLButtonKind.Secondary, onCancel, Modifier.weight(1f).heightIn(min = 56.dp), enabled = !saving)
        WLButton(stringResource(R.string.edit_save), WLButtonKind.Primary, onSave, Modifier.weight(2f).heightIn(min = 56.dp), loading = saving || photoWaiting)
    }
}

/** 편집 정보 줄(보드): 최소 56, 왼쪽 16·오른쪽 12, 라벨 폭 60 14 보조색, 값 15/700 오른쪽 정렬, 끝 화살표 18. */
@Composable
internal fun EditRow(label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, value: @Composable RowScope.() -> Unit) {
    val c = LocalWLColors.current
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = WishlistTokens.Space.s16, end = WishlistTokens.Space.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12),
    ) {
        WLText(label, WLType.body, Modifier.width(60.dp), color = c.textSecondary, maxLines = 1)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically, content = value)
        WLIcon(WLLineIcon.ChevronRight, size = 18.dp, color = c.text)
    }
}

/** 값 칸: 있으면 15/700, 없으면 15/400 보조색 안내(골라 주세요·목적 미지정). */
@Composable
internal fun EditValue(text: String?, empty: String) {
    val c = LocalWLColors.current
    if (text != null) {
        WLText(text, DetailStyles.infoValue, textAlign = TextAlign.End, maxLines = 1)
    } else {
        WLText(empty, DetailStyles.infoValue.copy(fontWeight = FontWeight.Normal), color = c.textSecondary, maxLines = 1)
    }
}

/** 목적 값: 색 점 10 + 이름(간격 8), 없으면 "목적 미지정". */
@Composable
internal fun PurposeValue(purpose: PurposeRef?) {
    val name = purpose?.name?.takeIf { it.isNotBlank() }
    if (name == null) {
        EditValue(null, stringResource(R.string.detail_purpose_none))
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s8)) {
        val color = DetailText.purposeColor(purpose.colorKey)
        if (color != null) PurposeDot(color) else Box(Modifier.size(10.dp).background(LocalWLColors.current.textSecondary, CircleShape))
        EditValue(name, "")
    }
}

/** 칸 아래 입력 오류(위험색 12). */
@Composable
internal fun FieldErrorLine(text: String, modifier: Modifier = Modifier) {
    WLText(text, WLType.label, modifier, color = WishlistTokens.Danger.surface)
}
