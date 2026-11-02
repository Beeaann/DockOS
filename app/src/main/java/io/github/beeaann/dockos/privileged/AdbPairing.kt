package io.github.beeaann.dockos.privileged

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import io.github.beeaann.dockos.R
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.InetAddress

/**
 * One-time pairing with Wireless debugging, the same flow Android uses for a computer:
 *  1. The user opens Wireless debugging → "Pair device with pairing code".
 *  2. DockOS finds the pairing service over mDNS and shows a notification with a reply box.
 *  3. The user types the 6-digit code into the notification, without leaving Settings.
 */
object AdbPairing {
    private const val CHANNEL = "pairing"
    private const val NOTIFICATION_ID = 7
    const val KEY_CODE = "pairing_code"

    enum class Stage { IDLE, WAITING_FOR_DIALOG, READY_FOR_CODE, PAIRING, DONE, FAILED }

    private val _stage = MutableStateFlow(Stage.IDLE)
    val stage: StateFlow<Stage> = _stage.asStateFlow()

    private var mdns: AdbMdns? = null
    @Volatile private var host: InetAddress? = null
    @Volatile private var port: Int = -1
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context) {
        val app = context.applicationContext
        createChannel(app)
        stopDiscovery()
        port = -1
        _stage.value = Stage.WAITING_FOR_DIALOG
        notify(app, "Waiting for Wireless debugging", "Tap \"Pair device with pairing code\".", withReply = false)
        mdns = AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { h, p ->
            if (p > 0 && _stage.value != Stage.PAIRING && _stage.value != Stage.DONE) {
                host = h
                port = p
                _stage.value = Stage.READY_FOR_CODE
                notify(app, "Enter the pairing code", "Type the 6-digit code shown in Wireless debugging.", withReply = true)
            }
        }.also { it.start() }
    }

    fun cancel(context: Context) {
        stopDiscovery()
        _stage.value = Stage.IDLE
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    internal fun submit(context: Context, code: String, onDone: () -> Unit) {
        val app = context.applicationContext
        val p = port
        if (p <= 0) {
            notify(app, "Pairing service not found", "Open \"Pair device with pairing code\" again.", withReply = false)
            onDone()
            return
        }
        _stage.value = Stage.PAIRING
        notify(app, "Pairing…", null, withReply = false)
        scope.launch {
            val ok = Privileged.pair(host?.hostAddress, p, code)
            if (ok) {
                stopDiscovery()
                _stage.value = Stage.DONE
                notify(app, "DockOS is paired", "Enhanced mode is on. You can close Settings.", withReply = false)
            } else {
                _stage.value = Stage.READY_FOR_CODE
                notify(app, "Wrong code or the code expired", "Try again with the current code.", withReply = true)
            }
            onDone()
        }
    }

    private fun stopDiscovery() {
        runCatching { mdns?.stop() }
        mdns = null
    }

    private fun createChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Setup", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun notify(context: Context, title: String, text: String?, withReply: Boolean) {
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(false)
            .setOngoing(withReply)
        if (withReply) {
            val reply = PendingIntent.getBroadcast(
                context, 0, Intent(context, PairingReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val input = RemoteInput.Builder(KEY_CODE).setLabel("Pairing code").build()
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Enter code", reply).addRemoteInput(input).build()
            )
        }
        runCatching { context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, builder.build()) }
    }
}

class PairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AdbPairing.KEY_CODE)
            ?.toString()?.filter { it.isDigit() }.orEmpty()
        if (code.isEmpty()) return
        val pending = goAsync()
        AdbPairing.submit(context, code) { pending.finish() }
    }
}
