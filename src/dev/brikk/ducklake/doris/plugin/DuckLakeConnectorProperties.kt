package dev.brikk.ducklake.doris.plugin

/** Catalog property names. Required-key validation happens in [DuckLakeConnectorProvider.validateProperties]. */
internal object DuckLakeConnectorProperties {

    const val METADATA_URL = "metadata.url"
    const val METADATA_USER = "metadata.user"
    const val METADATA_PASSWORD = "metadata.password"
    const val STORAGE_WAREHOUSE = "storage.warehouse"
    const val CATALOG_MAX_CONNECTIONS = "catalog.max-connections"
    const val CATALOG_MIN_IDLE_CONNECTIONS = "catalog.min-idle-connections"
    const val CATALOG_CONNECTION_IDLE_TIMEOUT = "catalog.connection-idle-timeout"
    const val CATALOG_CONNECTION_MAX_LIFETIME = "catalog.connection-max-lifetime"
    const val CATALOG_CONNECTION_TIMEOUT = "catalog.connection-timeout"

    /**
     * Default false maps DuckLake `timestamptz` to zone-naive DATETIMEV2 (values are correct UTC
     * instants). True maps it to zone-aware TIMESTAMPTZ, which needs a BE that can read
     * TIMESTAMP_MICROS(isAdjustedToUtc) into a TimeStampTz slot — master only, not in any 4.x release.
     */
    const val ENABLE_MAPPING_TIMESTAMP_TZ = "enable.mapping.timestamp_tz"

    /** Floor for `expire_snapshots`' retention mode, so a careless threshold can't drop recent snapshots. Default 7d. */
    const val MAINTENANCE_MIN_RETENTION = "maintenance.min-retention"

    /** Optional scan-planning bounds; values may lower the built-in ceilings but never raise them. */
    const val PLANNING_PAGE_SIZE = "planning.page-size"
    const val PLANNING_MAX_PAGES = "planning.max-pages"
    const val PLANNING_MAX_DATA_FILES = "planning.max-data-files"
    const val PLANNING_MAX_PARTITION_VALUES = "planning.max-partition-values"
    const val PLANNING_MAX_PATH_BYTES = "planning.max-path-bytes"
    const val PLANNING_MAX_WORK_UNITS = "planning.max-work-units"
    const val PLANNING_TIMEOUT = "planning.timeout"

    /** SQL page/batch size (1..1024) for bounded cleanup/orphan catalog scans. Default 1024. */
    const val MAINTENANCE_CLEANUP_SQL_PAGE_SIZE = "maintenance.cleanup.sql-page-size"

    /** Aggregate catalog + storage entry traversal limit before deletion. Default 1,000,000. */
    const val MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES = "maintenance.cleanup.max-traversed-entries"

    /** Aggregate catalog + storage path byte limit before deletion. Default 128 MiB. */
    const val MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES = "maintenance.cleanup.max-traversed-bytes"

    /** `metadata.password` is optional (trust auth); the pool and mapping knobs have defaults. */
    val REQUIRED_KEYS: List<String> = listOf(
        METADATA_URL,
        METADATA_USER,
        STORAGE_WAREHOUSE,
    )

    fun requireString(props: Map<String, String>, key: String): String {
        val value = props[key]
        require(!value.isNullOrEmpty()) {
            "DuckLake catalog property '$key' is required"
        }
        return value
    }
}
