package app.wishlist.shared.data.fake

import app.wishlist.shared.core.*
import app.wishlist.shared.model.*

internal data class AnalysisOutcome(
    val status: AnalysisStatus,
    val name: String?,
    val categoryId: String?,
    val missingReason: CategoryMissingReason?,
    val failureCode: String?,
)

/**
 * Explicit development controls. The item commands are thin wrappers over the store's B7 wire rules
 * (the same ones FakeItemMutationRepository serves), kept for state-transition tests and debug hooks.
 * They run as controls: a pending failNext/delayNext of the API stays for the next wire call.
 */
internal class FakeControls(private val store: FakeStore) {
    suspend fun completeAnalysis(id: String, analysisGeneration: Int, result: AnalysisOutcome) =
        store.completeAnalysis(id, analysisGeneration, result)
    fun failNext(apiId: ApiId, error: ClientError) = store.failNext(apiId, error)

    /**
     * C5 DEBUG fixture: [count] READY items in [categoryId] for the 40-item page boundary. Every
     * 10th has a very tall photo and the first has a photo that answers slowly (skeleton timeout);
     * the URLs are placeholders the DEBUG image hosts answer (`seed.wishlist.invalid` otherwise fails).
     */
    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    suspend fun seedLongCategory(categoryId: String, now: kotlin.time.Instant, count: Int = 120): ClientResult<Int> {
        require(count in 1..500) { "count must be 1..500" }
        repeat(count) { n ->
            val at = now - (n + 1).toLong().let { kotlin.time.Duration.parse("${it}s") }
            val image = when {
                n == 0 -> "https://seed.wishlist.invalid/slow/$n.jpg"
                n % 10 == 9 -> "https://seed.wishlist.invalid/tall/$n.jpg"
                else -> null
            }
            val item = WishlistItem(
                id = kotlin.uuid.Uuid.random().toString(), clientSubmissionId = kotlin.uuid.Uuid.random().toString(), version = 1,
                sourceUrl = "https://seed.wishlist.invalid/long/$n",
                product = ProductSnapshot(name = "긴 목록 ${n + 1}", imageUrl = image, price = DecimalAmount.parseOrNull("10000"),
                    currency = "KRW", metadataCheckedAt = now - kotlin.time.Duration.parse("${n}d")),
                category = ItemCategory(categoryId, ValueSource.USER), purpose = ItemPurpose(),
                analysis = ItemAnalysis(AnalysisStatus.READY), reviewStatus = ReviewStatus.CONFIRMED,
                lifecycleStatus = LifecycleStatus.ACTIVE, requiredAction = RequiredAction.NONE, createdAt = at, updatedAt = at,
            )
            when (val put = store.putItem(item)) {
                is ClientResult.Failure -> return put
                is ClientResult.Success -> Unit
            }
        }
        return ClientResult.Success(count)
    }
    suspend fun makeReanalyzable(id: String) = store.makeReanalyzable(id)
    fun delayNext(apiId: ApiId, millis: Long) = store.delayNext(apiId, millis)
    suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = store.editItem(id, expectedVersion, edit, control = true)
    suspend fun manualComplete(id: String, expectedVersion: Int, name: String, categoryId: String) =
        store.completeManually(id, expectedVersion, ManualCompletion(name, categoryId), control = true)
    suspend fun review(
        id: String, expectedVersion: Int, decision: ReviewDecision,
        categoryId: Change<String> = Change.Keep, purposeId: Change<String> = Change.Keep,
    ) = store.decideReview(id, expectedVersion, ReviewCommand(decision, categoryId, purposeId), control = true)
    suspend fun delete(id: String) = store.delete(id, control = true)
    suspend fun reanalyze(id: String, idempotencyKey: String) = store.reanalyze(id, idempotencyKey, control = true)
}
