package app.wishlist.android.feature.edit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import app.wishlist.android.R
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLUnderlineField
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.designsystem.codePointLimitEnd
import app.wishlist.android.feature.detail.DetailStyles
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.domain.ItemDraftRules

/**
 * One edit text field's local text (it leads while typing; the presenter's draft follows). [seed] says the
 * text the field took from the draft last: a newer draft value replaces the text only while the user has
 * not typed ([DraftTextSync]); [reseedKey] changing (a 409 brought the latest item) takes the draft as is.
 */
@Composable
internal fun rememberDraftText(draftValue: String, editKey: Any, reseedKey: Any): MutableState<TextFieldValue> {
    // The field value keeps the IME composition, so the limit can wait for it to end (PR #29 review).
    val text = remember(editKey) { mutableStateOf(seededValue(draftValue)) }
    val seeded = remember(editKey) { mutableStateOf(draftValue) }
    LaunchedEffect(editKey, reseedKey) {
        text.value = seededValue(draftValue)
        seeded.value = draftValue
    }
    LaunchedEffect(draftValue) {
        DraftTextSync.follow(text.value.text, seeded.value, draftValue)?.let {
            text.value = seededValue(it)
            seeded.value = it
        }
    }
    return text
}

/** A field value taken from the draft: the caret after the text. */
private fun seededValue(text: String) = TextFieldValue(text, TextRange(text.length))

/**
 * Keeps at most [ItemDraftRules.TEXT_LIMIT] code points (the board's max 200) of the committed text, at a whole
 * grapheme; while the IME composes nothing is cut (C5: like `WLInput`). KMP still checks the rest.
 */
internal fun limitDraftText(value: TextFieldValue): TextFieldValue {
    if (value.composition != null) return value
    val end = codePointLimitEnd(value.text, ItemDraftRules.TEXT_LIMIT)
    if (end >= value.text.length) return value
    return TextFieldValue(value.text.substring(0, end), TextRange(value.selection.start.coerceAtMost(end), value.selection.end.coerceAtMost(end)))
}

/**
 * FProductEdit 브랜드·제품명: 글자 자리는 그대로, 밑줄만 나타난다(14/700 · 22/700, 한 줄, 최대 200). 저장 중에는 잠긴다.
 * 입력 오류는 각 칸 아래.
 */
@Composable
internal fun EditTextFields(
    draft: ItemDraft,
    editKey: Any,
    reseedKey: Any,
    enabled: Boolean,
    errors: Set<DraftField>,
    onBrand: (String) -> Unit,
    onName: (String) -> Unit,
) {
    var brand by rememberDraftText(draft.brand, editKey, reseedKey)
    var name by rememberDraftText(draft.name, editKey, reseedKey)
    val brandLabel = stringResource(R.string.edit_brand)
    val nameLabel = stringResource(R.string.edit_name)
    Column {
        WLUnderlineField(
            brand,
            onValueChange = { brand = limitDraftText(it); onBrand(brand.text) },
            modifier = Modifier.semantics { contentDescription = brandLabel },
            style = DetailStyles.brand,
            editable = enabled,
        )
        if (DraftField.BRAND in errors) FieldErrorLine(stringResource(EditText.fieldError(DraftField.BRAND)), Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(WishlistTokens.Space.s8))
        WLUnderlineField(
            name,
            onValueChange = { name = limitDraftText(it); onName(name.text) },
            modifier = Modifier.semantics { contentDescription = nameLabel },
            style = DetailStyles.name,
            editable = enabled,
        )
        if (DraftField.NAME in errors) FieldErrorLine(stringResource(EditText.fieldError(DraftField.NAME, draft.name)), Modifier.padding(top = 6.dp))
    }
}

/** FProductEdit 정보 카드: 카테고리 → 카테고리 시트, 목적 → 목적 시트. 오류는 카드 아래. */
@Composable
internal fun EditInfoCard(
    draft: ItemDraft,
    enabled: Boolean,
    errors: Set<DraftField>,
    onCategory: () -> Unit,
    onPurpose: () -> Unit,
) {
    val c = LocalWLColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(WishlistTokens.Radius.l)).background(c.card).padding(vertical = WishlistTokens.Space.s4)) {
            EditRow(stringResource(R.string.detail_category), enabled, onCategory) {
                EditValue(draft.category?.name?.takeIf { it.isNotBlank() }, stringResource(R.string.detail_category_empty))
            }
            EditRow(stringResource(R.string.detail_purpose), enabled, onPurpose) { PurposeValue(draft.purpose) }
        }
        EditErrors(errors, listOf(DraftField.CATEGORY, DraftField.PURPOSE, DraftField.PHOTO))
    }
}

@Composable
internal fun EditErrors(errors: Set<DraftField>, fields: List<DraftField>, name: String? = null) {
    fields.filter { it in errors }.forEach { FieldErrorLine(stringResource(EditText.fieldError(it, name)), Modifier.padding(horizontal = WishlistTokens.Space.s16)) }
}
