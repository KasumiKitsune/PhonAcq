package com.example.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared bounded parallel worker pool for CPU-bound audio DSP, PCM scanning/normalization,
 * slicing, and quality evaluation across export and batch-import pipelines.
 *
 * - CPU-bound DSP / PCM pool is sized to `availableProcessors().coerceIn(2, 6)` to match
 *   `CorpusPhonologyAnalyzer` and `AcousticAnalyzer`.
 * - Compressed audio transcoding (`MediaCodec` on Android, OS codecs / `ffmpeg` on Desktop)
 *   is separately capped at `availableProcessors().coerceIn(2, 3)` permits via
 *   [withCompressedTranscodePermit] so device hardware/software codec slots are never exhausted.
 * - Automatically falls back to sequential execution when the batch has fewer than
 *   [MIN_PARALLEL_BATCH_SIZE] items, the device has only 1 CPU core, or execution is already
 *   inside a worker thread (preventing nested-pool deadlocks).
 */
object AudioBatchWorkerPool {

    const val MIN_PARALLEL_BATCH_SIZE = 4

    val cpuWorkerCount: Int by lazy {
        Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    }

    val codecWorkerCount: Int by lazy {
        Runtime.getRuntime().availableProcessors().coerceIn(2, 3)
    }

    private val workerThreadIndex = AtomicInteger(1)

    private val cpuExecutor: ExecutorService by lazy {
        Executors.newFixedThreadPool(cpuWorkerCount) { runnable ->
            Thread(runnable, "PhonAcq-Audio-Worker-${workerThreadIndex.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    }

    private val cpuDispatcher by lazy {
        cpuExecutor.asCoroutineDispatcher()
    }

    private val inWorkerThread = ThreadLocal.withInitial { false }

    private val defaultCodecSemaphore: Semaphore by lazy {
        Semaphore(codecWorkerCount, true)
    }

    @Volatile
    private var codecSemaphoreOverride: Semaphore? = null

    @Volatile
    internal var workerCountOverrideForTesting: Int? = null

    private val activeCpuWorkers = AtomicInteger(0)
    private val peakCpuWorkers = AtomicInteger(0)
    private val activeCompressedTranscodes = AtomicInteger(0)
    private val peakCompressedTranscodes = AtomicInteger(0)

    internal fun setCodecWorkerCountForTesting(count: Int?) {
        codecSemaphoreOverride = count?.let { Semaphore(it.coerceAtLeast(1), true) }
    }

    internal fun resetConcurrencyMetricsForTesting() {
        peakCpuWorkers.set(activeCpuWorkers.get())
        peakCompressedTranscodes.set(activeCompressedTranscodes.get())
    }

    internal fun peakCpuConcurrencyForTesting(): Int = peakCpuWorkers.get()

    internal fun peakCompressedTranscodeConcurrencyForTesting(): Int = peakCompressedTranscodes.get()

    internal fun effectiveCpuWorkerCount(): Int {
        workerCountOverrideForTesting?.let { return it.coerceAtLeast(1) }
        val cores = Runtime.getRuntime().availableProcessors()
        return if (cores <= 1) 1 else cpuWorkerCount
    }

    /**
     * Guards compressed audio transcoding (Android `MediaCodec` or Desktop OS codec / `ffmpeg`)
     * with a lower concurrency cap (`2..3`) independent of the larger CPU/PCM worker pool.
     */
    fun <T> withCompressedTranscodePermit(block: () -> T): T {
        val sem = codecSemaphoreOverride ?: defaultCodecSemaphore
        try {
            sem.acquire()
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ie
        }
        val active = activeCompressedTranscodes.incrementAndGet()
        peakCompressedTranscodes.accumulateAndGet(active, ::maxOf)
        return try {
            block()
        } finally {
            activeCompressedTranscodes.decrementAndGet()
            sem.release()
        }
    }

    /**
     * Maps [items] in parallel across the bounded CPU worker pool from synchronous/blocking callers
     * (e.g. ZIP / `.teproj` / Praat Collection exporters) and returns results in exact original
     * input order.
     */
    fun <T, R> mapOrderedBlocking(
        items: List<T>,
        minParallelBatchSize: Int = MIN_PARALLEL_BATCH_SIZE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        transform: (index: Int, item: T) -> R
    ): List<R> {
        if (items.isEmpty()) return emptyList()

        val workers = effectiveCpuWorkerCount()
        if (inWorkerThread.get() == true || items.size < minParallelBatchSize || workers <= 1) {
            val sequential = ArrayList<R>(items.size)
            for (idx in items.indices) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw InterruptedException("AudioBatchWorkerPool blocking batch cancelled")
                }
                sequential.add(transform(idx, items[idx]))
            }
            return sequential
        }

        val batchCancelled = AtomicBoolean(false)
        val extraLimiter = if (workers < cpuWorkerCount) Semaphore(workers, true) else null
        val futures = ArrayList<Future<R>>(items.size)

        try {
            for (idx in items.indices) {
                val item = items[idx]
                futures.add(
                    cpuExecutor.submit<R> {
                        if (batchCancelled.get() || isCancelled() || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("AudioBatchWorkerPool worker cancelled")
                        }
                        extraLimiter?.acquire()
                        val prevInWorker = inWorkerThread.get()
                        inWorkerThread.set(true)
                        val active = activeCpuWorkers.incrementAndGet()
                        peakCpuWorkers.accumulateAndGet(active, ::maxOf)
                        try {
                            if (batchCancelled.get() || isCancelled() || Thread.currentThread().isInterrupted) {
                                throw InterruptedException("AudioBatchWorkerPool worker cancelled")
                            }
                            transform(idx, item)
                        } finally {
                            activeCpuWorkers.decrementAndGet()
                            inWorkerThread.set(prevInWorker)
                            extraLimiter?.release()
                        }
                    }
                )
            }

            val results = ArrayList<R>(items.size)
            for (future in futures) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    batchCancelled.set(true)
                    throw InterruptedException("AudioBatchWorkerPool blocking batch cancelled")
                }
                results.add(future.get())
            }
            return results
        } catch (ie: InterruptedException) {
            batchCancelled.set(true)
            for (f in futures) f.cancel(true)
            Thread.currentThread().interrupt()
            throw ie
        } catch (ce: CancellationException) {
            batchCancelled.set(true)
            for (f in futures) f.cancel(true)
            throw ce
        } catch (ee: ExecutionException) {
            batchCancelled.set(true)
            for (f in futures) f.cancel(true)
            when (val cause = ee.cause) {
                is InterruptedException -> {
                    Thread.currentThread().interrupt()
                    throw cause
                }
                is CancellationException -> throw cause
                is RuntimeException -> throw cause
                is Error -> throw cause
                else -> throw RuntimeException(cause ?: ee)
            }
        } catch (t: Throwable) {
            batchCancelled.set(true)
            for (f in futures) f.cancel(true)
            throw t
        }
    }

    /**
     * Maps [items] in parallel across the bounded CPU worker pool from suspending callers
     * (e.g. `SmartImportEngine.executeImportPlan` and `ZipUtility.importProjectArchiveZip`),
     * honoring cooperative coroutine cancellation (`ensureActive` + `runInterruptible`) and
     * returning results in exact original input order.
     */
    suspend fun <T, R> mapOrderedSuspend(
        items: List<T>,
        minParallelBatchSize: Int = MIN_PARALLEL_BATCH_SIZE,
        transform: (index: Int, item: T) -> R
    ): List<R> {
        currentCoroutineContext().ensureActive()
        if (items.isEmpty()) return emptyList()

        val workers = effectiveCpuWorkerCount()
        if (inWorkerThread.get() == true || items.size < minParallelBatchSize || workers <= 1) {
            val sequential = ArrayList<R>(items.size)
            for (idx in items.indices) {
                currentCoroutineContext().ensureActive()
                sequential.add(transform(idx, items[idx]))
            }
            return sequential
        }

        val batchCancelled = AtomicBoolean(false)
        val extraLimiter = if (workers < cpuWorkerCount) Semaphore(workers, true) else null

        return coroutineScope {
            val deferreds = items.mapIndexed { idx, item ->
                async(cpuDispatcher) {
                    currentCoroutineContext().ensureActive()
                    if (batchCancelled.get()) {
                        throw CancellationException("AudioBatchWorkerPool suspend batch cancelled")
                    }
                    runInterruptible {
                        if (batchCancelled.get() || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("AudioBatchWorkerPool worker cancelled")
                        }
                        extraLimiter?.acquire()
                        val prevInWorker = inWorkerThread.get()
                        inWorkerThread.set(true)
                        val active = activeCpuWorkers.incrementAndGet()
                        peakCpuWorkers.accumulateAndGet(active, ::maxOf)
                        try {
                            if (batchCancelled.get() || Thread.currentThread().isInterrupted) {
                                throw InterruptedException("AudioBatchWorkerPool worker cancelled")
                            }
                            transform(idx, item)
                        } finally {
                            activeCpuWorkers.decrementAndGet()
                            inWorkerThread.set(prevInWorker)
                            extraLimiter?.release()
                        }
                    }
                }
            }

            try {
                deferreds.awaitAll()
            } catch (t: Throwable) {
                batchCancelled.set(true)
                for (d in deferreds) {
                    d.cancel()
                }
                throw t
            }
        }
    }
}
