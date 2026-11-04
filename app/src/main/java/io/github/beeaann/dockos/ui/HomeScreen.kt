package io.github.beeaann.dockos.ui

import android.graphics.Rect
import android.text.format.DateFormat
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.Dp
import kotlin.math.abs
import kotlin.math.exp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beeaann.dockos.library.AppEntry
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.profile.ProfileState
import io.github.beeaann.dockos.system.NetworkKind
import io.github.beeaann.dockos.system.rememberBattery
import io.github.beeaann.dockos.system.rememberControllers
import io.github.beeaann.dockos.system.rememberNetwork
import kotlinx.coroutines.delay
import java.util.Date

@Composable
fun HomeScreen(
    ui: ConsoleUiState,
    actions: ConsoleActions,
    initialFocus: String?,
    onFocusChanged: (String?) -> Unit,
    navigate: (Screen) -> Unit,
) {
    val p = LocalPalette.current
    val entries = ui.home
    // Focus is tracked by package, not position: the row reorders (most recent first).
    var focusedKey by remember { mutableStateOf(initialFocus) }
    var options by remember { mutableStateOf<AppEntry?>(null) }
    var confirmClose by remember { mutableStateOf<AppEntry?>(null) }
    var confirmDelete by remember { mutableStateOf<AppEntry?>(null) }
    var powerMenu by remember { mutableStateOf(false) }

    val focused = entries.firstOrNull { it.packageName == focusedKey }
    val focusedArt = rememberImageArt(focused?.packageName, actions)
    val tint by animateColorAsState(
        focusedArt?.color?.let { Color(it) } ?: p.accent, tween(400), label = "bgTint",
    )

    Box(
        Modifier
            .fillMaxSize()
            .background(p.background)
            .background(Brush.linearGradient(listOf(tint.copy(alpha = if (p.isDark) 0.45f else 0.30f), Color.Transparent)))
            .onPreviewKeyEvent { e ->
                if (e.key != Key.Menu) return@onPreviewKeyEvent false
                if (e.type == KeyEventType.KeyUp) { Sfx.play(Sfx.Sound.SELECT); powerMenu = true }
                true
            }
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = ConsoleDimens.SafeHorizontal, vertical = ConsoleDimens.SafeVertical)
        ) {
            TopBar(ui, actions, navigate, onPower = { powerMenu = true })
            Spacer(Modifier.weight(1f))
            FocusedHeader(
                entry = focused,
                isAllSoftware = focusedKey == ALL_SOFTWARE,
                running = focused?.packageName in ui.running,
                onStart = { focused?.let { actions.launch(it) } },
                onOptions = { options = focused },
                onClose = { confirmClose = focused },
                onAllSoftware = { navigate(Screen.ALL_APPS) },
            )
            Spacer(Modifier.height(14.dp))
            if (ui.apps == null) {
                // Library still loading: hold the space so nothing jumps, and don't take focus yet
                // (focusing the lone "All software" tile would leave the row scrolled to the end).
                Spacer(Modifier.height(ConsoleDimens.TileFocused + 12.dp))
            } else {
                GameRow(
                    resumeTick = ui.resumeTick,
                    homeTick = ui.homeTick,
                    entries = entries,
                    running = ui.running,
                    actions = actions,
                    focusedKey = focusedKey,
                    onFocused = { key -> focusedKey = key; onFocusChanged(key) },
                    onOptions = { options = it },
                    onClose = { confirmClose = it },
                    onAllSoftware = { navigate(Screen.ALL_APPS) },
                )
            }
            Spacer(Modifier.weight(1.3f))
            BottomBar(ui)
        }

        options?.let { entry ->
            val isRunning = entry.packageName in ui.running
            ConsoleDialog(
                title = entry.label,
                message = if (isRunning) "Running in the background" else null,
                actions = buildList {
                    add(DialogAction(if (isRunning) "Resume" else "Start") { options = null; actions.launch(entry) })
                    if (isRunning) add(DialogAction("Close software") { options = null; confirmClose = entry })
                    val system = entry.rom?.system
                    if (system != null) {
                        add(DialogAction("Change emulator") { options = null; actions.chooseEmulator(system) })
                        add(DialogAction("Emulator info") { options = null; actions.appInfo(entry) })
                    } else {
                        add(DialogAction("Move to Apps") { options = null; actions.setGame(entry, false) })
                        add(DialogAction("App info") { options = null; actions.appInfo(entry) })
                    }
                    add(uninstallAction(entry, actions, close = { options = null }) { confirmDelete = it })
                    add(DialogAction("Cancel") { options = null })
                },
                onDismiss = { options = null },
            )
        }
        confirmClose?.let { entry ->
            ConsoleDialog(
                title = "Close ${entry.label}?",
                message = "Unsaved progress will be lost.",
                actions = listOf(
                    DialogAction("Close") { confirmClose = null; actions.close(entry) },
                    DialogAction("Cancel") { confirmClose = null },
                ),
                onDismiss = { confirmClose = null },
            )
        }
        confirmDelete?.let { entry -> DeleteGameDialog(entry, actions) { confirmDelete = null } }
        if (powerMenu) {
            ConsoleDialog(
                title = "Power",
                message = null,
                actions = buildList {
                    if (ui.privileged == Privileged.Status.READY) add(DialogAction("Sleep") { powerMenu = false; actions.sleep() })
                    add(DialogAction("Exit console") { powerMenu = false; actions.exitConsole() })
                    add(DialogAction("Cancel") { powerMenu = false })
                },
                onDismiss = { powerMenu = false },
            )
        }
    }
}

private const val ALL_SOFTWARE = "__all_software"

/**
 * Options → Uninstall (apps: Android's own confirmation) or Delete game (emulated games: asks
 * first through [onConfirmDelete], since there's no system dialog for a file).
 */
internal fun uninstallAction(entry: AppEntry, actions: ConsoleActions, close: () -> Unit, onConfirmDelete: (AppEntry) -> Unit) =
    if (entry.rom != null) DialogAction("Delete game") { close(); onConfirmDelete(entry) }
    else DialogAction("Uninstall") { close(); actions.uninstall(entry) }

@Composable
internal fun DeleteGameDialog(entry: AppEntry, actions: ConsoleActions, onDone: () -> Unit) {
    val rom = entry.rom ?: return
    ConsoleDialog(
        title = "Delete ${entry.label}?",
        message = "Deletes ${rom.fileName} from your phone. Saves in the emulator are kept.",
        actions = listOf(
            DialogAction("Cancel") { onDone() },
            DialogAction("Delete") { onDone(); actions.uninstall(entry) },
        ),
        onDismiss = onDone,
    )
}

@Composable
private fun rememberImageArt(packageName: String?, actions: ConsoleActions): io.github.beeaann.dockos.library.Art? {
    // Keeps the previous art until the new one is ready (produceState would reset to null on every
    // key change), so moving along the row doesn't flash the background tint to the default
    // colour and back, recomposing the whole screen twice per step.
    val state = remember { mutableStateOf<io.github.beeaann.dockos.library.Art?>(null) }
    LaunchedEffect(packageName) { state.value = packageName?.let { actions.art(it) } }
    return state.value
}

// ---------------------------------------------------------------- top bar

@Composable
private fun TopBar(ui: ConsoleUiState, actions: ConsoleActions, navigate: (Screen) -> Unit, onPower: () -> Unit) {
    val p = LocalPalette.current
    val density = LocalDensity.current
    val player = (ui.profile as? ProfileState.SignedIn)?.player
    val avatarPx = with(density) { 48.dp.roundToPx() }
    val avatar = rememberImage(player?.avatar) { player?.avatar?.let { actions.profileImage(it, avatarPx) } }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        TopItem(label = player?.name ?: "Profile", onClick = { navigate(Screen.PROFILE) }) {
            Avatar(avatar, 48.dp)
        }
        Box(Modifier.padding(horizontal = 14.dp, vertical = 12.dp).width(1.5.dp).height(32.dp).background(p.textSecondary.copy(alpha = 0.5f)))
        TopIcon(Icons.Filled.ShoppingBag, "Store", actions::openStore)
        TopIcon(Icons.Filled.Apps, "All software") { navigate(Screen.ALL_APPS) }
        TopIcon(Icons.Filled.SportsEsports, "Controllers") { navigate(Screen.CONTROLLERS) }
        TopIcon(Icons.Filled.Settings, "Settings") { navigate(Screen.SETTINGS) }
        TopIcon(Icons.Filled.PowerSettingsNew, "Power", onPower)
        Spacer(Modifier.weight(1f))
        StatusCluster()
    }
}

@Composable
private fun TopItem(label: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    val p = LocalPalette.current
    var focused by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(64.dp)) {
        FocusSurface(onClick = onClick, shape = CircleShape, modifier = Modifier.size(56.dp), onFocus = { focused = it }) {
            content()
        }
        Spacer(Modifier.height(4.dp))
        Text(
            if (focused) label else "",
            color = p.textPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TopIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    val p = LocalPalette.current
    TopItem(label, onClick) {
        Icon(icon, contentDescription = label, tint = p.textPrimary, modifier = Modifier.size(26.dp))
    }
}

@Composable
private fun StatusCluster() {
    val p = LocalPalette.current
    val context = LocalContext.current
    val time by produceState("") {
        val format = DateFormat.getTimeFormat(context)
        while (true) {
            value = format.format(Date())
            delay(10_000)
        }
    }
    val battery by rememberBattery()
    val network by rememberNetwork()

    Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(time, color = p.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(18.dp))
        val netColor = if (network.kind != NetworkKind.NONE && !network.validated) p.warning else p.textPrimary
        when (network.kind) {
            NetworkKind.WIFI -> WifiGlyph(network.level, netColor)
            NetworkKind.ETHERNET -> Icon(Icons.Filled.SettingsEthernet, "Ethernet", tint = netColor, modifier = Modifier.size(20.dp))
            NetworkKind.CELLULAR, NetworkKind.OTHER ->
                Icon(Icons.Filled.SignalCellularAlt, "Mobile data", tint = netColor, modifier = Modifier.size(20.dp))
            NetworkKind.NONE -> Icon(Icons.Filled.WifiOff, "Offline", tint = p.textSecondary, modifier = Modifier.size(20.dp))
        }
        battery?.let {
            Spacer(Modifier.width(18.dp))
            Text("${it.percent}%", color = p.textPrimary, fontSize = 18.sp)
            Spacer(Modifier.width(8.dp))
            BatteryGlyph(it.percent, it.charging)
        }
    }
}

// ---------------------------------------------------------------- game row

@Composable
private fun FocusedHeader(
    entry: AppEntry?,
    isAllSoftware: Boolean,
    running: Boolean,
    onStart: () -> Unit,
    onOptions: () -> Unit,
    onClose: () -> Unit,
    onAllSoftware: () -> Unit,
) {
    val p = LocalPalette.current
    Column(Modifier.height(78.dp)) {
        val title = when {
            entry != null -> entry.label
            isAllSoftware -> "All software"
            else -> ""
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(title, color = p.textPrimary, fontSize = 30.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            entry?.rom?.system?.let {
                Spacer(Modifier.width(12.dp))
                Text(it.name, color = p.textSecondary, fontSize = 16.sp, maxLines = 1, modifier = Modifier.padding(bottom = 5.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
            if (entry != null) {
                ButtonPrompt("A", if (running) "Resume" else "Start", onClick = onStart)
                ButtonPrompt("+", "Options", onClick = { Sfx.play(Sfx.Sound.SELECT); onOptions() })
                if (running) {
                    ButtonPrompt("X", "Close", onClick = { Sfx.play(Sfx.Sound.SELECT); onClose() })
                    RunningPill()
                }
            } else if (isAllSoftware) {
                ButtonPrompt("A", "Open", onClick = { Sfx.play(Sfx.Sound.SELECT); onAllSoftware() })
            }
        }
    }
}

@Composable
private fun RunningPill() {
    val p = LocalPalette.current
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(p.accent).padding(horizontal = 10.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.PlayArrow, null, tint = p.onAccent, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text("Running", color = p.onAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Turns off Compose's own focus scrolling in the row; [GameRow] scrolls it itself. */
@OptIn(ExperimentalFoundationApi::class)
private object NoAutoScroll : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

/**
 * Time constant of the follow scroll: each frame the row closes 1 - e^(-dt/τ) of the remaining
 * distance to the selected tile. 40 ms ≈ 63% after 40 ms, 95% after 120 ms: it keeps up with a
 * held D-pad but still glides. Re-aimed every frame, so tiles resizing never cause overshoot.
 */
private const val FOLLOW_TAU_MS = 40f

/** How much of the previous tile stays visible left of the selected one, hinting you can go left. */
private val PeekWidth = 40.dp

/** Fast, non-bouncy spring for the selected tile growing/shrinking. */
private val TileSizeSpring = spring<Dp>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2200f)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GameRow(
    resumeTick: Int,
    homeTick: Int,
    entries: List<AppEntry>,
    running: Set<String>,
    actions: ConsoleActions,
    focusedKey: String?,
    onFocused: (String) -> Unit,
    onOptions: (AppEntry) -> Unit,
    onClose: (AppEntry) -> Unit,
    onAllSoftware: () -> Unit,
) {
    val keys = entries.map { it.packageName } + ALL_SOFTWARE
    val currentKeys by rememberUpdatedState(keys)
    val currentFocusedKey by rememberUpdatedState(focusedKey)
    val startIndex = keys.indexOf(focusedKey).coerceAtLeast(0)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = startIndex)
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }
    var rowHasFocus by remember { mutableStateOf(false) }
    var handledHomeTick by remember { mutableIntStateOf(homeTick) }

    fun onTileFocus(key: String, focused: Boolean) {
        if (focused) {
            rowHasFocus = true
            onFocused(key)
        } else if (key == currentFocusedKey) {
            rowHasFocus = false
        }
    }

    val leading = 6.dp
    val density = LocalDensity.current
    val stridePx = with(density) { (ConsoleDimens.Tile + ConsoleDimens.TileGap).toPx() }
    // Resting offset of the selected tile: flush left for the first tile, otherwise far enough
    // right that a sliver of the previous tile peeks in.
    val peekOffsetPx = with(density) { (PeekWidth + ConsoleDimens.TileGap).toPx() }
    fun restingOffset(index: Int) = if (index > 0) peekOffsetPx else 0f
    CompositionLocalProvider(LocalBringIntoViewSpec provides NoAutoScroll) {
        LazyRow(
            state = listState,
            // Scrolls out to the right edge of the screen instead of stopping at the safe margin.
            modifier = Modifier.bleedEnd(ConsoleDimens.SafeHorizontal).height(ConsoleDimens.TileFocused + 12.dp),
            horizontalArrangement = Arrangement.spacedBy(ConsoleDimens.TileGap),
            verticalAlignment = Alignment.Bottom,
            // The large end padding lets even the last tile park at the left edge.
            contentPadding = PaddingValues(start = leading, end = 720.dp, top = 6.dp, bottom = 6.dp),
        ) {
            items(entries, key = { it.packageName }) { entry ->
                val isRunning = entry.packageName in running
                GameTile(
                    entry = entry,
                    running = isRunning,
                    focused = focusedKey == entry.packageName,
                    actions = actions,
                    requester = requester(entry.packageName),
                    onFocus = { onTileFocus(entry.packageName, it) },
                    onClick = { from -> actions.launch(entry, from) },
                    onLongPress = { onOptions(entry) },
                    extraKeys = buildList {
                        add(Key.ButtonStart to { onOptions(entry) })
                        if (isRunning) add(Key.ButtonX to { onClose(entry) })
                    }.toTypedArray(),
                )
            }
            item(key = ALL_SOFTWARE) {
                val size by animateDpAsState(
                    if (focusedKey == ALL_SOFTWARE) ConsoleDimens.TileFocused else ConsoleDimens.Tile, TileSizeSpring, label = "tile",
                )
                FocusSurface(
                    onClick = onAllSoftware,
                    modifier = Modifier.size(size),
                    shape = RoundedCornerShape(12.dp),
                    focusRequester = requester(ALL_SOFTWARE),
                    onFocus = { onTileFocus(ALL_SOFTWARE, it) },
                    selectOnTap = true,
                ) {
                    Icon(Icons.Filled.Apps, "All software", tint = LocalPalette.current.textPrimary, modifier = Modifier.size(size * 0.3f))
                }
            }
        }
    }

    // Follow the selected tile: park it near the left edge (console style), with a peek of the
    // previous tile when there is one.
    LaunchedEffect(focusedKey) {
        val key = focusedKey ?: return@LaunchedEffect
        var lastFrame = 0L
        var settled = 0
        while (settled < 3) { // keep following until the tile-size animation has finished too
            val now = withFrameNanos { it }
            val dt = if (lastFrame == 0L) 16f else ((now - lastFrame) / 1_000_000f).coerceIn(1f, 48f)
            lastFrame = now
            val index = currentKeys.indexOf(key)
            if (index < 0) return@LaunchedEffect
            val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
            val distance = when {
                item != null -> item.offset - restingOffset(index)
                // Moving left past the edge: estimate from the fixed tile stride until it's laid out.
                index < listState.firstVisibleItemIndex ->
                    -((listState.firstVisibleItemIndex - index) * stridePx + listState.firstVisibleItemScrollOffset) -
                        restingOffset(index)
                else -> {
                    listState.scrollToItem(index)
                    0f
                }
            }
            if (abs(distance) < 0.5f) {
                settled++
                continue
            }
            settled = 0
            val step = if (abs(distance) < 2f) distance else distance * (1f - exp(-dt / FOLLOW_TAU_MS))
            listState.scrollBy(step)
        }
    }

    // Put focus where it belongs whenever the dashboard is shown:
    //  - Home pressed / back from a game: the first tile, i.e. the most recently played game.
    //  - Otherwise (back from Settings, a dialog…): the tile that was selected before.
    // Tiles may not be laid out on the first frame, so retry until one actually holds focus.
    LaunchedEffect(resumeTick, homeTick) {
        val goHome = homeTick != handledHomeTick
        handledHomeTick = homeTick
        val ks = currentKeys
        val target = if (goHome) ks.first() else currentFocusedKey?.takeIf { it in ks } ?: ks.first()
        if (goHome) onFocused(target)
        val targetIndex = ks.indexOf(target)
        listState.scrollToItem(targetIndex)
        if (targetIndex > 0) listState.scrollBy(-restingOffset(targetIndex))
        repeat(20) {
            if (rowHasFocus && currentFocusedKey == target) return@LaunchedEffect
            runCatching { requester(target).requestFocus() }
            delay(25)
        }
    }
}

@Composable
private fun GameTile(
    entry: AppEntry,
    running: Boolean,
    focused: Boolean,
    actions: ConsoleActions,
    requester: FocusRequester,
    onFocus: (Boolean) -> Unit,
    onClick: (from: Rect?) -> Unit,
    onLongPress: () -> Unit,
    extraKeys: Array<Pair<Key, () -> Unit>>,
) {
    val p = LocalPalette.current
    val size by animateDpAsState(if (focused) ConsoleDimens.TileFocused else ConsoleDimens.Tile, TileSizeSpring, label = "tile")
    val art = rememberImageArt(entry.packageName, actions)
    var bounds by remember { mutableStateOf<Rect?>(null) }

    FocusSurface(
        onClick = { onClick(bounds) },
        modifier = Modifier
            .size(size)
            .onGloballyPositioned { c ->
                val b = c.boundsInWindow()
                bounds = Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
            },
        shape = RoundedCornerShape(12.dp),
        focusRequester = requester,
        extraKeys = extraKeys,
        onFocus = onFocus,
        selectOnTap = true,
        clickSound = null, // launch plays its own
        onLongPress = onLongPress,
    ) {
        // Inset when focused leaves a gap between the art and the focus ring.
        Box(
            Modifier
                .fillMaxSize()
                .padding(if (focused) 6.dp else 0.dp)
                .clip(RoundedCornerShape(if (focused) 8.dp else 12.dp))
                .background(art?.color?.let { Color(it).copy(alpha = 0.35f) } ?: p.surface),
            contentAlignment = Alignment.Center,
        ) {
            if (art == null) {
                Text(entry.label.take(1), color = p.textSecondary, fontSize = 40.sp)
            } else {
                // Box art isn't square: show all of it on its own color instead of cropping the title off.
                Image(art.bitmap, null, Modifier.fillMaxSize(), contentScale = if (art.isBanner) ContentScale.Fit else ContentScale.Crop)
            }
            if (running) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp).clip(CircleShape).background(p.accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.PlayArrow, "Running", tint = p.onAccent, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

// ---------------------------------------------------------------- bottom bar

@Composable
private fun BottomBar(ui: ConsoleUiState) {
    val p = LocalPalette.current
    val controllers by rememberControllers()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(4) { i ->
                    Box(
                        Modifier.size(width = 10.dp, height = 6.dp).clip(RoundedCornerShape(2.dp))
                            .background(if (i < controllers.size) p.accent else p.textSecondary.copy(alpha = 0.35f))
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Icon(Icons.Filled.SportsEsports, "${controllers.size} controllers", tint = p.textPrimary, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.weight(1f))
        val status = buildList {
            ui.session.notice?.let { add(it) }
            if (ui.privileged != Privileged.Status.READY) add("Limited mode")
            ui.session.outputMode?.let { add("TV ${it.size.long}×${it.size.short} · ${kotlin.math.round(it.refreshRate).toInt()}Hz") }
        }
        Text(
            status.joinToString("  ·  "),
            color = if (ui.session.notice != null || ui.privileged != Privileged.Status.READY) p.warning else p.textSecondary,
            fontSize = 13.sp,
        )
    }
}

/**
 * Fills the available width plus [extra] beyond the end edge, so a scrolling row runs past the
 * screen's safe margin to the edge of the display instead of being cut off at the margin.
 */
private fun Modifier.bleedEnd(extra: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    val px = extra.roundToPx()
    val width = constraints.maxWidth + px
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(0, 0) }
}
