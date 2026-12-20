package com.metrolist.android.performance

import android.app.Activity
import android.app.Application
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.view.FrameMetrics
import android.view.Window
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    private const val SERIES_INTERVAL_MS = 1_000L
    private const val MAX_CAPTURE_MS = 15L * 60L * 1_000L
    private const val REPORT_FILE_NAME = "Metrolist-perf-report.txt"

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

    private var appContext: Context? = null
    private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var seriesJob: Job? = null
    private val series = mutableListOf<String>()
    private var captureStartedAtMs = 0L

    @Volatile
    var lastReportPath: String? = null
        private set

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
        appContext = application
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
        lastReportPath = null
        captureStartedAtMs = SystemClock.elapsedRealtime()
        seriesJob?.cancel()
        synchronized(lock) { series.clear() }
        captureScope.launch { deleteReportFile() }
        resumedActivity?.get()?.let(::attachTo)
        seriesJob = captureScope.launch {
            while (isCapturing) {
                delay(SERIES_INTERVAL_MS)
                if (!isCapturing) break
                val sample = snapshot()
                val elapsedSec = (SystemClock.elapsedRealtime() - captureStartedAtMs) / 1000L
                synchronized(lock) { series.add(formatSeriesLine(elapsedSec, sample)) }
                if (SystemClock.elapsedRealtime() - captureStartedAtMs >= MAX_CAPTURE_MS) {
                    stopCapture()
                    break
                }
            }
        }
    }

    fun stopCapture() {
        if (!isCapturing) return
        isCapturing = false
        detach()
        captureScope.launch {
            val finalSnapshot = snapshot()
            val lines = synchronized(lock) { series.toList() }
            lastReportPath = saveReportFile(buildReport(finalSnapshot, lines))
        }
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
                    // Delta only between consecutive samples 0.5–5s apart: the UI ticker and the
                    // capture loop both sample (interleaved sub-second deltas would report
                    // absurd rates), and a longer gap means a pause — not a live "now".
                    if (previousWallMs > 0L && previousCpuMs >= 0L && cpuMs >= 0L &&
                        wallMs > previousWallMs && wallMs - previousWallMs in 500L..5_000L
                    ) {
                        (cpuMs - previousCpuMs) * 100.0 / (wallMs - previousWallMs)
                    } else {
                        -1.0
                    }
                }
            // Track the panel's current mode while capturing: the refresh rate read once at
            // Start can be a low idle mode, and the jank budget must match what the screen
            // actually runs under load (60 vs 120 Hz halves the frame budget).
            if (isCapturing) {
                resumedActivity?.get()?.let { activity -> framePeriodNs = framePeriodNsFor(activity) }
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

    private fun formatSeriesLine(
        elapsedSec: Long,
        sample: PerformanceSnapshot,
    ): String {
        val frames = sample.frames
        val cpuNow =
            if (sample.cpuPercentRecent >= 0.0) {
                String.format(Locale.US, "%.1f", sample.cpuPercentRecent)
            } else {
                "-"
            }
        val cpuCum = if (sample.uptimeMs > 0) sample.cpuMs * 100.0 / sample.uptimeMs else 0.0
        val base =
            String.format(
                Locale.US,
                "t=%ds route=%s cpuNow=%s%% cpuCum=%.1f%% pss=%dMB peak=%dMB threads=%d",
                elapsedSec,
                currentScreen,
                cpuNow,
                cpuCum,
                sample.memory.totalPssKb / 1024,
                sample.peakTotalPssKb / 1024,
                sample.threads,
            )
        if (frames == null) return "$base frames=-"
        return String.format(
            Locale.US,
            "%s frames=%d janky=%s p50=%s p90=%s max=%s dropped=%d",
            base,
            frames.frames,
            percentText(frames.janky, frames.frames),
            msText(frames.p50Ns),
            msText(frames.p90Ns),
            msText(frames.maxNs),
            frames.dropped,
        )
    }

    private fun percentText(
        part: Long,
        whole: Long,
    ): String =
        if (whole <= 0L) {
            "0.0%"
        } else {
            String.format(Locale.US, "%.1f%%", part * 100.0 / whole)
        }

    private fun msText(ns: Long): String = String.format(Locale.US, "%.1f", ns / 1_000_000.0)

    private fun formatUptimeMs(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> String.format(Locale.US, "%dh %dm", hours, minutes)
            minutes > 0 -> String.format(Locale.US, "%dm %ds", minutes, seconds)
            else -> String.format(Locale.US, "%ds", seconds)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildReport(
        final: PerformanceSnapshot,
        seriesLines: List<String>,
    ): String {
        val generated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val versionName =
            appContext?.let { ctx ->
                runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
            } ?: "-"
        val durationSec = (SystemClock.elapsedRealtime() - captureStartedAtMs) / 1000L
        val memory = final.memory
        val frames = final.frames
        val cpuNowText =
            if (final.cpuPercentRecent >= 0.0) {
                String.format(Locale.US, "%.1f%%", final.cpuPercentRecent)
            } else {
                "n/a"
            }
        return buildString {
            appendLine("Metrolist performance report")
            appendLine("Generated: $generated")
            appendLine("App: $versionName · Device: ${Build.MANUFACTURER} ${Build.MODEL} · API ${Build.VERSION.SDK_INT}")
            appendLine(
                "Capture: ${durationSec}s · samples: ${seriesLines.size} · " +
                    "frame budget ${msText(framePeriodNs)} ms (panel refresh at last sample)",
            )
            appendLine()
            appendLine("-- Final state --")
            appendLine("Cold start: ${final.coldStartMs?.let { "$it ms" } ?: "n/a"} · uptime: ${formatUptimeMs(final.uptimeMs)}")
            appendLine(
                "CPU: ${String.format(Locale.US, "%.1f", final.cpuMs / 1000.0)}s " +
                    "(${String.format(Locale.US, "%.1f", if (final.uptimeMs > 0) final.cpuMs * 100.0 / final.uptimeMs else 0.0)}% of uptime), last-second $cpuNowText",
            )
            appendLine("Threads: ${final.threads}")
            appendLine(
                "Memory: total ${memory.totalPssKb / 1024} MB (peak ${final.peakTotalPssKb / 1024} MB) · " +
                    "java ${memory.javaUsedBytes / (1024 * 1024)}/${memory.javaMaxBytes / (1024 * 1024)} MB · " +
                    "native ${memory.nativeAllocBytes / (1024 * 1024)}/${memory.nativeSizeBytes / (1024 * 1024)} MB · " +
                    "code ${memory.codeKb / 1024} MB · graphics ${memory.graphicsKb / 1024} MB · " +
                    "stack ${memory.stackKb / 1024} MB · private-other ${memory.privateOtherKb / 1024} MB · " +
                    "system ${memory.systemKb / 1024} MB",
            )
            if (frames != null) {
                appendLine("Frames: ${frames.frames} · janky ${frames.janky} (${percentText(frames.janky, frames.frames)}) · dropped ${frames.dropped}")
                appendLine(
                    "Frame time ms: p50 ${msText(frames.p50Ns)} p90 ${msText(frames.p90Ns)} " +
                        "p95 ${msText(frames.p95Ns)} p99 ${msText(frames.p99Ns)} max ${msText(frames.maxNs)}",
                )
                appendLine(
                    "Average ms: draw ${msText(frames.avgDrawNs)} layout ${msText(frames.avgLayoutNs)} " +
                        "anim ${msText(frames.avgAnimNs)} input ${msText(frames.avgInputNs)} " +
                        "delay ${msText(frames.avgDelayNs)} command ${msText(frames.avgCommandNs)} " +
                        "gpu ${msText(frames.gpuAvgNs)}",
                )
                if (frames.perActivity.isNotEmpty()) {
                    appendLine("By screen:")
                    frames.perActivity.forEach { activity ->
                        appendLine(
                            "  ${activity.name}: ${activity.frames} frames · " +
                                "${percentText(activity.janky, activity.frames)} janky · max ${msText(activity.maxNs)} ms",
                        )
                    }
                }
            } else {
                appendLine("Frames: none captured")
            }
            appendLine()
            appendLine("-- 1s series (capturing while using the app normally) --")
            seriesLines.forEach { appendLine(it) }
        }
    }

    private fun deleteReportFile() {
        val context = appContext ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val projection = arrayOf(MediaStore.MediaColumns._ID)
                val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=?"
                resolver
                    .query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, arrayOf(REPORT_FILE_NAME), null)
                    ?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getLong(0)
                            resolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null)
                        }
                    }
            } else {
                File(context.getExternalFilesDir(null) ?: context.filesDir, REPORT_FILE_NAME).delete()
            }
        }
    }

    private fun saveReportFile(text: String): String? {
        val context = appContext ?: return null
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                deleteReportFile()
                val resolver = context.contentResolver
                val values =
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, REPORT_FILE_NAME)
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { out -> out.write(text.toByteArray(Charsets.UTF_8)) } ?: return null
                "Downloads/$REPORT_FILE_NAME"
            } else {
                val file = File(context.getExternalFilesDir(null) ?: context.filesDir, REPORT_FILE_NAME)
                file.writeText(text)
                file.absolutePath
            }
        }.getOrNull()
    }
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
