package io.github.beeaann.dockos.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beeaann.dockos.BuildConfig
import io.github.beeaann.dockos.console.DisplayProfiles
import io.github.beeaann.dockos.console.DockMonitor
import io.github.beeaann.dockos.console.HomeRole
import io.github.beeaann.dockos.console.PixelSize
import io.github.beeaann.dockos.console.WmParser
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.ui.LocalPalette
import io.github.beeaann.dockos.settings.ConsoleSettings
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beeaann.dockos.ui.DockOsTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Phase 0 device verification. Each button exercises one platform assumption from
 * docs/DEVICE_TESTING.md and appends the raw result to a report that can be pasted into a
 * GitHub "Device report" issue. Touch-friendly on purpose: it is a developer screen.
 */
class DiagnosticsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val theme by ConsoleSettings.theme.collectAsStateWithLifecycle()
            DockOsTheme(theme) { Diagnostics() }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Diagnostics() {
        var log by remember { mutableStateOf(header()) }
        val scope = rememberCoroutineScope()
        fun append(title: String, body: String) {
            log += "\n## $title\n$body\n"
        }
        fun run(title: String, block: suspend () -> String) {
            scope.launch { append(title, runCatching { block() }.getOrElse { "ERROR ${it.javaClass.simpleName}: ${it.message}" }) }
        }

        val palette = LocalPalette.current
        Column(
            Modifier.fillMaxSize().background(palette.background).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { run("Displays") { displays() } }) { Text("Displays") }
                Button(onClick = { run("Controllers") { controllers() } }) { Text("Controllers") }
                Button(onClick = { run("Audio") { audio() } }) { Text("Audio") }
                Button(onClick = {
                    run("Enhanced mode") {
                        Privileged.awaitAvailable(10_000)
                        val id = Privileged.exec("id")?.output ?: "no shell"
                        "status=${Privileged.status.value} (${Privileged.identity()})\n$id"
                    }
                }) { Text("Enhanced mode") }
                Button(onClick = { run("wm size / density + TV profile") { wmAndProfile() } }) { Text("Resolution") }
                Button(onClick = { run("Panel off 5s") { panelTest() } }) { Text("Screen off 5s") }
                Button(onClick = { run("Home role") { homeRole() } }) { Text("Home role") }
                Button(onClick = { copy(log) }) { Text("Copy report") }
                Button(onClick = { log = header() }) { Text("Clear") }
            }
            Text(
                log,
                color = palette.textPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            )
        }
    }

    private fun header() = buildString {
        append("# DockOS device report\n")
        append("app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
        append("device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
        append("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} build=${Build.DISPLAY}\n")
    }

    private fun displays(): String = buildString {
        val dm = getSystemService(DisplayManager::class.java)
        val presentation = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).map { it.displayId }.toSet()
        dm.displays.forEach { d ->
            val m = d.mode
            append("id=${d.displayId} name='${d.name}' state=${d.state} flags=0x${Integer.toHexString(d.flags)}")
            append(" presentation=${d.displayId in presentation}\n")
            append("  mode=${m.physicalWidth}x${m.physicalHeight}@${m.refreshRate}\n")
            append("  supported=${d.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${"%.0f".format(it.refreshRate)}" }}\n")
        }
        append("DockMonitor sees: ${DockMonitor(this@DiagnosticsActivity) {}.current() ?: "no TV"}")
    }

    private fun controllers(): String = buildString {
        InputDevice.getDeviceIds().map { InputDevice.getDevice(it) }.filterNotNull()
            .filter { it.sources and (InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK) != 0 }
            .ifEmpty { return "no gamepads connected" }
            .forEach { d ->
                append("'${d.name}' vendor=0x${Integer.toHexString(d.vendorId)} product=0x${Integer.toHexString(d.productId)}")
                append(" external=${d.isExternal} vibrator=${if (Build.VERSION.SDK_INT >= 31) d.vibratorManager.vibratorIds.isNotEmpty() else @Suppress("DEPRECATION") d.vibrator.hasVibrator()}\n")
            }
    }

    /** Where game audio goes. Docked, media should route to the HDMI output (the TV). */
    private fun audio(): String = buildString {
        val am = getSystemService(AudioManager::class.java)
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build()
        if (Build.VERSION.SDK_INT >= 33) {
            val route = am.getAudioDevicesForAttributes(media).joinToString { "${typeName(it.type)} '${it.productName}'" }
            appendLine("game audio -> ${route.ifEmpty { "unknown" }}")
        }
        append("outputs: ")
        appendLine(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString { typeName(it.type) })
        append("media volume${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
        append(" fixed=${am.isVolumeFixed}")
    }

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI_EARC"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "PHONE_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "HEADPHONES"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "HEADSET"
        else -> "type$type"
    }

    private suspend fun wmAndProfile(): String {
        val size = Privileged.exec("wm size") ?: return "Enhanced mode unavailable"
        val density = Privileged.exec("wm density")
        val panel = WmParser.parse(size.output).physical?.let(PixelSize::parse)
        val tv = DockMonitor(this) {}.current()
        val profile = if (panel != null && tv != null) DisplayProfiles.compute(panel, tv.size).toString() else "n/a (needs a TV)"
        return "${size.output}\n${density?.output}\nTV=$tv\nprofile=$profile"
    }

    private suspend fun panelTest(): String {
        val off = Privileged.setInternalDisplayPower(false) ?: return "Enhanced mode unavailable"
        delay(5_000)
        val on = Privileged.setInternalDisplayPower(true)
        return "OFF:\n$off\nON:\n$on\n(Did the TV keep showing the picture while the phone was dark?)"
    }

    private suspend fun homeRole(): String =
        "holdsRole=${HomeRole.isHeld(this)} shellHolder=${HomeRole.currentHolder() ?: "unknown (enhanced mode unavailable)"}"

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("DockOS report", text))
        Toast.makeText(this, "Report copied", Toast.LENGTH_SHORT).show()
    }
}
