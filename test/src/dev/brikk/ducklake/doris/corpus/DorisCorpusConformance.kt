package dev.brikk.ducklake.doris.corpus

import dev.brikk.ducklake.corpus.CorpusReport
import org.assertj.core.api.Assertions.assertThat

/**
 * Engine mirror-coverage thresholds and conformance assertions for [DorisCorpusReplayTest].
 *
 * General Doris conformance runs require a meaningful positive count of successful Doris engine
 * mirrors ([CorpusReport.totalMirrorPasses], never oracle-only pass totals), while selective
 * file-list and custom directory runs preserve their focused scope with a positive mirror floor.
 */
internal object DorisCorpusConformance {
    internal const val DEFAULT_DIRS: String = "general,catalog,time_travel,view"
    private val DEFAULT_STARTER_DIR_SET: Set<String> =
        DEFAULT_DIRS.split(',').map { it.trim() }.toSet()

    internal const val FULL_CORPUS_MIN_MIRROR_PASSES: Int = 100
    internal const val STARTER_CORPUS_MIN_MIRROR_PASSES: Int = 10
    internal const val SELECTIVE_MIN_MIRROR_PASSES: Int = 1
    internal const val MAX_FAILURES_SHOWN: Int = 40

    internal fun minimumMirrorPasses(filesProp: String?, dirsProp: String?): Int {
        if (filesProp != null) {
            return SELECTIVE_MIN_MIRROR_PASSES
        }
        val normalized = dirsProp?.trim().orEmpty().ifEmpty { DEFAULT_DIRS }
        if (normalized == "all") {
            return FULL_CORPUS_MIN_MIRROR_PASSES
        }
        val dirs = normalized.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return if (dirs.toSet() == DEFAULT_STARTER_DIR_SET) {
            STARTER_CORPUS_MIN_MIRROR_PASSES
        } else {
            SELECTIVE_MIN_MIRROR_PASSES
        }
    }

    internal fun assertConforming(
        report: CorpusReport,
        filesProp: String?,
        dirsProp: String?,
        maxFailuresShown: Int = MAX_FAILURES_SHOWN,
    ) {
        assertThat(report.failures)
            .withFailMessage { "doris corpus-mirror failures:\n" + report.summary(maxFailures = maxFailuresShown) }
            .isEmpty()
        assertThat(report.crashes)
            .withFailMessage { "harness crashes:\n" + report.summary(maxFailures = maxFailuresShown) }
            .isEmpty()
        report.requireMirrorPasses(minimumMirrorPasses(filesProp, dirsProp))
    }
}
