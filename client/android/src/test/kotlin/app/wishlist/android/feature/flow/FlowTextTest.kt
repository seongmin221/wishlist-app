package app.wishlist.android.feature.flow

import app.wishlist.android.R
import app.wishlist.android.feature.home.ResText
import app.wishlist.android.testing.StringsXml
import app.wishlist.shared.model.AnalysisStatus
import app.wishlist.shared.model.RequiredAction
import app.wishlist.shared.model.ValueSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import app.wishlist.android.testing.TestItems
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.domain.CategoryRef
import app.wishlist.shared.domain.PurposeRef
import app.wishlist.shared.model.Change
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.ItemCategory
import app.wishlist.shared.model.ItemPurpose
import app.wishlist.shared.presentation.FlowCardDraft
import app.wishlist.shared.presentation.FlowNotice
import app.wishlist.shared.presentation.HomeFlowCard
import app.wishlist.shared.presentation.HomeFlowPhase
import app.wishlist.shared.presentation.HomeFlowState
import org.junit.Test

/** Flow wording keys (no Android Resources on the JVM: the ko values are read from the XML). */
class FlowTextTest {
    private val ko = StringsXml.load("src/main/res/values/home_flow_strings.xml")

    // C8: the C7 temporary `넘김 n` / `건너뜀 n` summaries become the saved counts (board copy, zero parts kept).
    @Test fun summaries_count_the_saved_decisions() {
        assertEquals(ResText(R.string.flow_review_summary, args = listOf(3, 0)), HomeFlowText.reviewSummary(confirmed = 3, deferred = 0))
        assertEquals("확정 3 · 보류 0", ko.format("flow_review_summary", 3, 0))
        assertEquals(ResText(R.string.flow_fill_summary, args = listOf(2, 1)), HomeFlowText.fillSummary(saved = 2, skipped = 1, reanalyzed = 0))
        assertEquals("저장 2 · 건너뜀 1", ko.format("flow_fill_summary", 2, 1))
        assertEquals(ResText(R.string.flow_fill_summary_reanalyzed, args = listOf(2, 1, 1)), HomeFlowText.fillSummary(saved = 2, skipped = 1, reanalyzed = 1))
        assertEquals("저장 2 · 건너뜀 1 · 다시 분석 1", ko.format("flow_fill_summary_reanalyzed", 2, 1, 1))
    }

    @Test fun position_reads_n_of_total() {
        assertEquals(ResText(R.string.flow_position, args = listOf(2, 5)), HomeFlowText.position(2, 5))
        assertEquals("2 / 5", ko.format("flow_position", 2, 5))
    }

    @Test fun ai_line_follows_the_category_and_purpose_sources() {
        assertEquals(R.string.flow_ai_both, HomeFlowText.aiLine(ValueSource.AI, ValueSource.AI))
        // Ruling 7: category AI without an AI purpose (unassigned, user, unknown) is one line.
        assertEquals(R.string.flow_ai_category, HomeFlowText.aiLine(ValueSource.AI, ValueSource.UNASSIGNED))
        assertEquals(R.string.flow_ai_category, HomeFlowText.aiLine(ValueSource.AI, ValueSource.USER))
        assertEquals(R.string.flow_ai_category, HomeFlowText.aiLine(ValueSource.AI, ValueSource.UNKNOWN))
        assertEquals(R.string.flow_ai_purpose, HomeFlowText.aiLine(ValueSource.UNASSIGNED, ValueSource.AI))
        assertEquals(R.string.flow_ai_purpose, HomeFlowText.aiLine(ValueSource.USER, ValueSource.AI))
        assertNull(HomeFlowText.aiLine(ValueSource.USER, ValueSource.USER))
        assertNull(HomeFlowText.aiLine(null, ValueSource.UNASSIGNED))
        assertEquals("AI가 카테고리와 목적을 연결했어요", ko.format("flow_ai_both"))
        assertEquals("AI가 카테고리를 정했어요", ko.format("flow_ai_category"))
        assertEquals("AI가 목적을 연결했어요", ko.format("flow_ai_purpose"))
    }

    @Test fun fill_reason_follows_the_required_action() {
        assertEquals(R.string.flow_fill_reason_info, HomeFlowText.fillReason(RequiredAction.INFORMATION_COMPLETION, nameMissing = true, AnalysisStatus.FAILED_TERMINAL))
        assertEquals(R.string.flow_fill_reason_name, HomeFlowText.fillReason(RequiredAction.INFORMATION_COMPLETION, nameMissing = true, AnalysisStatus.PARTIAL))
        assertEquals(R.string.flow_fill_reason_info, HomeFlowText.fillReason(RequiredAction.INFORMATION_COMPLETION, nameMissing = false, AnalysisStatus.PARTIAL))
        assertEquals(R.string.flow_fill_reason_category, HomeFlowText.fillReason(RequiredAction.CATEGORY_ASSIGNMENT, nameMissing = false, AnalysisStatus.READY))
        assertEquals(R.string.flow_fill_reason_category_deleted, HomeFlowText.fillReason(RequiredAction.CATEGORY_REASSIGNMENT, nameMissing = false, AnalysisStatus.READY))
        assertEquals("카테고리가 삭제됐어요", ko.format("flow_fill_reason_category_deleted"))
    }

    @Test fun review_card_shows_its_draft_over_the_item() {
        val item = TestItems.item("1", category = ItemCategory(id = "C026", name = "헤드폰"),
            purpose = ItemPurpose(id = "p1", name = "출퇴근 헤드폰", colorKey = "CORAL"))
        val plain = HomeFlowCard(item, "a")
        assertEquals("헤드폰", HomeFlowText.reviewCategory(plain))
        assertEquals(ReviewPurpose("출퇴근 헤드폰", "CORAL"), HomeFlowText.reviewPurpose(plain))
        assertEquals("C026", HomeFlowText.reviewCategoryId(plain))
        assertEquals("p1", HomeFlowText.reviewPurposeId(plain))
        val changed = plain.copy(draft = FlowCardDraft(
            category = Change.Set(CategoryRef("C027", "이어폰")),
            purpose = Change.Set(PurposeRef("p2", "캠핑 첫 장비", "cyan", "tent")),
        ))
        assertEquals("이어폰", HomeFlowText.reviewCategory(changed))
        assertEquals(ReviewPurpose("캠핑 첫 장비", "cyan"), HomeFlowText.reviewPurpose(changed))
        assertEquals("C027", HomeFlowText.reviewCategoryId(changed))
        assertEquals("p2", HomeFlowText.reviewPurposeId(changed))
        // 목적 연결 해제 on the card: 목적 미지정 until the decision sends it.
        val cleared = plain.copy(draft = FlowCardDraft(purpose = Change.Clear))
        assertNull(HomeFlowText.reviewPurpose(cleared))
        assertNull(HomeFlowText.reviewPurposeId(cleared))
        assertNull(HomeFlowText.reviewPurpose(HomeFlowCard(TestItems.item("2"), null)))
    }

    @Test fun the_ai_line_drops_what_the_card_draft_changed() {
        val item = TestItems.item("1", category = ItemCategory(id = "C026", source = ValueSource.AI, name = "헤드폰"),
            purpose = ItemPurpose(id = "p1", source = ValueSource.AI, name = "출퇴근 헤드폰"))
        val plain = HomeFlowCard(item, null)
        assertEquals(R.string.flow_ai_both, HomeFlowText.aiLine(plain))
        assertEquals(R.string.flow_ai_purpose, HomeFlowText.aiLine(plain.copy(draft = FlowCardDraft(category = Change.Set(CategoryRef("C027", "이어폰"))))))
        assertEquals(R.string.flow_ai_category, HomeFlowText.aiLine(plain.copy(draft = FlowCardDraft(purpose = Change.Clear))))
        assertNull(HomeFlowText.aiLine(plain.copy(draft = FlowCardDraft(Change.Set(CategoryRef("C027", null)), Change.Clear))))
    }

    @Test fun the_last_throw_waits_as_saving_not_as_a_first_load() {
        assertTrue(HomeFlowText.savingLastDecisions(HomeFlowState(phase = HomeFlowPhase.LOADING, current = null, passed = 3)))
        assertFalse(HomeFlowText.savingLastDecisions(HomeFlowState(phase = HomeFlowPhase.LOADING, current = null, passed = 0)))
        assertFalse(HomeFlowText.savingLastDecisions(HomeFlowState(phase = HomeFlowPhase.DONE, passed = 3)))
        assertEquals("마지막 결정을 저장하고 있어요", ko.format("flow_saving_last"))
    }

    @Test fun notices_follow_the_flow() {
        assertEquals(ResText(R.string.flow_notice_returned), HomeFlowText.notice(FlowNotice.SAVE_FAILED, null, review = true))
        assertEquals(ResText(R.string.edit_notice_save_failed), HomeFlowText.notice(FlowNotice.SAVE_FAILED, ClientError(ErrorKind.SERVER), review = false))
        assertEquals(ResText(R.string.edit_notice_save_offline), HomeFlowText.notice(FlowNotice.SAVE_FAILED, ClientError(ErrorKind.NETWORK), review = false))
        assertEquals(ResText(R.string.flow_notice_changed), HomeFlowText.notice(FlowNotice.CHANGED_ELSEWHERE, null, review = true))
        assertEquals(ResText(R.string.edit_notice_changed_elsewhere), HomeFlowText.notice(FlowNotice.CHANGED_ELSEWHERE, null, review = false))
        assertEquals(ResText(R.string.edit_notice_photo_failed), HomeFlowText.notice(FlowNotice.PHOTO_FAILED, null, review = false))
        assertEquals(ResText(R.string.edit_notice_reanalyze_limited, 20L),
            HomeFlowText.notice(FlowNotice.REANALYZE_LIMITED, ClientError(ErrorKind.RATE_LIMITED, retryAfterSeconds = 20), review = false))
        assertEquals(ResText(R.string.flow_notice_reanalyze_failed), HomeFlowText.notice(FlowNotice.REANALYZE_FAILED, null, review = false))
        assertEquals("저장하지 못해 이 상품을 다시 보여 드려요", ko.format("flow_notice_returned"))
    }

    /** Final review M3: one C8 copy table for both platforms (iOS `FlowSaveTests.testC8CopyTable` checks the same lines). */
    @Test fun the_c8_copy_table_matches_ios() {
        val edit = StringsXml.load("src/main/res/values/edit_strings.xml")
        val flow = ko
        val notice = { kind: FlowNotice, error: ClientError?, review: Boolean ->
            val text = HomeFlowText.notice(kind, error, review)
            val name = R.string::class.java.fields.first { it.getInt(null) == text.res }.name
            val file = if (name.startsWith("flow_")) flow else edit
            file.format(name, *(listOfNotNull(text.arg) + text.args).toTypedArray())
        }
        assertEquals("저장하지 못해 이 상품을 다시 보여 드려요", notice(FlowNotice.SAVE_FAILED, null, true))
        assertEquals("저장하지 못했어요. 다시 시도해 주세요", notice(FlowNotice.SAVE_FAILED, ClientError(ErrorKind.SERVER), false))
        assertEquals("연결이 불안정해 저장하지 못했어요. 다시 저장해 주세요", notice(FlowNotice.SAVE_FAILED, ClientError(ErrorKind.NETWORK), false))
        assertEquals("잠시 뒤에 다시 분석할 수 있어요", notice(FlowNotice.REANALYZE_LIMITED, ClientError(ErrorKind.RATE_LIMITED), false))
        assertEquals("20초 뒤에 다시 분석할 수 있어요",
            notice(FlowNotice.REANALYZE_LIMITED, ClientError(ErrorKind.RATE_LIMITED, retryAfterSeconds = 20), false))
        assertEquals("다시 분석을 시작하지 못했어요", notice(FlowNotice.REANALYZE_FAILED, null, false))
        assertEquals("사진을 올리지 못했어요", notice(FlowNotice.PHOTO_FAILED, null, false))
        // Detail lines of the same meaning, and the platform's own lines.
        assertEquals("다시 분석을 시작하지 못했어요", edit.format("edit_notice_reanalyze_failed"))
        assertEquals("지우지 못했어요", edit.format("edit_notice_delete_failed"))
        assertEquals("이 사진을 열 수 없어요", edit.format("edit_notice_photo_unreadable"))
        assertEquals("사진을 올리는 중", edit.format("edit_photo_uploading"))
    }

    @Test fun reanalyze_only_when_the_server_allows_it() {
        val item = TestItems.item("1", requiredAction = RequiredAction.INFORMATION_COMPLETION)
        assertFalse(HomeFlowText.canReanalyze(HomeFlowCard(item.copy(allowedActions = setOf(ItemAction.EDIT)), null)))
        assertTrue(HomeFlowText.canReanalyze(HomeFlowCard(item.copy(allowedActions = setOf(ItemAction.REANALYZE)), null)))
        assertFalse(HomeFlowText.canReanalyze(null))
    }
}
