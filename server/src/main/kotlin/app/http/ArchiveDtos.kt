package app.http

import app.archive.ArchiveCreationResult
import app.archive.ArchiveItem
import app.archive.ArchivePreview
import app.archive.ArchiveRecord
import app.archive.ArchiveSummary
import app.archive.PurposeSnapshot
import app.archive.RestorationPreview
import app.archive.RestorationResult
import app.archive.ArchiveLimits
import app.media.MediaUrls
import app.purpose.PurposeLimits
import java.math.BigDecimal
import kotlinx.serialization.Serializable

@Serializable data class ArchivePurposeDto(val id: String, val name: String, val description: String?, val colorKey: String, val iconKey: String)
@Serializable data class ArchiveCategoryDto(val id: String, val kind: String, val name: String, val parentId: String?)
@Serializable data class ArchiveItemDto(
    val itemId: String, val position: Int, val purchased: Boolean, val productName: String?, val brand: String?,
    @Serializable(with = DecimalJsonSerializer::class) val price: BigDecimal?, val currency: String?, val sourceUrl: String,
    val imageUrl: String?, val imageMediaId: String?, val category: ArchiveCategoryDto?, val savedAt: String,
)
@Serializable data class ArchivePreviewImageDto(val itemId: String, val imageUrl: String?, val imageMediaId: String?)
@Serializable data class ArchiveListEntryDto(
    val id: String, val title: String, val version: Int, val archivedAt: String, val candidateCount: Int, val purpose: ArchivePurposeDto,
    val previews: List<ArchivePreviewImageDto>, val purchasedItem: ArchiveItemDto?,
)
@Serializable data class ArchiveListDto(val archives: List<ArchiveListEntryDto>, val totalCount: Long, val nextCursor: String?)
@Serializable data class ArchiveDetailDto(
    val id: String, val title: String, val version: Int, val archivedAt: String, val candidateCount: Int, val purpose: ArchivePurposeDto,
    val purchasedItem: ArchiveItemDto?, val allowedActions: List<String>,
)
@Serializable data class ArchiveItemPageDto(val items: List<ArchiveItemDto>, val nextCursor: String?)

@Serializable data class ArchivePreviewPurposeDto(
    val id: String, val name: String, val description: String?, val colorKey: String, val iconKey: String, val version: Int, val membershipVersion: Int,
)
@Serializable data class ArchivePreviewDto(
    val purpose: ArchivePreviewPurposeDto, val candidateCount: Long, val candidateLimit: Int, val analysisInProgressCount: Long,
    val archivable: Boolean, val blockingReason: String?, val purchasedItem: WishlistItemDto?, val items: List<WishlistItemDto>,
    val nextCursor: String?, val previewToken: String?,
)
@Serializable data class ArchiveCreatedRecordDto(
    val id: String, val title: String, val version: Int, val archivedAt: String, val candidateCount: Int, val purchasedItemId: String?,
    val purpose: ArchivePurposeDto,
)
@Serializable data class ArchiveCreationDto(val archive: ArchiveCreatedRecordDto, val purposeVersion: Int)

@Serializable data class RestorationPurposeDto(val id: String, val name: String)
@Serializable data class RestorationPreviewDto(
    val archiveId: String, val version: Int, val purpose: RestorationPurposeDto, val candidateCount: Int, val purchasedItemId: String?,
    val restorable: Boolean, val blockingReason: String?, val activePurposeCount: Int, val purposeLimit: Int,
    val categoryReassignmentCount: Int, val categoryReassignmentItemIds: List<String>, val previewToken: String?,
)
@Serializable data class RestoredPurposeDto(val id: String, val version: Int, val candidateCount: Long, val membershipVersion: Int)
@Serializable data class RestorationDto(
    val archiveId: String, val purpose: RestoredPurposeDto, val restoredItemIds: List<String>, val categoryReassignedItemIds: List<String>,
)

internal fun PurposeSnapshot.toDto() = ArchivePurposeDto(id.toString(), name, description, colorKey, iconKey)

internal fun ArchiveItem.toDto(urls: MediaUrls) = ArchiveItemDto(
    itemId.toString(), position, purchased, productName, brand, price, currency, sourceUrl, urls.imageUrl(mediaObjectKey, imageUrl),
    mediaId?.toString(), category?.let { ArchiveCategoryDto(it.id, it.kind, it.name, it.parentId) }, savedAt.toString(),
)

internal fun ArchiveSummary.listDto(urls: MediaUrls) = ArchiveListEntryDto(
    record.id.toString(), record.title, record.version, record.archivedAt.toString(), record.candidateCount, record.purpose.toDto(),
    previews.map { ArchivePreviewImageDto(it.itemId.toString(), urls.imageUrl(it.mediaObjectKey, it.imageUrl), it.mediaId?.toString()) },
    purchasedItem?.toDto(urls),
)

internal fun ArchiveSummary.detailDto(urls: MediaUrls) = ArchiveDetailDto(
    record.id.toString(), record.title, record.version, record.archivedAt.toString(), record.candidateCount, record.purpose.toDto(),
    purchasedItem?.toDto(urls), record.allowedActions.map { it.name },
)

/** Object keys of the user images an archive response will show. */
internal fun Iterable<ArchiveItem>.archiveMediaKeys(): Set<String> = mapNotNullTo(mutableSetOf()) { it.mediaObjectKey }

internal fun ArchivePreview.toDto(urls: MediaUrls, nextCursor: String?) = ArchivePreviewDto(
    purpose.let { ArchivePreviewPurposeDto(it.id.toString(), it.input.name, it.input.description, it.input.color.name, it.input.icon.name,
        it.version, it.membershipVersion) },
    candidateCount, ArchiveLimits.MAX_CANDIDATES, analysisInProgressCount, blockingReason == null, blockingReason?.name,
    purchasedItem?.let { WishlistItemViewMapper.map(it, urls) }, items.map { WishlistItemViewMapper.map(it, urls) }, nextCursor, previewToken,
)

internal fun ArchiveCreationResult.toDto() = ArchiveCreationDto(record.createdDto(), purposeVersion)

private fun ArchiveRecord.createdDto() = ArchiveCreatedRecordDto(id.toString(), title, version, archivedAt.toString(), candidateCount,
    purchasedItemId?.toString(), purpose.toDto())

internal fun RestorationPreview.toDto() = RestorationPreviewDto(
    record.id.toString(), record.version, RestorationPurposeDto(record.purpose.id.toString(), record.purpose.name), record.candidateCount,
    record.purchasedItemId?.toString(), blockingReason == null, blockingReason?.name, activePurposeCount, PurposeLimits.ACTIVE_LIMIT,
    reassignmentItemIds.size, reassignmentItemIds.map { it.toString() }, previewToken,
)

internal fun RestorationResult.toDto() = RestorationDto(
    archiveId.toString(), RestoredPurposeDto(purposeId.toString(), purposeVersion, candidateCount, membershipVersion),
    restoredItemIds.map { it.toString() }, categoryReassignedItemIds.map { it.toString() },
)
