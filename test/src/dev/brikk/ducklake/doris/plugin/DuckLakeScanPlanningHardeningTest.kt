package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeColumn
import dev.brikk.ducklake.catalog.DucklakeDataFile
import dev.brikk.ducklake.catalog.DucklakeDataFileCursor
import dev.brikk.ducklake.catalog.DucklakeDataFilePageEntry
import dev.brikk.ducklake.catalog.DucklakeFilePartitionCursor
import dev.brikk.ducklake.catalog.DucklakeFilePartitionValue
import dev.brikk.ducklake.catalog.DucklakeInlinedDataInfo
import dev.brikk.ducklake.catalog.DucklakePartitionField
import dev.brikk.ducklake.catalog.DucklakePartitionSpec
import dev.brikk.ducklake.catalog.DucklakePartitionTransform
import dev.brikk.ducklake.catalog.DucklakeReadSessionControl
import dev.brikk.ducklake.catalog.DucklakeSchema
import dev.brikk.ducklake.catalog.DucklakeTable
import org.apache.doris.connector.spi.ConnectorType
import org.apache.doris.connector.spi.DorisConnectorException
import org.apache.doris.connector.spi.mvcc.ConnectorMvccSnapshot
import org.apache.doris.connector.spi.pushdown.ConnectorAnd
import org.apache.doris.connector.spi.pushdown.ConnectorColumnRef
import org.apache.doris.connector.spi.pushdown.ConnectorComparison
import org.apache.doris.connector.spi.pushdown.ConnectorFilterConstraint
import org.apache.doris.connector.spi.pushdown.ConnectorLiteral
import org.apache.doris.connector.spi.scan.ConnectorScanContext
import org.apache.doris.connector.spi.scan.ConnectorScanRequest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/**
 * Targeted hardening tests for:
 * - `statsPrune` bounded active-file preflight and per-predicate inspected-file work charging
 * - per-file identity, hive-path, and bucket expansion guards
 * - non-blocking `whenCancelled` sticky signal + bounded lifecycle-owned cancel dispatcher
 * - F07 rewrite/flush retention between `applyFilter` and `planScan`
 */
internal class DuckLakeScanPlanningHardeningTest {

    @Test
    fun statsPrunePreflightsActiveFilesAndChargesInspectedFilesBeforeEachCall() {
        val columns = listOf(column(1L, "a", "int32", 0), column(2L, "b", "int32", 1))
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)

        // Active file count exceeds maxDataFiles -> fails BEFORE findDataFileIdsInRange runs.
        val statsCallsTooMany = AtomicInteger()
        val threeFiles = (1L..3L).map { dataFile(it, "f$it.parquet") }
        val overLimitCatalog = stubCatalog(
            columns = columns,
            findInRange = {
                statsCallsTooMany.incrementAndGet()
                emptyList()
            },
        )
        val overLimitMeta = DuckLakeConnectorMetadata(
            overLimitCatalog,
            planningLimits = DuckLakePlanningLimits(maxDataFiles = 2),
            readSource = FakeSource(threeFiles),
        )
        val predA = eq("a", 1)
        assertThatThrownBy { overLimitMeta.applyFilter(null, handle, ConnectorFilterConstraint(predA)) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max data files")
        assertThat(statsCallsTooMany.get()).isZero()

        // Even when findDataFileIdsInRange returns 0 kept IDs, each predicate charges activeFileCount
        // BEFORE invoking findDataFileIdsInRange so the 2nd predicate fails before running SQL.
        val statsCallsBudget = AtomicInteger()
        val tenFiles = (1L..10L).map { dataFile(it, "f$it.parquet") }
        val emptyMatchCatalog = stubCatalog(
            columns = columns,
            findInRange = {
                statsCallsBudget.incrementAndGet()
                emptyList()
            },
        )
        // Work breakdown for 10 files (pageSize=256):
        // columns(1+2=3) + predicates(2) + specs(1) + drainDataFiles(2 pages + 10 files = 12) = 18
        // predicate 1 pre-charge: 1 + 10 = 11 -> total 29 <= 35 (runs!)
        // predicate 2 pre-charge: 1 + 10 = 11 -> total 40 > 35 (refused BEFORE 2nd call!)
        val budgetMeta = DuckLakeConnectorMetadata(
            emptyMatchCatalog,
            planningLimits = DuckLakePlanningLimits(maxWorkUnits = 35L),
            readSource = FakeSource(tenFiles),
        )
        val twoPredicates = ConnectorAnd(listOf(eq("a", 1), eq("b", 2)))
        assertThatThrownBy { budgetMeta.applyFilter(null, handle, ConnectorFilterConstraint(twoPredicates)) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max planning work units")
        assertThat(statsCallsBudget.get()).isEqualTo(1)

        // Corrupt findDataFileIdsInRange returning more IDs than bounded active file count fails closed.
        val inflatedCatalog = stubCatalog(
            columns = columns,
            findInRange = { listOf(1L, 2L, 3L, 4L) },
        )
        val inflatedMeta = DuckLakeConnectorMetadata(
            inflatedCatalog,
            readSource = FakeSource(listOf(dataFile(1L, "f1.parquet"))),
        )
        assertThatThrownBy { inflatedMeta.applyFilter(null, handle, ConnectorFilterConstraint(predA)) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("exceeding bounded active file count")
    }

    @Test
    fun pathologicalPerFileIdentityAndHiveExpansionsFailBeforeReturningRanges() {
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)

        // Wide identity spec: 50 identity fields across 20 files (1000 field visits) with only 20 partition
        // value rows (1 per file) must fail closed under tight maxWorkUnits before returning ranges.
        val wideColumns = (1L..50L).map { id -> column(id, "p$id", "varchar", id - 1) }
        val wideFields = (0 until 50).map { idx ->
            DucklakePartitionField(idx, (idx + 1).toLong(), DucklakePartitionTransform.IDENTITY, null)
        }
        val wideSpec = DucklakePartitionSpec(10L, 1L, wideFields)
        val files = (1L..20L).map { id -> dataFile(id, "f$id.parquet", partitionId = 10L) }
        val oneValuePerFile = (1L..20L).associateWith { id ->
            listOf(DucklakeFilePartitionValue(id, 0, "v$id", 10L))
        }
        val identityProvider = DuckLakeScanPlanProvider(
            stubCatalog(columns = wideColumns),
            DuckLakePathResolver(stubCatalog(columns = wideColumns), "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS to "400"),
            FakeSource(files = files, specs = listOf(wideSpec), partitionValues = oneValuePerFile),
        )
        assertThatThrownBy { identityProvider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build()) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max planning work units")

        // Shared hive mapping: 40 hive partition columns on one mappingId referenced by 15 files
        // (600+ visits) must fail closed under tight maxWorkUnits before parsing/expanding all files.
        val hiveCols = (1L..40L).map { id -> column(id, "h$id", "varchar", id - 1) }
        val hivePathPrefix = (1L..40L).joinToString("/") { id -> "h$id=v" }
        val hiveFiles = (1L..15L).map { id -> dataFile(id, "$hivePathPrefix/f$id.parquet", mappingId = 7L) }
        val hiveNameMaps = mapOf(7L to (1L..40L).associateWith { id -> "h$id" })
        val hiveCatalog = stubCatalog(columns = hiveCols, partitionNameMaps = hiveNameMaps)
        val hiveProvider = DuckLakeScanPlanProvider(
            hiveCatalog,
            DuckLakePathResolver(hiveCatalog, "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS to "300"),
            FakeSource(files = hiveFiles),
        )
        assertThatThrownBy { hiveProvider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build()) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max planning work units")
    }

    @Test
    fun whenCancelledNeverBlocksOnJdbcCancelNetworkIoAndUsesLifecycleOwnedDispatcher() {
        val dispatcher = DuckLakeCancelDispatcher("test-cancel")
        val cancelStarted = CountDownLatch(1)
        val releaseBlockingCancel = CountDownLatch(1)
        val cancelThread = AtomicReference<Thread?>()
        val scanContext = ConnectorScanContext()
        try {
            val source = FakeSource(files = listOf(dataFile(1L, "a.parquet")))
            assertThatThrownBy {
                DuckLakePlanningReader.runControlled(
                    readSource = source,
                    context = PlanningExecutionContext(
                        limits = DuckLakePlanningLimits.DEFAULT,
                        scanContext = scanContext,
                        cancelDispatcher = dispatcher,
                        cancelAction = { control ->
                            cancelThread.set(Thread.currentThread())
                            cancelStarted.countDown()
                            releaseBlockingCancel.await(5, TimeUnit.SECONDS)
                            control.cancel()
                        },
                    ),
                ) { budget ->
                    val startNanos = System.nanoTime()
                    // Calling scanContext.cancel() MUST return immediately even though cancelAction blocks!
                    scanContext.cancel()
                    val cancelCallMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
                    assertThat(cancelCallMillis).isLessThan(500L)
                    // Wait while the read session is still active so the worker starts the blocking cancelAction.
                    assertThat(cancelStarted.await(2, TimeUnit.SECONDS)).isTrue()
                    // Sticky signal still throws immediately while cancelAction remains blocked on releaseBlockingCancel.
                    budget.checkActive()
                }
            }.isInstanceOf(CancellationException::class.java)

            assertThat(cancelThread.get()).isNotNull()
            assertThat(cancelThread.get()).isNotSameAs(Thread.currentThread())
            assertThat(cancelThread.get()!!.isDaemon).isTrue()
        } finally {
            releaseBlockingCancel.countDown()
            dispatcher.close()
        }
        assertThat(dispatcher.dispatch { }).isFalse()
    }

    @Test
    fun f07RewriteOrInlineFlushBetweenApplyFilterAndPlanScanRetainsUnknownReplacementFiles() {
        val columns = listOf(column(1L, "region", "varchar", 0))
        val file1 = dataFile(1L, "us-1.parquet")
        val file2 = dataFile(2L, "eu-2.parquet")
        val file3Replacement = dataFile(3L, "us-compacted-3.parquet")
        val file4Flushed = dataFile(4L, "inline-flushed-4.parquet")

        val activeFiles = AtomicReference(listOf(file1, file2))
        val source = object : FakeSource() {
            override fun getDataFilesPage(
                tableId: Long,
                snapshotId: Long,
                after: DucklakeDataFileCursor?,
                limit: Int,
            ): List<DucklakeDataFilePageEntry> = activeFiles.get()
                .sortedBy { it.dataFileId }
                .map { DucklakeDataFilePageEntry(DucklakeDataFileCursor(it.dataFileId, null), it) }
                .filter { after == null || isStrictlyAfter(it.cursor, after) }
                .take(limit)
        }
        // Stats prune keeps file1 (region='us') and excludes file2 (region='eu').
        val catalog = stubCatalog(columns = columns, findInRange = { listOf(1L) })
        val metadata = DuckLakeConnectorMetadata(catalog, readSource = source)
        val provider = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            emptyMap(),
            source,
        )

        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)
        val filter = ConnectorComparison(
            ConnectorComparison.Operator.EQ,
            ConnectorColumnRef("region", ConnectorType.of("STRING")),
            ConnectorLiteral(ConnectorType.of("STRING"), "us"),
        )
        val prunedHandle = metadata.applyFilter(null, handle, ConnectorFilterConstraint(filter))
            .orElseThrow()
            .handle as DuckLakeTableHandle

        assertThat(prunedHandle.prunedFileIds).containsExactly(1L)
        assertThat(prunedHandle.prunedExcludedFileIds).containsExactly(2L)

        // Normal query without concurrent rewrite: file2 stays pruned, only file1 is scanned.
        val normalRanges = provider.planScan(null, ConnectorScanRequest.builder(prunedHandle, emptyList()).build())
        assertThat(normalRanges.map { it.path.orElseThrow() }).containsExactly("/warehouse/main/t/us-1.parquet")

        // Simulate F07 rewrite + inline flush at the same pinned snapshot between applyFilter and planScan:
        // file1 was replaced by file3, and inline rows flushed into file4; file2 is still excluded.
        activeFiles.set(listOf(file2, file3Replacement, file4Flushed))
        val rewrittenRanges = provider.planScan(null, ConnectorScanRequest.builder(prunedHandle, emptyList()).build())
        assertThat(rewrittenRanges.map { it.path.orElseThrow() }).containsExactlyInAnyOrder(
            "/warehouse/main/t/us-compacted-3.parquet",
            "/warehouse/main/t/inline-flushed-4.parquet",
        )

        // Re-pinning to another snapshot clears stale prune metadata.
        val repinned = metadata.applySnapshot(
            null,
            prunedHandle,
            ConnectorMvccSnapshot.builder().snapshotId(4L).build(),
        ) as DuckLakeTableHandle
        assertThat(repinned.snapshotId).isEqualTo(4L)
        assertThat(repinned.pushedFilter).isNull()
        assertThat(repinned.prunedFileIds).isNull()
        assertThat(repinned.prunedExcludedFileIds).isNull()
    }

    private fun eq(col: String, value: Int): ConnectorComparison = ConnectorComparison(
        ConnectorComparison.Operator.EQ,
        ConnectorColumnRef(col, ConnectorType.of("INT")),
        ConnectorLiteral(ConnectorType.of("INT"), value),
    )

    private open class FakeSource(
        private val files: List<DucklakeDataFile> = emptyList(),
        private val specs: List<DucklakePartitionSpec> = emptyList(),
        private val partitionValues: Map<Long, List<DucklakeFilePartitionValue>> = emptyMap(),
    ) : DuckLakePlanningReadSource {
        override fun <T> readSession(control: DucklakeReadSessionControl, action: Supplier<T>): T = action.get()

        override fun getDataFilesPage(
            tableId: Long,
            snapshotId: Long,
            after: DucklakeDataFileCursor?,
            limit: Int,
        ): List<DucklakeDataFilePageEntry> = files
            .sortedBy { it.dataFileId }
            .map { DucklakeDataFilePageEntry(DucklakeDataFileCursor(it.dataFileId, null), it) }
            .filter { after == null || isStrictlyAfter(it.cursor, after) }
            .take(limit)

        override fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> = specs

        override fun getFilePartitionValuesByFileIdsPage(
            tableId: Long,
            snapshotId: Long,
            dataFileIds: Collection<Long>,
            after: DucklakeFilePartitionCursor?,
            limit: Int,
        ): List<DucklakeFilePartitionValue> {
            val requested = dataFileIds.toHashSet()
            return partitionValues
                .filterKeys { it in requested }
                .values
                .flatten()
                .sortedWith(compareBy<DucklakeFilePartitionValue>({ it.dataFileId }, { it.partitionKeyIndex }))
                .filter { value ->
                    after == null || isStrictlyAfter(
                        DucklakeFilePartitionCursor(value.dataFileId, value.partitionKeyIndex),
                        after,
                    )
                }
                .take(limit)
        }
    }

    private fun dataFile(
        id: Long,
        path: String,
        partitionId: Long? = null,
        mappingId: Long? = null,
    ): DucklakeDataFile = DucklakeDataFile(
        id, 1L, 1L, null, id, path, true, "parquet",
        10L, 128L, 16L, 0L, partitionId,
        null, null, null, null, mappingId, null, null,
    )

    private fun column(id: Long, name: String, type: String, order: Long): DucklakeColumn =
        DucklakeColumn(id, 1L, null, 1L, order, name, type, true, null, null)

    private fun stubCatalog(
        columns: List<DucklakeColumn> = emptyList(),
        partitionNameMaps: Map<Long, Map<Long, String>> = emptyMap(),
        findInRange: () -> List<Long> = { emptyList() },
    ): DucklakeCatalog = Proxy.newProxyInstance(
        DucklakeCatalog::class.java.classLoader,
        arrayOf(DucklakeCatalog::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getCurrentSnapshotId" -> 5L
            "getSchema" -> DucklakeSchema(1L, UUID(0L, 1L), 1L, null, "main", "main/", true)
            "getTableById" -> DucklakeTable(1L, UUID(0L, 2L), 1L, null, 1L, "t", "t/", true)
            "getDataPath" -> "/warehouse"
            "hasInlinedDeletes" -> false
            "getInlinedDataInfos" -> emptyList<DucklakeInlinedDataInfo>()
            "getTableColumns" -> columns
            "getPartitionNameMaps" -> partitionNameMaps
            "getNameMaps" -> emptyMap<Long, Map<Long, String>>()
            "findDataFileIdsInRange" -> findInRange()
            "readSession" -> (args[0] as Supplier<*>).get()
            "close" -> null
            else -> throw UnsupportedOperationException("Unexpected catalog call: ${method.name}")
        }
    } as DucklakeCatalog
}
