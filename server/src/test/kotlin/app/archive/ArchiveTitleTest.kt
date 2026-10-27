package app.archive

import app.purpose.PurposeService
import app.testutil.*
import java.util.UUID
import kotlin.test.*

class ArchiveTitleTest {
    private fun expectError(code: String, block: () -> Unit): ArchiveException =
        assertFailsWith<ArchiveException> { block() }.also { assertEquals(code, it.code) }

    @Test fun `title edits are compare-and-set and never touch the purpose or other records`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "캠핑", "설명")
        val otherPurpose = insertPurpose(source, owner, "여행", null)
        seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        seedItem(source, owner, ItemSeed(purpose = otherPurpose, purposeSource = "USER"))
        val archive = source.archiveNow(owner, purpose).record
        val other = source.archiveNow(owner, otherPurpose).record
        val purposeRow = purposeState(source, purpose)
        val otherBefore = source.archiveDetail(owner, other.id)

        val renamed = source.renameArchive(owner, archive.id, 1, "작년 캠핑").record
        assertEquals("작년 캠핑", renamed.title); assertEquals(2, renamed.version)
        assertEquals(archive.purpose, renamed.purpose, "the original purpose snapshot stays")
        assertEquals(purposeRow, purposeState(source, purpose))
        assertEquals("캠핑", analysisScalar(source, "select name from purposes where id='$purpose'"))
        assertEquals(otherBefore, source.archiveDetail(owner, other.id))

        assertEquals(renamed, source.renameArchive(owner, archive.id, 2, "작년 캠핑").record, "the same title keeps the version")
        assertEquals(2, expectError("ARCHIVE_VERSION_CONFLICT") { source.renameArchive(owner, archive.id, 1, "다른 제목") }.currentVersion)
        for (invalid in listOf("", "   ", "가".repeat(41))) {
            assertEquals(setOf("title"), expectError("INVALID_ARCHIVE_INPUT") { source.renameArchive(owner, archive.id, 2, invalid) }.fields)
        }
        assertEquals("가".repeat(40), source.renameArchive(owner, archive.id, 2, "가".repeat(40)).record.title)
        expectError("ARCHIVE_NOT_FOUND") { source.renameArchive(UUID.randomUUID(), archive.id, 3, "남의 제목") }
        expectError("ARCHIVE_NOT_FOUND") { source.renameArchive(owner, UUID.randomUUID(), 1, "없는 기록") }
        assertEquals(listOf("가".repeat(40), "여행").toSet(), PurposeService(source).list(owner, app.purpose.PurposeProjection.SELECT, 30, null).recentArchiveTitles.toSet())

        // Restoring brings back the purpose as it was archived, not the edited record title.
        source.restoreNow(owner, archive.id)
        val restored = assertNotNull(PurposeService(source).get(owner, purpose))
        assertEquals("캠핑", restored.input.name); assertEquals("설명", restored.input.description)
        expectError("ARCHIVE_NOT_FOUND") { source.renameArchive(owner, archive.id, 3, "복원 뒤") }
    }
}
