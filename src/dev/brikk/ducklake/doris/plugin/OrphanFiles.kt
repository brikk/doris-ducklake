package dev.brikk.ducklake.doris.plugin

import java.time.Instant

/**
 * The orphan selection for `remove_orphan_files`, kept pure so it can be tested exhaustively.
 *
 * A listed object is an orphan only if all hold: its basename is `ducklake-*` with a managed
 * extension (the gate that keeps a user's own `data.parquet` or `_SUCCESS` safe), it is not a known
 * referenced path, it is not inside a known dataset directory, and it is older than the cutoff.
 * When in doubt a file is kept.
 *
 * Managed extensions are `.parquet`, `.puffin` (deletion vectors) and `.db` (DuckDB-format data);
 * the Trino plugin's `.vortex` and `.lance` are not present in a Doris deployment.
 */
internal object OrphanFiles {

    private const val DUCKLAKE_FILE_PREFIX = "ducklake-"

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
        val basename = uri.substringAfterLast('/')
        return basename.startsWith(DUCKLAKE_FILE_PREFIX) &&
            MANAGED_FILE_EXTENSIONS.any { basename.endsWith(it, ignoreCase = true) }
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
