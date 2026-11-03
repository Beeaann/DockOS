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
    /** Every mode the TV and adapter offer (Android always picks the highest resolution, whatever its refresh rate). */
    val modes: List<TvMode> = emptyList(),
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
    /** What of the built-in display matters for the panel's power state; see [onDisplayChanged]. */
    private var internalSignature: String? = null

    fun start() {
        if (started) return
        started = true
        displayManager.registerDisplayListener(this, Handler(Looper.getMainLooper()))
        last = current()
        internalSignature = internalSignature()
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
        val modes = d.supportedModes.map { TvMode(PixelSize(it.physicalWidth, it.physicalHeight), it.refreshRate) }
        return ExternalDisplay(d.displayId, d.name, PixelSize(mode.physicalWidth, mode.physicalHeight), mode.refreshRate, modes)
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
        if (displayId == Display.DEFAULT_DISPLAY) {
            // The built-in display reports a change for every refresh-rate switch, which adaptive
            // refresh and games (emulators especially) trigger constantly. Re-asserting "panel off"
            // for each one starts a privileged process mid-game, which causes stutter and audio
            // dropouts, so only react to changes that can actually power the panel back on.
            val sig = internalSignature()
            if (sig != internalSignature) {
                internalSignature = sig
                if (last != null) onInternalChanged()
            }
        }
        update()
    }

    @Suppress("DEPRECATION") // getRealSize: the logical size `wm size` changes.
    private fun internalSignature(): String? {
        val d = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val real = android.graphics.Point().also { d.getRealSize(it) }
        val mode = d.mode
        return "${d.state} ${mode.physicalWidth}x${mode.physicalHeight} ${real.x}x${real.y} ${d.rotation}"
    }

    private companion object {
        const val TYPE_EXTERNAL = 2
    }
}
