package io.github.beeaann.dockos.privileged

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import io.github.beeaann.dockos.diagnostics.DebugLog
import java.io.ByteArrayOutputStream
import java.io.IOException
import io.github.beeaann.dockos.settings.ConsoleSettings
import io.github.muntashirakon.adb.AdbPairingRequiredException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Result of a shell command run with ADB-shell identity. */
data class ShellResult(val exitCode: Int, val output: String) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * "Enhanced mode": DockOS's built-in ADB client.
 *
 * DockOS pairs with the phone's own Wireless debugging once (like pairing a computer), then
 * runs shell commands over a local TLS connection with ADB-shell identity. That is what lets it
 * turn the panel off while mirroring, resize the display to the TV, switch the home app
 * silently, and close games. No root, no PC and no companion app.
 *
 * Unlike a helper *server* started over ADB (which dies whenever adbd restarts, e.g. on a USB
 * replug), DockOS is the *client*, so it simply reconnects on the next command. After the first
 * connection it grants itself WRITE_SECURE_SETTINGS, which lets it switch Wireless debugging
 * back on by itself after a reboot.
 */
@SuppressLint("StaticFieldLeak") // Application context only.
object Privileged {
    private const val TAG = "DockOS/Privileged"
    private const val PREFS = "privileged"
    private const val K_PAIRED = "paired"
    private const val RC_MARKER = "__DOCKOS_RC__"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

    enum class Status { NOT_SET_UP, UNAVAILABLE, READY }

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private var manager: DockAdbManager? = null

    private val _status = MutableStateFlow(Status.NOT_SET_UP)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Why enhanced mode is not ready, in words for the user; null when READY. */
    private val _problem = MutableStateFlow<String?>("Not set up")
    val problem: StateFlow<String?> = _problem.asStateFlow()

    val isPaired: Boolean get() = prefs.getBoolean(K_PAIRED, false)

    fun init(context: Context) {
        app = context.applicationContext
        if (isPaired) set(Status.UNAVAILABLE, "Connecting…") else set(Status.NOT_SET_UP, "Not set up")
        refresh()
    }

    /** Reconnects in the background if needed. */
    fun refresh() {
        scope.launch { connect() }
    }

    suspend fun awaitAvailable(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { connect() }
    }

    fun identity(): String = when (_status.value) {
        Status.READY -> "adb shell via Wireless debugging"
        else -> _problem.value ?: "unavailable"
    }

    private fun set(status: Status, problem: String?) {
        _status.value = status
        _problem.value = problem
    }

    private suspend fun connect(): DockAdbManager? = connectMutex.withLock {
        withContext(Dispatchers.IO) {
            manager?.takeIf { it.isConnected }?.let {
                set(Status.READY, null)
                return@withContext it
            }
            if (!isPaired) {
                set(Status.NOT_SET_UP, "Not set up")
                return@withContext null
            }
            if (!onWifi()) {
                set(Status.UNAVAILABLE, "Needs Wi-Fi (Wireless debugging only runs on Wi-Fi)")
                return@withContext null
            }
            ensureWirelessDebuggingOn()
            val m = manager ?: DockAdbManager(app).also { manager = it }
            runCatching { m.disconnect() }
            val connected = try {
                m.connectTls(app, 8_000)
            } catch (e: AdbPairingRequiredException) {
                // The pairing was revoked (e.g. "Forget" in Wireless debugging): start over.
                prefs.edit().putBoolean(K_PAIRED, false).apply()
                set(Status.NOT_SET_UP, "Pairing was removed; set up again")
                return@withContext null
            } catch (t: Throwable) {
                DebugLog.w(TAG, "connect failed", t)
                false
            }
            if (!connected) {
                DebugLog.i(TAG, "connectTls returned false (wireless debugging off, or not discoverable while the phone sleeps)")
                set(Status.UNAVAILABLE, if (hasWriteSecureSettings()) "Wireless debugging didn't respond" else "Turn on Wireless debugging")
                return@withContext null
            }
            DebugLog.i(TAG, "connected")
            set(Status.READY, null)
            ensureSelfGrants(m)
            if (ConsoleSettings.hideDebugNotification.value) scope.launch { hideDebugNotification() }
            m
        }
    }

    /** Pairs with Wireless debugging using the code shown under "Pair device with pairing code". */
    suspend fun pair(host: String?, port: Int, code: String): Boolean = withContext(Dispatchers.IO) {
        val m = manager ?: DockAdbManager(app).also { manager = it }
        val ok = try {
            m.pair(host ?: "127.0.0.1", port, code)
        } catch (t: Throwable) {
            DebugLog.w(TAG, "pair failed", t)
            false
        }
        if (ok) {
            prefs.edit().putBoolean(K_PAIRED, true).apply()
            connect()
        }
        ok
    }

    /** Runs a shell command with ADB-shell identity. Returns null when enhanced mode is unavailable. */
    suspend fun exec(command: String, timeoutMs: Long = 8_000): ShellResult? = withContext(Dispatchers.IO) {
        repeat(2) {
            val m = connect() ?: return@withContext null
            try {
                return@withContext runShell(m, command, timeoutMs)
            } catch (t: Throwable) {
                // Usually adbd restarted (USB replug, Wireless debugging toggled): reconnect once.
                DebugLog.w(TAG, "exec failed, reconnecting: $command", t)
                runCatching { m.disconnect() }
                set(Status.UNAVAILABLE, "Reconnecting…")
            }
        }
        null
    }

    /** Closes shell streams that never finish (see [runShell]). */
    private val watchdogs = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "DockOS-shell-watchdog").apply { isDaemon = true } }

    /**
     * Runs [command] on a new shell stream and reads until the exit-code marker line arrives.
     *
     * The marker, not the end of the stream, ends the read: LibADB 3.1.1 has a race in
     * `AdbStream` where a close that arrives while the last output is being consumed sets
     * "pending close" after the reader has checked it, and the next read then waits forever.
     * Short commands (`true`, `ps`) hit it most. Stopping at the marker means DockOS never
     * waits for the close at all.
     *
     * A watchdog still closes the stream after [timeoutMs] in case a command itself hangs; the
     * result then has exit code -1 and the connection is dropped so the next command starts
     * clean.
     */
    private fun runShell(m: DockAdbManager, command: String, timeoutMs: Long): ShellResult {
        val stream = m.openStream("shell:{ $command\n} 2>&1; echo $RC_MARKER$?")
        val out = ByteArrayOutputStream()
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = watchdogs.schedule({
            timedOut.set(true)
            DebugLog.w(TAG, "shell timed out after ${timeoutMs}ms: ${command.lineSequence().first().take(80)}")
            runCatching { stream.close() }
        }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            stream.use { s ->
                val input = s.openInputStream()
                val chunk = ByteArray(8192)
                try {
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        out.write(chunk, 0, n)
                        if (endsWithMarkerLine(out)) break
                    }
                } catch (e: IOException) {
                    // LibADB reports the end of a stream as IOException("Stream closed.") rather
                    // than -1. Only a closed *connection* is a real failure.
                    if (!s.isClosed || !m.isConnected) throw e
                }
            }
        } finally {
            watchdog.cancel(false)
        }
        val text = out.toString(Charsets.UTF_8.name())
        val at = text.lastIndexOf(RC_MARKER)
        if (at < 0) {
            if (timedOut.get()) {
                runCatching { m.disconnect() }
                set(Status.UNAVAILABLE, "Reconnecting…")
                return ShellResult(-1, text.trimEnd())
            }
            if (!m.isConnected) throw IOException("connection lost")
            return ShellResult(-1, text.trimEnd())
        }
        val code = text.substring(at + RC_MARKER.length).trim().toIntOrNull() ?: -1
        return ShellResult(code, text.substring(0, at).trimEnd())
    }

    /** True once the output ends with the complete marker line ("<marker><exit code>" plus newline). */
    private fun endsWithMarkerLine(out: ByteArrayOutputStream): Boolean {
        val bytes = out.toByteArray()
        if (bytes.isEmpty() || bytes.last() != '\n'.code.toByte()) return false
        val tail = String(bytes, maxOf(0, bytes.size - 64), minOf(64, bytes.size), Charsets.UTF_8)
        val line = tail.dropLast(1).substringAfterLast('\n')
        // The marker can follow output that didn't end with a newline on the same line.
        return line.contains(RC_MARKER) && line.substringAfterLast(RC_MARKER).toIntOrNull() != null
    }

    /**
     * Android shows an ongoing "Wireless debugging connected" notification (system id 62,
     * channel DEVELOPER_IMPORTANT) while DockOS is connected. Snooze it for an hour; DockOS
     * re-snoozes it on every reconnect and whenever the dashboard is shown, so it stays hidden.
     * Only the wireless one is touched, never the USB one a computer causes.
     *
     * Shell can snooze system notifications but not un-snooze them, so turning the setting off
     * simply stops re-snoozing and the notification returns within the hour.
     */
    suspend fun hideDebugNotification() {
        if (_status.value != Status.READY) return
        delay(1_500) // the system posts it just after the connection is accepted
        exec(
            "for k in \$(dumpsys notification | grep -E 'NotificationRecord.*pkg=android .* id=62 .*key=' | " +
                "grep -oE 'key=[^:]+' | cut -d= -f2); do cmd notification snooze --for 3600000 \"\$k\"; done"
        )
    }

    /**
     * Powers the built-in panel on/off while HDMI mirroring continues, by running
     * [DisplayPowerMain] from DockOS's own APK under app_process with shell identity.
     */
    suspend fun setInternalDisplayPower(on: Boolean): String? {
        val apk = app.applicationInfo.sourceDir
        return exec("CLASSPATH='$apk' app_process /system/bin ${DisplayPowerMain::class.java.name} ${if (on) "on" else "off"}", timeoutMs = 8_000)?.output
    }

    private fun hasWriteSecureSettings() =
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** With WRITE_SECURE_SETTINGS, switch Wireless debugging back on (it turns off on reboot). */
    private suspend fun ensureWirelessDebuggingOn() {
        if (!hasWriteSecureSettings()) return
        val cr = app.contentResolver
        if (Settings.Global.getInt(cr, ADB_WIFI_ENABLED, 0) == 1) return
        runCatching {
            Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1)
            Settings.Global.putInt(cr, ADB_WIFI_ENABLED, 1)
        }.onFailure { DebugLog.w(TAG, "could not enable wireless debugging", it) }
        delay(1_500) // adbd needs a moment to start listening and advertise over mDNS
    }

    private fun ensureSelfGrants(m: DockAdbManager) {
        if (hasWriteSecureSettings()) return
        runCatching { runShell(m, "pm grant ${app.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}", 10_000) }
            .onFailure { DebugLog.w(TAG, "self-grant failed", it) }
    }

    @Suppress("DEPRECATION") // allNetworks: activeNetwork alone misses Wi-Fi when Ethernet is primary.
    private fun onWifi(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }
}
