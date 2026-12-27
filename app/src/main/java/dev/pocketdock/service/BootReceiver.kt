package dev.pocketdock.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.pocketdock.PocketDockApp
import dev.pocketdock.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Handles BOOT_COMPLETED safely across Android 10–16.
 * On Android 15+, background FGS starts may throw ForegroundServiceStartNotAllowedException;
 * when blocked, falls back to a one-tap notification to resume hosted services.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? PocketDockApp ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val cfg = app.preferencesStore.vmConfigFlow.first()
                if (!cfg.autoStartOnBoot) return@launch
                try {
                    DockerHostService.start(context)
                } catch (_: Exception) {
                    postResumeNotification(context)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun postResumeNotification(context: Context) {
        val openIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).putExtra("auto_start", true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(context, PocketDockApp.CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Resume PocketDock services")
            .setContentText("Tap to start the embedded Docker VM after device reboot.")
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(2001, notif)
    }
}
