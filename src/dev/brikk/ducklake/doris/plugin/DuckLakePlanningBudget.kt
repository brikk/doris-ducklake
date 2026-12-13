package dev.brikk.ducklake.doris.plugin

import dev.brikk.ducklake.catalog.DucklakeReadSessionControl
import org.apache.doris.connector.spi.DorisConnectorException
import org.apache.doris.connector.spi.scan.ConnectorScanContext
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-call accounting for pages, data files, partition values, aggregate path/metadata UTF-8 bytes,
 * work units, monotonic wall-clock deadline, and cancellation state during scan planning.
 *
 * Exhausting any allowance fails closed with [DorisConnectorException]; cancellation or thread
 * interruption fails with [CancellationException].
 */
internal class DuckLakePlanningBudget(
    val limits: DuckLakePlanningLimits,
    private val scanContext: ConnectorScanContext? = null,
    private val control: DucklakeReadSessionControl? = null,
    private val cancelledFlag: AtomicBoolean? = null,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private val deadlineNanos: Long = nanoClock() + TimeUnit.MILLISECONDS.toNanos(limits.timeoutMillis)

    var pagesUsed: Int = 0
        private set
    var dataFilesUsed: Int = 0
        private set
    var partitionValuesUsed: Int = 0
        private set
    var pathBytesUsed: Long = 0L
        private set
    var workUnitsUsed: Long = 0L
        private set

    fun isExpired(): Boolean = nanoClock() - deadlineNanos >= 0L

    fun checkActive() {
        scanContext?.checkCancelled()
        val cancelled = cancelledFlag?.get() == true || control?.isCancelled == true
        if (cancelled || Thread.currentThread().isInterrupted) {
            val reason = if (cancelled) "cancelled" else "interrupted"
            throw CancellationException("DuckLake scan planning was $reason")
        }
        if (isExpired()) {
            throw DorisConnectorException(
                "DuckLake scan planning exceeded timeout (${limits.timeoutMillis}ms)",
            )
        }
    }

    fun chargePage() {
        checkActive()
        pagesUsed += 1
        if (pagesUsed > limits.maxPages) {
            throw DorisConnectorException(
                "DuckLake scan planning exceeded max planning pages limit (${limits.maxPages})",
            )
        }
    }

    fun chargeDataFile() {
        dataFilesUsed += 1
        if (dataFilesUsed > limits.maxDataFiles) {
            throw DorisConnectorException(
                "DuckLake scan planning exceeded max data files limit (${limits.maxDataFiles})",
            )
        }
    }

    fun chargePartitionValue() {
        partitionValuesUsed += 1
        if (partitionValuesUsed > limits.maxPartitionValues) {
            throw DorisConnectorException(
                "DuckLake scan planning exceeded max partition values limit (${limits.maxPartitionValues})",
            )
        }
    }

    fun chargeWork(units: Long) {
        require(units >= 0L) { "Planning work units must be nonnegative: $units" }
        val next = saturatingAdd(workUnitsUsed, units)
        if (next > limits.maxWorkUnits) {
            throw DorisConnectorException(
                "DuckLake scan planning exceeded max planning work units limit (${limits.maxWorkUnits})",
            )
        }
        workUnitsUsed = next
    }

    fun chargeText(text: String?) {
        if (text.isNullOrEmpty()) {
            return
        }
        val next = saturatingAdd(pathBytesUsed, utf8ByteLength(text))
        if (next > limits.maxPathBytes) {
            throw DorisConnectorException(
                "DuckLake scan planning exceeded max path/metadata bytes limit (${limits.maxPathBytes})",
            )
        }
        pathBytesUsed = next
    }

    companion object {
        private fun saturatingAdd(current: Long, delta: Long): Long =
            if (Long.MAX_VALUE - current < delta) Long.MAX_VALUE else current + delta

        internal fun utf8ByteLength(text: String): Long {
            var bytes = 0L
            var index = 0
            while (index < text.length) {
                val ch = text[index]
                when {
                    ch.code < 0x80 -> bytes += 1L
                    ch.code < 0x800 -> bytes += 2L
                    isSurrogatePairAt(text, index, ch) -> {
                        bytes += 4L
                        index++
                    }
                    else -> bytes += 3L
                }
                index++
            }
            return bytes
        }

        private fun isSurrogatePairAt(text: String, index: Int, ch: Char): Boolean =
            Character.isHighSurrogate(ch) &&
                index + 1 < text.length &&
                Character.isLowSurrogate(text[index + 1])
    }
}
