package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.domain.PurposeInputRules
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.PurposeRepository
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.TextContent

/** B3 PUR-01~04 with the same request-snapshot boundary as the item/category repositories. */
internal class RemotePurposeRepository(private val session: AuthSession, private val transport: AuthenticatedTransport) : PurposeRepository {
    override suspend fun summary(): ClientResult<PurposeCatalog> = transport.call(session, ApiId.PUR_01, ::parsePurposeCatalog) {
        method = HttpMethod.Get
        url("/v1/purposes")
        parameter("projection", "SUMMARY")
    }
    /**
     * PUR-01 SELECT, `limit=30` (the active maximum, so normally one page), following `nextCursor` to
     * the end for the one snapshot of the first request. A cursor that repeats, or more pages than
     * the 30-purpose limit can need, is INVALID_RESPONSE rather than an endless read.
     */
    override suspend fun options(): ClientResult<List<PurposeOption>> {
        val snapshot = session.state.value
        val options = mutableListOf<PurposeOption>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_SELECT_PAGES) {
            val page = when (val read = transport.callFor(session, snapshot, ApiId.PUR_01, ::parsePurposeOptionPage) {
                method = HttpMethod.Get
                url("/v1/purposes")
                parameter("projection", "SELECT")
                parameter("limit", SELECT_LIMIT)
                cursor?.let { parameter("cursor", it) }
            }) {
                is ClientResult.Failure -> return read
                is ClientResult.Success -> read.value
            }
            options += page.options
            val next = page.nextCursor ?: return ClientResult.Success(options)
            if (!seen.add(next)) return ClientResult.Failure(ClientError(ErrorKind.INVALID_RESPONSE))
            cursor = next
        }
        return ClientResult.Failure(ClientError(ErrorKind.INVALID_RESPONSE))
    }
    override suspend fun detail(id: String): ClientResult<PurposeDetail> = transport.call(session, ApiId.PUR_03, ::parsePurposeDetail) {
        method = HttpMethod.Get
        url("/v1/purposes/${id.encodeURLPathPart()}")
    }
    override suspend fun create(command: PurposeCommand, idempotencyKey: String): ClientResult<PurposeCreated> {
        val fields = PurposeInputRules.validate(command)
        if (fields.isNotEmpty()) return invalid(fields)
        val body = purposeCreateBody(command)
        return transport.call(session, ApiId.PUR_02, ::parsePurposeCreated) {
            method = HttpMethod.Post
            url("/v1/purposes")
            header("Idempotency-Key", idempotencyKey)
            setBody(TextContent(body, ContentType.Application.Json))
        }
    }
    override suspend fun update(id: String, expectedVersion: Int, patch: PurposePatch): ClientResult<PurposeDetail> {
        val fields = buildSet {
            patch.colorKey?.let { if (PurposeStyleKeys.colorToWire(it) == null) add("colorKey") }
            patch.iconKey?.let { if (PurposeStyleKeys.iconToWire(it) == null) add("iconKey") }
        }
        if (fields.isNotEmpty()) return invalid(fields)
        val body = purposePatchBody(expectedVersion, patch)
        return transport.call(session, ApiId.PUR_04, ::parsePurposeDetail) {
            method = HttpMethod.Patch
            url("/v1/purposes/${id.encodeURLPathPart()}")
            setBody(TextContent(body, ContentType.Application.Json))
        }
    }
    private companion object {
        const val SELECT_LIMIT = 30
        const val MAX_SELECT_PAGES = 30
    }
    private fun invalid(fields: Set<String>) = ClientResult.Failure(ClientError(ErrorKind.VALIDATION, "INVALID_PURPOSE_INPUT", fields = fields))
}
