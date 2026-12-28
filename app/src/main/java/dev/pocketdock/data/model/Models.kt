package dev.pocketdock.data.model

import kotlinx.serialization.Serializable

enum class VmPhase {
    STOPPED,
    ASSETS_MISSING,
    EXTRACTING,
    STARTING,
    BOOTING_GUEST,
    RUNNING,
    STOPPING,
    ERROR
}

data class VmRuntimeState(
    val phase: VmPhase = VmPhase.STOPPED,
    val message: String = "Engine idle",
    val qemuInstalled: Boolean = false,
    val imageInstalled: Boolean = false,
    val dockerVersion: String = "",
    val uptimeSec: Long = 0,
    val cpuPercent: Double = 0.0,
    val memUsedBytes: Long = 0,
    val memTotalBytes: Long = 0,
    val diskUsedBytes: Long = 0,
    val diskTotalBytes: Long = 0,
    val containersUp: Int = 0,
    val containersTotal: Int = 0,
    val guestKernel: String = "",
    val wifiIp: String = "",
    val thermalStatus: String = "Normal",
    val restartAttempts: Int = 0
)

@Serializable
enum class BindScope {
    LOCALHOST,
    LAN
}

@Serializable
data class PortForwardRule(
    val id: String,
    val owner: String,
    val protocol: String = "tcp",
    val hostPort: Int,
    val guestPort: Int,
    val bindScope: BindScope = BindScope.LOCALHOST,
    val enabled: Boolean = true
) {
    val bindAddress: String
        get() = if (bindScope == BindScope.LAN) "0.0.0.0" else "127.0.0.1"

    fun url(lanIp: String): String {
        val host = if (bindScope == BindScope.LAN && lanIp.isNotBlank()) lanIp else "127.0.0.1"
        return "http://$host:$hostPort"
    }
}

@Serializable
enum class WakePolicy {
    ALWAYS,
    CHARGING_ONLY,
    OFF
}

@Serializable
enum class ThemePalette {
    OCEAN,
    EMERALD,
    AMBER,
    VIOLET
}

@Serializable
data class VmConfig(
    val vcpus: Int = 2,
    val ramMb: Int = 2048,
    val wakePolicy: WakePolicy = WakePolicy.ALWAYS,
    val autoStartOnBoot: Boolean = false,
    val amoledDark: Boolean = false,
    val dynamicColor: Boolean = false,
    val palette: ThemePalette = ThemePalette.OCEAN
)

data class DeviceDiagnostics(
    val androidVersion: String,
    val apiLevel: Int,
    val kernelVersion: String,
    val architecture: String,
    val supportedAbis: String,
    val totalRamMb: Long,
    val freeStorageGb: Double,
    val batteryOptimizationIgnored: Boolean,
    val notificationsGranted: Boolean,
    val qemuBinaryReady: Boolean,
    val guestImageReady: Boolean
)

data class RuntimeProbeItem(
    val id: String,
    val name: String,
    val available: Boolean,
    val version: String = ""
)

data class BackupInfo(
    val lastBackupAtMs: Long = 0L,
    val lastBackupName: String = ""
)

data class TailscaleStatus(
    val checked: Boolean = false,
    val installed: Boolean = false,
    val daemonRunning: Boolean = false,
    val backendState: String = "Stopped",
    val dnsName: String = "",
    val authUrl: String = "",
    val funnelPort: Int? = null,
    val funnelUrl: String = "",
    val version: String = "",
    val message: String = ""
) {
    val isConnected: Boolean
        get() = backendState.equals("Running", ignoreCase = true)

    val isFunnelActive: Boolean
        get() = isConnected && funnelUrl.isNotBlank()
}

@Serializable
data class ContainerPortDto(
    val IP: String = "",
    val PrivatePort: Int = 0,
    val PublicPort: Int = 0,
    val Type: String = "tcp"
)

@Serializable
data class ContainerSummary(
    val Id: String,
    val Names: List<String> = emptyList(),
    val Image: String = "",
    val State: String = "unknown",
    val Status: String = "",
    val Created: Long = 0,
    val Ports: List<ContainerPortDto> = emptyList(),
    val Labels: Map<String, String> = emptyMap()
) {
    val displayName: String
        get() = Names.firstOrNull()?.removePrefix("/") ?: Id.take(12)

    val shortId: String
        get() = Id.take(12)

    val isRunning: Boolean
        get() = State.equals("running", ignoreCase = true)

    val stackName: String?
        get() = Labels["com.docker.compose.project"]
}

@Serializable
data class StackSummary(
    val name: String,
    val composeYaml: String = "",
    val envContent: String = "",
    val updatedAt: Long = 0,
    val bootPriority: Int = 100
)

@Serializable
data class ImageSummary(
    val Id: String,
    val RepoTags: List<String> = emptyList(),
    val Size: Long = 0,
    val Created: Long = 0
)

@Serializable
data class VolumeSummary(
    val Name: String,
    val Driver: String = "local",
    val Mountpoint: String = "",
    val CreatedAt: String = ""
)

@Serializable
data class HealthResponse(
    val status: String = "",
    val dockerReady: Boolean = false,
    val version: String = "",
    val uptimeSec: Long = 0
)

@Serializable
data class GuestSystemStats(
    val cpuPercent: Double = 0.0,
    val memUsedBytes: Long = 0,
    val memTotalBytes: Long = 0,
    val diskUsedBytes: Long = 0,
    val diskTotalBytes: Long = 0,
    val kernelVersion: String = "",
    val arch: String = "",
    val numCpu: Int = 0
)

@Serializable
data class StatsResponse(
    val system: GuestSystemStats = GuestSystemStats(),
    val dockerVersion: String = "",
    val dockerApi: String = "",
    val containersTotal: Int = 0,
    val containersUp: Int = 0,
    val uptimeSec: Long = 0
)

data class LogEntry(
    val stream: String,
    val line: String
)

@Serializable
data class WorkspaceEntry(
    val name: String,
    val path: String,
    val isDir: Boolean = false,
    val size: Long = 0,
    val updatedAt: Long = 0,
    val ext: String = ""
) {
    val isRunnable: Boolean
        get() = !isDir && (ext in setOf("py", "js", "mjs", "go", "sh") || name.lowercase() in setOf("requirements.txt", "package.json"))

    val supportsBackground: Boolean
        get() = !isDir && ext in setOf("py", "js", "mjs", "go", "sh")
}

@Serializable
data class WorkspaceListResponse(
    val baseDir: String = "/var/lib/pocketdock/workspace",
    val path: String = "",
    val entries: List<WorkspaceEntry> = emptyList()
)

@Serializable
data class WorkspaceJob(
    val id: String,
    val path: String,
    val command: String = "",
    val pid: Int = 0,
    val running: Boolean = false,
    val startedAt: Long = 0,
    val exitCode: Int = 0
)
