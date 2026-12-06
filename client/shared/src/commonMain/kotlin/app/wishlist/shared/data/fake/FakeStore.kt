@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.fake

import app.wishlist.shared.core.*
import app.wishlist.shared.domain.CategoryInputRules
import app.wishlist.shared.domain.JpegPhoto
import app.wishlist.shared.domain.PurposeInputRules
import app.wishlist.shared.domain.evaluateItem
import app.wishlist.shared.domain.homeActionGroup
import app.wishlist.shared.domain.isListEligible
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.CreateItemCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Sole owner of Fake business rules. Every owner namespace is selected from the same AuthSession.
 * Artificial latency occurs before session gate -> store lock; neither gate encloses external IO.
 * Analysis advances only through explicit controls, never on a timer.
 */
internal class FakeStore(private val session: AuthSession, private val clock: Clock, private val ids: IdGenerator) {
    /**
     * [heldAnalysis]: a seeded board card that stays PROCESSING; [completeDueAnalyses] skips it.
     * [analysisImageUrl]: the image analysis found (server `product_image_url`), kept apart from the
     * shown image so clearing a user photo goes back to it.
     */
    private data class Entry(
        var item: WishlistItem,
        var analysisGeneration: Int = 1,
        val heldAnalysis: Boolean = false,
        val analysisImageUrl: String? = item.product.imageUrl.takeIf { item.product.imageMediaId == null },
    )
    private class OwnerStore {
        val entries = mutableMapOf<String, Entry>()
        val submissionIds = mutableMapOf<String, String>()
        /** Item keys are canonical UUID strings, so platform casing never splits one item in two. */
        fun entry(id: String): Entry? = canonicalUuidOrNull(id)?.let(entries::get)
        val customs = mutableListOf<FakeCustom>()
        /** CAT-03 receipts by idempotency key: never expire (B2). */
        val receipts = mutableMapOf<String, FakeReceipt>()
        /** Successful (non-replay) creation times, for the 60-second limit. */
        val creations = mutableListOf<Instant>()
        val purposeRows = mutableMapOf<String, PurposeDetail>()
        val purposeReceipts = mutableMapOf<String, Pair<PurposeCommand, String>>()
        val purposeCreations = mutableListOf<Instant>()
        /** ITEM-06 receipts by idempotency key: (item ID, start time); kept while the account's data is. */
        val reanalysisReceipts = mutableMapOf<String, Pair<String, Instant>>()
        /** B6 media by ID and MEDIA-01 receipts by idempotency key (never expire). */
        val media = mutableMapOf<String, FakeMediaRow>()
        val mediaReceipts = mutableMapOf<String, String>()
        var seeded = false
        /** The board seed's first leaf (DEBUG analysis files items there); null before seeding. */
        var firstSeedLeaf: String? = null
        fun custom(id: String): FakeCustom? = canonicalUuidOrNull(id)?.let { key -> customs.firstOrNull { it.id == key && !it.deleted } }
    }
    private data class Injection(val error: ClientError? = null, val millis: Long = 0)
    private val mutex = Mutex()
    private val owners = mutableMapOf<String, OwnerStore>()
    private val injections = MutableStateFlow<Map<ApiId, Injection>>(emptyMap())
    /** Every owner's media by ID: the signed PUT and the display URL name a media, not an account. */
    private val mediaIndex = mutableMapOf<String, FakeMediaRow>()
    /** READY objects by media ID, readable without the store lock (DEBUG image hosts). */
    private val displayObjects = MutableStateFlow<Map<String, ByteArray>>(emptyMap())

    fun failNext(apiId: ApiId, error: ClientError) {
        injections.update { it + (apiId to (it[apiId] ?: Injection()).copy(error = error)) }
    }
    fun delayNext(apiId: ApiId, millis: Long) {
        require(millis >= 0) { "Delay must be nonnegative" }
        injections.update { it + (apiId to (it[apiId] ?: Injection()).copy(millis = millis)) }
    }

    /**
     * [expected]: the snapshot the call is for (default: the current one); a stale one touches no owner.
     * [control]: a debug/test control running the API's rules; it leaves a pending failNext/delayNext
     * of [apiId] for the next wire call.
     */
    private suspend fun <T> request(
        apiId: ApiId?,
        expected: SessionSnapshot? = null,
        control: Boolean = false,
        operation: (OwnerStore) -> ClientResult<T>,
    ): ClientResult<T> {
        val snapshot = expected ?: session.state.value
        val injection = if (apiId == null || control) null else injections.getAndUpdate { it - apiId }[apiId]
        if (injection != null && injection.millis > 0) delay(injection.millis)
        val result = session.withCurrent(snapshot) {
            mutex.withLock {
                val owner = snapshot.accountId
                when {
                    owner == null -> failure(ErrorKind.UNAUTHENTICATED)
                    injection?.error != null -> ClientResult.Failure(injection.error)
                    else -> operation(owners.getOrPut(owner) { OwnerStore() })
                }
            }
        }
        // Account changes between commit and publication also invalidate this caller's result.
        return if (session.state.value == snapshot) result else failure(ErrorKind.SESSION_CHANGED)
    }

    suspend fun create(command: CreateItemCommand, expected: SessionSnapshot? = null): ClientResult<WishlistItem> =
        request(ApiId.ITEM_01, expected) { owner ->
        val key = canonicalUuidOrNull(command.submissionId)
            ?: return@request failure(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
        if (!isValidFakeClientCreatedAt(command.clientCreatedAt)) return@request failure(ErrorKind.VALIDATION, "INVALID_CLIENT_CREATED_AT")
        if (!isValidFakeSourceUrl(command.sourceUrl)) return@request failure(ErrorKind.VALIDATION, "INVALID_URL")
        val previous = owner.submissionIds[key]?.let { owner.entries.getValue(it).item }
        if (previous != null) {
            if (previous.sourceUrl != command.sourceUrl) failure(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
            else ClientResult.Success(single(owner, previous))
        } else {
            val now = clock.now()
            val item = withPolicy(WishlistItem(
                id = Uuid.parse(ids.newId()).toString(), clientSubmissionId = key, version = 1,
                sourceUrl = command.sourceUrl, product = ProductSnapshot(), category = ItemCategory(),
                purpose = ItemPurpose(), analysis = ItemAnalysis(AnalysisStatus.PROCESSING),
                reviewStatus = ReviewStatus.NOT_REQUIRED, lifecycleStatus = LifecycleStatus.ACTIVE,
                requiredAction = RequiredAction.NONE, createdAt = now, updatedAt = now,
                clientCreatedAt = normalizeFakeClientCreatedAt(command.clientCreatedAt),
            ))
            check(item.id !in owner.entries) { "IdGenerator returned an existing item ID" }
            owner.entries[item.id] = Entry(item)
            owner.submissionIds[key] = item.id
            // ITEM-01 is a single-item response too (B7): its deletion impact rides along.
            ClientResult.Success(single(owner, item))
        }
    }

    suspend fun get(id: String, control: Boolean = false): ClientResult<WishlistItem> = request(ApiId.ITEM_03, control = control) { owner ->
        val key = canonicalUuidOrNull(id) ?: return@request invalidItemId()
        val item = owner.entries[key]?.item
        if (item == null || item.lifecycleStatus == LifecycleStatus.DELETED) notFound()
        else ClientResult.Success(single(owner, item))
    }

    /** Initializes the current owner's demo namespace once, preserving subsequent edits/replays. */
    suspend fun seed(data: BoardSeedData): ClientResult<Unit> = request(null) { owner ->
        if (owner.seeded) return@request ClientResult.Success(Unit)
        // Store keys use the same canonical form as every lookup; reject before any partial write.
        val items = (data.items + data.homeItems).map { item ->
            val id = canonicalUuidOrNull(item.id) ?: return@request invalidItemId()
            val key = canonicalUuidOrNull(item.clientSubmissionId)
                ?: return@request failure(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
            item.copy(id = id, clientSubmissionId = key)
        }
        data.categories.filter { it.kind == "CUSTOM" }.forEach { custom ->
            val id = canonicalUuidOrNull(custom.id) ?: return@request failure(ErrorKind.VALIDATION)
            val parent = custom.parentId ?: return@request failure(ErrorKind.VALIDATION)
            val (description, examples) = BoardSeeds.customText[custom.name] ?: (null to emptyList())
            owner.customs += FakeCustom(id, parent, custom.name, description, examples, custom.version ?: 1, nextCustomOrder(owner, parent))
        }
        data.purposes.forEach { p -> owner.purposeRows[p.id] = PurposeDetail(p.id, p.name, p.description, p.colorKey, p.iconKey,
            0, 1, p.version, data.purposeActivities.getValue(p.id), p.createdAt, p.updatedAt, emptySet()) }
        owner.firstSeedLeaf = data.categories.firstOrNull { it.parentId != null }?.id
        val displayed = items.map { item ->
            if (item.purpose.id == null) item else item.copy(purpose = purpose(owner, item.purpose.id, item.purpose.source))
        }
        displayed.forEach { item ->
            if (item.id !in owner.entries && item.clientSubmissionId !in owner.submissionIds) {
                owner.entries[item.id] = Entry(withPolicy(item), heldAnalysis = item.analysis.status == AnalysisStatus.PROCESSING)
                owner.submissionIds[item.clientSubmissionId] = item.id
            }
        }
        owner.seeded = true
        ClientResult.Success(Unit)
    }
    /** C2 seed-shaped flat list (groups, public leaves, live customs); the C5 screens use [catalog]. */
    suspend fun categories(): ClientResult<List<Category>> = request(ApiId.CAT_01) { owner ->
        ClientResult.Success(FakeTaxonomy.groups.flatMap { group ->
            listOf(Category(group.id, group.name)) +
                FakeTaxonomy.leavesOf(group.id).map { Category(it.id, it.name, group.id, "PUBLIC") } +
                owner.customs.filter { it.parentId == group.id && !it.deleted }.map { Category(it.id, it.name, group.id, "CUSTOM", it.version) }
        })
    }
    suspend fun firstSeedLeaf(): ClientResult<String?> = request(null) { ClientResult.Success(it.firstSeedLeaf) }
    suspend fun purposes(): ClientResult<List<Purpose>> = request(ApiId.PUR_01) { owner ->
        ClientResult.Success(owner.purposeRows.values.map { Purpose(it.id, it.name, it.description, it.colorKey, it.iconKey, it.version, it.createdAt, it.updatedAt) })
    }
    suspend fun items(categoryId: String?, purposeId: String?): ClientResult<List<WishlistItem>> = request(ApiId.ITEM_02) { owner ->
        ClientResult.Success(owner.entries.values.map { present(owner, it.item) }.filter {
            isListEligible(it) && (categoryId == null || it.category.id == categoryId) &&
                (purposeId == null || it.purpose.id == purposeId)
        }.sortedWith(compareByDescending<WishlistItem> { it.createdAt }.thenByDescending { it.id }))
    }

    /**
     * Applies a final analysis like the server's AnalysisResultRepository: USER values and a
     * CONFIRMED/DEFERRED review survive, READY overwrites AI metadata, other outcomes only fill gaps.
     */
    suspend fun completeAnalysis(id: String, analysisGeneration: Int, result: AnalysisOutcome): ClientResult<Unit> =
        request(null) { owner -> applyAnalysis(owner, id, analysisGeneration, result) }

    /**
     * Completes, through the same rules as [completeAnalysis], every ACTIVE PROCESSING item of the
     * current owner created at least [minAge] before [now]. There is no timer: the caller decides
     * when (DEBUG refresh). Returns how many items were completed; an invalid outcome skips its item.
     * Seeded PROCESSING items (the board's analyzing card) are never completed this way.
     */
    suspend fun completeDueAnalyses(
        now: Instant,
        minAge: Duration,
        outcome: (WishlistItem) -> AnalysisOutcome,
    ): ClientResult<Int> = request(null) { owner ->
        val due = owner.entries.values.filter {
            !it.heldAnalysis && it.item.lifecycleStatus == LifecycleStatus.ACTIVE && it.item.analysis.status == AnalysisStatus.PROCESSING &&
                now - it.item.createdAt >= minAge
        }
        ClientResult.Success(due.count { entry ->
            applyAnalysis(owner, entry.item.id, entry.analysisGeneration, outcome(entry.item)) is ClientResult.Success
        })
    }

    /**
     * DEBUG control: an ACTIVE item's analysis becomes FAILED_RETRYABLE (other fields kept, policy
     * recomputed, version + 1) so ITEM-06 can run on it. A running analysis is superseded (generation
     * + 1). Bypasses injections like the other controls. A DELETED item is NOT_FOUND; a manual
     * completion is kept, so REANALYZE stays disallowed for such an item.
     */
    suspend fun makeReanalyzable(id: String): ClientResult<Unit> = request(null) { owner ->
        val entry = owner.entry(id) ?: return@request missing(id)
        if (entry.item.lifecycleStatus != LifecycleStatus.ACTIVE) return@request notFound()
        entry.analysisGeneration += 1
        entry.item = next(entry.item.copy(analysis = ItemAnalysis(AnalysisStatus.FAILED_RETRYABLE)))
        ClientResult.Success(Unit)
    }

    private fun applyAnalysis(owner: OwnerStore, id: String, analysisGeneration: Int, result: AnalysisOutcome): ClientResult<Unit> {
        val entry = owner.entry(id) ?: return missing(id)
        val item = entry.item
        if (entry.analysisGeneration != analysisGeneration || item.lifecycleStatus != LifecycleStatus.ACTIVE ||
            item.analysis.status != AnalysisStatus.PROCESSING) return ClientResult.Success(Unit)
        if (result.status == AnalysisStatus.PROCESSING || result.status == AnalysisStatus.UNKNOWN ||
            (result.categoryId != null && result.missingReason != null)) return failure(ErrorKind.VALIDATION)

        val reviewSettled = item.reviewStatus == ReviewStatus.CONFIRMED || item.reviewStatus == ReviewStatus.DEFERRED
        val userCategory = item.category.source == ValueSource.USER
        val applyCategory = result.categoryId != null && !reviewSettled && !userCategory
        val categoryId = if (applyCategory) result.categoryId else item.category.id
        if (result.status == AnalysisStatus.READY && categoryId.isNullOrBlank()) return failure(ErrorKind.VALIDATION)
        val complete = result.status == AnalysisStatus.READY

        val userName = item.product.nameSource == ValueSource.USER
        val existingName = item.product.name
        val name = when {
            userName -> existingName
            complete -> result.name ?: existingName
            else -> existingName ?: result.name
        }
        val nameSource = if (!userName && result.name != null && (complete || existingName == null)) ValueSource.AI
            else item.product.nameSource
        val categorySource = if (applyCategory) ValueSource.AI else item.category.source
        val missingReason = when {
            categoryId != null -> null
            userCategory && item.category.missingReason != null -> item.category.missingReason
            else -> result.missingReason ?: CategoryMissingReason.EXTRACTION_UNRESOLVED
        }
        val unconfirmedAiCategory = categorySource == ValueSource.AI && (applyCategory || item.reviewStatus == ReviewStatus.PENDING)
        val review = when {
            reviewSettled -> item.reviewStatus
            !categoryId.isNullOrBlank() && !name.isNullOrBlank() && unconfirmedAiCategory -> ReviewStatus.PENDING
            else -> ReviewStatus.NOT_REQUIRED
        }
        val category = if (applyCategory) category(owner, categoryId, ValueSource.AI)
            else item.category.copy(missingReason = missingReason)
        entry.item = next(item.copy(
            product = item.product.copy(name = name, nameSource = nameSource),
            category = category,
            analysis = ItemAnalysis(result.status, if (complete) null else result.failureCode),
            reviewStatus = review,
        ))
        return ClientResult.Success(Unit)
    }

    // ---- B7 ITEM-04~08: the server's check order (id 400 -> body 422 -> 404 -> version 409 -> state 409 ->
    // changed text 422 -> changed references 409 category/purpose/media -> 429). ----

    /** The B7 user changes shared by ITEM-04/07/08 (server `ItemChanges`). */
    private class Changes(
        val name: Change<String> = Change.Keep, val brand: Change<String> = Change.Keep, val category: Change<String> = Change.Keep,
        val purpose: Change<String> = Change.Keep, val media: Change<String> = Change.Keep,
    )
    private sealed interface Command {
        data object Edit : Command
        data object ManualCompletion : Command
        data class Review(val decision: ReviewDecision) : Command
    }

    suspend fun editItem(
        id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot? = null, control: Boolean = false,
    ): ClientResult<WishlistItem> =
        request(ApiId.ITEM_04, expected, control) { owner ->
            if (canonicalUuidOrNull(id) == null) return@request invalidItemId()
            // A PATCH without any edit field is a structural error: no field names.
            if (edit.isEmpty) return@request invalidInput(emptySet())
            invalidBody(expectedVersion, edit.categoryId, edit.purposeId, edit.mediaId)?.let { return@request it }
            mutate(owner, id, expectedVersion, ItemAction.EDIT, Command.Edit,
                Changes(edit.name, edit.brand, edit.categoryId, edit.purposeId, edit.mediaId))
        }

    suspend fun completeManually(
        id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot? = null, control: Boolean = false,
    ): ClientResult<WishlistItem> =
        request(ApiId.ITEM_07, expected, control) { owner ->
            if (canonicalUuidOrNull(id) == null) return@request invalidItemId()
            val category = Change.Set(completion.categoryId)
            invalidBody(expectedVersion, category, completion.purposeId, completion.mediaId)?.let { return@request it }
            mutate(owner, id, expectedVersion, ItemAction.MANUAL_COMPLETE, Command.ManualCompletion,
                Changes(Change.Set(completion.name), completion.brand, category, completion.purposeId, completion.mediaId))
        }

    suspend fun decideReview(
        id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot? = null, control: Boolean = false,
    ): ClientResult<WishlistItem> =
        request(ApiId.ITEM_08, expected, control) { owner ->
            if (canonicalUuidOrNull(id) == null) return@request invalidItemId()
            invalidBody(expectedVersion, command.categoryId, command.purposeId, Change.Keep)?.let { return@request it }
            mutate(owner, id, expectedVersion, ItemAction.REVIEW, Command.Review(command.decision),
                Changes(category = command.categoryId, purpose = command.purposeId))
        }

    /** ITEM-05 (no version): ACTIVE, PROCESSING included, becomes a tombstone; deleting a tombstone again succeeds. */
    suspend fun delete(id: String, expected: SessionSnapshot? = null, control: Boolean = false): ClientResult<Unit> =
        request(ApiId.ITEM_05, expected, control) { owner ->
        if (canonicalUuidOrNull(id) == null) return@request invalidItemId()
        val entry = owner.entry(id) ?: return@request notFound()
        val item = entry.item
        if (item.lifecycleStatus == LifecycleStatus.DELETED) return@request ClientResult.Success(Unit)
        if (ItemAction.DELETE !in evaluateItem(item).allowedActions) return@request stateConflict(item)
        // A running analysis is left behind: results for a non-ACTIVE item are ignored (applyAnalysis).
        entry.item = next(item.copy(lifecycleStatus = LifecycleStatus.DELETED))
        purposeMembershipChanged(owner, item, entry.item)
        ClientResult.Success(Unit)
    }

    /**
     * ITEM-06. The key's receipt replays first (before state and limit checks): the same key for the
     * same item is that item now, for another item IDEMPOTENCY_KEY_REUSED, for a deleted one 404.
     * A new attempt needs ACTIVE + FAILED_RETRYABLE + no manual completion and the owner's budget
     * (10 starts in the last 60 seconds); it starts a new generation and keeps user values and review.
     */
    suspend fun reanalyze(
        id: String, idempotencyKey: String, expected: SessionSnapshot? = null, control: Boolean = false,
    ): ClientResult<WishlistItem> =
        request(ApiId.ITEM_06, expected, control) { owner ->
            val itemKey = canonicalUuidOrNull(id) ?: return@request invalidItemId()
            val key = canonicalUuidOrNull(idempotencyKey) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
            owner.reanalysisReceipts[key]?.let { (target, _) ->
                if (target != itemKey) return@request failure(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
                val current = owner.entries[target]?.item?.takeUnless { it.lifecycleStatus == LifecycleStatus.DELETED }
                    ?: return@request notFound()
                return@request ClientResult.Success(single(owner, current))
            }
            val entry = owner.entries[itemKey]?.takeUnless { it.item.lifecycleStatus == LifecycleStatus.DELETED }
                ?: return@request notFound()
            val item = entry.item
            if (ItemAction.REANALYZE !in evaluateItem(item).allowedActions) return@request stateConflict(item)
            val now = clock.now()
            val recent = owner.reanalysisReceipts.values.map { it.second }.filter { now - it < REANALYSIS_WINDOW }
            if (recent.size >= REANALYSIS_PER_WINDOW) {
                val wait = (recent.min() + REANALYSIS_WINDOW - now).inWholeNanoseconds
                return@request ClientResult.Failure(ClientError(ErrorKind.RATE_LIMITED, "WISHLIST_ITEM_REANALYSIS_RATE_LIMITED",
                    retryAfterSeconds = maxOf(1L, (wait + 999_999_999) / 1_000_000_000)))
            }
            entry.analysisGeneration += 1
            entry.item = next(item.copy(analysis = ItemAnalysis(AnalysisStatus.PROCESSING)))
            owner.reanalysisReceipts[key] = itemKey to now
            ClientResult.Success(single(owner, entry.item))
        }

    /** Body value errors (server parser): a nonpositive version and malformed category/purpose/media IDs, all at once. */
    private fun invalidBody(expectedVersion: Int, category: Change<String>, purpose: Change<String>, media: Change<String>): ClientResult.Failure? {
        val fields = mutableSetOf<String>()
        if (expectedVersion <= 0) fields += "expectedVersion"
        (category as? Change.Set)?.value?.let { if (FakeTaxonomy.leaf(it) == null && canonicalUuidOrNull(it) == null) fields += "categoryId" }
        (purpose as? Change.Set)?.value?.let { if (canonicalUuidOrNull(it) == null) fields += "purposeId" }
        (media as? Change.Set)?.value?.let { if (canonicalUuidOrNull(it) == null) fields += "mediaId" }
        return if (fields.isEmpty()) null else invalidInput(fields)
    }

    /** Server `ItemMutationService.mutate` on the owner's locked row. */
    private fun mutate(owner: OwnerStore, id: String, expectedVersion: Int, required: ItemAction, command: Command, changes: Changes): ClientResult<WishlistItem> {
        val entry = owner.entry(id)?.takeUnless { it.item.lifecycleStatus == LifecycleStatus.DELETED } ?: return notFound()
        val item = entry.item
        if (item.version != expectedVersion) return failure(ErrorKind.CONFLICT, "WISHLIST_ITEM_VERSION_CONFLICT", currentVersion = item.version)
        if (required !in evaluateItem(item).allowedActions) return stateConflict(item)
        val plan = plan(owner, item, changes, command, entry.analysisImageUrl)
        val invalidText = plan.textFields.filterTo(mutableSetOf()) { field ->
            !validItemText(if (field == "name") plan.next.product.name else plan.next.product.brand)
        }
        if (invalidText.isNotEmpty()) return invalidInput(invalidText)
        plan.categoryToCheck?.let { if (FakeTaxonomy.leaf(it) == null && owner.custom(it) == null) return failure(ErrorKind.CONFLICT, "CATEGORY_NOT_AVAILABLE") }
        plan.purposeToCheck?.let { if (it !in owner.purposeRows) return failure(ErrorKind.CONFLICT, "PURPOSE_NOT_AVAILABLE") }
        // Server `validateReferences`: the owner's READY media that no other live item uses.
        plan.mediaToLink?.let { id ->
            val usedByOther = owner.entries.values.any {
                it.item.id != item.id && it.item.lifecycleStatus != LifecycleStatus.DELETED && it.item.product.imageMediaId == id
            }
            if (owner.media[id]?.status != FakeMediaStatus.READY || usedByOther) return failure(ErrorKind.CONFLICT, "MEDIA_NOT_AVAILABLE")
        }
        // Manual completion always records its time, even over values a prior edit already stored.
        if (plan.next == item && command != Command.ManualCompletion) return ClientResult.Success(single(owner, item))
        val written = if (command == Command.ManualCompletion) plan.next.copy(manualCompletionAt = clock.now()) else plan.next
        entry.item = next(written)
        purposeMembershipChanged(owner, item, entry.item)
        return ClientResult.Success(single(owner, entry.item))
    }

    private class Plan(val next: WishlistItem, val textFields: Set<String>, val categoryToCheck: String?, val purposeToCheck: String?, val mediaToLink: String?)

    /**
     * Server `ItemChangePlan`: only values that differ from the stored ones change (USER source) and are
     * checked. Purpose Clear on an unassigned/AI purpose records "no purpose" as the user's (USER).
     * Manual completion records name and category as USER even when unchanged.
     */
    private fun plan(owner: OwnerStore, item: WishlistItem, changes: Changes, command: Command, analysisImageUrl: String?): Plan {
        val forceUser = command == Command.ManualCompletion
        var next = item
        val text = mutableSetOf<String>()
        (changes.name as? Change.Set)?.value?.let { name ->
            if (name != item.product.name) text += "name"
            if (name != item.product.name || forceUser) next = next.copy(product = next.product.copy(name = name, nameSource = ValueSource.USER))
        }
        val brand = when (val change = changes.brand) { Change.Keep -> item.product.brand; is Change.Set -> change.value; Change.Clear -> null }
        if (brand != item.product.brand) {
            if (brand != null) text += "brand"
            next = next.copy(product = next.product.copy(brand = brand))
        }
        var categoryToCheck: String? = null
        var categoryChanged = false
        (changes.category as? Change.Set)?.value?.let { raw ->
            val target = canonicalUuidOrNull(raw) ?: raw
            val same = item.category.id == target
            if (!same) { categoryToCheck = target; categoryChanged = true }
            if (!same || forceUser) next = next.copy(category = category(owner, target, ValueSource.USER))
        }
        var purposeToCheck: String? = null
        var purposeChanged = false
        if (changes.purpose != Change.Keep) {
            val target = (changes.purpose as? Change.Set)?.value?.let { canonicalUuidOrNull(it) ?: it }
            if (target != item.purpose.id || (target == null && item.purpose.source != ValueSource.USER)) {
                if (target != item.purpose.id) purposeToCheck = target
                purposeChanged = true
                next = next.copy(purpose = target?.let { purpose(owner, it, ValueSource.USER) } ?: ItemPurpose(null, ValueSource.USER))
            }
        }
        // A linked photo shows its display URL; clearing it goes back to the analysis image (server view mapper).
        var mediaToLink: String? = null
        if (changes.media != Change.Keep) {
            val target = (changes.media as? Change.Set)?.value?.let { canonicalUuidOrNull(it) ?: it }
            if (target != item.product.imageMediaId) {
                mediaToLink = target
                next = next.copy(product = if (target != null) {
                    next.product.copy(imageUrl = fakeDisplayUrl(target), imageMediaId = target, imageSource = ValueSource.USER)
                } else {
                    next.product.copy(imageUrl = analysisImageUrl, imageMediaId = null,
                        imageSource = if (analysisImageUrl == null) null else ValueSource.AI)
                })
            }
        }
        val review = when (command) {
            Command.Edit -> if (categoryChanged || purposeChanged) reviewAfterEdit(next) else next.reviewStatus
            Command.ManualCompletion -> ReviewStatus.CONFIRMED
            is Command.Review -> if (command.decision == ReviewDecision.CONFIRM) ReviewStatus.CONFIRMED else ReviewStatus.DEFERRED
        }
        return Plan(next.copy(reviewStatus = review), text, categoryToCheck, purposeToCheck, mediaToLink)
    }

    /** B7 decision 3: a PENDING/DEFERRED item is confirmed once no AI category or AI purpose connection remains. */
    private fun reviewAfterEdit(item: WishlistItem): ReviewStatus {
        if (item.reviewStatus != ReviewStatus.PENDING && item.reviewStatus != ReviewStatus.DEFERRED) return item.reviewStatus
        val aiCategory = item.category.source == ValueSource.AI && item.category.id != null
        val aiPurpose = item.purpose.source == ValueSource.AI && item.purpose.id != null
        return if (aiCategory || aiPurpose) item.reviewStatus else ReviewStatus.CONFIRMED
    }

    /** Server `ItemTextRules`: 1~200 code points, one line, no invisible direction controls, not blank. */
    private fun validItemText(text: String?): Boolean = text != null && app.wishlist.shared.domain.ItemDraftRules.isValidText(text)

    /** A single-item response (ITEM-03/04/06/07/08): the card representation plus its deletion impact. */
    private fun single(owner: OwnerStore, item: WishlistItem): WishlistItem = present(owner, item).copy(deletionImpact = deletionImpact(owner, item))

    /** Server `DeletionImpacts.read`: null unless ACTIVE; the purpose's ACTIVE candidates, this item included. */
    private fun deletionImpact(owner: OwnerStore, item: WishlistItem): DeletionImpact? {
        if (item.lifecycleStatus != LifecycleStatus.ACTIVE) return null
        val id = item.purpose.id ?: return DeletionImpact(null)
        val row = owner.purposeRows[id] ?: return DeletionImpact(null)
        val count = purposeItems(owner, id).size
        return DeletionImpact(PurposeImpact(id, row.name, count, count - 1))
    }

    private fun stateConflict(item: WishlistItem) = failure(ErrorKind.CONFLICT, "WISHLIST_ITEM_STATE_CONFLICT", currentVersion = item.version)
    private fun invalidInput(fields: Set<String>) = failure(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_INPUT", fields = fields)

    /** PUR-01 SELECT rows: every ACTIVE purpose (at most 30) in activity order, UI style keys. */
    suspend fun purposeOptions(): ClientResult<List<PurposeOption>> = request(ApiId.PUR_01) { owner ->
        ClientResult.Success(owner.purposeRows.values.sortedWith(compareByDescending<PurposeDetail> { it.activity.at }.thenByDescending { it.id })
            .map { PurposeOption(it.id, it.name, it.colorKey, it.iconKey, it.version) })
    }

    /** Like the server's B3 PurposeDto: display fields from the owner's purpose, keys in wire form (`CORAL`, `MUSIC`). */
    private fun purpose(owner: OwnerStore, id: String, source: ValueSource): ItemPurpose {
        val definition = owner.purposeRows[id]
        return ItemPurpose(id, source, definition?.name,
            definition?.colorKey?.let { PurposeStyleKeys.colorToWire(it) ?: it },
            definition?.iconKey?.let { PurposeStyleKeys.iconToWire(it) ?: it })
    }
    private fun category(owner: OwnerStore, id: String?, source: ValueSource): ItemCategory =
        displayed(owner, ItemCategory(id, source))

    /** Like the server's B2 mapper: name/parentId/kind come from the current row (a renamed custom shows its new name). */
    private fun displayed(owner: OwnerStore, category: ItemCategory): ItemCategory {
        val id = category.id ?: return category.copy(name = null, parentId = null, kind = null)
        FakeTaxonomy.leaf(id)?.let { return category.copy(name = it.name, parentId = it.groupId, kind = "PUBLIC") }
        val custom = owner.custom(id) ?: return category
        return category.copy(id = custom.id, name = custom.name, parentId = custom.parentId, kind = "CUSTOM")
    }
    private fun present(owner: OwnerStore, item: WishlistItem): WishlistItem = item.copy(category = displayed(owner, item.category),
        purpose = item.purpose.id?.let { purpose(owner, it, item.purpose.source) } ?: item.purpose)
    // ---- B2 CAT-01~04 and B4 ITEM-02 (category scope) ----

    /** Server `WishlistReadPredicates.categoryVisible`: ACTIVE with a non-blank name. */
    private fun visible(item: WishlistItem) = item.lifecycleStatus == LifecycleStatus.ACTIVE && !item.product.name.isNullOrBlank()

    private fun counts(owner: OwnerStore): Map<String, Int> =
        owner.entries.values.map { it.item }.filter(::visible).mapNotNull { it.category.id }.groupingBy { it }.eachCount()

    private fun nextCustomOrder(owner: OwnerStore, parent: String): Int =
        owner.customs.filter { it.parentId == parent }.maxOfOrNull { it.order + 1 } ?: FakeTaxonomy.leavesOf(parent).size

    private fun detail(owner: OwnerStore, custom: FakeCustom) = CustomCategoryDetail(
        custom.id, custom.name, custom.parentId, custom.description, custom.examples, counts(owner)[custom.id] ?: 0, custom.version)

    private fun liveCustomCount(owner: OwnerStore) = owner.customs.count { !it.deleted }

    suspend fun catalog(scope: CategoryScope, parentId: String?): ClientResult<CategoryCatalog> = request(ApiId.CAT_01) { owner ->
        if (parentId != null && FakeTaxonomy.group(parentId) == null)
            return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_PARENT", fields = setOf("parentId"))
        val counts = counts(owner)
        val groups = FakeTaxonomy.groups.filter { parentId == null || it.id == parentId }.mapNotNull { group ->
            val public = FakeTaxonomy.leavesOf(group.id).map {
                CategoryEntry(it.id, it.name, group.id, CategoryKind.PUBLIC, "PUBLIC", it.order, counts[it.id] ?: 0)
            }
            val personal = owner.customs.filter { it.parentId == group.id && !it.deleted }.sortedBy { it.order }.map {
                CategoryEntry(it.id, it.name, group.id, CategoryKind.CUSTOM, "CUSTOM", it.order, counts[it.id] ?: 0)
            }
            val entries = (public + personal).filter { scope == CategoryScope.SELECT || it.kind == CategoryKind.CUSTOM || it.itemCount > 0 }
            if (scope == CategoryScope.BROWSE && entries.isEmpty()) null
            else CategoryGroup(group.id, group.name, group.order, entries.sumOf { it.itemCount }, entries)
        }
        ClientResult.Success(CategoryCatalog(scope, FakeTaxonomy.VERSION, groups, liveCustomCount(owner), CUSTOM_LIMIT))
    }

    suspend fun customCategory(id: String, control: Boolean = false): ClientResult<CustomCategoryDetail> =
        request(ApiId.CAT_02, control = control) { owner ->
        if (canonicalUuidOrNull(id) == null) return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_ID")
        val custom = owner.custom(id) ?: return@request categoryNotFound()
        ClientResult.Success(detail(owner, custom))
    }

    /** Server `CategoryService.create` order: input → receipt (replay) → rate → limit → duplicate. */
    suspend fun createCategory(command: CategoryCommand, idempotencyKey: String): ClientResult<CategoryCreated> = request(ApiId.CAT_03) { owner ->
        val key = canonicalUuidOrNull(idempotencyKey) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
        if (FakeTaxonomy.group(command.parentId) == null)
            return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_PARENT", fields = setOf("parentId"))
        val invalid = CategoryInputRules.validate(command)
        if (invalid.isNotEmpty()) return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_INPUT", fields = invalid)
        owner.receipts[key]?.let { receipt ->
            if (receipt.command != command) return@request failure(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
            val row = owner.custom(receipt.customId) ?: return@request failure(ErrorKind.CONFLICT, "CATEGORY_NOT_AVAILABLE")
            return@request ClientResult.Success(CategoryCreated(detail(owner, row), liveCustomCount(owner), CUSTOM_LIMIT))
        }
        val now = clock.now()
        val recent = owner.creations.filter { now - it < CREATE_WINDOW }
        if (recent.size >= CREATE_PER_WINDOW) {
            val wait = (recent.min() + CREATE_WINDOW - now).inWholeMilliseconds
            return@request ClientResult.Failure(ClientError(ErrorKind.RATE_LIMITED, "CATEGORY_CREATE_RATE_LIMITED",
                retryAfterSeconds = maxOf(1L, (wait + 999) / 1000)))
        }
        if (liveCustomCount(owner) >= CUSTOM_LIMIT) return@request failure(ErrorKind.CONFLICT, "CATEGORY_LIMIT_REACHED")
        if (duplicate(owner, command.parentId, command.name, null))
            return@request failure(ErrorKind.CONFLICT, "CATEGORY_NAME_DUPLICATE", fields = setOf("name"))
        val custom = FakeCustom(Uuid.parse(ids.newId()).toString(), command.parentId, command.name, command.description,
            command.examples, 1, nextCustomOrder(owner, command.parentId))
        owner.customs += custom
        owner.receipts[key] = FakeReceipt(command, custom.id)
        owner.creations += now
        ClientResult.Success(CategoryCreated(detail(owner, custom), liveCustomCount(owner), CUSTOM_LIMIT))
    }

    /** Server `CategoryService.patch` order: found → version → any change → input → no-op → duplicate. */
    suspend fun updateCategory(id: String, expectedVersion: Int, patch: CategoryPatch, control: Boolean = false): ClientResult<CustomCategoryDetail> =
        request(ApiId.CAT_04, control = control) { owner ->
        if (canonicalUuidOrNull(id) == null) return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_ID")
        val custom = owner.custom(id) ?: return@request categoryNotFound()
        if (custom.version != expectedVersion)
            return@request failure(ErrorKind.CONFLICT, "CATEGORY_VERSION_CONFLICT", currentVersion = custom.version)
        if (patch.isEmpty || expectedVersion <= 0) return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_INPUT")
        val name = patch.name ?: custom.name
        val description = when (val change = patch.description) {
            DescriptionChange.Keep -> custom.description
            is DescriptionChange.Set -> change.value
        }
        val examples = patch.examples ?: custom.examples
        val invalid = CategoryInputRules.validate(CategoryCommand(custom.parentId, name, description, examples))
        if (invalid.isNotEmpty()) return@request failure(ErrorKind.VALIDATION, "INVALID_CATEGORY_INPUT", fields = invalid)
        if (name == custom.name && description == custom.description && examples == custom.examples)
            return@request ClientResult.Success(detail(owner, custom))
        if (duplicate(owner, custom.parentId, name, custom.id))
            return@request failure(ErrorKind.CONFLICT, "CATEGORY_NAME_DUPLICATE", fields = setOf("name"))
        custom.name = name
        custom.description = description
        custom.examples = examples
        custom.version += 1
        ClientResult.Success(detail(owner, custom))
    }

    private fun duplicate(owner: OwnerStore, parent: String, name: String, exceptId: String?): Boolean {
        val key = CategoryInputRules.normalizedKey(name)
        return owner.customs.any { !it.deleted && it.parentId == parent && it.id != exceptId && CategoryInputRules.normalizedKey(it.name) == key }
    }

    /** ITEM-02 category scope: newest first (`createdAt DESC, id DESC`), keyset page or anchor window. */
    suspend fun itemsByCategory(categoryId: String, cursor: String?, limit: Int): ClientResult<ItemPage> =
        itemsByCategory(categoryId, cursor, limit, anchor = null, before = 0, after = 0)

    suspend fun itemsByCategoryAround(categoryId: String, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        itemsByCategory(categoryId, cursor = null, limit = null, anchor, before, after)

    private suspend fun itemsByCategory(categoryId: String, cursor: String?, limit: Int?, anchor: String?, before: Int, after: Int) =
        request(ApiId.ITEM_02) { owner ->
            if (!validWindowQuery(limit, anchor, before, after)) return@request failure(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_QUERY")
            val known = FakeTaxonomy.leaf(categoryId) != null || owner.custom(categoryId) != null
            if (!known) return@request if (canonicalUuidOrNull(categoryId) != null) categoryNotFound()
                else failure(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_QUERY")
            val key = canonicalUuidOrNull(categoryId) ?: categoryId
            val all = owner.entries.values.map { it.item }.filter { visible(it) && it.category.id == key }
                .sortedWith(compareByDescending<WishlistItem> { it.createdAt }.thenByDescending { it.id })
            // Tokens are scoped to owner + category (another scope's token is a cursor error).
            itemPage(owner, all, "fake2:${session.state.value.accountId}:$key:", cursor, limit, anchor, before, after)
        }

    /** One ITEM-02/HOME-02 slice of [all] (already in scope order) as an [ItemPage] with per-card anchors. */
    private fun itemPage(owner: OwnerStore, all: List<WishlistItem>, prefix: String, cursor: String?, limit: Int?,
                         anchor: String?, before: Int, after: Int,
                         queryCode: String = "INVALID_WISHLIST_ITEM_QUERY", cursorCode: String = "INVALID_WISHLIST_ITEM_CURSOR"): ClientResult<ItemPage> =
        when (val window = fakeWindow(all, { it.createdAt to it.id }, prefix, cursor, limit, anchor, before, after, queryCode, cursorCode)) {
            is ClientResult.Failure -> window
            is ClientResult.Success -> window.value.let { w ->
                ClientResult.Success(ItemPage(w.items.map { present(owner, it) }, all.size, w.nextCursor, w.previousCursor,
                    w.items.associate { it.id to w.anchorOf(it) }, w.anchor))
            }
        }

    /** DEBUG/test control: puts a finished item as is (policy applied); replaces one with the same id. */
    suspend fun putItem(item: WishlistItem): ClientResult<WishlistItem> = request(null) { owner ->
        val id = canonicalUuidOrNull(item.id) ?: return@request invalidItemId()
        val stored = withPolicy(item.copy(id = id, category = displayed(owner, item.category)))
        val previous = owner.entries[id]?.item
        owner.entries[id] = Entry(stored)
        purposeMembershipChanged(owner, previous, stored)
        owner.submissionIds[stored.clientSubmissionId] = id
        ClientResult.Success(stored)
    }

    // ---- B3 PUR-01~04; membership and ITEM-02 use every ACTIVE item, including unnamed ones. ----
    private fun purposeItems(owner: OwnerStore, id: String) = owner.entries.values.map { it.item }
        .filter { it.lifecycleStatus == LifecycleStatus.ACTIVE && it.purpose.id == id }
        .sortedWith(compareByDescending<WishlistItem> { it.createdAt }.thenByDescending { it.id })

    private fun purposeView(owner: OwnerStore, row: PurposeDetail): PurposeDetail {
        val count = purposeItems(owner, row.id).size
        return row.copy(candidateCount = count, allowedActions = buildSet {
            add("EDIT"); add("DELETE"); add("ADD_CANDIDATES"); if (count > 0) add("ARCHIVE")
        })
    }

    private fun purposeMembershipChanged(owner: OwnerStore, before: WishlistItem?, after: WishlistItem) {
        val oldId = before?.takeIf { it.lifecycleStatus == LifecycleStatus.ACTIVE }?.purpose?.id
        val newId = after.takeIf { it.lifecycleStatus == LifecycleStatus.ACTIVE }?.purpose?.id
        if (oldId == newId) return
        oldId?.let { id -> owner.purposeRows[id]?.let { row -> owner.purposeRows[id] = row.copy(membershipVersion = row.membershipVersion + 1) } }
        newId?.let { id -> owner.purposeRows[id]?.let { row -> owner.purposeRows[id] = row.copy(
            membershipVersion = row.membershipVersion + 1, activity = PurposeActivity(clock.now(), "CANDIDATE_ADDED")) } }
    }

    /** PUR-01 summary rows (activity DESC, id DESC); HOME-01 recentPurposes is their first three. */
    private fun purposeSummaries(owner: OwnerStore): List<PurposeSummary> =
        owner.purposeRows.values.sortedWith(compareByDescending<PurposeDetail> { it.activity.at }.thenByDescending { it.id }).map { row ->
            val candidates = purposeItems(owner, row.id)
            PurposeSummary(row.id, row.name, row.description, row.colorKey, row.iconKey, row.version, candidates.size,
                row.activity, candidates.take(4).map { PurposePreview(it.id, it.product.imageUrl) })
        }

    suspend fun purposeSummary(): ClientResult<PurposeCatalog> = request(ApiId.PUR_01) { owner ->
        val rows = purposeSummaries(owner)
        ClientResult.Success(PurposeCatalog(rows, rows.size, 30, ArchiveSummary(0, emptyList())))
    }

    suspend fun purposeDetail(id: String): ClientResult<PurposeDetail> = request(ApiId.PUR_03) { owner ->
        val key = canonicalUuidOrNull(id) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_PURPOSE_ID")
        val row = owner.purposeRows[key] ?: return@request purposeNotFound()
        ClientResult.Success(purposeView(owner, row))
    }

    suspend fun createPurpose(command: PurposeCommand, idempotencyKey: String): ClientResult<PurposeCreated> = request(ApiId.PUR_02) { owner ->
        val key = canonicalUuidOrNull(idempotencyKey) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
        val invalid = PurposeInputRules.validate(command)
        if (invalid.isNotEmpty()) return@request failure(ErrorKind.VALIDATION, "INVALID_PURPOSE_INPUT", fields = invalid)
        owner.purposeReceipts[key]?.let { (original, id) ->
            if (original != command) return@request failure(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
            val row = owner.purposeRows[id] ?: return@request failure(ErrorKind.CONFLICT, "PURPOSE_NOT_AVAILABLE")
            return@request ClientResult.Success(PurposeCreated(purposeView(owner, row), owner.purposeRows.size, 30))
        }
        val now = clock.now()
        val recent = owner.purposeCreations.filter { now - it < CREATE_WINDOW }
        if (recent.size >= 10) {
            val wait = (recent.min() + CREATE_WINDOW - now).inWholeNanoseconds
            return@request ClientResult.Failure(ClientError(ErrorKind.RATE_LIMITED, "PURPOSE_CREATE_RATE_LIMITED", retryAfterSeconds = maxOf(1L, (wait + 999_999_999) / 1_000_000_000)))
        }
        if (owner.purposeRows.size >= 30) return@request failure(ErrorKind.CONFLICT, "PURPOSE_LIMIT_REACHED")
        val id = Uuid.parse(ids.newId()).toString()
        check(id !in owner.purposeRows) { "IdGenerator returned an existing purpose ID" }
        val row = PurposeDetail(id, command.name, command.description, command.colorKey, command.iconKey,
            0, 1, 1, PurposeActivity(now, "CREATED"), now, now, emptySet())
        owner.purposeRows[id] = row
        owner.purposeReceipts[key] = command to id
        owner.purposeCreations += now
        ClientResult.Success(PurposeCreated(purposeView(owner, row), owner.purposeRows.size, 30))
    }

    suspend fun updatePurpose(id: String, expectedVersion: Int, patch: PurposePatch): ClientResult<PurposeDetail> = request(ApiId.PUR_04) { owner ->
        val key = canonicalUuidOrNull(id) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_PURPOSE_ID")
        val row = owner.purposeRows[key] ?: return@request purposeNotFound()
        if (expectedVersion <= 0 || patch.isEmpty) return@request failure(ErrorKind.VALIDATION, "INVALID_PURPOSE_INPUT")
        if (row.version != expectedVersion) return@request failure(ErrorKind.CONFLICT, "PURPOSE_VERSION_CONFLICT", currentVersion = row.version)
        val description = when (val change = patch.description) { DescriptionChange.Keep -> row.description; is DescriptionChange.Set -> change.value }
        val command = PurposeCommand(patch.name ?: row.name, description, patch.colorKey ?: row.colorKey, patch.iconKey ?: row.iconKey)
        val invalid = PurposeInputRules.validate(command)
        if (invalid.isNotEmpty()) return@request failure(ErrorKind.VALIDATION, "INVALID_PURPOSE_INPUT", fields = invalid)
        val changed = command != PurposeCommand(row.name, row.description, row.colorKey, row.iconKey)
        val updated = if (!changed) row else row.copy(name = command.name, description = command.description, colorKey = command.colorKey,
            iconKey = command.iconKey, version = row.version + 1, updatedAt = clock.now())
        owner.purposeRows[key] = updated
        ClientResult.Success(purposeView(owner, updated))
    }

    suspend fun itemsByPurpose(purposeId: String, cursor: String?, limit: Int): ClientResult<ItemPage> =
        itemsByPurpose(purposeId, cursor, limit, anchor = null, before = 0, after = 0)

    suspend fun itemsByPurposeAround(purposeId: String, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        itemsByPurpose(purposeId, cursor = null, limit = null, anchor, before, after)

    private suspend fun itemsByPurpose(purposeId: String, cursor: String?, limit: Int?, anchor: String?, before: Int, after: Int) =
        request(ApiId.ITEM_02) { owner ->
            if (!validWindowQuery(limit, anchor, before, after)) return@request failure(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_QUERY")
            val key = canonicalUuidOrNull(purposeId) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_QUERY")
            if (key !in owner.purposeRows) return@request purposeNotFound()
            // Tokens are scoped to owner + purpose and preserve sub-millisecond order.
            itemPage(owner, purposeItems(owner, key), "fake-purpose:${session.state.value.accountId}:$key:", cursor, limit, anchor, before, after)
        }

    private fun purposeNotFound() = failure(ErrorKind.NOT_FOUND, "PURPOSE_NOT_FOUND")

    // ---- B4 HOME-01/02: groups are the server's homeGroupFor(requiredAction) over ACTIVE items. ----
    private fun homeItems(owner: OwnerStore, group: HomeActionGroup) = owner.entries.values.map { it.item }
        .filter { it.lifecycleStatus == LifecycleStatus.ACTIVE && homeActionGroup(it.requiredAction) == group }
        .sortedWith(compareByDescending<WishlistItem> { it.createdAt }.thenByDescending { it.id })

    /** HOME-02 tokens are scoped to owner + group, so another group's token is a cursor error. */
    private fun homePrefix(group: HomeActionGroup) = "fake-home:${session.state.value.accountId}:${group.name}:"

    /** HOME-01: the three groups in fixed order (empty ones too) with four newest previews, and three recent purposes. */
    suspend fun homeSummary(): ClientResult<HomeSummary> = request(ApiId.HOME_01) { owner ->
        val groups = HomeActionGroup.entries.map { group ->
            val all = homeItems(owner, group)
            val window = when (val page = fakeWindow(all, { it.createdAt to it.id }, homePrefix(group), null, HOME_PREVIEWS, null, 0, 0)) {
                is ClientResult.Failure -> return@request page
                is ClientResult.Success -> page.value
            }
            HomeGroupSummary(group, all.size, window.items.map { HomePreview(present(owner, it), window.anchorOf(it)) })
        }
        ClientResult.Success(HomeSummary(groups, purposeSummaries(owner).take(HOME_PURPOSES)))
    }

    suspend fun homeGroup(group: HomeActionGroup, cursor: String?, limit: Int): ClientResult<ItemPage> =
        homeGroup(group, cursor, limit, anchor = null, before = 0, after = 0)

    suspend fun homeGroupAround(group: HomeActionGroup, anchor: String, before: Int, after: Int): ClientResult<ItemPage> =
        homeGroup(group, cursor = null, limit = null, anchor, before, after)

    private suspend fun homeGroup(group: HomeActionGroup, cursor: String?, limit: Int?, anchor: String?, before: Int, after: Int) =
        request(ApiId.HOME_02) { owner ->
            if (!validWindowQuery(limit, anchor, before, after)) return@request failure(ErrorKind.VALIDATION, HOME_QUERY)
            itemPage(owner, homeItems(owner, group), homePrefix(group), cursor, limit, anchor, before, after, HOME_QUERY, "INVALID_HOME_CURSOR")
        }

    private fun categoryNotFound() = failure(ErrorKind.NOT_FOUND, "CATEGORY_NOT_FOUND")

    private fun next(item: WishlistItem): WishlistItem = withPolicy(item.copy(version = item.version + 1, updatedAt = clock.now()))
    private fun withPolicy(item: WishlistItem): WishlistItem {
        val policy = evaluateItem(item)
        return item.copy(requiredAction = policy.requiredAction, allowedActions = policy.allowedActions)
    }
    private fun notFound() = failure(ErrorKind.NOT_FOUND, "WISHLIST_ITEM_NOT_FOUND")
    private fun invalidItemId() = failure(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_ID")
    private fun missing(id: String) = if (canonicalUuidOrNull(id) == null) invalidItemId() else notFound()
    private fun failure(kind: ErrorKind, code: String? = null, currentVersion: Int? = null, fields: Set<String> = emptySet()) =
        ClientResult.Failure(ClientError(kind, code, currentVersion = currentVersion, fields = fields))

    // ---- B6 MEDIA-01/02 and the signed PUT (server MediaService order). PENDING lasts 15 minutes;
    // each owner may hold 10 live PENDING intents; receipts never expire. The client never deletes
    // media: the server's cleanup of unreferenced media is not modelled. ----

    /**
     * MEDIA-01: key 400 -> body shape 422 -> receipt (other body: IDEMPOTENCY_KEY_REUSED; same body:
     * the row's answer, replayed) -> value rules 422 -> live PENDING limit 429 -> new PENDING row.
     */
    suspend fun createMediaIntent(spec: MediaUploadSpec, idempotencyKey: String, expected: SessionSnapshot? = null): ClientResult<FakeMediaIntent> =
        request(ApiId.MEDIA_01, expected) { owner ->
            val key = canonicalUuidOrNull(idempotencyKey) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_IDEMPOTENCY_KEY")
            val shape = buildSet {
                if (spec.byteSize <= 0) add("byteSize")
                if (spec.width <= 0) add("width")
                if (spec.height <= 0) add("height")
            }
            if (shape.isNotEmpty()) return@request failure(ErrorKind.VALIDATION, "INVALID_MEDIA_REQUEST", fields = shape)
            owner.mediaReceipts[key]?.let { id ->
                val row = owner.media.getValue(id)
                if (row.declared != spec) return@request failure(ErrorKind.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
                return@request mediaView(row).map { FakeMediaIntent(it, replayed = true) }
            }
            when {
                spec.contentType != JpegPhoto.CONTENT_TYPE -> return@request failure(ErrorKind.VALIDATION, "UNSUPPORTED_MEDIA_TYPE")
                spec.byteSize > JpegPhoto.MAX_BYTES -> return@request failure(ErrorKind.VALIDATION, "MEDIA_TOO_LARGE")
                spec.width > JpegPhoto.MAX_EDGE || spec.height > JpegPhoto.MAX_EDGE ->
                    return@request failure(ErrorKind.VALIDATION, "MEDIA_DIMENSIONS_EXCEEDED")
            }
            val now = clock.now()
            val live = owner.media.values.filter { it.status == FakeMediaStatus.PENDING && it.expiresAt > now }
            if (live.size >= MEDIA_PENDING_LIMIT) {
                val wait = (live.minOf { it.expiresAt } - now).inWholeNanoseconds
                return@request ClientResult.Failure(ClientError(ErrorKind.RATE_LIMITED, "MEDIA_UPLOAD_LIMIT_REACHED",
                    retryAfterSeconds = maxOf(1L, (wait + 999_999_999) / 1_000_000_000)))
            }
            val id = Uuid.parse(ids.newId()).toString()
            check(id !in mediaIndex) { "IdGenerator returned an existing media ID" }
            val row = FakeMediaRow(id, spec, now + MEDIA_UPLOAD_VALIDITY)
            owner.media[id] = row
            owner.mediaReceipts[key] = id
            mediaIndex[id] = row
            mediaView(row).map { FakeMediaIntent(it, replayed = false) }
        }

    /**
     * MEDIA-02: id 400 -> 404 (missing or another owner's) -> a settled or expired row answers as it
     * is -> no object 409 MEDIA_OBJECT_MISSING -> the server's checks over the stored object (READY,
     * or FAILED with the reason; a failed object is removed and leaves the PENDING budget).
     */
    suspend fun completeMedia(id: String, expected: SessionSnapshot? = null): ClientResult<MediaAsset> =
        request(ApiId.MEDIA_02, expected) { owner ->
            val key = canonicalUuidOrNull(id) ?: return@request failure(ErrorKind.VALIDATION, "INVALID_MEDIA_ID")
            val row = owner.media[key] ?: return@request failure(ErrorKind.NOT_FOUND, "MEDIA_NOT_FOUND")
            if (row.status != FakeMediaStatus.PENDING || row.expiresAt <= clock.now()) return@request mediaView(row)
            val stored = row.stored ?: return@request failure(ErrorKind.CONFLICT, "MEDIA_OBJECT_MISSING")
            val reason = JpegPhoto.verify(stored, row.storedContentType, row.declared.byteSize, row.declared.width, row.declared.height)
            if (reason == null) {
                row.status = FakeMediaStatus.READY
                displayObjects.update { it + (row.id to stored) }
            } else {
                row.status = FakeMediaStatus.FAILED
                row.failureReason = reason
                row.stored = null
            }
            mediaView(row)
        }

    /**
     * The signed PUT to [url] (`https://media.wishlist.invalid/upload/{id}`): no account, like object
     * storage. Unknown target 404 (NOT_FOUND), expired signature 403 (INVALID_RESPONSE), empty body
     * 400 (VALIDATION), over 5,242,880 bytes 413 (INVALID_RESPONSE), an object already there 412
     * (CONFLICT `OBJECT_EXISTS`, never overwritten).
     */
    suspend fun putMediaObject(url: String, contentType: String?, bytes: ByteArray): ClientResult<Unit> = mutex.withLock {
        val row = url.removePrefixOrNull(FAKE_MEDIA_UPLOAD)?.let(mediaIndex::get)
            ?: return@withLock failure(ErrorKind.NOT_FOUND)
        when {
            clock.now() >= row.expiresAt -> failure(ErrorKind.INVALID_RESPONSE)
            bytes.isEmpty() -> failure(ErrorKind.VALIDATION)
            bytes.size > JpegPhoto.MAX_BYTES -> failure(ErrorKind.INVALID_RESPONSE)
            row.stored != null -> failure(ErrorKind.CONFLICT, OBJECT_EXISTS)
            else -> {
                row.stored = bytes.copyOf()
                row.storedContentType = contentType
                ClientResult.Success(Unit)
            }
        }
    }

    /** The READY object behind a Fake display URL (DEBUG image hosts); null for anything else. Lock-free. */
    fun mediaBytes(url: String): ByteArray? =
        url.removePrefixOrNull(FAKE_MEDIA_DISPLAY)?.let { displayObjects.value[it] }?.copyOf()

    /** The row's MEDIA-01/02 answer (server `MediaService.view`). */
    private fun mediaView(row: FakeMediaRow): ClientResult<MediaAsset> {
        val spec = row.declared
        return when (row.status) {
            FakeMediaStatus.READY ->
                ClientResult.Success(MediaAsset(row.id, MediaStatus.READY, spec.byteSize, spec.width, spec.height, null, fakeDisplayUrl(row.id)))
            FakeMediaStatus.FAILED -> ClientResult.Failure(ClientError(ErrorKind.VALIDATION, "MEDIA_INVALID_IMAGE", reason = row.failureReason))
            FakeMediaStatus.PENDING -> if (row.expiresAt <= clock.now()) {
                failure(ErrorKind.CONFLICT, "MEDIA_UPLOAD_EXPIRED")
            } else {
                ClientResult.Success(MediaAsset(row.id, MediaStatus.PENDING, spec.byteSize, spec.width, spec.height,
                    MediaUploadTarget(FAKE_MEDIA_UPLOAD + row.id, FAKE_UPLOAD_HEADERS, row.expiresAt), null))
            }
        }
    }

    private fun <T, R> ClientResult<T>.map(transform: (T) -> R): ClientResult<R> = when (this) {
        is ClientResult.Failure -> this
        is ClientResult.Success -> ClientResult.Success(transform(value))
    }

    private fun String.removePrefixOrNull(prefix: String): String? =
        if (startsWith(prefix)) canonicalUuidOrNull(removePrefix(prefix)) else null

    private companion object {
        const val HOME_QUERY = "INVALID_HOME_QUERY"
        const val HOME_PREVIEWS = 4
        const val HOME_PURPOSES = 3
        const val CUSTOM_LIMIT = 20
        const val CREATE_PER_WINDOW = 5
        val CREATE_WINDOW = 60.seconds
        const val REANALYSIS_PER_WINDOW = 10
        val REANALYSIS_WINDOW = 60.seconds
        const val MEDIA_PENDING_LIMIT = 10
        val MEDIA_UPLOAD_VALIDITY = 15.minutes
        /** The signed headers of a GCS create-only PUT (server `MediaKeys.uploadHeaders`). */
        val FAKE_UPLOAD_HEADERS = mapOf(
            "Content-Type" to JpegPhoto.CONTENT_TYPE, "x-goog-if-generation-match" to "0",
            "x-goog-content-length-range" to "1,${JpegPhoto.MAX_BYTES}",
        )
    }
}

/** A custom category row. [order] is fixed at creation (parent's max + 1, first = its public leaf count). */
internal class FakeCustom(
    val id: String,
    val parentId: String,
    var name: String,
    var description: String?,
    var examples: List<String>,
    var version: Int,
    val order: Int,
    var deleted: Boolean = false,
)

internal data class FakeReceipt(val command: CategoryCommand, val customId: String)

