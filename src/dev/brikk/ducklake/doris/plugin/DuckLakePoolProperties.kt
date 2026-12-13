package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.DucklakeCatalogConfig
import java.time.Duration
import java.util.Locale

/**
 * Connection-pool knobs. Every value is optional: an absent setting keeps the catalog library's
 * default, except `catalog.connection-timeout` is bounded relative to [DuckLakePlanningLimits.timeoutMillis]
 * and never accepts HikariCP's unbounded `0` sentinel so pool acquisition cannot defeat planning
 * deadlines.
 */
internal object DuckLakePoolProperties {
    private const val MIN_CONNECTION_TIMEOUT_MILLIS = 250L
    private val duration = Regex("^(\\d+)\\s*(ms|s|m|h|d)$", RegexOption.IGNORE_CASE)
    private val multipliers = mapOf("ms" to 1L, "s" to 1000L, "m" to 60_000L, "h" to 3_600_000L, "d" to 86_400_000L)

    fun validate(
        properties: Map<String, String>,
        planningLimits: DuckLakePlanningLimits = DuckLakePlanningLimits.DEFAULT,
    ) {
        configure(DucklakeCatalogConfig(), properties, planningLimits)
    }

    fun configure(
        config: DucklakeCatalogConfig,
        properties: Map<String, String>,
        planningLimits: DuckLakePlanningLimits = DuckLakePlanningLimits.DEFAULT,
    ) {
        val max = integer(properties, DuckLakeConnectorProperties.CATALOG_MAX_CONNECTIONS, 1)
        val min = integer(properties, DuckLakeConnectorProperties.CATALOG_MIN_IDLE_CONNECTIONS, 0)
        require((min ?: config.minIdleCatalogConnections) <= (max ?: config.maxCatalogConnections)) {
            "DuckLake property '${DuckLakeConnectorProperties.CATALOG_MIN_IDLE_CONNECTIONS}' must not exceed " +
                "'${DuckLakeConnectorProperties.CATALOG_MAX_CONNECTIONS}'"
        }
        max?.let { config.maxCatalogConnections = it }
        min?.let { config.minIdleCatalogConnections = it }
        duration(properties, DuckLakeConnectorProperties.CATALOG_CONNECTION_IDLE_TIMEOUT, 10_000, allowZero = true)
            ?.let { config.catalogConnectionIdleTimeout = it }
        duration(properties, DuckLakeConnectorProperties.CATALOG_CONNECTION_MAX_LIFETIME, 30_000, allowZero = true)
            ?.let { config.catalogConnectionMaxLifetime = it }

        val effectiveMaxConnectionTimeoutMillis = maxOf(MIN_CONNECTION_TIMEOUT_MILLIS, planningLimits.timeoutMillis)
        val configuredTimeout = duration(
            properties,
            DuckLakeConnectorProperties.CATALOG_CONNECTION_TIMEOUT,
            MIN_CONNECTION_TIMEOUT_MILLIS,
            allowZero = false,
        )
        if (configuredTimeout != null) {
            require(configuredTimeout.toMillis() <= effectiveMaxConnectionTimeoutMillis) {
                "DuckLake property '${DuckLakeConnectorProperties.CATALOG_CONNECTION_TIMEOUT}' " +
                    "(${configuredTimeout.toMillis()}ms) must not exceed the effective planning timeout " +
                    "bound (${effectiveMaxConnectionTimeoutMillis}ms)"
            }
            config.catalogConnectionTimeout = configuredTimeout
        } else if (effectiveMaxConnectionTimeoutMillis < config.catalogConnectionTimeout.toMillis()) {
            config.catalogConnectionTimeout = Duration.ofMillis(effectiveMaxConnectionTimeoutMillis)
        }
    }

    fun integer(properties: Map<String, String>, name: String, minimum: Int): Int? = properties[name]?.let { text ->
        val value = text.trim().toIntOrNull()
        require(value != null && value >= minimum) { "DuckLake property '$name' must be an integer >= $minimum" }
        value
    }

    fun duration(
        properties: Map<String, String>,
        name: String,
        minimumMillis: Long,
        allowZero: Boolean = true,
    ): Duration? = properties[name]?.let { text ->
        val match = duration.matchEntire(text.trim())
        requireNotNull(match) { "DuckLake property '$name' requires a whole-number duration in ms, s, m, h or d" }
        val count = match.groupValues[1].toLongOrNull()
        requireNotNull(count) { "DuckLake property '$name' exceeds the supported duration range" }
        val millis = try {
            Math.multiplyExact(count, multipliers.getValue(match.groupValues[2].lowercase(Locale.ROOT)))
        } catch (overflow: ArithmeticException) {
            throw IllegalArgumentException("DuckLake property '$name' exceeds the supported duration range", overflow)
        }
        if (allowZero) {
            require(millis == 0L || millis >= minimumMillis) {
                "DuckLake property '$name' must be zero or at least ${minimumMillis}ms (HikariCP limit)"
            }
        } else {
            require(millis >= minimumMillis) {
                "DuckLake property '$name' must be at least ${minimumMillis}ms (unbounded 0 is disallowed)"
            }
        }
        Duration.ofMillis(millis)
    }
}
