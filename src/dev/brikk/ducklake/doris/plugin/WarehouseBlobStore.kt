package dev.brikk.ducklake.doris.plugin

import java.time.Instant

/**
 * FE-side warehouse blob operations for `cleanup_old_files` and `remove_orphan_files`. The connector
 * talks to storage itself: an out-of-tree connector has no usable Doris `FileSystem` handle and the
 * warehouse is object storage, not a local drive. Tests inject a fake.
 */
internal interface WarehouseBlobStore {

    /**
     * Per-object storage failures are reported, not thrown; deleting a missing object counts as
     * success. Thread interruption or cancellation must propagate and never be swallowed.
     */
    fun delete(uris: Collection<String>): BlobDeleteResult

    /** Recursive; must not return objects outside [prefixUri]'s directory (`.../t` must not match `.../t2/`). */
    fun list(prefixUri: String): List<BlobEntry>

    /**
     * Streams listed objects under [prefixUri] one by one without buffering the full listing.
     * [onRawEntry] runs for every raw storage entry (including directory markers and empty
     * truncated pages) before filtering, so traversal/byte budgets and cancellation abort before
     * any deletion.
     */
    fun visit(
        prefixUri: String,
        onRawEntry: (rawUri: String) -> Unit = {},
        onEntry: (BlobEntry) -> Unit,
    ) {
        for (entry in list(prefixUri)) {
            onRawEntry(entry.uri)
            onEntry(entry)
        }
    }
}

internal data class BlobDeleteResult(
    val deleted: Set<String>,
    val failed: Map<String, String>,
)

internal data class BlobEntry(
    val uri: String,
    val lastModified: Instant,
)
