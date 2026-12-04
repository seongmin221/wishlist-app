package app.http

import app.apiRoutes
import app.testutil.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.*

class ArchiveRoutesTest {
    private val owner = UUID.fromString("00000000-0000-4000-8000-0000000000cc")

    private fun withApi(source: DataSource, storage: InMemoryMediaStorage = InMemoryMediaStorage(), block: suspend HttpClient.() -> Unit) = testApplication {
        application {
            installApiHttpSupport()
            routing { apiRoutes(source, { }, mediaWiring(source, storage)) { call -> call.request.headers["Test-Owner"]?.let(UUID::fromString) } }
        }
        client.block()
    }

    private suspend fun HttpClient.send(method: HttpMethod, path: String, body: String? = null, key: UUID? = null, as_: UUID? = owner) =
        request(path) {
            this.method = method
            as_?.let { header("Test-Owner", it.toString()) }
            key?.let { header("Idempotency-Key", it.toString()) }
            body?.let { contentType(ContentType.Application.Json); setBody(it) }
        }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private suspend fun HttpResponse.assertError(status: HttpStatusCode, code: String, details: JsonObject = JsonObject(emptyMap())) {
        assertEquals(status, this.status, bodyAsText())
        val error = json().getValue("error").jsonObject
        assertEquals(code, error.text("code")); assertEquals(details, error.getValue("details"))
    }

    private fun fields(vararg names: String) = buildJsonObject { putJsonArray("fields") { names.forEach { add(it) } } }

    @Test fun `the whole lifecycle works over HTTP with the documented shapes`() = withAnalysisDatabase { source ->
        val storage = InMemoryMediaStorage()
        val (media, objectKey) = insertMedia(source, owner); storage.put(objectKey, byteArrayOf(1))
        val purpose = insertPurpose(source, owner, "캠핑", null)
        val photo = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER", media = media, imageSource = "USER"))
        val plain = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        setCreatedAt(source, photo, "2026-10-01T00:00:00Z"); setCreatedAt(source, plain, "2026-10-02T00:00:00Z")
        withApi(source, storage) {
            val preview = send(HttpMethod.Get, "/v1/purposes/$purpose/archive-preview?purchasedItemId=$photo&limit=1")
            assertEquals(HttpStatusCode.OK, preview.status, preview.bodyAsText())
            val p = preview.json()
            assertEquals(listOf("purpose", "candidateCount", "candidateLimit", "analysisInProgressCount", "archivable", "blockingReason",
                "purchasedItem", "items", "nextCursor", "previewToken"), p.keys.toList())
            assertEquals(2, p.getValue("candidateCount").jsonPrimitive.int); assertEquals(500, p.getValue("candidateLimit").jsonPrimitive.int)
            assertEquals(true, p.getValue("archivable").jsonPrimitive.boolean); assertEquals(JsonNull, p.getValue("blockingReason"))
            assertEquals(photo.toString(), p.getValue("purchasedItem").jsonObject.text("id"))
            assertEquals(listOf(plain.toString()), p.getValue("items").jsonArray.map { it.jsonObject.text("id") })
            val token = p.text("previewToken")
            val next = send(HttpMethod.Get, "/v1/purposes/$purpose/archive-preview?purchasedItemId=$photo&limit=1&cursor=${p.text("nextCursor")}").json()
            assertEquals(listOf(photo.toString()), next.getValue("items").jsonArray.map { it.jsonObject.text("id") })
            assertEquals(token, next.text("previewToken"))
            send(HttpMethod.Get, "/v1/purposes/$purpose/archive-preview?limit=1&cursor=${p.text("nextCursor")}").assertError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_CURSOR")
            for (query in listOf("limit=0", "limit=101", "purchasedItemId=nope", "other=1", "limit=1&limit=2")) {
                send(HttpMethod.Get, "/v1/purposes/$purpose/archive-preview?$query").assertError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_QUERY")
            }

            val body = """{"expectedVersion":1,"previewToken":"$token","purchasedItemId":"$photo"}"""
            send(HttpMethod.Post, "/v1/purposes/$purpose/archives", body).assertError(HttpStatusCode.BadRequest, "INVALID_IDEMPOTENCY_KEY")
            send(HttpMethod.Post, "/v1/purposes/$purpose/archives", """{"expectedVersion":1,"previewToken":"$token"}""", UUID.randomUUID())
                .assertError(HttpStatusCode.UnprocessableEntity, "INVALID_ARCHIVE_INPUT")
            send(HttpMethod.Post, "/v1/purposes/$purpose/archives", """{"expectedVersion":0,"previewToken":"x","purchasedItemId":"y"}""", UUID.randomUUID())
                .assertError(HttpStatusCode.UnprocessableEntity, "INVALID_ARCHIVE_INPUT", fields("expectedVersion", "previewToken", "purchasedItemId"))
            send(HttpMethod.Post, "/v1/purposes/$purpose/archives", """{"expectedVersion":2,"previewToken":"$token","purchasedItemId":"$photo"}""", UUID.randomUUID())
                .assertError(HttpStatusCode.Conflict, "PURPOSE_VERSION_CONFLICT", buildJsonObject { put("currentVersion", 1) })
            val key = UUID.randomUUID()
            val created = send(HttpMethod.Post, "/v1/purposes/$purpose/archives", body, key)
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val archive = created.json().getValue("archive").jsonObject
            val id = archive.text("id")
            assertEquals("/v1/archives/$id", created.headers[HttpHeaders.Location])
            assertEquals(listOf("id", "title", "version", "archivedAt", "candidateCount", "purchasedItemId", "purpose"), archive.keys.toList())
            assertEquals(2, created.json().getValue("purposeVersion").jsonPrimitive.int)
            val replay = send(HttpMethod.Post, "/v1/purposes/$purpose/archives", body, key)
            assertEquals(HttpStatusCode.OK, replay.status); assertEquals("true", replay.headers["Idempotency-Replayed"])
            assertEquals(created.json(), replay.json())

            val list = send(HttpMethod.Get, "/v1/archives").json()
            assertEquals(1, list.getValue("totalCount").jsonPrimitive.int); assertEquals(JsonNull, list.getValue("nextCursor"))
            val entry = list.getValue("archives").jsonArray.single().jsonObject
            assertEquals(listOf(photo, plain).map { it.toString() }, entry.getValue("previews").jsonArray.map { it.jsonObject.text("itemId") })
            assertEquals(media.toString(), entry.getValue("previews").jsonArray[0].jsonObject.text("imageMediaId"))
            assertNotNull(entry.getValue("previews").jsonArray[0].jsonObject["imageUrl"]?.jsonPrimitive?.contentOrNull, "the snapshot image is signed")
            assertEquals(true, entry.getValue("purchasedItem").jsonObject.getValue("purchased").jsonPrimitive.boolean)
            val summary = send(HttpMethod.Get, "/v1/purposes?projection=SELECT").json().getValue("archiveSummary").jsonObject
            assertEquals(buildJsonObject { put("count", 1); putJsonArray("recentTitles") { add("캠핑") } }, summary)

            val detail = send(HttpMethod.Get, "/v1/archives/$id").json()
            assertEquals(listOf("EDIT_TITLE", "RESTORE", "DELETE"), detail.getValue("allowedActions").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("HEART", detail.getValue("purpose").jsonObject.text("iconKey"))
            val page = send(HttpMethod.Get, "/v1/archives/$id/items?limit=1").json()
            val first = page.getValue("items").jsonArray.single().jsonObject
            assertEquals(listOf("itemId", "position", "purchased", "productName", "brand", "price", "currency", "sourceUrl", "imageUrl",
                "imageMediaId", "category", "savedAt"), first.keys.toList())
            assertEquals(photo.toString(), first.text("itemId")); assertEquals("PUBLIC", first.getValue("category").jsonObject.text("kind"))
            val rest = send(HttpMethod.Get, "/v1/archives/$id/items?cursor=${page.text("nextCursor")}").json()
            assertEquals(listOf(plain.toString()), rest.getValue("items").jsonArray.map { it.jsonObject.text("itemId") })
            send(HttpMethod.Get, "/v1/archives/$id/items?cursor=garbage").assertError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_CURSOR")

            send(HttpMethod.Patch, "/v1/archives/$id", """{"expectedVersion":1,"title":"  "}""").assertError(HttpStatusCode.UnprocessableEntity, "INVALID_ARCHIVE_INPUT", fields("title"))
            send(HttpMethod.Patch, "/v1/archives/$id", """{"title":"제목"}""").assertError(HttpStatusCode.UnprocessableEntity, "INVALID_ARCHIVE_INPUT")
            val renamed = send(HttpMethod.Patch, "/v1/archives/$id", """{"expectedVersion":1,"title":"작년 캠핑"}""")
            assertEquals(HttpStatusCode.OK, renamed.status); assertEquals("작년 캠핑", renamed.json().text("title"))
            send(HttpMethod.Patch, "/v1/archives/$id", """{"expectedVersion":1,"title":"또"}""")
                .assertError(HttpStatusCode.Conflict, "ARCHIVE_VERSION_CONFLICT", buildJsonObject { put("currentVersion", 2) })

            val restoration = send(HttpMethod.Get, "/v1/archives/$id/restoration-preview").json()
            assertEquals(listOf("archiveId", "version", "purpose", "candidateCount", "purchasedItemId", "restorable", "blockingReason",
                "activePurposeCount", "purposeLimit", "categoryReassignmentCount", "categoryReassignmentItemIds", "previewToken"), restoration.keys.toList())
            assertEquals("캠핑", restoration.getValue("purpose").jsonObject.text("name"))
            val restoreBody = """{"expectedVersion":2,"previewToken":"${restoration.text("previewToken")}"}"""
            send(HttpMethod.Post, "/v1/archives/$id/restorations", restoreBody).assertError(HttpStatusCode.BadRequest, "INVALID_IDEMPOTENCY_KEY")
            val restoreKey = UUID.randomUUID()
            val restored = send(HttpMethod.Post, "/v1/archives/$id/restorations", restoreBody, restoreKey)
            assertEquals(HttpStatusCode.OK, restored.status, restored.bodyAsText())
            assertEquals(listOf("archiveId", "purpose", "restoredItemIds", "categoryReassignedItemIds"), restored.json().keys.toList())
            val again = send(HttpMethod.Post, "/v1/archives/$id/restorations", restoreBody, restoreKey)
            assertEquals("true", again.headers["Idempotency-Replayed"]); assertEquals(restored.json(), again.json())
            send(HttpMethod.Get, "/v1/archives/$id").assertError(HttpStatusCode.NotFound, "ARCHIVE_NOT_FOUND")
            assertEquals(HttpStatusCode.OK, send(HttpMethod.Get, "/v1/purposes/$purpose").status)
        }
    }

    @Test fun `deletion authentication and owner isolation follow the common error contract`() = withAnalysisDatabase { source ->
        val purpose = insertPurpose(source, owner, "목적", null)
        val empty = insertPurpose(source, owner, "빈 목적", null)
        seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        val id = source.archiveNow(owner, purpose).record.id
        val stranger = UUID.randomUUID()
        withApi(source) {
            assertEquals(HttpStatusCode.Unauthorized, send(HttpMethod.Get, "/v1/archives", as_ = null).status)
            assertEquals(HttpStatusCode.Unauthorized, send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":1}""", as_ = null).status)
            send(HttpMethod.Get, "/v1/archives/not-an-id").assertError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_ID")
            send(HttpMethod.Get, "/v1/purposes/not-an-id/archive-preview").assertError(HttpStatusCode.BadRequest, "INVALID_PURPOSE_ID")
            send(HttpMethod.Get, "/v1/archives/$id/restoration-preview?x=1").assertError(HttpStatusCode.BadRequest, "INVALID_ARCHIVE_QUERY")
            for (path in listOf("/v1/archives/$id", "/v1/archives/$id/items", "/v1/archives/$id/restoration-preview")) {
                send(HttpMethod.Get, path, as_ = stranger).assertError(HttpStatusCode.NotFound, "ARCHIVE_NOT_FOUND")
            }
            assertEquals(0, send(HttpMethod.Get, "/v1/archives", as_ = stranger).json().getValue("totalCount").jsonPrimitive.int)
            send(HttpMethod.Get, "/v1/purposes/$purpose/archive-preview").assertError(HttpStatusCode.NotFound, "PURPOSE_NOT_FOUND")
            val emptyPreview = send(HttpMethod.Get, "/v1/purposes/$empty/archive-preview").json()
            assertEquals("EMPTY_PURPOSE", emptyPreview.text("blockingReason")); assertEquals(JsonNull, emptyPreview.getValue("previewToken"))
            send(HttpMethod.Post, "/v1/purposes/$empty/archives", """{"expectedVersion":1,"previewToken":"${"a".repeat(64)}","purchasedItemId":null}""", UUID.randomUUID())
                .assertError(HttpStatusCode.Conflict, "ARCHIVE_EMPTY_PURPOSE")

            send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":"1"}""").assertError(HttpStatusCode.UnprocessableEntity, "INVALID_ARCHIVE_INPUT", fields("expectedVersion"))
            send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":1}""", as_ = stranger).assertError(HttpStatusCode.NotFound, "ARCHIVE_NOT_FOUND")
            send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":2}""")
                .assertError(HttpStatusCode.Conflict, "ARCHIVE_VERSION_CONFLICT", buildJsonObject { put("currentVersion", 1) })
            assertEquals(HttpStatusCode.NoContent, send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":1}""").status)
            assertEquals(HttpStatusCode.NoContent, send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":1}""").status)
            send(HttpMethod.Delete, "/v1/archives/$id", """{"expectedVersion":2}""").assertError(HttpStatusCode.NotFound, "ARCHIVE_NOT_FOUND")
            send(HttpMethod.Get, "/v1/archives/$id").assertError(HttpStatusCode.NotFound, "ARCHIVE_NOT_FOUND")
        }
    }
}
