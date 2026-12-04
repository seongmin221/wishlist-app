package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLPathPart

/**
 * B7 ITEM-04~08 over the session-guarded transport. Every command is sent for its snapshot: the
 * transport compares it before sending and again before returning, so a command made for one
 * account is never sent for (or answered to) another. Bodies come from [itemEditBody] & co.
 * ITEM-05 answers 204 (any body is ignored); an ITEM-06 replay (`Idempotency-Replayed: true`) is
 * an ordinary success.
 */
internal class RemoteItemMutationRepository(
    private val session: AuthSession,
    private val transport: AuthenticatedTransport,
) : SnapshotItemMutationRepository {
    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit) = edit(id, expectedVersion, edit, session.state.value)
    override suspend fun delete(id: String) = delete(id, session.state.value)
    override suspend fun reanalyze(id: String, idempotencyKey: String) = reanalyze(id, idempotencyKey, session.state.value)
    override suspend fun completeManually(id: String, expectedVersion: Int, completion: ManualCompletion) =
        completeManually(id, expectedVersion, completion, session.state.value)
    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand) =
        decideReview(id, expectedVersion, command, session.state.value)

    override suspend fun edit(id: String, expectedVersion: Int, edit: ItemEdit, expected: SessionSnapshot): ClientResult<WishlistItem> {
        val body = itemEditBody(expectedVersion, edit)
        return item(expected, ApiId.ITEM_04) { json(HttpMethod.Patch, path(id), body) }
    }

    override suspend fun delete(id: String, expected: SessionSnapshot): ClientResult<Unit> =
        transport.callFor(session, expected, ApiId.ITEM_05, { ClientResult.Success(Unit) }) {
            method = HttpMethod.Delete
            url(path(id))
        }

    override suspend fun reanalyze(id: String, idempotencyKey: String, expected: SessionSnapshot): ClientResult<WishlistItem> =
        item(expected, ApiId.ITEM_06) {
            json(HttpMethod.Post, "${path(id)}/analysis-attempts", REANALYSIS_BODY)
            header("Idempotency-Key", idempotencyKey)
        }

    override suspend fun completeManually(
        id: String, expectedVersion: Int, completion: ManualCompletion, expected: SessionSnapshot,
    ): ClientResult<WishlistItem> {
        val body = manualCompletionBody(expectedVersion, completion)
        return item(expected, ApiId.ITEM_07) { json(HttpMethod.Put, "${path(id)}/manual-completion", body) }
    }

    override suspend fun decideReview(id: String, expectedVersion: Int, command: ReviewCommand, expected: SessionSnapshot): ClientResult<WishlistItem> {
        val body = reviewDecisionBody(expectedVersion, command)
        return item(expected, ApiId.ITEM_08) { json(HttpMethod.Put, "${path(id)}/review-decision", body) }
    }

    private fun path(id: String) = "/v1/wishlist-items/${id.encodeURLPathPart()}"

    private fun HttpRequestBuilder.json(method: HttpMethod, path: String, body: String) {
        this.method = method
        url(path)
        setBody(TextContent(body, ContentType.Application.Json))
    }

    private suspend fun item(expected: SessionSnapshot, apiId: ApiId, build: HttpRequestBuilder.() -> Unit) =
        transport.callFor(session, expected, apiId, ::parseItem, build)
}
