package io.github.beeaann.dockos.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beeaann.dockos.console.ConsoleSession
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.settings.AspectMode
import io.github.beeaann.dockos.settings.FrameRateLimit
import io.github.beeaann.dockos.settings.RenderResolution
import io.github.beeaann.dockos.settings.TvOutput
import io.github.beeaann.dockos.settings.TvSettings
import io.github.beeaann.dockos.settings.UiSize
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

// ---------------------------------------------------------------- TV settings list

@Composable
fun TvSettingsScreen(ui: ConsoleUiState, actions: ConsoleActions, onBack: () -> Unit, navigate: (Screen) -> Unit) {
    val p = LocalPalette.current
    val tv = ui.tv
    val first = remember { FocusRequester() }
    val phoneHz = rememberPhoneRefreshRate()
    fun onOff(v: Boolean) = if (v) "On" else "Off"
    fun <E : Enum<E>> next(values: Array<E>, current: E, skip: Set<E> = emptySet()): E {
        var i = current.ordinal
        do { i = (i + 1) % values.size } while (values[i] in skip)
        return values[i]
    }

    ScreenScaffold("TV", onBack) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp)) {
            if (ui.privileged != Privileged.Status.READY) {
                item {
                    Text(
                        "These settings need enhanced mode (Settings → Enhanced mode).",
                        color = p.warning, fontSize = 14.sp,
                    )
                }
            }
            item {
                val tvNow = ui.session.outputMode?.let { "TV output ${it.size.long}×${it.size.short} at ${Math.round(it.refreshRate)}Hz" }
                    ?.let { if (phoneHz != null) "$it  ·  phone $phoneHz Hz" else it }
                val now = ui.session.profile?.size?.let { "rendering ${it.long}×${it.short}, ${ratioLabel(it.long.toDouble() / it.short)}" }
                val line = listOfNotNull(tvNow, now).joinToString("  ·  ")
                if (line.isNotEmpty()) Text(line, color = p.textSecondary, fontSize = 14.sp)
                else Text("Connect a TV to see these changes live.", color = p.textSecondary, fontSize = 14.sp)
            }
            item {
                val limited = when (ui.session.tvLimit) {
                    ConsoleSession.LIMIT_60 -> if (tv.output == TvOutput.HIGH_REFRESH) " (this TV: 60Hz)" else ""
                    ConsoleSession.LIMIT_OFF -> if (tv.output != TvOutput.TV_DEFAULT) " (this TV: not supported)" else ""
                    else -> ""
                }
                val now = listOfNotNull(
                    ui.session.outputMode?.let { "TV ${Math.round(it.refreshRate)}Hz" },
                    phoneHz?.let { "phone ${it}Hz" },
                ).joinToString(" · ")
                SettingRow("Refresh rate", tv.output.label + limited + if (now.isNotEmpty()) "  ($now)" else "", null) {
                    actions.updateTv { it.copy(output = next(TvOutput.entries.toTypedArray(), it.output)) }
                }
            }
            item {
                SettingRow("Frame rate limit", tv.frameRate.label, null) {
                    actions.updateTv { it.copy(frameRate = next(FrameRateLimit.entries.toTypedArray(), it.frameRate)) }
                }
            }
            item {
                SettingRow("Show refresh rate", onOff(tv.showRefreshRate), null) {
                    actions.updateTv { it.copy(showRefreshRate = !it.showRefreshRate) }
                }
            }
            item {
                SettingRow("Show FPS", onOff(tv.showFps), null) {
                    actions.updateTv { it.copy(showFps = !it.showFps) }
                }
            }
            item {
                SettingRow("Adjust picture shape", aspectLabel(tv), first) { navigate(Screen.TV_PICTURE) }
            }
            item {
                SettingRow("Aspect ratio preset", tv.aspect.label, null) {
                    actions.updateTv { it.copy(aspect = next(AspectMode.entries.toTypedArray(), it.aspect, setOf(AspectMode.CUSTOM))) }
                }
            }
            item {
                SettingRow("Resolution", tv.resolution.label, null) {
                    actions.updateTv { it.copy(resolution = next(RenderResolution.entries.toTypedArray(), it.resolution)) }
                }
            }
            item {
                val area = if (tv.overscanX == 0f && tv.overscanY == 0f) "Full" else
                    "${100 - (tv.overscanX * 200).roundToInt()}% × ${100 - (tv.overscanY * 200).roundToInt()}%"
                SettingRow("Adjust screen area", area, null) { navigate(Screen.TV_AREA) }
            }
            item {
                SettingRow("Interface size", tv.uiSize.label, null) {
                    actions.updateTv { it.copy(uiSize = next(UiSize.entries.toTypedArray(), it.uiSize)) }
                }
            }
            item {
                SettingRow("Turn off phone screen while docked", onOff(tv.panelOff), null) {
                    actions.updateTv { it.copy(panelOff = !it.panelOff) }
                }
            }
            item {
                SettingRow("Hide navigation buttons", onOff(tv.hideNavBar), null) {
                    actions.updateTv { it.copy(hideNavBar = !it.hideNavBar) }
                }
            }
            item {
                SettingRow("Lock to landscape", onOff(tv.lockLandscape), null) {
                    actions.updateTv { it.copy(lockLandscape = !it.lockLandscape) }
                }
            }
            item {
                SettingRow("Use camera cutout area", onOff(tv.hideCutout), null) {
                    actions.updateTv { it.copy(hideCutout = !it.hideCutout) }
                }
            }
            item {
                SettingRow("Close other games when starting one", onOff(tv.closeOtherGames), null) {
                    actions.updateTv { it.copy(closeOtherGames = !it.closeOtherGames) }
                }
            }
            item {
                SettingRow("Game performance mode", onOff(tv.performanceMode), null) {
                    actions.updateTv { it.copy(performanceMode = !it.performanceMode) }
                }
            }
            item {
                Text(
                    "Refresh rate: Android always sends a TV its highest resolution, even when the adapter can only " +
                        "carry it at 30Hz, which makes everything choppy. 60Hz picks the sharpest mode that runs at 60Hz, " +
                        "which is what games and emulators are made for; the highest refresh rate makes menus smoother " +
                        "but can make emulators stutter. Frame rate limit: games and the TV picture run at the phone " +
                        "screen's rate, so while docked DockOS turns off Power saving and Motion smoothness \"Standard\" " +
                        "(both cap it at 60) and puts them back when you undock. The phone's screen can only run at " +
                        "30, 60, 96 or 120. Picture shape and resolution apply from the next game you start. " +
                        "Lower resolutions run games more smoothly and keep the phone cooler; the TV scales the picture up.",
                    color = p.textSecondary, fontSize = 13.sp, modifier = Modifier.width(640.dp),
                )
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

/** The phone's own display refresh rate (what paces games and the mirrored TV picture), updated live. */
@Composable
private fun rememberPhoneRefreshRate(): Int? {
    val context = LocalContext.current
    val state = produceState<Int?>(null) {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        fun read() = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate?.let { Math.round(it) }
        value = read()
        val listener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == android.view.Display.DEFAULT_DISPLAY) value = read()
            }
        }
        dm.registerDisplayListener(listener, android.os.Handler(android.os.Looper.getMainLooper()))
        awaitDispose { dm.unregisterDisplayListener(listener) }
    }
    return state.value
}

private fun aspectLabel(tv: TvSettings) = when (tv.aspect) {
    AspectMode.AUTO -> "Match TV"
    AspectMode.CUSTOM -> ratioLabel(tv.customAspect)
    else -> tv.aspect.label
}

private val NAMED_RATIOS = listOf(16.0 / 9 to "16:9", 16.0 / 10 to "16:10", 21.0 / 9 to "21:9", 4.0 / 3 to "4:3", 32.0 / 9 to "32:9")

/** "1.78:1 (16:9)" */
private fun ratioLabel(r: Double): String {
    val named = NAMED_RATIOS.firstOrNull { abs(it.first - r) / r < 0.006 }?.second
    val num = String.format(Locale.US, "%.2f:1", r)
    return if (named != null) "$num ($named)" else num
}

// ---------------------------------------------------------------- calibration screens

private const val MIN_ASPECT = 1.2
private const val MAX_ASPECT = 2.6
private const val ASPECT_STEP = 1.008
private const val MAX_OVERSCAN = 0.1f
private const val OVERSCAN_STEP = 0.0025f

/**
 * Picture-shape calibration, like a console's "adjust screen size" screen: arrows sit at the
 * very edges of the picture. If there are black bars at the sides of the TV, press right to
 * widen the picture until the side arrows touch the TV's edges; if there are bars at the top and
 * bottom, press up. The picture is resized live.
 */
@Composable
fun PictureShapeScreen(ui: ConsoleUiState, actions: ConsoleActions, onDone: () -> Unit) {
    val start = remember {
        ui.session.profile?.size?.let { it.long.toDouble() / it.short } ?: ui.tv.aspectRatio ?: (16.0 / 9)
    }
    var ratio by remember { mutableDoubleStateOf(start) }
    fun change(factor: Double) {
        ratio = (ratio * factor).coerceIn(MIN_ASPECT, MAX_ASPECT)
        actions.previewAspect(ratio)
    }
    // Leaving by any route (B, Home, save) drops the preview; a save has already stored it.
    DisposableEffect(Unit) { onDispose { actions.previewAspect(null) } }

    CalibrationCanvas(
        title = "Adjust picture shape",
        help = "Make the arrows touch the edges of your TV.\n◀ ▶ narrower or wider    ▲ ▼ taller or shorter",
        value = ratioLabel(ratio) + if (!ui.session.docked) "  ·  connect a TV to preview" else "",
        insetX = 0f, insetY = 0f, edgeArrows = true,
        onKey = { key ->
            when (key) {
                Key.DirectionRight -> change(ASPECT_STEP)
                Key.DirectionLeft -> change(1 / ASPECT_STEP)
                Key.DirectionUp -> change(1 / ASPECT_STEP)
                Key.DirectionDown -> change(ASPECT_STEP)
                else -> return@CalibrationCanvas false
            }
            true
        },
        onSave = {
            actions.updateTv { it.copy(aspect = AspectMode.CUSTOM, customAspect = ratio) }
            onDone()
        },
        onReset = {
            actions.updateTv { it.copy(aspect = AspectMode.AUTO) }
            onDone()
        },
        resetLabel = "Match TV",
    )
}

/**
 * Screen-area calibration for TVs that crop the picture edges (overscan): move the corner
 * arrows until their tips are just visible. Shrinks DockOS's own screens to fit.
 */
@Composable
fun ScreenAreaScreen(ui: ConsoleUiState, actions: ConsoleActions, onDone: () -> Unit) {
    var x by remember { mutableFloatStateOf(ui.tv.overscanX) }
    var y by remember { mutableFloatStateOf(ui.tv.overscanY) }
    CalibrationCanvas(
        title = "Adjust screen area",
        help = "Move the corner arrows until their tips are just visible on your TV.\n◀ ▶ narrower or wider    ▲ ▼ taller or shorter",
        value = "${100 - (x * 200).roundToInt()}% × ${100 - (y * 200).roundToInt()}%",
        insetX = x, insetY = y, edgeArrows = false,
        onKey = { key ->
            when (key) {
                Key.DirectionRight -> x = (x - OVERSCAN_STEP).coerceIn(0f, MAX_OVERSCAN)
                Key.DirectionLeft -> x = (x + OVERSCAN_STEP).coerceIn(0f, MAX_OVERSCAN)
                Key.DirectionUp -> y = (y - OVERSCAN_STEP).coerceIn(0f, MAX_OVERSCAN)
                Key.DirectionDown -> y = (y + OVERSCAN_STEP).coerceIn(0f, MAX_OVERSCAN)
                else -> return@CalibrationCanvas false
            }
            true
        },
        onSave = {
            actions.updateTv { it.copy(overscanX = x, overscanY = y) }
            onDone()
        },
        onReset = { x = 0f; y = 0f },
        resetLabel = "Full screen",
    )
}

/**
 * Full-bleed calibration surface. D-pad presses (including key repeat while held) go to [onKey];
 * A saves, X resets, B goes back (handled by the screen's BackHandler).
 */
@Composable
private fun CalibrationCanvas(
    title: String,
    help: String,
    value: String,
    insetX: Float,
    insetY: Float,
    edgeArrows: Boolean,
    onKey: (Key) -> Boolean,
    onSave: () -> Unit,
    onReset: () -> Unit,
    resetLabel: String,
) {
    val p = LocalPalette.current
    val focus = remember { FocusRequester() }
    val line = Color.White
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focus)
            .onPreviewKeyEvent { e ->
                when (e.key) {
                    Key.ButtonA, Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (e.type == KeyEventType.KeyUp) { Sfx.play(Sfx.Sound.SELECT); onSave() }; true
                    }
                    Key.ButtonX -> {
                        if (e.type == KeyEventType.KeyUp) { Sfx.play(Sfx.Sound.SELECT); onReset() }; true
                    }
                    else -> if (e.type == KeyEventType.KeyDown) onKey(e.key).also { if (it) Sfx.play(Sfx.Sound.TICK) } else e.key in DPAD
                }
            }
            .focusable(),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val l = size.width * insetX
            val t = size.height * insetY
            val r = size.width - l
            val b = size.height - t
            val stroke = 3.dp.toPx()
            val arrow = 34.dp.toPx()
            drawRect(line.copy(alpha = 0.35f), Offset(l, t), androidx.compose.ui.geometry.Size(r - l, b - t), style = Stroke(stroke))
            if (edgeArrows) {
                val cx = size.width / 2
                val cy = size.height / 2
                arrowHead(line, Offset(l, cy), Offset(1f, 0f), arrow)   // ◀ at left edge, pointing out
                arrowHead(line, Offset(r, cy), Offset(-1f, 0f), arrow)  // ▶
                arrowHead(line, Offset(cx, t), Offset(0f, 1f), arrow)   // ▲
                arrowHead(line, Offset(cx, b), Offset(0f, -1f), arrow)  // ▼
            } else {
                cornerArrow(line, Offset(l, t), 1f, 1f, arrow, stroke)
                cornerArrow(line, Offset(r, t), -1f, 1f, arrow, stroke)
                cornerArrow(line, Offset(l, b), 1f, -1f, arrow, stroke)
                cornerArrow(line, Offset(r, b), -1f, -1f, arrow, stroke)
            }
        }
        Column(
            Modifier.align(Alignment.Center).clip(RoundedCornerShape(18.dp)).background(Color(0xCC1B1D21)).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            Text(help, color = Color(0xFFC9CDD3), fontSize = 15.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(14.dp))
            Text(value, color = p.accent, fontSize = 20.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                ButtonPrompt("A", "Save", Color.White) { Sfx.play(Sfx.Sound.SELECT); onSave() }
                ButtonPrompt("X", resetLabel, Color.White) { Sfx.play(Sfx.Sound.SELECT); onReset() }
                ButtonPrompt("B", "Cancel", Color.White)
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

private val DPAD = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)

/** Filled triangle whose tip touches [tip], pointing away from [inward]. */
private fun DrawScope.arrowHead(color: Color, tip: Offset, inward: Offset, size: Float) {
    val base = tip + inward * size
    val side = Offset(-inward.y, inward.x) * (size * 0.6f)
    val path = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(base.x + side.x, base.y + side.y)
        lineTo(base.x - side.x, base.y - side.y)
        close()
    }
    drawPath(path, color)
}

/** An arrow pointing diagonally out into a corner, tip at [corner]. */
private fun DrawScope.cornerArrow(color: Color, corner: Offset, dx: Float, dy: Float, size: Float, stroke: Float) {
    drawLine(color, corner, corner + Offset(dx * size * 1.6f, dy * size * 1.6f), stroke)
    drawLine(color, corner, corner + Offset(dx * size, 0f), stroke)
    drawLine(color, corner, corner + Offset(0f, dy * size), stroke)
}
