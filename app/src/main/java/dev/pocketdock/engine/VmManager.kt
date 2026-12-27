package dev.pocketdock.engine

import android.content.Context
import dev.pocketdock.data.local.PreferencesStore
import dev.pocketdock.data.local.SecretStore
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.data.model.VmRuntimeState
import dev.pocketdock.data.remote.AgentApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.ArrayDeque

/**
 * Supervises the embedded QEMU aarch64 process, serial console log ring buffer,
 * crash recovery backoff, guest /health polling, and live QMP port forwarding.
 */
class VmManager(
    private val context: Context,
    private val secretStore: SecretStore,
    private val preferencesStore: PreferencesStore,
    val apiClient: AgentApiClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val extractor = AssetExtractor(context)
    private val paths: VmPaths get() = extractor.resolvePaths()
    val qmpClient: QmpClient by lazy { QmpClient(paths.qmpSocket) }
    val portForwardManager: PortForwardManager by lazy { PortForwardManager(qmpClient) }

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<VmRuntimeState> = _state.asStateFlow()

    private val _serialLogs = MutableStateFlow<List<String>>(emptyList())
    val serialLogs: StateFlow<List<String>> = _serialLogs.asStateFlow()
    private val serialRing = ArrayDeque<String>(MAX_SERIAL_LINES)

    @Volatile
    private var qemuProcess: Process? = null
    @Volatile
    private var desiredRunning = false
    private var healthJob: Job? = null
    private var restartJob: Job? = null
    private var logJob: Job? = null

    private fun initialState(): VmRuntimeState {
        val p = paths
        val hasImage = p.imageInstalled || extractor.hasBundledAssets()
        val phase = if (p.qemuInstalled && hasImage) VmPhase.STOPPED else VmPhase.ASSETS_MISSING
        val msg = when {
            !p.qemuInstalled && !hasImage -> "Download QEMU & Alpine in Terminal"
            !p.qemuInstalled -> "QEMU missing — download in Terminal"
            !hasImage -> "Alpine image missing — download in Terminal"
            else -> "Ready to start"
        }
        return VmRuntimeState(
            phase = phase,
            message = msg,
            qemuInstalled = p.qemuInstalled,
            imageInstalled = hasImage,
            wifiIp = NetworkHelper.getCurrentLanIp(context)
        )
    }

    fun refreshDiagnosticsState() {
        val p = paths
        val hasImage = p.imageInstalled || extractor.hasBundledAssets()
        _state.update {
            val nextPhase = when {
                it.phase == VmPhase.ASSETS_MISSING && p.qemuInstalled && hasImage -> VmPhase.STOPPED
                it.phase == VmPhase.STOPPED && (!p.qemuInstalled || !hasImage) -> VmPhase.ASSETS_MISSING
                else -> it.phase
            }
            val nextMsg = if (nextPhase == VmPhase.STOPPED && it.phase == VmPhase.ASSETS_MISSING) {
                "Ready to start"
            } else if (nextPhase == VmPhase.ASSETS_MISSING) {
                "Download QEMU & Alpine in Terminal"
            } else {
                it.message
            }
            it.copy(
                qemuInstalled = p.qemuInstalled,
                imageInstalled = hasImage,
                wifiIp = NetworkHelper.getCurrentLanIp(context),
                phase = nextPhase,
                message = nextMsg
            )
        }
    }

    fun setThermalStatus(label: String) {
        _state.update { it.copy(thermalStatus = label) }
    }

    fun startVm() {
        if (desiredRunning && qemuProcess?.isAlive == true) return
        desiredRunning = true
        restartJob?.cancel()
        scope.launch { bootInternal(attempt = 0) }
    }

    fun restartVm() {
        scope.launch {
            stopInternal(keepDesired = true)
            delay(1000)
            desiredRunning = true
            bootInternal(attempt = 0)
        }
    }

    fun stopVm() {
        desiredRunning = false
        restartJob?.cancel()
        scope.launch { stopInternal(keepDesired = false) }
    }

    suspend fun syncPortRules(rules: List<PortForwardRule>): List<String> {
        if (_state.value.phase != VmPhase.RUNNING) return emptyList()
        return portForwardManager.reconcile(rules)
    }

    fun clearSerialLogs() {
        synchronized(serialRing) { serialRing.clear() }
        _serialLogs.value = emptyList()
    }

    private suspend fun bootInternal(attempt: Int) {
        val config = preferencesStore.vmConfigFlow.first()
        val p = paths
        val hasImage = p.imageInstalled || extractor.hasBundledAssets()
        if (!p.qemuInstalled || !hasImage) {
            desiredRunning = false
            _state.update {
                it.copy(
                    phase = VmPhase.ASSETS_MISSING,
                    qemuInstalled = p.qemuInstalled,
                    imageInstalled = hasImage,
                    message = "Download QEMU & Alpine in Terminal"
                )
            }
            return
        }

        try {
            _state.update {
                it.copy(phase = VmPhase.EXTRACTING, message = "Preparing Alpine VM assets...", restartAttempts = attempt)
            }
            val extracted = extractor.ensureExtracted { status ->
                _state.update { it.copy(message = status) }
            }
            if (extracted.qmpSocket.exists()) extracted.qmpSocket.delete()

            _state.update { it.copy(phase = VmPhase.STARTING, message = "Launching QEMU (${config.vcpus} vCPU, ${config.ramMb} MB RAM)...") }
            val token = secretStore.getOrCreateAgentToken()
            val cmd = buildQemuCommand(extracted, config, token)
            val loggedCmd = cmd.joinToString(" ").replace(Regex("pocketdock_token=[^\\s]+"), "pocketdock_token=***")
            appendSerial("[pocketdock] exec: $loggedCmd")

            val pb = ProcessBuilder(cmd)
                .directory(extracted.vmDir)
                .redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = RuntimeManager(context).librarySearchPath()

            val proc = pb.start()
            qemuProcess = proc
            portForwardManager.clearActive()

            startSerialReader(proc)
            _state.update { it.copy(phase = VmPhase.BOOTING_GUEST, message = "Booting Alpine Linux & Docker daemon...") }
            startHealthLoop()

            // Monitor exit for crash recovery
            scope.launch {
                val exitCode = proc.waitFor()
                qemuProcess = null
                healthJob?.cancel()
                portForwardManager.clearActive()
                appendSerial("[pocketdock] QEMU exited with code $exitCode")
                if (desiredRunning) {
                    scheduleCrashRestart(attempt + 1, exitCode)
                } else {
                    _state.update { it.copy(phase = VmPhase.STOPPED, message = "Stopped", dockerVersion = "") }
                }
            }
        } catch (e: Exception) {
            appendSerial("[pocketdock] boot failed: ${e.message}")
            _state.update { it.copy(phase = VmPhase.ERROR, message = "Failed to start VM: ${e.message}") }
            if (desiredRunning) {
                scheduleCrashRestart(attempt + 1, -1)
            }
        }
    }

    private fun scheduleCrashRestart(nextAttempt: Int, exitCode: Int) {
        if (nextAttempt > MAX_RESTART_ATTEMPTS) {
            desiredRunning = false
            _state.update {
                it.copy(
                    phase = VmPhase.ERROR,
                    message = "VM crashed $MAX_RESTART_ATTEMPTS times (last exit $exitCode). Check serial logs.",
                    restartAttempts = nextAttempt - 1
                )
            }
            return
        }
        val backoffSec = backoffDelaySeconds(nextAttempt)
        _state.update {
            it.copy(
                phase = VmPhase.ERROR,
                message = "VM exited ($exitCode). Restarting in ${backoffSec}s ($nextAttempt/$MAX_RESTART_ATTEMPTS)...",
                restartAttempts = nextAttempt
            )
        }
        restartJob = scope.launch {
            delay(backoffSec * 1000L)
            if (desiredRunning) bootInternal(nextAttempt)
        }
    }

    private suspend fun stopInternal(keepDesired: Boolean) {
        healthJob?.cancel()
        _state.update { it.copy(phase = VmPhase.STOPPING, message = "Sending graceful ACPI shutdown...") }
        val proc = qemuProcess
        if (proc != null && proc.isAlive) {
            qmpClient.powerDown()
            repeat(20) {
                if (!proc.isAlive) return@repeat
                delay(500)
            }
            if (proc.isAlive) {
                appendSerial("[pocketdock] Graceful shutdown timed out; terminating QEMU.")
                proc.destroyForcibly()
            }
        }
        qemuProcess = null
        portForwardManager.clearActive()
        if (!keepDesired) {
            _state.update { it.copy(phase = VmPhase.STOPPED, message = "Stopped", containersUp = 0, uptimeSec = 0) }
        }
    }

    private fun startSerialReader(proc: Process) {
        logJob?.cancel()
        logJob = scope.launch {
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        appendSerial(line)
                    }
                }
            }
        }
    }

    private fun startHealthLoop() {
        healthJob?.cancel()
        healthJob = scope.launch {
            var rulesSynced = false
            while (isActive && qemuProcess?.isAlive == true) {
                val lanIp = NetworkHelper.getCurrentLanIp(context)
                val health = apiClient.health().getOrNull()
                if (health != null && health.status == "ok" && health.dockerReady) {
                    val stats = apiClient.stats().getOrNull()
                    _state.update {
                        it.copy(
                            phase = VmPhase.RUNNING,
                            message = "Docker Engine running",
                            dockerVersion = stats?.dockerVersion ?: it.dockerVersion,
                            uptimeSec = stats?.uptimeSec ?: health.uptimeSec,
                            cpuPercent = stats?.system?.cpuPercent ?: it.cpuPercent,
                            memUsedBytes = stats?.system?.memUsedBytes ?: it.memUsedBytes,
                            memTotalBytes = stats?.system?.memTotalBytes ?: it.memTotalBytes,
                            diskUsedBytes = stats?.system?.diskUsedBytes ?: it.diskUsedBytes,
                            diskTotalBytes = stats?.system?.diskTotalBytes ?: it.diskTotalBytes,
                            containersUp = stats?.containersUp ?: it.containersUp,
                            containersTotal = stats?.containersTotal ?: it.containersTotal,
                            guestKernel = stats?.system?.kernelVersion ?: it.guestKernel,
                            wifiIp = lanIp,
                            restartAttempts = 0
                        )
                    }
                    if (!rulesSynced) {
                        rulesSynced = true
                        val rules = preferencesStore.portRulesFlow.first()
                        val errs = portForwardManager.reconcile(rules)
                        errs.forEach { appendSerial("[pocketdock] portfwd warning: $it") }
                    }
                } else {
                    _state.update {
                        it.copy(
                            wifiIp = lanIp,
                            message = if (health?.status == "ok") "Waiting for dockerd..." else "Booting Alpine Linux guest..."
                        )
                    }
                }
                delay(4000)
            }
        }
    }

    private fun appendSerial(line: String) {
        val safeLine = line.replace(TOKEN_REDACT_RE, "pocketdock_token=***")
        synchronized(serialRing) {
            if (serialRing.size >= MAX_SERIAL_LINES) serialRing.removeFirst()
            serialRing.addLast(safeLine)
            _serialLogs.value = serialRing.toList()
        }
    }

    companion object {
        private const val MAX_SERIAL_LINES = 400
        private val TOKEN_REDACT_RE = Regex("pocketdock_token=[^\\s\"']+")
        const val MAX_RESTART_ATTEMPTS = 5

        fun backoffDelaySeconds(attempt: Int): Int = when {
            attempt <= 1 -> 2
            attempt == 2 -> 5
            attempt == 3 -> 15
            else -> 30
        }

        fun buildQemuCommand(paths: VmPaths, config: VmConfig, token: String): List<String> {
            return listOf(
                paths.qemuBinary.absolutePath,
                "-machine", "virt",
                "-cpu", "max",
                "-smp", config.vcpus.coerceIn(1, 4).toString(),
                "-m", config.ramMb.coerceIn(512, 8192).toString(),
                "-accel", "tcg,thread=multi",
                "-kernel", paths.kernel.absolutePath,
                "-initrd", paths.initramfs.absolutePath,
                "-append", "console=ttyAMA0 root=/dev/vda rw pocketdock_token=$token",
                "-drive", "file=${paths.userDisk.absolutePath},format=qcow2,if=virtio,cache=writeback,discard=unmap",
                "-netdev", "user,id=net0,hostfwd=tcp:127.0.0.1:${QmpClient.CONTROL_PORT}-:${QmpClient.CONTROL_PORT}",
                "-device", "virtio-net-pci,netdev=net0,romfile=",
                "-qmp", "unix:${paths.qmpSocket.absolutePath},server,nowait",
                "-display", "none",
                "-serial", "stdio"
            )
        }
    }
}
