package dev.brikk.ducklake.doris.plugin

import java.time.Instant

/**
 * The orphan selection for `remove_orphan_files`, kept pure so it can be tested exhaustively.
 *
 * A listed object is an orphan only if all hold: its basename is `ducklake-*` with a managed
 * extension (the gate that keeps a user's own `data.parquet` or `_SUCCESS` safe), none of its
 * actual path ancestor directories end with `.lance` (checked on the object path, never the S3
 * bucket name), it is not a known referenced path, it is not inside a known dataset directory, and
 * it is older than the cutoff. When in doubt a file is kept.
 *
 * Managed extensions are `.parquet`, `.puffin` (deletion vectors) and `.db` (DuckDB-format data);
 * the Trino plugin's `.vortex` and `.lance` are not present in a Doris deployment.
 */
internal object OrphanFiles {

    private const val DUCKLAKE_FILE_PREFIX = "ducklake-"
    private const val LANCE_DIR_SUFFIX = ".lance"

    private val MANAGED_FILE_EXTENSIONS = listOf(".parquet", ".puffin", ".db")

    /** Known and listed URIs are compared by scheme-independent identity; the original listed URI is returned. */
    fun find(listed: List<BlobEntry>, knownPaths: Set<String>, cutoff: Instant): List<String> {
        val known = KnownPathIndex()
        for (path in knownPaths) {
            known.add(path)
        }
        return listed
            .filter { entry -> isOrphan(entry, known, cutoff) }
            .map { it.uri }
    }

    fun isOrphan(entry: BlobEntry, known: KnownPathIndex, cutoff: Instant): Boolean =
        isDucklakeManagedResidue(entry.uri) &&
            !known.contains(entry.uri) &&
            entry.lastModified.isBefore(cutoff)

    fun isDucklakeManagedResidue(uri: String): Boolean {
        val pathOnly = objectPath(uri)
        val segments = pathOnly.split('/')
        if (segments.dropLast(1).any { it.endsWith(LANCE_DIR_SUFFIX, ignoreCase = true) }) {
            return false
        }
        val basename = segments.last()
        return basename.startsWith(DUCKLAKE_FILE_PREFIX) &&
            MANAGED_FILE_EXTENSIONS.any { basename.endsWith(it, ignoreCase = true) }
    }

    /** Extracts the path portion after `scheme://authority/` so S3 bucket names are never treated as path segments. */
    internal fun objectPath(uri: String): String {
        val schemeSep = uri.indexOf("://")
        if (schemeSep < 0) {
            return uri
        }
        val afterScheme = uri.substring(schemeSep + 3)
        val pathStart = afterScheme.indexOf('/')
        return if (pathStart < 0) "" else afterScheme.substring(pathStart + 1)
    }
}

/**
 * Scheme-independent ownership index supporting exact matches and directory-prefix protection in
 * O(path depth) without decoding or normalizing raw object keys.
 */
internal class KnownPathIndex {
    private val identities = HashSet<String>()
    private val dirPrefixes = HashSet<String>()

    fun add(uri: String) {
        val identity = S3WarehouseBlobStore.objectIdentity(uri)
        identities.add(identity)
        dirPrefixes.add(S3WarehouseBlobStore.dirUri(identity))
    }

    fun contains(uri: String): Boolean {
        val identity = S3WarehouseBlobStore.objectIdentity(uri)
        if (identity in identities) {
            return true
        }
        var slash = identity.indexOf('/')
        while (slash >= 0) {
            if (identity.substring(0, slash + 1) in dirPrefixes) {
                return true
            }
            slash = identity.indexOf('/', slash + 1)
        }
        return false
    }
}

/**
 * Retained DATA/DELETE ownership index distinguishing exact `(fileId, objectIdentity)` ownership
 * (for cancelling obsolete schedule tuples) from general path or directory-prefix overlap
 * (which defers deletion without removing the schedule tuple).
 */
internal class RetainedOwnershipIndex {
    private val exactOwned = HashSet<Pair<Long, String>>()
    private val paths = KnownPathIndex()

    fun add(fileId: Long, uri: String) {
        val identity = S3WarehouseBlobStore.objectIdentity(uri)
        exactOwned.add(fileId to identity)
        paths.add(uri)
    }

    fun isExactOwner(dataFileId: Long, uri: String): Boolean =
        (dataFileId to S3WarehouseBlobStore.objectIdentity(uri)) in exactOwned

    fun containsPath(uri: String): Boolean = paths.contains(uri)
}
