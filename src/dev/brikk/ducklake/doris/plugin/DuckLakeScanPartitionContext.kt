package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeDataFile
import dev.brikk.ducklake.catalog.DucklakeFilePartitionValue
import dev.brikk.ducklake.catalog.DucklakePartitionSpec
import dev.brikk.ducklake.catalog.DucklakePartitionTransform
import org.apache.doris.connector.spi.DorisConnectorException
import java.util.Locale

/**
 * Resolved per-scan partition metadata and bounded per-file partition value expansion.
 *
 * Active identity fields and hive path mappings are resolved once per plan; per-file lookups charge
 * work units before indexing partition rows or parsing directory paths so pathological wide specs
 * or shared mappings fail closed before expanding across many files.
 */
internal class DuckLakeScanPartitionContext private constructor(
    private val activeSpec: DucklakePartitionSpec?,
    private val valuesByFileId: Map<Long, List<DucklakeFilePartitionValue>>,
    private val identityFields: List<IdentityPartitionField>,
    private val hiveFieldsByMappingId: Map<Long, List<HivePartitionField>>,
    private val hasHiveLayout: Boolean,
) {
    /** A table-level fact, independent of whether a given file recorded values. */
    val partitionBearing: Boolean
        get() = activeSpec != null || hasHiveLayout

    /**
     * `columnName -> value` for identity fields of the active spec, in spec order. A file written
     * under a retired spec yields an empty map: stored values are keyed by that spec's
     * `partition_key_index`, and every spec numbers keys from 0.
     */
    fun identityPartitionValues(
        file: DucklakeDataFile,
        budget: DuckLakePlanningBudget,
    ): Map<String, String> {
        val spec = activeSpec ?: return mapOf()
        if (identityFields.isEmpty()) {
            return mapOf()
        }
        val filePartitionId = file.partitionId
        if (filePartitionId != null && filePartitionId != spec.partitionId) {
            return mapOf()
        }
        val values = valuesByFileId[file.dataFileId] ?: return mapOf()
        if (values.isEmpty()) {
            return mapOf()
        }
        // Guard pathological per-file expansion BEFORE indexing partition values or visiting fields.
        budget.checkActive()
        budget.chargeWork(values.size.toLong() + identityFields.size.toLong())
        val byKeyIndex = HashMap<Int, String?>(values.size)
        for (entry in values) {
            byKeyIndex[entry.partitionKeyIndex] = entry.partitionValue
        }
        val out = LinkedHashMap<String, String>(identityFields.size)
        for (field in identityFields) {
            val value = byKeyIndex[field.partitionKeyIndex]
            if (value != null) {
                budget.chargeText(field.columnName)
                budget.chargeText(value)
                out[field.columnName] = value
            }
        }
        return out
    }

    /**
     * Body-absent partition columns of a hive-layout `add_files` file, parsed from the path. The
     * name map keys by the original hive dir key (pre-rename); the emitted key is the current
     * column name.
     *
     * A NULL hive value (`__HIVE_DEFAULT_PARTITION__`, or a key missing from the path) is refused:
     * the BE's `columns_from_path` fill cannot represent SQL NULL — it fills the literal string,
     * and a NULL predicate over such a column crashes the reader.
     */
    fun hivePartitionValues(
        file: DucklakeDataFile,
        absolutePath: String,
        budget: DuckLakePlanningBudget,
    ): Map<String, String> {
        val mappingId = file.mappingId ?: return emptyMap()
        val hiveFields = hiveFieldsByMappingId[mappingId] ?: return emptyMap()
        if (hiveFields.isEmpty()) {
            return emptyMap()
        }
        // Guard pathological per-file expansion BEFORE splitting/parsing the path or allocating maps.
        budget.checkActive()
        budget.chargeWork(1L + countPathSegments(absolutePath) + hiveFields.size.toLong())
        val pathValues = HivePartitionPath.parse(absolutePath)
        val out = LinkedHashMap<String, String>(hiveFields.size)
        for (field in hiveFields) {
            val raw = pathValues[field.pathKeyLower]
            if (raw == null || raw == HivePartitionPath.HIVE_DEFAULT_PARTITION) {
                throw DorisConnectorException(
                    "reading a hive-layout add_files file with a NULL partition value (column " +
                        "'${field.columnName}', file '$absolutePath') is not supported yet by the Doris connector: " +
                        "the BE's columns_from_path fill cannot represent SQL NULL for a path partition " +
                        "(it would return the literal sentinel, and a NULL predicate over it crashes the " +
                        "reader). Rewrite the table so partition values are non-null, or read via DuckDB.",
                )
            }
            val decoded = HivePartitionPath.urlDecode(raw)
            budget.chargeText(field.columnName)
            budget.chargeText(decoded)
            out[field.columnName] = decoded
        }
        return out
    }

    private data class IdentityPartitionField(
        val partitionKeyIndex: Int,
        val columnName: String,
    )

    private data class HivePartitionField(
        val columnName: String,
        val pathKeyLower: String,
    )

    internal data class FileSelection(
        val allActive: List<DucklakeDataFile>,
        val targets: List<DucklakeDataFile>,
    )

    companion object {
        val UNPARTITIONED = DuckLakeScanPartitionContext(null, mapOf(), emptyList(), mapOf(), false)

        fun resolve(
            catalog: DucklakeCatalog,
            readSource: DuckLakePlanningReadSource,
            dlHandle: DuckLakeTableHandle,
            files: FileSelection,
            budget: DuckLakePlanningBudget,
        ): DuckLakeScanPartitionContext {
            if (files.targets.isEmpty()) {
                return UNPARTITIONED
            }
            val specs = DuckLakePlanningReader.readPartitionSpecs(
                readSource,
                dlHandle.tableId,
                dlHandle.snapshotId,
                budget,
            )
            val activeSpec = specs.lastOrNull()

            // `is_partition` name-map entries are the only per-file signal that a file is hive-layout
            // (partition columns in the path) rather than native (partition columns in the body).
            val mappingIds = files.allActive.mapNotNull { it.mappingId }.distinct()
            val partitionNameMaps = DuckLakePlanningReader.readPartitionNameMaps(catalog, mappingIds, budget)
            val hasHiveLayout = partitionNameMaps.values.any { it.isNotEmpty() }
            val hasIdentityField =
                activeSpec?.fields?.any { it.transform == DucklakePartitionTransform.IDENTITY } == true

            if (activeSpec == null && !hasHiveLayout) {
                return UNPARTITIONED
            }

            // Lowercased to match Doris's identifier convention.
            val columnNamesById =
                if (hasIdentityField || hasHiveLayout) {
                    DuckLakePlanningReader.readTableColumns(catalog, dlHandle.tableId, dlHandle.snapshotId, budget)
                        .associate { it.columnId to it.columnName.lowercase(Locale.ROOT) }
                } else {
                    mapOf()
                }
            val identityFields = resolveIdentityFields(activeSpec, hasIdentityField, columnNamesById)
            val hiveFieldsByMappingId = resolveHiveFields(partitionNameMaps, hasHiveLayout, columnNamesById)
            val valuesByFileId = if (hasIdentityField) {
                val activePartitionId = requireNotNull(activeSpec).partitionId
                val identityFileIds = files.targets
                    .filter { it.partitionId == null || it.partitionId == activePartitionId }
                    .map { it.dataFileId }
                DuckLakePlanningReader.drainFilePartitionValuesByFileIds(
                    readSource,
                    dlHandle.tableId,
                    dlHandle.snapshotId,
                    identityFileIds,
                    budget,
                )
            } else {
                mapOf()
            }
            return DuckLakeScanPartitionContext(
                activeSpec = activeSpec,
                valuesByFileId = valuesByFileId,
                identityFields = identityFields,
                hiveFieldsByMappingId = hiveFieldsByMappingId,
                hasHiveLayout = hasHiveLayout,
            )
        }

        private fun resolveIdentityFields(
            activeSpec: DucklakePartitionSpec?,
            hasIdentityField: Boolean,
            columnNamesById: Map<Long, String>,
        ): List<IdentityPartitionField> {
            if (!hasIdentityField || activeSpec == null) {
                return emptyList()
            }
            return activeSpec.fields.mapNotNull { field ->
                if (field.transform == DucklakePartitionTransform.IDENTITY) {
                    columnNamesById[field.columnId]?.let { colName ->
                        IdentityPartitionField(field.partitionKeyIndex, colName)
                    }
                } else {
                    null
                }
            }
        }

        private fun resolveHiveFields(
            partitionNameMaps: Map<Long, Map<Long, String>>,
            hasHiveLayout: Boolean,
            columnNamesById: Map<Long, String>,
        ): Map<Long, List<HivePartitionField>> {
            if (!hasHiveLayout) {
                return emptyMap()
            }
            return partitionNameMaps.mapValues { (_, byColumnId) ->
                byColumnId.mapNotNull { (columnId, pathKey) ->
                    columnNamesById[columnId]?.let { colName ->
                        HivePartitionField(colName, pathKey.lowercase(Locale.ROOT))
                    }
                }
            }
        }

        private fun countPathSegments(path: String): Long {
            var count = 1L
            for (ch in path) {
                if (ch == '/' || ch == '\\') {
                    count += 1L
                }
            }
            return count
        }
    }
}
