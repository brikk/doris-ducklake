package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeColumn
import dev.brikk.ducklake.catalog.DucklakeDataFile
import dev.brikk.ducklake.catalog.DucklakeDataFileCursor
import dev.brikk.ducklake.catalog.DucklakeException
import dev.brikk.ducklake.catalog.DucklakeFilePartitionCursor
import dev.brikk.ducklake.catalog.DucklakeFilePartitionValue
import dev.brikk.ducklake.catalog.DucklakePartitionSpec
import dev.brikk.ducklake.catalog.DucklakeReadSessionControl
import org.apache.doris.connector.spi.DorisConnectorException
import org.apache.doris.connector.spi.scan.ConnectorScanContext
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

internal data class PlanningExecutionContext(
    val limits: DuckLakePlanningLimits = DuckLakePlanningLimits.DEFAULT,
    val scanContext: ConnectorScanContext? = null,
    val cancelDispatcher: DuckLakeCancelDispatcher? = null,
    val nanoClock: () -> Long = System::nanoTime,
    val cancelAction: (DucklakeReadSessionControl) -> Unit = { control -> control.cancel() },
)

/**
 * Controlled read-session execution and bounded keyset-paged drains for Doris 1.0 scan planning.
 *
 * Every drain requires strict cursor progression, bounded page size, and a terminal empty page
 * charged before issuing SQL. Exhaustion or cursor corruption fails closed rather than truncating.
 */
internal object DuckLakePlanningReader {

    private const val SQLSTATE_QUERY_CANCELED = "57014"

    fun <T> runControlled(
        readSource: DuckLakePlanningReadSource,
        context: PlanningExecutionContext,
        action: (DuckLakePlanningBudget) -> T,
    ): T {
        context.scanContext?.checkCancelled()
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("DuckLake scan planning was interrupted")
        }
        val control = DucklakeReadSessionControl(context.limits.jdbcTimeoutSeconds())
        val cancelledFlag = AtomicBoolean(false)
        val budget = DuckLakePlanningBudget(
            context.limits,
            context.scanContext,
            control,
            cancelledFlag,
            context.nanoClock,
        )
        val activeControl = AtomicReference<DucklakeReadSessionControl?>(control)
        val dispatcher = context.cancelDispatcher ?: DuckLakeCancelDispatcher.FALLBACK
        context.scanContext?.whenCancelled {
            // Immediate non-blocking sticky signal; JDBC Statement.cancel() network I/O is
            // dispatched asynchronously on the bounded lifecycle-owned cancel executor.
            cancelledFlag.set(true)
            val current = activeControl.get()
            if (current != null) {
                dispatcher.dispatch {
                    if (activeControl.get() === current) {
                        context.cancelAction(current)
                    }
                }
            }
        }
        return try {
            runCatching {
                budget.checkActive()
                val value = readSource.readSession(control, Supplier {
                    budget.checkActive()
                    val produced = action(budget)
                    budget.checkActive()
                    produced
                })
                budget.checkActive()
                value
            }.getOrElse { failure ->
                throw normalizeFailure(failure, budget, context.scanContext, control, cancelledFlag)
            }
        } finally {
            activeControl.set(null)
        }
    }

    fun drainDataFiles(
        readSource: DuckLakePlanningReadSource,
        tableId: Long,
        snapshotId: Long,
        budget: DuckLakePlanningBudget,
        scanContext: ConnectorScanContext? = null,
    ): List<DucklakeDataFile> {
        val pageSize = budget.limits.pageSize
        var cursor: DucklakeDataFileCursor? = null
        val files = ArrayList<DucklakeDataFile>()
        val seenFileIds = HashSet<Long>()
        while (true) {
            budget.chargePage()
            budget.chargeWork(1L)
            val page = readSource.getDataFilesPage(tableId, snapshotId, cursor, pageSize)
            if (page.size > pageSize) {
                throw DorisConnectorException(
                    "DuckLake data-file page exceeded requested limit ($pageSize): got ${page.size}",
                )
            }
            if (page.isEmpty()) {
                return files
            }
            for (entry in page) {
                val entryCursor = entry.cursor
                val file = entry.dataFile
                validateDataFileEntry(entryCursor, file, cursor, seenFileIds)
                budget.chargeDataFile()
                budget.chargeWork(if (file.deleteFilePath != null) 2L else 1L)
                budget.chargeText(file.path)
                budget.chargeText(file.deleteFilePath)
                files.add(file)
                cursor = entryCursor
            }
            scanContext?.filesEnumerated(page.size.toLong())
        }
    }

    fun drainFilePartitionValuesByFileIds(
        readSource: DuckLakePlanningReadSource,
        tableId: Long,
        snapshotId: Long,
        dataFileIds: Collection<Long>,
        budget: DuckLakePlanningBudget,
    ): Map<Long, List<DucklakeFilePartitionValue>> {
        val distinctIds = dataFileIds.distinct().sorted()
        if (distinctIds.isEmpty()) {
            return emptyMap()
        }
        if (distinctIds.first() < 0L) {
            throw DorisConnectorException("Invalid negative data_file_id in partition value lookup")
        }
        val target = TableSnapshot(tableId, snapshotId)
        val result = LinkedHashMap<Long, MutableList<DucklakeFilePartitionValue>>()
        for (batch in distinctIds.chunked(DuckLakePlanningLimits.MAX_ID_BATCH_SIZE)) {
            drainFilePartitionValueBatch(readSource, target, batch, budget, result)
        }
        return result
    }

    fun readPartitionSpecs(
        readSource: DuckLakePlanningReadSource,
        tableId: Long,
        snapshotId: Long,
        budget: DuckLakePlanningBudget,
    ): List<DucklakePartitionSpec> {
        budget.checkActive()
        budget.chargeWork(1L)
        val specs = readSource.getPartitionSpecs(tableId, snapshotId)
        for (spec in specs) {
            budget.chargeWork(1L + spec.fields.size.toLong())
            for (field in spec.fields) {
                if (field.partitionKeyIndex < 0) {
                    throw DorisConnectorException(
                        "Invalid negative partition_key_index (${field.partitionKeyIndex}) in partition spec ${spec.partitionId}",
                    )
                }
                budget.chargeText(field.transform.name)
            }
        }
        return specs
    }

    fun readTableColumns(
        catalog: DucklakeCatalog,
        tableId: Long,
        snapshotId: Long,
        budget: DuckLakePlanningBudget,
    ): List<DucklakeColumn> {
        budget.checkActive()
        budget.chargeWork(1L)
        val columns = catalog.getTableColumns(tableId, snapshotId)
        budget.chargeWork(columns.size.toLong())
        for (column in columns) {
            budget.chargeText(column.columnName)
        }
        return columns
    }

    fun readPartitionNameMaps(
        catalog: DucklakeCatalog,
        mappingIds: Collection<Long>,
        budget: DuckLakePlanningBudget,
    ): Map<Long, Map<Long, String>> =
        readChunkedNameMaps(mappingIds, budget) { batch -> catalog.getPartitionNameMaps(batch) }

    fun readNameMaps(
        catalog: DucklakeCatalog,
        mappingIds: Collection<Long>,
        budget: DuckLakePlanningBudget,
    ): Map<Long, Map<Long, String>> =
        readChunkedNameMaps(mappingIds, budget) { batch -> catalog.getNameMaps(batch) }

    private fun readChunkedNameMaps(
        mappingIds: Collection<Long>,
        budget: DuckLakePlanningBudget,
        loader: (Set<Long>) -> Map<Long, Map<Long, String>>,
    ): Map<Long, Map<Long, String>> {
        val distinctIds = mappingIds.distinct().sorted()
        if (distinctIds.isEmpty()) {
            return emptyMap()
        }
        val out = LinkedHashMap<Long, Map<Long, String>>()
        for (batch in distinctIds.chunked(DuckLakePlanningLimits.MAX_ID_BATCH_SIZE)) {
            budget.checkActive()
            budget.chargeWork(1L)
            val loaded = loader(batch.toSet())
            for ((mappingId, entries) in loaded) {
                budget.chargeWork(entries.size.toLong())
                for (name in entries.values) {
                    budget.chargeText(name)
                }
                out[mappingId] = entries
            }
        }
        return out
    }

    private data class TableSnapshot(val tableId: Long, val snapshotId: Long)

    private fun drainFilePartitionValueBatch(
        readSource: DuckLakePlanningReadSource,
        target: TableSnapshot,
        batch: List<Long>,
        budget: DuckLakePlanningBudget,
        out: MutableMap<Long, MutableList<DucklakeFilePartitionValue>>,
    ) {
        val pageSize = budget.limits.pageSize
        val batchSet = batch.toHashSet()
        var cursor: DucklakeFilePartitionCursor? = null
        while (true) {
            budget.chargePage()
            budget.chargeWork(1L)
            val page = readSource.getFilePartitionValuesByFileIdsPage(
                target.tableId,
                target.snapshotId,
                batch,
                cursor,
                pageSize,
            )
            if (page.size > pageSize) {
                throw DorisConnectorException(
                    "DuckLake file-partition-value page exceeded requested limit ($pageSize): got ${page.size}",
                )
            }
            if (page.isEmpty()) {
                return
            }
            for (value in page) {
                val nextCursor = validatePartitionValue(value, batchSet, cursor)
                budget.chargePartitionValue()
                budget.chargeWork(1L)
                budget.chargeText(value.partitionValue)
                out.getOrPut(value.dataFileId) { ArrayList() }.add(value)
                cursor = nextCursor
            }
        }
    }

    private fun validateDataFileEntry(
        entryCursor: DucklakeDataFileCursor,
        file: DucklakeDataFile,
        previousCursor: DucklakeDataFileCursor?,
        seenFileIds: MutableSet<Long>,
    ) {
        val error = dataFileEntryError(entryCursor, file, previousCursor, seenFileIds)
        if (error != null) {
            throw DorisConnectorException(error)
        }
    }

    private fun dataFileEntryError(
        entryCursor: DucklakeDataFileCursor,
        file: DucklakeDataFile,
        previousCursor: DucklakeDataFileCursor?,
        seenFileIds: MutableSet<Long>,
    ): String? {
        val deleteFileId = entryCursor.deleteFileId
        val validIds = entryCursor.dataFileId >= 0L &&
            (deleteFileId == null || deleteFileId >= 0L) &&
            entryCursor.dataFileId == file.dataFileId
        return when {
            !validIds -> "Invalid data-file page cursor $entryCursor for data_file_id=${file.dataFileId}"
            previousCursor != null && !isStrictlyAfter(entryCursor, previousCursor) ->
                "Non-progressing data-file page cursor: $entryCursor after $previousCursor"
            !seenFileIds.add(file.dataFileId) ->
                "Duplicate active data-file entry for data_file_id=${file.dataFileId} " +
                    "(multiple active delete associations are not supported)"
            else -> null
        }
    }

    private fun validatePartitionValue(
        value: DucklakeFilePartitionValue,
        batchSet: Set<Long>,
        previousCursor: DucklakeFilePartitionCursor?,
    ): DucklakeFilePartitionCursor {
        if (value.dataFileId < 0L || value.partitionKeyIndex < 0 || value.dataFileId !in batchSet) {
            throw DorisConnectorException(
                "Invalid file-partition-value row for data_file_id=${value.dataFileId}, " +
                    "partition_key_index=${value.partitionKeyIndex}",
            )
        }
        val nextCursor = DucklakeFilePartitionCursor(value.dataFileId, value.partitionKeyIndex)
        if (previousCursor != null && !isStrictlyAfter(nextCursor, previousCursor)) {
            throw DorisConnectorException(
                "Non-progressing file-partition-value page cursor: $nextCursor after $previousCursor",
            )
        }
        return nextCursor
    }

    private fun normalizeFailure(
        failure: Throwable,
        budget: DuckLakePlanningBudget,
        scanContext: ConnectorScanContext?,
        control: DucklakeReadSessionControl,
        cancelledFlag: AtomicBoolean,
    ): Throwable {
        if (isPassthroughFailure(failure)) {
            return failure
        }
        val cancelled = cancelledFlag.get() || scanContext?.isCancelled == true || control.isCancelled
        val sqlCancelOrTimeout = hasSqlTimeoutOrCancel(failure)
        if (cancelled && (sqlCancelOrTimeout || failure is SQLException)) {
            return CancellationException("DuckLake scan planning was cancelled").apply { initCause(failure) }
        }
        if (sqlCancelOrTimeout || (failure is SQLException && budget.isExpired())) {
            return DorisConnectorException(
                "DuckLake scan planning exceeded timeout (${budget.limits.timeoutMillis}ms)",
                failure,
            )
        }
        if (failure is SQLException) {
            return DorisConnectorException(
                "DuckLake scan planning SQL error: ${failure.message}",
                failure,
            )
        }
        return failure
    }

    private fun isPassthroughFailure(failure: Throwable): Boolean =
        failure is Error ||
            failure is CancellationException ||
            failure is DorisConnectorException ||
            failure is DucklakeException

    private fun hasSqlTimeoutOrCancel(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.any { cause ->
            cause is SQLTimeoutException ||
                cause is SQLTransientConnectionException ||
                (cause is SQLException && cause.sqlState == SQLSTATE_QUERY_CANCELED)
        }
}
