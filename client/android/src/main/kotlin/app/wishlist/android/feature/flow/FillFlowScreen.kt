package app.wishlist.android.feature.flow

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wishlist.android.R
import app.wishlist.android.designsystem.DISABLED_ALPHA
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.LocalWLDark
import app.wishlist.android.designsystem.WLIcon
import app.wishlist.android.designsystem.WLIconTile
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.designsystem.WishlistTokens
import app.wishlist.android.feature.detail.ProductPhoto
import app.wishlist.android.feature.edit.EditText
import app.wishlist.android.feature.edit.FieldErrorLine
import app.wishlist.android.feature.edit.PhotoPick
import app.wishlist.android.feature.edit.PhotoSlotShow
import app.wishlist.android.feature.edit.PhotoUploadShow
import app.wishlist.android.feature.edit.PreviewImage
import app.wishlist.android.feature.edit.limitDraftText
import app.wishlist.android.feature.edit.photoOnItsWay
import app.wishlist.android.feature.edit.photoSlotShow
import app.wishlist.android.feature.edit.photoUploadShow
import app.wishlist.android.feature.edit.rememberDraftText
import app.wishlist.android.feature.home.HomeRowText
import app.wishlist.android.feature.web.WebViewRoute
import app.wishlist.android.navigation.LocalWLNavigator
import app.wishlist.shared.domain.DisplayFormat
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.domain.ItemDraft
import app.wishlist.shared.domain.PhotoDraft
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.presentation.HomeFlowPhase
import app.wishlist.shared.presentation.HomeFlowPresenter
import app.wishlist.shared.presentation.HomeFlowState
import kotlinx.coroutines.delay

/** 보완 넘김: 내용만 320 `standard`로 현재 0 → -W, 다음 +W → 0(motion.md §5). */
private const val FILL_SLIDE_MILLIS = 320

/** What the sliding area shows: a card, the summary, or nothing yet (first read). */
private sealed interface FillPage {
    data class Item(val item: WishlistItem) : FillPage
    data object Summary : FillPage
    data object Empty : FillPage
}

/**
 * 정보 보완(FHomeFillFlow). 사진·제품명·카테고리를 바로 입력하고(`pickFillPhoto`·`setFillName`·`setFillCategory`, 카테고리는
 * C5 시트), `저장하고 다음`은 `saveFill()`이다: 결과를 기다리는 동안 버튼에 진행 표시, 입력은 잠기고, 성공하면 다음 상품이
 * 오른쪽에서 들어온다(motion.md §5). 입력 오류는 칸 아래에 남고 카드는 그대로다. `다시 분석하기`는 서버가 REANALYZE를
 * 허용할 때만 보인다. `건너뛰기`는 `skip()`이다. 머리(닫기·`n / 전체`)와 아래 버튼은 움직이지 않는다.
 * [reseedKey]: a CHANGED_ELSEWHERE notice moved the draft onto the latest item, so the name field takes it.
 */
@Composable
internal fun FillFlowScreen(
    title: String,
    state: HomeFlowState,
    presenter: HomeFlowPresenter,
    owner: HomeFlowOwner,
    sheets: FlowSheets,
    reseedKey: Int,
) {
    val done = state.phase == HomeFlowPhase.DONE
    val current = state.current
    FlowHeader(title, position = if (!done && current != null) HomeFlowText.position(state.position, state.total) else null)
    val page: FillPage = when {
        done -> FillPage.Summary
        current != null -> FillPage.Item(current.item)
        else -> FillPage.Empty
    }
    var locked by remember { mutableStateOf(false) }
    var skips by remember { mutableIntStateOf(0) }
    // Unlocks 320 ms after the skip, restarted when the slide actually begins (the page changed); a skip the
    // Presenter ignored (no page change) still unlocks after 320 ms.
    LaunchedEffect(page, skips) {
        if (!locked) return@LaunchedEffect
        delay(FILL_SLIDE_MILLIS.toLong())
        locked = false
    }
    // Any change of the card in front (saved, reanalyzed, skipped) slides: the buttons stay locked for the 320 so a
    // tap cannot reach a card not yet seen (PR #29 review, like iOS). A screen composed again (rotation) does not lock.
    var shownCardId by remember { mutableStateOf(current?.item?.id) }
    LaunchedEffect(current?.item?.id) {
        val before = shownCardId
        val now = current?.item?.id
        shownCardId = now
        if (before == null || now == null || before == now) return@LaunchedEffect
        locked = true
        delay(FILL_SLIDE_MILLIS.toLong())
        locked = false
    }
    val busy = state.saving || state.reanalyzing
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val hideKeyboard = {
        keyboard?.hide()
        focus.clearFocus(force = true)
    }

    // Photo: Photo Picker (images) → re-encode off the main thread → pickFillPhoto. The preview goes with its card
    // or once the draft no longer shows a pick (revert, saved) — never while it is still encoding.
    val context = LocalContext.current
    val pick by owner.photoPick.collectAsState()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) owner.pickPhoto(context.contentResolver, uri, (state.fill?.photo as? PhotoDraft.Picked)?.token)
    }
    val pickImage = { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    // The encode is part of the upload (review 5b I1): `저장하고 다음` and the photo controls wait until the draft shows the pick.
    val fillToken = (state.fill?.photo as? PhotoDraft.Picked)?.token
    // A sent pick the Presenter did not take (다시 분석 started, or a save ended without it) ends with a notice (final review I-1).
    LaunchedEffect(fillToken, pick.waiting, pick.encoding, state.saving, state.reanalyzing) {
        owner.observeDraftPhoto(fillToken, state.saving, state.reanalyzing)
    }
    // The card memory lives in the owner: a rotation composes this screen again without leaving the card (PR #29 review P1).
    LaunchedEffect(current?.item?.id, state.fill?.photo) {
        owner.observeCard(current?.item?.id, state.fill?.photo)
    }

    // The card sliding out keeps its own draft, errors and preview (review 5b M-b): the state already belongs to the next card.
    val kept = remember { KeptFill() }
    kept.update(current?.item?.id, state.fill, state.fieldErrors, pick)
    Column(Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = page,
            modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
            transitionSpec = {
                val spec = tween<androidx.compose.ui.unit.IntOffset>(FILL_SLIDE_MILLIS, easing = WishlistTokens.Curve.standard)
                slideInHorizontally(spec) { it } togetherWith slideOutHorizontally(spec) { -it }
            },
            contentKey = { (it as? FillPage.Item)?.item?.id ?: it::class.simpleName },
            label = "fill",
        ) { shown ->
            when (shown) {
                // The card sliding out keeps showing its own item; only the current card carries the draft.
                is FillPage.Item -> {
                    val live = shown.item.id == state.current?.item?.id
                    val last = if (live) null else kept.of(shown.item.id)
                    FillContent(
                        item = shown.item,
                        draft = if (live) state.fill else last?.draft,
                        errors = if (live) state.fieldErrors else last?.errors.orEmpty(),
                        enabled = live && !busy,
                        reanalyzing = live && state.reanalyzing,
                        canReanalyze = live && HomeFlowText.canReanalyze(state.current),
                        // 다시 분석하기 waits while a picked photo is on its way (final review I-1).
                        reanalyzeWaits = live && photoOnItsWay(state.fill?.photo, pick.waiting),
                        pick = if (live) pick else last?.pick ?: PhotoPick(),
                        reseedKey = reseedKey,
                        onPickPhoto = pickImage,
                        onRetryPhoto = presenter::retryFillPhoto,
                        onRevertPhoto = presenter::revertFillPhoto,
                        onName = presenter::setFillName,
                        onCategory = { sheets.openCategory(shown.item.id, state.fill?.category?.id) },
                        onReanalyze = {
                            if (!locked) {
                                hideKeyboard()
                                presenter.reanalyze()
                            }
                        },
                    )
                }
                FillPage.Summary -> FlowSummary(
                    stringResource(R.string.flow_fill_done),
                    HomeFlowText.fillSummary(state.saved, state.skipped, state.reanalyzed),
                    presenter::restart, appear = false,
                )
                FillPage.Empty -> Box(Modifier.fillMaxSize())
            }
        }
        if (!done) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = flowBottomPadding()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowButton(
                    stringResource(R.string.flow_fill_skip), primary = false,
                    onClick = {
                        if (!locked && state.phase == HomeFlowPhase.ACTIVE) {
                            locked = true
                            skips++
                            hideKeyboard()
                            presenter.skip()
                        }
                    },
                    modifier = Modifier.weight(1f), enabled = current != null && !busy,
                )
                FlowButton(
                    stringResource(R.string.flow_fill_save_next), primary = true,
                    onClick = {
                        if (!locked && state.phase == HomeFlowPhase.ACTIVE) {
                            hideKeyboard()
                            presenter.saveFill()
                        }
                    },
                    modifier = Modifier.weight(2f), enabled = current != null && !state.reanalyzing, loading = state.saving || pick.waiting,
                )
            }
        }
    }
}

/** What the fill card last showed: its draft, errors and the platform pick. */
private data class FillShown(val draft: ItemDraft?, val errors: Set<DraftField>, val pick: PhotoPick)

/**
 * The current card's last shown inputs and the previous card's, kept outside snapshot state (written while composing,
 * read by the outgoing page of the same pass): the card sliding out keeps what the user saw on it.
 */
private class KeptFill {
    private var currentId: String? = null
    private var current: FillShown? = null
    private var previousId: String? = null
    private var previous: FillShown? = null

    fun update(id: String?, draft: ItemDraft?, errors: Set<DraftField>, pick: PhotoPick) {
        if (id == null) return
        if (id != currentId) {
            previousId = currentId
            previous = current
            currentId = id
        }
        current = FillShown(draft, errors, pick)
    }

    fun of(id: String): FillShown? = when (id) {
        currentId -> current
        previousId -> previous
        else -> null
    }
}

/**
 * 한 상품의 보완 내용(보드 순서). 새 상품은 맨 위부터 보인다(내용마다 새 스크롤 상태). [draft]가 없으면(날아가는 카드)
 * 상품 값만 보인다. 입력은 [enabled]일 때만 받는다(저장·다시 분석 중에는 잠긴다).
 */
@Composable
private fun FillContent(
    item: WishlistItem,
    draft: ItemDraft?,
    errors: Set<DraftField>,
    enabled: Boolean,
    reanalyzing: Boolean,
    canReanalyze: Boolean,
    reanalyzeWaits: Boolean,
    pick: PhotoPick,
    reseedKey: Int,
    onPickPhoto: () -> Unit,
    onRetryPhoto: () -> Unit,
    onRevertPhoto: () -> Unit,
    onName: (String) -> Unit,
    onCategory: () -> Unit,
    onReanalyze: () -> Unit,
) {
    val c = LocalWLColors.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        ReasonCard(item)
        if (canReanalyze) {
            FlowButton(stringResource(R.string.flow_fill_reanalyze), primary = false, onClick = onReanalyze, modifier = Modifier.fillMaxWidth(),
                leadingIcon = WLLineIcon.Reload, enabled = enabled && !reanalyzeWaits, loading = reanalyzing, height = 52.dp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f).height(1.dp).background(c.line))
                WLText(stringResource(R.string.flow_fill_or_manual), FieldLabel, color = c.textSecondary)
                Box(Modifier.weight(1f).height(1.dp).background(c.line))
            }
        }
        FillField(stringResource(R.string.flow_fill_image_label)) {
            FillPhoto(item, draft?.photo, pick, enabled, onPickPhoto, onRetryPhoto, onRevertPhoto)
            if (DraftField.PHOTO in errors) FieldErrorLine(stringResource(EditText.fieldError(DraftField.PHOTO)))
        }
        FillField(stringResource(R.string.flow_fill_name_label)) {
            if (draft != null) {
                var name by rememberDraftText(draft.name, item.id, reseedKey)
                NameField(name, enabled) { name = limitDraftText(it); onName(name.text) }
            } else {
                val name = item.product.name?.takeIf { it.isNotBlank() }
                FieldBox(enabled = false) {
                    WLText(name ?: stringResource(R.string.flow_fill_name_placeholder), FieldValue,
                        color = if (name != null) c.text else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (DraftField.NAME in errors) FieldErrorLine(stringResource(EditText.fieldError(DraftField.NAME, draft?.name)))
        }
        FillField(stringResource(R.string.flow_fill_category_label)) {
            val category = (if (draft != null) draft.category?.name else item.category.name)?.takeIf { it.isNotBlank() }
            FieldBox(endPadding = 14.dp, enabled = enabled, onClick = onCategory) {
                WLText(category ?: stringResource(R.string.flow_fill_category_choose), FieldValue, Modifier.weight(1f),
                    color = if (category != null) c.text else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                WLIcon(WLLineIcon.ChevronRight, size = 18.dp)
            }
            if (DraftField.CATEGORY in errors) FieldErrorLine(stringResource(EditText.fieldError(DraftField.CATEGORY)))
        }
    }
}

private val FieldLabel = WLType.body.copy(fontSize = 13.sp)
private val FieldValue = WLType.body.copy(fontSize = 16.sp)

/**
 * 대표 이미지 칸: 고른 사진은 기기 미리보기 120 + 오른쪽 상태(올리는 중 · 실패 `되돌리기`/`다시 시도` · `사진 변경`), 상품 사진은
 * 120 정사각(누르면 다시 고르기), 없으면 점선 120 `사진 보관함에서 추가`.
 */
@Composable
private fun FillPhoto(
    item: WishlistItem,
    photo: PhotoDraft?,
    pick: PhotoPick,
    enabled: Boolean,
    onPick: () -> Unit,
    onRetry: () -> Unit,
    onRevert: () -> Unit,
) {
    val c = LocalWLColors.current
    val shape = RoundedCornerShape(WishlistTokens.Radius.m)
    val url = item.product.imageUrl
    when {
        photoSlotShow(photo, pick.waiting, pick.preview != null) == PhotoSlotShow.Preview -> Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(120.dp).clip(shape).background(c.card)) { PreviewImage(pick.preview, Modifier.fillMaxSize()) }
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (photoUploadShow(photo, pick.waiting)) {
                    PhotoUploadShow.Uploading -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), color = c.text, strokeWidth = 2.dp)
                        WLText(stringResource(R.string.edit_photo_uploading), WLType.body, color = c.textSecondary)
                    }
                    PhotoUploadShow.Failed -> {
                        WLText(stringResource(R.string.edit_photo_failed), WLType.bodyStrong)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FlowButton(stringResource(R.string.edit_photo_revert), primary = false, onClick = onRevert, enabled = enabled, height = 40.dp, horizontalPadding = 14.dp)
                            FlowButton(stringResource(R.string.edit_photo_retry), primary = true, onClick = onRetry, enabled = enabled, height = 40.dp, horizontalPadding = 14.dp)
                        }
                    }
                    PhotoUploadShow.None -> FlowButton(stringResource(R.string.flow_fill_photo_change), primary = false, onClick = onPick,
                        enabled = enabled, height = 40.dp, horizontalPadding = 14.dp)
                }
            }
        }
        url != null -> ProductPhoto(
            url,
            Modifier.size(120.dp).clip(shape).unavailable(!enabled).clickable(enabled = enabled, role = Role.Button, onClickLabel = stringResource(R.string.flow_fill_photo_change), onClick = onPick),
            cacheKey = item.product.imageKey,
        )
        else -> Column(
            Modifier
                .fillMaxWidth()
                .height(120.dp)
                .unavailable(!enabled)
                .clip(shape)
                .dashedBorder(c.underline, WishlistTokens.Radius.m.value)
                .clickable(enabled = enabled, role = Role.Button, onClick = onPick),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        ) {
            WLIcon(WLLineIcon.Image, size = 24.dp, color = c.textSecondary)
            WLText(stringResource(R.string.flow_fill_image_add), WLType.body, color = c.textSecondary)
        }
    }
}

/** 제품명 입력(높이 56, 모서리 20, 카드색, 왼쪽 18, 16): 한 줄, 최대 200, 안내 "예: 소니 WH-1000XM6". */
@Composable
private fun NameField(value: TextFieldValue, enabled: Boolean, onValueChange: (TextFieldValue) -> Unit) {
    val c = LocalWLColors.current
    val label = stringResource(R.string.flow_fill_name_label)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = FieldValue.copy(color = c.text),
        cursorBrush = SolidColor(c.text),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .alpha(if (enabled) 1f else DISABLED_ALPHA)
                    .clip(RoundedCornerShape(WishlistTokens.Radius.m))
                    .background(c.card)
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.text.isEmpty()) WLText(stringResource(R.string.flow_fill_name_placeholder), FieldValue, color = c.textSecondary, maxLines = 1)
                inner()
            }
        },
    )
}

/** 보완 이유 카드: 실패 상태색 44 타일(연필) · 이유 15/700 · host 12/500 · `원본`(앱 안 웹뷰, http/https가 아니면 흐림). */
@Composable
private fun ReasonCard(item: WishlistItem) {
    val c = LocalWLColors.current
    val nav = LocalWLNavigator.current
    val dark = LocalWLDark.current
    val route = remember(item.sourceUrl) { WebViewRoute.of(item.sourceUrl) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(WishlistTokens.Radius.l)).background(c.card).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WLIconTile(color = if (dark) WishlistTokens.Status.Dark.failedSurface else WishlistTokens.Status.Light.failedSurface) {
            WLIcon(WLLineIcon.Pen, color = if (dark) WishlistTokens.Status.Dark.failedIcon else WishlistTokens.Status.Light.failedIcon)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val reason = HomeFlowText.fillReason(item.requiredAction, item.product.name.isNullOrBlank(), item.analysis.status)
            WLText(stringResource(reason), WLType.bodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold))
            WLText(DisplayFormat.host(item.sourceUrl), WLType.label, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(
            Modifier
                .heightIn(min = WishlistTokens.Space.minTouch)
                .clip(RoundedCornerShape(WishlistTokens.Radius.xs))
                .unavailable(route == null)
                .clickable(enabled = route != null, role = Role.Button, onClickLabel = stringResource(HomeRowText.openOriginal)) {
                    route?.let { nav.push(it, "home/flow/${item.id}/original") }
                }
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WLText(stringResource(R.string.home_original), WLType.body, maxLines = 1)
            WLIcon(WLLineIcon.External, size = 16.dp)
        }
    }
}

/** 이름 13 보조색 + 8 + 칸. */
@Composable
private fun FillField(label: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WLText(label, FieldLabel, color = LocalWLColors.current.textSecondary)
        content()
    }
}

/** 입력칸(높이 56, 모서리 20, 카드색, 왼쪽 18). [onClick]이 있으면 누를 수 있고, [enabled]가 아니면 흐리다. */
@Composable
private fun FieldBox(
    endPadding: androidx.compose.ui.unit.Dp = 18.dp,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .unavailable(!enabled)
            .clip(RoundedCornerShape(WishlistTokens.Radius.m))
            .background(LocalWLColors.current.card)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 18.dp, end = endPadding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** 1.5 점선 테두리(보드 `1.5px dashed`, 4·3 간격). */
private fun Modifier.dashedBorder(color: androidx.compose.ui.graphics.Color, radiusDp: Float): Modifier = drawBehind {
    val stroke = 1.5.dp.toPx()
    drawRoundRect(
        color, topLeft = Offset(stroke / 2, stroke / 2), size = Size(size.width - stroke, size.height - stroke),
        cornerRadius = CornerRadius(radiusDp * density),
        style = Stroke(stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
    )
}
