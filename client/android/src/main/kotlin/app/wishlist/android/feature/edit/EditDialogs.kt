package app.wishlist.android.feature.edit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.wishlist.android.R
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLButtonKind
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.designsystem.overlay.OverlayHostState
import app.wishlist.android.designsystem.overlay.WLDialogConfirm
import app.wishlist.android.designsystem.overlay.WLDialogSpec
import app.wishlist.android.feature.detail.ProductPhoto
import app.wishlist.android.feature.home.resolve
import app.wishlist.shared.domain.DetailKind
import app.wishlist.shared.domain.DetailKinds
import app.wishlist.shared.presentation.DeletePhase
import app.wishlist.shared.presentation.ItemDetailPresenter
import kotlinx.coroutines.flow.first

/** Strings resolved in composition for the C8 dialogs (a spec itself is built outside composition). */
internal data class EditDialogTexts(
    val discardTitle: String, val discardBody: String, val keep: String, val discard: String,
    val deleteTitle: String, val cancel: String, val delete: String,
)

@Composable
internal fun rememberEditDialogTexts(): EditDialogTexts = EditDialogTexts(
    stringResource(R.string.edit_discard_title), stringResource(R.string.edit_discard_body),
    stringResource(R.string.edit_discard_keep), stringResource(R.string.edit_discard_confirm),
    stringResource(R.string.delete_title), stringResource(R.string.delete_cancel), stringResource(R.string.delete_confirm),
)

/** "변경 사항을 버릴까요?" (공통 패턴): `계속 편집` keeps the draft, `버리기` drops it. Shown while `discardPrompt`. */
internal fun discardSpec(presenter: ItemDetailPresenter, t: EditDialogTexts): WLDialogSpec = WLDialogSpec(
    title = t.discardTitle,
    bullets = listOf(t.discardBody),
    cancelText = t.keep,
    confirmText = t.discard,
    confirmKind = WLButtonKind.Primary,
    onDismissed = presenter::keepEditing,
    onDropped = presenter::keepEditing,
    onConfirm = presenter::discardEdit,
)

/**
 * FProductDeleteConfirm: title + `?` (help toggle), the item row, the purpose / irreversible bullets, the help
 * box, 취소 · red 삭제. It follows `ItemDetailState.delete` while open: LOADING_IMPACT shows a loading line
 * and 삭제 waits; DELETING keeps the dialog with progress on 삭제 (closed by the screen when the delete ends).
 */
internal fun deleteSpec(presenter: ItemDetailPresenter, t: EditDialogTexts, onConfirmed: () -> Unit = {}): WLDialogSpec {
    val help = mutableStateOf(false)
    return WLDialogSpec(
        title = t.deleteTitle,
        bullets = emptyList(),
        cancelText = t.cancel,
        confirmText = t.delete,
        confirmKind = WLButtonKind.Danger,
        titleAction = { HelpButton(help) },
        body = { DeleteBody(presenter, help.value) },
        confirmState = {
            val state by presenter.state.collectAsState()
            when (state.delete?.phase) {
                DeletePhase.CONFIRM -> WLDialogConfirm.Ready
                DeletePhase.DELETING -> WLDialogConfirm.Loading
                DeletePhase.LOADING_IMPACT, null -> WLDialogConfirm.Disabled
            }
        },
        keepOpenOnConfirm = true,
        // ITEM-05 on its way: back and the scrim do not close the dialog; the screen closes it when the delete ends.
        dismissBlocked = { presenter.state.value.delete?.phase == DeletePhase.DELETING },
        onDismissed = presenter::dismissDelete,
        onDropped = presenter::dismissDelete,
        onConfirm = {
            onConfirmed()
            presenter.confirmDelete()
        },
    )
}

/** Opens [spec] as soon as no overlay is opening (a menu closing first queues it; an opening one is waited for). */
internal suspend fun OverlayHostState.showDialogWhenPossible(spec: WLDialogSpec) {
    while (!showDialog(spec)) snapshotFlow { isAnimating }.first { !it }
}

/** `?` 44 원(sheetField): 누르면 도움말 상자를 펼치고 접는다. */
@Composable
private fun HelpButton(help: MutableState<Boolean>) {
    val c = LocalWLColors.current
    val label = stringResource(R.string.delete_help)
    Box(
        Modifier
            .size(WishlistTokens.Space.minTouch)
            .clip(CircleShape)
            .background(c.sheetField)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button) { help.value = !help.value },
        contentAlignment = Alignment.Center,
    ) { WLIcon(WLLineIcon.Help) }
}

private val BulletStyle = WLType.body.copy(fontSize = 15.sp, lineHeight = 1.6.em)
private val HelpStyle = WLType.body.copy(fontSize = 13.sp, lineHeight = 1.6.em)

@Composable
private fun DeleteBody(presenter: ItemDetailPresenter, help: Boolean) {
    val c = LocalWLColors.current
    val state by presenter.state.collectAsState()
    val item = state.item ?: return
    val processing = DetailKinds.of(item).kind == DetailKind.PROCESSING
    val phase = state.delete?.phase
    val impact = state.delete?.impact
    Column(verticalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12)) {
        // 대상 줄: 묶음 면(sheetField, 모서리 20) 안 썸네일 44(시트색, 여백 5, 모서리 10) + 15/700 이름.
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(WishlistTokens.Radius.m)).background(c.sheetField).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WishlistTokens.Space.s12),
        ) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(c.sheet).padding(5.dp)) {
                ProductPhoto(item.product.imageUrl, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Fit, cacheKey = item.product.imageKey)
            }
            val target = when (val t = EditText.deleteTarget(item, processing)) {
                is DeleteTarget.Text -> t.text
                is DeleteTarget.Res -> t.text.resolve()
            }
            WLText(target, WLType.bodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold), Modifier.weight(1f), color = c.text, maxLines = 2)
        }
        Column(Modifier.padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (phase != DeletePhase.LOADING_IMPACT) EditText.purposeLine(impact)?.let { Bullet(it.resolve()) }
            Bullet(stringResource(R.string.delete_irreversible))
        }
        if (phase == DeletePhase.LOADING_IMPACT) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), color = c.textSecondary, strokeWidth = 2.dp)
                WLText(stringResource(R.string.delete_loading), HelpStyle, color = c.textSecondary)
            }
        } else if (help) {
            val kind = EditText.deleteHelp(impact, processing)
            val lines = EditText.helpLines(kind).map { it.resolve() }
            val emphasis = stringResource(R.string.delete_help_purpose_stays)
            val text = buildAnnotatedString {
                lines.forEachIndexed { i, line ->
                    if (i > 0) append(" ")
                    if (kind == DeleteHelp.Last && line == emphasis) withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = c.text)) { append(line) } else append(line)
                }
            }
            androidx.compose.foundation.text.BasicText(
                text,
                Modifier.fillMaxWidth().clip(RoundedCornerShape(WishlistTokens.Radius.m)).background(c.sheetField).padding(horizontal = 16.dp, vertical = 12.dp),
                style = HelpStyle.copy(color = c.textSecondary),
            )
        }
    }
}

@Composable
private fun Bullet(text: String) {
    val c = LocalWLColors.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WLText("•", BulletStyle, color = c.text)
        WLText(text, BulletStyle, Modifier.weight(1f), color = c.text)
    }
}
