package app.archive

import app.persistence.OwnerStructureLock
import app.persistence.inTransaction
import app.purpose.PurposeInputPolicy
import java.util.UUID
import javax.sql.DataSource

/** ARC-06. Only the record title changes; the purpose snapshot and the archived purpose row stay as they were. */
class ArchiveTitleService(private val dataSource: DataSource) {
    fun rename(owner: UUID, id: UUID, expectedVersion: Int, title: String): ArchiveSummary {
        if (!PurposeInputPolicy.validateName(title)) throw ArchiveException("INVALID_ARCHIVE_INPUT", fields = setOf("title"))
        return dataSource.inTransaction { c ->
            OwnerStructureLock.lock(c, owner)
            val record = ArchiveRepository.find(c, owner, id, lock = true) ?: throw ArchiveException("ARCHIVE_NOT_FOUND")
            if (record.version != expectedVersion) throw ArchiveException("ARCHIVE_VERSION_CONFLICT", record.version)
            if (record.title != title) ArchiveRepository.updateTitle(c, owner, id, title)
            ArchiveSummary(checkNotNull(ArchiveRepository.find(c, owner, id)), emptyList(), ArchiveRepository.purchased(c, owner, id))
        }
    }
}
