package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeDataFileCursor
import dev.brikk.ducklake.catalog.DucklakeDataFilePageEntry
import dev.brikk.ducklake.catalog.DucklakeFilePartitionCursor
import dev.brikk.ducklake.catalog.DucklakeFilePartitionValue
import dev.brikk.ducklake.catalog.DucklakePartitionSpec
import dev.brikk.ducklake.catalog.DucklakeReadSessionControl
import dev.brikk.ducklake.catalog.JdbcDucklakeCatalog
import java.util.concurrent.CancellationException
import java.util.function.Supplier

/**
 * Seam for bounded scan-planning catalog reads.
 *
 * Production connectors always bind [JdbcPlanningReadSource] directly to [JdbcDucklakeCatalog]'s
 * concrete controlled session, SQL-paged data-file, and by-ID paged partition-value APIs with no
 * fallback to unbounded table-wide reads. Non-JDBC test doubles/delegates (which cannot subclass
 * `final class JdbcDucklakeCatalog`) use [DelegateMockPlanningReadSource], which still feeds every
 * returned row through the same [DuckLakePlanningBudget] and cursor validation.
 */
internal interface DuckLakePlanningReadSource {
    fun <T> readSession(control: DucklakeReadSessionControl, action: Supplier<T>): T

    fun getDataFilesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeDataFileCursor?,
        limit: Int,
    ): List<DucklakeDataFilePageEntry>

    fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec>

    fun getFilePartitionValuesByFileIdsPage(
        tableId: Long,
        snapshotId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue>
}

internal fun defaultPlanningReadSource(catalog: DucklakeCatalog): DuckLakePlanningReadSource =
    if (catalog is JdbcDucklakeCatalog) {
        JdbcPlanningReadSource(catalog)
    } else {
        DelegateMockPlanningReadSource(catalog)
    }

/**
 * Production planning read source backed strictly by concrete [JdbcDucklakeCatalog] APIs:
 * - `readSession(DucklakeReadSessionControl, Supplier)` for deadline and in-flight statement cancel
 * - `getDataFilesPage(tableId, snapshotId, after, limit)` for SQL-paged active data files
 * - `getFilePartitionValuesByFileIdsPage(tableId, dataFileIds, after, limit)` for SQL-paged by-ID
 *   partition values
 *
 * Never falls back silently to unbounded `getDataFiles` or `getFilePartitionValues`.
 */
internal class JdbcPlanningReadSource(
    private val catalog: JdbcDucklakeCatalog,
) : DuckLakePlanningReadSource {
    override fun <T> readSession(control: DucklakeReadSessionControl, action: Supplier<T>): T =
        catalog.readSession(control, action)

    override fun getDataFilesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeDataFileCursor?,
        limit: Int,
    ): List<DucklakeDataFilePageEntry> =
        catalog.getDataFilesPage(tableId, snapshotId, after, limit)

    override fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> =
        catalog.getPartitionSpecs(tableId, snapshotId)

    override fun getFilePartitionValuesByFileIdsPage(
        tableId: Long,
        snapshotId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> =
        catalog.getFilePartitionValuesByFileIdsPage(tableId, dataFileIds, after, limit)
}

/**
 * Test-only/mock adapter for non-[JdbcDucklakeCatalog] [DucklakeCatalog] implementations.
 * Slices delegate results into cursor-ordered pages so tests exercising delegates still traverse
 * the same pagination, cursor-progression, and budget gates.
 */
internal class DelegateMockPlanningReadSource(
    private val catalog: DucklakeCatalog,
) : DuckLakePlanningReadSource {
    override fun <T> readSession(control: DucklakeReadSessionControl, action: Supplier<T>): T {
        checkNotCancelled(control)
        return catalog.readSession(Supplier {
            checkNotCancelled(control)
            val result = action.get()
            checkNotCancelled(control)
            result
        })
    }

    override fun getDataFilesPage(
        tableId: Long,
        snapshotId: Long,
        after: DucklakeDataFileCursor?,
        limit: Int,
    ): List<DucklakeDataFilePageEntry> {
        val sorted = catalog.getDataFiles(tableId, snapshotId)
            .sortedBy { it.dataFileId }
            .map { file ->
                val cursor = DucklakeDataFileCursor(file.dataFileId, if (file.deleteFilePath != null) 0L else null)
                DucklakeDataFilePageEntry(cursor, file)
            }
        return sorted
            .filter { entry -> after == null || isStrictlyAfter(entry.cursor, after) }
            .take(limit)
    }

    override fun getPartitionSpecs(tableId: Long, snapshotId: Long): List<DucklakePartitionSpec> =
        catalog.getPartitionSpecs(tableId, snapshotId)

    override fun getFilePartitionValuesByFileIdsPage(
        tableId: Long,
        snapshotId: Long,
        dataFileIds: Collection<Long>,
        after: DucklakeFilePartitionCursor?,
        limit: Int,
    ): List<DucklakeFilePartitionValue> {
        val requested = dataFileIds.toHashSet()
        if (requested.isEmpty()) {
            return emptyList()
        }
        val all = catalog.getFilePartitionValues(tableId, snapshotId)
            .filterKeys { it in requested }
            .values
            .flatten()
            .sortedWith(compareBy<DucklakeFilePartitionValue>({ it.dataFileId }, { it.partitionKeyIndex }))
        return all
            .filter { value ->
                after == null || isStrictlyAfter(
                    DucklakeFilePartitionCursor(value.dataFileId, value.partitionKeyIndex),
                    after,
                )
            }
            .take(limit)
    }

    private fun checkNotCancelled(control: DucklakeReadSessionControl) {
        if (control.isCancelled) {
            throw CancellationException("DuckLake scan planning was cancelled")
        }
    }
}

internal fun isStrictlyAfter(next: DucklakeDataFileCursor, previous: DucklakeDataFileCursor): Boolean {
    if (next.dataFileId != previous.dataFileId) {
        return next.dataFileId > previous.dataFileId
    }
    return (next.deleteFileId ?: -1L) > (previous.deleteFileId ?: -1L)
}

internal fun isStrictlyAfter(next: DucklakeFilePartitionCursor, previous: DucklakeFilePartitionCursor): Boolean {
    if (next.dataFileId != previous.dataFileId) {
        return next.dataFileId > previous.dataFileId
    }
    return next.partitionKeyIndex > previous.partitionKeyIndex
}
