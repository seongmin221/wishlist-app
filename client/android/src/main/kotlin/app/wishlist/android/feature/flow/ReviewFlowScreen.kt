package app.wishlist.android.feature.flow

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import app.wishlist.android.designsystem.LocalWLColors
import app.wishlist.android.designsystem.WLText
import app.wishlist.android.designsystem.WLType
import app.wishlist.android.feature.edit.PickerSheets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import app.wishlist.android.R
import app.wishlist.android.designsystem.WLLineIcon
import app.wishlist.shared.presentation.HomeFlowPhase
import app.wishlist.shared.presentation.HomeFlowPresenter
import app.wishlist.shared.presentation.HomeFlowState

/** 보드 카드 묶음 높이(390×844 기준). 더 낮은 화면에서는 남은 높이만큼 줄고 사진이 작아진다. */
private val StackMaxHeight = 574.dp

/**
 * 분류·목적 확인(FHomeReviewFlow). 확정·보류는 버튼·밀기 모두 카드 던지기 모션(motion.md §4)을 그대로 하고, 던지기
 * 시작에 `confirm()`(오른쪽)·`defer()`(왼쪽)를 부른다(C8 spec 사용자 답변 2: 낙관 처리, 실패한 카드는 큐 맨 앞으로 돌아오고
 * 짧은 안내가 뜬다). 카드의 `변경`은 카테고리 시트·목적 시트로 카드 초안만 바꾼다(답변 1, 확정·보류 때 함께 보낸다).
 * 마지막 카드를 던진 뒤 결정이 아직 저장 중이면 "마지막 결정을 저장하고 있어요"를 보이고, 끝 요약은 `확정 n · 보류 n`이다.
 */
@Composable
internal fun ReviewFlowScreen(title: String, state: HomeFlowState, presenter: HomeFlowPresenter, sheets: PickerSheets) {
    val motion = rememberReviewStackMotion { if (it == ThrowDecision.Right) presenter.confirm() else presenter.defer() }
    val current = state.current
    ResetDragOnSwap(current, motion)
    val done = state.phase == HomeFlowPhase.DONE
    val savingLast = HomeFlowText.savingLastDecisions(state)
    FlowHeader(title, position = if (!done && current != null) HomeFlowText.position(state.position, state.total) else null)
    Box(Modifier.fillMaxSize()) {
        if (done) {
            FlowSummary(stringResource(R.string.flow_review_done), HomeFlowText.reviewSummary(state.confirmed, state.deferred), presenter::restart, appear = true)
        }
        Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = flowBottomPadding())) {
            // Bottom 20: the back cards reach 6 below the stack and turn up to 3°; they stay clear of the hint lines.
            Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 20.dp)) {
                if (savingLast && motion.leaving == null) SavingLastDecisions(Modifier.align(Alignment.Center))
                // After the last card the summary takes the place; a card still flying out is drawn over it.
                if (!done || motion.leaving != null) {
                    ReviewCardStack(
                        current = current.takeIf { !done },
                        upcoming = if (done) 0 else state.upcoming.size,
                        motion = motion,
                        modifier = Modifier.fillMaxWidth().heightIn(max = StackMaxHeight).fillMaxHeight().align(Alignment.TopCenter),
                        onChangeCategory = { sheets.openCategory(HomeFlowText.reviewCategoryId(it)) },
                        onChangePurpose = { sheets.openPurpose(HomeFlowText.reviewPurposeId(it)) },
                    )
                }
            }
            if (!done) {
                FlowHints(stringResource(R.string.flow_review_hint))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowButton(
                        stringResource(R.string.flow_review_hold), primary = false,
                        onClick = { current?.let { motion.throwCard(it, ThrowDecision.Left) } },
                        modifier = Modifier.weight(1f), leadingIcon = WLLineIcon.ArrowLeft, enabled = current != null,
                    )
                    FlowButton(
                        stringResource(R.string.flow_review_confirm), primary = true,
                        onClick = { current?.let { motion.throwCard(it, ThrowDecision.Right) } },
                        modifier = Modifier.weight(1f), trailingIcon = WLLineIcon.ArrowRight, enabled = current != null,
                    )
                }
            }
        }
    }
}

/** 마지막 카드를 던진 뒤 결정이 저장되는 동안(LOADING, 카드 없음, 넘긴 수 > 0): 진행 표시 + 14 보조색 한 줄. */
@Composable
private fun SavingLastDecisions(modifier: Modifier) {
    val c = LocalWLColors.current
    val text = stringResource(R.string.flow_saving_last)
    Column(
        modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator(Modifier.size(28.dp), color = c.textSecondary, strokeWidth = 2.5.dp)
        WLText(text, WLType.body, color = c.textSecondary, textAlign = TextAlign.Center)
    }
}

/** 보드 하단 여백 36, 내비게이션 막대가 높으면 그 위 12(상세 하단 버튼과 같은 규칙). */
@Composable
internal fun flowBottomPadding(): Dp = max(36.dp, WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 12.dp)
