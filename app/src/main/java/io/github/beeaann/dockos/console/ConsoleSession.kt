package io.github.beeaann.dockos.console

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import io.github.beeaann.dockos.diagnostics.DebugLog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import io.github.beeaann.dockos.input.GuideButton
import io.github.beeaann.dockos.library.RunningGames
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.ConsoleSettings
import io.github.beeaann.dockos.settings.TvOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

data class ConsoleState(
    val active: Boolean = false,
    val tv: ExternalDisplay? = null,
    val panelOff: Boolean = false,
    val profile: RenderProfile? = null,
    val homeTakenSilently: Boolean = false,
    val notice: String? = null,
    /** This TV dropped the signal at a mode DockOS picked: "60" = high refresh rates fail, "off" = 60Hz failed too. */
    val tvLimit: String? = null,
    /**
     * The HDMI signal's real mode when DockOS set it in the display hardware ([HwcOutput]).
     * Android keeps reporting the TV at its plug-in mode then, so [tv] alone would be wrong.
     */
    val output: TvMode? = null,
) {
    val docked: Boolean get() = tv != null
    /** What the TV is really receiving. */
    val outputMode: TvMode? get() = output ?: tv?.let { TvMode(it.size, it.refreshRate) }
}

/**
 * The console "power state". Turning the console on = launching DockOS; turning it off =
 * Exit console. Owns every system change DockOS makes and guarantees each one is undone.
 *
 * Lifecycle rules (see docs/DESIGN.md, "Session lifecycle"):
 *  - Dock:   panel off immediately; TV aspect profile and docked tweaks (landscape lock, hidden
 *            navigation buttons) applied when the dashboard is visible (never under a running
 *            game, many restart on a density or resource change).
 *  - Undock: panel on immediately so whatever is on screen continues in handheld mode;
 *            the profile and tweaks are restored the next time the dashboard is visible.
 *  - Exit:   undo everything, give home back, go to the phone launcher.
 *
 * The phone panel is a *desired* state, not a one-shot command: Android turns it back on after
 * display configuration changes, waking from sleep and similar events, so DockOS re-asserts it
 * whenever one of those happens while docked.
 *
 * Changes are persisted to prefs before being made so a crash or process death can still
 * restore them later.
 */
@SuppressLint("StaticFieldLeak") // Holds the application context only.
object ConsoleSession {
    private const val TAG = "DockOS/Session"
    private const val PREFS = "console_session"
    private const val K_ACTIVE = "active"
    private const val K_PREV_HOME = "prev_home"
    private const val K_ORIG_SAVED = "orig_saved"
    private const val K_ORIG_SIZE = "orig_size"         // "" = no override
    private const val K_ORIG_DENSITY = "orig_density"   // "" = no override
    private const val K_PROFILE_APPLIED = "profile_applied"
    private const val K_PANEL_OFF_REQUESTED = "panel_off_requested"
    private const val K_TUNED_GAMES = "tuned_games"
    /** Display id DockOS set an output mode on (cleared again on Exit console). */
    private const val K_OUTPUT_DISPLAY = "output_display"
    /** A refused output-mode request isn't repeated on every sync, only after this long. */
    private const val OUTPUT_RETRY_MS = 15_000L
    /** Original `peak_refresh_rate` while DockOS caps it for the TV ("" = was unset). */
    private const val K_PEAK_ORIG = "peak_refresh_orig"
    /** A TV gone for less than this is an HDMI link blip, not an undock. */
    private const val UNDOCK_GRACE_MS = 3_000L
    /** A link drop this soon after switching the TV's mode is blamed on the mode. */
    private const val SWITCH_FAILURE_WINDOW_MS = 30_000L
    const val LIMIT_60 = "60"
    const val LIMIT_OFF = "off"
    private const val PANEL_RECHECK_MIN_INTERVAL_MS = 5_000L
    /** How often the hardware output mode is checked while docked (Android can reset it, e.g. on a game's frame-rate request). */
    private const val HWC_WATCH_MS = 10_000L
    /**
     * The phone's own refresh-rate settings as they were before docking, "key=value" lines
     * ("null" = unset), saved before [applyFrameRate] changes them and put back on undock/exit.
     */
    private const val K_FRAME_RATE_ORIG = "frame_rate_orig"
    /** Settings [applyFrameRate] changes: namespace, key. */
    private val FRAME_RATE_KEYS = listOf(
        "global" to "low_power",              // Power saving mode caps every display at 60Hz
        "secure" to "refresh_rate_mode",      // Samsung Motion smoothness: 0 = Standard (60Hz)
        "system" to "peak_refresh_rate",
        "system" to "min_refresh_rate",
    )

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private val homeMutex = Mutex()

    private val _state = MutableStateFlow(ConsoleState())
    val state: StateFlow<ConsoleState> = _state.asStateFlow()

    private var monitor: DockMonitor? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var dashboardVisible = false
    /** Exit console is in progress: the dashboard must not turn the console back on meanwhile. */
    @Volatile private var exiting = false
    private var panelCheck: Job? = null
    private var previewJob: Job? = null
    private var lastPanelCommandAt = 0L
    private var screenReceiverRegistered = false
    /** Physical panel size; never changes, so it is only queried once. */
    private var panelSize: PixelSize? = null
    /** Aspect ratio being previewed by the picture-shape calibration, overriding settings. */
    private var previewAspect: Double? = null
    /** Last output mode asked for ("displayId:mode") and when, see [applyOutputMode]. */
    private var outputRequest: String? = null
    private var outputRequestAt = 0L
    private var outputFailed = false
    /** Capping peak_refresh_rate didn't change the TV's rate on this phone: don't try again. */
    private var peakCapFailed = false
    /** A mode switch was requested and SurfaceFlinger hasn't been checked to follow it yet. */
    private var outputVerifyPending = false
    private var pendingUndock: Job? = null
    private var lastSwitch: Pair<String, TvMode>? = null
    private var lastSwitchAt = 0L
    private var droppedSwitch: Pair<String, TvMode>? = null
    /** Re-checks the hardware output mode while docked, see [startHwcWatch]. */
    private var hwcWatch: Job? = null
    /** Frame rate [applyFrameRate] last set this session, so syncs don't repeat it. */
    private var frameRateApplied: Int? = null
    /** Per-TV mode limits learned from dropped signals; kept across sessions (unlike [prefs]). */
    private val tvLimits by lazy { app.getSharedPreferences("tv_limits", Context.MODE_PRIVATE) }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Waking the phone (power button, controller) powers the panel back on.
            schedulePanelCheck(400)
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
        // Process was restarted while a session was active (crash, OOM, reboot): resume it.
        if (prefs.getBoolean(K_ACTIVE, false)) resumeSession()

        // Enhanced mode often connects after docking (cold start, Wi-Fi reconnect): catch up then.
        scope.launch {
            Privileged.status.collect { status ->
                if (status == Privileged.Status.READY && _state.value.active) {
                    // The first connection is also when DockOS grants itself what the Guide button service needs.
                    GuideButton.sync(app, consoleOn = true)
                    mutex.withLock { syncDisplay() }
                }
            }
        }
        // Guide button setting changed: switch the service right away.
        scope.launch {
            ConsoleSettings.guideButtonHome.drop(1).collect { GuideButton.sync(app, _state.value.active) }
        }
        // TV settings changed: apply them right away.
        scope.launch {
            var lastOutput = ConsoleSettings.tv.value.output
            ConsoleSettings.tv.drop(1).distinctUntilChanged().collect { tv ->
                if (_state.value.active) mutex.withLock {
                    // A changed setting deserves a fresh attempt at the TV's output mode, including
                    // modes this TV dropped the signal at before.
                    if (tv.output != lastOutput) {
                        _state.value.tv?.let { tvLimits.edit(commit = true) { remove(it.name) } }
                        _state.update { it.copy(tvLimit = null) }
                    }
                    lastOutput = tv.output
                    outputRequest = null
                    outputFailed = false
                    // The stats overlay is drawn by the Guide button's accessibility service.
                    GuideButton.sync(app, consoleOn = true)
                    syncDisplay()
                }
            }
        }
    }

    sealed interface StartResult {
        data object Started : StartResult
        /** Fallback mode: show Android's "set default home app" dialog. */
        data class NeedsHomeDialog(val intent: Intent) : StartResult
    }

    /** Turns the console on. Idempotent; called every time the dashboard is shown. */
    suspend fun start(): StartResult {
        // Home pressed while Exit console is still undoing things (DockOS is still home until
        // that finishes): don't let the dashboard that opens re-take home and restart the console.
        if (exiting) return StartResult.Started
        mutex.withLock {
            if (exiting) return StartResult.Started
            if (!_state.value.active) prefs.edit(commit = true) { putBoolean(K_ACTIVE, true) }
            // Always (re)run: cheap when already running, and recovers a service that was refused earlier.
            resumeSession()
        }
        return homeMutex.withLock { if (exiting) StartResult.Started else takeHome() }
    }

    private suspend fun takeHome(): StartResult {
        HomeRole.setAliasEnabled(app, true)
        if (HomeRole.isHeld(app)) return StartResult.Started

        // Enhanced mode connects asynchronously after process start (and may have to switch
        // Wireless debugging back on); give it a moment so a cold start doesn't fall back to the
        // system "default home app" dialog.
        Privileged.awaitAvailable(6_000)

        val previous = HomeRole.currentHolder()
        if (previous != null && previous != app.packageName) {
            prefs.edit(commit = true) { putString(K_PREV_HOME, previous) }
        }
        if (previous != null && HomeRole.assign(app, app.packageName)) {
            _state.update { it.copy(homeTakenSilently = true) }
            return StartResult.Started
        }
        if (previous != null) DebugLog.w(TAG, "Could not take the HOME role silently; falling back to the system dialog")
        return HomeRole.requestIntent(app)?.let { StartResult.NeedsHomeDialog(it) } ?: StartResult.Started
    }

    private fun resumeSession() {
        _state.update { it.copy(active = true) }
        // Guide -> DockOS even in apps that swallow the button (needs enhanced mode set up once).
        GuideButton.sync(app, consoleOn = true)
        // May be refused when the process was started in the background. The service is then (re)started by START_STICKY or the next dashboard visit.
        runCatching { ContextCompat.startForegroundService(app, Intent(app, ConsoleService::class.java)) }
            .onFailure { DebugLog.w(TAG, "Could not start ConsoleService now", it) }
        if (!screenReceiverRegistered) {
            ContextCompat.registerReceiver(app, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
        if (monitor == null) {
            monitor = DockMonitor(
                app,
                onInternalChanged = {
                    // Ignore the change our own panel command just caused, and coalesce bursts
                    // into at most one command every few seconds: each one is a privileged process
                    // start that competes with the game for CPU.
                    val since = SystemClock.elapsedRealtime() - lastPanelCommandAt
                    if (since > 1_500) schedulePanelCheck(maxOf(600L, PANEL_RECHECK_MIN_INTERVAL_MS - since))
                },
            ) { tv -> scope.launch { onTvChanged(tv) } }.also { it.start() }
        }
    }

    /** Turns the console off and returns the phone to normal. */
    fun exit() {
        if (exiting) return
        exiting = true
        scope.launch {
            try {
                // Home first: the rest can take several seconds, and a Home press in the meantime
                // must already go to the phone's launcher.
                homeMutex.withLock { step("home") { restoreHome() } }
                step("guide") { GuideButton.setEnabled(app, false) }
                mutex.withLock {
                    panelCheck?.cancel()
                    pendingUndock?.cancel(); pendingUndock = null
                    monitor?.stop(); monitor = null
                    if (screenReceiverRegistered) {
                        runCatching { app.unregisterReceiver(screenReceiver) }
                        screenReceiverRegistered = false
                    }
                    setKeepAwake(false)
                    // One failing step must not leave the rest (and the session) half undone.
                    step("panel") { if (_state.value.panelOff || prefs.getBoolean(K_PANEL_OFF_REQUESTED, false)) setPanel(on = true) }
                    step("output") { restoreHwcOutput(); restoreOutputMode() }
                    step("frame rate") { restoreFrameRate() }
                    DebugLog.onUndocked()
                    step("profile") { restoreProfile(force = true) }
                    step("tweaks") { DockTweaks.restoreAll(prefs) }
                    step("games") { restoreGames() }
                    prefs.edit(commit = true) { clear() }
                    _state.value = ConsoleState()
                    app.stopService(Intent(app, ConsoleService::class.java))
                }
                // Android may block this when exit comes from the notification; the user stays where they are.
                runCatching { HomeRole.goHome(app) }
            } finally {
                exiting = false
            }
        }
    }

    /**
     * Gives home back while the console is off (DockOS was left as home, e.g. by an Exit console
     * that was interrupted) and shows the phone's launcher.
     */
    fun releaseHome() {
        if (exiting) return
        scope.launch {
            homeMutex.withLock { runCatching { restoreHome() }.onFailure { DebugLog.w(TAG, "releaseHome failed", it) } }
            prefs.edit(commit = true) { remove(K_PREV_HOME) }
            runCatching { HomeRole.goHome(app) }
        }
    }

    fun onDashboardVisible(visible: Boolean) {
        dashboardVisible = visible
        if (visible && !exiting) scope.launch { mutex.withLock { syncDisplay() } }
    }

    private suspend fun onTvChanged(tv: ExternalDisplay?) = mutex.withLock {
        DebugLog.i(TAG, "tv=$tv")
        if (tv == null) {
            if (!_state.value.docked || pendingUndock?.isActive == true) return@withLock
            // HDMI links drop and come straight back by themselves: the TV or adapter giving up on
            // a mode, an adapter re-negotiating. Only an absence longer than that is an undock;
            // undoing the docked layout for a blip leaves the phone's portrait screen on the TV.
            droppedSwitch = lastSwitch?.takeIf { SystemClock.elapsedRealtime() - lastSwitchAt < SWITCH_FAILURE_WINDOW_MS }
            pendingUndock = scope.launch {
                delay(UNDOCK_GRACE_MS)
                mutex.withLock { undock() }
            }
            return@withLock
        }
        val reconnected = pendingUndock?.isActive == true
        pendingUndock?.cancel()
        pendingUndock = null
        val wasDocked = _state.value.docked
        _state.update { it.copy(tv = tv, tvLimit = tvLimits.getString(tv.name, null)) }
        if (reconnected) {
            DebugLog.w(TAG, "HDMI link to ${tv.name} dropped and came back")
            // Dropped right after DockOS switched its mode: that mode doesn't work on this TV/adapter.
            droppedSwitch?.let { (name, mode) -> if (name == tv.name) onModeDropped(name, mode) }
            outputRequest = null
            outputFailed = false
        }
        droppedSwitch = null
        setKeepAwake(true)
        if (!wasDocked) {
            DebugLog.d(TAG) { "docked: ${tv.name} modes=${tv.modes.joinToString()}" }
            DebugLog.onDocked()
            DebugLog.snapshotLater("docked")
        }
        syncDisplay()
    }

    /** The TV stayed gone past [UNDOCK_GRACE_MS]. Caller holds [mutex]. */
    private suspend fun undock() {
        pendingUndock = null
        droppedSwitch = null
        if (!_state.value.docked) return
        _state.update { it.copy(tv = null, tvLimit = null, output = null) }
        hwcWatch?.cancel(); hwcWatch = null
        HwcOutput.forget()
        // Give the phone its screen back; leave the running app alone.
        panelCheck?.cancel()
        DebugLog.i(TAG, "undocked")
        DebugLog.onUndocked()
        outputRequest = null
        outputFailed = false
        prefs.edit(commit = true) { remove(K_OUTPUT_DISPLAY) } // the mode went with the display
        restorePeakCap()
        restoreFrameRate()
        _state.update { if (it.notice?.startsWith("TV is at") == true) it.copy(notice = null) else it }
        setKeepAwake(false)
        if (_state.value.panelOff || prefs.getBoolean(K_PANEL_OFF_REQUESTED, false)) setPanel(on = true)
        if (dashboardVisible) {
            restoreProfile()
            DockTweaks.restoreAll(prefs)
        }
    }

    /**
     * [tvName] dropped the HDMI link right after being switched to [mode]. Common with 120Hz on
     * TVs/adapters that list it but can't hold it. Remembered per TV across sessions: a high
     * refresh rate falls back to 60Hz; if 60Hz drops too, DockOS stops switching that TV.
     */
    private fun onModeDropped(tvName: String, mode: TvMode) {
        val limit = if (mode.refreshRate > 61f && tvLimits.getString(tvName, null) == null) LIMIT_60 else LIMIT_OFF
        tvLimits.edit(commit = true) { putString(tvName, limit) }
        _state.update { it.copy(tvLimit = limit) }
        DebugLog.w(TAG, "$tvName dropped the signal at $mode: limit=$limit")
    }

    /** Brings the display configuration in line with the dock state and settings. Caller holds [mutex]. */
    private suspend fun syncDisplay() {
        val s = _state.value
        if (!s.active) return
        // The TV is briefly gone (see onTvChanged): wait for it to come back or for the undock.
        if (pendingUndock?.isActive == true) return
        val settings = ConsoleSettings.tv.value
        if (s.docked) {
            // Panel first, so the phone goes dark the moment it's docked. Always re-sent: the
            // system may have powered the panel back on since last time.
            if (settings.panelOff) setPanel(on = false)
            else if (s.panelOff || prefs.getBoolean(K_PANEL_OFF_REQUESTED, false)) setPanel(on = true)
            // The TV re-syncs to the new mode and reports it as a display change, which brings us
            // back here with the new size: render for that, not for the mode being replaced.
            val switching = applyOutputMode(s.tv!!)
            applyFrameRate()
            warnIfLowRefresh(s.tv)
            if (switching) return
            if (dashboardVisible) {
                applyProfile(s.tv!!)
                DockTweaks.sync(prefs, settings)
                // Resizing the display can make Android power the panel back up.
                if (settings.panelOff) schedulePanelCheck(800)
            }
        } else if (dashboardVisible) {
            restoreProfile()
            DockTweaks.restoreAll(prefs)
        }
    }

    /**
     * Picks the TV's output mode (Settings → TV → Refresh rate).
     *
     * Android always outputs the TV's highest resolution, even when the adapter or TV input can
     * only carry it at 30Hz (common with 4K TVs on USB-C adapters). With the phone's own panel off
     * the TV then also paces every app, so the whole console runs at 30 fps. Android 12+ lets
     * shell set a preferred mode per display; DockOS sets it without persisting it, so it goes
     * away by itself when the TV is unplugged, and clears it on Exit console.
     *
     * Returns true when a switch was just requested: the display change that follows re-runs
     * [syncDisplay] with the new mode. Caller holds [mutex].
     */
    private suspend fun applyOutputMode(tv: ExternalDisplay): Boolean {
        val pref = ConsoleSettings.tv.value.output
        // Snapdragon: switch the real HDMI signal in the display hardware instead (see HwcOutput).
        HwcOutput.configs(tv.id)?.let { return applyHwcOutput(tv, it) }
        val current = TvMode(tv.size, tv.refreshRate)
        val limit = tvLimits.getString(tv.name, null)
        val target = when {
            pref == TvOutput.TV_DEFAULT || limit == LIMIT_OFF -> null
            else -> OutputModes.pick(tv.modes, highRefresh = pref == TvOutput.HIGH_REFRESH && limit == null)
        }
        // The refresh-rate cap is only for a target of 60Hz or less.
        if ((target == null || target.refreshRate > 61f) && prefs.contains(K_PEAK_ORIG)) restorePeakCap()
        if (target == null) {
            outputFailed = false
            // Back to Android's choice. If that changes the mode, the display change re-syncs.
            if (prefs.getInt(K_OUTPUT_DISPLAY, -1) == tv.id) restoreOutputMode()
            return false
        }
        // Android reports the requested resolution: make sure the HDMI output really changed.
        if (target.size == current.size && outputVerifyPending) {
            outputVerifyPending = false
            if (!surfaceFlingerOutputs(target)) {
                DebugLog.w(TAG, "SurfaceFlinger still drives ${tv.name} at its old mode after switching to $target: undoing it for this TV")
                tvLimits.edit(commit = true) { putString(tv.name, LIMIT_OFF) }
                _state.update { it.copy(tvLimit = LIMIT_OFF) }
                outputFailed = true
                restoreOutputMode()
                return true // the TV's mode changes back: the next sync renders for it
            }
        }
        if (target.sameAs(current)) {
            outputFailed = false
            return false
        }
        // Right resolution but a faster rate: the preferred mode only fixes the resolution, and
        // Android then runs it at the fastest rate allowed (1080p60 asked, 1080p120 given). Cap
        // the allowed rate instead, unless that turned out to have no effect on this phone.
        if (target.size == current.size && current.refreshRate > target.refreshRate + 1f) {
            outputFailed = false
            return if (peakCapFailed) false else capRefreshRate(target)
        }
        val key = "${tv.id}:$target"
        val now = SystemClock.elapsedRealtime()
        // A mode Android refused (or accepted without switching) isn't asked for again until the
        // TV is replugged or the setting changes: each attempt makes the TV re-sync (goes black).
        if (key == outputRequest && (outputFailed || now - outputRequestAt < OUTPUT_RETRY_MS)) return false
        outputRequest = key
        outputRequestAt = now
        prefs.edit(commit = true) { putInt(K_OUTPUT_DISPLAY, tv.id) }
        // The refresh rate must be the mode's exact float: Android matches it bit for bit.
        val cmd = "cmd display set-user-preferred-display-mode " +
            "${target.size.width} ${target.size.height} ${target.refreshRate} ${tv.id} false"
        lastSwitch = tv.name to target
        lastSwitchAt = SystemClock.elapsedRealtime()
        outputVerifyPending = true
        val r = Privileged.exec(cmd, timeoutMs = 5_000)
        DebugLog.i(TAG, "output $current -> $target ($pref, limit=$limit): ${r?.exitCode} ${r?.output.orEmpty().take(300)}")
        if (r == null) {
            // Enhanced mode unavailable: try again when it connects.
            outputRequest = null
            outputFailed = true
            return false
        }
        DebugLog.snapshotLater("output mode $target")
        outputFailed = !r.ok || r.output.contains("Exception", ignoreCase = true) || r.output.contains("Error", ignoreCase = true)
        if (outputFailed) return false
        // Some builds accept the mode without switching to it: carry on at the current mode then.
        // The TV takes several seconds to re-sync (6.5-12 s seen on a Panasonic).
        scope.launch {
            delay(20_000)
            mutex.withLock {
                val now = _state.value.tv ?: return@withLock
                if (now.id != tv.id) return@withLock
                if (now.size != target.size) {
                    DebugLog.w(TAG, "TV is still at $now after asking for $target")
                    outputFailed = true
                    syncDisplay()
                    return@withLock
                }
            }
        }
        return true
    }

    /**
     * [applyOutputMode] through the display hardware. Android isn't told: it keeps rendering for
     * the TV's plug-in mode and the hardware scales that picture to the new signal, so nothing on
     * Android's side re-syncs and this always returns false. Caller holds [mutex].
     */
    private suspend fun applyHwcOutput(tv: ExternalDisplay, configs: List<HwcConfig>): Boolean {
        val pref = ConsoleSettings.tv.value.output
        // Android-level switching from an earlier version (or a manual test) only shrinks the
        // picture into a corner on these phones: undo it.
        if (prefs.getInt(K_OUTPUT_DISPLAY, -1) >= 0) restoreOutputMode()
        if (prefs.contains(K_PEAK_ORIG)) restorePeakCap()
        val androidMode = TvMode(tv.size, tv.refreshRate)
        // Learned limits come from Android-level switching, which can't work here: ignored.
        val target = when (pref) {
            TvOutput.TV_DEFAULT -> androidMode
            else -> OutputModes.pick(tv.modes, highRefresh = pref == TvOutput.HIGH_REFRESH) ?: androidMode
        }
        val want = HwcOutput.match(configs, target)
        val active = HwcOutput.active(tv.id)
        if (want == null || active == null) {
            DebugLog.w(TAG, "no hardware config for $target (active=${active?.mode})")
            _state.update { it.copy(output = active?.mode?.takeUnless { m -> m.sameAs(androidMode) }) }
            return false
        }
        if (active.index != want.index) {
            val key = "hwc:${tv.id}:${want.index}"
            // A refused switch isn't retried on every sync: each attempt makes the TV re-sync (goes black).
            if (key == outputRequest && outputFailed && SystemClock.elapsedRealtime() - outputRequestAt < OUTPUT_RETRY_MS) return false
            outputRequest = key
            outputRequestAt = SystemClock.elapsedRealtime()
            val ok = HwcOutput.set(want)
            DebugLog.i(TAG, "HDMI output ${active.mode} -> ${want.mode} ($pref): ok=$ok")
            DebugLog.snapshotLater("hardware output ${want.mode}")
            if (!ok) {
                outputFailed = true
                val now = HwcOutput.active(tv.id)
                _state.update { it.copy(output = now?.mode?.takeUnless { m -> m.sameAs(androidMode) }) }
                return false
            }
        }
        outputFailed = false
        if (tvLimits.contains(tv.name)) tvLimits.edit(commit = true) { remove(tv.name) }
        _state.update { s -> s.copy(output = want.mode.takeUnless { m -> m.sameAs(androidMode) }, tvLimit = null) }
        if (_state.value.output != null) startHwcWatch() else { hwcWatch?.cancel(); hwcWatch = null }
        return false
    }

    /**
     * Frame rate limit (Settings → TV → Frame rate limit). Android paces every app, and the
     * mirrored TV picture, by the phone panel's refresh rate, even with the panel off. Two phone
     * settings hold that at 60Hz: Power saving mode and Samsung's Motion smoothness "Standard".
     * While docked (the phone is usually charging) DockOS turns both off and pins the panel's
     * rate to the limit with Android's peak/min refresh rate; everything is put back exactly on
     * undock and Exit console.
     *
     * Only on phones where DockOS drives the HDMI output in hardware ([HwcOutput]): elsewhere the
     * peak refresh rate is used by [capRefreshRate] to steer the TV's own mode. Caller holds [mutex].
     */
    private suspend fun applyFrameRate() {
        if (_state.value.output == null && HwcOutput.configs(_state.value.tv?.id ?: return) == null) return
        val fps = ConsoleSettings.tv.value.frameRate.fps
        if (frameRateApplied == fps && prefs.contains(K_FRAME_RATE_ORIG)) return
        if (!prefs.contains(K_FRAME_RATE_ORIG)) {
            val read = Privileged.exec(FRAME_RATE_KEYS.joinToString("; ") { (ns, k) -> "echo \"$k=$(settings get $ns $k)\"" })
                ?.takeIf { it.ok } ?: return
            prefs.edit(commit = true) { putString(K_FRAME_RATE_ORIG, read.output.trim()) }
        }
        val r = Privileged.exec(
            "settings put global low_power 0; settings put secure refresh_rate_mode 1; " +
                "settings put system peak_refresh_rate $fps.0; settings put system min_refresh_rate $fps.0",
        )
        DebugLog.i(TAG, "frame rate limit ${fps}fps (was ${prefs.getString(K_FRAME_RATE_ORIG, "")?.replace('\n', ' ')}) -> ${r?.exitCode}")
        if (r?.ok == true) frameRateApplied = fps
    }

    /** Puts the phone's refresh-rate settings back as they were before [applyFrameRate]. */
    private suspend fun restoreFrameRate() {
        frameRateApplied = null
        val orig = prefs.getString(K_FRAME_RATE_ORIG, null) ?: return
        val values = orig.lines().mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
        val script = FRAME_RATE_KEYS.joinToString("; ") { (ns, k) ->
            val v = values[k]
            if (v == null || v == "null" || v.isEmpty()) "settings delete $ns $k" else "settings put $ns $k ${v.filter { c -> c.isDigit() || c == '.' || c == '-' }}"
        }
        val r = Privileged.exec("$script >/dev/null 2>&1; true") ?: return // retried on the next undock/exit
        DebugLog.i(TAG, "frame rate settings restored (${orig.replace('\n', ' ')}) -> ${r.exitCode}")
        if (r.ok) prefs.edit(commit = true) { remove(K_FRAME_RATE_ORIG) }
    }

    /**
     * Android resets the hardware mode now and then (a game asking for a frame rate, display
     * power changes): put DockOS's choice back. One cheap service call every [HWC_WATCH_MS].
     */
    private fun startHwcWatch() {
        if (hwcWatch?.isActive == true) return
        hwcWatch = scope.launch {
            while (true) {
                delay(HWC_WATCH_MS)
                mutex.withLock {
                    val s = _state.value
                    val tv = s.tv
                    if (!s.active || tv == null || s.output == null || pendingUndock?.isActive == true) return@launch
                    applyOutputMode(tv)
                }
            }
        }
    }

    /** Puts the HDMI signal back to the mode Android chose (Exit console). Caller holds [mutex]. */
    private suspend fun restoreHwcOutput() {
        val s = _state.value
        hwcWatch?.cancel(); hwcWatch = null
        val tv = s.tv ?: return
        if (s.output == null) return
        val original = HwcOutput.configs(tv.id)?.let { HwcOutput.match(it, TvMode(tv.size, tv.refreshRate)) } ?: return
        val ok = HwcOutput.set(original)
        DebugLog.i(TAG, "HDMI output restored to ${original.mode}: ok=$ok")
        _state.update { it.copy(output = null) }
    }

    /**
     * Whether SurfaceFlinger's scheduler reports a display running at [target]'s resolution
     * ("activeMode={…, resolution=1920x1080, …}"). True when it can't be checked, so a dump
     * format DockOS doesn't recognise never blocks a working switch.
     */
    private suspend fun surfaceFlingerOutputs(target: TvMode): Boolean {
        // SurfaceFlinger can trail DisplayManager by a moment: look a few times before giving up.
        repeat(4) { attempt ->
            if (attempt > 0) delay(1_200)
            val out = Privileged.exec("dumpsys SurfaceFlinger 2>/dev/null | grep -E 'activeMode=\\{'", timeoutMs = 6_000)
                ?.takeIf { it.ok }?.output ?: return true
            val resolutions = Regex("""resolution=(\d+)x(\d+)""").findAll(out).map { PixelSize(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.toList()
            DebugLog.d(TAG) { "SurfaceFlinger active modes: $resolutions (want ${target.size})" }
            if (resolutions.isEmpty()) return true
            if (resolutions.any { it.long == target.size.long && it.short == target.size.short }) return true
        }
        return false
    }

    /**
     * Caps Android's allowed refresh rate (`peak_refresh_rate`) to [target]'s, which also limits
     * the TV. The phone's own panel already runs at 60Hz while HDMI is connected. The original
     * value is saved first and put back on undock, Exit console, or a setting change; if the TV
     * doesn't slow down within 3 s the cap is undone and not tried again. Caller holds [mutex].
     */
    private suspend fun capRefreshRate(target: TvMode): Boolean {
        if (prefs.contains(K_PEAK_ORIG)) return false // already capped; the check below decides
        val orig = Privileged.exec("settings get system peak_refresh_rate")?.takeIf { it.ok }?.output?.trim() ?: return false
        prefs.edit(commit = true) { putString(K_PEAK_ORIG, if (orig == "null") "" else orig) }
        val hz = target.refreshRate.roundToInt()
        val r = Privileged.exec("settings put system peak_refresh_rate $hz.0")
        DebugLog.i(TAG, "refresh cap ${hz}Hz for $target (was '$orig') -> ${r?.exitCode}")
        scope.launch {
            delay(3_000)
            mutex.withLock {
                val now = _state.value.tv ?: return@withLock
                if (now.size == target.size && now.refreshRate > target.refreshRate + 1f) {
                    DebugLog.w(TAG, "refresh cap had no effect (TV still at ${now.refreshRate}Hz): undoing it")
                    peakCapFailed = true
                    restorePeakCap()
                }
            }
        }
        return true
    }

    private suspend fun restorePeakCap() {
        val orig = prefs.getString(K_PEAK_ORIG, null) ?: return
        val value = orig.filter { it.isDigit() || it == '.' }
        val cmd = if (value.isEmpty()) "settings delete system peak_refresh_rate" else "settings put system peak_refresh_rate $value"
        val r = Privileged.exec(cmd) ?: return // retried on the next undock/exit
        DebugLog.i(TAG, "refresh cap removed ('$orig') -> ${r.exitCode}")
        if (r.ok) prefs.edit(commit = true) { remove(K_PEAK_ORIG) }
    }

    /** Gives the TV back to Android's own mode choice. */
    private suspend fun restoreOutputMode() {
        restorePeakCap()
        val id = prefs.getInt(K_OUTPUT_DISPLAY, -1)
        if (id < 0) return
        val r = Privileged.exec("cmd display clear-user-preferred-display-mode $id", timeoutMs = 5_000) ?: return
        DebugLog.i(TAG, "output mode cleared on display $id -> ${r.exitCode} ${r.output.take(200)}")
        prefs.edit(commit = true) { remove(K_OUTPUT_DISPLAY) }
        outputRequest = null
    }

    /**
     * Below 50Hz everything on the TV looks choppy. Says why when DockOS can't fix it itself:
     * refresh-rate switching is off, failed, or the TV/adapter has no faster mode at all.
     */
    private fun warnIfLowRefresh(tv: ExternalDisplay) {
        val ours = _state.value.notice?.startsWith("TV is at") == true
        val rate = _state.value.output?.refreshRate ?: tv.refreshRate
        if (rate >= 50f) {
            if (ours) _state.update { it.copy(notice = null) }
            return
        }
        val pref = ConsoleSettings.tv.value.output
        val alt = OutputModes.pick(tv.modes, highRefresh = false)
        val altName = alt?.let { "${it.size.short}p ${it.refreshRate.roundToInt()}Hz" }
        val fix = when {
            alt == null -> "This TV or adapter has no 50/60Hz mode: use an HDMI adapter that supports 4K at 60Hz."
            pref == TvOutput.TV_DEFAULT -> "Settings → TV → Refresh rate can switch it to $altName."
            tvLimits.getString(tv.name, null) == LIMIT_OFF ->
                "The TV lost the signal at $altName, so DockOS left it alone. An adapter that supports 4K at 60Hz fixes this."
            !outputFailed -> return // switching now
            Privileged.status.value != Privileged.Status.READY -> "Turn on enhanced mode so DockOS can switch it to $altName."
            else -> "Android didn't switch it to $altName. An adapter that supports 4K at 60Hz avoids this."
        }
        val text = "TV is at ${rate.roundToInt()}Hz, so motion looks choppy. $fix"
        if (_state.value.notice == null || ours) _state.update { it.copy(notice = text) }
    }

    /** Re-asserts "panel off" shortly, collapsing bursts of triggers into one command. */
    private fun schedulePanelCheck(delayMs: Long) {
        panelCheck?.cancel()
        panelCheck = scope.launch {
            delay(delayMs)
            mutex.withLock {
                val s = _state.value
                if (s.active && s.docked && ConsoleSettings.tv.value.panelOff) setPanel(on = false)
            }
        }
    }

    private suspend fun setPanel(on: Boolean) {
        if (!on) prefs.edit(commit = true) { putBoolean(K_PANEL_OFF_REQUESTED, true) }
        lastPanelCommandAt = SystemClock.elapsedRealtime()
        val log = Privileged.setInternalDisplayPower(on)
        lastPanelCommandAt = SystemClock.elapsedRealtime()
        val ok = log?.contains("OK via") == true
        DebugLog.i(TAG, "panel on=$on ok=$ok\n$log")
        if (on && ok) prefs.edit(commit = true) { remove(K_PANEL_OFF_REQUESTED) }
        _state.update {
            it.copy(
                panelOff = if (ok) !on else it.panelOff,
                notice = when {
                    log == null && !on -> "Phone screen stays on: enhanced mode is off (Settings → Enhanced mode)."
                    !ok && !on -> "Couldn't turn the phone screen off on this device."
                    ok && it.notice?.startsWith("Phone screen") == true -> null
                    ok && it.notice?.startsWith("Couldn't turn") == true -> null
                    else -> it.notice
                },
            )
        }
    }

    private suspend fun applyProfile(tv: ExternalDisplay) {
        val panel = panelSize ?: Privileged.exec("wm size")?.takeIf { it.ok }
            ?.let { WmParser.parse(it.output).physical }?.let(PixelSize::parse)
            ?.also { panelSize = it } ?: return
        val settings = ConsoleSettings.tv.value
        val profile = DisplayProfiles.compute(
            panel, tv.size,
            tvDpWidth = settings.uiSize.dpWidth,
            aspect = previewAspect ?: settings.aspectRatio,
            maxShort = settings.resolution.maxShort,
        )
        if (_state.value.profile == profile) return

        if (!prefs.getBoolean(K_ORIG_SAVED, false)) {
            val sizeState = Privileged.exec("wm size")?.takeIf { it.ok }?.let { WmParser.parse(it.output) } ?: return
            val densityState = Privileged.exec("wm density")?.takeIf { it.ok }?.let { WmParser.parse(it.output) } ?: return
            prefs.edit(commit = true) {
                putString(K_ORIG_SIZE, sizeState.override.orEmpty())
                putString(K_ORIG_DENSITY, densityState.override.orEmpty())
                putBoolean(K_ORIG_SAVED, true)
            }
        }
        prefs.edit(commit = true) { putBoolean(K_PROFILE_APPLIED, true) }
        val r = Privileged.exec("wm size ${profile.size} && wm density ${profile.density}")
        DebugLog.i(TAG, "apply $profile -> ${r?.exitCode} ${r?.output}")
        if (r?.ok == true) _state.update { it.copy(profile = profile) }
    }

    /** Restores the user's own `wm size`/`wm density` (e.g. Samsung's FHD+ setting), not just "reset". */
    private suspend fun restoreProfile(force: Boolean = false) {
        if (!force && _state.value.profile == null && !prefs.getBoolean(K_PROFILE_APPLIED, false)) return
        if (!prefs.getBoolean(K_ORIG_SAVED, false)) return
        val size = prefs.getString(K_ORIG_SIZE, "").orEmpty().ifEmpty { "reset" }
        val density = prefs.getString(K_ORIG_DENSITY, "").orEmpty().ifEmpty { "reset" }
        val r = Privileged.exec("wm size $size && wm density $density")
        DebugLog.i(TAG, "restore size=$size density=$density -> ${r?.exitCode}")
        if (r?.ok == true) {
            prefs.edit(commit = true) { remove(K_PROFILE_APPLIED); remove(K_ORIG_SAVED) }
            _state.update { it.copy(profile = null) }
        } else if (r == null) {
            _state.update { it.copy(notice = "Turn on enhanced mode to restore your screen resolution.") }
        }
    }

    /**
     * Readies the system for launching [packageName] from the dashboard:
     *  - the TV profile is in place first, so the game starts at the TV's aspect ratio;
     *  - [close] (other running games) are closed so they stop using memory and CPU;
     *  - while docked, the game is put in Android's performance game mode and allowed to fill the
     *    whole screen even if it declares a narrower maximum aspect ratio (Android 14+).
     *
     * Everything runs as one shell round trip. Per-game changes are undone on Exit console.
     * Returns the packages that were closed.
     */
    suspend fun prepareLaunch(packageName: String, isRunning: Boolean, close: Collection<String>): Collection<String> =
        mutex.withLock {
            val s = _state.value
            val settings = ConsoleSettings.tv.value
            if (s.active && s.docked) applyProfile(s.tv!!)
            val toClose = if (settings.closeOtherGames) close.filter { it != packageName } else emptyList()
            val tune = s.docked && !isRunning
            val script = buildList {
                toClose.forEach { add(RunningGames.closeScript(it)) }
                if (tune && settings.performanceMode) add("cmd game mode performance $packageName >/dev/null 2>&1")
                // Changing this restarts a running app, so only before a fresh start.
                if (tune && Build.VERSION.SDK_INT >= 34) add("pm set-user-min-aspect-ratio $packageName fullscreen >/dev/null 2>&1")
            }
            if (script.isEmpty()) return@withLock emptyList()
            if (tune) prefs.edit(commit = true) {
                putStringSet(K_TUNED_GAMES, prefs.getStringSet(K_TUNED_GAMES, emptySet()).orEmpty() + packageName)
            }
            // Short limit: the player is waiting for the game to open.
            val r = Privileged.exec(script.joinToString("\n") + "\ntrue", timeoutMs = 5_000)
            DebugLog.i(TAG, "prepareLaunch $packageName close=$toClose -> ${r?.exitCode}")
            if (r == null) emptyList() else toClose
        }

    /** A game was just launched: games often switch display mode or refresh rate, which can wake the panel. */
    fun onGameLaunched() {
        if (!_state.value.docked) return
        DebugLog.snapshotLater("game launched")
        scope.launch {
            delay(1_500); schedulePanelCheck(0)
            delay(4_000); schedulePanelCheck(0)
        }
    }

    private suspend fun restoreGames() {
        val tuned = prefs.getStringSet(K_TUNED_GAMES, emptySet()).orEmpty()
        if (tuned.isEmpty()) return
        val script = tuned.joinToString("\n") { pkg ->
            buildString {
                append("cmd game mode standard $pkg >/dev/null 2>&1")
                if (Build.VERSION.SDK_INT >= 34) append("; pm set-user-min-aspect-ratio $pkg unset >/dev/null 2>&1")
            }
        }
        Privileged.exec("$script\ntrue")
    }

    /**
     * Picture-shape calibration: renders at [aspect] live (debounced, since each change is a
     * display resize), or back to the saved setting when null.
     */
    fun previewAspect(aspect: Double?) {
        previewAspect = aspect
        previewJob?.cancel()
        previewJob = scope.launch {
            delay(if (aspect == null) 0 else 350)
            mutex.withLock { _state.value.tv?.let { if (_state.value.active) applyProfile(it) } }
        }
    }

    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            DebugLog.w(TAG, "exit: $name failed", t)
        }
    }

    private suspend fun restoreHome() {
        // Disabling the alias first makes DockOS ineligible right away, so Android falls back to the
        // phone launcher even when the role was granted through the system dialog, or when giving
        // the role back below fails (enhanced mode unavailable).
        HomeRole.setAliasEnabled(app, false)
        val previous = prefs.getString(K_PREV_HOME, null)
        if (previous != null && !HomeRole.assign(app, previous)) DebugLog.w(TAG, "Could not give the HOME role back to $previous")
    }

    @Suppress("DEPRECATION") // SCREEN_BRIGHT_WAKE_LOCK is the only way to hold the display on from a service.
    private fun setKeepAwake(on: Boolean) {
        if (on && wakeLock?.isHeld != true) {
            wakeLock = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "DockOS:docked")
                .apply { setReferenceCounted(false); acquire() }
        } else if (!on) {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
        }
    }

    fun dismissNotice() = _state.update { it.copy(notice = null) }
}
