package dev.pocketdock.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketdock.PocketDockApp
import dev.pocketdock.data.model.BindScope
import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.data.model.DeviceDiagnostics
import dev.pocketdock.data.model.ImageSummary
import dev.pocketdock.data.model.LogEntry
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.StackSummary
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.data.model.VmRuntimeState
import dev.pocketdock.data.model.VolumeSummary
import dev.pocketdock.data.model.WorkspaceEntry
import dev.pocketdock.data.model.WorkspaceJob
import dev.pocketdock.data.remote.RunContainerPayload
import dev.pocketdock.engine.DeviceDiagnosticsProvider
import dev.pocketdock.engine.LocalTerminalSession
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
        execHttpCommand = ::execTerminalCommand
    )
    val terminalUiState: StateFlow<TerminalUiState> = terminalController.uiState

    init {
        viewModelScope.launch {
            vmState.collect { st ->
                val running = st.phase == VmPhase.RUNNING
                terminalController.onVmRunningChanged(running)
                if (running) {
                    refreshDockerData()
                    refreshWorkspace()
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
            val updated = portRules.value.filterNot { it.id == ruleId }
            app.preferencesStore.savePortRules(updated)
            app.vmManager.syncPortRules(updated)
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
