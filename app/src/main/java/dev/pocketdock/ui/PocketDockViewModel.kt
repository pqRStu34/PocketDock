package dev.pocketdock.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketdock.PocketDockApp
import dev.pocketdock.data.model.BackupInfo
import dev.pocketdock.data.model.BindScope
import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.data.model.DeviceDiagnostics
import dev.pocketdock.data.model.ImageSummary
import dev.pocketdock.data.model.LogEntry
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.RuntimeProbeItem
import dev.pocketdock.data.model.StackSummary
import dev.pocketdock.data.model.TailscaleStatus
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.data.model.VmRuntimeState
import dev.pocketdock.data.model.VolumeSummary
import dev.pocketdock.data.model.WorkspaceEntry
import dev.pocketdock.data.model.WorkspaceJob
import dev.pocketdock.data.remote.RunContainerPayload
import dev.pocketdock.engine.BackupManager
import dev.pocketdock.engine.DeviceDiagnosticsProvider
import dev.pocketdock.engine.LocalTerminalSession
import dev.pocketdock.engine.TailscaleManager
import dev.pocketdock.service.DockerHostService
import dev.pocketdock.templates.ComposePortParser
import dev.pocketdock.ui.screens.TERMINAL_HOST
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OperationDialogState(
    val visible: Boolean = false,
    val title: String = "",
    val lines: List<String> = emptyList(),
    val running: Boolean = false
)

class PocketDockViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as PocketDockApp

    val vmState: StateFlow<VmRuntimeState> = app.vmManager.state
    val serialLogs: StateFlow<List<String>> = app.vmManager.serialLogs
    val vmConfig: StateFlow<VmConfig> = app.preferencesStore.vmConfigFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VmConfig())
    val portRules: StateFlow<List<PortForwardRule>> = app.preferencesStore.portRulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val backupInfo: StateFlow<BackupInfo> = app.preferencesStore.backupInfoFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BackupInfo())

    private val _containers = MutableStateFlow<List<ContainerSummary>>(emptyList())
    val containers: StateFlow<List<ContainerSummary>> = _containers.asStateFlow()

    private val _images = MutableStateFlow<List<ImageSummary>>(emptyList())
    val images: StateFlow<List<ImageSummary>> = _images.asStateFlow()

    private val _volumes = MutableStateFlow<List<VolumeSummary>>(emptyList())
    val volumes: StateFlow<List<VolumeSummary>> = _volumes.asStateFlow()

    private val _rawStacks = MutableStateFlow<List<StackSummary>>(emptyList())
    val stacks: StateFlow<List<StackSummary>> = combine(
        _rawStacks,
        app.preferencesStore.stackPrioritiesFlow
    ) { list, priorities ->
        list.map { it.copy(bootPriority = priorities[it.name] ?: 100) }
            .sortedWith(compareBy({ it.bootPriority }, { it.name }))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _diagnostics = MutableStateFlow(collectDiagnostics())
    val diagnostics: StateFlow<DeviceDiagnostics> = _diagnostics.asStateFlow()

    private val _runtimeProbes = MutableStateFlow<List<RuntimeProbeItem>>(emptyList())
    val runtimeProbes: StateFlow<List<RuntimeProbeItem>> = _runtimeProbes.asStateFlow()

    private val _runtimeProbing = MutableStateFlow(false)
    val runtimeProbing: StateFlow<Boolean> = _runtimeProbing.asStateFlow()

    private val _tailscaleStatus = MutableStateFlow(TailscaleStatus())
    val tailscaleStatus: StateFlow<TailscaleStatus> = _tailscaleStatus.asStateFlow()

    private val _tailscaleBusy = MutableStateFlow(false)
    val tailscaleBusy: StateFlow<Boolean> = _tailscaleBusy.asStateFlow()

    private val _operation = MutableStateFlow(OperationDialogState())
    val operation: StateFlow<OperationDialogState> = _operation.asStateFlow()

    private val _containerLogs = MutableStateFlow<List<LogEntry>>(emptyList())
    val containerLogs: StateFlow<List<LogEntry>> = _containerLogs.asStateFlow()
    private var logStreamJob: Job? = null

    private val _terminalTarget = MutableStateFlow(TERMINAL_HOST)
    val terminalTarget: StateFlow<String> = _terminalTarget.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private val _workspacePath = MutableStateFlow("")
    val workspacePath: StateFlow<String> = _workspacePath.asStateFlow()

    private val _workspaceEntries = MutableStateFlow<List<WorkspaceEntry>>(emptyList())
    val workspaceEntries: StateFlow<List<WorkspaceEntry>> = _workspaceEntries.asStateFlow()

    private val _workspaceJobs = MutableStateFlow<List<WorkspaceJob>>(emptyList())
    val workspaceJobs: StateFlow<List<WorkspaceJob>> = _workspaceJobs.asStateFlow()

    val terminalController: TerminalController = TerminalController(
        context = app,
        scope = viewModelScope,
        createLocalSession = ::createLocalTerminalSession,
        openWebSocket = ::openTerminalSocket,
        execHttpCommand = { containerId, command, cwd ->
            app.apiClient.execTerminalCommand(containerId, command, cwd)
        }
    )
    val terminalUiState: StateFlow<TerminalUiState> = terminalController.uiState

    private var probedOnceForRun = false

    init {
        viewModelScope.launch {
            vmState.collect { st ->
                val running = st.phase == VmPhase.RUNNING
                terminalController.onVmRunningChanged(running)
                if (running) {
                    refreshDockerData()
                    refreshWorkspace()
                    if (!probedOnceForRun) {
                        probedOnceForRun = true
                        ensureGuestDns()
                        refreshRuntimeObservability()
                        refreshTailscale()
                    }
                } else {
                    probedOnceForRun = false
                    _runtimeProbes.value = emptyList()
                    _tailscaleStatus.value = TailscaleStatus()
                }
            }
        }
    }

    override fun onCleared() {
        terminalController.closeAll()
        super.onCleared()
    }

    fun refreshDiagnostics() {
        app.vmManager.refreshDiagnosticsState()
        _diagnostics.value = collectDiagnostics()
    }

    private fun collectDiagnostics(): DeviceDiagnostics {
        return DeviceDiagnosticsProvider.collect(app, app.assetExtractor.resolvePaths())
    }

    fun startHost() = DockerHostService.start(app)
    fun stopHost() = DockerHostService.stop(app)
    fun restartHost() = DockerHostService.restart(app)

    fun refreshDockerData() {
        viewModelScope.launch {
            app.apiClient.listContainers(true).onSuccess { _containers.value = it }
            app.apiClient.listStacks().onSuccess { _rawStacks.value = it }
            app.apiClient.listImages().onSuccess { _images.value = it }
            app.apiClient.listVolumes().onSuccess { _volumes.value = it }
        }
    }

    fun containerAction(id: String, action: String) {
        viewModelScope.launch {
            app.apiClient.containerAction(id, action)
                .onSuccess {
                    _toastMessage.value = "Container $action succeeded"
                    refreshDockerData()
                }
                .onFailure { _toastMessage.value = "Failed: ${it.message}" }
        }
    }

    fun deleteContainer(id: String) {
        viewModelScope.launch {
            app.apiClient.deleteContainer(id, force = true)
                .onSuccess {
                    _toastMessage.value = "Container removed"
                    refreshDockerData()
                }
                .onFailure { _toastMessage.value = "Delete failed: ${it.message}" }
        }
    }

    fun pullAndRunContainer(name: String, image: String, hostPort: Int?, guestPort: Int?, envText: String) {
        if (image.isBlank()) {
            _toastMessage.value = "Image name is required"
            return
        }
        startOperation("Pull & Run $image") { append ->
            app.apiClient.pullImageStream(image).collect { line -> append(line) }
            val env = envText.lines().map { it.trim() }.filter { it.contains("=") }
            val ports = if (hostPort != null && guestPort != null && hostPort in 1024..65535 && guestPort in 1..65535) {
                mapOf("$guestPort/tcp" to hostPort)
            } else emptyMap()
            append("Creating container...")
            app.apiClient.runContainer(
                RunContainerPayload(name = name.trim(), image = image.trim(), env = env, ports = ports)
            ).onSuccess { id ->
                append("Started container ${id.take(12)}")
                if (hostPort != null && guestPort != null && hostPort in 1024..65535) {
                    addOrUpdatePortRule(
                        PortForwardRule(
                            id = "${name.ifBlank { id.take(8) }}-$hostPort",
                            owner = name.ifBlank { image.substringAfterLast("/").substringBefore(":") },
                            hostPort = hostPort,
                            guestPort = guestPort,
                            bindScope = BindScope.LOCALHOST,
                            enabled = true
                        )
                    )
                }
                refreshDockerData()
            }.onFailure { append("ERROR: ${it.message}") }
        }
    }

    fun startContainerLogs(containerId: String) {
        logStreamJob?.cancel()
        _containerLogs.value = emptyList()
        logStreamJob = viewModelScope.launch {
            runCatching {
                app.apiClient.streamContainerLogs(containerId, tail = 200).collect { entry ->
                    _containerLogs.update { cur ->
                        val next = cur + entry
                        if (next.size > 500) next.takeLast(500) else next
                    }
                }
            }.onFailure { e ->
                _containerLogs.update { it + LogEntry("stderr", "Stream ended: ${e.message}") }
            }
        }
    }

    fun stopContainerLogs() {
        logStreamJob?.cancel()
    }

    fun setTerminalTarget(target: String) {
        _terminalTarget.value = target
    }

    fun createLocalTerminalSession(onOutput: (String) -> Unit): LocalTerminalSession {
        return LocalTerminalSession(
            context = app,
            runtimeManager = app.runtimeManager,
            assetExtractor = app.assetExtractor,
            onStartHost = { startHost() },
            onStopHost = { stopHost() },
            onRestartHost = { restartHost() },
            onRuntimeChanged = { viewModelScope.launch { refreshDiagnostics() } },
            onOutput = onOutput
        )
    }

    fun openTerminalSocket(containerId: String?, listener: okhttp3.WebSocketListener) =
        app.apiClient.openTerminalWebSocket(containerId, listener)

    suspend fun execTerminalCommand(containerId: String?, command: String): Result<Pair<String, Int>> =
        app.apiClient.execTerminalCommand(containerId, command)

    suspend fun loadStackDetail(name: String): StackSummary? {
        return app.apiClient.getStack(name).getOrNull()
    }

    fun saveAndDeployStack(name: String, composeYaml: String, envContent: String, priority: Int = 100) {
        val cleanName = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-")
        if (cleanName.isBlank()) {
            _toastMessage.value = "Valid stack name required"
            return
        }
        startOperation("Deploy $cleanName") { append ->
            app.preferencesStore.saveStackPriority(cleanName, priority)
            append("Saving docker-compose.yml & .env...")
            app.apiClient.saveStack(cleanName, composeYaml, envContent)
                .onFailure {
                    append("ERROR: ${it.message}")
                    return@startOperation
                }
            // Auto-register detected ports as localhost forwards by default.
            val detectedRules = ComposePortParser.toPortForwardRules(cleanName, composeYaml, BindScope.LOCALHOST)
            if (detectedRules.isNotEmpty()) {
                val merged = (portRules.value.filterNot { it.owner == cleanName } + detectedRules)
                app.preferencesStore.savePortRules(merged)
                app.vmManager.syncPortRules(merged)
                append("Configured ${detectedRules.size} localhost port forward(s).")
            }
            append("Running docker compose up -d...")
            app.apiClient.streamStackAction(cleanName, "up").collect { line -> append(line) }
            refreshDockerData()
        }
    }

    fun stackAction(name: String, action: String) {
        startOperation("Stack $action · $name") { append ->
            app.apiClient.streamStackAction(name, action).collect { line -> append(line) }
            refreshDockerData()
        }
    }

    fun deleteStack(name: String) {
        viewModelScope.launch {
            app.apiClient.deleteStack(name)
                .onSuccess {
                    val remaining = portRules.value.filterNot { it.owner == name }
                    app.preferencesStore.savePortRules(remaining)
                    app.vmManager.syncPortRules(remaining)
                    _toastMessage.value = "Stack $name deleted"
                    refreshDockerData()
                }
                .onFailure { _toastMessage.value = "Delete failed: ${it.message}" }
        }
    }

    fun togglePortScope(rule: PortForwardRule, targetScope: BindScope) {
        viewModelScope.launch {
            val updated = portRules.value.map {
                if (it.id == rule.id) it.copy(bindScope = targetScope) else it
            }
            app.preferencesStore.savePortRules(updated)
            val errs = app.vmManager.syncPortRules(updated)
            _toastMessage.value = if (errs.isEmpty()) {
                "Port :${rule.hostPort} set to ${targetScope.name}"
            } else {
                errs.first()
            }
        }
    }

    fun addOrUpdatePortRule(rule: PortForwardRule) {
        viewModelScope.launch {
            val current = portRules.value.filterNot { it.id == rule.id || it.hostPort == rule.hostPort }
            val updated = current + rule
            app.preferencesStore.savePortRules(updated)
            app.vmManager.syncPortRules(updated)
        }
    }

    fun removePortRule(ruleId: String) {
        viewModelScope.launch {
            val target = portRules.value.firstOrNull { it.id == ruleId }
            val updated = portRules.value.filterNot { it.id == ruleId }
            app.preferencesStore.savePortRules(updated)
            val errs = app.vmManager.syncPortRules(updated)
            _toastMessage.value = if (errs.isEmpty()) {
                target?.let { "Removed port forward :${it.hostPort}" } ?: "Removed port forward"
            } else {
                errs.first()
            }
        }
    }

    fun saveVmConfig(config: VmConfig) {
        viewModelScope.launch {
            app.preferencesStore.saveVmConfig(config)
            _toastMessage.value = "Settings saved (CPU/RAM apply on next VM restart)"
        }
    }

    fun refreshWorkspace(path: String = _workspacePath.value) {
        viewModelScope.launch {
            app.apiClient.listWorkspace(path)
                .onSuccess { resp ->
                    _workspacePath.value = resp.path
                    _workspaceEntries.value = resp.entries
                }
            app.apiClient.listWorkspaceJobs()
                .onSuccess { _workspaceJobs.value = it }
        }
    }

    fun navigateWorkspace(path: String) {
        refreshWorkspace(path.trim('/'))
    }

    fun createWorkspaceFolder(name: String) {
        val clean = name.trim().trim('/')
        if (clean.isBlank()) {
            _toastMessage.value = "Folder name is required"
            return
        }
        val target = joinWorkspacePath(_workspacePath.value, clean)
        viewModelScope.launch {
            app.apiClient.mkdirWorkspace(target)
                .onSuccess {
                    _toastMessage.value = "Created folder $clean"
                    refreshWorkspace()
                }
                .onFailure { _toastMessage.value = "Create folder failed: ${it.message}" }
        }
    }

    suspend fun readWorkspaceFile(path: String): Result<String> =
        app.apiClient.readWorkspaceFile(path)

    fun saveWorkspaceFile(path: String, content: String, runAfter: Boolean = false) {
        val clean = path.trim().trim('/')
        if (clean.isBlank()) {
            _toastMessage.value = "File path is required"
            return
        }
        viewModelScope.launch {
            app.apiClient.saveWorkspaceFile(clean, content)
                .onSuccess {
                    _toastMessage.value = "Saved $clean"
                    refreshWorkspace()
                    if (runAfter) {
                        runWorkspaceFile(clean)
                    }
                }
                .onFailure { _toastMessage.value = "Save failed: ${it.message}" }
        }
    }

    fun deleteWorkspaceEntry(path: String) {
        viewModelScope.launch {
            app.apiClient.deleteWorkspaceEntry(path)
                .onSuccess {
                    _toastMessage.value = "Deleted ${path.substringAfterLast('/')}"
                    refreshWorkspace()
                }
                .onFailure { _toastMessage.value = "Delete failed: ${it.message}" }
        }
    }

    fun runWorkspaceFile(path: String) {
        startOperation("Run · ${path.substringAfterLast('/')}") { append ->
            app.apiClient.streamRunWorkspaceFile(path).collect { line -> append(line) }
            refreshWorkspace()
        }
    }

    fun installRuntime(runtime: String) {
        startOperation("Install $runtime") { append ->
            append("Installing $runtime runtime via apk...")
            app.apiClient.streamInstallRuntime(runtime).collect { line -> append(line) }
        }
    }

    fun startWorkspaceJob(path: String) {
        viewModelScope.launch {
            app.apiClient.startWorkspaceJob(path)
                .onSuccess { job ->
                    _toastMessage.value = "Started background job ${job.id.take(8)}"
                    refreshWorkspace()
                }
                .onFailure { _toastMessage.value = "Start job failed: ${it.message}" }
        }
    }

    fun stopWorkspaceJob(id: String) {
        viewModelScope.launch {
            app.apiClient.stopWorkspaceJob(id)
                .onSuccess {
                    _toastMessage.value = "Stopped job ${id.take(8)}"
                    refreshWorkspace()
                }
                .onFailure { _toastMessage.value = "Stop failed: ${it.message}" }
        }
    }

    suspend fun getWorkspaceJobLogs(id: String, tail: Int = 200): Result<Pair<String, Boolean>> =
        app.apiClient.getWorkspaceJobLogs(id, tail)

    fun refreshRuntimeObservability() {
        if (vmState.value.phase != VmPhase.RUNNING) {
            _runtimeProbes.value = emptyList()
            return
        }
        viewModelScope.launch {
            _runtimeProbing.value = true
            val script = """
                check() {
                    id="${'$'}1"; name="${'$'}2"; bin="${'$'}3"; cmd="${'$'}4"
                    if command -v "${'$'}bin" >/dev/null 2>&1; then
                        ver=$(sh -c "${'$'}cmd" 2>&1 | head -n1 | tr -d '\r')
                        printf '%s\t%s\t1\t%s\n' "${'$'}id" "${'$'}name" "${'$'}ver"
                    else
                        printf '%s\t%s\t0\t\n' "${'$'}id" "${'$'}name"
                    fi
                }
                check python "Python 3" python3 "python3 --version"
                if command -v python3 >/dev/null 2>&1 && python3 -m pip --version >/dev/null 2>&1; then
                    pver=$(python3 -m pip --version 2>&1 | head -n1 | awk '{print ${'$'}2}' | tr -d '\r')
                    printf 'pip\tpip\t1\t%s\n' "${'$'}pver"
                else
                    printf 'pip\tpip\t0\t\n'
                fi
                check node "Node.js" node "node --version"
                check npm "npm" npm "npm --version"
                check go "Go" go "go version"
                check docker "Docker" docker "docker --version"
                check git "git" git "git --version"
                check curl "curl" curl "curl --version"
            """.trimIndent()
            app.apiClient.execTerminalCommand(null, script)
                .onSuccess { (out, _) ->
                    val parsed = out.lines()
                        .mapNotNull { line ->
                            val parts = line.split("\t")
                            if (parts.size < 3) null
                            else {
                                val id = parts[0].trim()
                                val name = parts[1].trim()
                                val ok = parts[2].trim() == "1"
                                val rawVer = parts.getOrNull(3).orEmpty().trim()
                                if (id.isBlank() || name.isBlank()) null
                                else RuntimeProbeItem(id = id, name = name, available = ok, version = shortVersion(rawVer))
                            }
                        }
                    _runtimeProbes.value = parsed
                }
            _runtimeProbing.value = false
        }
    }

    private fun shortVersion(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .removePrefix("Python ")
            .removePrefix("go version go")
            .removePrefix("Docker version ")
            .removePrefix("git version ")
            .removePrefix("curl ")
            .substringBefore(" ")
            .substringBefore(",")
            .trim()
            .take(24)
    }

    fun importWorkspaceBatch(
        folders: List<String>,
        files: List<Pair<String, String>>,
        skipped: List<String> = emptyList()
    ) {
        if (folders.isEmpty() && files.isEmpty()) {
            if (skipped.isNotEmpty()) {
                _toastMessage.value = "Skipped ${skipped.size} binary/unreadable file(s)"
            }
            return
        }
        startOperation("Import ${files.size} file(s)") { append ->
            val createdDirs = mutableSetOf<String>()
            for (dir in folders.distinct().sorted()) {
                val clean = dir.trim('/')
                if (clean.isNotBlank() && createdDirs.add(clean)) {
                    app.apiClient.mkdirWorkspace(clean)
                        .onSuccess { append("DIR: $clean") }
                        .onFailure { append("WARN dir $clean: ${it.message}") }
                }
            }
            var ok = 0
            files.forEachIndexed { idx, (relPath, content) ->
                val clean = relPath.trim('/')
                val parent = clean.substringBeforeLast('/', missingDelimiterValue = "")
                if (parent.isNotBlank() && createdDirs.add(parent)) {
                    app.apiClient.mkdirWorkspace(parent)
                }
                app.apiClient.saveWorkspaceFile(clean, content)
                    .onSuccess {
                        ok++
                        append("[${idx + 1}/${files.size}] $clean")
                    }
                    .onFailure { err ->
                        append("ERROR [${idx + 1}/${files.size}] $clean: ${err.message}")
                    }
            }
            skipped.forEach { msg -> append("SKIP: $msg") }
            append("Imported $ok / ${files.size} file(s).")
            refreshWorkspace()
        }
    }

    fun backupToDriveUri(destUri: android.net.Uri, includeWorkspace: Boolean) {
        val vmRunning = vmState.value.phase == VmPhase.RUNNING
        val name = BackupManager.resolveDisplayName(app, destUri)
        startOperation("Backup → Drive") { append ->
            append("Target: $name")
            BackupManager.exportBackup(
                context = app,
                destUri = destUri,
                vmConfig = vmConfig.value,
                portRules = portRules.value,
                apiClient = app.apiClient,
                includeWorkspace = includeWorkspace,
                vmRunning = vmRunning,
                onLog = append
            ).onSuccess {
                app.preferencesStore.saveBackupInfo(System.currentTimeMillis(), name)
            }.onFailure { err ->
                append("ERROR: ${err.message}")
            }
        }
    }

    fun restoreFromDriveUri(srcUri: android.net.Uri) {
        val vmRunning = vmState.value.phase == VmPhase.RUNNING
        val name = BackupManager.resolveDisplayName(app, srcUri)
        startOperation("Restore ← Drive") { append ->
            append("Source: $name")
            BackupManager.importBackup(
                context = app,
                srcUri = srcUri,
                apiClient = app.apiClient,
                vmRunning = vmRunning,
                onLog = append
            ).onSuccess { payload ->
                payload.vmConfig?.let { app.preferencesStore.saveVmConfig(it) }
                payload.portRules?.let {
                    app.preferencesStore.savePortRules(it)
                    if (vmRunning) app.vmManager.syncPortRules(it)
                }
                if (payload.terminalReloaded) {
                    terminalController.reloadFromDisk()
                }
                if (payload.stacksRestored > 0) {
                    refreshDockerData()
                }
                if (payload.workspaceFilesRestored > 0) {
                    refreshWorkspace()
                }
            }.onFailure { err ->
                append("ERROR: ${err.message}")
            }
        }
    }

    private fun ensureGuestDns() {
        viewModelScope.launch {
            app.apiClient.execTerminalCommand(null, TailscaleManager.ensureDnsScript())
        }
    }

    fun refreshTailscale() {
        if (vmState.value.phase != VmPhase.RUNNING) {
            _tailscaleStatus.value = TailscaleStatus()
            return
        }
        viewModelScope.launch {
            _tailscaleBusy.value = true
            TailscaleManager.probeStatus(app.apiClient)
                .onSuccess { _tailscaleStatus.value = it }
                .onFailure { err ->
                    _tailscaleStatus.update {
                        it.copy(checked = true, message = "Check failed: ${err.message}")
                    }
                }
            _tailscaleBusy.value = false
        }
    }

    fun installTailscale() {
        runTailscaleOperation("Install Tailscale", TailscaleManager.installScript())
    }

    fun startTailscaleDaemon() {
        runTailscaleOperation("Start Tailscale Daemon", TailscaleManager.startDaemonScript())
    }

    fun stopTailscaleDaemon() {
        runTailscaleOperation("Stop Tailscale Daemon", TailscaleManager.stopDaemonScript())
    }

    fun loginTailscale(authKey: String) {
        val label = if (authKey.isNotBlank()) "Connect Tailscale (Auth Key)" else "Tailscale Login"
        runTailscaleOperation(label, TailscaleManager.loginScript(authKey)) { output ->
            val url = TailscaleManager.extractAuthUrl(output)
            if (url.isNotBlank()) {
                _tailscaleStatus.update {
                    it.copy(daemonRunning = true, backendState = "NeedsLogin", authUrl = url, message = "Open login link to authorize")
                }
            }
        }
    }

    fun enableTailscaleFunnel(port: Int) {
        runTailscaleOperation("Enable HTTPS Funnel (:$port)", TailscaleManager.enableFunnelScript(port))
    }

    fun disableTailscaleFunnel() {
        runTailscaleOperation("Disable HTTPS Funnel", TailscaleManager.disableFunnelScript())
    }

    fun logoutTailscale() {
        runTailscaleOperation("Log Out Tailscale", TailscaleManager.logoutScript())
    }

    private fun runTailscaleOperation(
        title: String,
        script: String,
        onOutput: ((String) -> Unit)? = null
    ) {
        if (vmState.value.phase != VmPhase.RUNNING) {
            _toastMessage.value = "Start the VM host first"
            return
        }
        startOperation(title) { append ->
            _tailscaleBusy.value = true
            try {
                val res = app.apiClient.execTerminalCommand(null, script)
                res.onSuccess { (out, code) ->
                    out.lines().filter { it.isNotBlank() }.forEach { line -> append(line) }
                    onOutput?.invoke(out)
                    if (code != 0) {
                        append("ERROR: exit code $code")
                    }
                }.onFailure { err ->
                    append("ERROR: ${err.message}")
                }
                TailscaleManager.probeStatus(app.apiClient).onSuccess { st ->
                    val preservedAuth = if (st.isConnected) "" else st.authUrl.ifBlank { _tailscaleStatus.value.authUrl }
                    _tailscaleStatus.value = st.copy(authUrl = preservedAuth)
                }
            } finally {
                _tailscaleBusy.value = false
            }
        }
    }

    private fun joinWorkspacePath(base: String, child: String): String {
        val b = base.trim('/')
        val c = child.trim('/')
        return if (b.isBlank()) c else "$b/$c"
    }

    fun clearSerialLogs() = app.vmManager.clearSerialLogs()

    fun clearToast() {
        _toastMessage.value = null
    }

    fun dismissOperationDialog() {
        if (!_operation.value.running) {
            _operation.update { it.copy(visible = false) }
        }
    }

    private fun startOperation(title: String, block: suspend (append: (String) -> Unit) -> Unit) {
        _operation.value = OperationDialogState(visible = true, title = title, lines = emptyList(), running = true)
        viewModelScope.launch {
            try {
                block { line ->
                    _operation.update { st ->
                        val next = st.lines + line
                        st.copy(lines = if (next.size > 400) next.takeLast(400) else next)
                    }
                }
            } catch (e: Exception) {
                _operation.update { st -> st.copy(lines = st.lines + "ERROR: ${e.message}") }
            } finally {
                _operation.update { it.copy(running = false) }
            }
        }
    }
}
