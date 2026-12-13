package io.github.beeaann.dockos.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Runs [action] on button release for gamepad keys. Down events are consumed too, so
 * Android's fallback key mapping (A → DPAD_CENTER) can't fire the action twice.
 */
fun Modifier.onGamepad(vararg bindings: Pair<Key, () -> Unit>): Modifier = onKeyEvent { e ->
    val action = bindings.firstOrNull { it.first == e.key }?.second ?: return@onKeyEvent false
    if (e.type == KeyEventType.KeyUp) action()
    true
}

/**
 * A focusable, tappable surface with the console focus treatment (raised fill + accent ring).
 *
 * Works the same with a controller, a keyboard and the touchscreen:
 *  - Controller A / D-pad center / Enter, or a tap: [onClick].
 *  - [selectOnTap]: the first tap only selects (focuses) it, a second tap activates it, like
 *    tapping a game on a console's touchscreen.
 *  - Long-press: [onLongPress] (e.g. game options).
 */
@Composable
fun FocusSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(14.dp),
    focusRequester: FocusRequester? = null,
    extraKeys: Array<Pair<Key, () -> Unit>> = emptyArray(),
    onFocus: (Boolean) -> Unit = {},
    selectOnTap: Boolean = false,
    onLongPress: (() -> Unit)? = null,
    /** Played on A / tap. Null when the action plays its own (e.g. launching a game). */
    clickSound: Sfx.Sound? = Sfx.Sound.SELECT,
    content: @Composable (focused: Boolean) -> Unit,
) {
    val p = LocalPalette.current
    var focused by remember { mutableStateOf(false) }
    val requester = focusRequester ?: remember { FocusRequester() }
    val sound by rememberUpdatedState(clickSound)
    val clickAction by rememberUpdatedState(onClick)
    val currentOnClick: () -> Unit = remember { { sound?.let(Sfx::play); clickAction() } }
    val onClick = currentOnClick
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val isFocused by rememberUpdatedState(focused)
    Box(
        modifier
            .focusRequester(requester)
            .onFocusChanged {
                if (it.isFocused && !focused) Sfx.focusMoved()
                focused = it.isFocused
                onFocus(it.isFocused)
            }
            .onGamepad(
                Key.ButtonA to onClick, Key.DirectionCenter to onClick, Key.Enter to onClick,
                // Extra buttons (Options, Close…) get the select sound too: every press is heard.
                Key.NumPadEnter to onClick, *extraKeys.map { (key, action) -> key to { Sfx.play(Sfx.Sound.SELECT); action() } }.toTypedArray(),
            )
            .focusable()
            .pointerInput(selectOnTap, onLongPress != null) {
                detectTapGestures(
                    onLongPress = if (onLongPress != null) { _ -> currentOnLongPress?.invoke() } else null,
                    onTap = {
                        if (selectOnTap && !isFocused) {
                            Sfx.noteNavigation()
                            runCatching { requester.requestFocus() }
                        }
                        else currentOnClick()
                    },
                )
            }
            .semantics {
                role = Role.Button
                onClick { currentOnClick(); true }
            }
            .clip(shape)
            .background(if (focused) p.surfaceRaised else p.surface)
            .then(if (focused) Modifier.border(3.dp, p.accent, shape) else Modifier),
        contentAlignment = Alignment.Center,
    ) { content(focused) }
}

/** On-screen button glyph, e.g. (A) Start. With [onClick] it is also a touch button. */
@Composable
fun ButtonPrompt(
    glyph: String,
    label: String,
    color: Color = LocalPalette.current.textPrimary,
    onClick: (() -> Unit)? = null,
) {
    val p = LocalPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        // Tappable on a touch screen, but never a D-pad focus stop: on a controller the prompt's
        // own button does this, and stopping on prompts gets in the way of moving between rows.
        modifier = if (onClick == null) Modifier else Modifier
            .clip(RoundedCornerShape(50))
            .focusProperties { canFocus = false }
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
            Text(glyph, color = p.background, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(6.dp))
        Text(label, color = color, fontSize = 15.sp)
    }
}

@Composable
fun Avatar(image: ImageBitmap?, size: Dp, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    Box(modifier.size(size).clip(CircleShape).background(p.surfaceRaised), contentAlignment = Alignment.Center) {
        if (image != null) {
            Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Filled.Person, null, tint = p.textSecondary, modifier = Modifier.size(size * 0.6f))
        }
    }
}

@Composable
fun rememberImage(key: Any?, loader: suspend () -> ImageBitmap?): ImageBitmap? {
    val image by produceState<ImageBitmap?>(null, key) { value = if (key == null) null else loader() }
    return image
}

data class DialogAction(val label: String, val onClick: () -> Unit)

/** Modal console dialog. B closes it; focus starts on the first action. */
@Composable
fun ConsoleDialog(title: String, message: String?, actions: List<DialogAction>, onDismiss: () -> Unit) {
    val p = LocalPalette.current
    val first = remember { FocusRequester() }
    BackHandler { Sfx.play(Sfx.Sound.BACK); onDismiss() }
    LaunchedEffect(Unit) { Sfx.play(Sfx.Sound.POPUP) }
    Box(Modifier.fillMaxSize().background(p.scrim).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(420.dp).clip(RoundedCornerShape(22.dp)).background(p.surface).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, color = p.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            if (message != null) Text(message, color = p.textSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            actions.forEachIndexed { i, action ->
                FocusSurface(
                    onClick = action.onClick,
                    modifier = Modifier.fillMaxWidth(),
                    focusRequester = if (i == 0) first else null,
                ) {
                    Text(action.label, color = p.textPrimary, fontSize = 16.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp))
                }
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

/** Battery outline with fill level and a charging bolt. */
@Composable
fun BatteryGlyph(percent: Int, charging: Boolean, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    val fill = when {
        charging -> p.good
        percent <= 15 -> p.warning
        else -> p.textPrimary
    }
    val outline = p.textPrimary
    Canvas(modifier.size(width = 30.dp, height = 15.dp)) {
        val stroke = 1.6.dp.toPx()
        val nub = 2.5.dp.toPx()
        val body = Size(size.width - nub - stroke, size.height - stroke)
        drawRoundRect(outline, Offset(stroke / 2, stroke / 2), body, CornerRadius(3.dp.toPx()), style = Stroke(stroke))
        drawRoundRect(outline, Offset(size.width - nub, size.height * 0.3f), Size(nub, size.height * 0.4f), CornerRadius(1.dp.toPx()))
        val inset = stroke + 1.5.dp.toPx()
        val maxW = body.width - inset * 2 + stroke
        drawRoundRect(
            fill, Offset(inset, inset), Size(maxW * percent.coerceIn(0, 100) / 100f, size.height - inset * 2),
            CornerRadius(1.5.dp.toPx()),
        )
        if (charging) {
            val w = size.width; val h = size.height
            val bolt = androidx.compose.ui.graphics.Path().apply {
                moveTo(w * 0.50f, h * 0.10f); lineTo(w * 0.30f, h * 0.55f); lineTo(w * 0.46f, h * 0.55f)
                lineTo(w * 0.40f, h * 0.92f); lineTo(w * 0.62f, h * 0.42f); lineTo(w * 0.47f, h * 0.42f); close()
            }
            drawPath(bolt, p.background)
        }
    }
}

/**
 * Wi-Fi fan: a dot plus three arcs, [level] (0..4) of them lit. Dot and arcs are evenly
 * spaced (gap == stroke width) so no step looks like a missing bar.
 */
@Composable
fun WifiGlyph(level: Int, color: Color, modifier: Modifier = Modifier) {
    val dim = color.copy(alpha = 0.28f)
    Canvas(modifier.size(width = 22.dp, height = 18.dp)) {
        val w = size.width
        val stroke = w * 0.1f
        val dot = w * 0.07f
        val center = Offset(w / 2, size.height - dot)
        drawCircle(if (level >= 1) color else dim, radius = dot, center = center)
        for (i in 1..3) {
            // Arc i's inner edge sits one stroke-width outside the previous element.
            val r = dot + stroke * (2 * i - 0.5f)
            drawArc(
                color = if (level >= i + 1) color else dim,
                startAngle = 225f, sweepAngle = 90f, useCenter = false,
                topLeft = Offset(center.x - r, center.y - r), size = Size(r * 2, r * 2),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
    }
}
