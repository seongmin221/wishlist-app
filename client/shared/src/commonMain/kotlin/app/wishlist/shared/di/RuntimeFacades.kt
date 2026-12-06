package app.wishlist.shared.di

import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.SessionSnapshot
import app.wishlist.shared.model.Category
import app.wishlist.shared.model.LocalSubmission
import app.wishlist.shared.model.SubmissionStatus
import app.wishlist.shared.model.Purpose
import app.wishlist.shared.model.WishlistItem
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.CatalogRepository
import app.wishlist.shared.repository.PurposeRepository
import app.wishlist.shared.repository.CategoryRepository
import app.wishlist.shared.repository.ItemListRepository
import app.wishlist.shared.repository.CreateItemCommand
import app.wishlist.shared.repository.CreateItemRepository
import app.wishlist.shared.repository.GetItemRepository
import app.wishlist.shared.repository.HomeRepository
import app.wishlist.shared.repository.LocalStore
import app.wishlist.shared.repository.SnapshotCreateItemRepository
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import app.wishlist.shared.repository.MediaObjectStore
import app.wishlist.shared.repository.SnapshotMediaRepository
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** The API is explicitly bound to UNAVAILABLE (or the runtime has no implementation connected). */
internal const val API_UNAVAILABLE = "API_UNAVAILABLE"

/** The runtime is not ready yet (debug bootstrap pending) or already closed. */
internal const val RUNTIME_NOT_READY = "RUNTIME_NOT_READY"

internal fun unavailable(code: String) = ClientResult.Failure(ClientError(ErrorKind.UNAVAILABLE, code))

/** The UNAVAILABLE backend for ITEM-01/ITEM-03: a typed failure, never an exception. */
internal object UnavailableItemRepository : SnapshotCreateItemRepository, GetItemRepository {
    override suspend fun create(command: CreateItemCommand): ClientResult<WishlistItem> = unavailable(API_UNAVAILABLE)
    override suspend fun create(command: CreateItemCommand, expected: SessionSnapshot): ClientResult<WishlistItem> =
        unavailable(API_UNAVAILABLE)
    override suspend fun get(id: String): ClientResult<WishlistItem> = unavailable(API_UNAVAILABLE)
}

/** RELEASE catalog: the seed catalog is a debug-only facade, not a CAT/PUR/ITEM-02 backend. */
internal object UnavailableCatalogRepository : CatalogRepository {
    override suspend fun categories(): ClientResult<List<Category>> = unavailable(API_UNAVAILABLE)
    override suspend fun purposes(): ClientResult<List<Purpose>> = unavailable(API_UNAVAILABLE)
    override suspend fun items(categoryId: String?, purposeId: String?): ClientResult<List<WishlistItem>> =
        unavailable(API_UNAVAILABLE)
}

/** The UNAVAILABLE backend for CAT-01~04. */
internal object UnavailableCategoryRepository : CategoryRepository {
    override suspend fun catalog(scope: CategoryScope, parentId: String?): ClientResult<CategoryCatalog> = unavailable(API_UNAVAILABLE)
    override suspend fun custom(id: String): ClientResult<CustomCategoryDetail> = unavailable(API_UNAVAILABLE)
    override suspend fun create(command: CategoryCommand, idempotencyKey: String): ClientResult<CategoryCreated> = unavailable(API_UNAVAILABLE)
    override suspend fun update(id: String, expectedVersion: Int, patch: CategoryPatch): ClientResult<CustomCategoryDetail> =
        unavailable(API_UNAVAILABLE)
}

/** The UNAVAILABLE backend for ITEM-02. */
internal object UnavailableItemListRepository : ItemListRepository {
    override suspend fun byPurpose(purposeId: String, cursor: String?, limit: Int): ClientResult<ItemPage> = unavailable(API_UNAVAILABLE)
    override suspend fun byCategory(categoryId: String, cursor: String?, limit: Int): ClientResult<ItemPage> = unavailable(API_UNAVAILABLE)
    override suspend fun byCategoryAround(categoryId: String, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        unavailable(API_UNAVAILABLE)
    override suspend fun byPurposeAround(purposeId: String, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        unavailable(API_UNAVAILABLE)
}

/** CAT-01~04 may be bound to different backends; each method uses its own API's delegate. */
internal class RoutedCategoryRepository(
    internal val catalog: CategoryRepository,
    internal val custom: CategoryRepository,
    internal val create: CategoryRepository,
    internal val update: CategoryRepository,
) : CategoryRepository {
    override suspend fun catalog(scope: CategoryScope, parentId: String?) = catalog.catalog(scope, parentId)
    override suspend fun custom(id: String) = custom.custom(id)
    override suspend fun create(command: CategoryCommand, idempotencyKey: String) = create.create(command, idempotencyKey)
    override suspend fun update(id: String, expectedVersion: Int, patch: CategoryPatch) = update.update(id, expectedVersion, patch)
}

/*
 * Ready gates wrap every public facade: before the runtime is ready (DEBUG bootstrap pending) and
 * after close, requests return UNAVAILABLE/RUNTIME_NOT_READY without touching the graph.
 */
internal class GatedCreateItemRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: SnapshotCreateItemRepository,
) : SnapshotCreateItemRepository {
    override suspend fun create(command: CreateItemCommand): ClientResult<WishlistItem> =
        if (ready.value) delegate.create(command) else unavailable(RUNTIME_NOT_READY)
    override suspend fun create(command: CreateItemCommand, expected: SessionSnapshot): ClientResult<WishlistItem> =
        if (ready.value) delegate.create(command, expected) else unavailable(RUNTIME_NOT_READY)
}

internal class GatedGetItemRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: GetItemRepository,
) : GetItemRepository {
    override suspend fun get(id: String): ClientResult<WishlistItem> =
        if (ready.value) delegate.get(id) else unavailable(RUNTIME_NOT_READY)
}

internal class GatedCatalogRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: CatalogRepository,
) : CatalogRepository {
    override suspend fun categories(): ClientResult<List<Category>> =
        if (ready.value) delegate.categories() else unavailable(RUNTIME_NOT_READY)
    override suspend fun purposes(): ClientResult<List<Purpose>> =
        if (ready.value) delegate.purposes() else unavailable(RUNTIME_NOT_READY)
    override suspend fun items(categoryId: String?, purposeId: String?): ClientResult<List<WishlistItem>> =
        if (ready.value) delegate.items(categoryId, purposeId) else unavailable(RUNTIME_NOT_READY)
}

internal class GatedCategoryRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: CategoryRepository,
) : CategoryRepository {
    override suspend fun catalog(scope: CategoryScope, parentId: String?): ClientResult<CategoryCatalog> =
        if (ready.value) delegate.catalog(scope, parentId) else unavailable(RUNTIME_NOT_READY)
    override suspend fun custom(id: String): ClientResult<CustomCategoryDetail> =
        if (ready.value) delegate.custom(id) else unavailable(RUNTIME_NOT_READY)
    override suspend fun create(command: CategoryCommand, idempotencyKey: String): ClientResult<CategoryCreated> =
        if (ready.value) delegate.create(command, idempotencyKey) else unavailable(RUNTIME_NOT_READY)
    override suspend fun update(id: String, expectedVersion: Int, patch: CategoryPatch): ClientResult<CustomCategoryDetail> =
        if (ready.value) delegate.update(id, expectedVersion, patch) else unavailable(RUNTIME_NOT_READY)
}

internal class GatedItemListRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: ItemListRepository,
) : ItemListRepository {
    override suspend fun byPurpose(purposeId: String, cursor: String?, limit: Int): ClientResult<ItemPage> =
        if (ready.value) delegate.byPurpose(purposeId, cursor, limit) else unavailable(RUNTIME_NOT_READY)
    override suspend fun byCategory(categoryId: String, cursor: String?, limit: Int): ClientResult<ItemPage> =
        if (ready.value) delegate.byCategory(categoryId, cursor, limit) else unavailable(RUNTIME_NOT_READY)
    override suspend fun byCategoryAround(categoryId: String, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        if (ready.value) delegate.byCategoryAround(categoryId, anchor, before, after) else unavailable(RUNTIME_NOT_READY)
    override suspend fun byPurposeAround(purposeId: String, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        if (ready.value) delegate.byPurposeAround(purposeId, anchor, before, after) else unavailable(RUNTIME_NOT_READY)
}

internal class GatedLocalStore(
    private val ready: StateFlow<Boolean>,
    internal val delegate: LocalStore,
) : LocalStore {
    private inline fun <T> gated(block: () -> ClientResult<T>): ClientResult<T> =
        if (ready.value) block() else unavailable(RUNTIME_NOT_READY)

    override suspend fun saveSubmission(submission: LocalSubmission) = gated { delegate.saveSubmission(submission) }
    override suspend fun importSubmission(submission: LocalSubmission) = gated { delegate.importSubmission(submission) }
    override suspend fun pending() = gated { delegate.pending() }
    override suspend fun prepareFlush(snapshot: SessionSnapshot) = gated { delegate.prepareFlush(snapshot) }
    override suspend fun markSubmission(
        snapshot: SessionSnapshot, id: String, status: SubmissionStatus, error: ClientError?, retryAfter: Instant?,
    ) = gated { delegate.markSubmission(snapshot, id, status, error, retryAfter) }
    override suspend fun deleteSubmission(snapshot: SessionSnapshot, submissionId: String) =
        gated { delegate.deleteSubmission(snapshot, submissionId) }
    override suspend fun processingItems(snapshot: SessionSnapshot) = gated { delegate.processingItems(snapshot) }
    override suspend fun upsertItem(snapshot: SessionSnapshot, item: WishlistItem) =
        gated { delegate.upsertItem(snapshot, item) }
    override suspend fun upsertItems(snapshot: SessionSnapshot, items: List<WishlistItem>) =
        gated { delegate.upsertItems(snapshot, items) }
    override suspend fun cachedItem(snapshot: SessionSnapshot, id: String) =
        gated { delegate.cachedItem(snapshot, id) }
    override suspend fun cachedItemBySubmission(snapshot: SessionSnapshot, submissionId: String) =
        gated { delegate.cachedItemBySubmission(snapshot, submissionId) }
    override suspend fun accept(snapshot: SessionSnapshot, submissionId: String, item: WishlistItem) =
        gated { delegate.accept(snapshot, submissionId, item) }
    override suspend fun removeCachedItem(snapshot: SessionSnapshot, id: String, throughVersion: Int) =
        gated { delegate.removeCachedItem(snapshot, id, throughVersion) }
    override suspend fun clearCurrentCache() = gated { delegate.clearCurrentCache() }
    override suspend fun readAppState(key: String) = gated { delegate.readAppState(key) }
    override suspend fun writeAppState(key: String, value: String?) = gated { delegate.writeAppState(key, value) }
}

/** Placeholder behind the closed gate: a closed runtime never resolves its graph again. */
internal object ClosedLocalStore : LocalStore {
    override suspend fun saveSubmission(submission: LocalSubmission): ClientResult<Unit> = unavailable(RUNTIME_NOT_READY)
    override suspend fun importSubmission(submission: LocalSubmission): ClientResult<Unit> = unavailable(RUNTIME_NOT_READY)
    override suspend fun pending(): ClientResult<List<LocalSubmission>> = unavailable(RUNTIME_NOT_READY)
    override suspend fun prepareFlush(snapshot: SessionSnapshot): ClientResult<List<LocalSubmission>> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun markSubmission(
        snapshot: SessionSnapshot, id: String, status: SubmissionStatus, error: ClientError?, retryAfter: Instant?,
    ): ClientResult<Unit> = unavailable(RUNTIME_NOT_READY)
    override suspend fun deleteSubmission(snapshot: SessionSnapshot, submissionId: String): ClientResult<Unit> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun processingItems(snapshot: SessionSnapshot): ClientResult<List<WishlistItem>> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun upsertItem(snapshot: SessionSnapshot, item: WishlistItem): ClientResult<Unit> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun cachedItem(snapshot: SessionSnapshot, id: String): ClientResult<WishlistItem?> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun cachedItemBySubmission(snapshot: SessionSnapshot, submissionId: String): ClientResult<WishlistItem?> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun accept(snapshot: SessionSnapshot, submissionId: String, item: WishlistItem): ClientResult<Unit> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun removeCachedItem(snapshot: SessionSnapshot, id: String, throughVersion: Int): ClientResult<Unit> =
        unavailable(RUNTIME_NOT_READY)
    override suspend fun clearCurrentCache(): ClientResult<Unit> = unavailable(RUNTIME_NOT_READY)
    override suspend fun readAppState(key: String): ClientResult<String?> = unavailable(RUNTIME_NOT_READY)
    override suspend fun writeAppState(key: String, value: String?): ClientResult<Unit> = unavailable(RUNTIME_NOT_READY)
}

/** Each PUR method honors its own backend binding. */
internal class RoutedPurposeRepository(
    internal val summary: PurposeRepository, internal val detail: PurposeRepository,
    internal val create: PurposeRepository, internal val update: PurposeRepository,
) : PurposeRepository {
    override suspend fun summary() = summary.summary()
    /** PUR-01 SELECT: the same API (and binding) as [summary]. */
    override suspend fun options() = summary.options()
    override suspend fun detail(id: String) = detail.detail(id)
    override suspend fun create(command: PurposeCommand, idempotencyKey: String) = create.create(command, idempotencyKey)
    override suspend fun update(id: String, expectedVersion: Int, patch: PurposePatch) = update.update(id, expectedVersion, patch)
}
internal object UnavailablePurposeRepository : PurposeRepository {
    override suspend fun summary(): ClientResult<PurposeCatalog> = unavailable(API_UNAVAILABLE)
    override suspend fun options(): ClientResult<List<PurposeOption>> = unavailable(API_UNAVAILABLE)
    override suspend fun detail(id: String): ClientResult<PurposeDetail> = unavailable(API_UNAVAILABLE)
    override suspend fun create(command: PurposeCommand, idempotencyKey: String): ClientResult<PurposeCreated> = unavailable(API_UNAVAILABLE)
    override suspend fun update(id: String, expectedVersion: Int, patch: PurposePatch): ClientResult<PurposeDetail> = unavailable(API_UNAVAILABLE)
}
internal class GatedPurposeRepository(private val ready: StateFlow<Boolean>, internal val delegate: PurposeRepository) : PurposeRepository {
    override suspend fun summary() = if (ready.value) delegate.summary() else unavailable(RUNTIME_NOT_READY)
    override suspend fun options() = if (ready.value) delegate.options() else unavailable(RUNTIME_NOT_READY)
    override suspend fun detail(id: String) = if (ready.value) delegate.detail(id) else unavailable(RUNTIME_NOT_READY)
    override suspend fun create(command: PurposeCommand, idempotencyKey: String) = if (ready.value) delegate.create(command, idempotencyKey) else unavailable(RUNTIME_NOT_READY)
    override suspend fun update(id: String, expectedVersion: Int, patch: PurposePatch) = if (ready.value) delegate.update(id, expectedVersion, patch) else unavailable(RUNTIME_NOT_READY)
}

/** HOME-01 and HOME-02 may be bound to different backends; each method uses its own API's delegate. */
internal class RoutedHomeRepository(internal val summary: HomeRepository, internal val group: HomeRepository) : HomeRepository {
    override suspend fun summary() = summary.summary()
    override suspend fun group(group: HomeActionGroup, cursor: String?, limit: Int) = this.group.group(group, cursor, limit)
    override suspend fun groupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int) =
        this.group.groupAround(group, anchor, before, after)
}
internal object UnavailableHomeRepository : HomeRepository {
    override suspend fun summary(): ClientResult<HomeSummary> = unavailable(API_UNAVAILABLE)
    override suspend fun group(group: HomeActionGroup, cursor: String?, limit: Int): ClientResult<ItemPage> = unavailable(API_UNAVAILABLE)
    override suspend fun groupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        unavailable(API_UNAVAILABLE)
}
internal class GatedHomeRepository(private val ready: StateFlow<Boolean>, internal val delegate: HomeRepository) : HomeRepository {
    override suspend fun summary() = if (ready.value) delegate.summary() else unavailable(RUNTIME_NOT_READY)
    override suspend fun group(group: HomeActionGroup, cursor: String?, limit: Int) =
        if (ready.value) delegate.group(group, cursor, limit) else unavailable(RUNTIME_NOT_READY)
    override suspend fun groupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int) =
        if (ready.value) delegate.groupAround(group, anchor, before, after) else unavailable(RUNTIME_NOT_READY)
}

/** The UNAVAILABLE backend for ITEM-04~08. */
internal object UnavailableItemMutationRepository : SnapshotItemMutationRepository {
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit): ClientResult<WishlistItem> = unavailable(API_UNAVAILABLE)
    override suspend fun delete(id: String): ClientResult<Unit> = unavailable(API_UNAVAILABLE)
    override suspend fun reanalyze(id: String, idempotencyKey: String): ClientResult<WishlistItem> = unavailable(API_UNAVAILABLE)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion): ClientResult<WishlistItem> =
        unavailable(API_UNAVAILABLE)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand): ClientResult<WishlistItem> =
        unavailable(API_UNAVAILABLE)
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot): ClientResult<WishlistItem> =
        unavailable(API_UNAVAILABLE)
    override suspend fun delete(id: String, expected: SessionSnapshot): ClientResult<Unit> = unavailable(API_UNAVAILABLE)
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot): ClientResult<WishlistItem> =
        unavailable(API_UNAVAILABLE)
    override suspend fun completeManually(
        id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot,
    ): ClientResult<WishlistItem> = unavailable(API_UNAVAILABLE)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot): ClientResult<WishlistItem> =
        unavailable(API_UNAVAILABLE)
}

/** ITEM-04~08 may be bound to different backends; each command uses its own API's delegate. */
internal class RoutedItemMutationRepository(
    internal val edit: SnapshotItemMutationRepository,
    internal val delete: SnapshotItemMutationRepository,
    internal val reanalyze: SnapshotItemMutationRepository,
    internal val complete: SnapshotItemMutationRepository,
    internal val review: SnapshotItemMutationRepository,
) : SnapshotItemMutationRepository {
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = this.edit.edit(id, expectedVersion, edit)
    override suspend fun delete(id: String) = delete.delete(id)
    override suspend fun reanalyze(id: String, idempotencyKey: String) = reanalyze.reanalyze(id, idempotencyKey)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) =
        complete.completeManually(id, expectedVersion, completion)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) = review.decideReview(id, expectedVersion, command)
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot) =
        this.edit.edit(id, expectedVersion, edit, expected)
    override suspend fun delete(id: String, expected: SessionSnapshot) = delete.delete(id, expected)
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot) = reanalyze.reanalyze(id, idempotencyKey, expected)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot) =
        complete.completeManually(id, expectedVersion, completion, expected)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        review.decideReview(id, expectedVersion, command, expected)
}

internal class GatedItemMutationRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: SnapshotItemMutationRepository,
) : SnapshotItemMutationRepository {
    private inline fun <T> gated(block: () -> ClientResult<T>): ClientResult<T> = if (ready.value) block() else unavailable(RUNTIME_NOT_READY)

    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = gated { delegate.edit(id, expectedVersion, edit) }
    override suspend fun delete(id: String) = gated { delegate.delete(id) }
    override suspend fun reanalyze(id: String, idempotencyKey: String) = gated { delegate.reanalyze(id, idempotencyKey) }
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) =
        gated { delegate.completeManually(id, expectedVersion, completion) }
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) =
        gated { delegate.decideReview(id, expectedVersion, command) }
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot) =
        gated { delegate.edit(id, expectedVersion, edit, expected) }
    override suspend fun delete(id: String, expected: SessionSnapshot) = gated { delegate.delete(id, expected) }
    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot) =
        gated { delegate.reanalyze(id, idempotencyKey, expected) }
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot) =
        gated { delegate.completeManually(id, expectedVersion, completion, expected) }
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot) =
        gated { delegate.decideReview(id, expectedVersion, command, expected) }
}

/** The UNAVAILABLE backend for MEDIA-01/02. */
internal object UnavailableMediaRepository : SnapshotMediaRepository {
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String): ClientResult<MediaAsset> = unavailable(API_UNAVAILABLE)
    override suspend fun complete(mediaId: String): ClientResult<MediaAsset> = unavailable(API_UNAVAILABLE)
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot): ClientResult<MediaAsset> =
        unavailable(API_UNAVAILABLE)
    override suspend fun complete(mediaId: String, expected: SessionSnapshot): ClientResult<MediaAsset> = unavailable(API_UNAVAILABLE)
}

/** No upload target can exist without MEDIA-01 (or after close). */
internal object UnavailableMediaObjectStore : MediaObjectStore {
    override suspend fun put(target: MediaUploadTarget, bytes: ByteArray): ClientResult<Unit> = unavailable(API_UNAVAILABLE)
}

/** MEDIA-01 and MEDIA-02 may be bound to different backends; each call uses its own API's delegate. */
internal class RoutedMediaRepository(
    internal val intent: SnapshotMediaRepository,
    internal val completion: SnapshotMediaRepository,
) : SnapshotMediaRepository {
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String) = intent.createUploadIntent(spec, idempotencyKey)
    override suspend fun complete(mediaId: String) = completion.complete(mediaId)
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot) =
        intent.createUploadIntent(spec, idempotencyKey, expected)
    override suspend fun complete(mediaId: String, expected: SessionSnapshot) = completion.complete(mediaId, expected)
}

internal class GatedMediaRepository(
    private val ready: StateFlow<Boolean>,
    internal val delegate: SnapshotMediaRepository,
) : SnapshotMediaRepository {
    private inline fun <T> gated(block: () -> ClientResult<T>): ClientResult<T> = if (ready.value) block() else unavailable(RUNTIME_NOT_READY)

    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String) =
        gated { delegate.createUploadIntent(spec, idempotencyKey) }
    override suspend fun complete(mediaId: String) = gated { delegate.complete(mediaId) }
    override suspend fun createUploadIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot) =
        gated { delegate.createUploadIntent(spec, idempotencyKey, expected) }
    override suspend fun complete(mediaId: String, expected: SessionSnapshot) = gated { delegate.complete(mediaId, expected) }
}
