package app.wishlist.shared.domain

import app.wishlist.shared.model.*
import kotlin.test.*

class ItemDraftRulesTest {
    private val purposeId = "22222222-2222-4222-8222-222222222222"
    private val item = itemFixture().copy(
        product = ProductSnapshot(name = "헤드폰", brand = "소니", imageUrl = "https://img.example/a.jpg", imageSource = ValueSource.AI),
        category = ItemCategory(id = "C026", source = ValueSource.AI, name = "헤드폰"),
        purpose = ItemPurpose(purposeId, ValueSource.USER, "출근길", "CORAL", "MUSIC"),
    )
    private val incomplete = itemFixture(
        analysis = AnalysisStatus.PARTIAL, name = null, categoryId = null,
        missingReason = CategoryMissingReason.EXTRACTION_UNRESOLVED, required = RequiredAction.INFORMATION_COMPLETION,
        actions = setOf(ItemAction.EDIT, ItemAction.DELETE, ItemAction.MANUAL_COMPLETE),
    )

    @Test fun draftStartsFromTheShownValuesWithUiStyleKeys() {
        val draft = ItemDraftRules.from(item)
        assertEquals(ItemDraft("헤드폰", "소니", CategoryRef("C026", "헤드폰"), PurposeRef(purposeId, "출근길", "coral", "music"), PhotoDraft.Keep), draft)
        assertEquals(ItemDraft("", "", null, null, PhotoDraft.Keep), ItemDraftRules.from(incomplete))
        assertTrue(ItemDraftRules.changedFields(item, draft).isEmpty())
    }

    @Test fun changedFieldsCompareWithTheStoredValues() {
        val draft = ItemDraftRules.from(item)
        assertEquals(setOf(DraftField.NAME), ItemDraftRules.changedFields(item, draft.copy(name = "새 헤드폰")))
        assertEquals(setOf(DraftField.BRAND), ItemDraftRules.changedFields(item, draft.copy(brand = "")))
        assertEquals(setOf(DraftField.CATEGORY), ItemDraftRules.changedFields(item, draft.copy(category = CategoryRef("C024", "키보드"))))
        assertEquals(setOf(DraftField.PURPOSE), ItemDraftRules.changedFields(item, draft.copy(purpose = null)))
        // A category name or purpose style difference alone is not a change: only the id is sent.
        assertTrue(ItemDraftRules.changedFields(item, draft.copy(category = CategoryRef("C026", null))).isEmpty())
        val picked = PhotoDraft.Picked(1, PhotoUploadStatus.UPLOADING, null, null)
        assertEquals(setOf(DraftField.PHOTO), ItemDraftRules.changedFields(item, draft.copy(photo = picked)))
        // Removing is a change only when there is a user photo to remove.
        assertTrue(ItemDraftRules.changedFields(item, draft.copy(photo = PhotoDraft.Removed)).isEmpty())
        val userPhoto = item.copy(product = item.product.copy(imageMediaId = "m1", imageSource = ValueSource.USER))
        assertEquals(setOf(DraftField.PHOTO), ItemDraftRules.changedFields(userPhoto, ItemDraftRules.from(userPhoto).copy(photo = PhotoDraft.Removed)))
        // Spec answer 4: only an image source USER is a user photo (a media id alone is not).
        val mediaOnly = item.copy(product = item.product.copy(imageMediaId = "m1"))
        assertFalse(ItemDraftRules.hasUserPhoto(mediaOnly))
        assertTrue(ItemDraftRules.changedFields(mediaOnly, ItemDraftRules.from(mediaOnly).copy(photo = PhotoDraft.Removed)).isEmpty())
    }

    @Test fun whitespaceOnlyIsEmpty() {
        val noBrand = item.copy(product = item.product.copy(brand = null))
        assertTrue(ItemDraftRules.changedFields(noBrand, ItemDraftRules.from(noBrand).copy(brand = "  \t")).isEmpty())
        assertTrue(ItemDraftRules.changedFields(incomplete, ItemDraftRules.from(incomplete).copy(name = "   ")).isEmpty())
        // Clearing a brand with spaces is a brand clear; it is not checked as text.
        val cleared = ItemDraftRules.from(item).copy(brand = "   ")
        assertEquals(setOf(DraftField.BRAND), ItemDraftRules.changedFields(item, cleared))
        assertTrue(ItemDraftRules.invalidFields(item, cleared, completing = false).isEmpty())
        // The name can never be emptied.
        assertEquals(setOf(DraftField.NAME), ItemDraftRules.invalidFields(item, ItemDraftRules.from(item).copy(name = " "), completing = false))
    }

    @Test fun onlyChangedTextIsCheckedForLengthAndOneLine() {
        val long = "가".repeat(201)
        val longItem = item.copy(product = item.product.copy(name = "줄\n바꿈 $long"))
        // The stored long multi-line name is kept as is.
        assertTrue(ItemDraftRules.invalidFields(longItem, ItemDraftRules.from(longItem), completing = true).isEmpty())
        val draft = ItemDraftRules.from(item)
        assertTrue(ItemDraftRules.invalidFields(item, draft.copy(name = "😀".repeat(200)), completing = false).isEmpty())
        assertEquals(setOf(DraftField.NAME), ItemDraftRules.invalidFields(item, draft.copy(name = "😀".repeat(201)), completing = false))
        assertEquals(setOf(DraftField.NAME), ItemDraftRules.invalidFields(item, draft.copy(name = "두\n줄"), completing = false))
        assertEquals(setOf(DraftField.BRAND), ItemDraftRules.invalidFields(item, draft.copy(brand = "탭\t브랜드"), completing = false))
        assertEquals(setOf(DraftField.BRAND), ItemDraftRules.invalidFields(item, draft.copy(brand = "‮거꾸로"), completing = false))
        assertEquals(setOf(DraftField.NAME, DraftField.BRAND),
            ItemDraftRules.invalidFields(item, draft.copy(name = long, brand = long), completing = false))
    }

    @Test fun completionNeedsANameAndACategory() {
        val draft = ItemDraftRules.from(incomplete)
        assertEquals(setOf(DraftField.NAME, DraftField.CATEGORY), ItemDraftRules.invalidFields(incomplete, draft, completing = true))
        assertTrue(ItemDraftRules.invalidFields(incomplete, draft, completing = false).isEmpty())
        val filled = draft.copy(name = "이어폰", category = CategoryRef("C026", "헤드폰"))
        assertTrue(ItemDraftRules.invalidFields(incomplete, filled, completing = true).isEmpty())
    }

    @Test fun manualCompletionOnlyForAnIncompleteItemThatAllowsIt() {
        assertTrue(ItemDraftRules.usesManualCompletion(incomplete))
        assertFalse(ItemDraftRules.usesManualCompletion(incomplete.copy(allowedActions = setOf(ItemAction.EDIT, ItemAction.DELETE))))
        // MANUAL_COMPLETE on a READY-looking (complete) item is a plain edit.
        assertFalse(ItemDraftRules.usesManualCompletion(item.copy(allowedActions = setOf(ItemAction.EDIT, ItemAction.MANUAL_COMPLETE))))
    }

    @Test fun rebaseKeepsOnlyTheFieldsTheUserChanged() {
        val draft = ItemDraftRules.from(item).copy(name = "내 이름", photo = PhotoDraft.Picked(3, PhotoUploadStatus.READY, "m9", null))
        val latest = item.copy(
            version = 2,
            product = item.product.copy(name = "다른 곳 이름", brand = "다른 브랜드"),
            category = ItemCategory(id = "C024", source = ValueSource.USER, name = "키보드"),
            purpose = ItemPurpose(),
        )
        val rebased = ItemDraftRules.rebase(item, latest, draft)
        assertEquals(ItemDraft("내 이름", "다른 브랜드", CategoryRef("C024", "키보드"), null, draft.photo), rebased)
        assertEquals(setOf(DraftField.NAME, DraftField.PHOTO), ItemDraftRules.changedFields(latest, rebased))

        // A removal whose user photo is already gone elsewhere is nothing to do any more.
        val userPhoto = item.copy(product = item.product.copy(imageMediaId = "m1", imageSource = ValueSource.USER))
        val removal = ItemDraftRules.from(userPhoto).copy(photo = PhotoDraft.Removed)
        assertEquals(PhotoDraft.Keep, ItemDraftRules.rebase(userPhoto, item.copy(version = 2), removal).photo)
    }
}
