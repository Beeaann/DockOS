package io.github.beeaann.dockos.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

data class BatteryStatus(val percent: Int, val charging: Boolean)

enum class NetworkKind { NONE, WIFI, ETHERNET, CELLULAR, OTHER }

/** @param level 0..4 signal bars where known (Wi-Fi), otherwise 4. */
data class NetworkStatus(val kind: NetworkKind, val level: Int, val validated: Boolean)

data class Controller(
    val id: Int,
    val name: String,
    /** Battery percentage when the controller reports it (Android 12+), else null. */
    val battery: Int?,
    val vendorId: Int,
    val productId: Int,
)

/*
 * All status sources are event-driven (sticky broadcast, network callback, input-device
 * listener) and registered only while the dashboard is composed, so nothing runs during play.
 */

@Composable
fun rememberBattery(): State<BatteryStatus?> {
    val context = LocalContext.current
    val state = remember { mutableStateOf<BatteryStatus?>(null) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                state.value = intent.toBattery()
            }
        }
        val sticky = ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        sticky?.let { state.value = it.toBattery() }
        onDispose { context.unregisterReceiver(receiver) }
    }
    return state
}

private fun Intent.toBattery(): BatteryStatus? {
    val level = getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    if (level < 0 || scale <= 0) return null
    val status = getIntExtra(BatteryManager.EXTRA_STATUS, -1)
    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    return BatteryStatus(level * 100 / scale, charging)
}

@Composable
fun rememberNetwork(): State<NetworkStatus> {
    val context = LocalContext.current
    val state = remember { mutableStateOf(NetworkStatus(NetworkKind.NONE, 0, false)) }
    DisposableEffect(context) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                state.value = caps.toStatus()
            }

            override fun onLost(network: Network) {
                state.value = NetworkStatus(NetworkKind.NONE, 0, false)
            }
        }
        cm.registerDefaultNetworkCallback(callback)
        onDispose { cm.unregisterNetworkCallback(callback) }
    }
    return state
}

private fun NetworkCapabilities.toStatus(): NetworkStatus {
    val kind = when {
        hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.ETHERNET
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
        hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
        else -> NetworkKind.OTHER
    }
    val level = if (kind == NetworkKind.WIFI && signalStrength != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
        @Suppress("DEPRECATION") WifiManager.calculateSignalLevel(signalStrength, 5)
    } else 4
    return NetworkStatus(kind, level, hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
}

@Composable
fun rememberControllers(): State<List<Controller>> {
    val context = LocalContext.current
    val state = remember { mutableStateOf(currentControllers()) }
    DisposableEffect(context) {
        val im = context.getSystemService(InputManager::class.java)
        val listener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) { state.value = currentControllers() }
            override fun onInputDeviceRemoved(deviceId: Int) { state.value = currentControllers() }
            override fun onInputDeviceChanged(deviceId: Int) { state.value = currentControllers() }
        }
        im.registerInputDeviceListener(listener, null)
        onDispose { im.unregisterInputDeviceListener(listener) }
    }
    return state
}

/**
 * Every physical game controller. Besides devices that report gamepad/joystick input, this
 * also counts external devices that have a gamepad A button, which catches controllers in
 * "keyboard" or Switch/D-input modes that some 8BitDo and generic pads use.
 */
fun currentControllers(): List<Controller> =
    InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }
        .filter { d ->
            !d.isVirtual && (
                d.supportsSource(InputDevice.SOURCE_GAMEPAD) ||
                    d.supportsSource(InputDevice.SOURCE_JOYSTICK) ||
                    (d.isExternal && d.hasKeys(KeyEvent.KEYCODE_BUTTON_A).firstOrNull() == true)
                )
        }
        // One physical pad can expose several input devices (buttons, touchpad, motion).
        .distinctBy { it.descriptor }
        .map { d ->
            val battery = if (Build.VERSION.SDK_INT >= 31) {
                d.batteryState.takeIf { it.isPresent }?.capacity?.takeIf { !it.isNaN() }?.let { (it * 100).toInt() }
            } else null
            Controller(d.id, d.name, battery, d.vendorId, d.productId)
        }
