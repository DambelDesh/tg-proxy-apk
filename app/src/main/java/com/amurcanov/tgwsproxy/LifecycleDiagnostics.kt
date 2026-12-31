package com.amurcanov.tgwsproxy

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Bounded local lifecycle journal; no payload, address, key or exception message. */
object LifecycleDiagnostics {
    private const val TAG = "ProxyLifecycle"
    private const val WINDOW_MS = 15 * 60 * 1000L
    private const val MIN_RETRY_MS = 30_000L
    private const val MAX_ATTEMPTS = 3
    private const val RETENTION_MS = 7 * 24 * 60 * 60 * 1000L
    private const val MAX_EVENTS = 300
    private const val MAX_NATIVE_CHARS = 100_000
    private val processStartedAt = System.currentTimeMillis()
    private val processToken = "$processStartedAt-${Process.myPid()}"
    private var loggedProcess = false

    private fun prefs(context: Context) =
        context.getSharedPreferences("proxy_run_state_v1", Context.MODE_PRIVATE)

    private fun journal(context: Context) = AtomicFile(File(context.noBackupFilesDir, "proxy-lifecycle-v1.txt"))
    private fun checkpointFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "proxy-network-v1.txt"))
    private fun previousCheckpoint(context: Context) = AtomicFile(File(context.noBackupFilesDir, "proxy-network-previous-v1.txt"))

    private fun read(file: AtomicFile): String = try {
        file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: java.io.FileNotFoundException) {
        ""
    }

    private fun write(file: AtomicFile, text: String) {
        val out = file.startWrite()
        try {
            out.write(text.toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun retained(text: String, now: Long): List<String> =
        text.lineSequence().filter {
            val timestamp = it.substringBefore(' ').toLongOrNull() ?: return@filter false
            timestamp >= now - RETENTION_MS
        }.toList().takeLast(MAX_EVENTS)

    @Synchronized fun event(context: Context, event: String) {
        try {
            val now = System.currentTimeMillis()
            val old = retained(read(journal(context)), now)
            val line = "$now pid=${Process.myPid()} ${event.replace('\n', ' ').replace('\r', ' ').take(240)}"
            val start = if (loggedProcess) emptyList() else listOf("$processStartedAt pid=${Process.myPid()} process_observed token=$processToken")
            write(journal(context), (old + start + line).takeLast(MAX_EVENTS).joinToString("\n") + "\n")
            loggedProcess = true
        } catch (_: Exception) {
            Log.w(TAG, "Lifecycle journal unavailable")
        }
    }

    private fun bootCount(context: Context): Int =
        if (Build.VERSION.SDK_INT >= 24) runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1) else -1

    @Synchronized fun wanted(context: Context): Boolean = prefs(context).getBoolean("wanted", false)

    @Synchronized fun setWanted(context: Context, wanted: Boolean, reason: String) {
        val p = prefs(context)
        val changed = p.getBoolean("wanted", false) != wanted
        if (changed || reason == "explicit_start") {
            if (!p.edit().putBoolean("wanted", wanted)
                    .putLong("wanted_changed_at", System.currentTimeMillis())
                    .putInt("boot_count", bootCount(context))
                    .putLong("retry_window", 0L).putLong("last_retry", 0L)
                    .putInt("retry_count", 0).commit()) {
                Log.w(TAG, "Unable to persist requested proxy state")
            }
        }
        event(context, "desired_running=$wanted reason=$reason")
    }

    @Synchronized fun markReady(context: Context) {
        prefs(context).edit().putLong("last_ready", System.currentTimeMillis()).commit()
        event(context, "native_ready")
    }

    @Synchronized fun markStopped(context: Context, reason: String) {
        prefs(context).edit().putLong("last_stopped", System.currentTimeMillis()).commit()
        event(context, "native_stopped reason=$reason")
    }

    private fun lastExit(context: Context): Pair<Long, Int>? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .firstOrNull { it.processName == context.packageName }?.let { it.timestamp to it.reason }
        }.getOrNull()
    }

    /** Respect a system-recorded explicit user stop, not an old exit from a previous run. */
    @Synchronized fun allowsRecovery(context: Context, source: String): Boolean {
        if (!wanted(context)) return false
        val p = prefs(context)
        val currentBoot = bootCount(context)
        val savedBoot = p.getInt("boot_count", -1)
        if (currentBoot >= 0 && savedBoot >= 0 && currentBoot != savedBoot) {
            setWanted(context, false, "new_boot_without_start")
            return false
        }
        if (Build.VERSION.SDK_INT >= 30 && source != "native_health") {
            val newestStart = maxOf(p.getLong("wanted_changed_at", 0L), p.getLong("last_ready", 0L))
            val exit = lastExit(context)
            if (exit != null && exit.first >= newestStart && newestStart > 0L &&
                (exit.second == ApplicationExitInfo.REASON_USER_REQUESTED ||
                    exit.second == ApplicationExitInfo.REASON_USER_STOPPED)) {
                setWanted(context, false, "android_user_stop")
                return false
            }
        }
        return true
    }

    @Synchronized fun reserveRecovery(context: Context, source: String): Boolean {
        if (!allowsRecovery(context, source)) return false
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val previousWindow = p.getLong("retry_window", 0L)
        val sameWindow = now >= previousWindow && now - previousWindow < WINDOW_MS
        val count = if (sameWindow) p.getInt("retry_count", 0) else 0
        val last = p.getLong("last_retry", 0L)
        if (count >= MAX_ATTEMPTS || (last > 0L && now >= last && now - last < MIN_RETRY_MS)) {
            event(context, "recovery_limited source=$source attempts=$count")
            return false
        }
        val saved = p.edit().putLong("retry_window", if (sameWindow) previousWindow else now)
            .putLong("last_retry", now).putInt("retry_count", count + 1).commit()
        if (!saved) {
            event(context, "recovery_skipped state_write_failed")
            return false
        }
        event(context, "recovery_attempt source=$source attempt=${count + 1}")
        return true
    }

    fun safeNetworkLine(line: String): String = line
        .replace(Regex("""(?i)(?:tg://|https?://)[^\s]+"""), "[link hidden]")
        .replace(Regex("(?i)[0-9a-f]{32,}"), "[hex hidden]")
        .take(500)

    /** Save the latest native ring without additional network activity. */
    @Synchronized fun checkpoint(context: Context) {
        try {
            val nativeText = NativeProxy.getDiagnostics()?.takeIf { it.isNotBlank() } ?: return
            val safe = nativeText.lineSequence().map(::safeNetworkLine).joinToString("\n").takeLast(MAX_NATIVE_CHARS)
            val file = checkpointFile(context)
            val existing = read(file)
            val marker = "token=$processToken"
            val sameProcess = existing.substringBefore('\n').contains(marker)
            if (sameProcess && existing.substringAfter('\n', "") == safe) return
            if (existing.isNotBlank() && !sameProcess) {
                val timestamp = existing.substringBefore(' ').toLongOrNull() ?: 0L
                if (timestamp >= System.currentTimeMillis() - RETENTION_MS) write(previousCheckpoint(context), existing)
            }
            write(file, "${System.currentTimeMillis()} pid=${Process.myPid()} $marker\n$safe")
        } catch (_: Throwable) {
            Log.w(TAG, "Native checkpoint unavailable")
        }
    }

    private fun utc(ms: Long): String {
        if (ms <= 0L) return "n/a"
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(ms))
    }

    @Synchronized fun report(context: Context): String = buildString {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val ready = p.getLong("last_ready", 0L)
        val stopped = p.getLong("last_stopped", 0L)
        appendLine("Process PID=${Process.myPid()}; observed=${utc(processStartedAt)}; device uptime_ms=${SystemClock.elapsedRealtime()}")
        appendLine("Desired running=${wanted(context)}; changed=${utc(p.getLong("wanted_changed_at", 0L))}")
        appendLine("Last native ready=${utc(ready)}; last native stopped=${utc(stopped)}")
        if (ProxyService.isVerifiedRunning.value && ready > 0L) appendLine("Current session age_ms=${(now - ready).coerceAtLeast(0L)}")
        appendLine("Recovery attempts in recorded window=${p.getInt("retry_count", 0)}; last=${utc(p.getLong("last_retry", 0L))}")
        if (Build.VERSION.SDK_INT >= 30) {
            appendLine("Android process exits (live query, recent 8):")
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                if (exits.isEmpty()) appendLine("  none")
                for (exit in exits) {
                    appendLine("  ${utc(exit.timestamp)} epoch_ms=${exit.timestamp} pid=${exit.pid} reason=${exit.reason} status=${exit.status} importance=${exit.importance} PSS_KB=${exit.pss} RSS_KB=${exit.rss}")
                }
            } catch (_: Exception) {
                appendLine("  unavailable")
            }
        } else appendLine("Android process exits: requires API 30")
        appendLine("Persistent lifecycle history (last 7 days, max $MAX_EVENTS):")
        val history = runCatching { retained(read(journal(context)), now) }.getOrDefault(emptyList())
        if (history.isEmpty()) appendLine("  none")
        for (line in history) {
            val time = line.substringBefore(' ').toLongOrNull() ?: continue
            appendLine("  ${utc(time)} ${line.substringAfter(' ')}")
        }
        appendLine("Last saved network snapshot (may precede process termination):")
        val saved = runCatching { read(checkpointFile(context)) }.getOrDefault("")
        val timestamp = saved.substringBefore(' ').toLongOrNull()
        if (timestamp != null && timestamp >= now - RETENTION_MS) appendLine(saved)
        else appendLine("  none")
        appendLine("Previous process network snapshot (if available):")
        val previous = runCatching { read(previousCheckpoint(context)) }.getOrDefault("")
        val previousTime = previous.substringBefore(' ').toLongOrNull()
        if (previousTime != null && previousTime >= now - RETENTION_MS) appendLine(previous)
        else appendLine("  none")
    }.trim()
}
