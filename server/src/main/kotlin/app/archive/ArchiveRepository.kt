package app.archive

import java.sql.Connection
import java.sql.ResultSet
import java.time.ZoneOffset
import java.util.UUID

/** SQL over archive records and their snapshot. Writers hold the owner structure lock. */
internal object ArchiveRepository {
    private const val RECORD = """a.id, a.title, a.version, a.archived_at, a.candidate_count, a.purpose_id, a.purpose_name,
        a.purpose_description, a.purpose_color_key, a.purpose_icon_key, a.purchased_item_id"""
    private const val ITEM = """s.item_id, s.position, s.purchased, s.product_name, s.product_brand, s.product_price, s.product_currency,
        s.source_url, s.product_image_url, s.media_asset_id, m.object_key, s.category_kind, s.category_id, s.category_name,
        s.category_parent_id, s.item_created_at"""
    private const val ITEM_JOIN = "left join media_assets m on m.owner_id=s.owner_id and m.id=s.media_asset_id and m.status='READY'"

    fun find(c: Connection, owner: UUID, id: UUID, lock: Boolean = false): ArchiveRecord? =
        c.prepareStatement("select $RECORD from archives a where a.owner_id=? and a.id=?${if (lock) " for update" else ""}").use { s ->
            s.setObject(1, owner); s.setObject(2, id); s.executeQuery().use { r -> if (r.next()) record(r) else null }
        }

    /** Newest first; the boundary is exclusive. */
    fun page(c: Connection, owner: UUID, after: ArchivePosition?, limit: Int): List<ArchiveRecord> =
        c.prepareStatement("select $RECORD from archives a where a.owner_id=?${if (after == null) "" else " and (a.archived_at,a.id) < (?,?)"} " +
            "order by a.archived_at desc, a.id desc limit ?").use { s ->
            var i = 1
            s.setObject(i++, owner)
            if (after != null) { s.setObject(i++, after.archivedAt.atOffset(ZoneOffset.UTC)); s.setObject(i++, after.id) }
            s.setInt(i, limit)
            s.executeQuery().use { r -> buildList { while (r.next()) add(record(r)) } }
        }

    fun count(c: Connection, owner: UUID): Long = c.prepareStatement("select count(*) from archives where owner_id=?").use { s ->
        s.setObject(1, owner); s.executeQuery().use { r -> check(r.next()); r.getLong(1) }
    }

    fun recentTitles(c: Connection, owner: UUID, limit: Int): List<String> =
        c.prepareStatement("select title from archives where owner_id=? order by archived_at desc, id desc limit ?").use { s ->
            s.setObject(1, owner); s.setInt(2, limit); s.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }

    /** Snapshot rows of one record from position [after] (exclusive), in position order. */
    fun items(c: Connection, owner: UUID, archive: UUID, after: Int?, limit: Int): List<ArchiveItem> =
        c.prepareStatement("select $ITEM from archive_items s $ITEM_JOIN where s.owner_id=? and s.archive_id=? and s.position > ? " +
            "order by s.position limit ?").use { s ->
            s.setObject(1, owner); s.setObject(2, archive); s.setInt(3, after ?: -1); s.setInt(4, limit)
            s.executeQuery().use { r -> buildList { while (r.next()) add(item(r)) } }
        }

    /** The first [limit] snapshot rows of each record plus its purchased row, keyed by record. */
    fun heads(c: Connection, owner: UUID, archives: List<UUID>, limit: Int): Map<UUID, List<ArchiveItem>> {
        if (archives.isEmpty()) return emptyMap()
        return c.prepareStatement("select s.archive_id, $ITEM from archive_items s $ITEM_JOIN " +
            "where s.owner_id=? and s.archive_id=any(?) and (s.position < ? or s.purchased) order by s.archive_id, s.position").use { s ->
            s.setObject(1, owner); s.setArray(2, c.createArrayOf("uuid", archives.toTypedArray())); s.setInt(3, limit)
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.getObject(1, UUID::class.java) to item(r)) } }
        }.groupBy({ it.first }, { it.second })
    }

    fun purchased(c: Connection, owner: UUID, archive: UUID): ArchiveItem? =
        c.prepareStatement("select $ITEM from archive_items s $ITEM_JOIN where s.owner_id=? and s.archive_id=? and s.purchased").use { s ->
            s.setObject(1, owner); s.setObject(2, archive); s.executeQuery().use { r -> if (r.next()) item(r) else null }
        }

    /** Original item IDs of a record in SQL ID order. */
    fun itemIds(c: Connection, owner: UUID, archive: UUID): List<UUID> =
        c.prepareStatement("select item_id from archive_items where owner_id=? and archive_id=? order by item_id").use { s ->
            s.setObject(1, owner); s.setObject(2, archive)
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.getObject(1, UUID::class.java)) } }
        }

    /**
     * Copies the purpose and every listed candidate. Position 0 is the purchased item, then createdAt DESC, id DESC as in the
     * purpose list. Category names come from live categories only, which is all an ACTIVE item can reference.
     */
    fun insert(c: Connection, owner: UUID, purpose: UUID, items: List<UUID>, purchased: UUID?): ArchiveRecord {
        val id = UUID.randomUUID()
        c.prepareStatement("""
            insert into archives(id,owner_id,purpose_id,title,purpose_name,purpose_description,purpose_color_key,purpose_icon_key,
                purchased_item_id,candidate_count)
            select ?,owner_id,id,name,name,description,color_key,icon_key,?,? from purposes where owner_id=? and id=?
        """.trimIndent()).use { s ->
            s.setObject(1, id); s.setObject(2, purchased); s.setInt(3, items.size); s.setObject(4, owner); s.setObject(5, purpose)
            check(s.executeUpdate() == 1)
        }
        c.prepareStatement("""
            insert into archive_items(archive_id,owner_id,position,item_id,purchased,product_name,product_brand,product_price,
                product_currency,source_url,product_image_url,media_asset_id,category_kind,category_id,category_name,category_parent_id,
                item_created_at)
            select ?, i.owner_id, (row_number() over (order by i.id is not distinct from ?::uuid desc, i.created_at desc, i.id desc) - 1)::int,
                i.id, i.id is not distinct from ?::uuid, i.product_name, i.product_brand, i.product_price, i.product_currency, i.source_url,
                i.product_image_url, m.id,
                case when cc.id is not null then 'CUSTOM' when pc.id is not null then 'PUBLIC' end,
                coalesce(cc.id::text, pc.id), coalesce(cc.name, pc.name), coalesce(cc.parent_id, pc.parent_id), i.created_at
            from wishlist_items i
            left join public_categories pc on pc.id=i.category_id
            left join custom_categories cc on cc.owner_id=i.owner_id and cc.id=i.custom_category_id and cc.deleted_at is null
            left join media_assets m on m.owner_id=i.owner_id and m.id=i.media_asset_id and m.status='READY'
            where i.owner_id=? and i.id=any(?)
        """.trimIndent()).use { s ->
            s.setObject(1, id); s.setObject(2, purchased); s.setObject(3, purchased); s.setObject(4, owner)
            s.setArray(5, c.createArrayOf("uuid", items.toTypedArray()))
            check(s.executeUpdate() == items.size)
        }
        return checkNotNull(find(c, owner, id))
    }

    /** Jobs of every listed item, locked after the items in item ID then job ID order. */
    fun lockJobs(c: Connection, items: List<UUID>): List<Pair<UUID, String>> = c.prepareStatement(
        "select id, stage from analysis_jobs where wishlist_item_id=any(?) order by wishlist_item_id, id for update",
    ).use { s ->
        s.setArray(1, c.createArrayOf("uuid", items.toTypedArray()))
        s.executeQuery().use { r -> buildList { while (r.next()) add(r.getObject(1, UUID::class.java) to r.getString(2)) } }
    }

    fun updateTitle(c: Connection, owner: UUID, id: UUID, title: String) =
        c.prepareStatement("update archives set title=?, version=version+1, updated_at=clock_timestamp() where owner_id=? and id=?").use { s ->
            s.setString(1, title); s.setObject(2, owner); s.setObject(3, id); check(s.executeUpdate() == 1)
        }

    /** Removes the record; its snapshot rows go with it. */
    fun remove(c: Connection, owner: UUID, id: UUID) = c.prepareStatement("delete from archives where owner_id=? and id=?").use { s ->
        s.setObject(1, owner); s.setObject(2, id); check(s.executeUpdate() == 1)
    }

    private fun record(r: ResultSet) = ArchiveRecord(
        r.getObject("id", UUID::class.java), r.getString("title"), r.getInt("version"), r.getTimestamp("archived_at").toInstant(),
        r.getInt("candidate_count"),
        PurposeSnapshot(r.getObject("purpose_id", UUID::class.java), r.getString("purpose_name"), r.getString("purpose_description"),
            r.getString("purpose_color_key"), r.getString("purpose_icon_key")),
        r.getObject("purchased_item_id", UUID::class.java),
    )

    private fun item(r: ResultSet) = ArchiveItem(
        r.getObject("item_id", UUID::class.java), r.getInt("position"), r.getBoolean("purchased"), r.getString("product_name"),
        r.getString("product_brand"), r.getBigDecimal("product_price"), r.getString("product_currency"), r.getString("source_url"),
        r.getString("product_image_url"), r.getObject("media_asset_id", UUID::class.java), r.getString("object_key"),
        r.getString("category_kind")?.let { ArchiveCategory(r.getString("category_id"), it, r.getString("category_name"), r.getString("category_parent_id")) },
        r.getTimestamp("item_created_at").toInstant(),
    )
}
