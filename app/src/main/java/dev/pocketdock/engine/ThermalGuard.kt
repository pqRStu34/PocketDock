package dev.pocketdock.engine

import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Monitors Android thermal status (API 29+) so background container hosting can warn
 * the user before severe overheating drains the battery or triggers OEM throttling.
 */
class ThermalGuard(
    context: Context,
    private val onStatusChanged: (label: String, severe: Boolean) -> Unit
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var listener: PowerManager.OnThermalStatusChangedListener? = null

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onStatusChanged("Normal", false)
            return
        }
        if (listener != null) return
        val l = PowerManager.OnThermalStatusChangedListener { status ->
            val (label, severe) = describe(status)
            onStatusChanged(label, severe)
        }
        listener = l
        powerManager.addThermalStatusListener(l)
        val (label, severe) = describe(powerManager.currentThermalStatus)
        onStatusChanged(label, severe)
    }

    fun stop() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        listener?.let {
            powerManager.removeThermalStatusListener(it)
            listener = null
        }
    }

    private fun describe(status: Int): Pair<String, Boolean> {
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "Normal" to false
            PowerManager.THERMAL_STATUS_LIGHT -> "Warm" to false
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate" to false
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe" to true
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical" to true
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Emergency" to true
            else -> if (Build.VERSION.SDK_INT >= 29) "Normal" to false else "Unknown" to false
        }
    }
}
