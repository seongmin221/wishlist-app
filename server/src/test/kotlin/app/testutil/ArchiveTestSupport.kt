package app.testutil

import app.archive.ArchiveCreationRequest
import app.archive.ArchiveCreationService
import app.archive.ArchiveDeletionService
import app.archive.ArchivePreviewService
import app.archive.ArchiveReadService
import app.archive.ArchiveRestorationService
import app.archive.ArchiveTitleService
import app.archive.RestorationRequest
import app.wishlist.ReadPosition
import java.util.UUID
import javax.sql.DataSource

fun DataSource.archivePreview(owner: UUID, purpose: UUID, purchased: UUID? = null, limit: Int = 100, after: ReadPosition? = null,
                              fingerprint: String? = null) = ArchivePreviewService(this).get(owner, purpose, purchased, limit, after, fingerprint)

fun DataSource.createArchive(owner: UUID, purpose: UUID, version: Int, token: String, purchased: UUID? = null, key: UUID = UUID.randomUUID()) =
    ArchiveCreationService(this).archive(owner, purpose, key, ArchiveCreationRequest(version, token, purchased))

/** Reads the current full confirmation and archives with it. */
fun DataSource.archiveNow(owner: UUID, purpose: UUID, purchased: UUID? = null, key: UUID = UUID.randomUUID()) =
    archivePreview(owner, purpose, purchased).let { createArchive(owner, purpose, it.purpose.version, it.previewToken!!, purchased, key) }

fun DataSource.archiveDetail(owner: UUID, archive: UUID) = ArchiveReadService(this).get(owner, archive)
fun DataSource.archiveItems(owner: UUID, archive: UUID, limit: Int = 100, after: Int? = null) = ArchiveReadService(this).items(owner, archive, limit, after)
fun DataSource.archiveList(owner: UUID, limit: Int = 50, after: app.archive.ArchivePosition? = null) = ArchiveReadService(this).list(owner, limit, after)
fun DataSource.renameArchive(owner: UUID, archive: UUID, version: Int, title: String) = ArchiveTitleService(this).rename(owner, archive, version, title)
fun DataSource.restorationPreview(owner: UUID, archive: UUID) = ArchiveRestorationService(this).preview(owner, archive)

fun DataSource.restoreArchive(owner: UUID, archive: UUID, version: Int, token: String, key: UUID = UUID.randomUUID()) =
    ArchiveRestorationService(this).restore(owner, archive, key, RestorationRequest(version, token))

/** Reads the current restoration preview and restores with it. */
fun DataSource.restoreNow(owner: UUID, archive: UUID, key: UUID = UUID.randomUUID()) =
    restorationPreview(owner, archive).let { restoreArchive(owner, archive, it.record.version, it.previewToken!!, key) }

fun DataSource.deleteArchive(owner: UUID, archive: UUID, version: Int) = ArchiveDeletionService(this).delete(owner, archive, version)

fun archiveRows(source: DataSource) = analysisScalar(source, "select count(*) from archives")!!.toInt()
fun archiveSnapshotRows(source: DataSource) = analysisScalar(source, "select count(*) from archive_items")!!.toInt()
fun archiveReceiptRows(source: DataSource, operation: String) =
    analysisScalar(source, "select count(*) from archive_receipts where operation='$operation'")!!.toInt()

/** [count] ACTIVE candidates of one purpose inserted in one statement. */
fun seedBulkCandidates(source: DataSource, owner: UUID, purpose: UUID, count: Int) = analysisSql(source, """
    insert into wishlist_items(id,owner_id,client_submission_id,source_url,analysis_status,review_status,lifecycle_status,product_name,name_source,
        category_id,category_source,purpose_id,purpose_source)
    select gen_random_uuid(),'$owner',gen_random_uuid(),'https://shop.example/bulk/'||n,'READY','CONFIRMED','ACTIVE','상품 '||n,'AI',
        'C026','AI','$purpose','USER' from generate_series(1,$count) n
""".trimIndent())
