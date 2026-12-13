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
import dev.brikk.ducklake.doris.plugin.cache.FakeConnectorContext
import org.apache.doris.connector.spi.ConnectorType
import org.apache.doris.connector.spi.DorisConnectorException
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
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Supplier

/**
 * Deterministic unit tests for bounded scan planning, cursor validation, aggregate path/work
 * limits, deadline enforcement, and API30 [ConnectorScanContext] cancellation.
 */
internal class DuckLakeScanPlanningBoundsTest {

    private val baseProps = mapOf(
        DuckLakeConnectorProperties.METADATA_URL to "jdbc:postgresql://127.0.0.1:1/lake",
        DuckLakeConnectorProperties.METADATA_USER to "user",
        DuckLakeConnectorProperties.STORAGE_WAREHOUSE to "/tmp/warehouse",
    )

    @Test
    fun planningLimitsDefaultsAndTightening() {
        val defaults = DuckLakePlanningLimits.from(emptyMap())
        assertThat(defaults.pageSize).isEqualTo(256)
        assertThat(defaults.maxPages).isEqualTo(256)
        assertThat(defaults.maxDataFiles).isEqualTo(4096)
        assertThat(defaults.maxPartitionValues).isEqualTo(16_384)
        assertThat(defaults.maxPathBytes).isEqualTo(4L * 1024L * 1024L)
        assertThat(defaults.maxWorkUnits).isEqualTo(100_000L)
        assertThat(defaults.timeoutMillis).isEqualTo(30_000L)
        assertThat(defaults.jdbcTimeoutSeconds()).isEqualTo(30)

        val tightened = DuckLakePlanningLimits.from(
            mapOf(
                DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "16",
                DuckLakeConnectorProperties.PLANNING_MAX_PAGES to "10",
                DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "50",
                DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES to "100",
                DuckLakeConnectorProperties.PLANNING_MAX_PATH_BYTES to "8192",
                DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS to "500",
                DuckLakeConnectorProperties.PLANNING_TIMEOUT to "250ms",
            ),
        )
        assertThat(tightened.pageSize).isEqualTo(16)
        assertThat(tightened.maxPages).isEqualTo(10)
        assertThat(tightened.maxDataFiles).isEqualTo(50)
        assertThat(tightened.maxPartitionValues).isEqualTo(100)
        assertThat(tightened.maxPathBytes).isEqualTo(8192L)
        assertThat(tightened.maxWorkUnits).isEqualTo(500L)
        assertThat(tightened.timeoutMillis).isEqualTo(250L)
        // Sub-second timeouts still round up to 1s for JDBC while the millisecond deadline stays exact.
        assertThat(tightened.jdbcTimeoutSeconds()).isEqualTo(1)
        // Unit-level internal limits still support sub-250ms deterministic deadline tests.
        assertThat(DuckLakePlanningLimits(timeoutMillis = 50L).jdbcTimeoutSeconds()).isEqualTo(1)
    }

    @Test
    fun planningLimitsRejectInvalidAndAboveCeilingBeforeConnecting() {
        val invalidCases = listOf(
            DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "0",
            DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "1025",
            DuckLakeConnectorProperties.PLANNING_MAX_PAGES to "0",
            DuckLakeConnectorProperties.PLANNING_MAX_PAGES to "257",
            DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "-1",
            DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "4097",
            DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES to "0",
            DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES to "16385",
            DuckLakeConnectorProperties.PLANNING_MAX_PATH_BYTES to "0",
            DuckLakeConnectorProperties.PLANNING_MAX_PATH_BYTES to "4194305",
            DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS to "0",
            DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS to "100001",
            DuckLakeConnectorProperties.PLANNING_TIMEOUT to "0ms",
            DuckLakeConnectorProperties.PLANNING_TIMEOUT to "100ms",
            DuckLakeConnectorProperties.PLANNING_TIMEOUT to "249ms",
            DuckLakeConnectorProperties.PLANNING_TIMEOUT to "31s",
            DuckLakeConnectorProperties.PLANNING_TIMEOUT to "1.5s",
            DuckLakeConnectorProperties.PLANNING_TIMEOUT to "abc",
        )
        val provider = DuckLakeConnectorProvider()
        for ((key, value) in invalidCases) {
            val props = baseProps + (key to value)
            assertThatThrownBy { provider.validateProperties(props) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining(key)
            assertThatThrownBy {
                DuckLakeConnector(props, FakeConnectorContext("bounds", 1L)).preCreateValidation(null)
            }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining(key)
        }
    }

    @Test
    fun utf8ByteLengthMatchesExactEncoding() {
        val validSamples = listOf(
            "",
            "abc/123.parquet",
            "café/naïve",
            "日本語/路径",
            "emoji/\uD83D\uDE80/rocket",
        )
        for (sample in validSamples) {
            assertThat(DuckLakePlanningBudget.utf8ByteLength(sample))
                .describedAs("UTF-8 length for %s", sample)
                .isEqualTo(sample.toByteArray(Charsets.UTF_8).size.toLong())
        }
        // Unpaired surrogates conservatively charge 3 bytes (U+FFFD), never undercounting UTF-8 encoders.
        val loneSurrogate = "lone-\uD800-tail"
        assertThat(DuckLakePlanningBudget.utf8ByteLength(loneSurrogate))
            .isEqualTo(13L)
            .isGreaterThanOrEqualTo(loneSurrogate.toByteArray(Charsets.UTF_8).size.toLong())
    }

    @Test
    fun multiPageDataFilesAndScopedPartitionValuesSucceedAndTrackProgress() {
        val files = (1L..5L).map { id -> dataFile(id, "part-$id.parquet", partitionId = 10L) }
        val partValues = (1L..5L).associateWith { id ->
            listOf(DucklakeFilePartitionValue(id, 0, "region-$id", 10L))
        }
        val spec = DucklakePartitionSpec(10L, 1L, listOf(DucklakePartitionField(0, 2L, DucklakePartitionTransform.IDENTITY, null)))
        val source = FakePagedReadSource(files = files, specs = listOf(spec), partitionValues = partValues)
        val catalog = stubCatalog(
            columns = listOf(column(1L, "id", "int32", 0), column(2L, "region", "varchar", 1)),
        )
        val provider = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "2"),
            source,
        )
        val scanContext = ConnectorScanContext()
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L, prunedFileIds = setOf(2L, 4L))
        val ranges = provider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).scanContext(scanContext).build())

        assertThat(ranges).hasSize(2)
        assertThat(ranges.map { it.partitionValues.getValue("region") }).containsExactly("region-2", "region-4")
        // 5 files at page size 2 -> pages (2, 2, 1, 0) = 4 data-file pages.
        assertThat(source.dataFilePageCalls).isEqualTo(4)
        // Only the 2 pruned target file IDs are requested from the by-ID partition API.
        assertThat(source.requestedPartitionFileIds).containsExactly(listOf(2L, 4L))
        assertThat(scanContext.describeProgress()).contains("5").contains("2")
    }

    @Test
    fun refusesWhenPageBudgetCannotAffordTerminalEmptyPage() {
        val files = listOf(dataFile(1L, "a.parquet"), dataFile(2L, "b.parquet"))
        val source = FakePagedReadSource(files = files)
        val catalog = stubCatalog()
        val provider = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            mapOf(
                DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "2",
                DuckLakeConnectorProperties.PLANNING_MAX_PAGES to "1",
            ),
            source,
        )
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)
        assertThatThrownBy { provider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build()) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max planning pages")
    }

    @Test
    fun refusesMaxDataFilesPartitionValuesPathBytesAndWorkUnitsBeforeReturningRanges() {
        val files = (1L..3L).map { id -> dataFile(id, "file-$id.parquet", partitionId = 10L) }
        val partValues = (1L..3L).associateWith { id ->
            listOf(DucklakeFilePartitionValue(id, 0, "val-$id", 10L))
        }
        val spec = DucklakePartitionSpec(10L, 1L, listOf(DucklakePartitionField(0, 2L, DucklakePartitionTransform.IDENTITY, null)))
        val catalog = stubCatalog(
            columns = listOf(column(1L, "id", "int32", 0), column(2L, "region", "varchar", 1)),
        )
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)

        fun planWith(extra: Map<String, String>) {
            val provider = DuckLakeScanPlanProvider(
                catalog,
                DuckLakePathResolver(catalog, "/warehouse"),
                extra,
                FakePagedReadSource(files = files, specs = listOf(spec), partitionValues = partValues),
            )
            provider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
        }

        assertThatThrownBy { planWith(mapOf(DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "2")) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max data files")

        assertThatThrownBy { planWith(mapOf(DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES to "2")) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max partition values")

        assertThatThrownBy { planWith(mapOf(DuckLakeConnectorProperties.PLANNING_MAX_PATH_BYTES to "60")) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max path/metadata bytes")

        assertThatThrownBy { planWith(mapOf(DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS to "5")) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max planning work units")
    }

    @Test
    fun refusesOversizedPagesNonProgressingCursorsAndDuplicateDataFiles() {
        val catalog = stubCatalog()
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)
        val file1 = dataFile(1L, "a.parquet")
        val file2 = dataFile(2L, "b.parquet")

        val oversized = object : FakePagedReadSource() {
            override fun getDataFilesPage(tableId: Long, snapshotId: Long, after: DucklakeDataFileCursor?, limit: Int) =
                listOf(
                    DucklakeDataFilePageEntry(DucklakeDataFileCursor(1L, null), file1),
                    DucklakeDataFilePageEntry(DucklakeDataFileCursor(2L, null), file2),
                )
        }
        assertThatThrownBy {
            DuckLakeScanPlanProvider(
                catalog,
                DuckLakePathResolver(catalog, "/warehouse"),
                mapOf(DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "1"),
                oversized,
            ).planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("exceeded requested limit")

        val nonProgressing = object : FakePagedReadSource() {
            override fun getDataFilesPage(tableId: Long, snapshotId: Long, after: DucklakeDataFileCursor?, limit: Int) =
                listOf(DucklakeDataFilePageEntry(DucklakeDataFileCursor(1L, null), file1))
        }
        assertThatThrownBy {
            DuckLakeScanPlanProvider(catalog, DuckLakePathResolver(catalog, "/warehouse"), emptyMap(), nonProgressing)
                .planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("Non-progressing")

        val duplicateFile = object : FakePagedReadSource() {
            override fun getDataFilesPage(tableId: Long, snapshotId: Long, after: DucklakeDataFileCursor?, limit: Int) =
                if (after == null) {
                    listOf(
                        DucklakeDataFilePageEntry(DucklakeDataFileCursor(1L, 10L), file1),
                        DucklakeDataFilePageEntry(DucklakeDataFileCursor(1L, 11L), file1),
                    )
                } else {
                    emptyList()
                }
        }
        assertThatThrownBy {
            DuckLakeScanPlanProvider(catalog, DuckLakePathResolver(catalog, "/warehouse"), emptyMap(), duplicateFile)
                .planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("Duplicate active data-file")
    }

    @Test
    fun refusesCorruptPartitionValuePagesAndChunksLargeIdBatches() {
        val spec = DucklakePartitionSpec(10L, 1L, listOf(DucklakePartitionField(0, 2L, DucklakePartitionTransform.IDENTITY, null)))
        val catalog = stubCatalog(
            columns = listOf(column(1L, "id", "int32", 0), column(2L, "region", "varchar", 1)),
        )
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)

        // Foreign file ID not in requested batch fails closed.
        val foreignPartValue = object : FakePagedReadSource(files = listOf(dataFile(1L, "a.parquet", partitionId = 10L)), specs = listOf(spec)) {
            override fun getFilePartitionValuesByFileIdsPage(
                tableId: Long,
                snapshotId: Long,
                dataFileIds: Collection<Long>,
                after: DucklakeFilePartitionCursor?,
                limit: Int,
            ) = if (after == null) listOf(DucklakeFilePartitionValue(999L, 0, "rogue", 10L)) else emptyList()
        }
        assertThatThrownBy {
            DuckLakeScanPlanProvider(catalog, DuckLakePathResolver(catalog, "/warehouse"), emptyMap(), foreignPartValue)
                .planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("Invalid file-partition-value")

        // More than 1024 file IDs are chunked into <= 1024-ID batches for the by-ID partition API.
        val manyFiles = (1L..1030L).map { id -> dataFile(id, "f$id.parquet", partitionId = 10L) }
        val manyValues = (1L..1030L).associateWith { id -> listOf(DucklakeFilePartitionValue(id, 0, "r", 10L)) }
        val chunkedSource = FakePagedReadSource(files = manyFiles, specs = listOf(spec), partitionValues = manyValues)
        val ranges = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "512"),
            chunkedSource,
        ).planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())

        assertThat(ranges).hasSize(1030)
        assertThat(chunkedSource.requestedPartitionFileIds.map { it.size }).containsExactly(1024, 6)
    }

    @Test
    fun preCancelledAndMidFlightScanContextCancelAndInterruptStopPlanning() {
        val catalog = stubCatalog()
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)

        // Pre-cancelled context never enters readSession.
        val neverCalled = FakePagedReadSource(files = listOf(dataFile(1L, "a.parquet")))
        val preCancelled = ConnectorScanContext().apply { cancel() }
        assertThatThrownBy {
            DuckLakeScanPlanProvider(catalog, DuckLakePathResolver(catalog, "/warehouse"), emptyMap(), neverCalled)
                .planScan(null, ConnectorScanRequest.builder(handle, emptyList()).scanContext(preCancelled).build())
        }.isInstanceOf(CancellationException::class.java)
        assertThat(neverCalled.sessionCalls).isZero()

        // Mid-paging cancel sets immediate sticky signal and stops before page 2.
        val midContext = ConnectorScanContext()
        val cancellingSource = object : FakePagedReadSource(files = listOf(dataFile(1L, "a.parquet"), dataFile(2L, "b.parquet"))) {
            override fun getDataFilesPage(tableId: Long, snapshotId: Long, after: DucklakeDataFileCursor?, limit: Int): List<DucklakeDataFilePageEntry> {
                val page = super.getDataFilesPage(tableId, snapshotId, after, limit)
                if (after == null) {
                    midContext.cancel()
                }
                return page
            }
        }
        assertThatThrownBy {
            DuckLakeScanPlanProvider(
                catalog,
                DuckLakePathResolver(catalog, "/warehouse"),
                mapOf(DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "1"),
                cancellingSource,
            ).planScan(null, ConnectorScanRequest.builder(handle, emptyList()).scanContext(midContext).build())
        }.isInstanceOf(CancellationException::class.java)
        assertThat(midContext.isCancelled).isTrue()
        assertThat(cancellingSource.dataFilePageCalls).isEqualTo(1)

        // Thread interruption fails with CancellationException and preserves the interrupt flag.
        Thread.currentThread().interrupt()
        try {
            assertThatThrownBy {
                DuckLakeScanPlanProvider(catalog, DuckLakePathResolver(catalog, "/warehouse"), emptyMap(), neverCalled)
                    .planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
            }.isInstanceOf(CancellationException::class.java)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun subSecondMonotonicDeadlineRejectsLateOutputBeforeReturningRanges() {
        val clock = AtomicLong(1_000_000_000L)
        val catalog = stubCatalog()
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)
        val slowSource = object : FakePagedReadSource(files = listOf(dataFile(1L, "a.parquet"))) {
            override fun getDataFilesPage(tableId: Long, snapshotId: Long, after: DucklakeDataFileCursor?, limit: Int): List<DucklakeDataFilePageEntry> {
                clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(260L))
                return super.getDataFilesPage(tableId, snapshotId, after, limit)
            }
        }
        val provider = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_TIMEOUT to "250ms"),
            slowSource,
            nanoClock = clock::get,
        )
        assertThatThrownBy { provider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build()) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("exceeded timeout (250ms)")
    }

    @Test
    fun scanNodePropertiesBucketPruneAndHistoricalStatsEnforceBounds() {
        val files = (1L..3L).map { id -> dataFile(id, "f$id.parquet", partitionId = 10L) }
        val spec = DucklakePartitionSpec(10L, 1L, listOf(DucklakePartitionField(0, 1L, DucklakePartitionTransform.BUCKET, 8)))
        val catalog = stubCatalog(columns = listOf(column(1L, "name", "varchar", 0)))
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)
        val tight = DuckLakePlanningLimits(maxDataFiles = 2)

        val scanPropsProvider = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "2"),
            FakePagedReadSource(files = files, specs = listOf(spec)),
        )
        assertThatThrownBy { scanPropsProvider.getScanNodeProperties(null, handle, emptyList(), Optional.empty()) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max data files")

        val metadata = DuckLakeConnectorMetadata(
            catalog,
            planningLimits = tight,
            readSource = FakePagedReadSource(files = files, specs = listOf(spec)),
        )
        val filter = ConnectorComparison(
            ConnectorComparison.Operator.EQ,
            ConnectorColumnRef("name", ConnectorType.of("STRING")),
            ConnectorLiteral(ConnectorType.of("STRING"), "alice"),
        )
        assertThatThrownBy { metadata.applyFilter(null, handle, ConnectorFilterConstraint(filter)) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max data files")

        val historical = handle.copy(snapshotId = 2L)
        assertThatThrownBy { metadata.getTableStatistics(null, historical) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max data files")
    }

    @Test
    fun mockDelegateSourcePreservesTestabilityAndEnforcesBounds() {
        val files = (1L..3L).map { id -> dataFile(id, "f$id.parquet") }
        val catalog = stubCatalog(dataFiles = files)
        assertThat(defaultPlanningReadSource(catalog)).isInstanceOf(DelegateMockPlanningReadSource::class.java)

        val provider = DuckLakeScanPlanProvider(
            catalog,
            DuckLakePathResolver(catalog, "/warehouse"),
            mapOf(DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "2"),
        )
        val handle = DuckLakeTableHandle("main", "t", 1L, 1L, 5L)
        assertThatThrownBy { provider.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build()) }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("max data files")
    }

    private open class FakePagedReadSource(
        private val files: List<DucklakeDataFile> = emptyList(),
        private val specs: List<DucklakePartitionSpec> = emptyList(),
        private val partitionValues: Map<Long, List<DucklakeFilePartitionValue>> = emptyMap(),
    ) : DuckLakePlanningReadSource {
        private val sessions = AtomicInteger()
        private val dataPages = AtomicInteger()
        val requestedPartitionFileIds: MutableList<List<Long>> = mutableListOf()

        val sessionCalls: Int get() = sessions.get()
        val dataFilePageCalls: Int get() = dataPages.get()

        override fun <T> readSession(control: DucklakeReadSessionControl, action: Supplier<T>): T {
            sessions.incrementAndGet()
            return action.get()
        }

        override fun getDataFilesPage(
            tableId: Long,
            snapshotId: Long,
            after: DucklakeDataFileCursor?,
            limit: Int,
        ): List<DucklakeDataFilePageEntry> {
            dataPages.incrementAndGet()
            return files
                .sortedBy { it.dataFileId }
                .map { file ->
                    DucklakeDataFilePageEntry(
                        DucklakeDataFileCursor(file.dataFileId, if (file.deleteFilePath != null) 0L else null),
                        file,
                    )
                }
                .filter { entry -> after == null || isStrictlyAfter(entry.cursor, after) }
                .take(limit)
        }

        override fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> = specs

        override fun getFilePartitionValuesByFileIdsPage(
            tableId: Long,
            snapshotId: Long,
            dataFileIds: Collection<Long>,
            after: DucklakeFilePartitionCursor?,
            limit: Int,
        ): List<DucklakeFilePartitionValue> {
            if (after == null) {
                requestedPartitionFileIds.add(dataFileIds.toList())
            }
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
    ): DucklakeDataFile = DucklakeDataFile(
        id,
        1L,
        1L,
        null,
        id,
        path,
        true,
        "parquet",
        10L,
        128L,
        16L,
        0L,
        partitionId,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
    )

    private fun column(id: Long, name: String, type: String, order: Long): DucklakeColumn =
        DucklakeColumn(id, 1L, null, 1L, order, name, type, true, null, null)

    private fun stubCatalog(
        columns: List<DucklakeColumn> = emptyList(),
        dataFiles: List<DucklakeDataFile> = emptyList(),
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
            "getDataFiles" -> dataFiles
            "getPartitionSpecs" -> emptyList<DucklakePartitionSpec>()
            "getPartitionNameMaps", "getNameMaps" -> emptyMap<Long, Map<Long, String>>()
            "findDataFileIdsInRange" -> dataFiles.map { it.dataFileId }
            "readSession" -> (args[0] as Supplier<*>).get()
            "close" -> null
            else -> throw UnsupportedOperationException("Unexpected catalog call: ${method.name}")
        }
    } as DucklakeCatalog
}
