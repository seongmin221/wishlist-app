package app.archive

import app.persistence.inTransaction
import java.util.UUID
import javax.sql.DataSource

/** ARC-03/04/05. Records and snapshots only; no live purpose or category is joined. */
class ArchiveReadService(private val dataSource: DataSource) {
    fun list(owner: UUID, limit: Int, after: ArchivePosition?): ArchiveListPage {
        require(limit in 1..ArchiveLimits.LIST_MAX_PAGE)
        return dataSource.inTransaction(readOnly = true) { c ->
            val rows = ArchiveRepository.page(c, owner, after, limit + 1)
            val page = rows.take(limit)
            val heads = ArchiveRepository.heads(c, owner, page.map { it.id }, ArchiveLimits.LIST_PREVIEWS)
            ArchiveListPage(
                page.map { record ->
                    val head = heads[record.id].orEmpty()
                    ArchiveSummary(record, head.filter { it.position < ArchiveLimits.LIST_PREVIEWS }, head.firstOrNull { it.purchased })
                },
                ArchiveRepository.count(c, owner),
                page.lastOrNull()?.takeIf { rows.size > limit }?.let { ArchivePosition(it.archivedAt, it.id) },
            )
        }
    }

    fun get(owner: UUID, id: UUID): ArchiveSummary = dataSource.inTransaction(readOnly = true) { c ->
        val record = ArchiveRepository.find(c, owner, id) ?: throw ArchiveException("ARCHIVE_NOT_FOUND")
        ArchiveSummary(record, emptyList(), ArchiveRepository.purchased(c, owner, id))
    }

    fun items(owner: UUID, id: UUID, limit: Int, after: Int?): ArchiveItemPage {
        require(limit in 1..ArchiveLimits.MAX_PAGE)
        return dataSource.inTransaction(readOnly = true) { c ->
            ArchiveRepository.find(c, owner, id) ?: throw ArchiveException("ARCHIVE_NOT_FOUND")
            val rows = ArchiveRepository.items(c, owner, id, after, limit + 1)
            val page = rows.take(limit)
            ArchiveItemPage(page, page.lastOrNull()?.takeIf { rows.size > limit }?.position)
        }
    }
}
