package io.github.beeaann.dockos.console

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A pixel size. For the phone panel this is in its natural (portrait) orientation. */
data class PixelSize(val width: Int, val height: Int) {
    val long: Int get() = max(width, height)
    val short: Int get() = min(width, height)
    val isPortrait: Boolean get() = height > width
    override fun toString() = "${width}x$height"

    companion object {
        fun parse(text: String): PixelSize? {
            val parts = text.trim().split('x', 'X')
            if (parts.size != 2) return null
            val w = parts[0].trim().toIntOrNull() ?: return null
            val h = parts[1].trim().toIntOrNull() ?: return null
            return if (w > 0 && h > 0) PixelSize(w, h) else null
        }
    }
}

/**
 * What DockOS forces the phone's logical display to while docked, so the mirrored image
 * fills the TV with the TV's aspect ratio instead of being pillarboxed.
 *
 * @param size logical size in the panel's natural orientation (what `wm size` expects).
 * @param density logical density (what `wm density` expects).
 */
data class RenderProfile(val size: PixelSize, val density: Int)

/** One output mode of the TV. */
data class TvMode(val size: PixelSize, val refreshRate: Float) {
    val area: Long get() = size.width.toLong() * size.height
    fun sameAs(other: TvMode) = size == other.size && abs(refreshRate - other.refreshRate) < 0.5f
    override fun toString() = "${size}@${"%.2f".format(java.util.Locale.US, refreshRate)}"
}

object OutputModes {
    /** Fastest refresh rate DockOS picks: the phone never renders faster than 120 fps. */
    private const val MAX_HZ = 121f

    /**
     * The TV mode to output, or null to leave Android's choice (no modes, or nothing smooth).
     *
     * Android always outputs the TV's highest resolution, whatever its refresh rate, so a 4K TV
     * behind an adapter that can't carry 4K60 runs at 30Hz. With the phone's own panel off the
     * TV also paces every app on the phone, so the whole console then runs at 30 fps.
     *
     * @param highRefresh false: the highest resolution at 60Hz (what games and emulators are
     *   paced for; 50Hz-only TVs get 50Hz). true: the highest refresh rate up to 120Hz, then the
     *   highest resolution at that rate.
     */
    fun pick(modes: List<TvMode>, highRefresh: Boolean): TvMode? {
        val smooth = modes.filter { it.refreshRate >= 59f && it.refreshRate <= MAX_HZ }
            .ifEmpty { modes.filter { it.refreshRate >= 49f && it.refreshRate <= MAX_HZ } }
        if (smooth.isEmpty()) return null
        return if (highRefresh) {
            smooth.maxWith(compareBy<TvMode> { it.refreshRate.roundHz() }.thenBy { it.area })
        } else {
            smooth.maxWith(compareBy<TvMode> { it.area }.thenByDescending { abs(it.refreshRate - 60f) })
        }
    }

    /** 59.94 and 60.000004 are both "60". */
    private fun Float.roundHz(): Int = kotlin.math.round(this).toInt()
}

object DisplayProfiles {
    /**
     * Landscape width in dp that the docked UI is laid out for. 960dp is the Android TV
     * convention (1920x1080 at density 320), so layouts look the same at any render size.
     */
    const val TV_DP_WIDTH = 960

    /** Aspect ratios closer than this are treated as equal (avoids 1-2px churn). */
    private const val ASPECT_TOLERANCE = 0.01

    /**
     * Computes the logical display profile for a TV.
     *
     * Rules:
     *  1. Match the TV's aspect ratio exactly.
     *  2. Render at the TV's resolution if the panel can hold it; otherwise the largest size
     *     with that aspect ratio that fits inside the panel (the TV upscales).
     *  3. Never exceed the physical panel, so the GPU never renders more pixels than it
     *     could natively.
     *
     * @param panel physical panel size, natural orientation (e.g. 1440x3088 for an S23 Ultra).
     * @param tv the external display's active mode, any orientation (e.g. 3840x2160).
     * @param aspect long/short ratio to render at instead of the TV's own (user calibration).
     * @param maxShort cap on the short side (user "Resolution" setting), for performance.
     */
    fun compute(
        panel: PixelSize,
        tv: PixelSize,
        tvDpWidth: Int = TV_DP_WIDTH,
        aspect: Double? = null,
        maxShort: Int? = null,
    ): RenderProfile {
        val tvAspect = aspect ?: (tv.long.toDouble() / tv.short)
        val panelAspect = panel.long.toDouble() / panel.short

        // Largest box with the TV's aspect ratio that fits in the panel.
        var long: Double
        var short: Double
        if (abs(panelAspect - tvAspect) / tvAspect < ASPECT_TOLERANCE) {
            long = panel.long.toDouble(); short = panel.short.toDouble()
        } else if (panelAspect > tvAspect) {
            // Panel is wider than the TV (typical phone vs 16:9): height-limited.
            short = panel.short.toDouble(); long = short * tvAspect
        } else {
            // TV is wider than the panel (ultrawide monitor): width-limited.
            long = panel.long.toDouble(); short = long / tvAspect
        }

        // Downscale to the TV's own resolution when it is smaller (e.g. a 1080p TV), and to the
        // user's resolution cap. Keeps the aspect ratio.
        val cap = min(tv.short, maxShort ?: Int.MAX_VALUE).toDouble()
        if (cap < short) {
            long *= cap / short; short = cap
        }

        val l = even(long)
        val s = even(short)
        val size = if (panel.isPortrait) PixelSize(s, l) else PixelSize(l, s)
        // Fit a tvDpWidth x (tvDpWidth * 9/16) dp canvas, so a 4:3 or 21:9 picture never
        // squeezes the UI vertically or horizontally.
        val scale = min(l.toDouble() / tvDpWidth, s.toDouble() / (tvDpWidth * 9.0 / 16))
        val density = (scale * 160).roundToInt().coerceAtLeast(120)
        return RenderProfile(size, density)
    }

    private fun even(v: Double): Int {
        val r = v.roundToInt()
        return if (r % 2 == 0) r else r - 1
    }
}

/** Parsed output of `wm size` / `wm density`, used to restore the user's own overrides exactly. */
data class WmState(val physical: String?, val override: String?)

object WmParser {
    /**
     * Parses lines like:
     * ```
     * Physical size: 1440x3088
     * Override size: 1080x2316
     * ```
     * (and the equivalent `Physical density:` / `Override density:` lines).
     */
    fun parse(output: String): WmState {
        var physical: String? = null
        var override: String? = null
        output.lineSequence().forEach { line ->
            val idx = line.indexOf(':')
            if (idx < 0) return@forEach
            val key = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            when {
                key.startsWith("physical") -> physical = value
                key.startsWith("override") -> override = value
            }
        }
        return WmState(physical, override)
    }
}
