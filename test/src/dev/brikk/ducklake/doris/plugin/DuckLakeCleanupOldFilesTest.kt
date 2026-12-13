package dev.brikk.ducklake.doris.plugin

import java.lang.reflect.Proxy
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeFileKind
import dev.brikk.ducklake.catalog.DucklakeRetainedFileReference
import dev.brikk.ducklake.catalog.DucklakeScheduledFileEntry
import dev.brikk.ducklake.catalog.DucklakeScheduledFileReference
import dev.brikk.ducklake.catalog.DucklakeTableFilePathRef

import org.apache.doris.connector.spi.DorisConnectorException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * Covers bounded `cleanup_old_files` orchestration in [DuckLakeProcedureOps]: single pinned read
 * view paging all eligible rows via `listScheduledFilePage` + scanning retained DATA/DELETE once,
 * cancelling exact retained-owned obsolete tuples before storage effects (never in dry run),
 * deferring path-overlap entries, chunked delete/ack with retries, fresh snapshot race guard,
 * cancellation, and fail-closed budgets with zero partial side effects.
 */
internal class DuckLakeCleanupOldFilesTest {

    private val oldSchedule: OffsetDateTime = OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
    private val youngSchedule: OffsetDateTime = OffsetDateTime.of(2026, 12, 13, 0, 0, 0, 0, ZoneOffset.UTC)

    private fun scheduled(
        id: Long,
        path: String,
        relative: Boolean,
        scheduleStart: OffsetDateTime = oldSchedule,
    ) = DucklakeScheduledFileEntry(
        dataFileId = id,
        path = path,
        pathIsRelative = relative,
        scheduleStart = scheduleStart,
    )

    private fun retained(
        fileId: Long,
        schemaPath: String?,
        schemaRelative: Boolean?,
        tablePath: String?,
        tableRelative: Boolean?,
        path: String,
        pathRelative: Boolean,
    ) = DucklakeRetainedFileReference(
        fileId = fileId,
        pathRef = DucklakeTableFilePathRef(
            schemaId = 10L,
            schemaPath = schemaPath,
            schemaPathIsRelative = schemaRelative,
            tableId = 20L,
            tablePath = tablePath,
            tablePathIsRelative = tableRelative,
            path = path,
            pathIsRelative = pathRelative,
        ),
    )

    private fun ops(
        catalog: FakeCatalog,
        blobStore: FakeBlobStore,
        properties: Map<String, String> = mapOf("storage.warehouse" to "s3://ducklake/data"),
        isCancelled: () -> Boolean = { false },
    ) = DuckLakeProcedureOps(catalog, properties, isCancelled) { blobStore }

    @Test
    fun advertisesCleanupOldFiles() {
        val ops = DuckLakeProcedureOps(FakeCatalog(), emptyMap()) { FakeBlobStore() }
        assertThat(ops.getSupportedProcedures()).contains("cleanup_old_files")
    }

    @Test
    fun plansAllPagesInOnePinnedSessionScansRetainedOnceAndAcksInChunks() {
        val entries = (1L..5L).map { id -> scheduled(id, "batch/f$id.parquet", true) }
        val cat = FakeCatalog(
            scheduled = entries.toMutableList(),
            retainedData = listOf(retained(99L, "sales", true, "orders", true, "live.parquet", true)),
        )
        val store = FakeBlobStore()
        val props = mapOf(
            "storage.warehouse" to "s3://ducklake/data",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
        )

        val res = ops(cat, store, props).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )

        assertThat(res.rows.single()).containsExactly("false", "30d", "5", "0")
        assertThat(cat.pageCursors).containsExactly(null, entries[1], entries[3])
        assertThat(cat.retainedDataCalls).isEqualTo(1)
        assertThat(cat.retainedDeleteCalls).isEqualTo(1)
        assertThat(cat.readSessionCount).isEqualTo(2) // 1 pinned plan + 1 fresh snapshot check
        assertThat(cat.removeBatchSizes).containsExactly(2, 2, 1)
        assertThat(cat.remainingScheduled()).isEmpty()
    }

    @Test
    fun dryRunCountsAllEligiblePagesWithoutFirstBatchUndercountOrStarvationAndNeverCancels() {
        val exactRetained1 = scheduled(10L, "sales/orders/ducklake-live-1.parquet", true)
        val exactRetained2 = scheduled(11L, "sales/orders/ducklake-live-2.parquet", true)
        val eligible1 = scheduled(20L, "a/f1.parquet", true)
        val eligible2 = scheduled(21L, "a/f2.parquet", true)
        val eligible3 = scheduled(22L, "a/f3.parquet", true)
        val cat = FakeCatalog(
            scheduled = mutableListOf(exactRetained1, exactRetained2, eligible1, eligible2, eligible3),
            retainedData = listOf(
                retained(10L, "sales", true, "orders", true, "ducklake-live-1.parquet", true),
                retained(11L, "sales", true, "orders", true, "ducklake-live-2.parquet", true),
            ),
        )
        val store = FakeBlobStore()
        val props = mapOf(
            "storage.warehouse" to "s3://ducklake/data",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
        )

        val res = ops(cat, store, props).execute(
            null, null, "cleanup_old_files",
            mapOf("retention_threshold" to "30d", "dry_run" to "true"), null, emptyList(),
        )

        // Page 1 held only retained tuples, yet pages 2-3 were still counted with zero starvation.
        assertThat(res.rows.single()).containsExactly("true", "30d", "3", "0")
        assertThat(store.deleteRequested).isEmpty()
        assertThat(cat.removedEntries).isEmpty() // NEVER cancel obsolete tuples in dry run
        assertThat(cat.readSessionCount).isEqualTo(1)
    }

    @Test
    fun cancelsExactRetainedOwnedObsoleteTuplesBeforeStorageWhileDeferringPathOverlap() {
        val exactDataObsolete = scheduled(10L, "sales/orders/ducklake-data.parquet", true)
        val exactDeleteObsolete = scheduled(20L, "s3n://ducklake/data/sales/orders/ducklake-del.puffin", false)
        val pathOverlapDifferentId = scheduled(999L, "sales/orders/ducklake-data.parquet", true)
        val dirPrefixOverlap = scheduled(998L, "sales/orders/ducklake-ds/ducklake-part.parquet", true)
        // Global-root relative file shares basename with a table file -> distinct namespace -> deletable.
        val globalRootDeletable = scheduled(30L, "ducklake-data.parquet", true)

        val events = mutableListOf<String>()
        val cat = FakeCatalog(
            scheduled = mutableListOf(
                exactDataObsolete, exactDeleteObsolete, pathOverlapDifferentId, dirPrefixOverlap, globalRootDeletable,
            ),
            retainedData = listOf(
                retained(10L, "sales", true, "orders", true, "ducklake-data.parquet", true),
                retained(11L, "sales", true, "orders", true, "s3a://ducklake/data/sales/orders/ducklake-ds", false),
            ),
            retainedDelete = listOf(
                retained(20L, "sales", true, "orders", true, "ducklake-del.puffin", true),
            ),
            dataPath = "s3a://ducklake/data",
            onRemove = { batch -> events.add("remove:${batch.map { it.dataFileId }}") },
        )
        val store = FakeBlobStore(onDelete = { uris -> events.add("delete:$uris") })
        val props = mapOf(
            "storage.warehouse" to "s3://wrong-bucket/wrong-root",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
        )

        val res = ops(cat, store, props).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )

        assertThat(res.rows.single()).containsExactly("false", "30d", "1", "0")
        // Exact retained-owned obsolete tuples are cancelled BEFORE storage deletion.
        assertThat(events).containsExactly(
            "remove:[10, 20]",
            "delete:[s3a://ducklake/data/ducklake-data.parquet]",
            "remove:[30]",
        )
        assertThat(store.deleteRequested).containsExactly("s3a://ducklake/data/ducklake-data.parquet")
        assertThat(cat.remainingScheduled()).containsExactlyInAnyOrder(pathOverlapDifferentId, dirPrefixOverlap)
    }

    @Test
    fun noPartialSideEffectsWhenTraversalBudgetFailsOnLaterPage() {
        val entries = (1L..4L).map { id -> scheduled(id, "batch/f$id.parquet", true) }
        val cat = FakeCatalog(
            scheduled = entries.toMutableList(),
            retainedData = listOf(retained(1L, "batch", true, "", true, "f1.parquet", true)),
        )
        val store = FakeBlobStore()
        // Page size 2, max entries 3 -> page 1 (2 entries) succeeds, page 2 hits budget before ANY delete or cancel.
        val props = mapOf(
            "storage.warehouse" to "s3://ducklake/data",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to "3",
        )

        assertThatThrownBy {
            ops(cat, store, props).execute(
                null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("traversed entry budget")

        assertThat(store.deleteRequested).isEmpty()
        assertThat(cat.removedEntries).isEmpty()
        assertThat(cat.remainingScheduled()).containsExactlyElementsOf(entries)
    }

    @Test
    fun snapshotAdvanceBeforeLiveEffectsAbortsWithoutCancellingOrDeleting() {
        val exactObsolete = scheduled(10L, "sales/orders/live.parquet", true)
        val deletable = scheduled(20L, "a/f1.parquet", true)
        val cat = FakeCatalog(
            scheduled = mutableListOf(exactObsolete, deletable),
            retainedData = listOf(retained(10L, "sales", true, "orders", true, "live.parquet", true)),
            advanceSnapshotAfterFirstSession = true,
        )
        val store = FakeBlobStore()

        assertThatThrownBy {
            ops(cat, store).execute(
                null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("snapshot advanced")

        assertThat(store.deleteRequested).isEmpty()
        assertThat(cat.removedEntries).isEmpty()
        assertThat(cat.remainingScheduled()).containsExactly(exactObsolete, deletable)
    }

    @Test
    fun honorsCancellationBeforeStorageAndBetweenChunks() {
        val e1 = scheduled(1L, "a/f1.parquet", true)
        val e2 = scheduled(2L, "a/f2.parquet", true)
        val cancelled = AtomicBoolean(false)
        val cat = FakeCatalog(scheduled = mutableListOf(e1, e2))
        val store = FakeBlobStore(onDelete = { cancelled.set(true) })
        val props = mapOf(
            "storage.warehouse" to "s3://ducklake/data",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "1",
        )

        assertThatThrownBy {
            ops(cat, store, props, isCancelled = cancelled::get).execute(
                null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
            )
        }.isInstanceOf(CancellationException::class.java)
        // Cancelled after chunk 1's delete before chunk 1 ack / chunk 2 delete; chunk 2 never touched.
        assertThat(store.deleteRequested).containsExactly("s3://ducklake/data/a/f1.parquet")
    }

    @Test
    fun onlyRemovesExactEntriesForBlobsActuallyDeletedAndSupportsRetries() {
        val e1 = scheduled(1L, "a/f1.parquet", true)
        val e2 = scheduled(2L, "a/f2.parquet", true)
        val cat = FakeCatalog(scheduled = mutableListOf(e1, e2))
        val failingStore = FakeBlobStore(failUris = setOf("s3://ducklake/data/a/f2.parquet"))
        val first = ops(cat, failingStore).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )

        assertThat(cat.removedEntries).containsExactly(e1)
        assertThat(cat.remainingScheduled()).containsExactly(e2)
        assertThat(first.rows.single()).containsExactly("false", "30d", "1", "1")

        val recoveredStore = FakeBlobStore()
        val retry = ops(cat, recoveredStore).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )
        assertThat(recoveredStore.deleteRequested).containsExactly("s3://ducklake/data/a/f2.parquet")
        assertThat(cat.removedEntries).containsExactly(e1, e2)
        assertThat(cat.remainingScheduled()).isEmpty()
        assertThat(retry.rows.single()).containsExactly("false", "30d", "1", "0")
    }

    @Test
    fun exactRemovalPreservesOtherRowsSharingDataFileId() {
        val eligible = scheduled(700L, "a/old.parquet", relative = true, scheduleStart = oldSchedule)
        val youngSameId = scheduled(700L, "a/young.parquet", relative = true, scheduleStart = youngSchedule)
        val cat = FakeCatalog(scheduled = mutableListOf(eligible, youngSameId))
        val store = FakeBlobStore()

        val res = ops(cat, store).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )

        assertThat(res.rows.single()).containsExactly("false", "30d", "1", "0")
        assertThat(cat.removedEntries).containsExactly(eligible)
        assertThat(cat.remainingScheduled()).containsExactly(youngSameId)
    }

    @Test
    fun failsClosedOnOversizedPageOrStalledCursor() {
        val oversized = FakeCatalog(
            scheduled = mutableListOf(scheduled(1L, "a/f1.parquet", true), scheduled(2L, "a/f2.parquet", true)),
            ignoreLimit = true,
        )
        val store = FakeBlobStore()
        assertThatThrownBy {
            ops(
                oversized, store,
                mapOf(
                    "storage.warehouse" to "s3://ducklake/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "1",
                ),
            ).execute(null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("exceeding SQL page limit")
        assertThat(store.deleteRequested).isEmpty()

        val stalled = FakeCatalog(
            scheduled = mutableListOf(scheduled(1L, "a/f1.parquet", true), scheduled(2L, "a/f2.parquet", true)),
            stallScheduledCursor = true,
        )
        assertThatThrownBy {
            ops(
                stalled, store,
                mapOf(
                    "storage.warehouse" to "s3://ducklake/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "1",
                ),
            ).execute(null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("cursor did not advance")
        assertThat(store.deleteRequested).isEmpty()
    }

    @Test
    fun defersAgedScheduledEntriesWhenSameResolvedPathHasYoungOrUndatedScheduledRow() {
        val agedOverlappingYoung = scheduled(1L, "shared/ducklake-young.parquet", relative = true)
        val agedOverlappingUndated = scheduled(2L, "s3://ducklake/data/shared/ducklake-undated.parquet", relative = false)
        val agedIndependent = scheduled(3L, "shared/ducklake-safe.parquet", relative = true)
        val protectedRefs = listOf(
            DucklakeScheduledFileReference(101L, "s3a://ducklake/data/shared/ducklake-young.parquet", false),
            DucklakeScheduledFileReference(102L, "shared/ducklake-undated.parquet", true),
            DucklakeScheduledFileReference(103L, "shared/ducklake-other-future.parquet", true),
        )
        val cat = FakeCatalog(
            scheduled = mutableListOf(agedOverlappingYoung, agedOverlappingUndated, agedIndependent),
            protectedScheduled = protectedRefs,
        )
        val store = FakeBlobStore()
        val props = mapOf(
            "storage.warehouse" to "s3://ducklake/data",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
        )

        val dry = ops(cat, store, props).execute(
            null, null, "cleanup_old_files",
            mapOf("retention_threshold" to "30d", "dry_run" to "true"), null, emptyList(),
        )
        assertThat(dry.rows.single()).containsExactly("true", "30d", "1", "0")
        assertThat(store.deleteRequested).isEmpty()
        assertThat(cat.protectedPageCursors).containsExactly(null, protectedRefs[1])

        val live = ops(cat, store, props).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )
        assertThat(live.rows.single()).containsExactly("false", "30d", "1", "0")
        assertThat(store.deleteRequested).containsExactly("s3://ducklake/data/shared/ducklake-safe.parquet")
        assertThat(cat.removedEntries).containsExactly(agedIndependent)
        assertThat(cat.remainingScheduled()).containsExactlyInAnyOrder(agedOverlappingYoung, agedOverlappingUndated)
    }

    @Test
    fun noPartialSideEffectsWhenProtectedScheduledScanExceedsBudgetOrStalls() {
        val eligible = scheduled(1L, "a/f1.parquet", true)
        val protectedRefs = listOf(
            DucklakeScheduledFileReference(10L, "b/p1.parquet", true),
            DucklakeScheduledFileReference(11L, "b/p2.parquet", true),
        )
        val overBudget = FakeCatalog(
            scheduled = mutableListOf(eligible),
            protectedScheduled = protectedRefs,
        )
        val store = FakeBlobStore()
        assertThatThrownBy {
            ops(
                overBudget, store,
                mapOf(
                    "storage.warehouse" to "s3://ducklake/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to "2",
                ),
            ).execute(null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("protected scheduled references")
            .hasMessageContaining("traversed entry budget")
        assertThat(store.deleteRequested).isEmpty()
        assertThat(overBudget.removedEntries).isEmpty()

        val stalled = FakeCatalog(
            scheduled = mutableListOf(eligible),
            protectedScheduled = protectedRefs,
            stallProtectedCursor = true,
        )
        assertThatThrownBy {
            ops(
                stalled, store,
                mapOf(
                    "storage.warehouse" to "s3://ducklake/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "1",
                ),
            ).execute(null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("cursor did not advance")
        assertThat(store.deleteRequested).isEmpty()
        assertThat(stalled.removedEntries).isEmpty()
    }

    @Test
    fun emptyScheduleDeletesNothingAndTouchesNoStorage() {
        val cat = FakeCatalog(scheduled = mutableListOf())
        val store = FakeBlobStore()
        val res = ops(cat, store).execute(
            null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
        )
        assertThat(store.deleteRequested).isEmpty()
        assertThat(cat.removedEntries).isEmpty()
        assertThat(cat.protectedPageCursors).isEmpty()
        assertThat(res.rows.single()).containsExactly("false", "30d", "0", "0")
    }

    @Test
    fun retentionBelowFloorIsRejectedBeforeTouchingCatalog() {
        val cat = FakeCatalog(scheduled = mutableListOf(scheduled(1L, "a/f.parquet", true)))
        val store = FakeBlobStore()
        assertThatThrownBy {
            ops(cat, store).execute(
                null, null, "cleanup_old_files", mapOf("retention_threshold" to "1h"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("below the minimum")
        assertThat(cat.readSessionCount).isZero()
        assertThat(store.deleteRequested).isEmpty()
    }

    @Test
    fun relativePathWithNoWarehouseRootFailsLoud() {
        val cat = FakeCatalog(scheduled = mutableListOf(scheduled(1L, "a/f.parquet", true)), dataPath = null)
        val store = FakeBlobStore()
        assertThatThrownBy {
            ops(cat, store, properties = emptyMap()).execute(
                null, null, "cleanup_old_files", mapOf("retention_threshold" to "30d"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("no warehouse root")
    }

    @Test
    fun rejectsWhereAndPartitionClauses() {
        val ops = ops(FakeCatalog(), FakeBlobStore())
        assertThatThrownBy {
            ops.execute(null, null, "cleanup_old_files", emptyMap(), null, listOf("p1"))
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("PARTITION")
    }

    // ---- S3 URI parser (pure) ----

    @Test
    fun parsesS3Uris() {
        assertThat(S3WarehouseBlobStore.parseS3Uri("s3://bucket/a/b/c.parquet")).isEqualTo("bucket" to "a/b/c.parquet")
        assertThat(S3WarehouseBlobStore.parseS3Uri("s3a://b/k")).isEqualTo("b" to "k")
        assertThat(S3WarehouseBlobStore.parseS3Uri("S3://B/Key")).isEqualTo("B" to "Key")
    }

    @Test
    fun rejectsBadS3Uris() {
        for (bad in listOf("hdfs://b/k", "file:///x", "s3://bucketonly", "s3:///nokey", "s3://b/", "notauri")) {
            assertThatThrownBy { S3WarehouseBlobStore.parseS3Uri(bad) }
                .describedAs("uri %s", bad)
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    private class FakeBlobStore(
        private val failUris: Set<String> = emptySet(),
        private val onDelete: (Collection<String>) -> Unit = {},
    ) : WarehouseBlobStore {
        val deleteRequested = mutableListOf<String>()
        override fun delete(uris: Collection<String>): BlobDeleteResult {
            deleteRequested.addAll(uris)
            onDelete(uris)
            val deleted = uris.filter { it !in failUris }.toSet()
            val failed = uris.filter { it in failUris }.associateWith { "simulated failure" }
            return BlobDeleteResult(deleted, failed)
        }

        override fun list(prefixUri: String): List<BlobEntry> = emptyList()
    }

    private class FakeCatalog(
        private val scheduled: MutableList<DucklakeScheduledFileEntry> = mutableListOf(),
        private val protectedScheduled: List<DucklakeScheduledFileReference> = emptyList(),
        private val retainedData: List<DucklakeRetainedFileReference> = emptyList(),
        private val retainedDelete: List<DucklakeRetainedFileReference> = emptyList(),
        private val dataPath: String? = null,
        private val ignoreLimit: Boolean = false,
        private val stallScheduledCursor: Boolean = false,
        private val stallProtectedCursor: Boolean = false,
        private val advanceSnapshotAfterFirstSession: Boolean = false,
        private val onRemove: (Collection<DucklakeScheduledFileEntry>) -> Unit = {},
    ) : DucklakeCatalog by throwingDelegate() {

        val pageCursors = mutableListOf<DucklakeScheduledFileEntry?>()
        val protectedPageCursors = mutableListOf<DucklakeScheduledFileReference?>()
        val removedEntries = mutableListOf<DucklakeScheduledFileEntry>()
        val removeBatchSizes = mutableListOf<Int>()
        var retainedDataCalls = 0
        var retainedDeleteCalls = 0
        var readSessionCount = 0
        private var snapshotId = 10L
        private var inReadSession = false

        fun remainingScheduled(): List<DucklakeScheduledFileEntry> = scheduled.toList()

        override fun <T> readSession(action: Supplier<T>): T {
            check(!inReadSession) { "Nested readSession not expected" }
            readSessionCount++
            if (advanceSnapshotAfterFirstSession && readSessionCount > 1) {
                snapshotId++
            }
            inReadSession = true
            return try {
                action.get()
            } finally {
                inReadSession = false
            }
        }

        override val currentSnapshotId: Long
            get() {
                check(inReadSession) { "currentSnapshotId must run inside a pinned readSession" }
                return snapshotId
            }

        override fun getCleanupDataPath(): String? {
            check(inReadSession) { "getCleanupDataPath must run inside a pinned readSession" }
            return dataPath
        }

        override fun listScheduledFilePage(
            olderThan: Instant,
            after: DucklakeScheduledFileEntry?,
            limit: Int,
        ): List<DucklakeScheduledFileEntry> {
            check(inReadSession) { "listScheduledFilePage must run inside a pinned readSession" }
            require(limit in 1..1024) { "limit out of bounds: $limit" }
            pageCursors.add(after)
            if (stallScheduledCursor && after != null) {
                return listOf(after)
            }
            val eligible = scheduled.filter { it.scheduleStart.toInstant().isBefore(olderThan) }
            val startIndex = if (after == null) 0 else eligible.indexOf(after) + 1
            val tail = eligible.drop(startIndex)
            return if (ignoreLimit) tail else tail.take(limit)
        }

        override fun listProtectedScheduledFileReferencePage(
            olderThan: Instant,
            after: DucklakeScheduledFileReference?,
            limit: Int,
        ): List<DucklakeScheduledFileReference> {
            check(inReadSession) { "listProtectedScheduledFileReferencePage must run inside a pinned readSession" }
            require(limit in 1..1024) { "limit out of bounds: $limit" }
            protectedPageCursors.add(after)
            if (stallProtectedCursor && after != null) {
                return listOf(after)
            }
            val youngFromQueue = scheduled
                .filter { !it.scheduleStart.toInstant().isBefore(olderThan) }
                .map { DucklakeScheduledFileReference(it.dataFileId, it.path, it.pathIsRelative) }
            val combined = (protectedScheduled + youngFromQueue).distinct()
            val startIndex = if (after == null) 0 else combined.indexOf(after) + 1
            return combined.drop(startIndex).take(limit)
        }

        override fun listRetainedFileReferencePage(
            kind: DucklakeFileKind,
            afterFileId: Long?,
            limit: Int,
        ): List<DucklakeRetainedFileReference> {
            check(inReadSession) { "listRetainedFileReferencePage must run inside a pinned readSession" }
            require(limit in 1..1024) { "limit out of bounds: $limit" }
            val source = when (kind) {
                DucklakeFileKind.DATA -> {
                    retainedDataCalls++
                    retainedData
                }
                DucklakeFileKind.DELETE -> {
                    retainedDeleteCalls++
                    retainedDelete
                }
            }
            val filtered = if (afterFileId == null) source else source.filter { it.fileId > afterFileId }
            return filtered.take(limit)
        }

        override fun removeSelectedScheduledFiles(entries: Collection<DucklakeScheduledFileEntry>) {
            check(!inReadSession) { "removeSelectedScheduledFiles must run outside readSession" }
            require(entries.size <= 1024) { "Too many selected scheduled files: ${entries.size}" }
            onRemove(entries)
            removeBatchSizes.add(entries.size)
            removedEntries.addAll(entries)
            val toRemove = entries.toSet()
            scheduled.removeAll { it in toRemove }
        }

        companion object {
            private fun throwingDelegate(): DucklakeCatalog =
                Proxy.newProxyInstance(
                    DucklakeCatalog::class.java.classLoader,
                    arrayOf(DucklakeCatalog::class.java),
                ) { _, method, _ ->
                    throw NotImplementedError("FakeCatalog does not implement ${method.name}")
                } as DucklakeCatalog
        }
    }
}
