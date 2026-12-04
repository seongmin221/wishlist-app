package app.archive

import app.media.MediaReferences
import app.purpose.PurposeService
import app.testutil.*
import java.util.UUID
import kotlin.test.*

class ArchiveDeletionTest {
    private fun expectError(code: String, block: () -> Unit): ArchiveException =
        assertFailsWith<ArchiveException> { block() }.also { assertEquals(code, it.code) }

    @Test fun `deleting a record removes it with its items and purpose and releases their images`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        val (media, _) = insertMedia(source, owner)
        val withImage = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", media = media, imageSource = "USER"))
        val plain = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        val outside = seedItem(source, owner)
        val archive = source.archiveNow(owner, purpose, purchased = plain).record
        val outsideBefore = itemSnapshot(source, listOf(outside))
        source.renameArchive(owner, archive.id, 1, "제목")
        fun referenced() = analysisScalar(source, "select (${MediaReferences.referenced("m")})::text from media_assets m where id='$media'")
        assertEquals("true", referenced())

        assertEquals(2, expectError("ARCHIVE_VERSION_CONFLICT") { source.deleteArchive(owner, archive.id, 1) }.currentVersion)
        expectError("ARCHIVE_NOT_FOUND") { source.deleteArchive(UUID.randomUUID(), archive.id, 2) }
        assertEquals(1, archiveRows(source))

        source.deleteArchive(owner, archive.id, 2)
        for (id in listOf(withImage, plain)) {
            assertEquals(mapOf("lifecycle_status" to "DELETED", "media_asset_id" to null, "purpose_id" to purpose.toString()),
                itemColumns(source, id, "lifecycle_status", "media_asset_id", "purpose_id"))
        }
        assertEquals("DELETED", purposeState(source, purpose)["lifecycle"]); assertNull(PurposeService(source).get(owner, purpose))
        assertEquals(0, archiveRows(source)); assertEquals(0, archiveSnapshotRows(source))
        assertNotNull(analysisScalar(source, "select unreferenced_since::text from media_assets where id='$media'"), "the cleanup grace starts")
        assertEquals("false", referenced(), "neither the tombstone nor a snapshot keeps the image")
        assertEquals(outsideBefore, itemSnapshot(source, listOf(outside)))
        expectError("ARCHIVE_NOT_FOUND") { source.archiveDetail(owner, archive.id) }
        expectError("ARCHIVE_NOT_FOUND") { source.archiveItems(owner, archive.id) }
        expectError("ARCHIVE_NOT_FOUND") { source.restorationPreview(owner, archive.id) }
        assertEquals(0, PurposeService(source).list(owner, app.purpose.PurposeProjection.SELECT, 30, null).archivedCount)

        // The same request replays 204; anything else is as if the record never existed.
        val tombstones = itemSnapshot(source, listOf(withImage, plain))
        source.deleteArchive(owner, archive.id, 2)
        assertEquals(tombstones, itemSnapshot(source, listOf(withImage, plain)))
        expectError("ARCHIVE_NOT_FOUND") { source.deleteArchive(owner, archive.id, 1) }
        expectError("ARCHIVE_NOT_FOUND") { source.deleteArchive(UUID.randomUUID(), archive.id, 2) }
        expectError("ARCHIVE_NOT_FOUND") { source.restoreArchive(owner, archive.id, 2, "a".repeat(64)) }
        assertEquals(1, analysisScalar(source, "select count(*) from archive_deletion_receipts")!!.toInt())
    }

    @Test fun `a restored record can no longer be deleted and a deleted one cannot be restored`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val first = insertPurpose(source, owner, "첫째", null)
        val second = insertPurpose(source, owner, "둘째", null)
        seedItem(source, owner, ItemSeed(purpose = first, purposeSource = "USER"))
        seedItem(source, owner, ItemSeed(purpose = second, purposeSource = "USER"))
        val restored = source.archiveNow(owner, first).record
        val deleted = source.archiveNow(owner, second).record
        val preview = source.restorationPreview(owner, deleted.id)

        source.restoreNow(owner, restored.id)
        expectError("ARCHIVE_NOT_FOUND") { source.deleteArchive(owner, restored.id, 1) }
        source.deleteArchive(owner, deleted.id, 1)
        expectError("ARCHIVE_NOT_FOUND") { source.restoreArchive(owner, deleted.id, 1, preview.previewToken!!) }
        assertEquals("ACTIVE", purposeState(source, first)["lifecycle"]); assertEquals("DELETED", purposeState(source, second)["lifecycle"])
    }
}
