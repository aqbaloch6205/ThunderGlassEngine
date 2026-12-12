package com.thunder.glass

import android.os.Handler
import android.os.Looper
import android.os.Process
import com.thunder.glass.internal.Guard
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * The engine's shared worker team. Every mode (glass backdrop, edit mode, unlock effects, AOD, home cards)
 * sends its off-main-thread work here instead of making its own thread, so the load is spread over a few threads
 * and the main thread keeps only drawing and touch.
 *
 *  - render lane: [renderThreads] threads (cores - 1, 2..4), foreground priority. Blur, frame preparation, anything that feeds a frame.
 *  - io lane: 2 threads, background priority. Settings writes, wallpaper decode, binder calls to other apps.
 *
 * Load sharing:
 *  - Every worker measures how busy it is (share of the last [WINDOW_MS] spent running tasks).
 *  - Tasks wait in one queue per lane, so a free worker always takes the next one: no worker idles while another has a backlog.
 *  - [split] cuts one big job into slices so that no single thread has to carry more than [EngineGovernor.SPLIT_LOAD]
 *    (45%) of a frame: it learns what the job costs, then uses as many free workers as needed and joins them in sync.
 *  - When the team as a whole (or the main thread) cannot keep up, [EngineGovernor] lowers the engine frame rate one step
 *    and raises it again when things are calm, so the screen never stutters.
 *
 * Threads start on first use and end after [KEEP_ALIVE_S] idle seconds. Every task runs inside [Guard], so a bug
 * in one task is logged and can never kill a worker or the host process.
 */
internal object EnginePool {

    private const val PREFIX = "ThunderEngine"
    private const val KEEP_ALIVE_S = 20L
    private const val IO_THREADS = 2
    private const val WINDOW_NS = 500_000_000L

    val renderThreads: Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 4)

    private val mainHandler = Handler(Looper.getMainLooper())

    /** A pool thread that knows how busy it is. Only its own thread writes; anyone may read [load]. */
    private class Worker(body: Runnable, name: String) : Thread(body, name) {
        @Volatile private var windowStart = System.nanoTime()
        @Volatile private var busy = 0L
        @Volatile private var runningSince = 0L
        @Volatile private var lastLoad = 0f

        fun begin() {
            roll(System.nanoTime())
            runningSince = System.nanoTime()
        }

        fun end() {
            val now = System.nanoTime()
            busy += now - maxOf(runningSince, windowStart)
            runningSince = 0L
            roll(now)
        }

        private fun roll(now: Long) {
            val span = now - windowStart
            if (span >= WINDOW_NS) {
                lastLoad = (busy.toFloat() / span).coerceIn(0f, 1f)
                busy = 0L
                windowStart = now
            }
        }

        /** 0..1: share of the last half second this thread was running a task. */
        fun load(): Float {
            val now = System.nanoTime()
            val span = (now - windowStart).coerceAtLeast(1L)
            var used = busy
            val since = runningSince
            if (since > 0L) used += now - maxOf(since, windowStart)
            val current = (used.toFloat() / span).coerceIn(0f, 1f)
            val weight = (span.toFloat() / WINDOW_NS).coerceIn(0f, 1f)
            return lastLoad * (1f - weight) + current * weight
        }
    }

    private class Factory(
        private val lane: String,
        private val priority: Int,
        private val workers: CopyOnWriteArrayList<Worker>
    ) : ThreadFactory {
        private val count = AtomicInteger()
        override fun newThread(r: Runnable): Thread {
            lateinit var worker: Worker
            worker = Worker(Runnable {
                try {
                    try {
                        Process.setThreadPriority(priority)
                    } catch (_: Throwable) {
                    }
                    r.run()
                } finally {
                    workers.remove(worker)
                }
            }, "$PREFIX-$lane-${count.incrementAndGet()}")
            workers.add(worker)
            return worker
        }
    }

    private fun pool(size: Int, factory: ThreadFactory) = ScheduledThreadPoolExecutor(size, factory).apply {
        setKeepAliveTime(KEEP_ALIVE_S, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        setRemoveOnCancelPolicy(true)
    }

    private val renderWorkers = CopyOnWriteArrayList<Worker>()
    private val ioWorkers = CopyOnWriteArrayList<Worker>()
    private val renderPool = pool(renderThreads, Factory("render", Process.THREAD_PRIORITY_FOREGROUND, renderWorkers))
    private val ioPool = pool(IO_THREADS, Factory("io", Process.THREAD_PRIORITY_BACKGROUND, ioWorkers))

    /** What each tagged job costs in total (ms of thread time, all slices added), learned from its runs. */
    private val costMs = ConcurrentHashMap<String, Float>()

    private fun task(tag: String, block: () -> Unit) = Runnable {
        val worker = Thread.currentThread() as? Worker
        worker?.begin()
        try {
            Guard.run(tag, Unit) { block() }
        } finally {
            worker?.end()
            EngineGovernor.maybeEval()
        }
    }

    /** Work that feeds a frame. */
    fun render(tag: String, block: () -> Unit): Future<*> = renderPool.submit(task(tag, block))

    /** Work that may wait (disk, settings, binder). */
    fun io(tag: String, block: () -> Unit): Future<*> = ioPool.submit(task(tag, block))

    fun renderLater(tag: String, delayMs: Long, block: () -> Unit): Future<*> =
        renderPool.schedule(task(tag, block), delayMs, TimeUnit.MILLISECONDS)

    /** Runs [block] on the main thread (right now when already there). */
    fun main(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    fun isEngineThread(): Boolean = Thread.currentThread().name.startsWith(PREFIX)

    /** Busiest render worker, 0..1 (0 when none is running). */
    fun peakRenderLoad(): Float = renderWorkers.maxOfOrNull { it.load() } ?: 0f

    /** Render workers that could take a slice now: the idle ones and the ones not started yet. */
    fun freeRenderWorkers(): Int {
        val live = renderWorkers.toList()
        return (renderThreads - live.size) + live.count { it.load() < EngineGovernor.SPLIT_LOAD }
    }

    /**
     * Runs 0 until [count] in as many slices as the render threads: the caller takes the first slice, the pool the rest.
     * Fixed split. Prefer [split], which only uses as many threads as the job needs.
     */
    fun parallel(tag: String, count: Int, timeoutMs: Long = 24L, body: (from: Int, to: Int) -> Unit): Boolean =
        slices(tag, count, minOf(renderThreads, count), timeoutMs, body)

    /**
     * Load-aware split. It learns what [tag] costs (ms of thread time per run) and cuts the job so that every thread
     * carries at most [EngineGovernor.SPLIT_LOAD] of a frame, using the workers that are free right now. A cheap job stays on
     * the caller's thread (no hand-over cost); a heavy one is shared out and joined in sync, waiting at most [timeoutMs]
     * (a frame never waits for a slow slice: false = some slice was late, reuse the previous frame).
     */
    fun split(tag: String, count: Int, timeoutMs: Long = 24L, body: (from: Int, to: Int) -> Unit): Boolean {
        val frameMs = if (EngineFps.intervalNanos > 0L) EngineFps.intervalNanos / 1_000_000f else 16.7f
        val budgetMs = frameMs * EngineGovernor.SPLIT_LOAD
        val cost = costMs[tag] ?: 0f
        val wanted = ceil(cost / budgetMs).toInt().coerceAtLeast(1)
        val parts = minOf(wanted, freeRenderWorkers() + 1, renderThreads, count.coerceAtLeast(1))
        return slices(tag, count, parts, timeoutMs, body)
    }

    private fun slices(tag: String, count: Int, parts: Int, timeoutMs: Long, body: (Int, Int) -> Unit): Boolean {
        if (count <= 0) return true
        val n = parts.coerceIn(1, count)
        val spent = AtomicLong()
        val timed: (Int, Int) -> Unit = { from, to ->
            val started = System.nanoTime()
            try {
                body(from, to)
            } finally {
                spent.addAndGet(System.nanoTime() - started)
            }
        }
        var complete = true
        if (n <= 1 || isEngineThread()) {
            // from an engine thread everything runs here, so a task can never wait on a queue it is blocking
            Guard.run(tag, Unit) { timed(0, count) }
        } else {
            val chunk = (count + n - 1) / n
            val latch = CountDownLatch(n - 1)
            for (part in 1 until n) {
                val from = part * chunk
                val to = minOf(count, from + chunk)
                if (from >= to) {
                    latch.countDown()
                    continue
                }
                renderPool.execute(Runnable {
                    val worker = Thread.currentThread() as? Worker
                    worker?.begin()
                    try {
                        Guard.run(tag, Unit) { timed(from, to) }
                    } finally {
                        worker?.end()
                        latch.countDown()
                    }
                })
            }
            Guard.run(tag, Unit) { timed(0, minOf(count, chunk)) }
            complete = try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        if (complete) learn(tag, spent.get() / 1_000_000f)
        return complete
    }

    private fun learn(tag: String, ms: Float) {
        val old = costMs[tag]
        costMs[tag] = if (old == null) ms else old * 0.7f + ms * 0.3f
    }

    fun describe(): String {
        val fps = if (EngineFps.effective <= 0) "display rate" else "${EngineFps.effective} fps"
        return "render x$renderThreads (busiest ${(peakRenderLoad() * 100).toInt()}%), io x$IO_THREADS, $fps"
    }
}
