package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.corpus.CorpusReport
import dev.brikk.ducklake.corpus.OracleAttachment
import dev.brikk.ducklake.corpus.ReplayReadEngine
import dev.brikk.ducklake.doris.corpus.DorisCorpusConformance
import dev.brikk.ducklake.doris.corpus.dorisCorpusRunner
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Verifies Doris conformance enforces positive engine mirror thresholds rather than oracle totals. */
internal class DuckLakeCorpusConformanceTest {
    @TempDir lateinit var root: Path

    @Test
    fun thresholdsDistinguishGeneralConformanceFromSelectiveRuns() {
        assertThat(DorisCorpusConformance.minimumMirrorPasses(null, "all"))
            .isEqualTo(DorisCorpusConformance.FULL_CORPUS_MIN_MIRROR_PASSES)
        assertThat(DorisCorpusConformance.minimumMirrorPasses(null, null))
            .isEqualTo(DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES)
        assertThat(DorisCorpusConformance.minimumMirrorPasses(null, DorisCorpusConformance.DEFAULT_DIRS))
            .isEqualTo(DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES)
        assertThat(DorisCorpusConformance.minimumMirrorPasses(null, "view, time_travel, catalog, general"))
            .isEqualTo(DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES)
        assertThat(DorisCorpusConformance.minimumMirrorPasses("/tmp/selection.txt", "all"))
            .isEqualTo(DorisCorpusConformance.SELECTIVE_MIN_MIRROR_PASSES)
        assertThat(DorisCorpusConformance.minimumMirrorPasses(null, "delete"))
            .isEqualTo(DorisCorpusConformance.SELECTIVE_MIN_MIRROR_PASSES)
    }

    @Test
    fun oraclePassesAloneFailEvenWhenZeroFailuresOccurred() {
        val report = runMirroredReport(queryCount = 15, acceptedMirrors = 0)
        assertThat(report.failures).isEmpty()
        assertThat(report.crashes).isEmpty()
        assertThat(report.totalOracleQueryPasses).isEqualTo(15)
        assertThat(report.totalMirrorPasses).isZero()

        assertThatThrownBy { DorisCorpusConformance.assertConforming(report, null, "all") }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { DorisCorpusConformance.assertConforming(report, null, DorisCorpusConformance.DEFAULT_DIRS) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { DorisCorpusConformance.assertConforming(report, "selection.txt", "all") }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun generalConformanceRejectsTrivialMirrorCountsWhileSelectiveRunsPass() {
        val report = runMirroredReport(queryCount = 15, acceptedMirrors = 2)
        assertThat(report.failures).isEmpty()
        assertThat(report.totalOracleQueryPasses).isEqualTo(15)
        assertThat(report.totalMirrorPasses).isEqualTo(2)

        assertThatThrownBy { DorisCorpusConformance.assertConforming(report, null, "all") }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { DorisCorpusConformance.assertConforming(report, null, DorisCorpusConformance.DEFAULT_DIRS) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatCode { DorisCorpusConformance.assertConforming(report, "selection.txt", "all") }
            .doesNotThrowAnyException()
        assertThatCode { DorisCorpusConformance.assertConforming(report, null, "delete") }
            .doesNotThrowAnyException()
    }

    @Test
    fun starterAndFullGeneralConformancePassOnceEngineMirrorThresholdIsMet() {
        val starter = runMirroredReport(
            queryCount = DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES,
            acceptedMirrors = DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES,
        )
        assertThat(starter.totalMirrorPasses).isEqualTo(DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES)
        assertThatCode { DorisCorpusConformance.assertConforming(starter, null, DorisCorpusConformance.DEFAULT_DIRS) }
            .doesNotThrowAnyException()
        assertThatThrownBy { DorisCorpusConformance.assertConforming(starter, null, "all") }
            .isInstanceOf(IllegalStateException::class.java)

        val fullFiles = (1..4).map { index ->
            runMirroredReport(queryCount = 25, acceptedMirrors = 25, name = "full-$index.test").files.single()
        }
        val full = CorpusReport(fullFiles)
        assertThat(full.totalMirrorPasses).isEqualTo(DorisCorpusConformance.FULL_CORPUS_MIN_MIRROR_PASSES)
        assertThatCode { DorisCorpusConformance.assertConforming(full, null, "all") }
            .doesNotThrowAnyException()
    }

    @Test
    fun existingFailureStrictnessStillFailsEvenWhenMirrorThresholdIsMet() {
        val queries = (1..DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES).joinToString("\n\n") { i ->
            "query I\nSELECT $i FROM lake.t\n----\n$i"
        }
        val sql = """
            require ducklake

            statement ok
            ATTACH 'ducklake:{TEST_DIR}/v.db' AS lake (DATA_PATH '{TEST_DIR}/data')

            statement ok
            CREATE TABLE lake.t(v INTEGER)

            statement ok
            INSERT INTO lake.t VALUES (1)

            $queries

            query I
            SELECT 1
            ----
            999
        """.trimIndent()
        val file = Files.writeString(root.resolve("failing-with-mirrors.test"), sql)
        val report = dorisCorpusRunner(root, engine = countingEngine(DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES))
            .run(listOf(file))
        assertThat(report.totalMirrorPasses).isEqualTo(DorisCorpusConformance.STARTER_CORPUS_MIN_MIRROR_PASSES)
        assertThat(report.failures).hasSize(1)
        assertThatThrownBy { DorisCorpusConformance.assertConforming(report, null, DorisCorpusConformance.DEFAULT_DIRS) }
            .isInstanceOf(AssertionError::class.java)
            .hasMessageContaining("doris corpus-mirror failures")
    }

    private fun runMirroredReport(
        queryCount: Int,
        acceptedMirrors: Int,
        name: String = "conformance-$queryCount-$acceptedMirrors.test",
    ): CorpusReport {
        val queries = (1..queryCount).joinToString("\n\n") { i ->
            "query I\nSELECT $i FROM lake.t\n----\n$i"
        }
        val sql = """
            require ducklake

            statement ok
            ATTACH 'ducklake:{TEST_DIR}/v.db' AS lake (DATA_PATH '{TEST_DIR}/data')

            statement ok
            CREATE TABLE lake.t(v INTEGER)

            statement ok
            INSERT INTO lake.t VALUES (1)

            $queries
        """.trimIndent()
        val file = Files.writeString(root.resolve(name), sql)
        return dorisCorpusRunner(root, engine = countingEngine(acceptedMirrors)).run(listOf(file))
    }

    private fun countingEngine(maxAccepted: Int): ReplayReadEngine = object : ReplayReadEngine {
        private var accepted = 0
        override val name = "conformance-control"
        override fun connect(attachment: OracleAttachment) = Unit
        override fun accepts(sql: String): Boolean {
            if (!sql.contains("FROM lake.t") || accepted >= maxAccepted) return false
            accepted++
            return true
        }
        override fun executeQuery(sql: String): List<List<String?>> {
            val number = Regex("""SELECT\s+(\d+)\s+FROM\s+lake\.t""").find(sql)!!.groupValues[1]
            return listOf(listOf(number))
        }
        override fun close() = Unit
    }
}
