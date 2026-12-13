package dev.brikk.ducklake.doris.plugin

import java.util.Locale

/**
 * Hard-capped scan planning bounds for supported DuckLake 1.0 reads.
 *
 * Catalog properties under `planning.*` may tighten any bound, never raise it past its ceiling.
 * Exhausting any bound fails closed rather than truncating scan ranges or falling back to an
 * unbounded catalog query.
 */
internal data class DuckLakePlanningLimits(
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val maxPages: Int = MAX_PAGES_CEILING,
    val maxDataFiles: Int = MAX_DATA_FILES_CEILING,
    val maxPartitionValues: Int = MAX_PARTITION_VALUES_CEILING,
    val maxPathBytes: Long = MAX_PATH_BYTES_CEILING,
    val maxWorkUnits: Long = MAX_WORK_UNITS_CEILING,
    val timeoutMillis: Long = MAX_TIMEOUT_MILLIS_CEILING,
) {
    init {
        require(pageSize in 1..MAX_PAGE_SIZE_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_PAGE_SIZE}' must be in 1..$MAX_PAGE_SIZE_CEILING"
        }
        require(maxPages in 1..MAX_PAGES_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_MAX_PAGES}' must be in 1..$MAX_PAGES_CEILING"
        }
        require(maxDataFiles in 1..MAX_DATA_FILES_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES}' must be in 1..$MAX_DATA_FILES_CEILING"
        }
        require(maxPartitionValues in 1..MAX_PARTITION_VALUES_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES}' must be in 1..$MAX_PARTITION_VALUES_CEILING"
        }
        require(maxPathBytes in 1L..MAX_PATH_BYTES_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_MAX_PATH_BYTES}' must be in 1..$MAX_PATH_BYTES_CEILING"
        }
        require(maxWorkUnits in 1L..MAX_WORK_UNITS_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS}' must be in 1..$MAX_WORK_UNITS_CEILING"
        }
        require(timeoutMillis in 1L..MAX_TIMEOUT_MILLIS_CEILING) {
            "DuckLake property '${DuckLakeConnectorProperties.PLANNING_TIMEOUT}' must be in 1ms..${MAX_TIMEOUT_MILLIS_CEILING}ms"
        }
    }

    /** Whole-second ceiling for `DucklakeReadSessionControl`, which accepts `1..3600` seconds. */
    fun jdbcTimeoutSeconds(): Int =
        ((timeoutMillis + 999L) / 1000L).toInt().coerceIn(1, MAX_JDBC_TIMEOUT_SECONDS)

    companion object {
        const val DEFAULT_PAGE_SIZE: Int = 256
        const val MAX_PAGE_SIZE_CEILING: Int = 1024
        const val MAX_ID_BATCH_SIZE: Int = 1024
        const val MAX_PAGES_CEILING: Int = 256
        const val MAX_DATA_FILES_CEILING: Int = 4096
        const val MAX_PARTITION_VALUES_CEILING: Int = 16_384
        const val MAX_PATH_BYTES_CEILING: Long = 4L * 1024L * 1024L
        const val MAX_WORK_UNITS_CEILING: Long = 100_000L
        /** Matches HikariCP's 250ms minimum connectionTimeout so configured planning timeouts bound pool acquisition. */
        const val MIN_CONFIGURED_TIMEOUT_MILLIS: Long = 250L
        const val MAX_TIMEOUT_MILLIS_CEILING: Long = 30_000L
        private const val MAX_JDBC_TIMEOUT_SECONDS: Int = 30

        private val DURATION_PATTERN = Regex("^(\\d+)\\s*(ms|s|m|h|d)$", RegexOption.IGNORE_CASE)
        private val DURATION_MULTIPLIERS = mapOf(
            "ms" to 1L,
            "s" to 1000L,
            "m" to 60_000L,
            "h" to 3_600_000L,
            "d" to 86_400_000L,
        )

        val DEFAULT: DuckLakePlanningLimits = DuckLakePlanningLimits()

        fun from(properties: Map<String, String>): DuckLakePlanningLimits = DuckLakePlanningLimits(
            pageSize = boundedInt(
                properties,
                DuckLakeConnectorProperties.PLANNING_PAGE_SIZE,
                DEFAULT_PAGE_SIZE,
                MAX_PAGE_SIZE_CEILING,
            ),
            maxPages = boundedInt(
                properties,
                DuckLakeConnectorProperties.PLANNING_MAX_PAGES,
                MAX_PAGES_CEILING,
                MAX_PAGES_CEILING,
            ),
            maxDataFiles = boundedInt(
                properties,
                DuckLakeConnectorProperties.PLANNING_MAX_DATA_FILES,
                MAX_DATA_FILES_CEILING,
                MAX_DATA_FILES_CEILING,
            ),
            maxPartitionValues = boundedInt(
                properties,
                DuckLakeConnectorProperties.PLANNING_MAX_PARTITION_VALUES,
                MAX_PARTITION_VALUES_CEILING,
                MAX_PARTITION_VALUES_CEILING,
            ),
            maxPathBytes = boundedLong(
                properties,
                DuckLakeConnectorProperties.PLANNING_MAX_PATH_BYTES,
                MAX_PATH_BYTES_CEILING,
                MAX_PATH_BYTES_CEILING,
            ),
            maxWorkUnits = boundedLong(
                properties,
                DuckLakeConnectorProperties.PLANNING_MAX_WORK_UNITS,
                MAX_WORK_UNITS_CEILING,
                MAX_WORK_UNITS_CEILING,
            ),
            timeoutMillis = boundedDurationMillis(
                properties,
                DuckLakeConnectorProperties.PLANNING_TIMEOUT,
                MAX_TIMEOUT_MILLIS_CEILING,
                MIN_CONFIGURED_TIMEOUT_MILLIS,
                MAX_TIMEOUT_MILLIS_CEILING,
            ),
        )

        private fun boundedInt(
            properties: Map<String, String>,
            name: String,
            defaultValue: Int,
            ceiling: Int,
        ): Int {
            val raw = properties[name] ?: return defaultValue
            val parsed = raw.trim().toIntOrNull()
            require(parsed != null && parsed in 1..ceiling) {
                "DuckLake property '$name' must be an integer in 1..$ceiling"
            }
            return parsed
        }

        private fun boundedLong(
            properties: Map<String, String>,
            name: String,
            defaultValue: Long,
            ceiling: Long,
        ): Long {
            val raw = properties[name] ?: return defaultValue
            val parsed = raw.trim().toLongOrNull()
            require(parsed != null && parsed in 1L..ceiling) {
                "DuckLake property '$name' must be an integer in 1..$ceiling"
            }
            return parsed
        }

        private fun boundedDurationMillis(
            properties: Map<String, String>,
            name: String,
            defaultMillis: Long,
            minMillis: Long,
            ceilingMillis: Long,
        ): Long {
            val raw = properties[name] ?: return defaultMillis
            val match = DURATION_PATTERN.matchEntire(raw.trim())
            requireNotNull(match) {
                "DuckLake property '$name' requires a whole-number duration in ms, s, m, h or d"
            }
            val count = match.groupValues[1].toLongOrNull()
            requireNotNull(count) { "DuckLake property '$name' exceeds the supported duration range" }
            val unitMillis = DURATION_MULTIPLIERS.getValue(match.groupValues[2].lowercase(Locale.ROOT))
            val millis = try {
                Math.multiplyExact(count, unitMillis)
            } catch (overflow: ArithmeticException) {
                throw IllegalArgumentException("DuckLake property '$name' exceeds the supported duration range", overflow)
            }
            require(millis in minMillis..ceilingMillis) {
                "DuckLake property '$name' must be in ${minMillis}ms..${ceilingMillis}ms"
            }
            return millis
        }
    }
}
