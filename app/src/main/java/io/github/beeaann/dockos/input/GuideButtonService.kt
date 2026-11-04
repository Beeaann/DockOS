package io.github.beeaann.dockos.input

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import io.github.beeaann.dockos.console.ConsoleSession
import io.github.beeaann.dockos.diagnostics.DebugLog
import io.github.beeaann.dockos.emulation.Systems
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.ConsoleSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Makes the controller's Guide/Home button a real console Home button while the console is on.
 *
 * Android only turns Guide (KEYCODE_BUTTON_MODE) into Home when the app in front doesn't handle
 * it. Some apps handle every gamepad key: RetroArch opens its own menu with Guide and marks all
 * buttons as handled, so the player is stuck in RetroArch with no way back to DockOS. Key
 * filtering is the only way to see the button before the app does.
 *
 *  - **Press:** back to DockOS (the game keeps running, like on a console).
 *  - **Hold (0.5 s):** the press goes to the game instead. For RetroArch that opens its menu.
 *
 * Only Guide is ever consumed; every other key returns false immediately so it reaches the game
 * untouched. The service is switched on with the console and off on Exit console ([GuideButton]).
 */
class GuideButtonService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var holding = false
    private var longPressFired = false
    private val longPress = Runnable {
        longPressFired = true
        DebugLog.d(TAG) { "Guide held: sending it to the game" }
        sendToGame()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BUTTON_MODE) return false
        // Our own re-sent press (see sendToGame): let it through to the game.
        if (SystemClock.uptimeMillis() < passThroughUntil) {
            if (event.action == KeyEvent.ACTION_UP) passThroughUntil = 0
            return false
        }
        if (!ConsoleSession.state.value.active || !ConsoleSettings.guideButtonHome.value) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                holding = true
                longPressFired = false
                handler.postDelayed(longPress, LONG_PRESS_MS)
            }
            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                if (holding && !longPressFired) {
                    DebugLog.d(TAG) { "Guide pressed: going home" }
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
                holding = false
            }
        }
        return true
    }

    /**
     * Re-sends Guide to the app in front. RetroArch binds its menu to the controller's Guide per
     * controller profile, which a re-sent (virtual) press doesn't match, so it gets its default
     * keyboard menu key, F1, instead.
     */
    private fun sendToGame() {
        scope.launch {
            // stderr dropped: grep -m1 closes the pipe early and dumpsys complains about it.
            val top = Privileged.exec(
                "dumpsys activity activities 2>/dev/null | grep -m1 -E 'topResumedActivity|mResumedActivity'",
                timeoutMs = 3_000,
            )?.output?.let { TOP_PACKAGE.find(it)?.groupValues?.get(1) }
            val retroArch = top != null && top in Systems.retroArchPackages
            passThroughUntil = SystemClock.uptimeMillis() + 1_500
            val r = Privileged.exec(
                if (retroArch) "input keyboard keyevent KEYCODE_F1" else "input gamepad keyevent KEYCODE_BUTTON_MODE",
                timeoutMs = 3_000,
            )
            DebugLog.d(TAG) { "sent Guide to $top (retroArch=$retroArch) -> ${r?.exitCode}" }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /** Refresh rate / FPS readout on the TV; lives as long as the service is connected. */
    private var stats: StatsOverlay? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        DebugLog.i(TAG, "Guide button service connected")
        stats = StatsOverlay(this).also { it.start() }
    }

    override fun onDestroy() {
        stats?.stop()
        stats = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "DockOS/Guide"
        const val LONG_PRESS_MS = 500L
        /** "ActivityRecord{… u0 com.retroarch/.browser…}" -> "com.retroarch" */
        val TOP_PACKAGE = Regex("""\s([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)/""")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** Until when a Guide press is our own re-sent one (uptime ms). */
        @Volatile var passThroughUntil = 0L
    }
}

/**
 * Switches [GuideButtonService] on and off by editing Android's list of enabled accessibility
 * services directly. DockOS holds WRITE_SECURE_SETTINGS once enhanced mode has been set up, so
 * no Settings screen is involved, and only DockOS's own entry is ever added or removed.
 */
object GuideButton {
    private const val TAG = "DockOS/Guide"

    fun canManage(context: Context) =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /**
     * On while the console is on and the Guide button setting or the stats overlay (which this
     * service draws) needs it; off otherwise. Returns false if it couldn't be changed.
     */
    fun sync(context: Context, consoleOn: Boolean): Boolean =
        setEnabled(context, consoleOn && (ConsoleSettings.guideButtonHome.value || ConsoleSettings.tv.value.statsOverlay))

    fun setEnabled(context: Context, on: Boolean): Boolean {
        if (!canManage(context)) return false
        val cr = context.contentResolver
        val me = ComponentName(context, GuideButtonService::class.java)
        val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').filter { it.isNotBlank() }
        val others = list.filter { ComponentName.unflattenFromString(it) != me }
        val has = others.size != list.size
        if (on == has) return true
        return runCatching {
            if (on) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others + me.flattenToString()).joinToString(":"))
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            } else {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":"))
                // What Settings does when the last service is turned off.
                if (others.isEmpty()) Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }
            DebugLog.i(TAG, "Guide button service ${if (on) "enabled" else "disabled"}")
        }.onFailure { DebugLog.w(TAG, "couldn't switch the Guide button service", it) }.isSuccess
    }
}
