@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.model.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid

/**
 * B7 ITEM-04~08 wire shapes over a Fake store, like [ScriptedHomeServer]: paths, methods, body
 * parsing (server `WishlistItemMutationRequestParser`: unknown keys and wrong JSON types are 422,
 * omitted = Keep, `null` = Clear), status codes and JSON follow
 * docs/architecture/server/wishlist-item-mutation-api.md; state rules come from [FakeStore]. The owner
 * is the Bearer token `token-<owner>`. [beforeRespond] runs once, inside the next request.
 */
internal class ScriptedItemMutationServer(clock: Clock) {
    private val serverSession = MutableAuthSession()
    val store = FakeStore(serverSession, clock, IdGenerator { Uuid.random().toString() })
    private val lock = Mutex()
    private val reanalysisKeys = mutableSetOf<Pair<String, String>>()
    val statuses = mutableListOf<Int>()
    var beforeRespond: (suspend () -> Unit)? = null

    val engine = MockEngine { request ->
        val response = lock.withLock { handle(request) }
        statuses += response.statusCode.value
        beforeRespond?.let { hook -> beforeRespond = null; hook() }
        response
    }

    /** Runs [block] as [owner] on the server store (test setup). */
    suspend fun <T> asOwner(owner: String, block: suspend () -> T): T = lock.withLock {
        if (serverSession.state.value.accountId != owner) serverSession.changeAccount(owner)
        block()
    }

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData) = run {
        val owner = request.headers["Authorization"]?.removePrefix("Bearer token-")
            ?: return@run error(HttpStatusCode.Unauthorized, "UNAUTHORIZED")
        if (serverSession.state.value.accountId != owner) serverSession.changeAccount(owner)
        val path = request.url.encodedPath
        val match = PATH.matchEntire(path) ?: return@run error(HttpStatusCode.NotFound, "NOT_FOUND")
        val rawId = match.groupValues[1]
        val action = match.groupValues[2]
        if (canonicalUuidOrNull(rawId) == null) return@run error(HttpStatusCode.BadRequest, "INVALID_WISHLIST_ITEM_ID")
        when {
            request.method == HttpMethod.Patch && action.isEmpty() -> {
                val body = body(request) ?: return@run inputError()
                if (body.keys.any { it != "expectedVersion" && it !in EDIT_FIELDS } || body.keys.none { it in EDIT_FIELDS }) return@run inputError()
                val reader = Reader(body)
                val edit = ItemEdit(reader.required("name"), reader.optional("brand"), reader.required("categoryId"),
                    reader.optional("purposeId"), reader.optional("mediaId"))
                reader.typeErrors()?.let { return@run inputError(it) }
                answer(store.editItem(rawId, reader.version(), edit))
            }
            request.method == HttpMethod.Put && action == "/manual-completion" -> {
                val body = body(request) ?: return@run inputError()
                if (body.keys.any { it != "expectedVersion" && it !in EDIT_FIELDS }) return@run inputError()
                val reader = Reader(body)
                val name = reader.required("name").also { if (it == Change.Keep) reader.invalid += "name" }
                val category = reader.required("categoryId").also { if (it == Change.Keep) reader.invalid += "categoryId" }
                val brand = reader.optional("brand")
                val purpose = reader.optional("purposeId")
                val media = reader.optional("mediaId")
                reader.typeErrors()?.let { return@run inputError(it) }
                answer(store.completeManually(rawId, reader.version(), ManualCompletion((name as Change.Set).value,
                    (category as Change.Set).value, brand, purpose, media)))
            }
            request.method == HttpMethod.Put && action == "/review-decision" -> {
                val body = body(request) ?: return@run inputError()
                if (body.keys.any { it != "expectedVersion" && it !in REVIEW_FIELDS }) return@run inputError()
                val reader = Reader(body)
                val decision = (body["decision"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.let { value -> ReviewDecision.entries.firstOrNull { it.name == value } }
                if (decision == null) reader.invalid += "decision"
                val category = reader.required("categoryId")
                val purpose = reader.optional("purposeId")
                reader.typeErrors()?.let { return@run inputError(it) }
                answer(store.decideReview(rawId, reader.version(), ReviewCommand(decision!!, category, purpose)))
            }
            request.method == HttpMethod.Delete && action.isEmpty() -> when (val result = store.delete(rawId)) {
                is ClientResult.Success -> respond("", HttpStatusCode.NoContent)
                is ClientResult.Failure -> failure(result.error)
            }
            request.method == HttpMethod.Post && action == "/analysis-attempts" -> {
                val key = request.headers["Idempotency-Key"] ?: ""
                val raw = request.bodyText()
                if (canonicalUuidOrNull(key) != null && raw.isNotBlank() &&
                    (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)?.isEmpty() != true) return@run inputError()
                val result = store.reanalyze(rawId, key)
                val receipt = owner to (canonicalUuidOrNull(key) ?: key)
                val replayed = result is ClientResult.Success && receipt in reanalysisKeys
                if (result is ClientResult.Success) reanalysisKeys += receipt
                if (replayed) answer(result, "Idempotency-Replayed" to "true") else answer(result)
            }
            else -> error(HttpStatusCode.NotFound, "NOT_FOUND")
        }
    }

    /** Server `ChangeReader`: types and nulls only; values (formats, text) are the store's business. */
    private class Reader(private val body: JsonObject) {
        val invalid = mutableSetOf<String>()

        /** name/categoryId: a string, never null. */
        fun required(key: String): Change<String> = when (val value = body[key]) {
            null -> Change.Keep
            else -> value.string()?.let { Change.Set(it) } ?: Change.Keep.also { invalid += key }
        }

        fun optional(key: String): Change<String> = when (val value = body[key]) {
            null -> Change.Keep
            JsonNull -> Change.Clear
            else -> value.string()?.let { Change.Set(it) } ?: Change.Keep.also { invalid += key }
        }

        /** A JSON integer; anything else is passed as 0 so the store reports `expectedVersion`. */
        fun version(): Int = (body["expectedVersion"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: 0

        /** The 422 fields when a type is wrong (with `expectedVersion` if that is wrong too), else null. */
        fun typeErrors(): Set<String>? = if (invalid.isEmpty()) null else invalid + listOfNotNull("expectedVersion".takeIf { version() <= 0 })

        private fun JsonElement.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun body(request: HttpRequestData): JsonObject? =
        runCatching { Json.parseToJsonElement(request.bodyText()) as? JsonObject }.getOrNull()

    private fun MockRequestHandleScope.inputError(fields: Set<String> = emptySet()) =
        failure(ClientError(ErrorKind.VALIDATION, "INVALID_WISHLIST_ITEM_INPUT", fields = fields))

    private fun MockRequestHandleScope.answer(result: ClientResult<WishlistItem>, vararg extra: Pair<String, String>) = when (result) {
        is ClientResult.Success -> json(HttpStatusCode.OK, wireItem(result.value).toString(), *extra)
        is ClientResult.Failure -> failure(result.error)
    }

    private fun MockRequestHandleScope.failure(error: ClientError) = json(
        when (error.kind) {
            ErrorKind.NOT_FOUND -> HttpStatusCode.NotFound
            ErrorKind.CONFLICT -> HttpStatusCode.Conflict
            ErrorKind.RATE_LIMITED -> HttpStatusCode.TooManyRequests
            ErrorKind.UNAUTHENTICATED -> HttpStatusCode.Unauthorized
            ErrorKind.VALIDATION -> if (error.code == "INVALID_WISHLIST_ITEM_ID" || error.code == "INVALID_IDEMPOTENCY_KEY") HttpStatusCode.BadRequest
                else HttpStatusCode.UnprocessableEntity
            else -> HttpStatusCode.InternalServerError
        },
        buildJsonObject {
            put("error", buildJsonObject {
                put("code", error.code); put("requestId", "mutation-request")
                put("details", buildJsonObject {
                    if (error.fields.isNotEmpty()) put("fields", JsonArray(error.fields.sorted().map(::JsonPrimitive)))
                    error.currentVersion?.let { put("currentVersion", it) }
                })
            })
        }.toString(),
        *listOfNotNull(error.retryAfterSeconds?.let { "Retry-After" to "$it" }).toTypedArray(),
    )

    private fun MockRequestHandleScope.error(status: HttpStatusCode, code: String) =
        respond("""{"error":{"code":"$code","requestId":"mutation-request","details":{}}}""", status, headersOf("Content-Type", "application/json"))

    private companion object {
        val PATH = Regex("^/v1/wishlist-items/([^/]+)(/manual-completion|/review-decision|/analysis-attempts)?$")
        val EDIT_FIELDS = setOf("name", "brand", "categoryId", "purposeId", "mediaId")
        val REVIEW_FIELDS = setOf("decision", "categoryId", "purposeId")
    }
}
