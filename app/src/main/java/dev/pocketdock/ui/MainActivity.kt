package dev.pocketdock.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.ui.components.OperationLogDialog
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.screens.ContainersScreen
import dev.pocketdock.ui.screens.DashboardScreen
import dev.pocketdock.ui.screens.SettingsScreen
import dev.pocketdock.ui.screens.StacksScreen
import dev.pocketdock.ui.screens.TerminalScreen
import dev.pocketdock.ui.screens.WorkspaceScreen
import dev.pocketdock.ui.theme.PocketDockTheme
import kotlinx.coroutines.launch

private enum class Dest(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Default.Home),
    CONTAINERS("Containers", Icons.Default.ViewInAr),
    STACKS("Stacks", Icons.Default.Layers),
    FILES("Files", Icons.Default.Folder),
    TERMINAL("Terminal", Icons.Default.Terminal)
}

class MainActivity : ComponentActivity() {
    private val viewModel: PocketDockViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (intent?.getBooleanExtra("auto_start", false) == true) {
            viewModel.startHost()
        }
        setContent {
            PocketDockRoot(viewModel)
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshDiagnostics()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PocketDockRoot(vm: PocketDockViewModel) {
    val vmState by vm.vmState.collectAsStateWithLifecycle()
    val config by vm.vmConfig.collectAsStateWithLifecycle()
    val diagnostics by vm.diagnostics.collectAsStateWithLifecycle()
    val containers by vm.containers.collectAsStateWithLifecycle()
    val stacks by vm.stacks.collectAsStateWithLifecycle()
    val portRules by vm.portRules.collectAsStateWithLifecycle()
    val backupInfo by vm.backupInfo.collectAsStateWithLifecycle()
    val runtimeProbes by vm.runtimeProbes.collectAsStateWithLifecycle()
    val runtimeProbing by vm.runtimeProbing.collectAsStateWithLifecycle()
    val tailscaleStatus by vm.tailscaleStatus.collectAsStateWithLifecycle()
    val tailscaleBusy by vm.tailscaleBusy.collectAsStateWithLifecycle()
    val activeLogs by vm.containerLogs.collectAsStateWithLifecycle()
    val serialLogs by vm.serialLogs.collectAsStateWithLifecycle()
    val operation by vm.operation.collectAsStateWithLifecycle()
    val terminalTarget by vm.terminalTarget.collectAsStateWithLifecycle()
    val terminalUiState by vm.terminalUiState.collectAsStateWithLifecycle()
    val workspacePath by vm.workspacePath.collectAsStateWithLifecycle()
    val workspaceEntries by vm.workspaceEntries.collectAsStateWithLifecycle()
    val workspaceJobs by vm.workspaceJobs.collectAsStateWithLifecycle()
    val toast by vm.toastMessage.collectAsStateWithLifecycle()

    var currentDest by remember { mutableStateOf(Dest.HOME) }
    var showSettings by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()
    val imeVisible = WindowInsets.isImeVisible

    LaunchedEffect(toast) {
        if (!toast.isNullOrBlank()) {
            snackbarHostState.showSnackbar(toast!!)
            vm.clearToast()
        }
    }

    PocketDockTheme(
        darkTheme = true,
        dynamicColor = config.dynamicColor,
        amoledDark = config.amoledDark,
        palette = config.palette
    ) {
        Scaffold(
            topBar = {
                androidx.compose.foundation.layout.Column {
                    TopAppBar(
                        expandedHeight = 48.dp,
                        navigationIcon = {
                            if (showSettings) {
                                IconButton(onClick = { showSettings = false }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                                }
                            }
                        },
                        title = {
                            Text(
                                text = if (showSettings) "Settings" else "PocketDock · ${currentDest.label}",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        actions = {
                            if (!showSettings) {
                                IconButton(onClick = { showSettings = true }) {
                                    Icon(Icons.Default.Settings, contentDescription = "Settings")
                                }
                            }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            },
            bottomBar = {
                if (!showSettings && !(imeVisible && currentDest == Dest.TERMINAL)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .navigationBarsPadding()
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(60.dp)
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Dest.entries.forEach { dest ->
                                val selected = currentDest == dest
                                val tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(SharpBadgeShape)
                                        .background(
                                            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent
                                        )
                                        .clickable { currentDest = dest }
                                        .padding(vertical = 6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        dest.icon,
                                        contentDescription = dest.label,
                                        tint = tint,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = dest.label,
                                        color = tint,
                                        fontSize = 10.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) }
        ) { padding ->
            Box(
                modifier = Modifier
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding()
            ) {
                val vmRunning = vmState.phase == VmPhase.RUNNING
                if (showSettings) {
                    SettingsScreen(
                        config = config,
                        deviceRamMb = diagnostics.totalRamMb,
                        serialLogs = serialLogs,
                        backupInfo = backupInfo,
                        portRules = portRules,
                        tailscaleStatus = tailscaleStatus,
                        tailscaleBusy = tailscaleBusy,
                        vmRunning = vmRunning,
                        onRefreshTailscale = vm::refreshTailscale,
                        onInstallTailscale = vm::installTailscale,
                        onStartTailscaleDaemon = vm::startTailscaleDaemon,
                        onStopTailscaleDaemon = vm::stopTailscaleDaemon,
                        onLoginTailscale = vm::loginTailscale,
                        onEnableTailscaleFunnel = vm::enableTailscaleFunnel,
                        onDisableTailscaleFunnel = vm::disableTailscaleFunnel,
                        onLogoutTailscale = vm::logoutTailscale,
                        onBackupToDrive = vm::backupToDriveUri,
                        onRestoreFromDrive = vm::restoreFromDriveUri,
                        onSaveConfig = vm::saveVmConfig,
                        onClearSerialLogs = vm::clearSerialLogs,
                        onShowMessage = { msg -> uiScope.launch { snackbarHostState.showSnackbar(msg) } }
                    )
                } else {
                    when (currentDest) {
                        Dest.HOME -> DashboardScreen(
                            vmState = vmState,
                            diagnostics = diagnostics,
                            portRules = portRules,
                            runtimeProbes = runtimeProbes,
                            runtimeProbing = runtimeProbing,
                            tailscaleStatus = tailscaleStatus,
                            onRefreshRuntimes = vm::refreshRuntimeObservability,
                            onStartHost = vm::startHost,
                            onStopHost = vm::stopHost,
                            onRestartHost = vm::restartHost,
                            onRefreshDiagnostics = vm::refreshDiagnostics,
                            onOpenContainers = { currentDest = Dest.CONTAINERS },
                            onOpenTerminal = {
                                vm.setTerminalTarget(dev.pocketdock.ui.screens.TERMINAL_HOST)
                                currentDest = Dest.TERMINAL
                            },
                            onShowMessage = { msg ->
                                uiScope.launch { snackbarHostState.showSnackbar(msg) }
                            }
                        )
                        Dest.CONTAINERS -> ContainersScreen(
                            vmRunning = vmRunning,
                            containers = containers,
                            portRules = portRules,
                            lanIp = vmState.wifiIp,
                            activeLogs = activeLogs,
                            onRefresh = vm::refreshDockerData,
                            onAction = vm::containerAction,
                            onDelete = vm::deleteContainer,
                            onPullAndRun = vm::pullAndRunContainer,
                            onOpenLogs = vm::startContainerLogs,
                            onCloseLogs = vm::stopContainerLogs,
                            onOpenTerminal = { id ->
                                vm.setTerminalTarget(id)
                                currentDest = Dest.TERMINAL
                            },
                            onTogglePortScope = vm::togglePortScope,
                            onRemovePortRule = vm::removePortRule
                        )
                        Dest.STACKS -> StacksScreen(
                            vmRunning = vmRunning,
                            stacks = stacks,
                            onLoadDetail = vm::loadStackDetail,
                            onSaveAndDeploy = vm::saveAndDeployStack,
                            onAction = vm::stackAction,
                            onDelete = vm::deleteStack
                        )
                        Dest.FILES -> WorkspaceScreen(
                            vmRunning = vmRunning,
                            currentPath = workspacePath,
                            entries = workspaceEntries,
                            jobs = workspaceJobs,
                            onRefresh = { vm.refreshWorkspace() },
                            onNavigate = vm::navigateWorkspace,
                            onCreateFolder = vm::createWorkspaceFolder,
                            onReadFile = vm::readWorkspaceFile,
                            onSaveFile = vm::saveWorkspaceFile,
                            onImportBatch = vm::importWorkspaceBatch,
                            onDeleteEntry = vm::deleteWorkspaceEntry,
                            onRunFile = vm::runWorkspaceFile,
                            onInstallRuntime = vm::installRuntime,
                            onStartJob = vm::startWorkspaceJob,
                            onStopJob = vm::stopWorkspaceJob,
                            onLoadJobLogs = vm::getWorkspaceJobLogs,
                            onShowMessage = { msg -> uiScope.launch { snackbarHostState.showSnackbar(msg) } }
                        )
                        Dest.TERMINAL -> TerminalScreen(
                            vmRunning = vmRunning,
                            containers = containers,
                            selectedTarget = terminalTarget,
                            uiState = terminalUiState,
                            onSelectTarget = vm::setTerminalTarget,
                            onEnsureConnected = vm.terminalController::ensureConnected,
                            onReconnect = vm.terminalController::reconnect,
                            onDraftChange = vm.terminalController::setDraftInput,
                            onSetStdinMode = vm.terminalController::setSendToStdinMode,
                            onRunOrSend = vm.terminalController::runOrSend,
                            onSendControl = vm.terminalController::sendControl,
                            onToggleCollapsed = vm.terminalController::toggleCellCollapsed,
                            onDeleteCell = vm.terminalController::deleteCell,
                            onClearCells = vm.terminalController::clearCells,
                            onShowMessage = { msg -> uiScope.launch { snackbarHostState.showSnackbar(msg) } }
                        )
                    }
                }
            }
        }

        if (operation.visible) {
            OperationLogDialog(
                title = operation.title,
                lines = operation.lines,
                running = operation.running,
                onDismiss = vm::dismissOperationDialog
            )
        }
    }
}
