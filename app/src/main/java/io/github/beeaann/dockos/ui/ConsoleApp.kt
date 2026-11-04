package io.github.beeaann.dockos.ui

import android.graphics.Rect
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beeaann.dockos.console.ConsoleState
import io.github.beeaann.dockos.emulation.GameSystem
import io.github.beeaann.dockos.emulation.RomState
import io.github.beeaann.dockos.library.AppEntry
import io.github.beeaann.dockos.library.Art
import io.github.beeaann.dockos.privileged.AdbPairing
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.profile.FriendsResult
import io.github.beeaann.dockos.profile.ProfileState
import io.github.beeaann.dockos.settings.ThemeMode
import io.github.beeaann.dockos.settings.TvSettings

/** Everything the console UI can ask the host activity to do. */
interface ConsoleActions {
    suspend fun art(packageName: String): Art?
    suspend fun profileImage(uri: Uri, sizePx: Int): ImageBitmap?
    /** @param from tile bounds in window coordinates; the game zooms out of them in front of home. */
    fun launch(entry: AppEntry, from: Rect? = null)
    fun close(entry: AppEntry)
    fun appInfo(entry: AppEntry)
    fun openStore()
    fun openDiagnostics()
    /** One-time enhanced-mode setup: pairing with Wireless debugging. */
    fun startPairing()
    fun openDeveloperOptions()
    fun openAboutPhone()
    fun toggleDebugNotification()
    fun askForHome()
    fun sleep()
    fun exitConsole()
    fun setTheme(mode: ThemeMode)
    fun signIn()
    suspend fun loadFriends(): FriendsResult
    fun requestFriendsConsent(result: FriendsResult.NeedsConsent)
    fun openFriend(playerId: String)
    fun updateTv(change: (TvSettings) -> TvSettings)
    /** Live preview of a picture shape during calibration; null returns to the saved setting. */
    fun previewAspect(aspect: Double?)
    fun addRomFolder()
    fun removeRomFolder(uri: String)
    fun rescanRoms()
    fun setDownloadArt(on: Boolean)
    /** Picks the next installed emulator for [system], or offers one from the store if none is installed. */
    fun chooseEmulator(system: GameSystem)
    /** The player's call on whether an app is a game (true/false), or back to automatic (null). */
    fun setGame(entry: AppEntry, isGame: Boolean?)
    /** Uninstalls an app (Android asks to confirm), or deletes an emulated game's file (the UI already asked). */
    fun uninstall(entry: AppEntry)
    /** Saves the debug log to Downloads. */
    fun exportDebugLog()
    fun clearDebugLog()
}

/** Everything the console UI shows. */
data class ConsoleUiState(
    val session: ConsoleState,
    val privileged: Privileged.Status,
    val profile: ProfileState,
    val theme: ThemeMode,
    val apps: List<AppEntry>?,
    val running: Set<String>,
    /** Bumped when the friends list should reload (e.g. after the consent screen). */
    val friendsVersion: Int,
    /** Whether the controller's Home button currently returns to DockOS. */
    val homeIsDockOs: Boolean = true,
    /** Incremented each time the dashboard comes back on screen (after a game, a system dialog…). */
    val resumeTick: Int = 0,
    /** Why enhanced mode isn't ready (null when it is). */
    val privilegedProblem: String? = null,
    val pairingStage: AdbPairing.Stage = AdbPairing.Stage.IDLE,
    val developerOptionsOn: Boolean = false,
    /** Incremented when Home is pressed or the user comes back from a game: jump to the first game. */
    val homeTick: Int = 0,
    val hideDebugNotification: Boolean = true,
    val tv: TvSettings = TvSettings(),
    val emulation: RomState = RomState(),
) {
    /**
     * Home row: games plus anything played from DockOS, most recently played first, so the
     * first tile is always the game you were just in.
     */
    val home: List<AppEntry>
        get() = apps.orEmpty()
            // Games only: apps opened from DockOS stay in All software. Emulated games once played:
            // a ROM folder can hold hundreds (All software lists them all).
            .filter { if (it.rom != null) it.lastPlayed > 0 || it.packageName in running else it.isGame }
            .sortedWith(
                compareByDescending<AppEntry> { it.lastPlayed }
                    .thenByDescending { it.packageName in running }
                    .thenBy { it.label.lowercase() }
            )
}

enum class Screen { HOME, ALL_APPS, PROFILE, SETTINGS, CONTROLLERS, ENHANCED, TV, TV_PICTURE, TV_AREA, EMULATION }

@Composable
fun ConsoleApp(ui: ConsoleUiState, actions: ConsoleActions) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // Remember the focused game by package, not position: the row reorders (running games first).
    var homeFocus by rememberSaveable { mutableStateOf<String?>(null) }
    // Home pressed (or back from a game): always return to the home screen.
    LaunchedEffect(ui.homeTick) {
        if (ui.homeTick > 0) {
            Sfx.play(Sfx.Sound.BACK)
            screen = Screen.HOME
        }
    }
    BackHandler(enabled = screen != Screen.HOME) {
        Sfx.play(Sfx.Sound.BACK)
        screen = parentOf(screen)
    }
    // The console home is the root: Back does nothing (it would otherwise close the activity,
    // and Android would immediately reopen it as the home app).
    BackHandler(enabled = screen == Screen.HOME) { Sfx.play(Sfx.Sound.BACK) }
    val back = { screen = Screen.HOME }

    val toSettings = { screen = Screen.SETTINGS }
    val toTv = { screen = Screen.TV }
    // Calibration screens draw at the very edges of the picture; everything else stays inside the
    // user's screen area (TV overscan compensation) while docked.
    val calibrating = screen == Screen.TV_PICTURE || screen == Screen.TV_AREA
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(LocalPalette.current.background)
            // A d-pad/stick press is about to move focus: let the focus change play its sound.
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key in NAV_KEYS) Sfx.noteNavigation()
                false
            }
    ) {
        val inset = if (calibrating || !ui.session.docked) Modifier else
            Modifier.padding(horizontal = maxWidth * ui.tv.overscanX, vertical = maxHeight * ui.tv.overscanY)
        Box(inset) {
            when (screen) {
                Screen.HOME -> HomeScreen(ui, actions, homeFocus, { homeFocus = it }) { screen = it }
                Screen.ALL_APPS -> AllAppsScreen(ui, actions, back)
                Screen.PROFILE -> ProfileScreen(ui, actions, back)
                Screen.SETTINGS -> SettingsScreen(ui, actions, back) { screen = it }
                Screen.CONTROLLERS -> ControllersScreen(back)
                Screen.ENHANCED -> EnhancedModeScreen(ui, actions, toSettings)
                Screen.TV -> TvSettingsScreen(ui, actions, toSettings) { screen = it }
                Screen.TV_PICTURE -> PictureShapeScreen(ui, actions, toTv)
                Screen.TV_AREA -> ScreenAreaScreen(ui, actions, toTv)
                Screen.EMULATION -> EmulationScreen(ui, actions, toSettings)
            }
        }
    }
}

private val NAV_KEYS = setOf(
    Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight, Key.Tab,
)

private fun parentOf(screen: Screen): Screen = when (screen) {
    Screen.ENHANCED, Screen.TV, Screen.EMULATION -> Screen.SETTINGS
    Screen.TV_PICTURE, Screen.TV_AREA -> Screen.TV
    else -> Screen.HOME
}

/** Header + safe-area padding shared by secondary screens. */
@Composable
fun ScreenScaffold(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    val p = LocalPalette.current
    Column(
        Modifier
            .fillMaxSize()
            .background(p.background)
            .padding(horizontal = ConsoleDimens.SafeHorizontal, vertical = ConsoleDimens.SafeVertical)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = p.textPrimary, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            ButtonPrompt("B", "Back", onClick = { Sfx.play(Sfx.Sound.BACK); onBack() })
            Spacer(Modifier.width(4.dp))
        }
        Spacer(Modifier.height(20.dp))
        content()
    }
}
