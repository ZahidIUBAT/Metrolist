@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.android.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.metrolist.android.performance.FrameStats
import com.metrolist.android.performance.PerformanceMonitor
import com.metrolist.android.performance.PerformanceSnapshot
import com.metrolist.shared.ui.icons.MetrolistIcons
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Devtools section with live process diagnostics: frame-jank capture, memory anatomy,
 * cold start, CPU time and thread count. Labels are intentionally hardcoded English —
 * this is a developer screen and the string catalogs stay untouched.
 *
 * The 1s sampler runs only while the section is expanded; frame capture itself is
 * opt-in via [PerformanceMonitor.startCapture] and app-wide until stopped.
 */
@Composable
internal fun PerformanceSection() {
    var expanded by remember { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf<PerformanceSnapshot?>(null) }
    var capturing by remember { mutableStateOf(PerformanceMonitor.isCapturing) }
    var reportPath by remember { mutableStateOf(PerformanceMonitor.lastReportPath) }

    LaunchedEffect(expanded) {
        if (!expanded) return@LaunchedEffect
        while (true) {
            snapshot = PerformanceMonitor.snapshot()
            capturing = PerformanceMonitor.isCapturing
            reportPath = PerformanceMonitor.lastReportPath
            delay(1_000)
        }
    }

    SettingsSubScreenGroup(title = "Performance", description = "Frame, memory and CPU diagnostics for this build.") {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Live metrics & frame capture", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (expanded) "Hide diagnostics" else "Show cold start, memory, CPU and jank",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        MetrolistIcons.Outlined.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier.rotate(if (expanded) 90f else 0f),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (expanded) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val current = snapshot
                    if (current == null) {
                        Text(
                            "Waiting for first sample…",
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        PerformanceDetails(
                            snapshot = current,
                            capturing = capturing,
                            reportPath = reportPath,
                            onStart = {
                                PerformanceMonitor.startCapture()
                                capturing = true
                            },
                            onStop = {
                                PerformanceMonitor.stopCapture()
                                capturing = false
                            },
                            onReset = { PerformanceMonitor.resetFrames() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PerformanceDetails(
    snapshot: PerformanceSnapshot,
    capturing: Boolean,
    reportPath: String?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit,
) {
    val memory = snapshot.memory
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel("Process")
        PerfLine("Cold start (content ready)", snapshot.coldStartMs?.let { "$it ms" } ?: "not measured yet")
        PerfLine("Uptime", formatUptime(snapshot.uptimeMs))
        PerfLine(
            "CPU used",
            if (snapshot.cpuMs >= 0) {
                formatCpu(snapshot.cpuMs, snapshot.uptimeMs, snapshot.cpuPercentRecent)
            } else {
                "—"
            },
        )
        PerfLine("Threads", snapshot.threads.toString())

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SectionLabel("Memory")
        val peakPssSuffix =
            if (snapshot.peakTotalPssKb > memory.totalPssKb) {
                " · peak ${kbToMb(snapshot.peakTotalPssKb)} MB"
            } else {
                ""
            }
        PerfLine("Total PSS", "${kbToMb(memory.totalPssKb)} MB$peakPssSuffix")
        PerfLine("Java heap (used / max)", "${bytesToMb(memory.javaUsedBytes)} / ${bytesToMb(memory.javaMaxBytes)} MB")
        PerfLine("Native heap (used / size)", "${bytesToMb(memory.nativeAllocBytes)} / ${bytesToMb(memory.nativeSizeBytes)} MB")
        PerfLine("Code", "${kbToMb(memory.codeKb)} MB")
        PerfLine("Graphics", "${kbToMb(memory.graphicsKb)} MB")
        PerfLine("Stack", "${kbToMb(memory.stackKb)} MB")
        PerfLine("Private other", "${kbToMb(memory.privateOtherKb)} MB")
        PerfLine("System", "${kbToMb(memory.systemKb)} MB")

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SectionLabel("Frames")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onStart, enabled = !capturing) { Text("Start capture") }
            TextButton(onClick = onStop, enabled = capturing) { Text("Stop") }
            TextButton(onClick = onReset) { Text("Reset") }
        }
        if (capturing) {
            Text(
                "Recording 1s series — report saves to Downloads on Stop (auto after 15 min).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (reportPath != null) {
            Text(
                "Report saved: $reportPath",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val frames = snapshot.frames
        if (frames == null) {
            Text(
                if (capturing) "Capturing… frames will appear while you use the app." else "No frames yet — start a capture, use the app, then come back.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            FrameDetails(frames, capturing)
        }
    }
}

@Composable
private fun FrameDetails(
    frames: FrameStats,
    capturing: Boolean,
) {
    val status = if (capturing) "Capturing… ${frames.frames} frames" else "${frames.frames} frames captured"
    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    PerfLine("Janky", "${frames.janky} (${percent(frames.janky, frames.frames)}) · dropped ${frames.dropped}")
    PerfLine("Recent frame time", "p50 ${nsMs(frames.p50Ns)} · p90 ${nsMs(frames.p90Ns)} · p95 ${nsMs(frames.p95Ns)} · p99 ${nsMs(frames.p99Ns)} ms")
    PerfLine("Slowest frame", "${nsMs(frames.maxNs)} ms")
    PerfLine(
        "Average by phase",
        "draw ${nsMs(frames.avgDrawNs)} · layout ${nsMs(frames.avgLayoutNs)} · anim ${nsMs(frames.avgAnimNs)} · input ${nsMs(frames.avgInputNs)} ms",
    )
    PerfLine("Avg delay / command", "${nsMs(frames.avgDelayNs)} / ${nsMs(frames.avgCommandNs)} ms")
    if (frames.gpuAvgNs > 0) {
        PerfLine("GPU average", "${nsMs(frames.gpuAvgNs)} ms")
    }
    if (frames.perActivity.isNotEmpty()) {
        SectionLabel("By screen")
        frames.perActivity.forEach { activity ->
            Text(
                "${activity.name} — ${activity.frames} frames · ${percent(activity.janky, activity.frames)} janky · max ${nsMs(activity.maxNs)} ms",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun PerfLine(
    label: String,
    value: String,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
        )
    }
}

private fun nsMs(ns: Long): String = String.format(Locale.US, "%.1f", ns / 1_000_000.0)

private fun percent(
    part: Long,
    whole: Long,
): String = if (whole <= 0L) "0.0%" else String.format(Locale.US, "%.1f%%", part * 100.0 / whole)

private fun kbToMb(kb: Long): String = String.format(Locale.US, "%d", kb / 1024)

private fun bytesToMb(bytes: Long): String = String.format(Locale.US, "%d", bytes / (1024 * 1024))

private fun formatCpu(
    cpuMs: Long,
    uptimeMs: Long,
    recentPercent: Double,
): String {
    val seconds = cpuMs / 1000.0
    val share = if (uptimeMs > 0) cpuMs * 100.0 / uptimeMs else 0.0
    val base = String.format(Locale.US, "%.1f s (%.1f%% of uptime)", seconds, share)
    // "now" = CPU% over the last sampler tick; absent until two consecutive samples exist.
    return if (recentPercent >= 0.0) {
        String.format(Locale.US, "%s · now %.1f%%", base, recentPercent)
    } else {
        base
    }
}

private fun formatUptime(ms: Long): String {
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
