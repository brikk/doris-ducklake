package dev.brikk.ducklake.doris.plugin

import java.time.Instant
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.function.Supplier

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeFileKind
import dev.brikk.ducklake.catalog.DucklakeScheduledFileEntry
import dev.brikk.ducklake.catalog.ExpireSnapshotsResult
import dev.brikk.ducklake.catalog.TransactionConflictException

import org.apache.doris.connector.spi.ConnectorColumn
import org.apache.doris.connector.spi.ConnectorSession
import org.apache.doris.connector.spi.ConnectorType
import org.apache.doris.connector.spi.DorisConnectorException
import org.apache.doris.connector.spi.handle.ConnectorTableHandle
import org.apache.doris.connector.spi.procedure.ConnectorProcedureOps
import org.apache.doris.connector.spi.procedure.ConnectorProcedureResult
import org.apache.doris.connector.spi.procedure.ProcedureExecutionMode
import org.apache.doris.connector.spi.pushdown.ConnectorPredicate

/**
 * Maintenance procedures exposed as `ALTER TABLE <t> EXECUTE <proc>(...)`:
 *  - `expire_snapshots`: metadata only. Ends old snapshots and schedules their now-dead files for
 *    later deletion.
 *  - `cleanup_old_files`: plans all eligible scheduled pages (`listScheduledFilePage`) and scans
 *    retained DATA/DELETE ownership once inside a pinned `readSession` under hard SQL/byte budgets.
 *    Before live storage effects it verifies the catalog snapshot has not advanced and cancels exact
 *    retained-owned obsolete schedule tuples (distinct from path-overlap deferred entries, and never
 *    cancelled in dry runs), then deletes eligible blobs and acknowledges exact succeeded tuples in
 *    bounded chunks.
 *  - `remove_orphan_files`: pages retained DATA/DELETE references and the full scheduled queue
 *    (`listScheduledFileReferencePage`, including young/undated rows) inside one pinned `readSession`,
 *    streams storage listing under the same entry/byte budget, verifies the catalog snapshot has not
 *    advanced before live effects, and deletes only old unreferenced managed residue.
 */
internal class DuckLakeProcedureOps(
    private val catalog: DucklakeCatalog,
    private val properties: Map<String, String>,
    private val isCancelled: () -> Boolean = { false },
    blobStoreProvider: (() -> WarehouseBlobStore)? = null,
) : ConnectorProcedureOps {

    // Floor for every procedure's retention_threshold: protects recent time-travel snapshots and
    // files an in-flight (possibly cross-engine) reader or writer may still touch. Parsed at
    // construction so a misconfigured catalog fails fast.
    private val minRetentionMillis: Long =
        parseDuration(
            properties[DuckLakeConnectorProperties.MAINTENANCE_MIN_RETENTION]
                ?.takeIf { it.isNotBlank() }
                ?: DEFAULT_RETENTION,
            DuckLakeConnectorProperties.MAINTENANCE_MIN_RETENTION,
        )

    private val cleanupBudget: DuckLakeCleanupBudget = DuckLakeCleanupBudget.fromProperties(properties)

    private val cleanupScanner: DuckLakeCleanupCatalogScanner = DuckLakeCleanupCatalogScanner(
        catalog = catalog,
        fallbackWarehouseRoot = properties[DuckLakeConnectorProperties.STORAGE_WAREHOUSE],
        budget = cleanupBudget,
        checkCancelled = ::checkCancelled,
    )

    // Lazy so expire_snapshots never builds an S3 client and a missing credential only fails the
    // procedures that need storage.
    private val blobStore: WarehouseBlobStore by lazy {
        (blobStoreProvider ?: { S3WarehouseBlobStore.fromProperties(properties) })()
    }

    override fun getSupportedProcedures(): List<String> =
        listOf(EXPIRE_SNAPSHOTS, CLEANUP_OLD_FILES, REMOVE_ORPHAN_FILES)

    /** All three are metadata + FE-side storage ops, never a distributed rewrite. */
    override fun getExecutionMode(procedureName: String): ProcedureExecutionMode =
        ProcedureExecutionMode.SINGLE_CALL

    @Suppress("ThrowsCount")
    override fun execute(
        session: ConnectorSession?,
        table: ConnectorTableHandle?,
        procedureName: String?,
        properties: Map<String, String>?,
        whereCondition: ConnectorPredicate?,
        partitionNames: List<String>?,
    ): ConnectorProcedureResult {
        val proc = SUPPORTED_BY_LOWER[procedureName?.lowercase(Locale.ROOT)]
            ?: throw DorisConnectorException(
                "DuckLake connector does not support procedure '$procedureName'; " +
                    "supported: ${getSupportedProcedures()}",
            )
        // Rejected rather than ignored: an operator who wrote WHERE expects it to scope something.
        if (whereCondition != null) {
            throw DorisConnectorException("$proc does not accept a WHERE condition")
        }
        if (!partitionNames.isNullOrEmpty()) {
            throw DorisConnectorException("$proc does not accept a PARTITION clause")
        }
        return when (proc) {
            EXPIRE_SNAPSHOTS -> expireSnapshots(properties.orEmpty())
            CLEANUP_OLD_FILES -> cleanupOldFiles(properties.orEmpty())
            REMOVE_ORPHAN_FILES -> removeOrphanFiles(table, properties.orEmpty())
            else -> error("unreachable: $proc") // SUPPORTED_BY_LOWER only maps known procedures
        }
    }

    @Suppress("ThrowsCount")
    private fun expireSnapshots(properties: Map<String, String>): ConnectorProcedureResult {
        val args = CaseInsensitiveArgs(properties)
        val dryRun = parseBoolean(args[DRY_RUN], DRY_RUN)
        val explicitRaw = args[SNAPSHOT_IDS]
        val retentionRaw = args[RETENTION_THRESHOLD]

        if (!explicitRaw.isNullOrBlank() && !retentionRaw.isNullOrBlank()) {
            throw DorisConnectorException(
                "snapshot_ids and retention_threshold are mutually exclusive; pass only one",
            )
        }

        val expirable: List<Long> = if (!explicitRaw.isNullOrBlank()) {
            val explicit = parseSnapshotIds(explicitRaw)
            catalog.listExpirableSnapshots(null, explicit)
        } else {
            val retention = retentionRaw?.takeIf { it.isNotBlank() } ?: DEFAULT_RETENTION
            val retentionMillis = parseDuration(retention, RETENTION_THRESHOLD)
            if (retentionMillis < minRetentionMillis) {
                throw DorisConnectorException(
                    "retention_threshold '$retention' is below the minimum " +
                        "'${DuckLakeConnectorProperties.MAINTENANCE_MIN_RETENTION}' floor " +
                        "(${minRetentionMillis}ms); refusing to expire recent snapshots. " +
                        "Pass an explicit snapshot_ids list to override.",
                )
            }
            val cutoff: Instant = Instant.now().minusMillis(retentionMillis)
            catalog.listExpirableSnapshots(cutoff, null)
        }

        if (dryRun || expirable.isEmpty()) {
            return result(dryRun = dryRun, expiredCount = 0, scheduledFileCount = -1, ids = expirable)
        }
        val result: ExpireSnapshotsResult = try {
            expireDuckLakeSnapshots(catalog, expirable.toSet())
        } catch (e: TransactionConflictException) {
            throw DorisConnectorException(
                "expire_snapshots conflicted with a concurrent catalog commit; retry: ${e.message}", e,
            )
        }
        return result(
            dryRun = false,
            expiredCount = result.expiredSnapshotCount,
            scheduledFileCount = result.scheduledFileCount,
            ids = expirable,
        )
    }

    /** `scheduled_file_count` is `"n/a"` on a dry run, since nothing was scheduled. */
    private fun result(
        dryRun: Boolean,
        expiredCount: Int,
        scheduledFileCount: Int,
        ids: List<Long>,
    ): ConnectorProcedureResult {
        val row = listOf(
            dryRun.toString(),
            CATALOG_WIDE_SCOPE,
            (if (dryRun) ids.size else expiredCount).toString(),
            if (scheduledFileCount < 0) "n/a" else scheduledFileCount.toString(),
            ids.joinToString(","),
        )
        return ConnectorProcedureResult(RESULT_SCHEMA, listOf(row))
    }

    @Suppress("ThrowsCount")
    private fun cleanupOldFiles(properties: Map<String, String>): ConnectorProcedureResult {
        val args = CaseInsensitiveArgs(properties)
        val dryRun = parseBoolean(args[DRY_RUN], DRY_RUN)
        val retention = args[RETENTION_THRESHOLD]?.takeIf { it.isNotBlank() } ?: DEFAULT_RETENTION
        val retentionMillis = parseDuration(retention, RETENTION_THRESHOLD)
        if (retentionMillis < minRetentionMillis) {
            throw DorisConnectorException(
                "retention_threshold '$retention' is below the minimum " +
                    "'${DuckLakeConnectorProperties.MAINTENANCE_MIN_RETENTION}' floor " +
                    "(${minRetentionMillis}ms); refusing to delete recently-scheduled files.",
            )
        }
        val cutoff: Instant = Instant.now().minusMillis(retentionMillis)
        val tracker = cleanupBudget.newTracker(CLEANUP_OLD_FILES)
        val plan = planScheduledCleanup(cutoff, tracker)

        if (dryRun) {
            return fileGcResult(dryRun = true, retention, deleted = 0, wouldDelete = plan.deletableByUri.size, failed = 0)
        }
        if (plan.obsoleteRetainedEntries.isEmpty() && plan.deletableByUri.isEmpty()) {
            return fileGcResult(dryRun = false, retention, deleted = 0, wouldDelete = 0, failed = 0)
        }

        checkCancelled(CLEANUP_OLD_FILES)
        verifySnapshotUnchanged(plan.pinnedSnapshotId, CLEANUP_OLD_FILES)

        // Cancel exact retained-owned obsolete schedule tuples before storage effects so other
        // queue consumers cannot delete still-retained files. Path-overlap entries stay deferred.
        removeScheduledEntriesInChunks(plan.obsoleteRetainedEntries, CLEANUP_OLD_FILES)

        val deletedUris = LinkedHashSet<String>()
        val failedUris = LinkedHashSet<String>()
        for (chunk in plan.deletableByUri.entries.chunked(cleanupBudget.sqlPageSize)) {
            checkCancelled(CLEANUP_OLD_FILES)
            val uris = chunk.map { it.key }
            val outcome = blobStore.delete(uris)
            deletedUris.addAll(outcome.deleted)
            failedUris.addAll(outcome.failed.keys)

            val ackEntries = LinkedHashSet<DucklakeScheduledFileEntry>()
            for ((uri, entries) in chunk) {
                if (uri in outcome.deleted) {
                    ackEntries.addAll(entries)
                }
            }
            removeScheduledEntriesInChunks(ackEntries, CLEANUP_OLD_FILES)
        }

        return fileGcResult(
            dryRun = false,
            retention = retention,
            deleted = deletedUris.size,
            wouldDelete = deletedUris.size + failedUris.size,
            failed = failedUris.size,
        )
    }

    private fun planScheduledCleanup(
        cutoff: Instant,
        tracker: CleanupBudgetTracker,
    ): ScheduledCleanupPlan = catalog.readSession(Supplier {
        checkCancelled(CLEANUP_OLD_FILES)
        val pinnedSnapshotId = catalog.currentSnapshotId
        val rootDataPath = cleanupScanner.readRootDataPath(CLEANUP_OLD_FILES, tracker)
        val eligible = cleanupScanner.collectEligibleScheduledPages(
            cutoff, rootDataPath, tracker, CLEANUP_OLD_FILES,
        )
        if (eligible.isEmpty()) {
            return@Supplier ScheduledCleanupPlan(pinnedSnapshotId, emptySet(), emptyMap())
        }
        val retained = RetainedOwnershipIndex()
        cleanupScanner.collectRetainedReferences(
            DucklakeFileKind.DATA, rootDataPath, tracker, CLEANUP_OLD_FILES, retained::add,
        )
        cleanupScanner.collectRetainedReferences(
            DucklakeFileKind.DELETE, rootDataPath, tracker, CLEANUP_OLD_FILES, retained::add,
        )
        val protectedScheduled = KnownPathIndex()
        cleanupScanner.collectProtectedScheduledReferences(
            cutoff, rootDataPath, protectedScheduled, tracker, CLEANUP_OLD_FILES,
        )

        val obsoleteRetained = LinkedHashSet<DucklakeScheduledFileEntry>()
        val deletableByUri = LinkedHashMap<String, MutableList<DucklakeScheduledFileEntry>>()
        for ((entry, uri) in eligible) {
            when {
                retained.isExactOwner(entry.dataFileId, uri) -> {
                    if (obsoleteRetained.add(entry)) {
                        tracker.recordBytes("obsolete retained schedule set", entry.path)
                    }
                }
                retained.containsPath(uri) || protectedScheduled.contains(uri) -> {
                    // Deferred: overlaps a retained file or a young/equal/future/undated scheduled entry.
                    // Never physically delete and never acknowledge/remove the entry.
                }
                else -> {
                    deletableByUri.computeIfAbsent(uri) { mutableListOf() }.add(entry)
                }
            }
        }
        ScheduledCleanupPlan(pinnedSnapshotId, obsoleteRetained, deletableByUri)
    })

    private fun removeScheduledEntriesInChunks(
        entries: Collection<DucklakeScheduledFileEntry>,
        operation: String,
    ) {
        if (entries.isEmpty()) return
        for (chunk in entries.chunked(cleanupBudget.sqlPageSize)) {
            checkCancelled(operation)
            catalog.removeSelectedScheduledFiles(chunk)
        }
    }

    @Suppress("ThrowsCount")
    private fun removeOrphanFiles(table: ConnectorTableHandle?, properties: Map<String, String>): ConnectorProcedureResult {
        val args = CaseInsensitiveArgs(properties)
        val dryRun = parseBoolean(args[DRY_RUN], DRY_RUN)
        val retention = args[RETENTION_THRESHOLD]?.takeIf { it.isNotBlank() } ?: DEFAULT_RETENTION
        val retentionMillis = parseDuration(retention, RETENTION_THRESHOLD)
        if (retentionMillis < minRetentionMillis) {
            throw DorisConnectorException(
                "retention_threshold '$retention' is below the minimum " +
                    "'${DuckLakeConnectorProperties.MAINTENANCE_MIN_RETENTION}' floor " +
                    "(${minRetentionMillis}ms); refusing to delete recently-written files.",
            )
        }
        val scope = parseScope(args[SCOPE])
        val handle = table?.asDuckLakeHandle<DuckLakeTableHandle>()
            ?: throw DorisConnectorException(
                "remove_orphan_files must be run as ALTER TABLE <table> EXECUTE remove_orphan_files(...); " +
                    "use scope='schema'/'catalog' to widen from that table",
            )

        val tracker = cleanupBudget.newTracker(REMOVE_ORPHAN_FILES)
        val plan = catalog.readSession(Supplier {
            checkCancelled(REMOVE_ORPHAN_FILES)
            val pinnedSnapshotId = catalog.currentSnapshotId
            val rootDataPath = cleanupScanner.readRootDataPath(REMOVE_ORPHAN_FILES, tracker)
            val scanRoot = cleanupScanner.resolveOrphanScanRoot(
                scope, handle, rootDataPath, tracker, REMOVE_ORPHAN_FILES,
            )
            val known = KnownPathIndex()
            cleanupScanner.collectRetainedReferences(
                DucklakeFileKind.DATA, rootDataPath, tracker, REMOVE_ORPHAN_FILES,
            ) { _, uri -> known.add(uri) }
            cleanupScanner.collectRetainedReferences(
                DucklakeFileKind.DELETE, rootDataPath, tracker, REMOVE_ORPHAN_FILES,
            ) { _, uri -> known.add(uri) }
            cleanupScanner.collectScheduledReferences(rootDataPath, known, tracker, REMOVE_ORPHAN_FILES)
            OrphanPlan(pinnedSnapshotId, scanRoot, known)
        })

        val cutoff: Instant = Instant.now().minusMillis(retentionMillis)
        val orphans = LinkedHashSet<String>()
        checkCancelled(REMOVE_ORPHAN_FILES)
        blobStore.visit(
            prefixUri = plan.scanRoot,
            onRawEntry = { rawUri ->
                checkCancelled(REMOVE_ORPHAN_FILES)
                tracker.recordEntry("storage listing", rawUri)
            },
            onEntry = { entry ->
                if (OrphanFiles.isOrphan(entry, plan.known, cutoff) && orphans.add(entry.uri)) {
                    tracker.recordBytes("orphan candidate set", entry.uri)
                }
            },
        )

        if (orphans.isEmpty() || dryRun) {
            return fileGcResult(dryRun, retention, deleted = 0, wouldDelete = orphans.size, failed = 0)
        }

        checkCancelled(REMOVE_ORPHAN_FILES)
        verifySnapshotUnchanged(plan.pinnedSnapshotId, REMOVE_ORPHAN_FILES)

        var deleted = 0
        var failed = 0
        for (chunk in orphans.chunked(cleanupBudget.sqlPageSize)) {
            checkCancelled(REMOVE_ORPHAN_FILES)
            val outcome = blobStore.delete(chunk)
            deleted += outcome.deleted.size
            failed += outcome.failed.size
        }
        return fileGcResult(
            dryRun = false,
            retention = retention,
            deleted = deleted,
            wouldDelete = orphans.size,
            failed = failed,
        )
    }

    /**
     * Re-checks `currentSnapshotId` in a fresh read session before live storage or queue effects so
     * concurrent commits during scanning (such as `add_files` importing already-aged files) fail
     * closed rather than losing data. A snapshot check is not a reader/writer lease (N10).
     */
    private fun verifySnapshotUnchanged(pinnedSnapshotId: Long, operation: String) {
        val freshSnapshotId = catalog.readSession(Supplier { catalog.currentSnapshotId })
        if (freshSnapshotId != pinnedSnapshotId) {
            throw DorisConnectorException(
                "$operation aborted: catalog snapshot advanced from $pinnedSnapshotId to $freshSnapshotId " +
                    "during enumeration; concurrent commits may have claimed listed files — retry",
            )
        }
    }

    private fun checkCancelled(operation: String) {
        if (Thread.currentThread().isInterrupted() || isCancelled()) {
            throw CancellationException("$operation cancelled")
        }
    }

    private fun parseScope(raw: String?): DuckLakeCleanupCatalogScanner.OrphanScope {
        return when (raw?.trim()?.lowercase(Locale.ROOT)) {
            null, "", "table" -> DuckLakeCleanupCatalogScanner.OrphanScope.TABLE
            "schema", "database" -> DuckLakeCleanupCatalogScanner.OrphanScope.SCHEMA
            "catalog" -> DuckLakeCleanupCatalogScanner.OrphanScope.CATALOG
            else -> throw DorisConnectorException(
                "Invalid scope '$raw': expected 'table' (default), 'schema' (alias 'database'), or 'catalog'",
            )
        }
    }

    /** On a dry run `deleted_file_count` reports what would be deleted. */
    private fun fileGcResult(
        dryRun: Boolean,
        retention: String,
        deleted: Int,
        wouldDelete: Int,
        failed: Int,
    ): ConnectorProcedureResult {
        val row = listOf(
            dryRun.toString(),
            retention,
            (if (dryRun) wouldDelete else deleted).toString(),
            failed.toString(),
        )
        return ConnectorProcedureResult(FILE_GC_RESULT_SCHEMA, listOf(row))
    }

    private fun parseSnapshotIds(raw: String): Set<Long> {
        val ids = raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { token ->
                token.toLongOrNull() ?: throw DorisConnectorException(
                    "Invalid snapshot_ids element '$token': expected a bigint",
                )
            }
        if (ids.isEmpty()) {
            throw DorisConnectorException("snapshot_ids was given but empty")
        }
        return ids.toSet()
    }

    private data class ScheduledCleanupPlan(
        val pinnedSnapshotId: Long,
        val obsoleteRetainedEntries: Set<DucklakeScheduledFileEntry>,
        val deletableByUri: Map<String, List<DucklakeScheduledFileEntry>>,
    )

    private data class OrphanPlan(
        val pinnedSnapshotId: Long,
        val scanRoot: String,
        val known: KnownPathIndex,
    )

    /** Doris may lowercase argument keys. */
    private class CaseInsensitiveArgs(properties: Map<String, String>) {
        private val byLowerKey: Map<String, String> =
            properties.entries.associate { (k, v) -> k.lowercase(Locale.ROOT) to v }

        operator fun get(key: String): String? = byLowerKey[key.lowercase(Locale.ROOT)]
    }

    internal companion object {
        internal const val EXPIRE_SNAPSHOTS = "expire_snapshots"
        internal const val CLEANUP_OLD_FILES = "cleanup_old_files"
        internal const val REMOVE_ORPHAN_FILES = "remove_orphan_files"

        private val SUPPORTED_BY_LOWER: Map<String, String> =
            listOf(EXPIRE_SNAPSHOTS, CLEANUP_OLD_FILES, REMOVE_ORPHAN_FILES).associateBy { it }

        internal const val RETENTION_THRESHOLD = "retention_threshold"
        internal const val SNAPSHOT_IDS = "snapshot_ids"
        internal const val DRY_RUN = "dry_run"
        internal const val SCOPE = "scope"

        internal const val DEFAULT_RETENTION = "7d"

        private const val CATALOG_WIDE_SCOPE = "catalog-wide (ignores the named table)"

        private const val MILLIS_PER_SECOND = 1_000L
        private const val SECONDS_PER_MINUTE = 60L
        private const val MINUTES_PER_HOUR = 60L
        private const val HOURS_PER_DAY = 24L

        private val RESULT_SCHEMA: List<ConnectorColumn> = listOf(
            column("dry_run", ConnectorType.of("BOOLEAN")),
            column("scope", ConnectorType.of("STRING")),
            column("expired_snapshot_count", ConnectorType.of("BIGINT")),
            column("scheduled_file_count", ConnectorType.of("STRING")),
            column("snapshot_ids", ConnectorType.of("STRING")),
        )

        private val FILE_GC_RESULT_SCHEMA: List<ConnectorColumn> = listOf(
            column("dry_run", ConnectorType.of("BOOLEAN")),
            column("retention_threshold", ConnectorType.of("STRING")),
            column("deleted_file_count", ConnectorType.of("BIGINT")),
            column("failed_file_count", ConnectorType.of("BIGINT")),
        )

        private fun column(name: String, type: ConnectorType): ConnectorColumn =
            ConnectorColumn(name, type, "", true, null)

        /** `<number><unit>` with a lowercase unit of `s`, `m`, `h` or `d`; anything else is rejected. */
        @Suppress("ThrowsCount")
        internal fun parseDuration(value: String, argName: String): Long {
            val trimmed = value.trim()
            val match = DURATION_PATTERN.matchEntire(trimmed)
                ?: throw DorisConnectorException(
                    "Invalid $argName '$value': expected <number><unit> where unit is one of " +
                        "s/m/h/d (e.g. 7d, 24h, 30m, 60s)",
                )
            val magnitude = match.groupValues[1].toLongOrNull()
                ?: throw DorisConnectorException("Invalid $argName '$value': magnitude out of range")
            val unitMillis = when (match.groupValues[2]) {
                "s" -> MILLIS_PER_SECOND
                "m" -> MILLIS_PER_SECOND * SECONDS_PER_MINUTE
                "h" -> MILLIS_PER_SECOND * SECONDS_PER_MINUTE * MINUTES_PER_HOUR
                "d" -> MILLIS_PER_SECOND * SECONDS_PER_MINUTE * MINUTES_PER_HOUR * HOURS_PER_DAY
                else -> throw DorisConnectorException("Invalid $argName '$value': unknown unit")
            }
            return try {
                Math.multiplyExact(magnitude, unitMillis)
            } catch (e: ArithmeticException) {
                throw DorisConnectorException("Invalid $argName '$value': duration overflow", e)
            }
        }

        // Multi-letter or uppercase units match here and are rejected by the `when` above.
        private val DURATION_PATTERN = Regex("""(\d+)\s*([a-zA-Z]+)""")

        /** Blank or absent is false; anything other than true/false is rejected. */
        internal fun parseBoolean(value: String?, argName: String): Boolean {
            val v = value?.trim()?.lowercase(Locale.ROOT)
            return when {
                v.isNullOrEmpty() -> false
                v == "true" -> true
                v == "false" -> false
                else -> throw DorisConnectorException(
                    "Invalid $argName '$value': expected true or false",
                )
            }
        }
    }
}
