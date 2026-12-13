package dev.brikk.ducklake.doris.plugin

import java.lang.reflect.Proxy
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

import dev.brikk.ducklake.catalog.DucklakeCatalog
import dev.brikk.ducklake.catalog.DucklakeFileKind
import dev.brikk.ducklake.catalog.DucklakeRetainedFileReference
import dev.brikk.ducklake.catalog.DucklakeScheduledFileReference
import dev.brikk.ducklake.catalog.DucklakeSchema
import dev.brikk.ducklake.catalog.DucklakeTable
import dev.brikk.ducklake.catalog.DucklakeTableFilePathRef

import org.apache.doris.connector.spi.DorisConnectorException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * Covers bounded `remove_orphan_files`: the pure [OrphanFiles] selection (including actual-path
 * `.lance` ancestor detection rather than bucket name), pinned-session paging across DATA/DELETE
 * and full scheduled queue (`listScheduledFileReferencePage`), global root vs table namespaces,
 * root/schemaId/tableId scope gates, SQL+FS entry/byte budgets, fresh snapshot race control, and
 * cancellation.
 */
internal class DuckLakeRemoveOrphanFilesTest {

    private val now: Instant = Instant.parse("2026-07-10T00:00:00Z")
    private val old: Instant = now.minusSeconds(30L * 24 * 3600)
    private val recent: Instant = now.minusSeconds(60)

    // ---- OrphanFiles.find + isDucklakeManagedResidue (pure) ----

    @Test
    fun onlyDeletesDucklakeManagedResidue() {
        val listed = listOf(
            BlobEntry("s3://b/t/ducklake-1.parquet", old),
            BlobEntry("s3://b/t/ducklake-delete-2.parquet", old),
            BlobEntry("s3://b/t/ducklake-3-delete.puffin", old),
            BlobEntry("s3://b/t/ducklake-4.db", old),
            BlobEntry("s3://b/t/data.parquet", old),
            BlobEntry("s3://b/t/_SUCCESS", old),
            BlobEntry("s3://b/t/ducklake-5.parquet.crc", old),
            BlobEntry("s3://b/t/ducklake-6.vortex", old),
            BlobEntry("s3://b/t/ducklake-7.lance/part.lance", old),
            BlobEntry("s3://b/t/dataset.lance/ducklake-8.parquet", old),
            BlobEntry("s3://b/t/notes.txt", old),
        )
        assertThat(OrphanFiles.find(listed, emptySet(), now)).containsExactlyInAnyOrder(
            "s3://b/t/ducklake-1.parquet",
            "s3://b/t/ducklake-delete-2.parquet",
            "s3://b/t/ducklake-3-delete.puffin",
            "s3://b/t/ducklake-4.db",
        )
    }

    @Test
    fun lanceAncestorCheckUsesActualObjectPathNotS3BucketName() {
        // Bucket ending in .lance is NOT a .lance path ancestor -> managed orphan IS eligible.
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://analytics.lance/t/ducklake-orphan.parquet")).isTrue()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3a://warehouse.LANCE/ducklake-orphan.db")).isTrue()
        // Actual path ancestor ending in .lance -> protected even if basename looks ducklake-managed.
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/table.lance/ducklake-part.parquet")).isFalse()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/TABLE.LANCE/sub/ducklake-part.puffin")).isFalse()
        assertThat(OrphanFiles.isDucklakeManagedResidue("file:///data/ds.lance/ducklake-part.parquet")).isFalse()
    }

    @Test
    fun isDucklakeManagedResidueRules() {
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/ducklake-x.parquet")).isTrue()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/ducklake-x.PARQUET")).isTrue()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/ducklake-x.puffin")).isTrue()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/ducklake-x.db")).isTrue()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/data.parquet")).isFalse()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/ducklake-x.vortex")).isFalse()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/ducklake-x.txt")).isFalse()
        assertThat(OrphanFiles.isDucklakeManagedResidue("s3://b/t/_SUCCESS")).isFalse()
    }

    @Test
    fun keepsKnownReferencedAndYoungResidue() {
        val listed = listOf(
            BlobEntry("s3://b/t/ducklake-known.parquet", old),
            BlobEntry("s3://b/t/ducklake-orphan.parquet", old),
            BlobEntry("s3://b/t/ducklake-young.parquet", recent),
        )
        val known = setOf("s3://b/t/ducklake-known.parquet")
        val cutoff = now.minusSeconds(7L * 24 * 3600)
        assertThat(OrphanFiles.find(listed, known, cutoff)).containsExactly("s3://b/t/ducklake-orphan.parquet")
    }

    @Test
    fun keepsMembersOfKnownDatasetDirectories() {
        val listed = listOf(
            BlobEntry("s3://b/t/ducklake-ds/ducklake-part.parquet", old),
            BlobEntry("s3://b/t/ducklake-stray.parquet", old),
        )
        val known = setOf("s3://b/t/ducklake-ds")
        assertThat(OrphanFiles.find(listed, known, now)).containsExactly("s3://b/t/ducklake-stray.parquet")
    }

    @Test
    fun acceptedS3AliasesProtectTheSameReferencedObject() {
        val live = "b/t/ducklake-live.parquet"
        for (scheme in listOf("s3", "s3a", "s3n", "S3A", "S3N")) {
            assertThat(OrphanFiles.find(listOf(BlobEntry("s3://$live", old)), setOf("$scheme://$live"), now))
                .describedAs("known $scheme reference versus production s3 listing").isEmpty()
            assertThat(OrphanFiles.find(listOf(BlobEntry("$scheme://$live", old)), setOf("s3://$live"), now))
                .describedAs("listed $scheme reference uses the same comparison identity").isEmpty()
        }
    }

    @Test
    fun directoryAliasesPreserveTrailingSlashesAndRespectDirectoryBoundaries() {
        val listed = listOf(
            BlobEntry("s3://b/t/dataset/ducklake-part.parquet", old),
            BlobEntry("s3://b/t/dataset2/ducklake-orphan.parquet", old),
            BlobEntry("s3://b/t/repeated///ducklake-part.parquet", old),
            BlobEntry("s3://b/t/repeated/ducklake-orphan.parquet", old),
        )
        val known = setOf("s3a://b/t/dataset/", "s3n://b/t/repeated///")
        assertThat(OrphanFiles.find(listed, known, now)).containsExactly(
            "s3://b/t/dataset2/ducklake-orphan.parquet", "s3://b/t/repeated/ducklake-orphan.parquet",
        )
    }

    @Test
    fun aliasComparisonDoesNotDecodeOrNormalizeObjectKeys() {
        val distinctKeys = listOf(
            "t/a%2Fb/ducklake-key.parquet", "t/a%2fb/ducklake-key.parquet", "t/a/b/ducklake-key.parquet",
            "t/ducklake-a+b.parquet", "t/ducklake-a b.parquet", "t/ducklake-a%20b.parquet",
            "t//ducklake-case.parquet", "t/ducklake-case.parquet", "t/ducklake-CASE.parquet",
            "t/./ducklake-dot.parquet", "t/ducklake-dot.parquet", "t/x/../ducklake-dot.parquet",
            "t/ducklake-é.parquet", "t/ducklake-e\u0301.parquet", "t/ducklake-?#.parquet",
        )
        for (key in distinctKeys) {
            val listed = distinctKeys.map { BlobEntry("s3://b/$it", old) }
            assertThat(OrphanFiles.find(listed, setOf("s3n://b/$key"), now))
                .describedAs("only the exact raw key is protected: %s", key)
                .containsExactlyElementsOf(listed.filter { it.uri != "s3://b/$key" }.map { it.uri })
        }
    }

    // ---- orchestration: bounded paging, namespaces, scope gates, race guard, cancellation ----

    @Test
    fun tableScopeDefaultSweepsOnlyTheNamedTableInsidePinnedReadSession() {
        val cat = catalog()
        val store = FakeBlobStore(
            listing = listOf(
                BlobEntry("s3://dl/data/sales/orders/ducklake-live.parquet", old),
                BlobEntry("s3://dl/data/sales/orders/ducklake-orphan.parquet", old),
                BlobEntry("s3://dl/data/sales/orders/data.parquet", old),
            ),
        )
        val res = ops(cat, store).execute(
            null, handle("sales", "orders"), "remove_orphan_files", mapOf("retention_threshold" to "7d"), null, emptyList(),
        )
        assertThat(cat.readSessionCount).isEqualTo(2) // 1 pinned ownership scan + 1 fresh snapshot check
        assertThat(store.listedPrefixes).containsExactly("s3://dl/data/sales/orders")
        assertThat(store.deleteRequested).containsExactly("s3://dl/data/sales/orders/ducklake-orphan.parquet")
        assertThat(res.rows.single()).containsExactly("false", "7d", "1", "0")
    }

    @Test
    fun schemaScopeSweepsTheSchemaDirAndUnionsItsTables() {
        val cat = catalog()
        val store = FakeBlobStore(
            listing = listOf(
                BlobEntry("s3://dl/data/sales/orders/ducklake-live.parquet", old),
                BlobEntry("s3://dl/data/sales/customers/ducklake-live-c.parquet", old),
                BlobEntry("s3://dl/data/sales/failed_create/ducklake-ghost.parquet", old),
            ),
        )
        val res = ops(cat, store).execute(
            null, handle("sales", "orders"), "remove_orphan_files",
            mapOf("scope" to "schema", "retention_threshold" to "7d"), null, emptyList(),
        )
        assertThat(store.listedPrefixes).containsExactly("s3://dl/data/sales")
        assertThat(store.deleteRequested).containsExactly("s3://dl/data/sales/failed_create/ducklake-ghost.parquet")
        assertThat(res.rows.single()).containsExactly("false", "7d", "1", "0")
    }

    @Test
    fun catalogScopePagesBothRetainedKindsDroppedTablesAndFullScheduledQueue() {
        val droppedData = DucklakeRetainedFileReference(
            900L,
            DucklakeTableFilePathRef(98L, "archive", true, 99L, "dropped_orders", true, "ducklake-dropped-owned.parquet", true),
        )
        val retainedDelete = DucklakeRetainedFileReference(
            500L,
            DucklakeTableFilePathRef(10L, "sales", true, 20L, "orders", true, "ducklake-live-delete.puffin", true),
        )
        val droppedDelete = DucklakeRetainedFileReference(
            501L,
            DucklakeTableFilePathRef(98L, "archive", true, 99L, "dropped_orders", true, "ducklake-dropped-del.parquet", true),
        )
        val scheduled = listOf(
            DucklakeScheduledFileReference(100L, "scheduled/ducklake-old-pending.parquet", true),
            DucklakeScheduledFileReference(101L, "scheduled/ducklake-young-pending.parquet", true),
            DucklakeScheduledFileReference(102L, "scheduled/ducklake-undated-pending.puffin", true),
        )
        val cat = catalog(
            extraDataRefs = listOf(droppedData),
            deleteRefs = listOf(retainedDelete, droppedDelete),
            scheduledRefs = scheduled,
        )
        val store = FakeBlobStore(
            listing = listOf(
                BlobEntry("s3://dl/data/sales/orders/ducklake-live.parquet", old),
                BlobEntry("s3://dl/data/sales/orders/ducklake-live-delete.puffin", old),
                BlobEntry("s3://dl/data/analytics/events/ducklake-live-e.parquet", old),
                BlobEntry("s3://dl/data/archive/dropped_orders/ducklake-dropped-owned.parquet", old),
                BlobEntry("s3://dl/data/archive/dropped_orders/ducklake-dropped-del.parquet", old),
                BlobEntry("s3://dl/data/scheduled/ducklake-old-pending.parquet", old),
                BlobEntry("s3://dl/data/scheduled/ducklake-young-pending.parquet", old),
                BlobEntry("s3://dl/data/scheduled/ducklake-undated-pending.puffin", old),
                BlobEntry("s3://dl/data/ghost_schema/ducklake-ghost.parquet", old),
            ),
        )
        val props = mapOf(
            "storage.warehouse" to "s3://dl/data",
            DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
        )
        val res = ops(cat, store, props).execute(
            null, handle("sales", "orders"), "remove_orphan_files",
            mapOf("scope" to "catalog", "retention_threshold" to "7d"), null, emptyList(),
        )
        assertThat(cat.dataPageCursors).containsExactly(null, 2L, 900L)
        assertThat(cat.deletePageCursors).containsExactly(null, 501L)
        assertThat(cat.scheduledPageCursors).containsExactly(null, scheduled[1])
        assertThat(store.listedPrefixes).containsExactly("s3://dl/data")
        assertThat(store.deleteRequested).containsExactly("s3://dl/data/ghost_schema/ducklake-ghost.parquet")
        assertThat(res.rows.single()).containsExactly("false", "7d", "1", "0")
    }

    @Test
    fun distinguishesGlobalRootNamespaceForScheduledFilesFromTableNamespaceForRetainedFiles() {
        val cat = catalog(
            scheduledRefs = listOf(DucklakeScheduledFileReference(1L, "ducklake-same-name.parquet", true)),
        )
        val store = FakeBlobStore(
            listing = listOf(
                BlobEntry("s3://dl/data/ducklake-same-name.parquet", old),
                BlobEntry("s3://dl/data/sales/orders/ducklake-same-name.parquet", old),
                BlobEntry("s3://dl/data/ducklake-live.parquet", old),
                BlobEntry("s3://dl/data/sales/orders/ducklake-live.parquet", old),
            ),
        )
        val res = ops(cat, store).execute(
            null, handle("sales", "orders"), "remove_orphan_files",
            mapOf("scope" to "catalog", "retention_threshold" to "7d"), null, emptyList(),
        )
        assertThat(res.rows.single()).containsExactly("false", "7d", "2", "0")
        assertThat(store.deleteRequested).containsExactlyInAnyOrder(
            "s3://dl/data/sales/orders/ducklake-same-name.parquet",
            "s3://dl/data/ducklake-live.parquet",
        )
    }

    @Test
    fun raceControlBlocksLiveDeletionWhenSnapshotAdvancesDuringStorageEnumeration() {
        val cat = catalog()
        // Simulates a concurrent add_files commit claiming an aged file while storage is being listed.
        val store = FakeBlobStore(
            listing = listOf(BlobEntry("s3://dl/data/sales/orders/ducklake-imported-aged.parquet", old)),
            onVisit = { cat.advanceSnapshot() },
        )

        assertThatThrownBy {
            ops(cat, store).execute(
                null, handle("sales", "orders"), "remove_orphan_files",
                mapOf("retention_threshold" to "7d"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("snapshot advanced")
        assertThat(store.deleteRequested).isEmpty()
    }

    @Test
    fun refusesSchemaIdTableIdAndExternalRootScopeMismatches() {
        val cat = catalog()
        val store = FakeBlobStore(listOf(BlobEntry("s3://dl/data/sales/orders/ducklake-orphan.parquet", old)))

        val wrongSchemaId = DuckLakeTableHandle("sales", "orders", schemaId = 999L, tableId = 20L, snapshotId = 5L)
        assertThatThrownBy {
            ops(cat, store).execute(null, wrongSchemaId, "remove_orphan_files", emptyMap(), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("schema 'sales' id mismatch")

        val wrongTableId = DuckLakeTableHandle("sales", "orders", schemaId = 10L, tableId = 999L, snapshotId = 5L)
        assertThatThrownBy {
            ops(cat, store).execute(null, wrongTableId, "remove_orphan_files", emptyMap(), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("identity mismatch")

        val escapedTable = FakeCatalog(
            schemas = mapOf("sales" to sch(10L, "sales")),
            tablesBySchemaId = mapOf(
                10L to listOf(
                    DucklakeTable(20L, UUID.randomUUID(), 1L, null, 10L, "orders", "s3://other-bucket/ext", pathIsRelative = false),
                ),
            ),
            dataPath = "s3://dl/data",
        )
        assertThatThrownBy {
            ops(escapedTable, store).execute(null, handle("sales", "orders"), "remove_orphan_files", emptyMap(), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("outside catalog root")
        assertThat(store.listedPrefixes).isEmpty()
        assertThat(store.deleteRequested).isEmpty()
    }

    @Test
    fun failsClosedBeforeDeletionWhenSqlRootOrFsBudgetsAreExceeded() {
        val cat = catalog(
            scheduledRefs = listOf(DucklakeScheduledFileReference(1L, "scheduled/ducklake-p.parquet", true)),
        )
        val listing = listOf(
            BlobEntry("s3://dl/data/sales/orders/ducklake-orphan-1.parquet", old),
            BlobEntry("s3://dl/data/sales/orders/ducklake-orphan-2.parquet", old),
            BlobEntry("s3://dl/data/sales/orders/ducklake-orphan-3.parquet", old),
        )

        // Root path itself is accounted in byte budget before any listing/deletion.
        val rootByteStore = FakeBlobStore(listing = listing)
        assertThatThrownBy {
            ops(
                cat, rootByteStore,
                mapOf(
                    "storage.warehouse" to "s3://dl/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_BYTES to "10",
                ),
            ).execute(null, handle("sales", "orders"), "remove_orphan_files", mapOf("scope" to "catalog"), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("catalog root path")
            .hasMessageContaining("traversed byte budget")
        assertThat(rootByteStore.listedPrefixes).isEmpty()
        assertThat(rootByteStore.deleteRequested).isEmpty()

        // 1 scope entry + 3 data refs + 1 scheduled ref = 5 SQL entries; budget=6 trips on 2nd FS entry.
        val fsLimitedStore = FakeBlobStore(listing = listing)
        assertThatThrownBy {
            ops(
                cat, fsLimitedStore,
                mapOf(
                    "storage.warehouse" to "s3://dl/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to "6",
                ),
            ).execute(null, handle("sales", "orders"), "remove_orphan_files", mapOf("scope" to "catalog"), null, emptyList())
        }.isInstanceOf(DorisConnectorException::class.java)
            .hasMessageContaining("storage listing")
            .hasMessageContaining("traversed entry budget")
        assertThat(fsLimitedStore.visitedCount).isEqualTo(2)
        assertThat(fsLimitedStore.deleteRequested).isEmpty()
    }

    @Test
    fun honorsCancellationDuringStorageListingAndBetweenDeleteChunks() {
        val cat = catalog()
        val cancelled = AtomicBoolean(false)
        val listing = listOf(
            BlobEntry("s3://dl/data/sales/orders/ducklake-orphan-1.parquet", old),
            BlobEntry("s3://dl/data/sales/orders/ducklake-orphan-2.parquet", old),
        )
        val listCancelStore = FakeBlobStore(listing = listing, onVisit = { cancelled.set(true) })
        assertThatThrownBy {
            ops(cat, listCancelStore, isCancelled = cancelled::get).execute(
                null, handle("sales", "orders"), "remove_orphan_files", emptyMap(), null, emptyList(),
            )
        }.isInstanceOf(CancellationException::class.java)
        assertThat(listCancelStore.deleteRequested).isEmpty()

        cancelled.set(false)
        val deleteCancelStore = FakeBlobStore(listing = listing, onDelete = { cancelled.set(true) })
        assertThatThrownBy {
            ops(
                cat, deleteCancelStore,
                properties = mapOf(
                    "storage.warehouse" to "s3://dl/data",
                    DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "1",
                ),
                isCancelled = cancelled::get,
            ).execute(null, handle("sales", "orders"), "remove_orphan_files", emptyMap(), null, emptyList())
        }.isInstanceOf(CancellationException::class.java)
        assertThat(deleteCancelStore.deleteRequested).containsExactly("s3://dl/data/sales/orders/ducklake-orphan-1.parquet")
    }

    @Test
    fun mixedOwnerPathsAndAllScopesUseAuthoritativeAliasRoot() {
        val extra = listOf(
            DucklakeRetainedFileReference(
                901L,
                DucklakeTableFilePathRef(98L, "s3n://dl/data/sales/", false, 99L, "orders", true, "ducklake-dropped.parquet", true),
            ),
            DucklakeRetainedFileReference(
                902L,
                DucklakeTableFilePathRef(10L, "sales", true, 20L, "orders", true, "s3n://dl/data/sales/orders/ducklake-absolute.db", false),
            ),
            DucklakeRetainedFileReference(
                903L,
                DucklakeTableFilePathRef(10L, "sales", true, 20L, "s3a://dl/data/sales/orders", false, "ducklake-directory/", true),
            ),
        )
        val scheduled = listOf(
            DucklakeScheduledFileReference(201L, "sales/orders/ducklake-relative-scheduled.puffin", true),
            DucklakeScheduledFileReference(202L, "s3n://dl/data/sales/orders/ducklake-absolute-scheduled.parquet", false),
        )
        val live = listOf(
            "ducklake-live.parquet", "ducklake-dropped.parquet", "ducklake-absolute.db",
            "ducklake-directory/ducklake-member.parquet", "ducklake-relative-scheduled.puffin", "ducklake-absolute-scheduled.parquet",
        ).map { BlobEntry("s3://dl/data/sales/orders/$it", old) }
        val orphan = "s3://dl/data/sales/orders/ducklake-orphan.parquet"
        for (scheme in listOf("s3", "s3a", "s3n")) {
            for (scope in listOf("table", "schema", "catalog")) {
                for (dryRun in listOf(false, true)) {
                    val cat = catalog(extraDataRefs = extra, scheduledRefs = scheduled, dataPath = "$scheme://dl/data")
                    val store = FakeBlobStore(live + BlobEntry(orphan, old) + BlobEntry("s3://dl/data/sales/orders/data.parquet", old))
                    val procedure = DuckLakeProcedureOps(cat, mapOf("storage.warehouse" to "s3://wrong-bucket/wrong-root")) { store }
                    val result = procedure.execute(
                        null, handle("sales", "orders"), "remove_orphan_files",
                        mapOf("scope" to scope, "dry_run" to dryRun.toString()), null, emptyList(),
                    )
                    assertThat(result.rows.single()).containsExactly(dryRun.toString(), "7d", "1", "0")
                    assertThat(store.deleteRequested).containsExactlyElementsOf(if (dryRun) emptyList() else listOf(orphan))
                    assertThat(store.listedPrefixes.single()).startsWith("$scheme://dl/data")
                }
            }
        }
    }

    @Test
    fun databaseIsAnAliasForSchemaScope() {
        val cat = catalog()
        val store = FakeBlobStore(listing = emptyList())
        ops(cat, store).execute(
            null, handle("sales", "orders"), "remove_orphan_files",
            mapOf("scope" to "database"), null, emptyList(),
        )
        assertThat(store.listedPrefixes).containsExactly("s3://dl/data/sales")
    }

    @Test
    fun dryRunListsButDeletesNothing() {
        val cat = catalog()
        val store = FakeBlobStore(listing = listOf(BlobEntry("s3://dl/data/sales/orders/ducklake-o.parquet", old)))
        val res = ops(cat, store).execute(
            null, handle("sales", "orders"), "remove_orphan_files",
            mapOf("retention_threshold" to "7d", "dry_run" to "true"), null, emptyList(),
        )
        assertThat(store.deleteRequested).isEmpty()
        assertThat(res.rows.single()).containsExactly("true", "7d", "1", "0")
    }

    @Test
    fun retentionBelowFloorIsRejectedBeforeListing() {
        val store = FakeBlobStore()
        assertThatThrownBy {
            ops(catalog(), store).execute(
                null, handle("sales", "orders"), "remove_orphan_files", mapOf("retention_threshold" to "1h"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("below the minimum")
        assertThat(store.listedPrefixes).isEmpty()
    }

    @Test
    fun invalidScopeIsRejected() {
        assertThatThrownBy {
            ops(catalog(), FakeBlobStore()).execute(
                null, handle("sales", "orders"), "remove_orphan_files", mapOf("scope" to "cluster"), null, emptyList(),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("Invalid scope")
    }

    @Test
    fun rejectsPartitionClause() {
        assertThatThrownBy {
            ops(catalog(), FakeBlobStore()).execute(
                null, handle("sales", "orders"), "remove_orphan_files", emptyMap(), null, listOf("p1"),
            )
        }.isInstanceOf(DorisConnectorException::class.java).hasMessageContaining("PARTITION")
    }

    @Test
    fun dirUriAddsADirectoryBoundaryWithoutChangingTheRawKey() {
        assertThat(S3WarehouseBlobStore.dirUri("s3://b/data/t")).isEqualTo("s3://b/data/t/")
        assertThat(S3WarehouseBlobStore.dirUri("s3://b/data/t/")).isEqualTo("s3://b/data/t/")
        assertThat(S3WarehouseBlobStore.dirUri("s3://b/data/t///")).isEqualTo("s3://b/data/t///")
    }

    // ---- fixtures ----

    private fun ops(
        cat: FakeCatalog,
        store: FakeBlobStore,
        properties: Map<String, String> = mapOf("storage.warehouse" to "s3://dl/data"),
        isCancelled: () -> Boolean = { false },
    ) = DuckLakeProcedureOps(cat, properties, isCancelled) { store }

    private fun handle(db: String, table: String) =
        DuckLakeTableHandle(db, table, schemaId = if (db == "sales") 10L else 11L, tableId = 20L, snapshotId = 5L)

    private fun catalog(
        extraDataRefs: List<DucklakeRetainedFileReference> = emptyList(),
        deleteRefs: List<DucklakeRetainedFileReference> = emptyList(),
        scheduledRefs: List<DucklakeScheduledFileReference> = emptyList(),
        dataPath: String = "s3://dl/data",
    ) = FakeCatalog(
        schemas = mapOf(
            "sales" to sch(10L, "sales"),
            "analytics" to sch(11L, "analytics"),
        ),
        tablesBySchemaId = mapOf(
            10L to listOf(tbl(20L, 10L, "orders"), tbl(21L, 10L, "customers")),
            11L to listOf(tbl(30L, 11L, "events")),
        ),
        dataRefs = listOf(
            DucklakeRetainedFileReference(
                1L, DucklakeTableFilePathRef(10L, "sales", true, 20L, "orders", true, "ducklake-live.parquet", true),
            ),
            DucklakeRetainedFileReference(
                2L, DucklakeTableFilePathRef(10L, "sales", true, 21L, "customers", true, "ducklake-live-c.parquet", true),
            ),
            DucklakeRetainedFileReference(
                3L, DucklakeTableFilePathRef(11L, "analytics", true, 30L, "events", true, "ducklake-live-e.parquet", true),
            ),
        ) + extraDataRefs,
        deleteRefs = deleteRefs,
        scheduledRefs = scheduledRefs,
        dataPath = dataPath,
    )

    private fun sch(id: Long, name: String) = DucklakeSchema(id, UUID.randomUUID(), 1L, null, name, name, pathIsRelative = true)
    private fun tbl(id: Long, schemaId: Long, name: String) = DucklakeTable(id, UUID.randomUUID(), 1L, null, schemaId, name, name, pathIsRelative = true)

    private class FakeBlobStore(
        private val listing: List<BlobEntry> = emptyList(),
        private val onVisit: () -> Unit = {},
        private val onDelete: () -> Unit = {},
    ) : WarehouseBlobStore {
        val deleteRequested = mutableListOf<String>()
        val listedPrefixes = mutableListOf<String>()
        var visitedCount = 0

        override fun delete(uris: Collection<String>): BlobDeleteResult {
            deleteRequested.addAll(uris)
            onDelete()
            return BlobDeleteResult(uris.toSet(), emptyMap())
        }

        override fun visit(
            prefixUri: String,
            onRawEntry: (rawUri: String) -> Unit,
            onEntry: (BlobEntry) -> Unit,
        ) {
            listedPrefixes.add(prefixUri)
            val (bucket, key) = S3WarehouseBlobStore.parseS3Uri(prefixUri)
            val dir = "s3://$bucket/" + if (key.endsWith('/')) key else "$key/"
            for (entry in listing) {
                if (entry.uri.startsWith(dir)) {
                    visitedCount++
                    onRawEntry(entry.uri)
                    onEntry(entry)
                    onVisit()
                }
            }
        }

        override fun list(prefixUri: String): List<BlobEntry> {
            val out = mutableListOf<BlobEntry>()
            visit(prefixUri, onEntry = out::add)
            return out
        }
    }

    private class FakeCatalog(
        private val schemas: Map<String, DucklakeSchema> = emptyMap(),
        private val tablesBySchemaId: Map<Long, List<DucklakeTable>> = emptyMap(),
        private val dataRefs: List<DucklakeRetainedFileReference> = emptyList(),
        private val deleteRefs: List<DucklakeRetainedFileReference> = emptyList(),
        private val scheduledRefs: List<DucklakeScheduledFileReference> = emptyList(),
        private val dataPath: String = "s3://dl/data",
    ) : DucklakeCatalog by throwingDelegate() {

        var readSessionCount = 0
        val dataPageCursors = mutableListOf<Long?>()
        val deletePageCursors = mutableListOf<Long?>()
        val scheduledPageCursors = mutableListOf<DucklakeScheduledFileReference?>()
        private var snapshotId = 5L
        private var inReadSession = false

        fun advanceSnapshot() {
            snapshotId++
        }

        override fun <T> readSession(action: Supplier<T>): T {
            check(!inReadSession) { "Nested readSession not expected" }
            readSessionCount++
            inReadSession = true
            return try {
                action.get()
            } finally {
                inReadSession = false
            }
        }

        override val currentSnapshotId: Long
            get() {
                check(inReadSession) { "currentSnapshotId must run inside a pinned readSession" }
                return snapshotId
            }

        override fun getCleanupDataPath(): String {
            check(inReadSession) { "getCleanupDataPath must run inside a pinned readSession" }
            return dataPath
        }

        override fun getSchema(schemaName: String, snapshotId: Long): DucklakeSchema? {
            check(inReadSession) { "getSchema must run inside a pinned readSession" }
            return schemas[schemaName]
        }

        override fun getTable(schemaName: String, tableName: String, snapshotId: Long): DucklakeTable? {
            check(inReadSession) { "getTable must run inside a pinned readSession" }
            return tablesBySchemaId[schemas[schemaName]?.schemaId]?.firstOrNull { it.tableName == tableName }
        }

        override fun listRetainedFileReferencePage(
            kind: DucklakeFileKind,
            afterFileId: Long?,
            limit: Int,
        ): List<DucklakeRetainedFileReference> {
            check(inReadSession) { "listRetainedFileReferencePage must run inside a pinned readSession" }
            require(limit in 1..1024) { "limit out of bounds: $limit" }
            val source = when (kind) {
                DucklakeFileKind.DATA -> {
                    dataPageCursors.add(afterFileId)
                    dataRefs
                }
                DucklakeFileKind.DELETE -> {
                    deletePageCursors.add(afterFileId)
                    deleteRefs
                }
            }
            val sorted = source.sortedBy { it.fileId }
            val filtered = if (afterFileId == null) sorted else sorted.filter { it.fileId > afterFileId }
            return filtered.take(limit)
        }

        override fun listScheduledFileReferencePage(
            after: DucklakeScheduledFileReference?,
            limit: Int,
        ): List<DucklakeScheduledFileReference> {
            check(inReadSession) { "listScheduledFileReferencePage must run inside a pinned readSession" }
            require(limit in 1..1024) { "limit out of bounds: $limit" }
            scheduledPageCursors.add(after)
            val sorted = scheduledRefs.sortedWith(
                compareBy<DucklakeScheduledFileReference>({ it.dataFileId }, { it.path }, { it.pathIsRelative }),
            )
            val startIndex = if (after == null) 0 else sorted.indexOf(after) + 1
            return sorted.drop(startIndex).take(limit)
        }

        companion object {
            private fun throwingDelegate(): DucklakeCatalog =
                Proxy.newProxyInstance(
                    DucklakeCatalog::class.java.classLoader,
                    arrayOf(DucklakeCatalog::class.java),
                ) { _, method, _ ->
                    throw NotImplementedError("FakeCatalog does not implement ${method.name}")
                } as DucklakeCatalog
        }
    }
}
