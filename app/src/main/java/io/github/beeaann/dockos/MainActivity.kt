package io.github.beeaann.dockos

import android.app.ActivityOptions
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.beeaann.dockos.console.ConsoleSession
import io.github.beeaann.dockos.console.HomeRole
import io.github.beeaann.dockos.diagnostics.DebugLog
import io.github.beeaann.dockos.diagnostics.DiagnosticsActivity
import io.github.beeaann.dockos.emulation.EmulatorLauncher
import io.github.beeaann.dockos.emulation.GameSystem
import io.github.beeaann.dockos.emulation.Launch
import io.github.beeaann.dockos.emulation.LaunchResult
import io.github.beeaann.dockos.emulation.Roms
import io.github.beeaann.dockos.emulation.Systems
import io.github.beeaann.dockos.ui.Sfx
import io.github.beeaann.dockos.library.AppEntry
import io.github.beeaann.dockos.library.AppLibrary
import io.github.beeaann.dockos.library.Art
import io.github.beeaann.dockos.library.CloseResult
import io.github.beeaann.dockos.library.RunningGames
import io.github.beeaann.dockos.privileged.AdbPairing
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.profile.FriendsResult
import io.github.beeaann.dockos.profile.PlayGamesProfile
import io.github.beeaann.dockos.settings.ConsoleSettings
import io.github.beeaann.dockos.settings.ThemeMode
import io.github.beeaann.dockos.settings.TvSettings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import io.github.beeaann.dockos.ui.ConsoleDialog
import io.github.beeaann.dockos.ui.DialogAction
import io.github.beeaann.dockos.ui.ConsoleActions
import io.github.beeaann.dockos.ui.ConsoleApp
import io.github.beeaann.dockos.ui.ConsoleUiState
import io.github.beeaann.dockos.ui.DockOsTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The console dashboard. Launching it turns the console on (DockOS becomes the home app);
 * Power → Exit console turns it off and returns to the phone's launcher.
 */
private const val TAG = "DockOS/Main"

/** Disc images: copying one for an emulator takes a few seconds, so say so. */
private val BIG_GAME_EXTENSIONS = setOf("iso", "chd", "cue", "m3u", "gdi", "cso", "pbp", "rvz", "wbfs", "xci", "nsp", "3ds", "cia")

class MainActivity : ComponentActivity(), ConsoleActions {

    private val library by lazy { AppLibrary(this) }
    private val runningGames by lazy { RunningGames(this) }
    private var apps by mutableStateOf<List<AppEntry>?>(null)
    private var running by mutableStateOf<Set<String>>(emptySet())
    private var friendsVersion by mutableIntStateOf(0)
    private var resumeTick by mutableIntStateOf(0)
    private var homeTick by mutableIntStateOf(0)
    /** Set when a game is launched, so coming back to the dashboard selects that game. */
    private var returningFromGame = false
    private var launching = false
    private var lastGameListRefresh = 0L

    /** An emulator that needs "All files access" before it can open the game the player picked. */
    private data class FileAccessPrompt(val entry: AppEntry, val from: Rect?, val pkg: String, val emulator: String)
    private var fileAccessPrompt by mutableStateOf<FileAccessPrompt?>(null)
    /** Emulators already asked about "All files access" this session, so a grant that didn't take can't loop. */
    private val fileAccessAsked = mutableSetOf<String>()
    private var lastDebugSnooze = 0L

    // Without enhanced mode, Android's "set default home app" dialog is the only way to become home.
    // Ask once; if declined, don't nag (Settings → Home button can ask again).
    // The role is granted asynchronously, so trust the dialog's result code rather than checking
    // RoleManager immediately (which can still say "not held" and would mark it declined forever).
    private val homeDialog = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK && !HomeRole.isHeld(this)) ConsoleSettings.setHomePromptDeclined(true)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startPairing() else toast("Allow notifications so you can type the pairing code")
    }

    private val romFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let(Roms::addFolder)
    }

    private val friendsConsent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        friendsVersion++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Opened by the Home button while the console is off: DockOS is still registered as home
        // (an Exit console that didn't finish, or a role Android hasn't handed back yet). Home must
        // never turn the console on, so give home back and step aside instead. Only opening DockOS
        // from the launcher starts the console.
        if (savedInstanceState == null && intent?.hasCategory(Intent.CATEGORY_HOME) == true && !ConsoleSession.state.value.active) {
            ConsoleSession.releaseHome()
            finish()
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Console turned off elsewhere (e.g. the notification's "Exit console"): close the dashboard.
        lifecycleScope.launch {
            var wasActive = false
            ConsoleSession.state.collect { s ->
                if (wasActive && !s.active) finishAndRemoveTask()
                wasActive = s.active
            }
        }

        // A ROM scan finished: merge the games into the library.
        lifecycleScope.launch {
            Roms.state.map { it.roms }.distinctUntilChanged().drop(1).collect { refreshLibrary() }
        }

        setContent {
            val session by ConsoleSession.state.collectAsStateWithLifecycle()
            val privileged by Privileged.status.collectAsStateWithLifecycle()
            val profile by PlayGamesProfile.state.collectAsStateWithLifecycle()
            val theme by ConsoleSettings.theme.collectAsStateWithLifecycle()
            val problem by Privileged.problem.collectAsStateWithLifecycle()
            val pairing by AdbPairing.stage.collectAsStateWithLifecycle()
            val hideDebug by ConsoleSettings.hideDebugNotification.collectAsStateWithLifecycle()
            val tv by ConsoleSettings.tv.collectAsStateWithLifecycle()
            val emulation by Roms.state.collectAsStateWithLifecycle()

            DisposableEffect(session.docked) {
                if (session.docked) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                onDispose { }
            }

            DockOsTheme(theme) {
              Box(Modifier.fillMaxSize()) {
                ConsoleApp(
                    ConsoleUiState(
                        session, privileged, profile, theme, apps, running, friendsVersion,
                        homeIsDockOs = HomeRole.isHeld(this@MainActivity),
                        resumeTick = resumeTick,
                        privilegedProblem = problem,
                        pairingStage = pairing,
                        developerOptionsOn = Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1,
                        homeTick = homeTick,
                        hideDebugNotification = hideDebug,
                        tv = tv,
                        emulation = emulation,
                    ),
                    this@MainActivity,
                )
                fileAccessPrompt?.let { p ->
                    val enhanced = privileged == Privileged.Status.READY
                    ConsoleDialog(
                        title = "Let ${p.emulator} open your games",
                        message = "${p.emulator} reads games straight from your game folders, so Android has to give it " +
                            "\"All files access\". Without it, games open to a black screen.",
                        actions = listOf(
                            DialogAction(if (enhanced) "Allow and play" else "Open Android settings") { allowFileAccess(p) },
                            DialogAction("Not now") { fileAccessPrompt = null },
                        ),
                        onDismiss = { fileAccessPrompt = null },
                    )
                }
              }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Sfx.setForeground(true)
        hideSystemBars()
        Privileged.refresh()
        ConsoleSession.onDashboardVisible(true)
        resumeTick++
        if (returningFromGame) {
            returningFromGame = false
            homeTick++
        }
        lifecycleScope.launch { refreshLibrary() }
        Roms.scanIfStale()
        // `dumpsys notification` is heavy; the snooze lasts an hour, so re-snooze at most every 20 minutes.
        val now = System.currentTimeMillis()
        if (ConsoleSettings.hideDebugNotification.value && now - lastDebugSnooze > 20 * 60_000) {
            lastDebugSnooze = now
            lifecycleScope.launch { Privileged.hideDebugNotification() }
        }
        // The system's own game list (Samsung Game Booster) changes rarely: re-read it every 10 minutes.
        if (now - lastGameListRefresh > 10 * 60_000) {
            lastGameListRefresh = now
            lifecycleScope.launch { if (library.refreshSystemGames()) refreshLibrary() }
        }
        lifecycleScope.launch { PlayGamesProfile.refresh(this@MainActivity) }
        lifecycleScope.launch {
            val result = ConsoleSession.start()
            if (result is ConsoleSession.StartResult.NeedsHomeDialog && !ConsoleSettings.homePromptDeclined.value) {
                homeDialog.launch(result.intent)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The Home button (controller Guide button or phone gesture) while DockOS is home.
        if (intent.hasCategory(Intent.CATEGORY_HOME)) homeTick++
    }

    override fun onPause() {
        Sfx.setForeground(false)
        ConsoleSession.onDashboardVisible(false)
        super.onPause()
    }

    private suspend fun refreshLibrary() {
        val list = library.load()
        // Show the games straight away; which ones are running is filled in once the process check returns.
        if (apps == null) apps = list + library.romEntries(Roms.state.value.roms)
        // Emulated games count as running while their emulator is still alive with that game.
        val emulatorGames = Roms.emulatorPackagesWithGames()
        val alive = runningGames.running(list.filter { it.isGame || it.lastPlayed > 0 }.map { it.packageName } + emulatorGames.keys)
        emulatorGames.keys.filter { it !in alive }.forEach(Roms::onClosed)
        running = alive + emulatorGames.filterKeys { it in alive }.values
        apps = list + library.romEntries(Roms.state.value.roms)
    }

    private fun hideSystemBars() {
        // Lay out under the (hidden) bars too. Otherwise the space the navigation bar would take
        // stays empty: a blank strip on the right in landscape with button navigation.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun tryStart(intent: Intent): Boolean = try {
        startActivity(intent); true
    } catch (e: ActivityNotFoundException) {
        false
    }

    // ---------------------------------------------------------------- ConsoleActions

    private val artPx by lazy { (resources.displayMetrics.density * 196).toInt() }

    override suspend fun art(packageName: String): Art? =
        if (packageName.startsWith("rom:")) Roms.art(packageName, artPx) else library.art(packageName, artPx)

    override suspend fun profileImage(uri: Uri, sizePx: Int): ImageBitmap? = PlayGamesProfile.loadImage(this, uri, sizePx)

    override fun launch(entry: AppEntry, from: Rect?) {
        if (launching) {
            DebugLog.w(TAG, "launch ${entry.packageName} ignored: another launch is still in progress")
            return
        }
        val rom = entry.rom
        // For an emulated game the app that actually runs is its emulator.
        val target = if (rom != null) EmulatorLauncher.packageFor(rom) else entry.packageName
        if (target == null) {
            Sfx.play(Sfx.Sound.ERROR)
            rom?.system?.let { chooseEmulator(it) }
            return
        }
        Sfx.play(Sfx.Sound.LAUNCH)
        // The game window grows out of its tile in front of the dashboard, instead of the
        // system's default slide between tasks.
        val options = from?.let {
            ActivityOptions.makeScaleUpAnimation(window.decorView, it.left, it.top, it.width(), it.height()).toBundle()
        }
        val isRunning = entry.packageName in running
        val emulatorGames = Roms.emulatorPackagesWithGames()
        // Only close other *games* (and emulators): music, video and chat apps keep running behind a game.
        val gamePackages = apps.orEmpty().filter { it.isGame && it.rom == null }.map { it.packageName }.toSet() + emulatorGames.keys
        val runningPackages = running.filterNot { it.startsWith("rom:") }.toSet()
        val others = runningPackages.filter { it != target && it in gamePackages }
        // The same emulator still has a different game open: restart it so the new game loads.
        val restartEmulator = rom != null && !isRunning && target in runningPackages
        launching = true
        val t0 = android.os.SystemClock.elapsedRealtime()
        DebugLog.d(TAG) {
            "launch ${entry.label} (${entry.packageName}) in $target running=$isRunning restartEmulator=$restartEmulator " +
                "close=$others docked=${ConsoleSession.state.value.docked} tv=${ConsoleSession.state.value.tv}"
        }
        lifecycleScope.launch {
            try {
                val ready = Privileged.status.value == Privileged.Status.READY
                // Emulators handed a file path can't read the game's folder on their own.
                var stagedPath: String? = null
                val needsAccess = if (rom != null && !isRunning) EmulatorLauncher.fileAccessPackage(rom) else null
                if (rom != null && needsAccess != null) {
                    val name = rom.system?.let { Roms.emulatorFor(it)?.first?.name } ?: needsAccess
                    when {
                        // Can't check or fix anything without enhanced mode: launch and hope the emulator has access.
                        !ready -> Unit
                        // Builds that request "All files access" (e.g. RetroArch from retroarch.com): ask once,
                        // then just launch (never loop on a grant that didn't take).
                        EmulatorLauncher.canRequestFileAccess(this@MainActivity, needsAccess) -> {
                            if (needsAccess !in fileAccessAsked && EmulatorLauncher.hasFileAccess(needsAccess) == false) {
                                fileAccessAsked += needsAccess
                                fileAccessPrompt = FileAccessPrompt(entry, from, needsAccess, name)
                                return@launch
                            }
                        }
                        // Store builds (RetroArch from Google Play) can't get it at all: hand them a copy in
                        // their own folder, which they can always read.
                        else -> {
                            if (rom.fileName.substringAfterLast('.').lowercase() in BIG_GAME_EXTENSIONS) {
                                toast("Copying ${rom.title} for $name…")
                            }
                            stagedPath = EmulatorLauncher.stage(rom, needsAccess)
                            if (stagedPath == null) {
                                Sfx.play(Sfx.Sound.ERROR)
                                toast("Couldn't copy ${rom.title} for $name")
                                return@launch
                            }
                        }
                    }
                }
                if (ready && restartEmulator) runningGames.closeQuietly(listOf(target))
                // TV profile first (so the game starts at the TV's shape), close other games, tune this one.
                val closed = if (ready) ConsoleSession.prepareLaunch(target, isRunning, others) else emptyList()
                val started = when {
                    rom == null -> library.launch(this@MainActivity, entry, options)
                    isRunning -> EmulatorLauncher.resume(this@MainActivity, target, options)
                    else -> when (val r = EmulatorLauncher.launch(this@MainActivity, rom, options, stagedPath)) {
                        is LaunchResult.Started -> true
                        is LaunchResult.NoEmulator -> { chooseEmulator(r.system); false }
                        is LaunchResult.Failed -> { Sfx.play(Sfx.Sound.ERROR); toast(r.message); false }
                    }
                }
                DebugLog.d(TAG) {
                    "launch ${entry.label}: started=$started staged=${stagedPath != null} closed=$closed " +
                        "in ${android.os.SystemClock.elapsedRealtime() - t0}ms"
                }
                if (started) {
                    if (rom != null) library.markPlayed(entry.packageName)
                    runningGames.onLaunched(target)
                    ConsoleSession.onGameLaunched()
                    returningFromGame = true
                    closed.forEach(Roms::onClosed)
                    // Update the in-memory row now so it is already in the right order when we come back.
                    val now = System.currentTimeMillis()
                    apps = apps?.map { if (it.packageName == entry.packageName) it.copy(lastPlayed = now) else it }
                    val closedGames = closed.toSet() + closed.mapNotNull { emulatorGames[it] }
                    val replaced = if (restartEmulator) setOfNotNull(emulatorGames[target]) else emptySet()
                    running = running - closedGames - replaced + entry.packageName + target
                    if (closed.isNotEmpty()) {
                        val names = closed.map { pkg ->
                            val key = emulatorGames[pkg] ?: pkg
                            apps?.firstOrNull { it.packageName == key }?.label ?: pkg
                        }
                        toast("Closed ${names.joinToString()}")
                    }
                } else if (rom == null) {
                    Sfx.play(Sfx.Sound.ERROR)
                    toast("${entry.label} can't be launched")
                }
            } finally {
                launching = false
            }
        }
    }

    private fun allowFileAccess(p: FileAccessPrompt) {
        fileAccessPrompt = null
        if (Privileged.status.value != Privileged.Status.READY) {
            if (!tryStart(EmulatorLauncher.fileAccessSettings(p.pkg))) {
                tryStart(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        lifecycleScope.launch {
            if (EmulatorLauncher.grantFileAccess(p.pkg)) {
                this@MainActivity.launch(p.entry, p.from)
            } else {
                Sfx.play(Sfx.Sound.ERROR)
                toast("Couldn't give ${p.emulator} access. Allow it in Android settings.")
                tryStart(EmulatorLauncher.fileAccessSettings(p.pkg))
            }
        }
    }

    override fun setGame(entry: AppEntry, isGame: Boolean?) {
        library.setGame(entry.packageName, isGame)
        lifecycleScope.launch { refreshLibrary() }
        when (isGame) {
            true -> toast("${entry.label} moved to Games")
            false -> toast("${entry.label} moved to Apps")
            null -> Unit
        }
    }

    override fun close(entry: AppEntry) {
        lifecycleScope.launch {
            val pkg = if (entry.rom != null) {
                Roms.emulatorPackagesWithGames().entries.firstOrNull { it.value == entry.packageName }?.key
                    ?: EmulatorLauncher.packageFor(entry.rom) ?: return@launch
            } else entry.packageName
            val result = runningGames.close(pkg)
            if (result == CloseResult.CLOSED && entry.rom != null) Roms.onClosed(pkg)
            refreshLibrary()
            when (result) {
                CloseResult.CLOSED -> { Sfx.play(Sfx.Sound.CLOSE); toast("${entry.label} closed") }
                CloseResult.STILL_RUNNING -> { Sfx.play(Sfx.Sound.ERROR); toast("${entry.label} is still running. Try again.") }
                CloseResult.NEEDS_ENHANCED_MODE -> {
                    Sfx.play(Sfx.Sound.ERROR)
                    Toast.makeText(this@MainActivity, "Closing games needs enhanced mode (Settings). Use Force stop here instead.", Toast.LENGTH_LONG).show()
                    appInfo(entry)
                }
            }
        }
    }

    override fun appInfo(entry: AppEntry) {
        val pkg = entry.rom?.let { EmulatorLauncher.packageFor(it) } ?: entry.packageName
        if (pkg.startsWith("rom:")) return
        tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
    }

    override fun openStore() {
        val games = Uri.parse("https://play.google.com/store/games")
        if (!tryStart(Intent(Intent.ACTION_VIEW, games).setPackage(PLAY_STORE))) {
            tryStart(Intent(Intent.ACTION_VIEW, games))
        }
    }

    override fun openDiagnostics() {
        startActivity(Intent(this, DiagnosticsActivity::class.java))
    }

    override fun askForHome() {
        ConsoleSettings.setHomePromptDeclined(false)
        HomeRole.requestIntent(this)?.let { homeDialog.launch(it) }
    }

    override fun startPairing() {
        // The code is typed into a notification, so notifications must be allowed first.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        AdbPairing.start(this)
        openWirelessDebugging()
    }

    private fun openWirelessDebugging() {
        // Opens Developer options with the Wireless debugging row highlighted.
        val key = "toggle_adb_wireless"
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", key)
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", key) })
        tryStart(intent)
    }

    override fun openDeveloperOptions() {
        tryStart(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
    }

    override fun toggleDebugNotification() {
        val hide = !ConsoleSettings.hideDebugNotification.value
        ConsoleSettings.setHideDebugNotification(hide)
        if (hide) lifecycleScope.launch { Privileged.hideDebugNotification() }
        else toast("The notification will come back within an hour")
    }

    override fun openAboutPhone() {
        tryStart(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
    }

    override fun sleep() {
        lifecycleScope.launch { Privileged.exec("input keyevent KEYCODE_SLEEP") }
    }

    override fun exitConsole() {
        ConsoleSession.exit()
        finishAndRemoveTask()
    }

    override fun setTheme(mode: ThemeMode) = ConsoleSettings.setTheme(mode)

    override fun updateTv(change: (TvSettings) -> TvSettings) = ConsoleSettings.updateTv(change)

    override fun previewAspect(aspect: Double?) = ConsoleSession.previewAspect(aspect)

    override fun addRomFolder() {
        try {
            romFolderPicker.launch(null)
        } catch (e: ActivityNotFoundException) {
            toast("No folder picker on this phone")
        }
    }

    override fun removeRomFolder(uri: String) = Roms.removeFolder(uri)

    override fun rescanRoms() = Roms.scan(retryArt = true)

    override fun setDownloadArt(on: Boolean) = Roms.setDownloadArt(on)

    override fun chooseEmulator(system: GameSystem) {
        if (Roms.emulatorFor(system) == null) {
            val suggest = system.emulators.first()
            Toast.makeText(this, "Install ${suggest.name} to play ${system.name} games", Toast.LENGTH_LONG).show()
            val pkg = if (suggest.launch is Launch.RetroArch) Systems.RETROARCH_STORE_PACKAGE else suggest.packages.first()
            if (!tryStart(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).setPackage(PLAY_STORE))) {
                tryStart(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
            }
            return
        }
        Roms.cycleEmulator(system)
        Roms.emulatorFor(system)?.let { toast("${system.name}: ${it.first.label}") }
    }

    override fun uninstall(entry: AppEntry) {
        val rom = entry.rom
        if (rom == null) {
            // Android's own confirmation; the library refreshes when DockOS is back on screen.
            DebugLog.i(TAG, "uninstall ${entry.packageName}")
            if (!tryStart(Intent(Intent.ACTION_DELETE, Uri.parse("package:${entry.packageName}")))) {
                toast("Can't uninstall ${entry.label} from here")
                appInfo(entry)
            }
            return
        }
        lifecycleScope.launch {
            // An emulator still running this game keeps it open: close it first.
            if (entry.packageName in running && Privileged.status.value == Privileged.Status.READY) {
                Roms.emulatorPackagesWithGames().entries.firstOrNull { it.value == entry.packageName }?.key?.let {
                    runningGames.closeQuietly(listOf(it))
                    Roms.onClosed(it)
                }
            }
            if (Roms.delete(rom)) {
                Sfx.play(Sfx.Sound.CLOSE)
                toast("Deleted ${entry.label}")
                running = running - entry.packageName
                refreshLibrary()
            } else {
                Sfx.play(Sfx.Sound.ERROR)
                Toast.makeText(
                    this@MainActivity,
                    "Couldn't delete ${entry.label}. Turn on enhanced mode, or remove and re-add its game folder.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    override fun exportDebugLog() {
        lifecycleScope.launch {
            val where = DebugLog.export()
            if (where != null) Toast.makeText(this@MainActivity, "Saved to $where", Toast.LENGTH_LONG).show()
            else toast("Couldn't save the debug log")
        }
    }

    override fun clearDebugLog() {
        DebugLog.clear()
        toast("Debug log cleared")
    }

    override fun signIn() {
        lifecycleScope.launch { PlayGamesProfile.signIn(this@MainActivity) }
    }

    override suspend fun loadFriends(): FriendsResult = PlayGamesProfile.loadFriends(this, forceReload = friendsVersion > 0)

    override fun requestFriendsConsent(result: FriendsResult.NeedsConsent) {
        val pending = result.exception.resolution
        friendsConsent.launch(IntentSenderRequest.Builder(pending).build())
    }

    override fun openFriend(playerId: String) {
        lifecycleScope.launch {
            PlayGamesProfile.profileIntent(this@MainActivity, playerId)?.let(::tryStart) ?: toast("Profile unavailable")
        }
    }

    private companion object {
        const val PLAY_STORE = "com.android.vending"
    }
}
