package com.metrolist.android.performance

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * In-app performance diagnostics: frame-jank capture, memory anatomy, process CPU and
 * thread counts — all readable without shell access (HyperOS blocks logcat/dumpsys).
 *
 * Frame capture is opt-in: [startCapture] attaches a [Window.OnFrameMetricsAvailableListener]
 * to resumed activities until [stopCapture]. With capture idle the monitor costs nothing
 * beyond five no-op activity lifecycle callbacks.
 */
internal object PerformanceMonitor : Application.ActivityLifecycleCallbacks {

    private const val RING_CAPACITY = 600
    private const val USER_HZ = 100L
    private const val MAX_REASONABLE_FRAME_NS = 60_000_000_000L

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val listener =
        Window.OnFrameMetricsAvailableListener { window, metrics, dropped ->
            onFrame(window, metrics, dropped)
        }

    @Volatile
    private var contentShownElapsedMs: Long? = null

    private var resumedActivity: WeakReference<Activity>? = null
    private var attachedActivity: WeakReference<Activity>? = null

    @Volatile
    var isCapturing: Boolean = false
        private set

    @Volatile
    private var framePeriodNs = 16_666_667L

    @Volatile
    private var currentScreen: String = "unknown"

    @Volatile
    private var peakTotalPssKb = 0L

    private var lastCpuSampleWallMs = 0L
    private var lastCpuSampleCpuMs = -1L

    private val ring = LongArray(RING_CAPACITY)
    private var ringIndex = 0
    private var ringFilled = 0
    private var totalFrames = 0L
    private var jankyFrames = 0L
    private var droppedFrames = 0L
    private var maxFrameNs = 0L
    private var gpuFrames = 0L
    private var gpuTotalNs = 0L
    private var sumDrawNs = 0L
    private var sumLayoutNs = 0L
    private var sumAnimNs = 0L
    private var sumInputNs = 0L
    private var sumDelayNs = 0L
    private var sumCommandNs = 0L
    private val perActivity = LinkedHashMap<String, ActivityFrameCounters>()

    private class ActivityFrameCounters {
        var frames = 0L
        var janky = 0L
        var maxNs = 0L
    }

    fun register(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
    }

    fun markContentShown() {
        if (contentShownElapsedMs == null) {
            contentShownElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    /** Publishes the current navigation route so frames are attributed per screen. */
    fun markScreen(name: String) {
        currentScreen = name
    }

    fun startCapture() {
        if (isCapturing) return
        isCapturing = true
        resumedActivity?.get()?.let(::attachTo)
    }

    fun stopCapture() {
        if (!isCapturing) return
        isCapturing = false
        detach()
    }

    fun resetFrames() {
        synchronized(lock) {
            ring.fill(0)
            ringIndex = 0
            ringFilled = 0
            totalFrames = 0
            jankyFrames = 0
            droppedFrames = 0
            maxFrameNs = 0
            gpuFrames = 0
            gpuTotalNs = 0
            sumDrawNs = 0
            sumLayoutNs = 0
            sumAnimNs = 0
            sumInputNs = 0
            sumDelayNs = 0
            sumCommandNs = 0
            perActivity.clear()
        }
    }

    suspend fun snapshot(): PerformanceSnapshot =
        withContext(Dispatchers.IO) {
            val frames = synchronized(lock) { buildFrameStats() }
            val cpuMs = readProcessCpuMs()
            val wallMs = SystemClock.elapsedRealtime()
            val cpuPercentRecent =
                synchronized(lock) {
                    val previousWallMs = lastCpuSampleWallMs
                    val previousCpuMs = lastCpuSampleCpuMs
                    lastCpuSampleWallMs = wallMs
                    lastCpuSampleCpuMs = cpuMs
                    // Delta only between consecutive sampler ticks (≤ 5s apart); a gap means
                    // the section was closed — an average over the gap would mislead as "now".
                    if (previousWallMs > 0L && previousCpuMs >= 0L && cpuMs >= 0L &&
                        wallMs > previousWallMs && wallMs - previousWallMs <= 5_000L
                    ) {
                        (cpuMs - previousCpuMs) * 100.0 / (wallMs - previousWallMs)
                    } else {
                        -1.0
                    }
                }
            val memory = readMemoryStats()
            if (memory.totalPssKb > peakTotalPssKb) {
                peakTotalPssKb = memory.totalPssKb
            }
            PerformanceSnapshot(
                coldStartMs = contentShownElapsedMs?.let { it - Process.getStartElapsedRealtime() },
                uptimeMs = wallMs - Process.getStartElapsedRealtime(),
                cpuMs = cpuMs,
                cpuPercentRecent = cpuPercentRecent,
                threads = readThreadCount(),
                memory = memory,
                peakTotalPssKb = peakTotalPssKb,
                frames = frames,
                capturing = isCapturing,
            )
        }

    override fun onActivityResumed(activity: Activity) {
        resumedActivity = WeakReference(activity)
        if (isCapturing) attachTo(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (attachedActivity?.get() === activity) detach()
        if (resumedActivity?.get() === activity) resumedActivity = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun attachTo(activity: Activity) {
        if (attachedActivity?.get() === activity) return
        detach()
        framePeriodNs = framePeriodNsFor(activity)
        runCatching { activity.window.addOnFrameMetricsAvailableListener(listener, handler) }
            .onSuccess { attachedActivity = WeakReference(activity) }
    }

    private fun detach() {
        attachedActivity?.get()?.let { activity ->
            runCatching { activity.window.removeOnFrameMetricsAvailableListener(listener) }
        }
        attachedActivity = null
    }

    private fun onFrame(
        window: Window,
        metrics: FrameMetrics,
        droppedCount: Int,
    ) {
        val total = saneMetric(metrics, FrameMetrics.TOTAL_DURATION)
        // Jank = frame work longer than one refresh period. The platform DEADLINE metric
        // reports a far more generous budget than the vsync period on some devices (it
        // yielded 0% janky on a device with p90 = 18 ms), so the period test is the truth.
        val isJanky = total > framePeriodNs
        val route = currentScreen
        val name = if (route != "unknown") route else (window.context as? Activity)?.javaClass?.simpleName ?: "unknown"
        synchronized(lock) {
            ring[ringIndex] = total
            ringIndex = (ringIndex + 1) % RING_CAPACITY
            if (ringFilled < RING_CAPACITY) ringFilled++
            totalFrames++
            if (isJanky) jankyFrames++
            if (droppedCount > 0) droppedFrames += droppedCount.toLong()
            if (total > maxFrameNs) maxFrameNs = total
            sumDrawNs += saneMetric(metrics, FrameMetrics.DRAW_DURATION)
            sumLayoutNs += saneMetric(metrics, FrameMetrics.LAYOUT_MEASURE_DURATION)
            sumAnimNs += saneMetric(metrics, FrameMetrics.ANIMATION_DURATION)
            sumInputNs += saneMetric(metrics, FrameMetrics.INPUT_HANDLING_DURATION)
            sumDelayNs += saneMetric(metrics, FrameMetrics.UNKNOWN_DELAY_DURATION)
            sumCommandNs += saneMetric(metrics, FrameMetrics.COMMAND_ISSUE_DURATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val gpu = saneMetric(metrics, FrameMetrics.GPU_DURATION)
                if (gpu > 0) {
                    gpuFrames++
                    gpuTotalNs += gpu
                }
            }
            val counters = perActivity.getOrPut(name) { ActivityFrameCounters() }
            counters.frames++
            if (isJanky) counters.janky++
            if (total > counters.maxNs) counters.maxNs = total
        }
    }

    private fun saneMetric(
        metrics: FrameMetrics,
        index: Int,
    ): Long {
        val value = metrics.getMetric(index)
        return if (value in 0L..MAX_REASONABLE_FRAME_NS) value else 0L
    }

    private fun framePeriodNsFor(activity: Activity): Long {
        val refreshRate = refreshRateOf(activity).takeIf { it > 0f } ?: 60f
        return (1_000_000_000.0 / refreshRate).toLong()
    }

    @Suppress("DEPRECATION")
    private fun refreshRateOf(activity: Activity): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.refreshRate ?: 60f
        } else {
            activity.windowManager.defaultDisplay.refreshRate
        }

    private fun buildFrameStats(): FrameStats? {
        if (totalFrames == 0L) return null
        val recent = ring.copyOf(ringFilled)
        recent.sort()
        fun percentile(percent: Int): Long = recent[(percent * (recent.size - 1)) / 100]
        val activityStats =
            perActivity.entries
                .sortedByDescending { it.value.frames }
                .take(8)
                .map { (name, counters) -> ActivityFrameStats(name, counters.frames, counters.janky, counters.maxNs) }
        return FrameStats(
            frames = totalFrames,
            janky = jankyFrames,
            dropped = droppedFrames,
            p50Ns = percentile(50),
            p90Ns = percentile(90),
            p95Ns = percentile(95),
            p99Ns = percentile(99),
            maxNs = maxFrameNs,
            avgDrawNs = sumDrawNs / totalFrames,
            avgLayoutNs = sumLayoutNs / totalFrames,
            avgAnimNs = sumAnimNs / totalFrames,
            avgInputNs = sumInputNs / totalFrames,
            avgDelayNs = sumDelayNs / totalFrames,
            avgCommandNs = sumCommandNs / totalFrames,
            gpuAvgNs = if (gpuFrames > 0) gpuTotalNs / gpuFrames else 0L,
            perActivity = activityStats,
        )
    }

    private fun readProcessCpuMs(): Long =
        runCatching {
            val stat = File("/proc/self/stat").readText()
            val rest = stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')
            // After "comm": index 0 is field 3 (state); utime is field 14, stime field 15.
            val utime = rest[11].toLong()
            val stime = rest[12].toLong()
            (utime + stime) * 1000L / USER_HZ
        }.getOrNull() ?: -1L

    private fun readThreadCount(): Int = File("/proc/self/task").list()?.size ?: Thread.activeCount()

    private fun readMemoryStats(): MemoryStats {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        return MemoryStats(
            totalPssKb = info.totalPss.toLong(),
            javaUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
            javaMaxBytes = runtime.maxMemory(),
            nativeAllocBytes = Debug.getNativeHeapAllocatedSize(),
            nativeSizeBytes = Debug.getNativeHeapSize(),
            codeKb = summaryKb(info, "summary.code"),
            graphicsKb = summaryKb(info, "summary.graphics"),
            stackKb = summaryKb(info, "summary.stack"),
            privateOtherKb = summaryKb(info, "summary.private-other"),
            systemKb = summaryKb(info, "summary.system"),
        )
    }

    private fun summaryKb(
        info: Debug.MemoryInfo,
        stat: String,
    ): Long = info.getMemoryStat(stat)?.toLongOrNull() ?: 0L
}

internal data class PerformanceSnapshot(
    val coldStartMs: Long?,
    val uptimeMs: Long,
    val cpuMs: Long,
    val cpuPercentRecent: Double,
    val threads: Int,
    val memory: MemoryStats,
    val peakTotalPssKb: Long,
    val frames: FrameStats?,
    val capturing: Boolean,
)

internal data class MemoryStats(
    val totalPssKb: Long,
    val javaUsedBytes: Long,
    val javaMaxBytes: Long,
    val nativeAllocBytes: Long,
    val nativeSizeBytes: Long,
    val codeKb: Long,
    val graphicsKb: Long,
    val stackKb: Long,
    val privateOtherKb: Long,
    val systemKb: Long,
)

internal data class FrameStats(
    val frames: Long,
    val janky: Long,
    val dropped: Long,
    val p50Ns: Long,
    val p90Ns: Long,
    val p95Ns: Long,
    val p99Ns: Long,
    val maxNs: Long,
    val avgDrawNs: Long,
    val avgLayoutNs: Long,
    val avgAnimNs: Long,
    val avgInputNs: Long,
    val avgDelayNs: Long,
    val avgCommandNs: Long,
    val gpuAvgNs: Long,
    val perActivity: List<ActivityFrameStats>,
)

internal data class ActivityFrameStats(
    val name: String,
    val frames: Long,
    val janky: Long,
    val maxNs: Long,
)
