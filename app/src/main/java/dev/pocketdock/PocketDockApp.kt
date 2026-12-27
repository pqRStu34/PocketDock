package dev.pocketdock

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import dev.pocketdock.data.local.PreferencesStore
import dev.pocketdock.data.local.SecretStore
import dev.pocketdock.data.remote.AgentApiClient
import dev.pocketdock.engine.AssetExtractor
import dev.pocketdock.engine.RuntimeManager
import dev.pocketdock.engine.VmManager

class PocketDockApp : Application() {
    lateinit var secretStore: SecretStore
        private set
    lateinit var preferencesStore: PreferencesStore
        private set
    lateinit var apiClient: AgentApiClient
        private set
    lateinit var runtimeManager: RuntimeManager
        private set
    lateinit var assetExtractor: AssetExtractor
        private set
    lateinit var vmManager: VmManager
        private set

    override fun onCreate() {
        super.onCreate()
        secretStore = SecretStore(this)
        preferencesStore = PreferencesStore(this)
        runtimeManager = RuntimeManager(this)
        assetExtractor = AssetExtractor(this)
        apiClient = AgentApiClient(
            baseUrl = "http://127.0.0.1:7080",
            tokenProvider = { secretStore.getOrCreateAgentToken() }
        )
        vmManager = VmManager(this, secretStore, preferencesStore, apiClient)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val hostChannel = NotificationChannel(
            CHANNEL_HOST,
            getString(R.string.notif_channel_host_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = getString(R.string.notif_channel_host_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS,
            getString(R.string.notif_channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notif_channel_alerts_desc)
        }
        nm.createNotificationChannel(hostChannel)
        nm.createNotificationChannel(alertsChannel)
    }

    companion object {
        const val CHANNEL_HOST = "pocketdock_host"
        const val CHANNEL_ALERTS = "pocketdock_alerts"
    }
}
