package io.github.beeaann.dockos.console

import android.content.SharedPreferences
import android.os.Build
import io.github.beeaann.dockos.diagnostics.DebugLog
import androidx.core.content.edit
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.TvSettings

/**
 * System-wide changes DockOS makes while docked, through enhanced mode:
 *  - **Landscape lock:** rotation locked to landscape and apps' portrait requests ignored, so
 *    nothing (games, system dialogs, the lock screen) ever flips the TV picture to portrait.
 *  - **Hide navigation buttons:** switches to gesture navigation with the hint bar hidden, so
 *    games get the whole screen and no on-screen Back/Home/Recents buttons show on the TV.
 *  - **Fill cutout:** tells apps the panel has no camera hole (the panel is off anyway), so games
 *    don't leave a black strip down one side of the TV.
 *
 * Each tweak captures the original values before changing anything and stores them in prefs,
 * so they are restored exactly on undock/exit, even after a crash.
 *
 * Several of these change system resources, which makes running apps reload. Like the display
 * profile they are therefore only applied or reverted while the dashboard is on screen.
 */
internal object DockTweaks {
    private const val TAG = "DockOS/Tweaks"
    private const val PREFIX = "tweak:"
    private const val NO_CUTOUT = "com.android.internal.display.cutout.emulation.noCutout"
    private val samsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    private class Tweak(
        val key: String,
        val enabled: (TvSettings) -> Boolean,
        /** Shell that prints the original state on one line. */
        val capture: String,
        /** Shell that applies the tweak, given the captured state (null = not supported here). */
        val apply: (String) -> String?,
        /** Shell that puts the captured state back. */
        val restore: (String) -> String,
    )

    private val tweaks = listOf(
        Tweak(
            key = "landscape",
            enabled = { it.lockLandscape },
            capture = "echo \"\$(settings get system accelerometer_rotation) \$(settings get system user_rotation) " +
                "\$(cmd window get-ignore-orientation-request 2>/dev/null | grep -oE 'true|false' | head -n1)\"",
            apply = {
                "settings put system accelerometer_rotation 0; settings put system user_rotation 1; " +
                    "wm user-rotation lock 1 >/dev/null 2>&1; " +
                    "cmd window set-ignore-orientation-request true >/dev/null 2>&1; true"
            },
            restore = { orig ->
                val (accel, rotation, ignore) = tokens(orig, 3)
                val auto = accel != "0"
                buildString {
                    append(put("system", "user_rotation", rotation)).append("; ")
                    append(put("system", "accelerometer_rotation", accel)).append("; ")
                    append(if (auto) "wm user-rotation free" else "wm user-rotation lock ${rotation.toIntOrNull() ?: 0}")
                    append(" >/dev/null 2>&1; ")
                    append("cmd window set-ignore-orientation-request ${if (ignore == "true") "true" else "false"} >/dev/null 2>&1; true")
                }
            },
        ),
        Tweak(
            key = "navbar",
            enabled = { it.hideNavBar },
            capture = "echo \"\$(settings get secure navigation_mode) \$(settings get global navigation_bar_gesture_while_hidden) " +
                "\$(settings get global navigation_bar_gesture_hint)\"",
            apply = {
                buildString {
                    // Tested on One UI 8: without --category this switches immediately and sticks; with
                    // --category, or with Samsung's own sec_* overlays, SystemUI reverts to buttons.
                    append("cmd overlay enable-exclusive com.android.internal.systemui.navbar.gestural >/dev/null 2>&1; ")
                    // Keep One UI's own navigation settings consistent with the overlay.
                    if (samsung) {
                        append("settings put global navigation_bar_gesture_while_hidden 1; ")
                        append("settings put global navigation_bar_gesture_hint 0; ")
                    }
                    append("true")
                }
            },
            restore = { orig ->
                val (mode, samsungGestures, samsungHint) = tokens(orig, 3)
                val overlay = when (mode) {
                    "0" -> "threebutton"
                    "1" -> "twobutton"
                    else -> "gestural"
                }
                buildString {
                    if (samsung) {
                        append(put("global", "navigation_bar_gesture_while_hidden", samsungGestures)).append("; ")
                        append(put("global", "navigation_bar_gesture_hint", samsungHint)).append("; ")
                    }
                    append("cmd overlay enable-exclusive com.android.internal.systemui.navbar.$overlay >/dev/null 2>&1; true")
                }
            },
        ),
        Tweak(
            key = "cutout",
            enabled = { it.hideCutout },
            capture = "cmd overlay list android 2>/dev/null | grep -F '$NO_CUTOUT' | head -n1",
            // Only offered where the "no cutout" overlay ships, and only if it isn't already on.
            apply = { orig -> if (orig.contains("[ ]")) "cmd overlay enable $NO_CUTOUT" else null },
            restore = { orig -> if (orig.contains("[ ]")) "cmd overlay disable $NO_CUTOUT" else "true" },
        ),
    )

    /** Applies enabled tweaks and reverts disabled ones. */
    suspend fun sync(prefs: SharedPreferences, settings: TvSettings) {
        for (t in tweaks) {
            val applied = prefs.contains(PREFIX + t.key)
            when {
                t.enabled(settings) && !applied -> apply(prefs, t)
                !t.enabled(settings) && applied -> restore(prefs, t)
            }
        }
    }

    suspend fun restoreAll(prefs: SharedPreferences) {
        for (t in tweaks) if (prefs.contains(PREFIX + t.key)) restore(prefs, t)
    }

    private suspend fun apply(prefs: SharedPreferences, t: Tweak) {
        val orig = Privileged.exec(t.capture)?.takeIf { it.ok }?.output?.trim() ?: return
        val cmd = t.apply(orig)
        // Remember even unsupported tweaks so they aren't re-probed on every dashboard visit.
        prefs.edit(commit = true) { putString(PREFIX + t.key, orig) }
        if (cmd == null) {
            DebugLog.i(TAG, "${t.key}: not supported here ($orig)")
            return
        }
        val r = Privileged.exec(cmd)
        DebugLog.i(TAG, "apply ${t.key} (orig=$orig) -> ${r?.exitCode} ${r?.output}")
    }

    private suspend fun restore(prefs: SharedPreferences, t: Tweak) {
        val orig = prefs.getString(PREFIX + t.key, null) ?: return
        val r = Privileged.exec(t.restore(orig)) ?: return // enhanced mode unavailable: retry later
        DebugLog.i(TAG, "restore ${t.key} (orig=$orig) -> ${r.exitCode} ${r.output}")
        // Keep the original until it has really been put back (a timed-out command may not have
        // run): forgetting it would make the next dock record DockOS's own change as "original".
        if (r.ok) prefs.edit(commit = true) { remove(PREFIX + t.key) }
    }

    /** `settings put`, or `settings delete` when the original was unset ("null"). */
    private fun put(namespace: String, key: String, value: String): String =
        if (value.isEmpty() || value == "null") "settings delete $namespace $key >/dev/null 2>&1"
        else "settings put $namespace $key ${value.filter { it.isLetterOrDigit() || it == '.' || it == '-' }}"

    private fun tokens(s: String, n: Int): List<String> {
        val parts = s.trim().split(Regex("\\s+"))
        return List(n) { parts.getOrNull(it).orEmpty() }
    }
}
