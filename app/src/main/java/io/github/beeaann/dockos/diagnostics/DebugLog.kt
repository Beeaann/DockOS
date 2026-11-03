package io.github.beeaann.dockos.diagnostics

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import io.github.beeaann.dockos.BuildConfig
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.ConsoleSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Debug log for testing and bug reports. Off by default (Settings → Debug log).
 *
 * Everything still goes to logcat as before. While the debug log is on, the same lines are also
 * appended to a file, together with extra detail that is only worth collecting when someone is
 * looking: display modes at dock time, what the TV's refresh rate was switched to, game launch
 * timings, Guide button presses, box-art lookups, and a light health sample (display modes,
 * thermal status, battery temperature, free memory) every 30 seconds while docked.
 *
 * File writes happen on one background thread, so logging never blocks the caller. The file is
 * in DockOS's own external folder (`Android/data/io.github.beeaann.dockos/files/logs`, readable
 * over USB) and rotates at [MAX_BYTES]. "Save debug log" copies it, plus a snapshot of the
 * current state and the relevant system log, to Downloads/DockOS.
 */
@SuppressLint("StaticFieldLeak") // Application context only.
object DebugLog {
    private const val TAG = "DockOS/Debug"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val SAMPLE_INTERVAL_MS = 30_000L

    private lateinit var app: Context
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "DockOS-debuglog").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var sampler: Job? = null

    /** Mirrors the setting; read on every log call, so it is a plain volatile field. */
    @Volatile var enabled: Boolean = false
        private set

    private val dir: File by lazy { File(app.getExternalFilesDir(null) ?: app.filesDir, "logs").apply { mkdirs() } }
    private val file: File get() = File(dir, "dockos-debug.log")
    private val previous: File get() = File(dir, "dockos-debug.1.log")

    fun init(context: Context) {
        app = context.applicationContext
        scope.launch {
            ConsoleSettings.debugLog.collect { on ->
                val was = enabled
                enabled = on
                if (on && !was) i(TAG, "debug log on: ${header()}")
                if (!on) stopSampler()
            }
        }
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        write('I', tag, msg, null)
    }

    fun w(tag: String, msg: String, t: Throwable? = null) {
        Log.w(tag, msg, t)
        write('W', tag, msg, t)
    }

    /** Detail only worth building when the debug log is on: [msg] isn't evaluated otherwise. */
    inline fun d(tag: String, msg: () -> String) {
        if (!enabled) return
        val text = msg()
        Log.d(tag, text)
        write('D', tag, text, null)
    }

    @PublishedApi
    internal fun write(level: Char, tag: String, msg: String, t: Throwable?) {
        if (!enabled || !::app.isInitialized) return
        val line = buildString {
            append(stamp.format(Date())).append(' ').append(level).append('/').append(tag).append(": ").append(msg)
            if (t != null) append('\n').append(Log.getStackTraceString(t).trimEnd())
            append('\n')
        }
        writer.execute {
            runCatching {
                if (file.length() > MAX_BYTES) {
                    previous.delete()
                    file.renameTo(previous)
                }
                file.appendText(line)
            }
        }
    }

    fun clear() {
        writer.execute {
            file.delete()
            previous.delete()
        }
        if (enabled) i(TAG, "log cleared: ${header()}")
    }

    // ---------------------------------------------------------------- docked detail

    /** Docked with the debug log on: sample the system every 30 s until undocked. */
    fun onDocked() {
        if (!enabled || sampler?.isActive == true) return
        sampler = scope.launch {
            while (isActive && enabled) {
                d("DockOS/Health") { health() }
                delay(SAMPLE_INTERVAL_MS)
            }
        }
    }

    fun onUndocked() = stopSampler()

    private fun stopSampler() {
        sampler?.cancel()
        sampler = null
    }

    /**
     * Logs what the display system is actually doing after [reason] (docking, a refresh-rate
     * switch, a game launch): every display's mode, and what SurfaceFlinger / DisplayManager
     * report. Uses a couple of shell commands, so it only runs with the debug log on, and after a
     * short delay so it captures the settled state rather than the transition.
     */
    fun snapshotLater(reason: String, delayMs: Long = 4_000) {
        if (!enabled) return
        scope.launch {
            delay(delayMs)
            d("DockOS/Snapshot") { "[$reason]\n${displays()}" }
            val sf = Privileged.exec(
                "dumpsys display | grep -E 'mActiveSfDisplayMode|mUserPreferredModeId|mDisplayModeSpecs=|DisplayDeviceInfo\\{' | cut -c1-600; " +
                    "dumpsys SurfaceFlinger | grep -iE 'pacesetter|refresh-rate|refresh rate|vsync period|activeMode|Display [0-9]+ ' | head -n 40",
                timeoutMs = 6_000,
            )
            if (sf != null) d("DockOS/Snapshot") { "[$reason] system display state:\n${sf.output}" }
        }
    }

    private fun health(): String = buildString {
        append(displays().replace('\n', ' '))
        val pm = app.getSystemService(PowerManager::class.java)
        append(" thermal=").append(pm.currentThermalStatus)
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it >= 0 }?.let { append(" battTemp=").append(it / 10f).append("C") }
        val mem = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        append(" memFree=").append(mem.availMem / (1024 * 1024)).append("MB low=").append(mem.lowMemory)
    }

    private fun displays(): String = app.getSystemService(DisplayManager::class.java).displays.joinToString("\n") { d ->
        val m = d.mode
        "display ${d.displayId} '${d.name}' state=${d.state} mode=${m.physicalWidth}x${m.physicalHeight}@${"%.2f".format(Locale.US, m.refreshRate)}"
    }

    // ---------------------------------------------------------------- export

    private fun header() =
        "DockOS ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) on ${Build.MANUFACTURER} ${Build.MODEL}, " +
            "Android ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT}, ${Build.DISPLAY})"

    /**
     * Writes the debug log, the current display state and (with enhanced mode) the relevant part
     * of the system log to Downloads/DockOS. Returns the file's name, or null on failure.
     */
    suspend fun export(): String? = withContext(Dispatchers.IO) {
        val name = "dockos-debug-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"
        // Let pending writes land first.
        runCatching { writer.submit {}.get() }
        val system = Privileged.exec(
            "logcat -d -v threadtime -t 4000 2>/dev/null | grep -E " +
                "'DockOS|RetroArch|retroarch|Dolphin|dolphin|mupen|SurfaceFlinger|DisplayManager|LocalDisplayAdapter|DisplayModeDirector|" +
                "InputDispatcher|ActivityManager: (ANR|Process .* has died|Killing)|AndroidRuntime|DEBUG|libc|Choreographer|GameManager|thermal'",
            timeoutMs = 15_000,
        )?.output
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DockOS")
        }
        val resolver = app.contentResolver
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        val ok = runCatching {
            resolver.openOutputStream(uri)!!.bufferedWriter().use { out ->
                out.appendLine("# DockOS debug log")
                out.appendLine(header())
                out.appendLine("debug log enabled=$enabled  enhanced mode=${Privileged.status.value}")
                out.appendLine()
                out.appendLine("## Displays now")
                out.appendLine(displays())
                out.appendLine(health())
                out.appendLine()
                out.appendLine("## DockOS log")
                listOf(previous, file).filter { it.exists() }.forEach { f -> f.bufferedReader().use { it.copyTo(out) } }
                if (!file.exists()) out.appendLine("(empty: turn the debug log on, reproduce the problem, then save again)")
                out.appendLine()
                out.appendLine("## System log (relevant lines)")
                out.appendLine(system ?: "(needs enhanced mode)")
            }
        }.isSuccess
        if (!ok) {
            resolver.delete(uri, null, null)
            return@withContext null
        }
        "Downloads/DockOS/$name"
    }
}
