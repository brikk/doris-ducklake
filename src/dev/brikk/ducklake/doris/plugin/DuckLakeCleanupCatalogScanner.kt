package dev.brikk.ducklake.doris.plugin

import java.time.Instant

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeCleanupLimits
import dev.brikk.ducklake.catalog.DucklakeFileKind
import dev.brikk.ducklake.catalog.DucklakeScheduledFileEntry
import dev.brikk.ducklake.catalog.DucklakeScheduledFileReference
import dev.brikk.ducklake.catalog.DucklakeTableFilePathRef

import org.apache.doris.connector.spi.DorisConnectorException

/**
 * Bounded catalog ownership, scope, and queue traversal shared by `cleanup_old_files` and
 * `remove_orphan_files`. Callers invoke these helpers inside a pinned [DucklakeCatalog.readSession]
 * so root path, scope resolution, retained DATA/DELETE references, and scheduled queue pages
 * observe one snapshot.
 *
 * Retained references resolve in table namespaces (`root -> schema -> table -> file`); scheduled
 * queue rows resolve in the global catalog root namespace (`root -> file`).
 */
internal class DuckLakeCleanupCatalogScanner(
    private val catalog: DucklakeCatalog,
    private val fallbackWarehouseRoot: String?,
    private val budget: DuckLakeCleanupBudget,
    private val checkCancelled: (String) -> Unit,
) {
    fun readRootDataPath(operation: String, tracker: CleanupBudgetTracker): String? {
        val fromCatalog = catalog.getCleanupDataPath()
        val resolved = if (fromCatalog != null) {
            if (fromCatalog.isBlank()) {
                throw DorisConnectorException("$operation: catalog data_path metadata is blank")
            }
            fromCatalog
        } else {
            fallbackWarehouseRoot?.takeIf { it.isNotBlank() }
        }
        if (resolved != null) {
            validatePathLength(resolved, "catalog root data_path", operation)
            tracker.recordBytes("catalog root path", resolved)
        }
        return resolved
    }

    @Suppress("ThrowsCount")
    fun collectEligibleScheduledPages(
        cutoff: Instant,
        rootDataPath: String?,
        tracker: CleanupBudgetTracker,
        operation: String,
    ): List<Pair<DucklakeScheduledFileEntry, String>> {
        var after: DucklakeScheduledFileEntry? = null
        val pageSize = budget.sqlPageSize
        val resolved = ArrayList<Pair<DucklakeScheduledFileEntry, String>>()
        var hasMore = true
        while (hasMore) {
            checkCancelled(operation)
            val page = catalog.listScheduledFilePage(cutoff, after, pageSize)
            if (page.size > pageSize) {
                throw DorisConnectorException(
                    "$operation: catalog returned ${page.size} eligible scheduled files, " +
                        "exceeding SQL page limit $pageSize",
                )
            }
            if (page.isEmpty()) {
                hasMore = false
            } else {
                if (after != null && page.any { it == after }) {
                    throw DorisConnectorException(
                        "$operation: scheduled eligible file cursor did not advance past $after",
                    )
                }
                for (entry in page) {
                    if (entry.dataFileId < 0L) {
                        throw DorisConnectorException(
                            "$operation: invalid negative data_file_id ${entry.dataFileId} in scheduled queue",
                        )
                    }
                    val uri = resolveGlobalNamespacePath(entry.path, entry.pathIsRelative, rootDataPath, operation)
                    tracker.recordEntry("scheduled eligible pages", entry.path, uri)
                    resolved.add(entry to uri)
                }
                after = page.last()
                hasMore = page.size >= pageSize
            }
        }
        return resolved
    }

    @Suppress("ThrowsCount")
    fun collectRetainedReferences(
        kind: DucklakeFileKind,
        rootDataPath: String?,
        tracker: CleanupBudgetTracker,
        operation: String,
        onReference: (fileId: Long, resolvedUri: String) -> Unit,
    ) {
        var afterFileId: Long? = null
        val pageSize = budget.sqlPageSize
        var hasMore = true
        while (hasMore) {
            checkCancelled(operation)
            val page = catalog.listRetainedFileReferencePage(kind, afterFileId, pageSize)
            if (page.size > pageSize) {
                throw DorisConnectorException(
                    "$operation: catalog returned ${page.size} retained $kind references, " +
                        "exceeding SQL page limit $pageSize",
                )
            }
            if (page.isEmpty()) {
                hasMore = false
            } else {
                var previousId = afterFileId
                for (ref in page) {
                    if (ref.fileId < 0L) {
                        throw DorisConnectorException(
                            "$operation: invalid negative retained $kind file id ${ref.fileId}",
                        )
                    }
                    if (previousId != null && ref.fileId <= previousId) {
                        throw DorisConnectorException(
                            "$operation: retained $kind reference cursor did not advance " +
                                "(previous=$previousId, current=${ref.fileId})",
                        )
                    }
                    previousId = ref.fileId
                    val pathRef = ref.pathRef
                    val resolved = resolveTableNamespacePath(pathRef, rootDataPath, operation)
                    tracker.recordEntry(
                        "retained $kind references",
                        pathRef.schemaPath,
                        pathRef.tablePath,
                        pathRef.path,
                        resolved,
                    )
                    onReference(ref.fileId, resolved)
                }
                afterFileId = page.last().fileId
                hasMore = page.size >= pageSize
            }
        }
    }

    @Suppress("ThrowsCount")
    fun collectProtectedScheduledReferences(
        cutoff: Instant,
        rootDataPath: String?,
        protectedPaths: KnownPathIndex,
        tracker: CleanupBudgetTracker,
        operation: String,
    ) {
        var after: DucklakeScheduledFileReference? = null
        val pageSize = budget.sqlPageSize
        var hasMore = true
        while (hasMore) {
            checkCancelled(operation)
            val page = catalog.listProtectedScheduledFileReferencePage(cutoff, after, pageSize)
            if (page.size > pageSize) {
                throw DorisConnectorException(
                    "$operation: catalog returned ${page.size} protected scheduled file references, " +
                        "exceeding SQL page limit $pageSize",
                )
            }
            if (page.isEmpty()) {
                hasMore = false
            } else {
                if (after != null && page.any { it == after }) {
                    throw DorisConnectorException(
                        "$operation: protected scheduled file reference cursor did not advance past $after",
                    )
                }
                for (ref in page) {
                    if (ref.dataFileId < 0L) {
                        throw DorisConnectorException(
                            "$operation: invalid negative protected scheduled file id ${ref.dataFileId}",
                        )
                    }
                    val resolved = resolveGlobalNamespacePath(
                        ref.path,
                        ref.pathIsRelative,
                        rootDataPath,
                        operation,
                    )
                    tracker.recordEntry("protected scheduled references", ref.path, resolved)
                    protectedPaths.add(resolved)
                }
                after = page.last()
                hasMore = page.size >= pageSize
            }
        }
    }

    @Suppress("ThrowsCount")
    fun collectScheduledReferences(
        rootDataPath: String?,
        known: KnownPathIndex,
        tracker: CleanupBudgetTracker,
        operation: String,
    ) {
        var after: DucklakeScheduledFileReference? = null
        val pageSize = budget.sqlPageSize
        var hasMore = true
        while (hasMore) {
            checkCancelled(operation)
            val page = catalog.listScheduledFileReferencePage(after, pageSize)
            if (page.size > pageSize) {
                throw DorisConnectorException(
                    "$operation: catalog returned ${page.size} scheduled file references, " +
                        "exceeding SQL page limit $pageSize",
                )
            }
            if (page.isEmpty()) {
                hasMore = false
            } else {
                if (after != null && page.any { it == after }) {
                    throw DorisConnectorException(
                        "$operation: scheduled file reference cursor did not advance past $after",
                    )
                }
                for (ref in page) {
                    if (ref.dataFileId < 0L) {
                        throw DorisConnectorException(
                            "$operation: invalid negative scheduled file id ${ref.dataFileId}",
                        )
                    }
                    val resolved = resolveGlobalNamespacePath(
                        ref.path,
                        ref.pathIsRelative,
                        rootDataPath,
                        operation,
                    )
                    tracker.recordEntry("scheduled file references", ref.path, resolved)
                    known.add(resolved)
                }
                after = page.last()
                hasMore = page.size >= pageSize
            }
        }
    }

    @Suppress("ThrowsCount")
    fun resolveOrphanScanRoot(
        scope: OrphanScope,
        handle: DuckLakeTableHandle,
        rootDataPath: String?,
        tracker: CleanupBudgetTracker,
        operation: String,
    ): String {
        val scanRoot = when (scope) {
            OrphanScope.TABLE -> {
                val schema = catalog.getSchema(handle.database, handle.snapshotId)
                    ?: throw DorisConnectorException("schema not found: ${handle.database}")
                if (schema.schemaId != handle.schemaId) {
                    throw DorisConnectorException(
                        "$operation: schema '${handle.database}' id mismatch " +
                            "(handle=${handle.schemaId}, catalog=${schema.schemaId})",
                    )
                }
                val tbl = catalog.getTable(handle.database, handle.table, handle.snapshotId)
                    ?: throw DorisConnectorException("table not found: ${handle.database}.${handle.table}")
                if (tbl.tableId != handle.tableId || tbl.schemaId != handle.schemaId) {
                    throw DorisConnectorException(
                        "$operation: table '${handle.database}.${handle.table}' identity mismatch " +
                            "(handle=${handle.schemaId}/${handle.tableId}, catalog=${tbl.schemaId}/${tbl.tableId})",
                    )
                }
                validateScopeSegment(schema.path, schema.pathIsRelative, "schema path", operation)
                validateScopeSegment(tbl.path, tbl.pathIsRelative, "table path", operation)
                val schemaPath = resolveScopedSchemaPath(schema.path, schema.pathIsRelative, rootDataPath, operation)
                val tablePath = DuckLakePathResolver.resolveScopedPath(tbl.path, tbl.pathIsRelative, schemaPath)
                tracker.recordEntry("orphan scope resolution", schema.path, tbl.path, schemaPath, tablePath)
                tablePath
            }
            OrphanScope.SCHEMA -> {
                val schema = catalog.getSchema(handle.database, handle.snapshotId)
                    ?: throw DorisConnectorException("schema not found: ${handle.database}")
                if (schema.schemaId != handle.schemaId) {
                    throw DorisConnectorException(
                        "$operation: schema '${handle.database}' id mismatch " +
                            "(handle=${handle.schemaId}, catalog=${schema.schemaId})",
                    )
                }
                validateScopeSegment(schema.path, schema.pathIsRelative, "schema path", operation)
                val schemaPath = resolveScopedSchemaPath(schema.path, schema.pathIsRelative, rootDataPath, operation)
                tracker.recordEntry("orphan scope resolution", schema.path, schemaPath)
                schemaPath
            }
            OrphanScope.CATALOG -> {
                val root = rootDataPath
                    ?: throw DorisConnectorException(
                        "$operation: catalog scope requires a warehouse root ('storage.warehouse')",
                    )
                tracker.recordEntry("orphan scope resolution", root)
                root
            }
        }
        validateScanRootContainment(scanRoot, rootDataPath, operation)
        return scanRoot
    }

    private fun validateScanRootContainment(scanRoot: String, rootDataPath: String?, operation: String) {
        validatePathLength(scanRoot, "resolved scan root", operation)
        if (rootDataPath != null && !isWithinRoot(scanRoot, rootDataPath)) {
            throw DorisConnectorException(
                "$operation: resolved scan root '$scanRoot' is outside catalog root '$rootDataPath'",
            )
        }
    }

    private fun validateScopeSegment(path: String?, isRelative: Boolean?, label: String, operation: String) {
        if (path == null) return
        validatePathLength(path, label, operation)
        if (isRelative == true && path.split('/').any { it == "." || it == ".." }) {
            throw DorisConnectorException(
                "$operation: relative $label '$path' contains dot-segment traversal; refusing ambiguous scope",
            )
        }
    }

    private fun validatePathLength(path: String, label: String, operation: String) {
        if (path.codePointCount(0, path.length) > DucklakeCleanupLimits.MAX_PATH_LENGTH) {
            throw DorisConnectorException(
                "$operation: $label exceeds ${DucklakeCleanupLimits.MAX_PATH_LENGTH} characters",
            )
        }
    }

    private fun isWithinRoot(candidate: String, root: String): Boolean {
        val candidateDir = S3WarehouseBlobStore.dirUri(S3WarehouseBlobStore.objectIdentity(candidate))
        val rootDir = S3WarehouseBlobStore.dirUri(S3WarehouseBlobStore.objectIdentity(root))
        return candidateDir.startsWith(rootDir)
    }

    private fun resolveScopedSchemaPath(
        schemaPath: String?,
        schemaPathIsRelative: Boolean?,
        rootDataPath: String?,
        operation: String,
    ): String {
        if (!schemaPath.isNullOrBlank() && schemaPathIsRelative != true) {
            return schemaPath
        }
        val root = rootDataPath
            ?: throw DorisConnectorException(
                "$operation: relative retained path requires a warehouse root ('storage.warehouse')",
            )
        return DuckLakePathResolver.resolveScopedPath(schemaPath, schemaPathIsRelative, root)
    }

    private fun resolveTableNamespacePath(
        ref: DucklakeTableFilePathRef,
        rootDataPath: String?,
        operation: String,
    ): String {
        if (ref.path.isBlank()) {
            throw DorisConnectorException("$operation: blank retained file path in catalog metadata")
        }
        if (!ref.pathIsRelative) {
            return ref.path
        }
        val tableDataPath = resolveScopedTablePath(ref, rootDataPath, operation)
        return if (tableDataPath.endsWith("/")) tableDataPath + ref.path else "$tableDataPath/${ref.path}"
    }

    private fun resolveScopedTablePath(
        ref: DucklakeTableFilePathRef,
        rootDataPath: String?,
        operation: String,
    ): String {
        val tablePath = ref.tablePath
        if (!tablePath.isNullOrBlank() && ref.tablePathIsRelative != true) {
            return tablePath
        }
        val schemaDataPath = resolveScopedSchemaPath(ref.schemaPath, ref.schemaPathIsRelative, rootDataPath, operation)
        return DuckLakePathResolver.resolveScopedPath(tablePath, ref.tablePathIsRelative, schemaDataPath)
    }

    private fun resolveGlobalNamespacePath(
        path: String,
        isRelative: Boolean,
        rootDataPath: String?,
        operation: String,
    ): String {
        if (path.isBlank()) {
            throw DorisConnectorException("$operation: blank scheduled file path in catalog metadata")
        }
        if (!isRelative) {
            return path
        }
        val root = rootDataPath
            ?: throw DorisConnectorException(
                "$operation: relative scheduled path '$path' but no warehouse root " +
                    "('storage.warehouse') is configured to resolve it against",
            )
        return if (root.endsWith("/")) root + path else "$root/$path"
    }

    internal enum class OrphanScope { TABLE, SCHEMA, CATALOG }
}
