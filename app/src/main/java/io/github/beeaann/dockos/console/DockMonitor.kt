package io.github.beeaann.dockos.console

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display

/** The TV (or monitor) the phone is mirroring to. */
data class ExternalDisplay(
    val id: Int,
    val name: String,
    val size: PixelSize,
    val refreshRate: Float,
) {
    override fun toString() = "$name ${size} @ ${"%.0f".format(refreshRate)}Hz"
}

/**
 * Event-driven (no polling) detection of an external display.
 *
 * Mirrored HDMI outputs are reported by DisplayManager as presentation-category displays.
 * Whether Samsung exposes them while mirroring (DeX off) is a Phase 0 verification item;
 * the Diagnostics screen dumps every display so this can be confirmed per device.
 */
class DockMonitor(
    context: Context,
    private val onInternalChanged: () -> Unit = {},
    private val onChange: (ExternalDisplay?) -> Unit,
) : DisplayManager.DisplayListener {

    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private var last: ExternalDisplay? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        displayManager.registerDisplayListener(this, Handler(Looper.getMainLooper()))
        last = current()
        onChange(last)
    }

    fun stop() {
        if (!started) return
        started = false
        displayManager.unregisterDisplayListener(this)
    }

    fun current(): ExternalDisplay? {
        // Once docked, the TV stays "connected" for as long as its display exists, whatever its
        // power state: turning the phone panel off can briefly report the mirrored display as off
        // too, and treating that as an undock would turn the panel back on in a loop. Unplugging
        // removes the display.
        last?.let { l ->
            displayManager.getDisplay(l.id)?.takeIf { (it.flags and Display.FLAG_PRIVATE) == 0 }?.let { return describe(it) }
        }
        // Usually the HDMI output is a presentation display. Some builds don't flag a mirrored
        // output that way, so fall back to any public, non-virtual external display.
        val candidates = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).toList() +
            displayManager.displays.filter { isExternal(it) }
        return candidates
            .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF && (it.flags and Display.FLAG_PRIVATE) == 0 }
            ?.let(::describe)
    }

    private fun describe(d: Display): ExternalDisplay {
        val mode = d.mode
        return ExternalDisplay(d.displayId, d.name, PixelSize(mode.physicalWidth, mode.physicalHeight), mode.refreshRate)
    }

    /** Display.getType() is hidden; TYPE_EXTERNAL (2) is a wired HDMI/DisplayPort output. */
    private fun isExternal(d: Display): Boolean {
        if (d.displayId == Display.DEFAULT_DISPLAY) return false
        val type = runCatching { Display::class.java.getMethod("getType").invoke(d) as Int }.getOrNull()
        return if (type != null) type == TYPE_EXTERNAL else d.name.contains("HDMI", ignoreCase = true)
    }

    private fun update() {
        val now = current()
        if (now != last) {
            last = now
            onChange(now)
        }
    }

    override fun onDisplayAdded(displayId: Int) = update()
    override fun onDisplayRemoved(displayId: Int) = update()
    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY && last != null) onInternalChanged()
        update()
    }

    private companion object {
        const val TYPE_EXTERNAL = 2
    }
}
