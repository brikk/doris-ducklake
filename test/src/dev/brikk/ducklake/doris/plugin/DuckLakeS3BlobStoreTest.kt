package dev.brikk.ducklake.doris.plugin

import java.io.InterruptedIOException
import java.time.Instant
import java.util.concurrent.CancellationException

import org.apache.doris.connector.spi.DorisConnectorException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * Covers explicit S3 `ListObjectsV2` pagination (1000+ objects), stalled/missing continuation
 * tokens, raw/directory entry charging before filtering, ambiguous object gates, thread
 * interruption propagation, and [DuckLakeCleanupBudget] validation.
 */
internal class DuckLakeS3BlobStoreTest {

    private val old: Instant = Instant.parse("2025-01-01T00:00:00Z")

    @Test
    fun listsAcrossMultiplePagesPastOneThousandObjects() {
        val total = 2_050
        val pageSize = 1_000
        val tokensSeen = mutableListOf<String?>()
        val store = S3WarehouseBlobStore.forTesting(
            pageLister = { _, prefix, token, maxKeys ->
                assertThat(maxKeys).isEqualTo(pageSize)
                tokensSeen.add(token)
                val offset = token?.toInt() ?: 0
                val end = minOf(offset + maxKeys, total)
                val entries = (offset until end).map { index ->
                    S3WarehouseBlobStore.S3RawEntry(
                        objectName = "${prefix}ducklake-%05d.parquet".format(index),
                        isDir = false,
                        lastModified = old,
                    )
                }
                S3WarehouseBlobStore.S3ListPage(
                    entries = entries,
                    isTruncated = end < total,
                    nextContinuationToken = if (end < total) end.toString() else null,
                )
            },
            maxKeys = pageSize,
        )

        val rawCount = mutableListOf<String>()
        val entries = mutableListOf<BlobEntry>()
        store.visit("s3://bucket/lake", onRawEntry = rawCount::add, onEntry = entries::add)

        assertThat(tokensSeen).containsExactly(null, "1000", "2000")
        assertThat(rawCount).hasSize(total)
        assertThat(entries).hasSize(total)
        assertThat(entries.first().uri).isEqualTo("s3://bucket/lake/ducklake-00000.parquet")
        assertThat(entries.last().uri).isEqualTo("s3://bucket/lake/ducklake-02049.parquet")
    }

    @Test
    fun failsClosedOnStalledOrMissingContinuationToken() {
        val stalled = S3WarehouseBlobStore.forTesting(
            pageLister = { _, prefix, _, _ ->
                S3WarehouseBlobStore.S3ListPage(
                    entries = listOf(S3WarehouseBlobStore.S3RawEntry("${prefix}ducklake-1.parquet", isDir = false, lastModified = old)),
                    isTruncated = true,
                    nextContinuationToken = "same-token",
                )
            },
        )
        assertThatThrownBy { stalled.visit("s3://bucket/lake") {} }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("stalled continuation token")

        val missingToken = S3WarehouseBlobStore.forTesting(
            pageLister = { _, prefix, _, _ ->
                S3WarehouseBlobStore.S3ListPage(
                    entries = listOf(S3WarehouseBlobStore.S3RawEntry("${prefix}ducklake-1.parquet", isDir = false, lastModified = old)),
                    isTruncated = true,
                    nextContinuationToken = "",
                )
            },
        )
        assertThatThrownBy { missingToken.visit("s3://bucket/lake") {} }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("missing continuation token")
    }

    @Test
    fun chargesDirectoryMarkersAndEmptyTruncatedPagesBeforeFiltering() {
        val dirFlood = S3WarehouseBlobStore.forTesting(
            pageLister = { _, prefix, _, _ ->
                S3WarehouseBlobStore.S3ListPage(
                    entries = (1..5).map { i ->
                        S3WarehouseBlobStore.S3RawEntry("${prefix}dir-$i/", isDir = true, lastModified = null)
                    } + S3WarehouseBlobStore.S3RawEntry("${prefix}ducklake-1.parquet", isDir = false, lastModified = old),
                    isTruncated = false,
                    nextContinuationToken = null,
                )
            },
        )
        val tracker = DuckLakeCleanupBudget(maxTraversedEntries = 3).newTracker("remove_orphan_files")
        val emittedFiles = mutableListOf<BlobEntry>()
        assertThatThrownBy {
            dirFlood.visit(
                "s3://bucket/lake",
                onRawEntry = { rawUri -> tracker.recordEntry("storage listing", rawUri) },
                onEntry = emittedFiles::add,
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("traversed entry budget")
        assertThat(emittedFiles).isEmpty()

        var pageNumber = 0
        val emptyPages = S3WarehouseBlobStore.forTesting(
            pageLister = { _, _, _, _ ->
                pageNumber++
                S3WarehouseBlobStore.S3ListPage(
                    entries = emptyList(),
                    isTruncated = true,
                    nextContinuationToken = "tok-$pageNumber",
                )
            },
        )
        val emptyTracker = DuckLakeCleanupBudget(maxTraversedEntries = 2).newTracker("remove_orphan_files")
        assertThatThrownBy {
            emptyPages.visit(
                "s3://bucket/lake",
                onRawEntry = { rawUri -> emptyTracker.recordEntry("storage listing", rawUri) },
                onEntry = {},
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("traversed entry budget")
    }

    @Test
    fun refusesAmbiguousOutOfPrefixBlankDeleteMarkerOrDatelessEntries() {
        val badEntries = listOf(
            S3WarehouseBlobStore.S3RawEntry("", isDir = false, lastModified = old) to "blank key",
            S3WarehouseBlobStore.S3RawEntry("other/ducklake-1.parquet", isDir = false, lastModified = old) to "outside requested prefix",
            S3WarehouseBlobStore.S3RawEntry("lake/ducklake-1.parquet", isDir = false, isDeleteMarker = true, lastModified = old) to "delete marker",
            S3WarehouseBlobStore.S3RawEntry("lake/ducklake-1.parquet", isDir = false, lastModified = null) to "no last-modified time",
        )
        for ((raw, expectedMessage) in badEntries) {
            val store = S3WarehouseBlobStore.forTesting(
                pageLister = { _, _, _, _ -> S3WarehouseBlobStore.S3ListPage(listOf(raw), isTruncated = false, nextContinuationToken = null) },
            )
            assertThatThrownBy { store.visit("s3://bucket/lake") {} }
                .describedAs("ambiguous entry %s", raw)
                .isInstanceOf(DorisConnectorException::class.java)
                .hasMessageContaining(expectedMessage)
        }
    }

    @Test
    fun deleteNeverSwallowsDirectInterruptionAndStopsImmediately() {
        val attemptedDeletes = mutableListOf<String>()
        val interruptingDeleter = S3WarehouseBlobStore.forTesting(
            pageLister = { _, _, _, _ -> S3WarehouseBlobStore.S3ListPage(emptyList(), false, null) },
            deleter = { _, key ->
                attemptedDeletes.add(key)
                if (attemptedDeletes.size == 1) {
                    throw InterruptedException("delete interrupted")
                }
            },
        )
        try {
            assertThatThrownBy {
                interruptingDeleter.delete(listOf("s3://bucket/a/1.parquet", "s3://bucket/a/2.parquet"))
            }.isInstanceOf(CancellationException::class.java)
            assertThat(Thread.currentThread().isInterrupted()).isTrue()
            assertThat(attemptedDeletes).containsExactly("a/1.parquet")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun deleteAndVisitNeverSwallowWrappedOrIoInterruption() {
        val ioInterruptedDeletes = mutableListOf<String>()
        val ioInterruptStore = S3WarehouseBlobStore.forTesting(
            pageLister = { _, _, _, _ -> throw InterruptedIOException("socket interrupted") },
            deleter = { _, key ->
                ioInterruptedDeletes.add(key)
                throw IllegalStateException("wrapped", InterruptedException("nested interrupt"))
            },
        )
        try {
            assertThatThrownBy {
                ioInterruptStore.delete(listOf("s3://bucket/a/1.parquet", "s3://bucket/a/2.parquet"))
            }.isInstanceOf(CancellationException::class.java)
            assertThat(Thread.currentThread().isInterrupted()).isTrue()
            assertThat(ioInterruptedDeletes).containsExactly("a/1.parquet")
        } finally {
            Thread.interrupted()
        }

        try {
            assertThatThrownBy { ioInterruptStore.visit("s3://bucket/lake") {} }
                .isInstanceOf(CancellationException::class.java)
            assertThat(Thread.currentThread().isInterrupted()).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun cleanupBudgetRejectsMalformedConfigurationAndBoundsBytesAndEntries() {
        val badConfigs = listOf(
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to ""),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "0"),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "1025"),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "abc"),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to ""),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to "0"),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to "-1"),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES to ""),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES to "0"),
            mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES to "bad"),
        )
        for (bad in badConfigs) {
            assertThatThrownBy { DuckLakeCleanupBudget.fromProperties(bad) }
                .describedAs("malformed config %s", bad)
                .isInstanceOf(DorisConnectorException::class.java)
        }

        val tracker = DuckLakeCleanupBudget(sqlPageSize = 10, maxTraversedEntries = 2, maxTraversedBytes = 20).newTracker("op")
        tracker.recordEntry("phase", "abcde") // 10 bytes
        tracker.recordEntry("phase", "fghij") // 20 bytes
        assertThatThrownBy { tracker.recordEntry("phase", "k") }
            .isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("traversed entry budget")
    }
}
