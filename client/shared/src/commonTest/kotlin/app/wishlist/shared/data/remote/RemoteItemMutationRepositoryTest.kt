@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
package app.wishlist.shared.data.remote

import app.wishlist.shared.core.*
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.fakeTime
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.model.*
import app.wishlist.shared.repository.mutationItem
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.uuid.Uuid

/** Exact B7 wire of [RemoteItemMutationRepository]: paths, methods, bodies and headers. */
class RemoteItemMutationRepositoryTest {
    private val owner = "00000000-0000-4000-8000-00000000000a"

    private class Stack {
        val session = MutableAuthSession()
        val server = ScriptedItemMutationServer(Clock { fakeTime })
        val repo = RemoteItemMutationRepository(session, purposeTransport(session, server.engine))
    }

    @Test fun commandsUseTheB7PathsAndSendOnlyChangedFields() = runTest {
        val s = Stack(); s.session.changeAccount(owner)
        val purpose = s.server.asOwner(owner) {
            s.server.store.createPurpose(PurposeCommand("목적", null, "coral", "heart"), Uuid.random().toString()).successValue().purpose.id
        }
        val done = s.server.asOwner(owner) { s.server.store.putItem(mutationItem(1)).successValue() }
        val failed = s.server.asOwner(owner) {
            s.server.store.putItem(mutationItem(2, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED)).successValue()
        }
        val review = s.server.asOwner(owner) { s.server.store.putItem(mutationItem(3, review = ReviewStatus.PENDING)).successValue() }
        val retry = s.server.asOwner(owner) {
            s.server.store.putItem(mutationItem(4, status = AnalysisStatus.FAILED_RETRYABLE, review = ReviewStatus.NOT_REQUIRED)).successValue()
        }
        val key = "6F1C8B0E-1D52-4A4F-9A58-0B7B1F6A2C11"

        s.repo.edit(done.id, 1, ItemEdit(brand = Change.Clear, purposeId = Change.Set(purpose))).successValue()
        s.repo.completeManually(failed.id, 1, ManualCompletion("헤드폰", "C026")).successValue()
        s.repo.decideReview(review.id, 1, ReviewCommand(ReviewDecision.DEFER, purposeId = Change.Clear)).successValue()
        val started = s.repo.reanalyze(retry.id, key).successValue()
        assertEquals(started, s.repo.reanalyze(retry.id, key).successValue())
        s.repo.delete(done.id).successValue()
        s.repo.delete(done.id).successValue()

        val (edit, complete, decide, reanalyze, replay, delete) = s.server.engine.requestHistory
        assertEquals(HttpMethod.Patch, edit.method)
        assertEquals("/v1/wishlist-items/${done.id}", edit.url.encodedPath)
        assertEquals("""{"expectedVersion":1,"brand":null,"purposeId":"$purpose"}""", edit.bodyText())
        assertEquals("Bearer token-$owner", edit.authorization())
        assertEquals(HttpMethod.Put, complete.method)
        assertEquals("/v1/wishlist-items/${failed.id}/manual-completion", complete.url.encodedPath)
        assertEquals("""{"expectedVersion":1,"name":"헤드폰","categoryId":"C026"}""", complete.bodyText())
        assertEquals(HttpMethod.Put, decide.method)
        assertEquals("/v1/wishlist-items/${review.id}/review-decision", decide.url.encodedPath)
        assertEquals("""{"expectedVersion":1,"decision":"DEFER","purposeId":null}""", decide.bodyText())
        assertEquals(HttpMethod.Post, reanalyze.method)
        assertEquals("/v1/wishlist-items/${retry.id}/analysis-attempts", reanalyze.url.encodedPath)
        assertEquals(key, reanalyze.headers["Idempotency-Key"])
        assertEquals("{}", reanalyze.bodyText())
        assertEquals(key, replay.headers["Idempotency-Key"])
        assertEquals(HttpMethod.Delete, delete.method)
        assertEquals("/v1/wishlist-items/${done.id}", delete.url.encodedPath)
        assertEquals(listOf(200, 200, 200, 200, 200, 204, 204), s.server.statuses)
        s.server.engine.close()
    }

    @Test fun manualCompletionSendsOptionalFieldsOnlyWhenChanged() = runTest {
        val s = Stack(); s.session.changeAccount(owner)
        val failed = s.server.asOwner(owner) {
            s.server.store.putItem(mutationItem(1, status = AnalysisStatus.PARTIAL, review = ReviewStatus.NOT_REQUIRED)).successValue()
        }
        s.repo.completeManually(failed.id, 1, ManualCompletion("이름", "C024", brand = Change.Set("브랜드"), purposeId = Change.Clear))
            .successValue()
        assertEquals("""{"expectedVersion":1,"name":"이름","categoryId":"C024","brand":"브랜드","purposeId":null}""",
            s.server.engine.requestHistory.single().bodyText())
        s.server.engine.close()
    }

    @Test fun staleSnapshotAndSignedOutCallsSendNothing() = runTest {
        val s = Stack()
        assertEquals(ErrorKind.UNAUTHENTICATED, s.repo.edit(Uuid.random().toString(), 1, ItemEdit(brand = Change.Clear)).error().kind)
        assertEquals(ErrorKind.UNAUTHENTICATED, s.repo.delete(Uuid.random().toString()).error().kind)
        s.session.changeAccount(owner)
        val before = s.session.state.value
        s.session.changeAccount("00000000-0000-4000-8000-00000000000b")
        val id = Uuid.random().toString()
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.edit(id, 1, ItemEdit(brand = Change.Clear), before).error().kind)
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.delete(id, before).error().kind)
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.reanalyze(id, Uuid.random().toString(), before).error().kind)
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.completeManually(id, 1, ManualCompletion("a", "C026"), before).error().kind)
        assertEquals(ErrorKind.SESSION_CHANGED, s.repo.decideReview(id, 1, ReviewCommand(ReviewDecision.CONFIRM), before).error().kind)
        assertTrue(s.server.engine.requestHistory.isEmpty())
        s.server.engine.close()
    }

    @Test fun deleteIgnoresAnyBodyAndMalformedItemsAreInvalidResponses() = runTest {
        val session = MutableAuthSession(); session.changeAccount(owner)
        var body = ""
        var status = HttpStatusCode.NoContent
        val engine = MockEngine { respond(body, status, headersOf("Content-Type", "application/json")) }
        val repo = RemoteItemMutationRepository(session, purposeTransport(session, engine))
        val id = Uuid.random().toString()
        repo.delete(id).successValue()
        body = """{"unexpected":true}"""; status = HttpStatusCode.OK
        repo.delete(id).successValue()
        body = """{"id":5}"""
        assertEquals(ErrorKind.INVALID_RESPONSE, repo.edit(id, 1, ItemEdit(brand = Change.Clear)).error().kind)
        assertEquals(ErrorKind.INVALID_RESPONSE, repo.reanalyze(id, Uuid.random().toString()).error().kind)
        engine.close()
    }
}

private operator fun <T> List<T>.component6(): T = this[5]
