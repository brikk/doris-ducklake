package dev.brikk.ducklake.doris.plugin

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded, daemon, lifecycle-owned executor for dispatching JDBC statement cancellations off the
 * `ConnectorScanContext.whenCancelled` callback thread.
 *
 * `Statement.cancel()` performs blocking network I/O and must never run synchronously on the
 * engine's cancellation thread. The pool starts zero threads until a cancellation is dispatched,
 * caps concurrency and queue depth, times out idle daemon workers, and shuts down cleanly when
 * [DuckLakeConnector.close] runs.
 */
internal class DuckLakeCancelDispatcher(
    private val namePrefix: String = "ducklake-cancel",
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val executorRef = AtomicReference<ThreadPoolExecutor?>()

    /**
     * Enqueues [task] without blocking the caller. Returns false if the dispatcher is already
     * closed or its bounded queue is saturated; the caller's sticky cancellation flag remains set.
     */
    fun dispatch(task: () -> Unit): Boolean {
        if (closed.get()) {
            return false
        }
        val pool = getOrCreateExecutor() ?: return false
        return try {
            pool.execute {
                runCatching(task)
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        executorRef.getAndSet(null)?.shutdownNow()
    }

    private fun getOrCreateExecutor(): ThreadPoolExecutor? {
        val existing = executorRef.get()
        if (existing != null) {
            return existing
        }
        val created = createExecutor(namePrefix)
        if (!executorRef.compareAndSet(null, created)) {
            created.shutdownNow()
            return executorRef.get()
        }
        if (closed.get()) {
            executorRef.getAndSet(null)?.shutdownNow()
            return null
        }
        return created
    }

    companion object {
        private const val MAX_THREADS: Int = 2
        private const val MAX_QUEUE_CAPACITY: Int = 64
        private const val KEEP_ALIVE_SECONDS: Long = 10L

        /** Shared bounded daemon fallback when a provider is instantiated directly outside a connector. */
        val FALLBACK: DuckLakeCancelDispatcher = DuckLakeCancelDispatcher("ducklake-cancel-fallback")

        private fun createExecutor(namePrefix: String): ThreadPoolExecutor {
            val threadCounter = AtomicInteger(1)
            val factory = ThreadFactory { runnable ->
                Thread(runnable, "$namePrefix-${threadCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            return ThreadPoolExecutor(
                MAX_THREADS,
                MAX_THREADS,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_QUEUE_CAPACITY),
                factory,
                ThreadPoolExecutor.AbortPolicy(),
            ).apply {
                allowCoreThreadTimeOut(true)
            }
        }
    }
}
