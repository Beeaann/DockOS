package io.github.beeaann.dockos.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Interface sound effects (moving, selecting, launching…). */
enum class SoundLevel(val label: String, val volume: Float) {
    OFF("Off", 0f), LOW("Low", 0.525f), MEDIUM("Medium", 0.975f), HIGH("High", 1.5f),
}

enum class ThemeMode(val label: String) { SYSTEM("System default"), LIGHT("Light"), DARK("Dark") }

/** Picture shape sent to the TV. AUTO matches the TV's own resolution; CUSTOM comes from calibration. */
enum class AspectMode(val label: String, val ratio: Double?) {
    AUTO("Match TV", null),
    R16_9("16:9", 16.0 / 9),
    R16_10("16:10", 16.0 / 10),
    R21_9("21:9", 21.0 / 9),
    R4_3("4:3", 4.0 / 3),
    CUSTOM("Custom", null),
}

/** Cap on the rendered picture's short side. Lower = higher frame rates and less heat. */
enum class RenderResolution(val label: String, val maxShort: Int?) {
    AUTO("Auto (best the phone can do)", null),
    P1440("1440p", 1440),
    P1080("1080p (smoother)", 1080),
    P720("720p (smoothest)", 720),
}

/**
 * Which of the TV's output modes to use. Android always picks the highest resolution, even when
 * the adapter or TV input can only do it at 30Hz (common with 4K TVs), so DockOS picks instead.
 */
enum class TvOutput(val label: String) {
    /** Highest resolution at 60Hz: what games and emulators are paced for. */
    SMOOTH("60Hz (best for games)"),
    /** Highest refresh rate (up to 120Hz), then resolution. */
    HIGH_REFRESH("Highest refresh rate"),
    /** Leave Android's choice alone. */
    TV_DEFAULT("TV default"),
}

/** Dashboard and system UI size on the TV, as the dp width of the landscape canvas (wider = smaller UI). */
enum class UiSize(val label: String, val dpWidth: Int) {
    EXTRA_SMALL("Extra small", 1600),
    SMALL("Small", 1280),
    LARGE("Large", 960),
}

/**
 * Frame rate limit while docked. Only rates the phone's own display can run at: Android paces
 * every app, and the mirrored TV picture, by the phone panel's refresh rate (even with the panel
 * off), and can only divide that rate evenly. On an S23 Ultra that is 120, 96, 60, 48, 30, 24, 10.
 */
enum class FrameRateLimit(val label: String, val fps: Int) {
    FPS_30("30 fps", 30),
    FPS_60("60 fps", 60),
    FPS_96("96 fps", 96),
    FPS_120("120 fps", 120),
}

/** Everything under Settings → TV. */
data class TvSettings(
    val aspect: AspectMode = AspectMode.AUTO,
    /** Long/short ratio chosen in the picture-shape calibration; used when [aspect] is CUSTOM. */
    val customAspect: Double = 16.0 / 9,
    val resolution: RenderResolution = RenderResolution.AUTO,
    val uiSize: UiSize = UiSize.SMALL,
    /** Extra screen-area inset for TVs that crop the edges (overscan), as a fraction per side. */
    val overscanX: Float = 0f,
    val overscanY: Float = 0f,
    val panelOff: Boolean = true,
    val hideNavBar: Boolean = true,
    val lockLandscape: Boolean = true,
    val hideCutout: Boolean = true,
    val closeOtherGames: Boolean = true,
    val performanceMode: Boolean = true,
    val output: TvOutput = TvOutput.SMOOTH,
    /** Overlay in the top-left corner (over games too) showing the TV's refresh rate. */
    val showRefreshRate: Boolean = false,
    /** Overlay in the top-left corner showing frames per second drawn to the TV. */
    val showFps: Boolean = false,
    /** Highest frame rate while docked; DockOS lifts Android's 60Hz caps (power saving, Motion smoothness) up to it. */
    val frameRate: FrameRateLimit = FrameRateLimit.FPS_120,
) {
    /** Either overlay is on. */
    val statsOverlay: Boolean get() = showRefreshRate || showFps

    /** The aspect ratio to render at, or null to match the TV. */
    val aspectRatio: Double?
        get() = if (aspect == AspectMode.CUSTOM) customAspect else aspect.ratio
}

/** User preferences, exposed as flows so the UI reacts immediately. */
object ConsoleSettings {
    private const val K_THEME = "theme"
    private const val K_HOME_DECLINED = "home_prompt_declined"
    private const val K_HIDE_DEBUG_NOTIFICATION = "hide_debug_notification"
    private const val K_GUIDE_HOME = "guide_button_home"
    private const val K_DEBUG_LOG = "debug_log"
    private lateinit var prefs: SharedPreferences

    private val _theme = MutableStateFlow(ThemeMode.SYSTEM)
    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()

    private val _homePromptDeclined = MutableStateFlow(false)
    /** Fallback (no enhanced mode) only: the user declined making DockOS the home app; don't ask on every launch. */
    val homePromptDeclined: StateFlow<Boolean> = _homePromptDeclined.asStateFlow()

    fun setHomePromptDeclined(declined: Boolean) {
        _homePromptDeclined.value = declined
        prefs.edit { putBoolean(K_HOME_DECLINED, declined) }
    }

    private val _hideDebugNotification = MutableStateFlow(true)
    /** Snooze Android's "Wireless debugging connected" notification that enhanced mode causes. */
    val hideDebugNotification: StateFlow<Boolean> = _hideDebugNotification.asStateFlow()

    fun setHideDebugNotification(hide: Boolean) {
        _hideDebugNotification.value = hide
        prefs.edit { putBoolean(K_HIDE_DEBUG_NOTIFICATION, hide) }
    }

    private val _uiSounds = MutableStateFlow(SoundLevel.MEDIUM)
    val uiSounds: StateFlow<SoundLevel> = _uiSounds.asStateFlow()

    fun setUiSounds(level: SoundLevel) {
        _uiSounds.value = level
        prefs.edit { putString("ui_sounds", level.name) }
    }

    private val _guideButtonHome = MutableStateFlow(true)
    /**
     * The controller's Guide/Home button always returns to DockOS while the console is on, even in
     * apps that swallow it (RetroArch opens its own menu with it). Holding it sends it to the game.
     */
    val guideButtonHome: StateFlow<Boolean> = _guideButtonHome.asStateFlow()

    fun setGuideButtonHome(on: Boolean) {
        _guideButtonHome.value = on
        prefs.edit { putBoolean(K_GUIDE_HOME, on) }
    }

    private val _debugLog = MutableStateFlow(false)
    /** Record a detailed debug log to a file (off by default; for testing and bug reports). */
    val debugLog: StateFlow<Boolean> = _debugLog.asStateFlow()

    fun setDebugLog(on: Boolean) {
        _debugLog.value = on
        prefs.edit { putBoolean(K_DEBUG_LOG, on) }
    }

    private val _tv = MutableStateFlow(TvSettings())
    val tv: StateFlow<TvSettings> = _tv.asStateFlow()

    fun updateTv(change: (TvSettings) -> TvSettings) {
        _tv.update(change)
        val t = _tv.value
        prefs.edit {
            putString("tv_aspect", t.aspect.name)
            putFloat("tv_custom_aspect", t.customAspect.toFloat())
            putString("tv_resolution", t.resolution.name)
            putString("tv_ui_size", t.uiSize.name)
            putFloat("tv_overscan_x", t.overscanX)
            putFloat("tv_overscan_y", t.overscanY)
            putBoolean("tv_panel_off", t.panelOff)
            putBoolean("tv_hide_nav", t.hideNavBar)
            putBoolean("tv_lock_landscape", t.lockLandscape)
            putBoolean("tv_hide_cutout", t.hideCutout)
            putBoolean("tv_close_other", t.closeOtherGames)
            putBoolean("tv_performance", t.performanceMode)
            putString("tv_output", t.output.name)
            putBoolean("tv_show_refresh", t.showRefreshRate)
            putBoolean("tv_show_fps", t.showFps)
            putString("tv_frame_rate", t.frameRate.name)
        }
    }

    fun init(context: Context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _theme.value = enumPref(K_THEME, ThemeMode.SYSTEM)
        _homePromptDeclined.value = prefs.getBoolean(K_HOME_DECLINED, false)
        _hideDebugNotification.value = prefs.getBoolean(K_HIDE_DEBUG_NOTIFICATION, true)
        _uiSounds.value = enumPref("ui_sounds", SoundLevel.MEDIUM)
        val d = TvSettings()
        _tv.value = TvSettings(
            aspect = enumPref("tv_aspect", d.aspect),
            customAspect = prefs.getFloat("tv_custom_aspect", d.customAspect.toFloat()).toDouble(),
            resolution = enumPref("tv_resolution", d.resolution),
            uiSize = enumPref("tv_ui_size", d.uiSize),
            overscanX = prefs.getFloat("tv_overscan_x", d.overscanX),
            overscanY = prefs.getFloat("tv_overscan_y", d.overscanY),
            panelOff = prefs.getBoolean("tv_panel_off", d.panelOff),
            hideNavBar = prefs.getBoolean("tv_hide_nav", d.hideNavBar),
            lockLandscape = prefs.getBoolean("tv_lock_landscape", d.lockLandscape),
            hideCutout = prefs.getBoolean("tv_hide_cutout", d.hideCutout),
            closeOtherGames = prefs.getBoolean("tv_close_other", d.closeOtherGames),
            performanceMode = prefs.getBoolean("tv_performance", d.performanceMode),
            output = enumPref("tv_output", d.output),
            showRefreshRate = prefs.getBoolean("tv_show_refresh", d.showRefreshRate),
            showFps = prefs.getBoolean("tv_show_fps", d.showFps),
            frameRate = enumPref("tv_frame_rate", d.frameRate),
        )
        _guideButtonHome.value = prefs.getBoolean(K_GUIDE_HOME, true)
        _debugLog.value = prefs.getBoolean(K_DEBUG_LOG, false)
    }

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E): E =
        prefs.getString(key, null)?.let { runCatching { enumValueOf<E>(it) }.getOrNull() } ?: default

    fun setTheme(mode: ThemeMode) {
        _theme.value = mode
        prefs.edit { putString(K_THEME, mode.name) }
    }
}
