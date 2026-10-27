package app.archive

import app.analysis.AnalysisLane
import app.candidates.CandidateException
import app.candidates.CandidateMoveRequest
import app.candidates.CandidateMoveService
import app.candidates.MoveSelection
import app.testutil.*
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.*

class ArchiveConcurrencyTest {
    private fun <A, B> race(left: () -> A, right: () -> B): Pair<Result<A>, Result<B>> {
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a = pool.submit(Callable { barrier.await(10, TimeUnit.SECONDS); runCatching(left) })
            val b = pool.submit(Callable { barrier.await(10, TimeUnit.SECONDS); runCatching(right) })
            return a.get(30, TimeUnit.SECONDS) to b.get(30, TimeUnit.SECONDS)
        } finally { pool.shutdownNow() }
    }

    private fun Result<*>.code(): String = when (val e = exceptionOrNull()) {
        null -> "OK"
        is ArchiveException -> e.code
        is CandidateException -> e.code
        else -> throw e
    }

    private fun awaitLockWaiter(source: DataSource) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (analysisScalar(source, "select count(*) from pg_stat_activity where wait_event_type='Lock'") == "0") {
            check(System.nanoTime() < deadline) { "no session waited for a lock" }
            Thread.sleep(5)
        }
    }

    /** Runs [first] until it holds its item locks, then starts [second] and lets [first] commit once [second] waits. */
    private fun <T> behindArchive(source: DataSource, owner: UUID, purpose: UUID, second: () -> T): Pair<ArchiveCreationResult, Result<T>> {
        val preview = source.archivePreview(owner, purpose)
        val locked = CountDownLatch(1); val release = CountDownLatch(1)
        val service = ArchiveCreationService(source) { locked.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val archive = pool.submit(Callable { service.archive(owner, purpose, UUID.randomUUID(), ArchiveCreationRequest(preview.purpose.version, preview.previewToken!!, null)) })
            check(locked.await(10, TimeUnit.SECONDS))
            val other = pool.submit(Callable { runCatching(second) })
            awaitLockWaiter(source)
            release.countDown()
            return archive.get(30, TimeUnit.SECONDS) to other.get(30, TimeUnit.SECONDS)
        } finally { pool.shutdownNow() }
    }

    @Test fun `the same key twice archives once and replays the stored result`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        repeat(3) { round ->
            val purpose = insertPurpose(source, owner, "목적$round", null)
            repeat(3) { seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER")) }
            val preview = source.archivePreview(owner, purpose)
            val key = UUID.randomUUID()
            val (a, b) = race({ source.createArchive(owner, purpose, 1, preview.previewToken!!, key = key) },
                { source.createArchive(owner, purpose, 1, preview.previewToken!!, key = key) })
            assertEquals(setOf(false, true), setOf(a.getOrThrow().replayed, b.getOrThrow().replayed))
            assertEquals(a.getOrThrow().copy(replayed = false), b.getOrThrow().copy(replayed = false))
        }
        assertEquals(3, archiveRows(source)); assertEquals(9, archiveSnapshotRows(source)); assertEquals(3, archiveReceiptRows(source, "CREATE_ARCHIVE"))
    }

    @Test fun `a move or a Worker result waiting behind an archive finds the purpose and items already archived`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        val purpose = insertPurpose(source, owner, "목적", null)
        val member = seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        val outsider = seedItem(source, owner)
        val (archived, moved) = behindArchive(source, owner, purpose) {
            CandidateMoveService(source).move(owner, purpose, UUID.randomUUID(), CandidateMoveRequest(1, listOf(MoveSelection(outsider, 3, null))))
        }
        assertEquals("PURPOSE_NOT_FOUND", moved.code())
        assertEquals(listOf(member), source.archiveItems(owner, archived.record.id).items.map { it.itemId })
        assertEquals("ACTIVE", itemColumns(source, outsider, "lifecycle_status")["lifecycle_status"])

        val second = insertPurpose(source, owner, "두 번째", null)
        val running = processingItem(source, owner, AnalysisLane.GENERAL, "purpose_id='$second',purpose_source='USER',product_name='분석 중'")
        val claim = claimJob(source, running.jobId)
        savePending(source, claim, "C026")
        val (_, finished) = behindArchive(source, owner, second) { finish(source, claim) }
        assertTrue(finished.isSuccess)
        assertEquals(mapOf("lifecycle_status" to "ARCHIVED", "analysis_status" to "FAILED_RETRYABLE", "product_name" to "분석 중"),
            itemColumns(source, running.itemId, "lifecycle_status", "analysis_status", "product_name"))
        assertEquals("CANCELLED", jobStage(source, running.jobId))
    }

    @Test fun `restore delete and title races leave exactly one winner and a consistent state`() = withAnalysisDatabase { source ->
        val owner = UUID.randomUUID()
        repeat(4) { round ->
            val purpose = insertPurpose(source, owner, "목적$round", null)
            val items = List(2) { seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER")) }
            val archive = source.archiveNow(owner, purpose).record
            val preview = source.restorationPreview(owner, archive.id)
            val (restored, deleted) = race({ source.restoreArchive(owner, archive.id, 1, preview.previewToken!!) },
                { source.deleteArchive(owner, archive.id, 1) })
            assertEquals(setOf("OK", "ARCHIVE_NOT_FOUND"), setOf(restored.code(), deleted.code()))
            val lifecycle = if (restored.isSuccess) "ACTIVE" else "DELETED"
            assertEquals(lifecycle, purposeState(source, purpose)["lifecycle"])
            assertTrue(items.all { itemColumns(source, it, "lifecycle_status")["lifecycle_status"] == lifecycle })
            assertEquals(0, archiveRows(source)); assertEquals(0, archiveSnapshotRows(source))
            if (restored.isSuccess) source.archiveNow(owner, purpose).record.let { source.deleteArchive(owner, it.id, 1) }
        }
        repeat(4) { round ->
            val purpose = insertPurpose(source, owner, "제목$round", null)
            seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
            val archive = source.archiveNow(owner, purpose).record
            val preview = source.restorationPreview(owner, archive.id)
            val (renamed, restored) = race({ source.renameArchive(owner, archive.id, 1, "새 제목") },
                { source.restoreArchive(owner, archive.id, 1, preview.previewToken!!) })
            assertTrue(setOf(renamed.code(), restored.code()) in setOf(setOf("OK", "ARCHIVE_VERSION_CONFLICT"), setOf("ARCHIVE_NOT_FOUND", "OK")),
                "${renamed.code()} / ${restored.code()}")
            assertEquals(if (restored.isSuccess) "ACTIVE" else "ARCHIVED", purposeState(source, purpose)["lifecycle"])
            assertEquals("제목$round", analysisScalar(source, "select name from purposes where id='$purpose'"))
            if (restored.isFailure) assertEquals("새 제목", source.archiveDetail(owner, archive.id).record.title)
        }
        val purpose = insertPurpose(source, owner, "같은 key", null)
        seedItem(source, owner, ItemSeed(purpose = purpose, purposeSource = "USER"))
        val archive = source.archiveNow(owner, purpose).record
        val preview = source.restorationPreview(owner, archive.id)
        val key = UUID.randomUUID()
        val receipts = archiveReceiptRows(source, "RESTORE_ARCHIVE")
        val (a, b) = race({ source.restoreArchive(owner, archive.id, 1, preview.previewToken!!, key) },
            { source.restoreArchive(owner, archive.id, 1, preview.previewToken!!, key) })
        assertEquals(setOf(false, true), setOf(a.getOrThrow().replayed, b.getOrThrow().replayed))
        assertEquals("ACTIVE", purposeState(source, purpose)["lifecycle"]); assertEquals(receipts + 1, archiveReceiptRows(source, "RESTORE_ARCHIVE"))
    }
}
