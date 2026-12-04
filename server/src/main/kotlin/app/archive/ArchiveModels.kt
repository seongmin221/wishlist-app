package app.archive

import app.purpose.Purpose
import app.wishlist.ReadPosition
import app.wishlist.WishlistItem
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

object ArchiveLimits {
    const val DEFAULT_PAGE = 20
    const val MAX_PAGE = 100
    const val LIST_DEFAULT_PAGE = 20
    const val LIST_MAX_PAGE = 50
    /** Most candidates one archive takes in a single transaction (B10 decision 4). */
    const val MAX_CANDIDATES = 500
    const val LIST_PREVIEWS = 3
    const val RECENT_TITLES = 3
}

enum class ArchiveBlockingReason { EMPTY_PURPOSE, TOO_MANY_CANDIDATES }
enum class RestorationBlockingReason { PURPOSE_LIMIT_REACHED }
enum class ArchiveAction { EDIT_TITLE, RESTORE, DELETE }

/** B10 service errors. Not-found errors carry nothing so other owners' rows stay invisible. */
class ArchiveException(val code: String, val currentVersion: Int? = null, val fields: Set<String> = emptySet()) : RuntimeException(code)

data class PurposeSnapshot(val id: UUID, val name: String, val description: String?, val colorKey: String, val iconKey: String)
data class ArchiveCategory(val id: String, val kind: String, val name: String, val parentId: String?)

/** One candidate as it was at archive time. [mediaObjectKey] is present while the copied user image is still READY. */
data class ArchiveItem(
    val itemId: UUID, val position: Int, val purchased: Boolean, val productName: String?, val brand: String?, val price: BigDecimal?,
    val currency: String?, val sourceUrl: String, val imageUrl: String?, val mediaId: UUID?, val mediaObjectKey: String?,
    val category: ArchiveCategory?, val savedAt: Instant,
)

data class ArchiveRecord(
    val id: UUID, val title: String, val version: Int, val archivedAt: Instant, val candidateCount: Int, val purpose: PurposeSnapshot,
    val purchasedItemId: UUID?,
) {
    val allowedActions: List<ArchiveAction> get() = ArchiveAction.entries
}

data class ArchiveSummary(val record: ArchiveRecord, val previews: List<ArchiveItem>, val purchasedItem: ArchiveItem?)
data class ArchivePosition(val archivedAt: Instant, val id: UUID)
data class ArchiveListPage(val entries: List<ArchiveSummary>, val totalCount: Long, val next: ArchivePosition?)
data class ArchiveItemPage(val items: List<ArchiveItem>, val next: Int?)

/** ARC-01. [fingerprint] covers every candidate; it is offered as a preview token only when nothing blocks the archive. */
data class ArchivePreview(
    val purpose: Purpose, val candidateCount: Long, val analysisInProgressCount: Long, val blockingReason: ArchiveBlockingReason?,
    val purchasedItem: WishlistItem?, val items: List<WishlistItem>, val next: ReadPosition?, val fingerprint: String,
) {
    val previewToken: String? get() = fingerprint.takeIf { blockingReason == null }
}

data class ArchiveCreationRequest(val expectedVersion: Int, val previewToken: String, val purchasedItemId: UUID?)
/** [replayed] is not stored: a replay returns the stored body with the replay header. */
data class ArchiveCreationResult(val record: ArchiveRecord, val purposeVersion: Int, val replayed: Boolean)

/** ARC-07, evaluated against the current categories and purpose limit. */
data class RestorationPreview(
    val record: ArchiveRecord, val activePurposeCount: Int, val blockingReason: RestorationBlockingReason?,
    val reassignmentItemIds: List<UUID>, val fingerprint: String,
) {
    val previewToken: String? get() = fingerprint.takeIf { blockingReason == null }
}

data class RestorationRequest(val expectedVersion: Int, val previewToken: String)
data class RestorationResult(
    val archiveId: UUID, val purposeId: UUID, val purposeVersion: Int, val candidateCount: Long, val membershipVersion: Int,
    val restoredItemIds: List<UUID>, val categoryReassignedItemIds: List<UUID>, val replayed: Boolean,
)
