package app.wishlist.android.feature.edit

import app.wishlist.android.R
import app.wishlist.android.feature.home.ResText
import app.wishlist.android.testing.StringsXml
import app.wishlist.android.testing.TestItems
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.domain.DraftField
import app.wishlist.shared.model.DeletionImpact
import app.wishlist.shared.model.ItemAction
import app.wishlist.shared.model.ProductSnapshot
import app.wishlist.shared.model.PurposeImpact
import app.wishlist.shared.presentation.DetailNoticeKind
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** C8 edit wording keys and small UI rules (no Android Resources on the JVM: ko values come from the XML). */
class EditTextTest {
    private val ko = StringsXml.load("src/main/res/values/edit_strings.xml")
    private val base = TestItems.item("a")

    /** The `R.string` name of [id] (read the ko value with it). */
    private fun resName(id: Int): String = R.string::class.java.fields.first { it.getInt(null) == id }.name

    @Test fun theMenuFollowsTheAllowedActions() {
        assertEquals(listOf(MenuAction.EDIT, MenuAction.DELETE),
            EditText.menuActions(base.copy(allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE)), processing = false))
        assertEquals(listOf(MenuAction.EDIT, MenuAction.DELETE),
            EditText.menuActions(base.copy(allowedActions = setOf(ItemAction.MANUAL_COMPLETE, ItemAction.DELETE)), processing = false))
        // FProductProcessing: 삭제 only, even when a stale action set still says EDIT.
        assertEquals(listOf(MenuAction.DELETE),
            EditText.menuActions(base.copy(allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE)), processing = true))
        assertEquals(emptyList<MenuAction>(), EditText.menuActions(base.copy(allowedActions = emptySet()), processing = false))
    }

    @Test fun noticesMapToTheirLines() {
        assertEquals(ResText(R.string.edit_notice_changed_elsewhere), EditText.notice(DetailNoticeKind.CHANGED_ELSEWHERE, null, editing = true))
        assertEquals("다른 곳에서 바뀐 내용을 불러왔어요. 확인한 뒤 다시 저장해 주세요", ko.format("edit_notice_changed_elsewhere"))
        assertEquals(ResText(R.string.edit_notice_photo_failed), EditText.notice(DetailNoticeKind.PHOTO_FAILED, null, editing = true))
        assertEquals(ResText(R.string.edit_notice_reanalyze_failed), EditText.notice(DetailNoticeKind.REANALYZE_FAILED, null, editing = false))
        assertEquals(ResText(R.string.edit_notice_delete_failed), EditText.notice(DetailNoticeKind.ACTION_FAILED, null, editing = false, deleteConfirmed = true))
    }

    @Test fun aSaveFailureSaysWhyWhenItCan() {
        val offline = ClientError(ErrorKind.NETWORK)
        val state = ClientError(ErrorKind.CONFLICT, "WISHLIST_ITEM_STATE_CONFLICT")
        assertEquals(ResText(R.string.edit_notice_save_offline), EditText.notice(DetailNoticeKind.SAVE_FAILED, offline, editing = true))
        assertEquals(ResText(R.string.edit_notice_save_failed), EditText.notice(DetailNoticeKind.SAVE_FAILED, ClientError(ErrorKind.SERVER), editing = true))
        // The draft was dropped because the item can no longer be edited.
        assertEquals(ResText(R.string.edit_notice_not_editable), EditText.notice(DetailNoticeKind.SAVE_FAILED, state, editing = false))
        assertEquals(ResText(R.string.edit_notice_save_failed), EditText.notice(DetailNoticeKind.SAVE_FAILED, null, editing = true))
    }

    @Test fun aFailedImpactReadIsNotAFailedDelete() {
        val offline = ClientError(ErrorKind.NETWORK)
        // ACTION_FAILED before the user confirmed: the ITEM-03 impact read failed, nothing was deleted.
        assertEquals(ResText(R.string.edit_notice_delete_impact_failed),
            EditText.notice(DetailNoticeKind.ACTION_FAILED, offline, editing = false, deleteConfirmed = false))
        assertEquals(ResText(R.string.edit_notice_delete_failed),
            EditText.notice(DetailNoticeKind.ACTION_FAILED, offline, editing = false, deleteConfirmed = true))
        assertEquals("삭제 정보를 불러오지 못했어요", ko.format("edit_notice_delete_impact_failed"))
    }

    @Test fun theReanalyzeLimitCarriesItsWait() {
        assertEquals(ResText(R.string.edit_notice_reanalyze_limited, 30L),
            EditText.notice(DetailNoticeKind.REANALYZE_LIMITED, ClientError(ErrorKind.RATE_LIMITED, retryAfterSeconds = 30), editing = false))
        assertEquals(ResText(R.string.edit_notice_reanalyze_limited_soon),
            EditText.notice(DetailNoticeKind.REANALYZE_LIMITED, ClientError(ErrorKind.RATE_LIMITED), editing = false))
        assertEquals("30초 뒤에 다시 분석할 수 있어요", ko.format("edit_notice_reanalyze_limited", 30))
    }

    @Test fun everyFieldHasAnErrorLine() {
        DraftField.entries.forEach { ko.format(resName(EditText.fieldError(it))) }
        assertEquals(R.string.edit_error_name, EditText.fieldError(DraftField.NAME))
        assertEquals(R.string.edit_error_category, EditText.fieldError(DraftField.CATEGORY))
    }

    @Test fun anEmptyNameAsksForOneInsteadOfQuotingTheLimit() {
        assertEquals(R.string.edit_error_name_empty, EditText.fieldError(DraftField.NAME, name = " "))
        assertEquals(R.string.edit_error_name, EditText.fieldError(DraftField.NAME, name = "줄\n바꿈"))
        assertEquals(R.string.edit_error_category, EditText.fieldError(DraftField.CATEGORY, name = ""))
        assertEquals("제품명을 입력해 주세요", ko.format("edit_error_name_empty"))
    }

    @Test fun deleteHelpFollowsTheImpact() {
        val purpose = PurposeImpact("p", "출퇴근 헤드폰", candidateCount = 5, remainingCount = 4)
        assertEquals(DeleteHelp.Remaining(4), EditText.deleteHelp(DeletionImpact(purpose), processing = false))
        assertEquals(DeleteHelp.Last, EditText.deleteHelp(DeletionImpact(purpose.copy(candidateCount = 1, remainingCount = 0)), processing = false))
        assertEquals(DeleteHelp.NoPurpose, EditText.deleteHelp(DeletionImpact(null), processing = false))
        assertEquals(DeleteHelp.NoPurpose, EditText.deleteHelp(null, processing = false))
        assertEquals(DeleteHelp.Processing, EditText.deleteHelp(null, processing = true))
        assertEquals(DeleteHelp.Remaining(4), EditText.deleteHelp(DeletionImpact(purpose), processing = true))
        assertEquals(
            "삭제 뒤 이 목적에는 후보 4개가 남아요. 마지막 후보를 지워도 목적은 남아요. 이미 아카이브한 기록은 바뀌지 않아요.",
            EditText.helpLines(DeleteHelp.Remaining(4)).joinToString(" ") { ko.format(resName(it.res), *it.args.toTypedArray()) },
        )
        assertEquals(
            "이 상품이 이 목적의 마지막 후보예요. 마지막 후보를 지워도 목적은 남아요. 이미 아카이브한 기록은 바뀌지 않아요.",
            EditText.helpLines(DeleteHelp.Last).joinToString(" ") { ko.format(resName(it.res)) },
        )
        assertEquals("목적에 연결되지 않은 상품이라 다른 곳은 바뀌지 않아요.", ko.format(resName(EditText.helpLines(DeleteHelp.NoPurpose).single().res)))
    }

    @Test fun thePurposeLineOnlyWithAPurpose() {
        val purpose = PurposeImpact("p", "출퇴근 헤드폰", 5, 4)
        assertEquals(ResText(R.string.delete_purpose_line, "출퇴근 헤드폰"), EditText.purposeLine(DeletionImpact(purpose)))
        assertEquals("‘출퇴근 헤드폰’ 후보에서 빠져요", ko.format("delete_purpose_line", "출퇴근 헤드폰"))
        assertNull(EditText.purposeLine(DeletionImpact(null)))
        assertNull(EditText.purposeLine(null))
    }

    @Test fun theDeleteTargetNamesTheItem() {
        val named = base.copy(product = ProductSnapshot(name = "WH-1000XM6", brand = "소니"), sourceUrl = "https://www.coupang.com/x")
        assertEquals(DeleteTarget.Text("소니 WH-1000XM6"), EditText.deleteTarget(named, processing = false))
        assertEquals(DeleteTarget.Text("WH-1000XM6"), EditText.deleteTarget(named.copy(product = ProductSnapshot(name = "WH-1000XM6", brand = " ")), processing = false))
        // A name that already starts with the brand (most extracted names) is not prefixed twice.
        assertEquals(DeleteTarget.Text("소니 WH-1000XM6"), EditText.deleteTarget(named.copy(product = ProductSnapshot(name = "소니 WH-1000XM6", brand = "소니")), processing = false))
        val unnamed = named.copy(product = ProductSnapshot())
        assertEquals(DeleteTarget.Res(ResText(R.string.delete_target_unnamed, "coupang.com")), EditText.deleteTarget(unnamed, processing = false))
        assertEquals(DeleteTarget.Res(ResText(R.string.delete_target_processing, "coupang.com")), EditText.deleteTarget(unnamed, processing = true))
        assertEquals("분석 중 · 29cm.co.kr", ko.format("delete_target_processing", "29cm.co.kr"))
    }

    @Test fun localTextFollowsTheDraftOnlyWhereTheUserDidNotType() {
        // Untouched field: a rebase (refresh while editing) brings the newer value in.
        assertEquals("새 이름", DraftTextSync.follow(local = "옛 이름", seeded = "옛 이름", draft = "새 이름"))
        // Typed field: the draft echoing the user's text (or lagging behind it) never replaces it.
        assertNull(DraftTextSync.follow(local = "내가 친 이름", seeded = "옛 이름", draft = "내가 친"))
        assertNull(DraftTextSync.follow(local = "같음", seeded = "같음", draft = "같음"))
    }

    /**
     * PR #29 review: the 200 code point limit of the name and brand fields waits for the IME composition to end
     * (C5: the committed text is limited), like `WLInput`; a committed overflow is cut at a whole grapheme.
     */
    @Test fun theDraftTextLimitWaitsForTheComposition() {
        val full = "가".repeat(199)
        val composing = TextFieldValue(full + "한ㄱ", TextRange(201), composition = TextRange(199, 201))
        assertEquals(composing, limitDraftText(composing))

        val committed = limitDraftText(TextFieldValue(full + "한글", TextRange(201)))
        assertEquals(full + "한", committed.text)
        assertEquals(TextRange(200), committed.selection)
        val short = TextFieldValue("이름", TextRange(1))
        assertEquals(short, limitDraftText(short))
    }
}
