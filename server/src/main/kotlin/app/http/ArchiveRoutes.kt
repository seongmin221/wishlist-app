package app.http

import app.archive.ArchiveCreationRequest
import app.archive.ArchiveCreationResult
import app.archive.ArchiveCreationService
import app.archive.ArchiveDeletionService
import app.archive.ArchiveException
import app.archive.ArchiveItemPage
import app.archive.ArchiveListPage
import app.archive.ArchivePreview
import app.archive.ArchivePreviewService
import app.archive.ArchiveReadService
import app.archive.ArchiveRestorationService
import app.archive.ArchiveSummary
import app.archive.ArchiveTitleService
import app.archive.RestorationPreview
import app.archive.RestorationRequest
import app.archive.RestorationResult
import app.common.parseCanonicalUuid
import app.media.MediaUrlSigner
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import javax.sql.DataSource

/** Blocking B10 use cases; the routes call them on the IO dispatcher. */
data class ArchiveHandlers(
    val preview: (UUID, UUID, ArchivePreviewQuery) -> ArchivePreview,
    val create: (UUID, UUID, UUID, ArchiveCreationRequest) -> ArchiveCreationResult,
    val list: (UUID, ArchiveListQuery) -> ArchiveListPage,
    val get: (UUID, UUID) -> ArchiveSummary,
    val items: (UUID, UUID, ArchiveItemsQuery) -> ArchiveItemPage,
    val rename: (UUID, UUID, Int, String) -> ArchiveSummary,
    val restorationPreview: (UUID, UUID) -> RestorationPreview,
    val restore: (UUID, UUID, UUID, RestorationRequest) -> RestorationResult,
    val delete: (UUID, UUID, Int) -> Unit,
) {
    companion object {
        fun of(source: DataSource): ArchiveHandlers {
            val previews = ArchivePreviewService(source)
            val reads = ArchiveReadService(source)
            val restorations = ArchiveRestorationService(source)
            return ArchiveHandlers(
                preview = { owner, purpose, q -> previews.get(owner, purpose, q.purchasedItemId, q.limit, q.after, q.fingerprint) },
                create = ArchiveCreationService(source)::archive,
                list = { owner, q -> reads.list(owner, q.limit, q.after) },
                get = reads::get,
                items = { owner, id, q -> reads.items(owner, id, q.limit, q.after) },
                rename = ArchiveTitleService(source)::rename,
                restorationPreview = restorations::preview,
                restore = restorations::restore,
                delete = ArchiveDeletionService(source)::delete,
            )
        }
    }
}

fun Route.archiveRoutes(handlers: ArchiveHandlers, signer: MediaUrlSigner, ownerResolver: suspend (ApplicationCall) -> UUID?) {
    /** Owner and path ID in the order 401 then 400; null means an error was already sent. */
    suspend fun ApplicationCall.target(invalidId: String): Pair<UUID, UUID>? {
        val owner = ownerResolver(this) ?: return null.also { respondApiError(HttpStatusCode.Unauthorized, "UNAUTHORIZED") }
        val id = parseCanonicalUuid(parameters["id"]) ?: return null.also { respondApiError(HttpStatusCode.BadRequest, invalidId) }
        return owner to id
    }
    suspend fun ApplicationCall.idempotencyKey(): UUID? = parseCanonicalUuid(request.headers["Idempotency-Key"])
        ?: null.also { respondApiError(HttpStatusCode.BadRequest, "INVALID_IDEMPOTENCY_KEY") }
    suspend fun ApplicationCall.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) = respondText(body, ContentType.Application.Json, status)
    suspend fun <T> ApplicationCall.query(parsed: ArchiveQueryParseResult<T>): T? = when (parsed) {
        is ArchiveQueryParseResult.Valid -> parsed.query
        ArchiveQueryParseResult.InvalidQuery -> null.also { respondApiError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_QUERY") }
        ArchiveQueryParseResult.InvalidCursor -> null.also { respondApiError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_CURSOR") }
    }
    suspend fun <T> ApplicationCall.body(parsed: ArchiveBodyParseResult<T>): T? = when (parsed) {
        is ArchiveBodyParseResult.Valid -> parsed.request
        is ArchiveBodyParseResult.Invalid -> null.also {
            respondApiError(HttpStatusCode.UnprocessableEntity, "INVALID_ARCHIVE_INPUT", candidateFieldDetails(parsed.fields))
        }
    }

    get("/v1/purposes/{id}/archive-preview") {
        val (owner, purpose) = call.target("INVALID_PURPOSE_ID") ?: return@get
        val query = call.query(ArchiveRequestParser.previewQuery(owner, purpose, call.request.queryParameters)) ?: return@get
        archiveErrors(call) {
            val (preview, urls) = withContext(Dispatchers.IO) {
                val preview = handlers.preview(owner, purpose, query)
                preview to signer.signAll((preview.items + listOfNotNull(preview.purchasedItem)).mediaKeys())
            }
            val next = preview.next?.let { ArchiveCursorCodec.encodePreview(owner, purpose, query.purchasedItemId, preview.fingerprint, it) }
            call.json(ApiJson.encodeToString(preview.toDto(urls, next)))
        }
    }
    post("/v1/purposes/{id}/archives") {
        val (owner, purpose) = call.target("INVALID_PURPOSE_ID") ?: return@post
        val key = call.idempotencyKey() ?: return@post
        val request = call.body(ArchiveRequestParser.creation(call.receiveText())) ?: return@post
        archiveErrors(call) {
            val result = withContext(Dispatchers.IO) { handlers.create(owner, purpose, key, request) }
            if (result.replayed) call.response.headers.append("Idempotency-Replayed", "true")
            else call.response.headers.append(HttpHeaders.Location, "/v1/archives/${result.record.id}")
            call.json(ApiJson.encodeToString(result.toDto()), if (result.replayed) HttpStatusCode.OK else HttpStatusCode.Created)
        }
    }
    get("/v1/archives") {
        val owner = ownerResolver(call) ?: return@get call.respondApiError(HttpStatusCode.Unauthorized, "UNAUTHORIZED")
        val query = call.query(ArchiveRequestParser.listQuery(owner, call.request.queryParameters)) ?: return@get
        val (page, urls) = withContext(Dispatchers.IO) {
            val page = handlers.list(owner, query)
            page to signer.signAll(page.entries.flatMap { it.previews + listOfNotNull(it.purchasedItem) }.archiveMediaKeys())
        }
        call.json(ApiJson.encodeToString(ArchiveListDto(page.entries.map { it.listDto(urls) }, page.totalCount,
            page.next?.let { ArchiveCursorCodec.encodeList(owner, it) })))
    }
    get("/v1/archives/{id}") {
        val (owner, id) = call.target("INVALID_ARCHIVE_ID") ?: return@get
        archiveErrors(call) {
            val (summary, urls) = withContext(Dispatchers.IO) {
                val summary = handlers.get(owner, id)
                summary to signer.signAll(listOfNotNull(summary.purchasedItem).archiveMediaKeys())
            }
            call.json(ApiJson.encodeToString(summary.detailDto(urls)))
        }
    }
    get("/v1/archives/{id}/items") {
        val (owner, id) = call.target("INVALID_ARCHIVE_ID") ?: return@get
        val query = call.query(ArchiveRequestParser.itemsQuery(owner, id, call.request.queryParameters)) ?: return@get
        archiveErrors(call) {
            val (page, urls) = withContext(Dispatchers.IO) {
                val page = handlers.items(owner, id, query)
                page to signer.signAll(page.items.archiveMediaKeys())
            }
            call.json(ApiJson.encodeToString(ArchiveItemPageDto(page.items.map { it.toDto(urls) },
                page.next?.let { ArchiveCursorCodec.encodeItems(owner, id, it) })))
        }
    }
    patch("/v1/archives/{id}") {
        val (owner, id) = call.target("INVALID_ARCHIVE_ID") ?: return@patch
        val request = call.body(ArchiveRequestParser.title(call.receiveText())) ?: return@patch
        archiveErrors(call) {
            val (summary, urls) = withContext(Dispatchers.IO) {
                val summary = handlers.rename(owner, id, request.expectedVersion, request.title)
                summary to signer.signAll(listOfNotNull(summary.purchasedItem).archiveMediaKeys())
            }
            call.json(ApiJson.encodeToString(summary.detailDto(urls)))
        }
    }
    get("/v1/archives/{id}/restoration-preview") {
        val (owner, id) = call.target("INVALID_ARCHIVE_ID") ?: return@get
        if (!call.request.queryParameters.isEmpty()) return@get call.respondApiError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_QUERY")
        archiveErrors(call) {
            val preview = withContext(Dispatchers.IO) { handlers.restorationPreview(owner, id) }
            call.json(ApiJson.encodeToString(preview.toDto()))
        }
    }
    post("/v1/archives/{id}/restorations") {
        val (owner, id) = call.target("INVALID_ARCHIVE_ID") ?: return@post
        val key = call.idempotencyKey() ?: return@post
        val request = call.body(ArchiveRequestParser.restoration(call.receiveText())) ?: return@post
        archiveErrors(call) {
            val result = withContext(Dispatchers.IO) { handlers.restore(owner, id, key, request) }
            if (result.replayed) call.response.headers.append("Idempotency-Replayed", "true")
            call.json(ApiJson.encodeToString(result.toDto()))
        }
    }
    delete("/v1/archives/{id}") {
        val (owner, id) = call.target("INVALID_ARCHIVE_ID") ?: return@delete
        val version = call.body(ArchiveRequestParser.deletion(call.receiveText())) ?: return@delete
        archiveErrors(call) {
            withContext(Dispatchers.IO) { handlers.delete(owner, id, version) }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

internal suspend fun archiveErrors(call: ApplicationCall, block: suspend () -> Unit) {
    try { block() } catch (error: ArchiveException) {
        val status = when {
            error.code.endsWith("_NOT_FOUND") -> HttpStatusCode.NotFound
            error.code.startsWith("INVALID_") -> HttpStatusCode.UnprocessableEntity
            else -> HttpStatusCode.Conflict
        }
        val details = candidateFieldDetails(error.fields).toMutableMap()
        error.currentVersion?.let { details["currentVersion"] = JsonPrimitive(it) }
        call.respondApiError(status, error.code, details)
    }
}
