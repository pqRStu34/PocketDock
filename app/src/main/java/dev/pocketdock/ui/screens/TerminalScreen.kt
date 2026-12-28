package dev.pocketdock.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.ui.CellStatus
import dev.pocketdock.ui.TerminalCell
import dev.pocketdock.ui.TerminalUiState
import dev.pocketdock.ui.components.GitBashAnsi
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.components.SharpCardShape
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.RunningGreen
import dev.pocketdock.ui.theme.StartingAmber
import dev.pocketdock.ui.theme.TermBg
import dev.pocketdock.ui.theme.TermMuted
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val TERMINAL_HOST = "host"
const val TERMINAL_VM = "vm"

private const val DEFAULT_VISIBLE_LINES = 250

@Composable
fun TerminalScreen(
    vmRunning: Boolean,
    containers: List<ContainerSummary>,
    selectedTarget: String,
    uiState: TerminalUiState,
    onSelectTarget: (String) -> Unit,
    onEnsureConnected: (target: String, vmRunning: Boolean) -> Unit,
    onReconnect: (target: String, vmRunning: Boolean) -> Unit,
    onDraftChange: (target: String, text: String) -> Unit,
    onSetStdinMode: (target: String, stdinMode: Boolean) -> Unit,
    onRunOrSend: (target: String, text: String, vmRunning: Boolean, forceNewCell: Boolean) -> Unit,
    onSendControl: (target: String, seq: String) -> Unit,
    onToggleCollapsed: (target: String, cellId: Long) -> Unit,
    onDeleteCell: (target: String, cellId: Long) -> Unit,
    onClearCells: (target: String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()

    val runningContainers = remember(containers) { containers.filter { it.isRunning } }
    val isHostMode = selectedTarget == TERMINAL_HOST
    val targetState = uiState.forTarget(selectedTarget)
    val cells = targetState.cells
    val input = targetState.draftInput
    val history = uiState.commandHistory
    val canSend = targetState.canSend(vmRunning, isHostMode)
    val isStdinActive = targetState.hasRunningCell && targetState.sendToStdinMode && targetState.connected

    var historyIdx by remember(selectedTarget) { mutableIntStateOf(-1) }

    // Connect idempotently without clearing existing cells or disconnecting on tab switches.
    LaunchedEffect(selectedTarget, vmRunning) {
        onEnsureConnected(selectedTarget, vmRunning)
    }

    val lastCell = cells.lastOrNull()
    val lastCellKey = lastCell?.let { "${it.id}:${it.lines.size}:${it.pendingLine.length}" } ?: "empty"
    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 2
            }
        }
    }

    // Auto-scroll when a new cell is added, or when streaming logs while user is near the bottom.
    LaunchedEffect(cells.size) {
        if (cells.isNotEmpty()) {
            listState.animateScrollToItem(cells.lastIndex)
        }
    }
    LaunchedEffect(lastCellKey) {
        if (cells.isNotEmpty() && isNearBottom) {
            listState.scrollToItem(cells.lastIndex)
        }
    }

    fun submitInput(forceNewCell: Boolean = false) {
        if (input.isBlank() && !isStdinActive) return
        historyIdx = -1
        onRunOrSend(selectedTarget, input, vmRunning, forceNewCell)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Top target & session controls bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                SharpTabChip("Host", selectedTarget == TERMINAL_HOST) { onSelectTarget(TERMINAL_HOST) }
                SharpTabChip("VM", selectedTarget == TERMINAL_VM, enabled = vmRunning || uiState.forTarget(TERMINAL_VM).cells.isNotEmpty()) {
                    onSelectTarget(TERMINAL_VM)
                }
                runningContainers.forEach { c ->
                    SharpTabChip(c.displayName, selectedTarget == c.Id) { onSelectTarget(c.Id) }
                }
            }
            StatusPill(
                label = when {
                    targetState.connected && isHostMode -> "HOST"
                    targetState.connected -> "LIVE"
                    targetState.httpFallback && vmRunning -> "HTTP"
                    else -> "OFF"
                },
                color = if (canSend) RunningGreen else ErrorRed
            )
            IconButton(
                onClick = {
                    val text = cells.joinToString("\n\n") { c ->
                        val header = if (c.isSystemNotice) "== ${c.command} ==" else "[${c.index}] $ ${c.command}"
                        val body = c.copyableOutput()
                        if (body.isNotEmpty()) "$header\n$body" else header
                    }
                    if (text.isNotEmpty()) {
                        clipboard.setText(AnnotatedString(text))
                        onShowMessage("Copied ${cells.size} block(s)")
                    }
                },
                enabled = cells.isNotEmpty(),
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy all blocks", modifier = Modifier.size(16.dp))
            }
            IconButton(
                onClick = {
                    onClearCells(selectedTarget)
                    onShowMessage("Cleared terminal history")
                },
                enabled = cells.isNotEmpty(),
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "Clear blocks", modifier = Modifier.size(17.dp))
            }
            IconButton(
                onClick = { onReconnect(selectedTarget, vmRunning) },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Reconnect session", modifier = Modifier.size(17.dp))
            }
        }

        // Live current working directory (cwd) strip
        val activeCwd = targetState.currentCwd.ifBlank { if (isHostMode) "~" else "/" }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SharpBadgeShape)
                .background(TermBg)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                .clickable {
                    clipboard.setText(AnnotatedString(activeCwd))
                    onShowMessage("Copied path: $activeCwd")
                }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                Icons.Default.FolderOpen,
                contentDescription = "Current path",
                tint = GitBashAnsi.NeonSky,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = "cwd",
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                color = TermMuted
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = GitBashAnsi.highlightSymbols(activeCwd, GitBashAnsi.White),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
            if (targetState.httpFallback && vmRunning && !isHostMode) {
                Text(
                    text = "HTTP",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = StartingAmber
                )
            }
        }

        // Colab-style notebook cell stream
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (cells.isEmpty()) {
                EmptyTerminalHint(isHostMode = isHostMode, vmRunning = vmRunning)
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 8.dp)
                ) {
                    items(cells, key = { it.id }) { cell ->
                        TerminalCellCard(
                            cell = cell,
                            onCopy = {
                                val text = if (cell.isSystemNotice) {
                                    cell.copyableOutput()
                                } else {
                                    val body = cell.copyableOutput()
                                    if (body.isNotEmpty()) "$ ${cell.command}\n$body" else cell.command
                                }
                                if (text.isNotEmpty()) {
                                    clipboard.setText(AnnotatedString(text))
                                    onShowMessage(
                                        if (cell.isSystemNotice) "Copied notice"
                                        else "Copied block [${cell.index}]"
                                    )
                                }
                            },
                            onRerun = {
                                historyIdx = -1
                                onRunOrSend(selectedTarget, cell.command, vmRunning, true)
                            },
                            onStop = { onSendControl(selectedTarget, "\u0003") },
                            onToggleCollapsed = { onToggleCollapsed(selectedTarget, cell.id) },
                            onDelete = { onDeleteCell(selectedTarget, cell.id) },
                            canRerun = canSend && !cell.isSystemNotice
                        )
                    }
                }
            }

            // Jump-to-latest chip when user scrolled up to read earlier logs
            if (cells.size > 1 && !isNearBottom) {
                Surface(
                    onClick = {
                        uiScope.launch { listState.animateScrollToItem(cells.lastIndex) }
                    },
                    shape = SharpBadgeShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f), SharpBadgeShape)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            Icons.Default.KeyboardArrowDown,
                            contentDescription = "Jump to latest",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Latest",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Quick actions & extra keys strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val quick = if (isHostMode) {
                listOf("status" to "pocketdock status", "help" to "pocketdock help", "ls" to "ls -la")
            } else {
                listOf(
                    "workspace" to "cd /var/lib/pocketdock/workspace",
                    "ls" to "ls -la",
                    "docker ps" to "docker ps"
                )
            }
            quick.forEach { (label, cmd) ->
                KeyCap(label, enabled = canSend) {
                    onRunOrSend(selectedTarget, cmd, vmRunning, true)
                }
            }
            KeyCap("Paste", enabled = canSend) {
                val pasted = clipboard.getText()?.text
                if (!pasted.isNullOrEmpty()) {
                    onDraftChange(selectedTarget, if (input.isEmpty()) pasted else "$input$pasted")
                } else {
                    onShowMessage("Clipboard is empty")
                }
            }
            KeyCap("↑", enabled = history.isNotEmpty()) {
                val next = if (historyIdx < 0) history.lastIndex else (historyIdx - 1).coerceAtLeast(0)
                historyIdx = next
                onDraftChange(selectedTarget, history[next])
            }
            KeyCap("↓", enabled = history.isNotEmpty()) {
                if (historyIdx >= 0 && historyIdx < history.lastIndex) {
                    historyIdx++
                    onDraftChange(selectedTarget, history[historyIdx])
                } else {
                    historyIdx = -1
                    onDraftChange(selectedTarget, "")
                }
            }
            KeyCap("Ctrl+C", enabled = targetState.connected) { onSendControl(selectedTarget, "\u0003") }
            KeyCap("Tab", enabled = targetState.connected) { onSendControl(selectedTarget, "\t") }
            KeyCap("/", enabled = canSend) { onDraftChange(selectedTarget, "$input/") }
            KeyCap("|", enabled = canSend) { onDraftChange(selectedTarget, "$input|") }
        }

        // Mode switch bar when a cell is actively running on a live shell
        if (targetState.hasRunningCell && targetState.connected) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SharpTabChip(
                    label = "Send to stdin",
                    selected = targetState.sendToStdinMode,
                    onClick = { onSetStdinMode(selectedTarget, true) }
                )
                SharpTabChip(
                    label = "New cell",
                    selected = !targetState.sendToStdinMode,
                    onClick = { onSetStdinMode(selectedTarget, false) }
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (isStdinActive) "Forwards to running process" else "Starts a new block",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Multi-line expanding command input bar (always visible above keyboard via imePadding)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { onDraftChange(selectedTarget, it) },
                placeholder = {
                    Text(
                        when {
                            isStdinActive -> "Type input for running process (OTP, phone, answer)..."
                            isHostMode -> "Multi-line command  |  pocketdock help"
                            else -> "Enter or paste multi-line command..."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface
                ),
                singleLine = false,
                minLines = 1,
                maxLines = 6,
                enabled = canSend,
                shape = SharpBadgeShape,
                trailingIcon = if (input.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { onDraftChange(selectedTarget, "") },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Clear input",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else null,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Default
                ),
                visualTransformation = remember { GitBashAnsi.symbolVisualTransformation() },
                modifier = Modifier.weight(1f)
            )

            if (targetState.hasRunningCell && targetState.connected) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(SharpBadgeShape)
                        .background(ErrorRed.copy(alpha = 0.16f))
                        .border(1.dp, ErrorRed.copy(alpha = 0.6f), SharpBadgeShape)
                        .clickable { onSendControl(selectedTarget, "\u0003") }
                ) {
                    Icon(
                        Icons.Default.Stop,
                        contentDescription = "Stop running cell",
                        tint = ErrorRed,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(46.dp)
                    .clip(SharpBadgeShape)
                    .background(
                        if (canSend && (input.isNotBlank() || isStdinActive)) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    )
                    .clickable(enabled = canSend && (input.isNotBlank() || isStdinActive)) {
                        submitInput(forceNewCell = false)
                    }
            ) {
                Icon(
                    imageVector = if (isStdinActive) Icons.AutoMirrored.Filled.Send else Icons.Default.PlayArrow,
                    contentDescription = if (isStdinActive) "Send input" else "Run cell",
                    tint = if (canSend && (input.isNotBlank() || isStdinActive)) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun EmptyTerminalHint(isHostMode: Boolean, vmRunning: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(SharpCardShape)
            .background(TermBg)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpCardShape)
            .padding(18.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Default.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
            modifier = Modifier.size(28.dp)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (isHostMode) "Host Shell Notebook" else if (vmRunning) "VM Shell Notebook" else "VM Stopped",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Each command runs in its own collapsible block. Logs stay live when you switch tabs, and any text can be selected and copied.",
            style = MaterialTheme.typography.bodySmall,
            color = TermMuted
        )
    }
}

@Composable
private fun TerminalCellCard(
    cell: TerminalCell,
    canRerun: Boolean,
    onCopy: () -> Unit,
    onRerun: () -> Unit,
    onStop: () -> Unit,
    onToggleCollapsed: () -> Unit,
    onDelete: () -> Unit
) {
    var showAllLines by remember(cell.id) { mutableStateOf(false) }
    var nowMs by remember(cell.id, cell.status) { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(cell.id, cell.status) {
        while (cell.status == CellStatus.RUNNING) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    val statusColor = when (cell.status) {
        CellStatus.RUNNING -> MaterialTheme.colorScheme.primary
        CellStatus.SUCCESS -> RunningGreen
        CellStatus.ERROR -> ErrorRed
        CellStatus.STOPPED -> StartingAmber
    }
    val borderColor = when (cell.status) {
        CellStatus.RUNNING -> MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
        CellStatus.ERROR -> ErrorRed.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val statusLabel = when (cell.status) {
        CellStatus.RUNNING -> "RUN"
        CellStatus.SUCCESS -> "OK"
        CellStatus.ERROR -> cell.exitCode?.let { "ERR $it" } ?: "ERR"
        CellStatus.STOPPED -> "STOP"
    }

    val elapsedSec = (((cell.finishedAtMs ?: nowMs) - cell.startedAtMs).coerceAtLeast(0L)) / 1000L
    val elapsedText = remember(elapsedSec) { formatElapsed(elapsedSec) }
    val allLines = cell.fullOutputLines()
    val hiddenCount = if (!showAllLines && allLines.size > DEFAULT_VISIBLE_LINES) {
        allLines.size - DEFAULT_VISIBLE_LINES
    } else 0
    val visibleLines = if (hiddenCount > 0) allLines.subList(hiddenCount, allLines.size) else allLines

    val formattedCmd = remember(cell.command) {
        if (cell.isSystemNotice) {
            AnnotatedString(cell.command)
        } else {
            val cmdLines = cell.command.split("\n").mapIndexed { idx, l ->
                if (idx == 0) "$ $l" else "  $l"
            }
            GitBashAnsi.formatLines(cmdLines)
        }
    }
    val formattedOutput = remember(visibleLines, cell.pendingLine) {
        GitBashAnsi.formatLines(visibleLines)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SharpCardShape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, borderColor, SharpCardShape)
    ) {
        // Cell Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(SharpBadgeShape)
                    .background(statusColor.copy(alpha = 0.14f))
                    .border(1.dp, statusColor.copy(alpha = 0.45f), SharpBadgeShape)
                    .padding(horizontal = 5.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (cell.isSystemNotice) "SYS" else "[${cell.index}]",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = statusColor
                )
            }
            if (!cell.isSystemNotice) {
                StatusPill(label = statusLabel, color = statusColor)
                Text(
                    text = elapsedText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (allLines.isNotEmpty()) {
                Text(
                    text = "${allLines.size}L",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!cell.isSystemNotice && cell.cwd.isNotBlank()) {
                val shortCwd = remember(cell.cwd) {
                    val clean = cell.cwd.trimEnd('/')
                    if (clean.length <= 18) clean.ifBlank { "/" }
                    else "…/${clean.substringAfterLast('/')}"
                }
                Text(
                    text = shortCwd,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    color = GitBashAnsi.NeonSky.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Spacer(Modifier.weight(1f))
            }

            if (cell.status == CellStatus.RUNNING && !cell.isSystemNotice) {
                CompactCellIcon(Icons.Default.Stop, "Stop", ErrorRed, onStop)
            } else if (canRerun) {
                CompactCellIcon(Icons.Default.PlayArrow, "Re-run", RunningGreen, onRerun)
            }
            CompactCellIcon(Icons.Default.ContentCopy, "Copy block", MaterialTheme.colorScheme.onSurfaceVariant, onCopy)
            CompactCellIcon(
                if (cell.collapsed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                if (cell.collapsed) "Expand" else "Collapse",
                MaterialTheme.colorScheme.onSurfaceVariant,
                onToggleCollapsed
            )
            CompactCellIcon(Icons.Default.Delete, "Delete block", MaterialTheme.colorScheme.onSurfaceVariant, onDelete)
        }

        // Command section (selectable!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .background(TermBg.copy(alpha = 0.72f))
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(statusColor)
            )
            SelectionContainer(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = formattedCmd,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    fontWeight = if (cell.isSystemNotice) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (cell.isSystemNotice) MaterialTheme.colorScheme.primary else Color.Unspecified,
                    maxLines = if (cell.collapsed) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Output console section (selectable across lines!)
        if (!cell.collapsed) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TermBg)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (cell.truncatedCount > 0) {
                    Text(
                        text = "… ${cell.truncatedCount} older lines trimmed (kept latest ${cell.lines.size})",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        color = TermMuted
                    )
                }
                if (hiddenCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(SharpBadgeShape)
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                            .clickable { showAllLines = true }
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "Show $hiddenCount earlier lines",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.5.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if (allLines.isEmpty()) {
                    Text(
                        text = if (cell.status == CellStatus.RUNNING) "Running… waiting for output" else "(no output)",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = TermMuted
                    )
                } else {
                    SelectionContainer {
                        Text(
                            text = formattedOutput,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.5.sp,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactCellIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(26.dp)
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun SharpTabChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(28.dp)
            .clip(SharpBadgeShape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .border(
                1.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                SharpBadgeShape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                selected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun KeyCap(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(28.dp)
            .clip(SharpBadgeShape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp)
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
            maxLines = 1,
            softWrap = false
        )
    }
}

private fun formatElapsed(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}
