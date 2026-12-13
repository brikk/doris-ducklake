package dev.brikk.ducklake.doris.plugin

import java.util.Locale
import java.util.Optional

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeDataFile

import org.apache.doris.connector.spi.ConnectorSession
import org.apache.doris.connector.spi.DorisConnectorException
import org.apache.doris.connector.spi.handle.ConnectorColumnHandle
import org.apache.doris.connector.spi.handle.ConnectorTableHandle
import org.apache.doris.connector.spi.pushdown.ConnectorExpression
import org.apache.doris.connector.spi.scan.ConnectorScanPlanProvider
import org.apache.doris.connector.spi.scan.ConnectorScanRange
import org.apache.doris.connector.spi.scan.ConnectorScanRequest
import org.apache.doris.thrift.TFileScanRangeParams
import org.apache.doris.thrift.TIcebergFileDesc
import org.apache.doris.thrift.TTableFormatFileDesc

/**
 * Splits a DuckLake 1.0 table read into one scan range per data file active at the snapshot pinned
 * on [DuckLakeTableHandle]. Collapses COUNT(*) to a single metadata-served range and trims the file
 * list under LIMIT when either is provably exact.
 *
 * All catalog reads during scan planning run inside a controlled read session bounded by
 * [DuckLakePlanningLimits] (pages, active data files, partition values, aggregate path/metadata
 * UTF-8 bytes, work units, deadline, and API30 [org.apache.doris.connector.spi.scan.ConnectorScanContext]
 * cancellation). Emitted ranges are point-in-time file references, not physical retention leases.
 *
 * Anything the Doris BE reader cannot apply correctly (inlined deletes, historical reads over delete
 * files, partially-compacted files older than the pin) is refused with an explanatory error rather
 * than returning wrong rows.
 */
internal class DuckLakeScanPlanProvider(
    private val catalog: DucklakeCatalog,
    private val pathResolver: DuckLakePathResolver,
    catalogProperties: Map<String, String>,
    private val readSource: DuckLakePlanningReadSource = defaultPlanningReadSource(catalog),
    private val cancelDispatcher: DuckLakeCancelDispatcher? = null,
    private val nanoClock: () -> Long = System::nanoTime,
) : ConnectorScanPlanProvider {

    private val catalogProperties: Map<String, String> = catalogProperties.toMap()
    private val planningLimits: DuckLakePlanningLimits = DuckLakePlanningLimits.from(this.catalogProperties)
    private val inlinedData = DuckLakeInlinedDataRanges(catalog, this.catalogProperties)

    /**
     * `requiredPartitions` is not consumed: file pruning is predicate-driven via
     * [DuckLakeTableHandle.prunedFileIds] / [DuckLakeTableHandle.prunedExcludedFileIds].
     * `limit` is consumed when the trim is provably safe.
     */
    override fun planScan(
        session: ConnectorSession?,
        request: ConnectorScanRequest,
    ): List<ConnectorScanRange> =
        DuckLakePlanningReader.runControlled(
            readSource = readSource,
            context = PlanningExecutionContext(
                limits = planningLimits,
                scanContext = request.scanContext,
                cancelDispatcher = cancelDispatcher,
                nanoClock = nanoClock,
            ),
        ) { budget ->
            planScanInternal(request, budget)
        }

    /** Delete-file paths carried on a range's iceberg params, for the VERBOSE per-backend EXPLAIN block. */
    override fun getDeleteFiles(tableFormatParams: TTableFormatFileDesc?): List<String> {
        if (tableFormatParams == null || !tableFormatParams.isSetIcebergParams) {
            return emptyList()
        }
        val icebergParams: TIcebergFileDesc = tableFormatParams.icebergParams
        if (!icebergParams.isSetDeleteFiles) {
            return emptyList()
        }
        return icebergParams.deleteFiles
            ?.filter { it != null && it.isSetPath }
            ?.map { it.path }
            ?: emptyList()
    }

    private fun planScanInternal(
        request: ConnectorScanRequest,
        budget: DuckLakePlanningBudget,
    ): List<ConnectorScanRange> {
        val dlHandle = request.tableHandle.asDuckLakeHandle<DuckLakeTableHandle>()

        budget.checkActive()
        budget.chargeWork(2L)
        val schema = catalog.getSchema(dlHandle.database, dlHandle.snapshotId)
            ?: throw IllegalStateException(
                "Schema metadata missing for '${dlHandle.database}' at snapshot ${dlHandle.snapshotId}",
            )
        val table = catalog.getTableById(dlHandle.tableId, dlHandle.snapshotId)
            ?: throw IllegalStateException(
                "Table metadata missing for tableId=${dlHandle.tableId} at snapshot ${dlHandle.snapshotId}",
            )

        budget.checkActive()
        budget.chargeWork(1L)
        failOnInlinedDeletes(dlHandle)

        val tableDataPath = pathResolver.resolveTableDataPath(schema, table)
        budget.chargeText(tableDataPath)

        val dataFiles = DuckLakePlanningReader.drainDataFiles(
            readSource,
            dlHandle.tableId,
            dlHandle.snapshotId,
            budget,
            request.scanContext,
        )
        failOnHistoricalDeleteFiles(dlHandle, dataFiles, budget)
        failOnUnfilterablePartialFile(dlHandle, dataFiles)

        val serveCount = request.isCountPushdown &&
            isCountServableFromMetadata(dlHandle, request.filter, dataFiles, budget)
        val scanFiles = if (serveCount) {
            listOfNotNull(dataFiles.firstOrNull())
        } else {
            selectScanFiles(dlHandle, request, dataFiles, budget)
        }
        val partitions = DuckLakeScanPartitionContext.resolve(
            catalog,
            readSource,
            dlHandle,
            DuckLakeScanPartitionContext.FileSelection(dataFiles, scanFiles),
            budget,
        )

        if (serveCount) {
            val ranges = planCountPushdown(dataFiles, tableDataPath, partitions, budget)
            budget.checkActive()
            request.scanContext?.splitsGenerated(ranges.size.toLong())
            return ranges
        }

        val ranges = ArrayList<ConnectorScanRange>(scanFiles.size)
        for (file in scanFiles) {
            budget.checkActive()
            ranges.add(buildRange(file, tableDataPath, partitions, PUSH_DOWN_COUNT_NONE, budget))
        }
        // Inlined rows live in no catalog data file, so a file-id prune can't exclude them; the BE
        // re-applies the pushed filter to the synthesized range. Dropping them under a prune made
        // `WHERE ...` return empty for inlined tables.
        ranges.addAll(planInlinedRanges(dlHandle, budget))
        budget.checkActive()
        request.scanContext?.splitsGenerated(ranges.size.toLong())
        return ranges
    }

    private fun selectScanFiles(
        dlHandle: DuckLakeTableHandle,
        request: ConnectorScanRequest,
        dataFiles: List<DucklakeDataFile>,
        budget: DuckLakePlanningBudget,
    ): List<DucklakeDataFile> {
        val excludedIds = dlHandle.prunedExcludedFileIds
        val prunedIds = dlHandle.prunedFileIds
        val prunedFiles = when {
            // Retain unknown replacement/flushed file IDs introduced between applyFilter and planScan
            // (F07): the BE always re-evaluates the full pushed predicate.
            excludedIds != null -> dataFiles.filter { it.dataFileId !in excludedIds }
            prunedIds != null -> dataFiles.filter { it.dataFileId in prunedIds }
            else -> dataFiles
        }
        return trimFilesToLimit(prunedFiles, dlHandle, request, dataFiles, budget)
    }

    private fun planInlinedRanges(
        dlHandle: DuckLakeTableHandle,
        budget: DuckLakePlanningBudget,
    ): List<ConnectorScanRange> {
        budget.checkActive()
        budget.chargeWork(1L)
        val inlinedRanges = inlinedData.plan(dlHandle)
        for (range in inlinedRanges) {
            budget.chargeWork(1L)
            range.path.ifPresent { budget.chargeText(it) }
        }
        return inlinedRanges
    }

    /**
     * Inlined DELETEs tombstone file-resident rows via catalog positions the BE can't apply, so
     * scanning would over-return. Inlined DATA rows are served by [DuckLakeInlinedDataRanges].
     */
    private fun failOnInlinedDeletes(handle: DuckLakeTableHandle) {
        if (catalog.hasInlinedDeletes(handle.tableId, handle.snapshotId)) {
            throw DorisConnectorException(
                "DuckLake table has inlined DELETEs in the metadata catalog (rows in " +
                    "ducklake_inlined_delete_*, not a delete file); the Doris connector can't apply " +
                    "them at scan time yet. Flush them (DuckDB: CALL <lake>.flush_inlined_data()) or " +
                    "disable inlining (CALL <lake>.set_option('data_inlining_row_limit', '0')) and rewrite.",
            )
        }
    }

    /**
     * A delete file may carry positions from several snapshots; the Iceberg-style reader applies all
     * of them, so a read pinned before some of those deletions would under-return. A null
     * `partial_max` is not proof the file holds a single snapshot.
     */
    private fun failOnHistoricalDeleteFiles(
        handle: DuckLakeTableHandle,
        files: List<DucklakeDataFile>,
        budget: DuckLakePlanningBudget,
    ) {
        if (files.none { it.deleteFilePath != null }) return
        budget.checkActive()
        budget.chargeWork(1L)
        if (handle.snapshotId == catalog.currentSnapshotId) return
        throw DorisConnectorException(
            "Historical reads with delete files require per-position snapshot filtering; " +
                "the Doris reader cannot establish deletion visibility at snapshot ${handle.snapshotId}. " +
                "This read is refused rather than applying later deletions. Latest-snapshot reads remain available.",
        )
    }

    /**
     * A compacted file whose `partial_max` is newer than the pin physically holds rows from later
     * snapshots, tagged by the hidden `_ducklake_internal_snapshot_id` column. The BE has no hook to
     * filter on it, so scanning the file wholesale would over-return. Never fires at latest.
     */
    private fun failOnUnfilterablePartialFile(
        handle: DuckLakeTableHandle,
        dataFiles: List<DucklakeDataFile>,
    ) {
        if (dataFiles.any { (it.partialMax ?: Long.MIN_VALUE) > handle.snapshotId }) {
            throw DorisConnectorException(
                "Time travel to snapshot ${handle.snapshotId} reads a compacted (partial) data file " +
                    "that also contains rows from newer snapshots; the Doris connector cannot yet apply " +
                    "the per-row snapshot filter (hidden _ducklake_internal_snapshot_id column) the BE " +
                    "would need, so this read is not supported. Reads at the latest snapshot are unaffected.",
            )
        }
    }

    /**
     * Whether a no-grouping COUNT(*) is exactly the sum of `ducklake_data_file.record_count`. It is
     * not when:
     *  - any filter is in play: the count must be over all rows;
     *  - a data file has a position-delete file: deletes reduce the count below file metadata;
     *  - the pin is not the latest snapshot: compaction merges rows from several snapshots into one
     *    file whose record_count is the merged total, even when `partial_max` is null;
     *  - a partial file extends past the pin;
     *  - the table has inlined deletes or live inlined rows at the snapshot: those are in the catalog
     *    DB, not in any file.
     *
     * In-memory checks run first; the catalog round-trips only fire for a clean scan.
     */
    private fun isCountServableFromMetadata(
        dlHandle: DuckLakeTableHandle,
        filter: Optional<ConnectorExpression>,
        dataFiles: List<DucklakeDataFile>,
        budget: DuckLakePlanningBudget,
    ): Boolean {
        if (filter.isPresent || dlHandle.pushedFilter != null || dlHandle.prunedFileIds != null) {
            return false
        }
        if (dataFiles.any { it.deleteFilePath != null }) {
            return false
        }
        if (dataFiles.any { (it.partialMax ?: Long.MIN_VALUE) > dlHandle.snapshotId }) {
            return false
        }
        budget.checkActive()
        budget.chargeWork(1L)
        if (dlHandle.snapshotId != catalog.currentSnapshotId) {
            return false
        }
        budget.checkActive()
        budget.chargeWork(2L)
        if (catalog.hasInlinedDeletes(dlHandle.tableId, dlHandle.snapshotId)) {
            return false
        }
        val infos = catalog.getInlinedDataInfos(dlHandle.tableId, dlHandle.snapshotId)
        budget.chargeWork(infos.size.toLong())
        return infos.none { it.hasLiveRows }
    }

    /**
     * One range on the first data file carrying the summed total; the BE's count reader serves
     * `table_level_row_count` without opening the file. An empty table yields no range, so COUNT
     * returns 0.
     */
    private fun planCountPushdown(
        dataFiles: List<DucklakeDataFile>,
        tableDataPath: String,
        partitions: DuckLakeScanPartitionContext,
        budget: DuckLakePlanningBudget,
    ): List<ConnectorScanRange> {
        val first = dataFiles.firstOrNull() ?: return listOf()
        val totalRecords = dataFiles.sumOf { it.recordCount }
        return listOf(buildRange(first, tableDataPath, partitions, totalRecords, budget))
    }

    /**
     * The minimal prefix of [scanFiles] whose cumulative `record_count` reaches [request.limit]. Safe
     * only when `record_count` is an exact count of the rows the BE will read from each file, which is
     * exactly what [isCountServableFromMetadata] certifies (under that gate `scanFiles == dataFiles`).
     * The BE still applies the real LIMIT; this only spares it ranges it would never reach.
     * `limit <= 0` is the no-limit sentinel.
     */
    private fun trimFilesToLimit(
        scanFiles: List<DucklakeDataFile>,
        dlHandle: DuckLakeTableHandle,
        request: ConnectorScanRequest,
        dataFiles: List<DucklakeDataFile>,
        budget: DuckLakePlanningBudget,
    ): List<DucklakeDataFile> {
        val limit = request.limit
        if (limit <= 0 || scanFiles.isEmpty()) {
            return scanFiles
        }
        if (!isCountServableFromMetadata(dlHandle, request.filter, dataFiles, budget)) {
            return scanFiles
        }
        var cumulative = 0L
        var keep = 0
        for (file in scanFiles) {
            keep++
            cumulative += file.recordCount
            if (cumulative >= limit) {
                break
            }
        }
        return if (keep >= scanFiles.size) scanFiles else scanFiles.subList(0, keep)
    }

    /**
     * Full-file extent (start=0, length=fileSize); the BE splits along parquet row groups itself.
     * Identity partition values (body-carried) and hive path values (body-absent) are merged so a
     * partition-bearing range always reports its values.
     */
    private fun buildRange(
        file: DucklakeDataFile,
        tableDataPath: String,
        partitions: DuckLakeScanPartitionContext,
        pushDownRowCount: Long,
        budget: DuckLakePlanningBudget,
    ): DuckLakeScanRange {
        budget.chargeWork(1L)
        val absolutePath = pathResolver.resolveFilePath(file.path, file.pathIsRelative, tableDataPath)
        budget.chargeText(absolutePath)
        val identityColumns = partitions.identityPartitionValues(file, budget)
        val hiveColumns = partitions.hivePartitionValues(file, absolutePath, budget)
        val fePartitionValues: Map<String, String> = when {
            hiveColumns.isEmpty() -> identityColumns
            identityColumns.isEmpty() -> hiveColumns
            else -> LinkedHashMap<String, String>(identityColumns.size + hiveColumns.size).apply {
                putAll(identityColumns)
                putAll(hiveColumns)
            }
        }
        val positionDeletes = resolvePositionDeletes(file, tableDataPath)
        for (delete in positionDeletes) {
            budget.chargeWork(1L)
            budget.chargeText(delete.path)
        }
        return DuckLakeScanRange.Builder()
            .path(absolutePath)
            .start(0L)
            .length(file.fileSizeBytes)
            .fileSize(file.fileSizeBytes)
            .fileFormat(normalizeFileFormat(file.fileFormat))
            .positionDeletes(positionDeletes)
            .partitionBearing(partitions.partitionBearing)
            .partitionValues(fePartitionValues)
            .columnsFromPath(hiveColumns)
            .pushDownRowCount(pushDownRowCount)
            .build()
    }

    /** The catalog guarantees at most one active delete file per data file per snapshot and inlines it on the row. */
    private fun resolvePositionDeletes(
        file: DucklakeDataFile,
        tableDataPath: String,
    ): List<DuckLakePositionDelete> {
        val deletePath = file.deleteFilePath ?: return listOf()
        val isRelative = file.deleteFilePathIsRelative ?: true
        val absolutePath = pathResolver.resolveFilePath(deletePath, isRelative, tableDataPath)
        val format = normalizeFileFormat(file.deleteFileFormat ?: "parquet")
        return listOf(DuckLakePositionDelete(absolutePath, format))
    }

    /**
     * Scan-node properties: the BE reader dispatch, storage credentials (prefixed so
     * [populateScanLevelParams] can strip them back off), the field-id schema dictionary, and the
     * hive-layout partition keys.
     */
    override fun getScanNodeProperties(
        session: ConnectorSession?,
        handle: ConnectorTableHandle,
        columns: List<ConnectorColumnHandle>,
        filter: Optional<ConnectorExpression>,
    ): Map<String, String> = DuckLakePlanningReader.runControlled(
        readSource = readSource,
        context = PlanningExecutionContext(planningLimits, nanoClock = nanoClock),
    ) { budget ->
        val out: MutableMap<String, String> = linkedMapOf()
        // Without this PluginDrivenScanNode defaults to FORMAT_JNI and the iceberg reader bails.
        out[PROP_FILE_FORMAT_TYPE] = PARQUET_FORMAT
        for ((key, value) in catalogProperties) {
            if (isStorageProperty(key)) {
                out[PROP_LOCATION_PREFIX + key] = value
            }
        }

        val dlHandle = handle.asDuckLakeHandle<DuckLakeTableHandle>()
        val dataFiles = DuckLakePlanningReader.drainDataFiles(
            readSource,
            dlHandle.tableId,
            dlHandle.snapshotId,
            budget,
        )
        val mappingIds = dataFiles.mapNotNull { it.mappingId }.distinct().toSet()
        val hivePartitionColumnIds =
            DuckLakePlanningReader.readPartitionNameMaps(catalog, mappingIds, budget)
                .values
                .flatMapTo(HashSet()) { it.keys }

        schemaDictionaryProp(dlHandle, columns, mappingIds, hivePartitionColumnIds, budget)
            ?.let { encoded ->
                budget.chargeText(encoded)
                out[PROP_SCHEMA_DICTIONARY] = encoded
            }

        pathPartitionKeysProp(dlHandle, dataFiles, hivePartitionColumnIds, budget)
            ?.let { keys ->
                budget.chargeText(keys)
                out[PROP_PATH_PARTITION_KEYS] = keys
            }
        budget.checkActive()
        out
    }

    /**
     * Hive-layout partition columns are excluded from the dictionary: they are body-absent and
     * constant-filled from the path, and leaving them in makes the BE's field-id reader fail
     * "name_mapping must be set when read missing field id data file" on the partition slot.
     */
    private fun schemaDictionaryProp(
        handle: DuckLakeTableHandle,
        columns: List<ConnectorColumnHandle>,
        mappingIds: Set<Long>,
        hivePartitionColumnIds: Set<Long>,
        budget: DuckLakePlanningBudget,
    ): String? {
        val dlColumns = columns.mapNotNull { it as? DuckLakeColumnHandle }
        if (dlColumns.isEmpty()) {
            return null
        }
        val bodyColumns = dlColumns.filter { it.columnId !in hivePartitionColumnIds }
        val nameMaps = DuckLakePlanningReader.readNameMaps(catalog, mappingIds, budget).values
        budget.checkActive()
        budget.chargeWork(1L + bodyColumns.size.toLong())
        return encodeReadSchemaDictionary(catalog, handle, bodyColumns, nameMaps, mappingIds.isNotEmpty())
    }

    /**
     * `path_partition_keys` tells FileQueryScanNode to classify these columns as PARTITION_KEY and
     * exclude them from file decode; the per-range `columns_from_path` then fills them.
     *
     * The declaration is scan-node-wide, so a table mixing hive-layout files (partition columns in the
     * path) with natively-written partitioned files (partition columns in the body) is refused: the BE
     * would wrongly skip decoding the body column for the native files.
     */
    private fun pathPartitionKeysProp(
        dlHandle: DuckLakeTableHandle,
        dataFiles: List<DucklakeDataFile>,
        hivePartitionColumnIds: Set<Long>,
        budget: DuckLakePlanningBudget,
    ): String? {
        if (hivePartitionColumnIds.isEmpty()) {
            return null
        }
        if (dataFiles.any { it.partitionId != null && it.mappingId == null }) {
            throw DorisConnectorException(
                "DuckLake table mixes hive-layout add_files partition files (partition columns in the " +
                    "path) with natively-written partitioned files (partition columns in the parquet " +
                    "body); the Doris connector cannot serve both in one scan yet, because the " +
                    "scan-node path_partition_keys declaration is table-wide. Rewrite the table " +
                    "(e.g. INSERT ... SELECT into a fresh table) so all files share one layout.",
            )
        }
        val names = DuckLakePlanningReader.readTableColumns(catalog, dlHandle.tableId, dlHandle.snapshotId, budget)
            .filter { it.columnId in hivePartitionColumnIds }
            .map { it.columnName.lowercase(Locale.ROOT) }
        return if (names.isEmpty()) null else names.joinToString(",")
    }

    override fun populateScanLevelParams(
        params: TFileScanRangeParams,
        nodeProperties: Map<String, String>?,
    ) {
        if (nodeProperties.isNullOrEmpty()) {
            return
        }
        DuckLakeSchemaDictionary.apply(params, nodeProperties[PROP_SCHEMA_DICTIONARY])
        if (params.properties == null) {
            params.properties = mutableMapOf()
        }
        val out = params.properties
        for ((key, value) in nodeProperties) {
            if (!key.startsWith(PROP_LOCATION_PREFIX)) {
                continue
            }
            val stripped = key.substring(PROP_LOCATION_PREFIX.length)
            // The BE's S3ClientFactory reads `AWS_*` keys verbatim and the FE-side `s3.*` normaliser
            // does not run on the parquet reader path, so both spellings are emitted.
            out[stripped] = value
            val alias = canonicalAwsAlias(stripped)
            if (alias != null) {
                out.putIfAbsent(alias, value)
            }
        }
    }

    companion object {
        /** Prefix that ferries storage credentials through scan-node properties; stripped before the BE sees them. */
        const val PROP_LOCATION_PREFIX: String = "ducklake.location."

        /** Base64 field-id schema dictionary; `getScanNodeProperties` and `populateScanLevelParams` share no instance state. */
        const val PROP_SCHEMA_DICTIONARY: String = "ducklake.schema_dictionary"

        /** Read verbatim by PluginDrivenScanNode.getPathPartitionKeys. */
        const val PROP_PATH_PARTITION_KEYS: String = "path_partition_keys"

        /** Read by PluginDrivenScanNode.mapFileFormatType; `ConnectorScanRange.getFileFormat()` is not consulted. */
        const val PROP_FILE_FORMAT_TYPE: String = "file_format_type"

        const val PARQUET_FORMAT: String = "parquet"

        private const val PUSH_DOWN_COUNT_NONE: Long = -1L

        /** FE-form storage key → the BE's `AWS_*` alias (`be/src/util/s3_util.cpp`), or null. */
        fun canonicalAwsAlias(unprefixedKey: String): String? =
            when (unprefixedKey) {
                "s3.access_key" -> "AWS_ACCESS_KEY"
                "s3.secret_key" -> "AWS_SECRET_KEY"
                "s3.endpoint" -> "AWS_ENDPOINT"
                "s3.region" -> "AWS_REGION"
                "s3.session_token" -> "AWS_TOKEN"
                else -> null
            }

        /** Storage-credential keys forwarded to the BE. DuckLake-specific keys (`metadata.*`, `storage.warehouse`, …) are FE-only. */
        fun isStorageProperty(key: String): Boolean =
            key.startsWith("s3.") ||
                key.startsWith("AWS_") ||
                key.startsWith("aws.") ||
                key.startsWith("fs.") ||
                key == "use_path_style"

        /** The BE's reader dispatch is case-sensitive on the file format string. */
        private fun normalizeFileFormat(catalogFormat: String?): String =
            catalogFormat?.lowercase(Locale.ROOT) ?: "parquet"
    }
}
