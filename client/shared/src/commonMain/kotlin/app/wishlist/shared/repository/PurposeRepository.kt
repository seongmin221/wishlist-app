package app.wishlist.shared.repository
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.model.*
/** PUR-01~04. SUMMARY reads all active purposes in one server snapshot, without pagination. */
interface PurposeRepository {
    suspend fun summary(): ClientResult<PurposeCatalog>
    /** PUR-01 `projection=SELECT` (limit 30, following `nextCursor` to the end), activity order. */
    suspend fun options(): ClientResult<List<PurposeOption>>
    suspend fun detail(id: String): ClientResult<PurposeDetail>
    suspend fun create(command: PurposeCommand, idempotencyKey: String): ClientResult<PurposeCreated>
    suspend fun update(id: String, expectedVersion: Int, patch: PurposePatch): ClientResult<PurposeDetail>
}
