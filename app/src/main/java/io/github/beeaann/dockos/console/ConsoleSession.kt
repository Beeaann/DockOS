package io.github.beeaann.dockos.console

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import io.github.beeaann.dockos.library.RunningGames
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.ConsoleSettings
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

data class ConsoleState(
    val active: Boolean = false,
    val tv: ExternalDisplay? = null,
    val panelOff: Boolean = false,
    val profile: RenderProfile? = null,
    val homeTakenSilently: Boolean = false,
    val notice: String? = null,
) {
    val docked: Boolean get() = tv != null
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
    private var panelCheck: Job? = null
    private var previewJob: Job? = null
    private var lastPanelCommandAt = 0L
    private var screenReceiverRegistered = false
    /** Physical panel size; never changes, so it is only queried once. */
    private var panelSize: PixelSize? = null
    /** Aspect ratio being previewed by the picture-shape calibration, overriding settings. */
    private var previewAspect: Double? = null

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
                if (status == Privileged.Status.READY && _state.value.active) mutex.withLock { syncDisplay() }
            }
        }
        // TV settings changed: apply them right away.
        scope.launch {
            ConsoleSettings.tv.drop(1).distinctUntilChanged().collect {
                if (_state.value.active) mutex.withLock { syncDisplay() }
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
        mutex.withLock {
            if (!_state.value.active) prefs.edit(commit = true) { putBoolean(K_ACTIVE, true) }
            // Always (re)run: cheap when already running, and recovers a service that was refused earlier.
            resumeSession()
        }
        return homeMutex.withLock { takeHome() }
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
        if (previous != null) Log.w(TAG, "Could not take the HOME role silently; falling back to the system dialog")
        return HomeRole.requestIntent(app)?.let { StartResult.NeedsHomeDialog(it) } ?: StartResult.Started
    }

    private fun resumeSession() {
        _state.update { it.copy(active = true) }
        // May be refused when the process was started in the background. The service is then (re)started by START_STICKY or the next dashboard visit.
        runCatching { ContextCompat.startForegroundService(app, Intent(app, ConsoleService::class.java)) }
            .onFailure { Log.w(TAG, "Could not start ConsoleService now", it) }
        if (!screenReceiverRegistered) {
            ContextCompat.registerReceiver(app, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
        if (monitor == null) {
            monitor = DockMonitor(
                app,
                onInternalChanged = {
                    // Ignore the change our own panel command just caused.
                    if (SystemClock.elapsedRealtime() - lastPanelCommandAt > 1_500) schedulePanelCheck(600)
                },
            ) { tv -> scope.launch { onTvChanged(tv) } }.also { it.start() }
        }
    }

    /** Turns the console off and returns the phone to normal. */
    fun exit() {
        scope.launch {
            mutex.withLock {
                panelCheck?.cancel()
                monitor?.stop(); monitor = null
                if (screenReceiverRegistered) {
                    runCatching { app.unregisterReceiver(screenReceiver) }
                    screenReceiverRegistered = false
                }
                setKeepAwake(false)
                if (_state.value.panelOff || prefs.getBoolean(K_PANEL_OFF_REQUESTED, false)) setPanel(on = true)
                restoreProfile(force = true)
                DockTweaks.restoreAll(prefs)
                restoreGames()
                homeMutex.withLock { restoreHome() }
                prefs.edit(commit = true) { clear() }
                _state.value = ConsoleState()
                app.stopService(Intent(app, ConsoleService::class.java))
            }
            // Android may block this when exit comes from the notification; the user stays where they are.
            runCatching { HomeRole.goHome(app) }
        }
    }

    fun onDashboardVisible(visible: Boolean) {
        dashboardVisible = visible
        if (visible) scope.launch { mutex.withLock { syncDisplay() } }
    }

    private suspend fun onTvChanged(tv: ExternalDisplay?) = mutex.withLock {
        val wasDocked = _state.value.docked
        _state.update { it.copy(tv = tv) }
        Log.i(TAG, "tv=$tv")
        when {
            tv != null -> {
                setKeepAwake(true)
                syncDisplay()
            }
            wasDocked -> {
                // Undock: give the phone its screen back immediately; leave the running app alone.
                panelCheck?.cancel()
                setKeepAwake(false)
                if (_state.value.panelOff || prefs.getBoolean(K_PANEL_OFF_REQUESTED, false)) setPanel(on = true)
                if (dashboardVisible) {
                    restoreProfile()
                    DockTweaks.restoreAll(prefs)
                }
            }
        }
    }

    /** Brings the display configuration in line with the dock state and settings. Caller holds [mutex]. */
    private suspend fun syncDisplay() {
        val s = _state.value
        if (!s.active) return
        val settings = ConsoleSettings.tv.value
        if (s.docked) {
            // Panel first, so the phone goes dark the moment it's docked. Always re-sent: the
            // system may have powered the panel back on since last time.
            if (settings.panelOff) setPanel(on = false)
            else if (s.panelOff || prefs.getBoolean(K_PANEL_OFF_REQUESTED, false)) setPanel(on = true)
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
        Log.i(TAG, "panel on=$on ok=$ok\n$log")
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
        Log.i(TAG, "apply $profile -> ${r?.exitCode} ${r?.output}")
        if (r?.ok == true) _state.update { it.copy(profile = profile) }
    }

    /** Restores the user's own `wm size`/`wm density` (e.g. Samsung's FHD+ setting), not just "reset". */
    private suspend fun restoreProfile(force: Boolean = false) {
        if (!force && _state.value.profile == null && !prefs.getBoolean(K_PROFILE_APPLIED, false)) return
        if (!prefs.getBoolean(K_ORIG_SAVED, false)) return
        val size = prefs.getString(K_ORIG_SIZE, "").orEmpty().ifEmpty { "reset" }
        val density = prefs.getString(K_ORIG_DENSITY, "").orEmpty().ifEmpty { "reset" }
        val r = Privileged.exec("wm size $size && wm density $density")
        Log.i(TAG, "restore size=$size density=$density -> ${r?.exitCode}")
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
            Log.i(TAG, "prepareLaunch $packageName close=$toClose -> ${r?.exitCode}")
            if (r == null) emptyList() else toClose
        }

    /** A game was just launched: games often switch display mode or refresh rate, which can wake the panel. */
    fun onGameLaunched() {
        if (!_state.value.docked) return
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

    private suspend fun restoreHome() {
        val previous = prefs.getString(K_PREV_HOME, null)
        if (previous != null) HomeRole.assign(app, previous)
        // Disabling the alias makes DockOS ineligible, so Android falls back to the phone launcher
        // even when the role was granted through the system dialog.
        HomeRole.setAliasEnabled(app, false)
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
