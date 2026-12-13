package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.JdbcDucklakeCatalog
import dev.brikk.ducklake.catalog.TestingDucklakePostgreSqlCatalogServer
import dev.brikk.ducklake.doris.plugin.cache.FakeConnectorContext
import org.apache.doris.connector.spi.DorisConnectorException
import org.apache.doris.connector.spi.scan.ConnectorScanContext
import org.apache.doris.connector.spi.scan.ConnectorScanRequest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * Real PostgreSQL / [dev.brikk.ducklake.catalog.JdbcDucklakeCatalog] verification of multi-page
 * legacy 1.0 scan planning, by-ID partition paging, fail-closed bounds, in-flight
 * [ConnectorScanContext] cancellation, and [dev.brikk.ducklake.catalog.DucklakeReadSessionControl]
 * statement deadlines with pool recovery.
 */
internal class DuckLakeScanPlanningJdbcTest {

    companion object {
        private lateinit var server: TestingDucklakePostgreSqlCatalogServer
        private lateinit var isolated: DuckLakeTestCatalogBootstrap.IsolatedCatalog

        @BeforeAll
        @JvmStatic
        @Throws(Exception::class)
        fun setUp() {
            server = TestingDucklakePostgreSqlCatalogServer()
            isolated = DuckLakeTestCatalogBootstrap.bootstrap(server, "planjdbc")
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            server.close()
        }
    }

    private fun properties(extra: Map<String, String> = emptyMap()): Map<String, String> =
        DorisTestSupport.isolatedProperties(isolated).apply {
            put(DuckLakeConnectorProperties.CATALOG_MAX_CONNECTIONS, "1")
            put(DuckLakeConnectorProperties.CATALOG_MIN_IDLE_CONNECTIONS, "0")
            putAll(extra)
        }

    @Test
    fun oneItemPagesReadPartitionedAndBucketedTablesAndEnforceHardBounds() {
        val oneItemProps = properties(mapOf(DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "1"))
        DuckLakeConnectorProvider().create(oneItemProps, FakeConnectorContext("dl", 1L)).use { connector ->
            val metadata = connector.getMetadata(null)
            val plan = connector.getScanPlanProvider()

            val regionHandle = metadata.getTableHandle(null, "sales", "by_region")
                .orFail("expected sales.by_region handle")
            val regionRanges = plan.planScan(null, ConnectorScanRequest.builder(regionHandle, emptyList()).build())
            assertThat(regionRanges).hasSize(2)
            assertThat(regionRanges.map { it.partitionValues.getValue("region") })
                .containsExactlyInAnyOrder("us", "eu")

            val bucketHandle = metadata.getTableHandle(null, "sales", "by_name_bucket")
                .orFail("expected sales.by_name_bucket handle")
            val bucketRanges = plan.planScan(null, ConnectorScanRequest.builder(bucketHandle, emptyList()).build())
            assertThat(bucketRanges.size).isGreaterThanOrEqualTo(3)
        }

        // Tighter max-data-files refuses the 3-file bucketed table fail-closed.
        val tightFiles = properties(
            mapOf(
                DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "1",
                DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES to "2",
            ),
        )
        DuckLakeConnectorProvider().create(tightFiles, FakeConnectorContext("dl", 1L)).use { connector ->
            val handle = connector.getMetadata(null).getTableHandle(null, "sales", "by_name_bucket")
                .orFail("expected sales.by_name_bucket handle")
            assertThatThrownBy {
                connector.getScanPlanProvider().planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
            }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("max data files")
        }

        // Tighter max-partition-values refuses the 2-partition identity table fail-closed.
        val tightPartValues = properties(
            mapOf(
                DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "1",
                DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES to "1",
            ),
        )
        DuckLakeConnectorProvider().create(tightPartValues, FakeConnectorContext("dl", 1L)).use { connector ->
            val handle = connector.getMetadata(null).getTableHandle(null, "sales", "by_region")
                .orFail("expected sales.by_region handle")
            assertThatThrownBy {
                connector.getScanPlanProvider().planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
            }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("max partition values")
        }

        // Tighter max-pages cannot afford the terminal empty page and refuses instead of truncating.
        val tightPages = properties(
            mapOf(
                DuckLakeConnectorProperties.PLANNING_PAGE_SIZE to "2",
                DuckLakeConnectorProperties.PLANNING_MAX_PAGES to "1",
            ),
        )
        DuckLakeConnectorProvider().create(tightPages, FakeConnectorContext("dl", 1L)).use { connector ->
            val handle = connector.getMetadata(null).getTableHandle(null, "sales", "by_region")
                .orFail("expected sales.by_region handle")
            assertThatThrownBy {
                connector.getScanPlanProvider().planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
            }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("max planning pages")
        }
    }

    @Test
    fun scanContextCancelsInFlightLockedPostgresQueryAndRecoversOnSingleConnectionPool() {
        val props = properties(mapOf(DuckLakeConnectorProperties.PLANNING_TIMEOUT to "15s"))
        DuckLakeConnectorProvider().create(props, FakeConnectorContext("dl", 1L)).use { connector ->
            val handle = connector.getMetadata(null).getTableHandle(null, "sales", "by_region")
                .orFail("expected sales.by_region handle")
            val plan = connector.getScanPlanProvider()
            val scanContext = ConnectorScanContext()
            val executor = Executors.newSingleThreadExecutor()
            try {
                DriverManager.getConnection(isolated.jdbcUrl(), isolated.user(), isolated.password()).use { blocker ->
                    blocker.autoCommit = false
                    blocker.createStatement().use { stmt ->
                        stmt.execute("LOCK TABLE ducklake_data_file IN ACCESS EXCLUSIVE MODE")
                    }
                    try {
                        val future = executor.submit(Callable {
                            plan.planScan(
                                null,
                                ConnectorScanRequest.builder(handle, emptyList()).scanContext(scanContext).build(),
                            )
                        })
                        waitForBlockedDataFileQuery()
                        scanContext.cancel()

                        val failure = assertThatThrownBy { future.get(5, TimeUnit.SECONDS) }
                            .cause()
                            .isInstanceOf(CancellationException::class.java)
                        failure.satisfies({ thrown ->
                            assertThat(hasSqlState57014(thrown))
                                .describedAs("expected PostgreSQL SQLSTATE 57014 in cause chain: %s", thrown)
                                .isTrue()
                        })
                    } finally {
                        blocker.rollback()
                    }
                }
                assertThat(idleInTransactionCount()).isZero()

                // Same 1-connection pool recovers immediately on the next query.
                val recovered = plan.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
                assertThat(recovered).hasSize(2)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun planningTimeoutAbortsLockedPostgresQueryAndRecoversOnSingleConnectionPool() {
        val props = properties(mapOf(DuckLakeConnectorProperties.PLANNING_TIMEOUT to "1s"))
        DuckLakeConnectorProvider().create(props, FakeConnectorContext("dl", 1L)).use { connector ->
            val handle = connector.getMetadata(null).getTableHandle(null, "sales", "by_region")
                .orFail("expected sales.by_region handle")
            val plan = connector.getScanPlanProvider()

            DriverManager.getConnection(isolated.jdbcUrl(), isolated.user(), isolated.password()).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { stmt ->
                    stmt.execute("LOCK TABLE ducklake_data_file IN ACCESS EXCLUSIVE MODE")
                }
                try {
                    val startNanos = System.nanoTime()
                    assertThatThrownBy {
                        plan.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
                    }
                        .isInstanceOf(DorisConnectorException::class.java)
                        .hasMessageContaining("exceeded timeout")
                        .satisfies({ thrown ->
                            assertThat(hasSqlState57014(thrown) || hasSqlTimeout(thrown))
                                .describedAs("expected SQLSTATE 57014 or SQLTimeoutException in cause chain: %s", thrown)
                                .isTrue()
                        })
                    val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
                    assertThat(elapsedMillis).isLessThan(10_000L)
                } finally {
                    blocker.rollback()
                }
            }
            assertThat(idleInTransactionCount()).isZero()

            val recovered = plan.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
            assertThat(recovered).hasSize(2)
        }
    }

    @Test
    fun poolAcquisitionTimeoutTracksPlanningTimeoutUnderContention() {
        val props = properties(mapOf(DuckLakeConnectorProperties.PLANNING_TIMEOUT to "500ms"))
        val connectorConfig = DuckLakeConnector(props, FakeConnectorContext("dl", 1L)).catalogConfiguration()
        assertThat(connectorConfig.catalogConnectionTimeout.toMillis()).isEqualTo(500L)

        JdbcDucklakeCatalog(connectorConfig).use { catalog ->
            val handle = DuckLakeConnectorMetadata(catalog)
                .getTableHandle(null, "sales", "by_region")
                .orFail("expected sales.by_region handle")
            val plan = DuckLakeScanPlanProvider(
                catalog,
                DuckLakePathResolver(catalog, isolated.dataDir().toAbsolutePath().toString()),
                props,
                JdbcPlanningReadSource(catalog),
            )
            val acquired = CountDownLatch(1)
            val releaseHolder = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            try {
                // Hold the sole pool connection deterministically in an independent readSession
                // with no statement timeout so planScan must strictly hit pool acquisition timeout.
                val holder = executor.submit(Callable {
                    catalog.readSession(Supplier {
                        acquired.countDown()
                        check(releaseHolder.await(10, TimeUnit.SECONDS)) { "Timed out waiting for test release" }
                        catalog.currentSnapshotId
                    })
                })
                assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue()

                val startNanos = System.nanoTime()
                assertThatThrownBy {
                    plan.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())
                }
                    .isInstanceOf(DorisConnectorException::class.java)
                    .hasMessageContaining("exceeded timeout")
                    .satisfies({ thrown ->
                        assertThat(hasSqlTransientConnection(thrown))
                            .describedAs("expected SQLTransientConnectionException in cause chain: %s", thrown)
                            .isTrue()
                    })
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
                assertThat(elapsedMillis).isLessThan(3_000L)
                // Holder must still be holding the connection when planScan timed out on pool acquisition.
                assertThat(holder.isDone).isFalse()

                releaseHolder.countDown()
                assertThat(holder.get(5, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(0L)
                assertThat(idleInTransactionCount()).isZero()

                // Same 1-connection pool recovers immediately once the holder releases it.
                assertThat(plan.planScan(null, ConnectorScanRequest.builder(handle, emptyList()).build())).hasSize(2)
            } finally {
                releaseHolder.countDown()
                executor.shutdownNow()
            }
        }
    }

    private fun waitForBlockedDataFileQuery() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        DriverManager.getConnection(isolated.jdbcUrl(), isolated.user(), isolated.password()).use { probe ->
            while (System.nanoTime() < deadline) {
                if (hasBlockedDataFileQuery(probe)) {
                    return
                }
                Thread.sleep(25L)
            }
        }
        error("Timed out waiting for blocked ducklake_data_file query in pg_stat_activity")
    }

    private fun hasBlockedDataFileQuery(probe: java.sql.Connection): Boolean =
        probe.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT count(*) FROM pg_stat_activity " +
                    "WHERE datname = current_database() AND wait_event_type = 'Lock' " +
                    "AND query ILIKE '%ducklake_data_file%'",
            ).use { rs ->
                check(rs.next())
                rs.getInt(1) > 0
            }
        }

    private fun idleInTransactionCount(): Int =
        DriverManager.getConnection(isolated.jdbcUrl(), isolated.user(), isolated.password()).use { probe ->
            probe.createStatement().use { stmt ->
                stmt.executeQuery(
                    "SELECT count(*) FROM pg_stat_activity " +
                        "WHERE datname = current_database() AND state = 'idle in transaction'",
                ).use { rs ->
                    check(rs.next())
                    rs.getInt(1)
                }
            }
        }

    private fun hasSqlState57014(thrown: Throwable): Boolean =
        generateSequence(thrown) { it.cause }.any { it is SQLException && it.sqlState == "57014" }

    private fun hasSqlTimeout(thrown: Throwable): Boolean =
        generateSequence(thrown) { it.cause }.any { it is SQLTimeoutException }

    private fun hasSqlTransientConnection(thrown: Throwable): Boolean =
        generateSequence(thrown) { it.cause }.any { it is SQLTransientConnectionException }
}
