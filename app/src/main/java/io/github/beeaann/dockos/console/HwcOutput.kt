package io.github.beeaann.dockos.console

import io.github.beeaann.dockos.diagnostics.DebugLog
import io.github.beeaann.dockos.privileged.Privileged
import kotlin.math.abs

/** One of the TV's output modes as the display hardware numbers it. */
data class HwcConfig(val index: Int, val mode: TvMode)

/**
 * Switches the TV's real HDMI output mode through Qualcomm's display HAL
 * (`vendor.qti.hardware.display.config.IDisplayConfig`), on Snapdragon phones.
 *
 * Why not Android's own `cmd display set-user-preferred-display-mode`: on Snapdragon Galaxy
 * phones (seen on an S23 Ultra, One UI / Android 16) it only changes what Android *thinks* the TV
 * runs at. SurfaceFlinger keeps the HDMI link at the mode the hardware picked when the TV was
 * plugged in (the highest resolution, often 4K30 behind a USB-C hub), so a "1080p" picture ends
 * up in the top-left quarter of a 4K signal. Switching the hardware's active config instead
 * really changes the signal, and the hardware scales Android's picture to fill it.
 *
 * Android keeps believing the TV runs at its original mode, so [ConsoleState.output] carries the
 * real one. The hardware falls back to its own mode on a replug, so this is re-applied on every
 * dock and checked periodically while docked.
 *
 * The service is reachable with ADB-shell identity through `service call`. Transaction codes are
 * the AIDL method order (FIRST_CALL_TRANSACTION + n), read from the interface's NDK library:
 * 1 isDisplayConnected, 4 getConfigCount, 5 getActiveConfig, 6 setActiveConfig,
 * 7 getDisplayAttributes. Display type 2 is the external display (1 is the phone's panel).
 */
object HwcOutput {
    private const val TAG = "DockOS/Hwc"
    private const val SERVICE = "vendor.qti.hardware.display.config.IDisplayConfig/default"
    private const val EXTERNAL = 2
    private const val TX_IS_CONNECTED = 1
    private const val TX_CONFIG_COUNT = 4
    private const val TX_ACTIVE_CONFIG = 5
    private const val TX_SET_ACTIVE_CONFIG = 6
    private const val TX_ATTRIBUTES = 7
    private const val MAX_CONFIGS = 64
    /** Line markers between replies; a reply's ASCII column can contain any printable character, but never at a line start. */
    private const val SEP = "DOCKOS_SEP"
    private const val CFG = "DOCKOS_CFG:"

    /** Configs of the TV currently plugged in, keyed by Android display id (they don't change while connected). */
    private var cache: Pair<Int, List<HwcConfig>>? = null
    /** This phone has no usable Qualcomm display service: don't ask again this process. */
    @Volatile private var unsupported = false

    private fun call(tx: Int, vararg args: Int) =
        "service call $SERVICE $tx" + args.joinToString("") { " i32 $it" }

    /** Every output config of the TV, or null when the service isn't there (non-Qualcomm phone) or no TV is connected. */
    suspend fun configs(displayId: Int): List<HwcConfig>? {
        if (unsupported) return null
        cache?.let { (id, list) -> if (id == displayId) return list }
        val head = Privileged.exec("${call(TX_IS_CONNECTED, EXTERNAL)}; echo $SEP; ${call(TX_CONFIG_COUNT, EXTERNAL)}", timeoutMs = 4_000)
            ?: return null // enhanced mode off: try again later
        val (connected, count) = sections(head.output).map { parcelInt(it) }.let { it.getOrNull(0) to it.getOrNull(1) }
        if (connected == null) {
            // "service not found" / exception: not a Qualcomm display HAL.
            unsupported = !head.output.contains("Parcel(")
            DebugLog.i(TAG, "display config service unavailable: ${head.output.take(200)}")
            return null
        }
        if (connected != 1 || count == null || count <= 0) return null
        val script = (0 until minOf(count, MAX_CONFIGS)).joinToString("; ") { "echo $CFG$it; ${call(TX_ATTRIBUTES, it, EXTERNAL)}" }
        val r = Privileged.exec(script, timeoutMs = 8_000) ?: return null
        val list = parseConfigs(r.output)
        DebugLog.d(TAG) { "TV configs: ${list.joinToString { "${it.index}=${it.mode}" }}" }
        if (list.isNotEmpty()) cache = displayId to list
        return list.ifEmpty { null }
    }

    /** The config the hardware is driving the TV with right now. */
    suspend fun active(displayId: Int): HwcConfig? {
        val list = configs(displayId) ?: return null
        val r = Privileged.exec(call(TX_ACTIVE_CONFIG, EXTERNAL), timeoutMs = 3_000) ?: return null
        val index = parcelInt(r.output) ?: return null
        return list.firstOrNull { it.index == index }
    }

    /** Switches the HDMI output to [config]. True when the hardware reports it as active afterwards. */
    suspend fun set(config: HwcConfig): Boolean {
        val r = Privileged.exec("${call(TX_SET_ACTIVE_CONFIG, EXTERNAL, config.index)}; echo $SEP; ${call(TX_ACTIVE_CONFIG, EXTERNAL)}", timeoutMs = 5_000)
            ?: return false
        val parts = sections(r.output)
        val status = parcelWords(parts.getOrElse(0) { "" }).firstOrNull()
        val now = parcelInt(parts.getOrElse(1) { "" })
        DebugLog.i(TAG, "set config ${config.index} (${config.mode}) -> status=$status active=$now")
        return status == 0L && now == config.index
    }

    /** The TV was unplugged: its configs and numbering may differ next time. */
    fun forget() {
        cache = null
    }

    // ------------------------------------------------------------------ parsing (unit tested)

    internal fun sections(output: String): List<String> = output.split(Regex("(?m)^$SEP\\s*$"))

    /** 32-bit words of a `service call` reply ("Result: Parcel(00000000 00000015 '........')", possibly over several lines). */
    internal fun parcelWords(output: String): List<Long> {
        val cleaned = output.replace(Regex("'[^']*'"), " ").replace(Regex("0x[0-9a-fA-F]{8}:"), " ")
        return Regex("""(?<![0-9a-fA-Fx])[0-9a-fA-F]{8}(?![0-9a-fA-F])""").findAll(cleaned).map { it.value.toLong(16) }.toList()
    }

    /** The int returned by a call whose status word is OK, else null. */
    internal fun parcelInt(output: String): Int? {
        val w = parcelWords(output)
        return if (w.size >= 2 && w[0] == 0L) w[1].toInt() else null
    }

    /**
     * Parses "DOCKOS_CFG:<index>" sections of getDisplayAttributes replies. The reply is: status, non-null
     * marker, parcelable size, vsyncPeriod (ns), xRes, yRes, xDpi, yDpi, panelType, isYuv.
     */
    internal fun parseConfigs(output: String): List<HwcConfig> =
        output.split(Regex("(?m)^$CFG")).drop(1).mapNotNull { section ->
            val index = section.trimStart().takeWhile { it.isDigit() }.toIntOrNull() ?: return@mapNotNull null
            val w = parcelWords(section.trimStart().dropWhile { it.isDigit() })
            if (w.size < 6 || w[0] != 0L || w[1] != 1L) return@mapNotNull null
            val vsyncNs = w[3]
            val width = w[4].toInt()
            val height = w[5].toInt()
            if (vsyncNs <= 0 || width <= 0 || height <= 0) return@mapNotNull null
            HwcConfig(index, TvMode(PixelSize(width, height), 1e9f / vsyncNs))
        }

    /** The hardware config for an Android mode: same resolution, refresh rate within half a hertz (lowest index wins). */
    fun match(configs: List<HwcConfig>, mode: TvMode): HwcConfig? =
        configs.filter { it.mode.size == mode.size && abs(it.mode.refreshRate - mode.refreshRate) < 0.5f }.minByOrNull { it.index }
}
