package dev.pocketdock.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import dev.pocketdock.PocketDockApp
import dev.pocketdock.R
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.data.model.VmRuntimeState
import dev.pocketdock.data.model.WakePolicy
import dev.pocketdock.engine.ThermalGuard
import dev.pocketdock.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Always-active foreground service (specialUse) that keeps the embedded QEMU VM
 * and hosted Docker services alive when the app is backgrounded or swiped away.
 */
class DockerHostService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var thermalGuard: ThermalGuard? = null
    private var lastThermalAlertMs = 0L

    private val app: PocketDockApp get() = application as PocketDockApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thermalGuard = ThermalGuard(this) { label, severe ->
            app.vmManager.setThermalStatus(label)
            if (severe) maybePostThermalAlert(label)
        }.also { it.start() }

        scope.launch {
            app.vmManager.state.collect { state ->
                updateNotification(state)
                if (state.phase == VmPhase.STOPPED || state.phase == VmPhase.ASSETS_MISSING) {
                    releaseLocks()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                app.vmManager.stopVm()
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                promoteForeground(app.vmManager.state.value)
                app.vmManager.restartVm()
                return START_STICKY
            }
            else -> {
                promoteForeground(app.vmManager.state.value)
                scope.launch {
                    val cfg = app.preferencesStore.vmConfigFlow.first()
                    acquireLocksIfAllowed(cfg.wakePolicy)
                    app.vmManager.startVm()
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        thermalGuard?.stop()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    private fun promoteForeground(state: VmRuntimeState) {
        val notif = buildNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireLocksIfAllowed(policy: WakePolicy) {
        val shouldHold = when (policy) {
            WakePolicy.ALWAYS -> true
            WakePolicy.CHARGING_ONLY -> isDeviceCharging()
            WakePolicy.OFF -> false
        }
        if (!shouldHold) {
            releaseLocks()
            return
        }
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketDock::VmWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "PocketDock::VmWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun isDeviceCharging(): Boolean {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.isCharging
    }

    private fun updateNotification(state: VmRuntimeState) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(state))
    }

    private fun buildNotification(state: VmRuntimeState): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, DockerHostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val restartIntent = PendingIntent.getService(
            this, 2,
            Intent(this, DockerHostService::class.java).setAction(ACTION_RESTART),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = when (state.phase) {
            VmPhase.RUNNING -> "PocketDock Active · ${state.containersUp} running"
            VmPhase.BOOTING_GUEST, VmPhase.STARTING, VmPhase.EXTRACTING -> "PocketDock Starting..."
            VmPhase.STOPPING -> "PocketDock Stopping..."
            VmPhase.ASSETS_MISSING -> "PocketDock Setup Required"
            VmPhase.ERROR -> "PocketDock Engine Alert"
            VmPhase.STOPPED -> "PocketDock Idle"
        }
        val text = if (state.phase == VmPhase.RUNNING) {
            val ip = state.wifiIp.ifBlank { "127.0.0.1" }
            val ramMb = state.memUsedBytes / (1024 * 1024)
            "IP $ip · ${ramMb} MB RAM · ${state.thermalStatus}"
        } else {
            state.message
        }

        return NotificationCompat.Builder(this, PocketDockApp.CHANNEL_HOST)
            .setSmallIcon(R.drawable.ic_qs_pocketdock)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(state.phase != VmPhase.STOPPED)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .addAction(0, "Restart", restartIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun maybePostThermalAlert(label: String) {
        val now = System.currentTimeMillis()
        if (now - lastThermalAlertMs < 5 * 60_000L) return
        lastThermalAlertMs = now
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, PocketDockApp.CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Device temperature: $label")
            .setContentText("PocketDock containers may throttle. Consider stopping heavy stacks.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(ALERT_NOTIF_ID, notif)
    }

    companion object {
        const val ACTION_START = "dev.pocketdock.action.START"
        const val ACTION_STOP = "dev.pocketdock.action.STOP"
        const val ACTION_RESTART = "dev.pocketdock.action.RESTART"
        private const val NOTIF_ID = 1001
        private const val ALERT_NOTIF_ID = 1002

        fun start(context: Context) {
            val intent = Intent(context, DockerHostService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, DockerHostService::class.java).setAction(ACTION_STOP))
        }

        fun restart(context: Context) {
            val intent = Intent(context, DockerHostService::class.java).setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
