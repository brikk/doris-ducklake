package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.TestingDucklakePostgreSqlCatalogServer
import io.minio.MakeBucketArgs
import io.minio.StatObjectArgs
import io.minio.errors.ErrorResponseException
import org.apache.doris.connector.spi.DorisConnectorException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID

internal class DuckLakeExpiryStorageTest {
    @TempDir lateinit var root: Path

    @Test
    fun existingCleanupProcedureToleratesDuplicateQueueTuplesAndAlreadyDeletedS3Paths() {
        TestingDucklakePostgreSqlCatalogServer().use { server -> DuckLakeExpiryFixture(server, root, 0).use { f ->
            OrphanTestMinio().use { storage ->
                val bucket = "trial-" + UUID.randomUUID().toString().replace("-", "")
                storage.client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build())
                storage.putRaw(bucket, "warehouse/present.parquet", byteArrayOf(1, 2, 3))
                val live = "do not delete".toByteArray()
                storage.putRaw(bucket, "warehouse/live.parquet", live)
                f.sql("UPDATE ducklake_metadata SET value='s3://$bucket/warehouse/' WHERE key='data_path' AND scope IS NULL")
                f.sql("INSERT INTO ducklake_files_scheduled_for_deletion(data_file_id,path,path_is_relative,schedule_start) VALUES " +
                    "(700,'present.parquet',true,'2000-01-01'),(700,'present.parquet',true,'2000-01-01')," +
                    "(701,'s3://$bucket/warehouse/already-gone.parquet',false,'2000-01-01')")
                val store = S3WarehouseBlobStore.fromProperties(storage.properties)
                val ops = DuckLakeProcedureOps(f.catalog, storage.properties) { store }
                val result = ops.execute(null, null, "cleanup_old_files", emptyMap(), null, emptyList())
                assertThat(result.rows.single()).containsExactly("false", "7d", "2", "0")
                assertThat(f.count("files_scheduled_for_deletion")).isZero()
                assertThatThrownBy {
                    storage.client.statObject(StatObjectArgs.builder().bucket(bucket).`object`("warehouse/present.parquet").build())
                }.isInstanceOf(ErrorResponseException::class.java)
                assertThat(storage.getRaw(bucket, "warehouse/live.parquet")).isEqualTo(live)
                assertThat(store.delete(listOf("s3://$bucket/warehouse/present.parquet")).failed).isEmpty()
                assertThat(ops.execute(null, null, "cleanup_old_files", emptyMap(), null, emptyList()).rows.single())
                    .containsExactly("false", "7d", "0", "0")
            }
        } }
    }

    @Test
    fun boundedCleanupCancelsExactObsoleteDefersPathOverlapPreservesYoungAndEnforcesBudgets() {
        TestingDucklakePostgreSqlCatalogServer().use { server -> DuckLakeExpiryFixture(server, root, 0).use { f ->
            OrphanTestMinio().use { storage ->
                val bucket = "trial-" + UUID.randomUUID().toString().replace("-", "")
                storage.client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build())
                val retainedBytes = "still-owned".toByteArray()
                val youngBytes = "young-same-id".toByteArray()
                val agedPlusYoungBytes = "aged-plus-young-same-path".toByteArray()
                val agedPlusUndatedBytes = "aged-plus-undated-same-path".toByteArray()
                storage.putRaw(bucket, "warehouse/a/live-a.parquet", retainedBytes)
                storage.putRaw(bucket, "warehouse/old-1.parquet", byteArrayOf(1))
                storage.putRaw(bucket, "warehouse/old-2.parquet", byteArrayOf(2))
                storage.putRaw(bucket, "warehouse/old-3.parquet", byteArrayOf(3))
                storage.putRaw(bucket, "warehouse/young-same-id.parquet", youngBytes)
                storage.putRaw(bucket, "warehouse/aged-and-young.parquet", agedPlusYoungBytes)
                storage.putRaw(bucket, "warehouse/aged-and-undated.parquet", agedPlusUndatedBytes)
                f.sql("UPDATE ducklake_metadata SET value='s3://$bucket/warehouse/' WHERE key='data_path' AND scope IS NULL")
                f.sql("UPDATE ducklake_schema SET path='',path_is_relative=true")
                f.sql("UPDATE ducklake_table SET path='a/',path_is_relative=true WHERE table_id=${f.a}")
                val liveFileId = f.scalar("SELECT data_file_id FROM ducklake_data_file WHERE path='live-a.parquet'")
                f.sql("INSERT INTO ducklake_files_scheduled_for_deletion(data_file_id,path,path_is_relative,schedule_start) VALUES " +
                    "($liveFileId,'a/live-a.parquet',true,'2000-01-01')," +
                    "(800,'a/live-a.parquet',true,'2000-01-01')," +
                    "(801,'old-1.parquet',true,'2000-01-01')," +
                    "(801,'young-same-id.parquet',true,now()+interval '1 day')," +
                    "(802,'old-2.parquet',true,'2000-01-01')," +
                    "(803,'old-3.parquet',true,'2000-01-01')," +
                    "(804,'aged-and-young.parquet',true,'2000-01-01')," +
                    "(805,'s3a://$bucket/warehouse/aged-and-young.parquet',false,now()+interval '1 day')," +
                    "(806,'aged-and-undated.parquet',true,'2000-01-01')," +
                    "(807,'aged-and-undated.parquet',true,NULL)")

                val store = S3WarehouseBlobStore.fromProperties(storage.properties)
                val tight = DuckLakeProcedureOps(
                    f.catalog,
                    storage.properties + mapOf(
                        DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2",
                        DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_MAX_TRAVERSED_ENTRIES to "3",
                    ),
                ) { store }
                assertThatThrownBy { tight.execute(null, null, "cleanup_old_files", emptyMap(), null, emptyList()) }
                    .isInstanceOf(DorisConnectorException::class.java)
                    .hasMessageContaining("traversed entry budget")
                // Zero partial deletions or cancellations when budget fails on a later page.
                assertThat(storage.getRaw(bucket, "warehouse/old-1.parquet")).isEqualTo(byteArrayOf(1))
                assertThat(f.count("files_scheduled_for_deletion")).isEqualTo(10)

                val ops = DuckLakeProcedureOps(
                    f.catalog,
                    storage.properties + mapOf(DuckLakeConnectorProperties.MAINTENANCE_CLEANUP_SQL_PAGE_SIZE to "2"),
                ) { store }
                // Dry run previews ALL eligible non-protected pages (3), never cancelling or counting protected overlaps.
                val dry = ops.execute(null, null, "cleanup_old_files", mapOf("dry_run" to "true"), null, emptyList())
                assertThat(dry.rows.single()).containsExactly("true", "7d", "3", "0")
                assertThat(f.count("files_scheduled_for_deletion")).isEqualTo(10)

                val res = ops.execute(null, null, "cleanup_old_files", emptyMap(), null, emptyList())
                assertThat(res.rows.single()).containsExactly("false", "7d", "3", "0")
                // Exact retained-owned ($liveFileId) cancelled; path-overlap (800), young (801),
                // aged+young (804,805), and aged+undated (806,807) all preserved without deletion or ack.
                assertThat(f.count("files_scheduled_for_deletion")).isEqualTo(6)
                assertThat(f.scalar("SELECT count(*) FROM ducklake_files_scheduled_for_deletion WHERE data_file_id=$liveFileId")).isZero()
                assertThat(f.scalar("SELECT count(*) FROM ducklake_files_scheduled_for_deletion WHERE data_file_id IN (800,801,804,805,806,807)")).isEqualTo(6)
                assertThat(storage.getRaw(bucket, "warehouse/a/live-a.parquet")).isEqualTo(retainedBytes)
                assertThat(storage.getRaw(bucket, "warehouse/young-same-id.parquet")).isEqualTo(youngBytes)
                assertThat(storage.getRaw(bucket, "warehouse/aged-and-young.parquet")).isEqualTo(agedPlusYoungBytes)
                assertThat(storage.getRaw(bucket, "warehouse/aged-and-undated.parquet")).isEqualTo(agedPlusUndatedBytes)
                for (deletedKey in listOf("warehouse/old-1.parquet", "warehouse/old-2.parquet", "warehouse/old-3.parquet")) {
                    assertThatThrownBy {
                        storage.client.statObject(StatObjectArgs.builder().bucket(bucket).`object`(deletedKey).build())
                    }.isInstanceOf(ErrorResponseException::class.java)
                }
            }
        } }
    }
}
