package dev.pocketdock.service

import android.content.ComponentName
import android.content.Context
import android.app.StatusBarManager
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.pocketdock.PocketDockApp
import dev.pocketdock.R
import dev.pocketdock.data.model.VmPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android 13+ Quick Settings tile shown alongside Wi-Fi / Bluetooth toggles.
 * Displays live PocketDock VM status and toggles Start/Stop with one tap.
 */
class PocketDockTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    private val app: PocketDockApp get() = application as PocketDockApp

    override fun onStartListening() {
        super.onStartListening()
        stateJob?.cancel()
        stateJob = scope.launch {
            app.vmManager.state.collect { state ->
                val tile = qsTile ?: return@collect
                when (state.phase) {
                    VmPhase.RUNNING -> {
                        tile.state = Tile.STATE_ACTIVE
                        tile.label = "PocketDock"
                        tile.subtitle = "${state.containersUp} up"
                    }
                    VmPhase.STARTING, VmPhase.BOOTING_GUEST, VmPhase.EXTRACTING, VmPhase.STOPPING -> {
                        tile.state = Tile.STATE_ACTIVE
                        tile.label = "PocketDock"
                        tile.subtitle = state.phase.name.lowercase().replaceFirstChar(Char::uppercase)
                    }
                    VmPhase.ASSETS_MISSING -> {
                        tile.state = Tile.STATE_UNAVAILABLE
                        tile.label = "PocketDock"
                        tile.subtitle = "Setup needed"
                    }
                    VmPhase.STOPPED, VmPhase.ERROR -> {
                        tile.state = Tile.STATE_INACTIVE
                        tile.label = "PocketDock"
                        tile.subtitle = "Stopped"
                    }
                }
                tile.updateTile()
            }
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val phase = app.vmManager.state.value.phase
        when (phase) {
            VmPhase.RUNNING, VmPhase.BOOTING_GUEST, VmPhase.STARTING, VmPhase.EXTRACTING -> {
                DockerHostService.stop(this)
            }
            VmPhase.STOPPED, VmPhase.ERROR -> {
                DockerHostService.start(this)
            }
            VmPhase.ASSETS_MISSING, VmPhase.STOPPING -> Unit
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun requestPinTile(context: Context, onResult: (String) -> Unit) {
            val sbm = context.getSystemService(StatusBarManager::class.java)
            val component = ComponentName(context, PocketDockTileService::class.java)
            sbm.requestAddTileService(
                component,
                "PocketDock",
                Icon.createWithResource(context, R.drawable.ic_qs_pocketdock),
                context.mainExecutor
            ) { code ->
                val msg = when (code) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Added to Quick Settings"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Already in Quick Settings"
                    else -> "Tile not added (code $code)"
                }
                onResult(msg)
            }
        }
    }
}
