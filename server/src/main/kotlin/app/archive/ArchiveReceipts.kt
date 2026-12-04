package app.archive

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal data class StoredReceipt(val fingerprint: String, val body: JsonObject)

/** ARC-02/ARC-08 success receipts with the result body (schema v1) and ARC-09 deletion receipts. Callers hold the owner lock. */
internal object ArchiveReceipts {
    const val CREATE = "CREATE_ARCHIVE"
    const val RESTORE = "RESTORE_ARCHIVE"
    private const val SCHEMA = 1

    fun find(c: Connection, owner: UUID, operation: String, key: UUID): StoredReceipt? = c.prepareStatement(
        "select request_fingerprint, result_json::text from archive_receipts where owner_id=? and operation=? and idempotency_key=?",
    ).use { s ->
        s.setObject(1, owner); s.setString(2, operation); s.setObject(3, key)
        s.executeQuery().use { r ->
            if (!r.next()) null else StoredReceipt(r.getString(1), Json.parseToJsonElement(r.getString(2)).jsonObject.also {
                check(it.getValue("schema").jsonPrimitive.int == SCHEMA) { "unknown archive receipt schema" }
            })
        }
    }

    fun save(c: Connection, owner: UUID, operation: String, key: UUID, fingerprint: String, archive: UUID, body: JsonObject) = c.prepareStatement("""
        insert into archive_receipts(owner_id,operation,idempotency_key,request_fingerprint,archive_id,result_json) values (?,?,?,?,?,?::jsonb)
    """.trimIndent()).use { s ->
        s.setObject(1, owner); s.setString(2, operation); s.setObject(3, key); s.setString(4, fingerprint); s.setObject(5, archive)
        s.setString(6, body.toString()); check(s.executeUpdate() == 1)
    }

    fun deletionVersion(c: Connection, owner: UUID, archive: UUID): Int? = c.prepareStatement(
        "select expected_version from archive_deletion_receipts where owner_id=? and archive_id=?",
    ).use { s -> s.setObject(1, owner); s.setObject(2, archive); s.executeQuery().use { r -> if (r.next()) r.getInt(1) else null } }

    fun saveDeletion(c: Connection, owner: UUID, archive: UUID, version: Int) = c.prepareStatement(
        "insert into archive_deletion_receipts(owner_id,archive_id,expected_version) values (?,?,?)",
    ).use { s -> s.setObject(1, owner); s.setObject(2, archive); s.setInt(3, version); check(s.executeUpdate() == 1) }

    fun encode(result: ArchiveCreationResult): JsonObject = buildJsonObject {
        put("schema", SCHEMA)
        val r = result.record
        put("id", r.id.toString()); put("title", r.title); put("version", r.version); put("archivedAt", r.archivedAt.toString())
        put("candidateCount", r.candidateCount); put("purchasedItemId", r.purchasedItemId?.toString())
        putJsonObject("purpose") {
            put("id", r.purpose.id.toString()); put("name", r.purpose.name); put("description", r.purpose.description)
            put("colorKey", r.purpose.colorKey); put("iconKey", r.purpose.iconKey)
        }
        put("purposeVersion", result.purposeVersion)
    }

    fun decodeCreation(body: JsonObject): ArchiveCreationResult {
        val p = body.getValue("purpose").jsonObject
        return ArchiveCreationResult(ArchiveRecord(
            UUID.fromString(body.string("id")), body.string("title"), body.getValue("version").jsonPrimitive.int,
            Instant.parse(body.string("archivedAt")), body.getValue("candidateCount").jsonPrimitive.int,
            PurposeSnapshot(UUID.fromString(p.string("id")), p.string("name"), p.nullable("description"), p.string("colorKey"), p.string("iconKey")),
            body.nullable("purchasedItemId")?.let(UUID::fromString),
        ), body.getValue("purposeVersion").jsonPrimitive.int, replayed = true)
    }

    fun encode(result: RestorationResult): JsonObject = buildJsonObject {
        put("schema", SCHEMA)
        put("archiveId", result.archiveId.toString()); put("purposeId", result.purposeId.toString()); put("purposeVersion", result.purposeVersion)
        put("candidateCount", result.candidateCount); put("membershipVersion", result.membershipVersion)
        putJsonArray("restoredItemIds") { result.restoredItemIds.forEach { add(JsonPrimitive(it.toString())) } }
        putJsonArray("categoryReassignedItemIds") { result.categoryReassignedItemIds.forEach { add(JsonPrimitive(it.toString())) } }
    }

    fun decodeRestoration(body: JsonObject) = RestorationResult(
        UUID.fromString(body.string("archiveId")), UUID.fromString(body.string("purposeId")), body.getValue("purposeVersion").jsonPrimitive.int,
        body.getValue("candidateCount").jsonPrimitive.long, body.getValue("membershipVersion").jsonPrimitive.int,
        body.getValue("restoredItemIds").jsonArray.map { UUID.fromString(it.jsonPrimitive.content) },
        body.getValue("categoryReassignedItemIds").jsonArray.map { UUID.fromString(it.jsonPrimitive.content) },
        replayed = true,
    )

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.nullable(key: String) = getValue(key).takeUnless { it == JsonNull }?.jsonPrimitive?.content
}
