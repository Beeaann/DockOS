package io.github.beeaann.dockos.input

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import io.github.beeaann.dockos.console.ConsoleSession
import io.github.beeaann.dockos.console.TvMode
import io.github.beeaann.dockos.diagnostics.DebugLog
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.ConsoleSettings
import io.github.beeaann.dockos.settings.TvSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Refresh rate and FPS readout in the top-left corner of the TV (Settings → TV → Show refresh
 * rate / Show FPS), over games too.
 *
 * Drawn by [GuideButtonService] as an accessibility overlay, which stays on top of every app
 * without the "display over other apps" permission. The TV mirrors the phone's display, so a
 * window there shows up on the TV.
 *
 *  - **Refresh rate:** the HDMI signal's real mode ([io.github.beeaann.dockos.console.ConsoleState.outputMode]).
 *  - **FPS:** pictures SurfaceFlinger put on screen per second, from its TimeStats `totalFrames`
 *    counter, read once a second over enhanced mode (about 20 ms of shell work per read, and
 *    only while the FPS readout is on). A menu that isn't moving shows a low number: nothing
 *    new is being drawn.
 */
internal class StatsOverlay(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var view: TextView? = null
    private var fpsJob: Job? = null
    private var fps: Int? = null
    private var settings = TvSettings()
    private var mode: TvMode? = null

    fun start() {
        scope.launch {
            combine(ConsoleSession.state, ConsoleSettings.tv) { s, tv -> Triple(s.active && s.docked, tv, s.outputMode) }
                .distinctUntilChanged()
                .collect { (docked, tv, m) ->
                    settings = tv
                    mode = m
                    if (docked && tv.statsOverlay) show() else hide()
                }
        }
    }

    fun stop() {
        scope.cancel()
        removeView()
    }

    private fun show() {
        if (view == null) addView()
        view?.let { position(it) }
        if (settings.showFps) startFps() else stopFps()
        updateText()
    }

    private fun hide() {
        stopFps()
        removeView()
    }

    private fun updateText() {
        val v = view ?: return
        val lines = buildList {
            if (settings.showRefreshRate) add(mode?.let { "${it.refreshRate.roundToInt()} Hz" } ?: "-- Hz")
            if (settings.showFps) add("${fps ?: "--"} FPS")
        }
        v.text = lines.joinToString("\n")
    }

    private fun startFps() {
        if (fpsJob?.isActive == true) return
        fps = null
        fpsJob = scope.launch {
            // On by default on most builds; harmless if it already is.
            Privileged.exec("dumpsys SurfaceFlinger --timestats -enable >/dev/null 2>&1; true", timeoutMs = 3_000)
            var last: Pair<Long, Long>? = null
            while (isActive) {
                val r = Privileged.exec("dumpsys SurfaceFlinger --timestats -dump 2>/dev/null | grep -m1 totalFrames", timeoutMs = 3_000)
                val frames = r?.output?.let { FRAMES.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                val now = SystemClock.elapsedRealtime()
                if (frames == null) {
                    fps = null
                    last = null
                } else {
                    last?.let { (f0, t0) -> if (frames >= f0 && now > t0) fps = ((frames - f0) * 1000.0 / (now - t0)).roundToInt() }
                    last = frames to now
                }
                updateText()
                delay(1_000)
            }
        }
    }

    private fun stopFps() {
        fpsJob?.cancel()
        fpsJob = null
        fps = null
    }

    private fun addView() {
        val dp = service.resources.displayMetrics.density
        val tv = TextView(service).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                cornerRadius = 6 * dp
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "DockOS stats"
        }
        runCatching { wm.addView(tv, lp) }
            .onSuccess { view = tv }
            .onFailure { DebugLog.w(TAG, "couldn't add the stats overlay", it) }
    }

    /** Top-left, inside the screen area the TV really shows (Settings → TV → Adjust screen area). */
    private fun position(v: TextView) {
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        val bounds = wm.currentWindowMetrics.bounds
        val margin = (12 * service.resources.displayMetrics.density).toInt()
        val x = margin + (bounds.width() * settings.overscanX).toInt()
        val y = margin + (bounds.height() * settings.overscanY).toInt()
        if (lp.x == x && lp.y == y) return
        lp.x = x
        lp.y = y
        runCatching { wm.updateViewLayout(v, lp) }
    }

    private fun removeView() {
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }

    private companion object {
        const val TAG = "DockOS/Stats"
        val FRAMES = Regex("""totalFrames\s*=\s*(\d+)""")
    }
}
