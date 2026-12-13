package dev.brikk.ducklake.doris.plugin

import org.apache.doris.connector.spi.DorisConnectorException

/**
 * Hard bounds for `cleanup_old_files` and `remove_orphan_files` catalog and storage scans.
 *
 * Malformed or out-of-range settings fail closed at construction; hitting an aggregate traversal or
 * byte limit during SQL paging or storage listing fails closed before deleting any object.
 */
internal data class DuckLakeCleanupBudget(
    val sqlPageSize: Int = DEFAULT_SQL_PAGE_SIZE,
    val maxTraversedEntries: Long = DEFAULT_MAX_TRAVERSED_ENTRIES,
    val maxTraversedBytes: Long = DEFAULT_MAX_TRAVERSED_BYTES,
) {
    init {
        validateRange(
            sqlPageSize in 1..MAX_SQL_PAGE_SIZE,
            "Invalid ${DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE} '$sqlPageSize': " +
                "expected an integer in 1..$MAX_SQL_PAGE_SIZE",
        )
        validateRange(
            maxTraversedEntries > 0L,
            "Invalid ${DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES} " +
                "'$maxTraversedEntries': expected a positive integer",
        )
        validateRange(
            maxTraversedBytes > 0L,
            "Invalid ${DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES} " +
                "'$maxTraversedBytes': expected a positive integer",
        )
    }

    fun newTracker(operation: String): CleanupBudgetTracker = CleanupBudgetTracker(operation, this)

    internal companion object {
        /** Matches `DucklakeCleanupLimits.MAX_BATCH_SIZE` in the catalog library. */
        internal const val MAX_SQL_PAGE_SIZE: Int = 1024
        internal const val DEFAULT_SQL_PAGE_SIZE: Int = MAX_SQL_PAGE_SIZE
        internal const val DEFAULT_MAX_TRAVERSED_ENTRIES: Long = 1_000_000L
        internal const val DEFAULT_MAX_TRAVERSED_BYTES: Long = 128L * 1024L * 1024L

        fun fromProperties(properties: Map<String, String>): DuckLakeCleanupBudget =
            DuckLakeCleanupBudget(
                sqlPageSize = parseBoundedInt(
                    properties,
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE,
                    DEFAULT_SQL_PAGE_SIZE,
                    1..MAX_SQL_PAGE_SIZE,
                ),
                maxTraversedEntries = parsePositiveLong(
                    properties,
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES,
                    DEFAULT_MAX_TRAVERSED_ENTRIES,
                ),
                maxTraversedBytes = parsePositiveLong(
                    properties,
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES,
                    DEFAULT_MAX_TRAVERSED_BYTES,
                ),
            )

        private fun validateRange(valid: Boolean, message: String) {
            if (!valid) {
                throw DorisConnectorException(message)
            }
        }

        private fun parseBoundedInt(
            properties: Map<String, String>,
            key: String,
            defaultValue: Int,
            range: IntRange,
        ): Int {
            if (!properties.containsKey(key)) {
                return defaultValue
            }
            val raw = properties[key]
            val parsed = raw?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                ?: throw DorisConnectorException(
                    "Invalid $key '$raw': expected an integer in ${range.first}..${range.last}",
                )
            validateRange(
                parsed in range,
                "Invalid $key '$raw': expected an integer in ${range.first}..${range.last}",
            )
            return parsed
        }

        private fun parsePositiveLong(
            properties: Map<String, String>,
            key: String,
            defaultValue: Long,
        ): Long {
            if (!properties.containsKey(key)) {
                return defaultValue
            }
            val raw = properties[key]
            val parsed = raw?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
                ?: throw DorisConnectorException("Invalid $key '$raw': expected a positive integer")
            validateRange(parsed > 0L, "Invalid $key '$raw': expected a positive integer")
            return parsed
        }
    }
}

/**
 * Counts traversed SQL rows and storage objects plus their UTF-16 path bytes across an entire
 * maintenance call. Exceeding either limit throws [DorisConnectorException] immediately so an
 * incomplete scan never proceeds to deletion.
 */
internal class CleanupBudgetTracker(
    private val operation: String,
    private val budget: DuckLakeCleanupBudget,
) {
    var traversedEntries: Long = 0L
        private set

    var traversedBytes: Long = 0L
        private set

    fun recordEntry(phase: String, vararg paths: String?) {
        if (traversedEntries >= budget.maxTraversedEntries) {
            throw DorisConnectorException(
                "$operation aborted during $phase: traversed entry budget (${budget.maxTraversedEntries}) " +
                    "exceeded before deletion; refusing incomplete scan",
            )
        }
        traversedEntries += 1L
        recordPathArray(phase, paths)
    }

    fun recordBytes(phase: String, vararg paths: String?) {
        recordPathArray(phase, paths)
    }

    private fun recordPathArray(phase: String, paths: Array<out String?>) {
        var added = 0L
        for (path in paths) {
            if (path == null) continue
            val pathBytes = path.length.toLong() * UTF16_BYTES_PER_CHAR
            if (pathBytes > Long.MAX_VALUE - added) {
                throw byteLimitExceeded(phase)
            }
            added += pathBytes
        }
        if (added > budget.maxTraversedBytes - traversedBytes) {
            throw byteLimitExceeded(phase)
        }
        traversedBytes += added
    }

    private fun byteLimitExceeded(phase: String): DorisConnectorException =
        DorisConnectorException(
            "$operation aborted during $phase: traversed byte budget (${budget.maxTraversedBytes}) " +
                "exceeded before deletion; refusing incomplete scan",
        )

    private companion object {
        private const val UTF16_BYTES_PER_CHAR = 2L
    }
}
