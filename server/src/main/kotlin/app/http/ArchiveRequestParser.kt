package app.http

import app.archive.ArchiveCreationRequest
import app.archive.ArchiveLimits
import app.archive.ArchivePosition
import app.archive.RestorationRequest
import app.common.parseCanonicalUuid
import app.purpose.PurposeInputPolicy
import app.wishlist.ReadPosition
import io.ktor.http.Parameters
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.util.UUID

data class ArchivePreviewQuery(val purchasedItemId: UUID?, val limit: Int, val after: ReadPosition?, val fingerprint: String?)
data class ArchiveListQuery(val limit: Int, val after: ArchivePosition?)
data class ArchiveItemsQuery(val limit: Int, val after: Int?)
data class ArchiveTitleRequest(val expectedVersion: Int, val title: String)

sealed interface ArchiveQueryParseResult<out T> {
    data class Valid<T>(val query: T) : ArchiveQueryParseResult<T>
    data object InvalidQuery : ArchiveQueryParseResult<Nothing>
    data object InvalidCursor : ArchiveQueryParseResult<Nothing>
}

sealed interface ArchiveBodyParseResult<out T> {
    data class Valid<T>(val request: T) : ArchiveBodyParseResult<T>
    /** Value errors name their keys; structural errors (not an object, unknown or missing keys) carry none. */
    data class Invalid(val fields: Set<String>) : ArchiveBodyParseResult<Nothing>
}

object ArchiveRequestParser {
    private val token = Regex("[0-9a-f]{64}")

    fun previewQuery(owner: UUID, purpose: UUID, p: Parameters): ArchiveQueryParseResult<ArchivePreviewQuery> {
        if (!single(p, setOf("purchasedItemId", "cursor", "limit"))) return ArchiveQueryParseResult.InvalidQuery
        val purchased = p["purchasedItemId"]?.let { parseCanonicalUuid(it) ?: return ArchiveQueryParseResult.InvalidQuery }
        val limit = limit(p["limit"], ArchiveLimits.DEFAULT_PAGE, ArchiveLimits.MAX_PAGE) ?: return ArchiveQueryParseResult.InvalidQuery
        val cursor = p["cursor"]?.let { ArchiveCursorCodec.decodePreview(owner, purpose, purchased, it) ?: return ArchiveQueryParseResult.InvalidCursor }
        return ArchiveQueryParseResult.Valid(ArchivePreviewQuery(purchased, limit, cursor?.second, cursor?.first))
    }

    fun listQuery(owner: UUID, p: Parameters): ArchiveQueryParseResult<ArchiveListQuery> {
        if (!single(p, setOf("cursor", "limit"))) return ArchiveQueryParseResult.InvalidQuery
        val limit = limit(p["limit"], ArchiveLimits.LIST_DEFAULT_PAGE, ArchiveLimits.LIST_MAX_PAGE) ?: return ArchiveQueryParseResult.InvalidQuery
        val after = p["cursor"]?.let { ArchiveCursorCodec.decodeList(owner, it) ?: return ArchiveQueryParseResult.InvalidCursor }
        return ArchiveQueryParseResult.Valid(ArchiveListQuery(limit, after))
    }

    fun itemsQuery(owner: UUID, archive: UUID, p: Parameters): ArchiveQueryParseResult<ArchiveItemsQuery> {
        if (!single(p, setOf("cursor", "limit"))) return ArchiveQueryParseResult.InvalidQuery
        val limit = limit(p["limit"], ArchiveLimits.DEFAULT_PAGE, ArchiveLimits.MAX_PAGE) ?: return ArchiveQueryParseResult.InvalidQuery
        val after = p["cursor"]?.let { ArchiveCursorCodec.decodeItems(owner, archive, it) ?: return ArchiveQueryParseResult.InvalidCursor }
        return ArchiveQueryParseResult.Valid(ArchiveItemsQuery(limit, after))
    }

    fun creation(raw: String): ArchiveBodyParseResult<ArchiveCreationRequest> {
        val b = exact(raw, setOf("expectedVersion", "previewToken", "purchasedItemId")) ?: return ArchiveBodyParseResult.Invalid(emptySet())
        val invalid = sortedSetOf<String>()
        val version = b.positiveVersion("expectedVersion").also { if (it == null) invalid += "expectedVersion" }
        val preview = b.previewToken().also { if (it == null) invalid += "previewToken" }
        val purchased = b["purchasedItemId"].takeUnless { it == JsonNull }
            ?.let { parseCanonicalUuid(it.strictString()).also { id -> if (id == null) invalid += "purchasedItemId" } }
        return if (invalid.isEmpty()) ArchiveBodyParseResult.Valid(ArchiveCreationRequest(version!!, preview!!, purchased))
            else ArchiveBodyParseResult.Invalid(invalid)
    }

    fun title(raw: String): ArchiveBodyParseResult<ArchiveTitleRequest> {
        val b = exact(raw, setOf("expectedVersion", "title")) ?: return ArchiveBodyParseResult.Invalid(emptySet())
        val invalid = sortedSetOf<String>()
        val version = b.positiveVersion("expectedVersion").also { if (it == null) invalid += "expectedVersion" }
        val title = b["title"].strictString()?.takeIf(PurposeInputPolicy::validateName).also { if (it == null) invalid += "title" }
        return if (invalid.isEmpty()) ArchiveBodyParseResult.Valid(ArchiveTitleRequest(version!!, title!!)) else ArchiveBodyParseResult.Invalid(invalid)
    }

    fun restoration(raw: String): ArchiveBodyParseResult<RestorationRequest> {
        val b = exact(raw, setOf("expectedVersion", "previewToken")) ?: return ArchiveBodyParseResult.Invalid(emptySet())
        val invalid = sortedSetOf<String>()
        val version = b.positiveVersion("expectedVersion").also { if (it == null) invalid += "expectedVersion" }
        val preview = b.previewToken().also { if (it == null) invalid += "previewToken" }
        return if (invalid.isEmpty()) ArchiveBodyParseResult.Valid(RestorationRequest(version!!, preview!!)) else ArchiveBodyParseResult.Invalid(invalid)
    }

    fun deletion(raw: String): ArchiveBodyParseResult<Int> {
        val b = exact(raw, setOf("expectedVersion")) ?: return ArchiveBodyParseResult.Invalid(emptySet())
        val version = b.positiveVersion("expectedVersion") ?: return ArchiveBodyParseResult.Invalid(setOf("expectedVersion"))
        return ArchiveBodyParseResult.Valid(version)
    }

    /** A JSON object with exactly [keys], or null for any structural error. */
    private fun exact(raw: String, keys: Set<String>): JsonObject? = parseJsonObject(raw)?.takeIf { it.keys == keys }

    private fun JsonObject.previewToken(): String? = this["previewToken"].strictString()?.takeIf { it.matches(token) }

    private fun single(p: Parameters, keys: Set<String>) = p.names().all { it in keys && p.getAll(it)?.size == 1 && !p[it].isNullOrEmpty() }

    /** Positive without leading zeros, at most [max]; absent means [default]. */
    private fun limit(value: String?, default: Int, max: Int): Int? = if (value == null) default
        else value.takeIf { it.matches(Regex("[1-9][0-9]{0,2}")) }?.toInt()?.takeIf { it <= max }
}
