package dev.pocketdock.engine

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.core.content.ContextCompat
import dev.pocketdock.data.model.DeviceDiagnostics
import java.io.File

object DeviceDiagnosticsProvider {
    fun collect(context: Context, paths: VmPaths): DeviceDiagnostics {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryIgnored = pm.isIgnoringBatteryOptimizations(context.packageName)

        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val statFs = StatFs(context.filesDir.absolutePath)
        val freeGb = statFs.availableBytes / (1024.0 * 1024.0 * 1024.0)

        val kernel = runCatching {
            File("/proc/version").readText().split(" ").getOrNull(2) ?: System.getProperty("os.version")
        }.getOrDefault(System.getProperty("os.version")) ?: "unknown"

        return DeviceDiagnostics(
            androidVersion = Build.VERSION.RELEASE ?: "?",
            apiLevel = Build.VERSION.SDK_INT,
            kernelVersion = kernel,
            architecture = System.getProperty("os.arch") ?: "arm64",
            supportedAbis = Build.SUPPORTED_ABIS.joinToString(", "),
            totalRamMb = memInfo.totalMem / (1024 * 1024),
            freeStorageGb = freeGb,
            batteryOptimizationIgnored = batteryIgnored,
            notificationsGranted = notifGranted,
            qemuBinaryReady = paths.qemuInstalled,
            guestImageReady = paths.imageInstalled || AssetExtractor.hasBundledAssets(context)
        )
    }
}
