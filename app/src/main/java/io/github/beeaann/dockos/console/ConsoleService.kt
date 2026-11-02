package io.github.beeaann.dockos.console

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.beeaann.dockos.MainActivity
import io.github.beeaann.dockos.R
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while the console is on, so dock/undock is handled even while a
 * game is in the foreground. Exists only between "launch DockOS" and "Exit console", and does
 * no work of its own: DockMonitor is event-driven.
 */
class ConsoleService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(docked = false), type)
        lifecycleScope.launch {
            ConsoleSession.state.map { it.docked }.distinctUntilChanged().collect { docked ->
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(docked))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_EXIT) ConsoleSession.exit()
        return START_STICKY
    }

    private fun notification(docked: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val exit = PendingIntent.getService(
            this, 1, Intent(this, ConsoleService::class.java).setAction(ACTION_EXIT), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(if (docked) R.string.notif_text_docked else R.string.notif_text_undocked))
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_action_exit), exit)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "console_session"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_EXIT = "io.github.beeaann.dockos.action.EXIT_CONSOLE"

        fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}
