package io.github.beeaann.dockos.ui

import io.github.beeaann.dockos.settings.ConsoleSettings
import io.github.beeaann.dockos.settings.SoundLevel
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beeaann.dockos.BuildConfig
import io.github.beeaann.dockos.emulation.Systems
import io.github.beeaann.dockos.input.GuideButton
import io.github.beeaann.dockos.privileged.AdbPairing
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.profile.FriendsResult
import io.github.beeaann.dockos.profile.GamerProfile
import io.github.beeaann.dockos.profile.ProfileState
import io.github.beeaann.dockos.settings.ThemeMode
import io.github.beeaann.dockos.system.rememberControllers

// ---------------------------------------------------------------- all software

@Composable
fun AllAppsScreen(ui: ConsoleUiState, actions: ConsoleActions, onBack: () -> Unit) {
    val p = LocalPalette.current
    val all = ui.apps.orEmpty()
    // Filters: everything, Android games, other apps, then each emulated system that has games.
    val systems = Systems.all.filter { s -> all.any { it.rom?.systemId == s.id } }
    val filters = listOf(FILTER_ALL to "All", FILTER_GAMES to "Games", FILTER_APPS to "Apps") + systems.map { it.id to it.shortName }
    var options by remember { mutableStateOf<io.github.beeaann.dockos.library.AppEntry?>(null) }
    var confirmDelete by remember { mutableStateOf<io.github.beeaann.dockos.library.AppEntry?>(null) }
    var filter by rememberSaveable { mutableStateOf(FILTER_ALL) }
    if (filters.none { it.first == filter }) filter = FILTER_ALL
    val apps = all.filter {
        when (filter) {
            FILTER_ALL -> true
            FILTER_GAMES -> it.rom == null && it.isGame
            FILTER_APPS -> it.rom == null && !it.isGame
            else -> it.rom?.systemId == filter
        }
    }.sortedBy { it.label.lowercase() }
    val first = remember { FocusRequester() }
    fun shift(by: Int) {
        val i = filters.indexOfFirst { it.first == filter }
        filter = filters[(i + by + filters.size) % filters.size].first
    }
    ScreenScaffold("All software", onBack) {
        Column(
            Modifier.onPreviewKeyEvent { e ->
                val by = when (e.key) { Key.ButtonL1 -> -1; Key.ButtonR1 -> 1; else -> return@onPreviewKeyEvent false }
                if (e.type == KeyEventType.KeyUp) { Sfx.play(Sfx.Sound.TAB); shift(by) }
                true
            }
        ) {
            if (filters.size > 2) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp)) {
                    items(filters, key = { it.first }) { (id, label) ->
                        val selected = id == filter
                        FocusSurface(onClick = { filter = id }, shape = RoundedCornerShape(50)) {
                            Text(
                                label, color = if (selected) p.accent else p.textPrimary, fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(118.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(6.dp),
            ) {
                itemsIndexed(apps, key = { _, e -> e.packageName }) { index, entry ->
                    val art = produceState<io.github.beeaann.dockos.library.Art?>(null, entry.packageName) {
                        value = actions.art(entry.packageName)
                    }.value
                    FocusSurface(
                        onClick = { actions.launch(entry) },
                        clickSound = null, // launch plays its own
                        modifier = Modifier.size(118.dp),
                        focusRequester = if (index == 0) first else null,
                        extraKeys = arrayOf(Key.ButtonStart to { options = entry }, Key.Menu to { options = entry }),
                        onLongPress = { options = entry },
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(8.dp)) {
                            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                                art?.let { Image(it.bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(entry.label, color = p.textPrimary, fontSize = 12.sp, maxLines = 2,
                                textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
                        }
                        entry.rom?.system?.let {
                            Box(Modifier.fillMaxSize().padding(6.dp), contentAlignment = Alignment.TopStart) {
                                Text(it.shortName, color = p.textSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        if (entry.packageName in ui.running) {
                            Box(Modifier.fillMaxSize().padding(6.dp), contentAlignment = Alignment.TopEnd) {
                                Icon(Icons.Filled.PlayArrow, "Running", tint = p.accent, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(apps.isNotEmpty(), filter) { if (apps.isNotEmpty()) runCatching { first.requestFocus() } }
    options?.let { entry ->
        ConsoleDialog(
            title = entry.label,
            message = if (entry.rom == null) (if (entry.isGame) "Shown as a game" else "Shown as an app") else null,
            actions = buildList {
                add(DialogAction("Start") { options = null; actions.launch(entry) })
                if (entry.rom == null) {
                    if (entry.isGame) add(DialogAction("Move to Apps") { options = null; actions.setGame(entry, false) })
                    else add(DialogAction("Move to Games") { options = null; actions.setGame(entry, true) })
                    add(DialogAction("Detect automatically") { options = null; actions.setGame(entry, null) })
                }
                add(DialogAction(if (entry.rom != null) "Emulator info" else "App info") { options = null; actions.appInfo(entry) })
                add(uninstallAction(entry, actions, close = { options = null }) { confirmDelete = it })
                add(DialogAction("Cancel") { options = null })
            },
            onDismiss = { options = null },
        )
    }
    confirmDelete?.let { entry -> DeleteGameDialog(entry, actions) { confirmDelete = null } }
}

private const val FILTER_ALL = "__all"
private const val FILTER_GAMES = "__games"
private const val FILTER_APPS = "__apps"

// ---------------------------------------------------------------- profile

@Composable
fun ProfileScreen(ui: ConsoleUiState, actions: ConsoleActions, onBack: () -> Unit) {
    val p = LocalPalette.current
    val first = remember { FocusRequester() }
    ScreenScaffold("Profile", onBack) {
        when (val profile = ui.profile) {
            ProfileState.NotConfigured -> Message(
                "Google Play Games isn't connected",
                "This build of DockOS has no Play Games Services project ID. Follow docs/PLAY_GAMES_SETUP.md " +
                    "to create one in the Google Play Console, then rebuild.",
            )
            ProfileState.Loading -> Message("Signing in to Google Play Games…", null)
            ProfileState.SignedOut -> Column {
                Message("You're not signed in to Google Play Games", null)
                Spacer(Modifier.height(16.dp))
                ActionButton("Sign in", first, actions::signIn)
            }
            is ProfileState.Error -> Column {
                Message("Couldn't reach Google Play Games", profile.message)
                Spacer(Modifier.height(16.dp))
                ActionButton("Try again", first, actions::signIn)
            }
            is ProfileState.SignedIn -> SignedInProfile(profile.player, ui.friendsVersion, actions, first)
        }
    }
    LaunchedEffect(ui.profile) { runCatching { first.requestFocus() } }
}

@Composable
private fun SignedInProfile(player: GamerProfile, friendsVersion: Int, actions: ConsoleActions, first: FocusRequester) {
    val p = LocalPalette.current
    val px = with(LocalDensity.current) { 96.dp.roundToPx() }
    val avatar = rememberImage(player.avatar) { player.avatar?.let { actions.profileImage(it, px) } }
    val friends by produceState<FriendsResult?>(null, friendsVersion) { value = actions.loadFriends() }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Avatar(avatar, 96.dp)
        Spacer(Modifier.width(20.dp))
        Column {
            Text(player.name, color = p.textPrimary, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
            listOfNotNull(player.title, player.level?.let { "Level $it" }).takeIf { it.isNotEmpty() }?.let {
                Text(it.joinToString("  ·  "), color = p.textSecondary, fontSize = 15.sp)
            }
        }
    }
    Spacer(Modifier.height(28.dp))
    Text("Friends", color = p.textSecondary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    Spacer(Modifier.height(10.dp))
    when (val r = friends) {
        null -> Text("Loading…", color = p.textSecondary)
        is FriendsResult.NeedsConsent -> ActionButton("Allow DockOS to see your friends list", first) {
            actions.requestFriendsConsent(r)
        }
        is FriendsResult.Failed -> Text("Couldn't load friends: ${r.message}", color = p.warning)
        is FriendsResult.Loaded -> if (r.friends.isEmpty()) {
            Text("No Play Games friends yet.", color = p.textSecondary)
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(6.dp)) {
                items(r.friends, key = { it.playerId }) { friend ->
                    FriendCard(friend, actions, if (friend == r.friends.first()) first else null)
                }
            }
        }
    }
}

@Composable
private fun FriendCard(friend: GamerProfile, actions: ConsoleActions, requester: FocusRequester?) {
    val p = LocalPalette.current
    val px = with(LocalDensity.current) { 64.dp.roundToPx() }
    val avatar = rememberImage(friend.avatar) { friend.avatar?.let { actions.profileImage(it, px) } }
    FocusSurface(onClick = { actions.openFriend(friend.playerId) }, modifier = Modifier.size(132.dp), focusRequester = requester) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(avatar, 64.dp)
            Spacer(Modifier.height(8.dp))
            Text(friend.name, color = p.textPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

@Composable
private fun Message(title: String, body: String?) {
    val p = LocalPalette.current
    Column(Modifier.width(560.dp)) {
        Text(title, color = p.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        if (body != null) {
            Spacer(Modifier.height(8.dp))
            Text(body, color = p.textSecondary, fontSize = 14.sp)
        }
    }
}

@Composable
private fun ActionButton(label: String, requester: FocusRequester?, onClick: () -> Unit) {
    val p = LocalPalette.current
    FocusSurface(onClick = onClick, focusRequester = requester) {
        Text(label, color = p.textPrimary, fontSize = 16.sp, modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp))
    }
}

// ---------------------------------------------------------------- settings

@Composable
fun SettingsScreen(ui: ConsoleUiState, actions: ConsoleActions, onBack: () -> Unit, navigate: (Screen) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val first = remember { FocusRequester() }
    val next = mapOf(ThemeMode.SYSTEM to ThemeMode.LIGHT, ThemeMode.LIGHT to ThemeMode.DARK, ThemeMode.DARK to ThemeMode.SYSTEM)
    ScreenScaffold("Settings", onBack) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp)) {
            item {
                val value = ui.session.outputMode?.let { "${it.size.long}×${it.size.short} · ${kotlin.math.round(it.refreshRate).toInt()}Hz" } ?: "Picture shape, resolution, screen area"
                SettingRow("TV", value, first) { navigate(Screen.TV) }
            }
            item {
                val e = ui.emulation
                val value = when {
                    e.scanning -> "Scanning…"
                    e.folders.isEmpty() -> "Add your game folders"
                    else -> "${e.roms.size} games"
                }
                SettingRow("Emulated games", value, null) { navigate(Screen.EMULATION) }
            }
            item { SettingRow("Theme", ui.theme.label, null) { actions.setTheme(next.getValue(ui.theme)) } }
            item {
                val sounds by ConsoleSettings.uiSounds.collectAsState()
                SettingRow("Interface sounds", sounds.label, null) {
                    val levels = SoundLevel.entries
                    ConsoleSettings.setUiSounds(levels[(sounds.ordinal + 1) % levels.size])
                    Sfx.play(Sfx.Sound.SELECT) // preview the new level (no-op if the old one already played)
                }
            }
            item {
                val value = when (ui.privileged) {
                    Privileged.Status.READY -> "On"
                    Privileged.Status.NOT_SET_UP -> "Set up"
                    Privileged.Status.UNAVAILABLE -> ui.privilegedProblem ?: "Unavailable"
                }
                SettingRow("Enhanced mode", value, null) { navigate(Screen.ENHANCED) }
            }
            item {
                val value = when (val s = ui.profile) {
                    is ProfileState.SignedIn -> s.player.name
                    ProfileState.NotConfigured -> "Not set up"
                    ProfileState.SignedOut -> "Signed out"
                    ProfileState.Loading -> "Signing in…"
                    is ProfileState.Error -> "Error"
                }
                SettingRow("Google Play Games", value, null) { navigate(Screen.PROFILE) }
            }
            if (ui.privileged != Privileged.Status.READY) {
                item {
                    val value = if (ui.homeIsDockOs) "Returns to DockOS" else "Goes to phone launcher (tap to change)"
                    SettingRow("Home button", value, null, actions::askForHome)
                }
            }
            item { SettingRow("Controllers", "", null) { navigate(Screen.CONTROLLERS) } }
            item {
                val guide by ConsoleSettings.guideButtonHome.collectAsState()
                val value = when {
                    !guide -> "Games decide"
                    !GuideButton.canManage(context) -> "Needs enhanced mode (set up once)"
                    else -> "Back to DockOS · hold for game menu"
                }
                SettingRow("Guide button in games", value, null) { ConsoleSettings.setGuideButtonHome(!guide) }
            }
            item { SettingRow("Diagnostics", "", null, actions::openDiagnostics) }
            item {
                val debug by ConsoleSettings.debugLog.collectAsState()
                SettingRow("Debug log", if (debug) "Recording" else "Off", null) { ConsoleSettings.setDebugLog(!debug) }
            }
            item {
                val debug by ConsoleSettings.debugLog.collectAsState()
                if (debug) SettingRow("Save debug log", "To Downloads/DockOS", null, actions::exportDebugLog)
            }
            item {
                val debug by ConsoleSettings.debugLog.collectAsState()
                if (debug) SettingRow("Clear debug log", "", null, actions::clearDebugLog)
            }
            item { SettingRow("About DockOS", "Version ${BuildConfig.VERSION_NAME}", null) {} }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

@Composable
internal fun SettingRow(label: String, value: String, requester: FocusRequester?, onClick: () -> Unit) {
    val p = LocalPalette.current
    FocusSurface(onClick = onClick, modifier = Modifier.fillMaxWidth(), focusRequester = requester) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = p.textPrimary, fontSize = 17.sp)
            Spacer(Modifier.weight(1f))
            Text(value, color = p.textSecondary, fontSize = 15.sp)
        }
    }
}

// ---------------------------------------------------------------- controllers

@Composable
fun ControllersScreen(onBack: () -> Unit) {
    val p = LocalPalette.current
    val controllers by rememberControllers()
    val first = remember { FocusRequester() }
    ScreenScaffold("Controllers", onBack) {
        if (controllers.isEmpty()) {
            Text(
                "No controllers connected. Pair one in Bluetooth settings or plug it in over USB.",
                color = p.textSecondary, fontSize = 15.sp,
            )
        } else {
            Text(
                "${controllers.size} connected",
                color = p.textSecondary, fontSize = 14.sp,
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp)) {
                items(controllers.size) { i ->
                    val c = controllers[i]
                    FocusSurface(onClick = {}, modifier = Modifier.fillMaxWidth(), focusRequester = if (i == 0) first else null) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(34.dp).clip(CircleShape).background(p.accent), contentAlignment = Alignment.Center) {
                                Text("${i + 1}", color = p.onAccent, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(14.dp))
                            Icon(Icons.Filled.SportsEsports, null, tint = p.textPrimary)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(c.name, color = p.textPrimary, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "Player ${i + 1}",
                                    color = p.textSecondary, fontSize = 13.sp,
                                )
                            }
                            c.battery?.let {
                                Text("$it%", color = p.textPrimary, fontSize = 16.sp)
                                Spacer(Modifier.width(8.dp))
                                BatteryGlyph(it, charging = false)
                            }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(controllers.isNotEmpty()) { if (controllers.isNotEmpty()) runCatching { first.requestFocus() } }
}

// ---------------------------------------------------------------- enhanced mode setup

/**
 * One-time setup for DockOS's built-in ADB client. Everything happens on the phone: no PC,
 * no root, no extra app.
 */
@Composable
fun EnhancedModeScreen(ui: ConsoleUiState, actions: ConsoleActions, onBack: () -> Unit) {
    val p = LocalPalette.current
    val first = remember { FocusRequester() }
    ScreenScaffold("Enhanced mode", onBack) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(6.dp)) {
            item {
                Text(
                    "Lets DockOS turn the phone screen off while docked, fit the picture to your TV, " +
                        "switch the Home button without asking, and fully close games. It uses Android's " +
                        "own Wireless debugging, so it needs Wi-Fi. You only set it up once.",
                    color = p.textSecondary, fontSize = 14.sp, modifier = Modifier.width(640.dp),
                )
            }
            item {
                val (label, color) = when (ui.privileged) {
                    Privileged.Status.READY -> "Status: on" to p.good
                    Privileged.Status.NOT_SET_UP -> "Status: not set up" to p.warning
                    Privileged.Status.UNAVAILABLE -> "Status: ${ui.privilegedProblem ?: "unavailable"}" to p.warning
                }
                Text(label, color = color, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            }
            if (ui.privileged != Privileged.Status.READY) {
                item {
                    StepRow(
                        number = 1,
                        title = "Turn on Developer options",
                        detail = if (ui.developerOptionsOn) "Done" else
                            "Open About phone → Software information and tap Build number 7 times.",
                        done = ui.developerOptionsOn,
                        button = if (ui.developerOptionsOn) null else "Open About phone",
                        requester = if (!ui.developerOptionsOn) first else null,
                        onClick = actions::openAboutPhone,
                    )
                }
                item {
                    val detail = when (ui.pairingStage) {
                        AdbPairing.Stage.IDLE, AdbPairing.Stage.FAILED ->
                            "Tap Start pairing. In Wireless debugging, turn it on, then tap \"Pair device with pairing code\" " +
                                "and type the code into the DockOS notification."
                        AdbPairing.Stage.WAITING_FOR_DIALOG -> "Waiting… turn on Wireless debugging and tap \"Pair device with pairing code\"."
                        AdbPairing.Stage.READY_FOR_CODE -> "Pull down the DockOS notification and type the 6-digit code."
                        AdbPairing.Stage.PAIRING -> "Pairing…"
                        AdbPairing.Stage.DONE -> "Paired. Connecting…"
                    }
                    StepRow(
                        number = 2,
                        title = "Pair with Wireless debugging",
                        detail = detail,
                        done = ui.pairingStage == AdbPairing.Stage.DONE,
                        button = "Start pairing",
                        requester = if (ui.developerOptionsOn) first else null,
                        onClick = actions::startPairing,
                    )
                }
            } else {
                item {
                    Text(
                        "All set. DockOS switches Wireless debugging back on by itself after a reboot, " +
                            "as long as you're on Wi-Fi.",
                        color = p.textPrimary, fontSize = 15.sp,
                    )
                }
                item {
                    SettingRow(
                        "Hide \"Wireless debugging connected\"",
                        if (ui.hideDebugNotification) "Hidden" else "Shown",
                        null,
                        actions::toggleDebugNotification,
                    )
                }
                item {
                    Text(
                        "Android shows that notification while DockOS is connected. Hiding it snoozes it an hour " +
                            "at a time; DockOS's own \"console is on\" notification stays visible.",
                        color = p.textSecondary, fontSize = 13.sp, modifier = Modifier.width(640.dp),
                    )
                }
                item { ActionButton("Done", first, onBack) }
            }
        }
    }
    LaunchedEffect(ui.privileged, ui.developerOptionsOn) { runCatching { first.requestFocus() } }
}

@Composable
private fun StepRow(
    number: Int,
    title: String,
    detail: String,
    done: Boolean,
    button: String?,
    requester: FocusRequester?,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier.size(34.dp).clip(CircleShape).background(if (done) p.good else p.surfaceRaised),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (done) "✓" else "$number", color = if (done) p.onAccent else p.textPrimary, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = p.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Text(detail, color = p.textSecondary, fontSize = 13.sp)
        }
        if (button != null) {
            Spacer(Modifier.width(14.dp))
            ActionButton(button, requester, onClick)
        }
    }
}
