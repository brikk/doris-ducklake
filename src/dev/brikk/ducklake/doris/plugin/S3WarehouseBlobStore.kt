package dev.brikk.ducklake.doris.plugin

import java.io.InterruptedIOException
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException

import io.minio.ListObjectsArgs
import io.minio.MinioAsyncClient
import io.minio.MinioClient
import io.minio.RemoveObjectArgs

import org.apache.doris.connector.spi.DorisConnectorException

/**
 * [WarehouseBlobStore] over the MinIO client (S3 API: MinIO, AWS, OSS, COS, …), built from the same
 * `s3.*` properties the BE reader uses. A non-S3 URI is a per-object failure rather than an abort, so
 * one stray path can't stop a cleanup. The SDK rewrites repeated-slash and dot-segment keys, so those
 * are refused rather than risk deleting a different object.
 *
 * Production instances built via [fromProperties] page `ListObjectsV2` explicitly so multi-page
 * listings (1000+ objects) detect missing or stalled continuation tokens, charge every raw entry
 * and directory marker before filtering, and never swallow thread interruption or cancellation.
 */
internal class S3WarehouseBlobStore private constructor(
    private val deleter: (bucket: String, key: String) -> Unit,
    private val pageLister: S3PageLister?,
    private val fallbackClient: MinioClient?,
    private val maxKeys: Int = DEFAULT_MAX_KEYS,
) : WarehouseBlobStore {

    constructor(client: MinioClient) : this(
        deleter = { bucket, key ->
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(key).build())
        },
        pageLister = null,
        fallbackClient = client,
    )

    @Suppress("TooGenericExceptionCaught")
    override fun delete(uris: Collection<String>): BlobDeleteResult {
        checkNotInterrupted("S3 delete")
        val deleted = LinkedHashSet<String>()
        val failed = LinkedHashMap<String, String>()
        for (uri in uris) {
            checkNotInterrupted("S3 delete")
            try {
                val (bucket, key) = parseS3Uri(uri)
                require(!key.contains("//") && key.split('/').none { it == "." || it == ".." }) {
                    "S3 client cannot delete this key without rewriting its path; refusing"
                }
                deleter(bucket, key)
                deleted.add(uri)
            } catch (e: IllegalArgumentException) {
                failed[uri] = e.message ?: "invalid S3 URI"
            } catch (e: Exception) {
                rethrowIfCancelled(e, "S3 delete")
                // removeObject declares nine unrelated checked exceptions; each is a per-object failure
                // and the file keeps its schedule row for a later retry.
                failed[uri] = e.message ?: e.javaClass.simpleName
            }
        }
        return BlobDeleteResult(deleted, failed)
    }

    override fun visit(
        prefixUri: String,
        onRawEntry: (rawUri: String) -> Unit,
        onEntry: (BlobEntry) -> Unit,
    ) {
        if (pageLister != null) {
            visitPages(pageLister, prefixUri, onRawEntry, onEntry)
        } else {
            visitFallbackClient(requireNotNull(fallbackClient), prefixUri, onRawEntry, onEntry)
        }
    }

    override fun list(prefixUri: String): List<BlobEntry> {
        val entries = ArrayList<BlobEntry>()
        visit(prefixUri, onEntry = entries::add)
        return entries
    }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private fun visitPages(
        lister: S3PageLister,
        prefixUri: String,
        onRawEntry: (rawUri: String) -> Unit,
        onEntry: (BlobEntry) -> Unit,
    ) {
        checkNotInterrupted("S3 listing")
        val (bucket, keyPrefix) = parseS3Uri(dirUri(prefixUri))
        var continuationToken: String? = null
        val seenTokens = HashSet<String>()
        var hasMore = true
        while (hasMore) {
            checkNotInterrupted("S3 listing")
            val page = try {
                lister.listPage(bucket, keyPrefix, continuationToken, maxKeys)
            } catch (e: Exception) {
                rethrowIfCancelled(e, "S3 listing")
                throw DorisConnectorException("failed to list warehouse objects under $prefixUri: ${e.message}", e)
            }
            if (page.entries.isEmpty() && page.isTruncated) {
                // Charge empty truncated pages before checking token progression so an infinite
                // stream of empty pages with distinct tokens still hits traversal budgets.
                onRawEntry("s3://$bucket/$keyPrefix")
            }
            for (raw in page.entries) {
                checkNotInterrupted("S3 listing")
                emitRawEntry(bucket, keyPrefix, prefixUri, raw, onRawEntry, onEntry)
            }
            if (!page.isTruncated) {
                hasMore = false
            } else {
                val nextToken = page.nextContinuationToken
                if (nextToken.isNullOrBlank()) {
                    throw DorisConnectorException(
                        "failed to list warehouse objects under $prefixUri: truncated page missing continuation token",
                    )
                }
                if (!seenTokens.add(nextToken)) {
                    throw DorisConnectorException(
                        "failed to list warehouse objects under $prefixUri: stalled continuation token",
                    )
                }
                continuationToken = nextToken
            }
        }
    }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private fun visitFallbackClient(
        client: MinioClient,
        prefixUri: String,
        onRawEntry: (rawUri: String) -> Unit,
        onEntry: (BlobEntry) -> Unit,
    ) {
        checkNotInterrupted("S3 listing")
        val (bucket, keyPrefix) = parseS3Uri(dirUri(prefixUri))
        val results = try {
            client.listObjects(
                ListObjectsArgs.builder()
                    .bucket(bucket)
                    .prefix(keyPrefix)
                    .recursive(true)
                    .maxKeys(maxKeys)
                    .build(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            rethrowIfCancelled(e, "S3 listing")
            throw DorisConnectorException("failed to list warehouse objects under $prefixUri: ${e.message}", e)
        }
        for (result in results) {
            checkNotInterrupted("S3 listing")
            val item = try {
                result.get()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rethrowIfCancelled(e, "S3 listing")
                throw DorisConnectorException("failed to read a listed object under $prefixUri: ${e.message}", e)
            }
            emitRawEntry(
                bucket = bucket,
                keyPrefix = keyPrefix,
                prefixUri = prefixUri,
                raw = S3RawEntry(
                    objectName = item.objectName(),
                    isDir = item.isDir,
                    isDeleteMarker = item.isDeleteMarker,
                    lastModified = item.lastModified()?.toInstant(),
                ),
                onRawEntry = onRawEntry,
                onEntry = onEntry,
            )
        }
    }

    @Suppress("ThrowsCount")
    private fun emitRawEntry(
        bucket: String,
        keyPrefix: String,
        prefixUri: String,
        raw: S3RawEntry,
        onRawEntry: (rawUri: String) -> Unit,
        onEntry: (BlobEntry) -> Unit,
    ) {
        if (raw.objectName.isBlank()) {
            throw DorisConnectorException("listed object under $prefixUri has a blank key; refusing ambiguous entry")
        }
        val rawUri = "s3://$bucket/${raw.objectName}"
        // Charge raw entries and directory markers BEFORE filtering so directory floods cannot bypass budgets.
        onRawEntry(rawUri)
        if (!raw.objectName.startsWith(keyPrefix)) {
            throw DorisConnectorException(
                "listed object '${raw.objectName}' is outside requested prefix '$keyPrefix'; refusing ambiguous listing",
            )
        }
        if (raw.isDeleteMarker) {
            throw DorisConnectorException(
                "listed object '${raw.objectName}' is an unexpected delete marker under $prefixUri",
            )
        }
        if (raw.isDir) {
            return
        }
        val modified = raw.lastModified
            ?: throw DorisConnectorException(
                "listed object '${raw.objectName}' has no last-modified time; refusing to " +
                    "age-gate orphan deletion without it",
            )
        onEntry(BlobEntry(rawUri, modified))
    }

    internal fun interface S3PageLister {
        fun listPage(bucket: String, prefix: String, continuationToken: String?, maxKeys: Int): S3ListPage
    }

    internal data class S3RawEntry(
        val objectName: String,
        val isDir: Boolean,
        val isDeleteMarker: Boolean = false,
        val lastModified: Instant?,
    )

    internal data class S3ListPage(
        val entries: List<S3RawEntry>,
        val isTruncated: Boolean,
        val nextContinuationToken: String?,
    )

    private class PagedMinioAsyncClient(delegate: MinioAsyncClient) : MinioAsyncClient(delegate) {
        fun listPage(bucket: String, prefix: String, continuationToken: String?, maxKeys: Int): S3ListPage {
            val response = try {
                listObjectsV2Async(
                    bucket,
                    null,
                    "",
                    "url",
                    null,
                    maxKeys,
                    prefix,
                    continuationToken,
                    false,
                    false,
                    null,
                    null,
                ).get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
            val result = response.result()
            val encodingType = result.encodingType()
            val entries = ArrayList<S3RawEntry>(result.contents().size + result.commonPrefixes().size)
            for (item in result.contents()) {
                item.setEncodingType(encodingType)
                entries.add(
                    S3RawEntry(
                        objectName = item.objectName(),
                        isDir = item.isDir,
                        isDeleteMarker = item.isDeleteMarker,
                        lastModified = item.lastModified()?.toInstant(),
                    ),
                )
            }
            for (commonPrefix in result.commonPrefixes()) {
                val dirItem = commonPrefix.toItem()
                dirItem.setEncodingType(encodingType)
                entries.add(
                    S3RawEntry(
                        objectName = dirItem.objectName(),
                        isDir = true,
                        isDeleteMarker = false,
                        lastModified = null,
                    ),
                )
            }
            return S3ListPage(
                entries = entries,
                isTruncated = result.isTruncated(),
                nextContinuationToken = result.nextContinuationToken(),
            )
        }

        fun remove(bucket: String, key: String) {
            try {
                removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(key).build()).get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
    }

    internal companion object {
        private val S3_SCHEMES = setOf("s3", "s3a", "s3n")
        internal const val DEFAULT_MAX_KEYS: Int = 1000

        fun fromProperties(properties: Map<String, String>, maxKeys: Int = DEFAULT_MAX_KEYS): S3WarehouseBlobStore {
            val builder = MinioAsyncClient.builder()
                .endpoint(requireProp(properties, "s3.endpoint"))
                .credentials(requireProp(properties, "s3.access_key"), requireProp(properties, "s3.secret_key"))
            properties["s3.region"]?.takeIf { it.isNotBlank() }?.let { builder.region(it) }
            val asyncClient = PagedMinioAsyncClient(builder.build())
            return S3WarehouseBlobStore(
                deleter = asyncClient::remove,
                pageLister = asyncClient::listPage,
                fallbackClient = null,
                maxKeys = maxKeys,
            )
        }

        internal fun forTesting(
            pageLister: S3PageLister,
            deleter: (bucket: String, key: String) -> Unit = { _, _ -> },
            maxKeys: Int = DEFAULT_MAX_KEYS,
        ): S3WarehouseBlobStore = S3WarehouseBlobStore(
            deleter = deleter,
            pageLister = pageLister,
            fallbackClient = null,
            maxKeys = maxKeys,
        )

        private fun checkNotInterrupted(operation: String) {
            if (Thread.currentThread().isInterrupted()) {
                throw CancellationException("$operation cancelled: thread interrupted")
            }
        }

        private fun rethrowIfCancelled(error: Throwable, operation: String) {
            val cancellation = findCancellation(error, operation)
            if (cancellation != null) {
                throw cancellation
            }
        }

        private fun findCancellation(error: Throwable, operation: String): CancellationException? {
            var current: Throwable? = error
            while (current != null) {
                when (current) {
                    is CancellationException -> return current
                    is InterruptedException, is InterruptedIOException -> {
                        Thread.currentThread().interrupt()
                        return cancelled("$operation interrupted", error)
                    }
                }
                current = current.cause
            }
            return if (Thread.currentThread().isInterrupted()) {
                cancelled("$operation interrupted", error)
            } else {
                null
            }
        }

        private fun cancelled(message: String, cause: Throwable): CancellationException =
            CancellationException(message).apply { initCause(cause) }

        private fun requireProp(properties: Map<String, String>, key: String): String =
            properties[key]?.takeIf { it.isNotBlank() }
                ?: throw DorisConnectorException("cleanup_old_files needs '$key' set on the catalog")

        /** Directory semantics for the prefix: `s3://b/data/t/` must not also match `s3://b/data/t2/`. */
        internal fun dirUri(uri: String): String = if (uri.endsWith('/')) uri else "$uri/"

        /**
         * Comparison identity across the accepted S3 scheme aliases. Only the scheme is normalized:
         * case, percent sequences, repeated slashes and dot segments are part of the object's identity.
         */
        internal fun objectIdentity(uri: String): String {
            val separator = uri.indexOf("://")
            return if (separator > 0 && uri.substring(0, separator).lowercase() in S3_SCHEMES) {
                "s3" + uri.substring(separator)
            } else {
                uri
            }
        }

        /** `(bucket, key)` without decoding or rewriting the key; throws [IllegalArgumentException] otherwise. */
        internal fun parseS3Uri(uri: String): Pair<String, String> {
            val schemeSep = uri.indexOf("://")
            require(schemeSep > 0) { "not an absolute URI: $uri" }
            val scheme = uri.substring(0, schemeSep).lowercase()
            require(scheme in S3_SCHEMES) { "unsupported scheme '$scheme' (S3 only): $uri" }
            val rest = uri.substring(schemeSep + 3)
            val slash = rest.indexOf('/')
            require(slash > 0) { "missing bucket or key: $uri" }
            val bucket = rest.substring(0, slash)
            val key = rest.substring(slash + 1)
            require(bucket.isNotEmpty()) { "empty bucket: $uri" }
            require(key.isNotEmpty()) { "empty object key: $uri" }
            return bucket to key
        }
    }
}
