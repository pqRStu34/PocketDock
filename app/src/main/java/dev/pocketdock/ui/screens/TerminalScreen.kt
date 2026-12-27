package dev.pocketdock.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.engine.LocalTerminalSession
import dev.pocketdock.ui.components.GitBashAnsi
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.RunningGreen
import dev.pocketdock.ui.theme.TermBg
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

const val TERMINAL_HOST = "host"
const val TERMINAL_VM = "vm"

@Composable
fun TerminalScreen(
    vmRunning: Boolean,
    containers: List<ContainerSummary>,
    selectedTarget: String,
    onSelectTarget: (String) -> Unit,
    createLocalSession: (onOutput: (String) -> Unit) -> LocalTerminalSession,
    openWebSocket: (containerId: String?, listener: WebSocketListener) -> WebSocket,
    onExecCommand: suspend (containerId: String?, command: String) -> Result<Pair<String, Int>>,
    onShowMessage: (String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val lines = remember { mutableStateListOf<String>() }
    val history = remember { mutableStateListOf<String>() }
    var historyIdx by remember { mutableIntStateOf(-1) }
    var input by remember { mutableStateOf("") }
    var connected by remember { mutableStateOf(false) }
    var httpFallback by remember { mutableStateOf(false) }
    var runningExec by remember { mutableStateOf(false) }
    var sessionCounter by remember { mutableIntStateOf(0) }
    var activeSocket by remember { mutableStateOf<WebSocket?>(null) }
    var activeLocal by remember { mutableStateOf<LocalTerminalSession?>(null) }
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()

    val runningContainers = remember(containers) { containers.filter { it.isRunning } }
    val isHostMode = selectedTarget == TERMINAL_HOST
    val containerIdForWs = if (selectedTarget == TERMINAL_HOST || selectedTarget == TERMINAL_VM) null else selectedTarget
    val canSend = connected || (httpFallback && vmRunning && !isHostMode)

    fun appendLines(rawChunk: String) {
        val parts = rawChunk.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        uiScope.launch {
            parts.forEachIndexed { idx, segment ->
                if (idx == parts.lastIndex && segment.isEmpty()) return@forEachIndexed
                if ((isHostMode && segment == "$ ") || (segment.isEmpty() && lines.lastOrNull()?.isEmpty() == true)) {
                    if (segment.isEmpty()) lines.add("")
                    return@forEachIndexed
                }
                lines.add(segment)
            }
            if (lines.size > 600) {
                lines.removeRange(0, lines.size - 600)
            }
        }
    }

    DisposableEffect(vmRunning, selectedTarget, sessionCounter) {
        lines.clear()
        httpFallback = false
        if (isHostMode) {
            activeSocket = null
            val local = createLocalSession { chunk -> appendLines(chunk) }
            activeLocal = local
            connected = true
            local.start()
            onDispose {
                connected = false
                local.stop()
                activeLocal = null
            }
        } else if (!vmRunning) {
            activeLocal = null
            activeSocket = null
            connected = false
            appendLines("== VM Stopped ==\n[WARN] Start Host or switch to Host Shell.\n")
            onDispose { }
        } else {
            activeLocal = null
            appendLines("== ${containerIdForWs?.take(12) ?: "Alpine VM"} ==\n")
            val ws = openWebSocket(
                containerIdForWs,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        uiScope.launch {
                            connected = true
                            lines.add("Connected.")
                            lines.add("@@PROMPT:${containerIdForWs?.take(8) ?: "VM"}:~")
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) = appendLines(text)
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = appendLines(bytes.utf8())

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        uiScope.launch {
                            connected = false
                            httpFallback = true
                            val httpInfo = if (response != null) " HTTP ${response.code} ${response.message}" else ""
                            val errInfo = "${t.javaClass.simpleName}: ${t.message ?: "EOF"}$httpInfo"
                            lines.add("ERROR: WS disconnected ($errInfo)")
                            lines.add("[WARN] Switched to HTTP command mode (commands still work).")
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        uiScope.launch {
                            connected = false
                            httpFallback = true
                            val detail = if (reason.isNotBlank()) " ($code: $reason)" else " ($code)"
                            lines.add("[WARN] WS closed$detail — using HTTP command mode.")
                        }
                    }
                }
            )
            activeSocket = ws
            onDispose {
                connected = false
                httpFallback = false
                ws.close(1000, "screen disposed")
            }
        }
    }

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.animateScrollToItem(lines.lastIndex)
        }
    }

    fun sendCommandLine(cmd: String) {
        val clean = cmd.trim()
        if (clean.isNotEmpty()) {
            history.remove(clean)
            history.add(clean)
            if (history.size > 40) history.removeAt(0)
        }
        historyIdx = -1

        if (clean == "clear") {
            lines.clear()
            lines.add("@@PROMPT:${if (isHostMode) "HOST" else containerIdForWs?.take(8) ?: "VM"}:~")
            return
        }
        if (isHostMode) {
            activeLocal?.executeLine(clean)
        } else if (connected) {
            lines.add("$ $clean")
            activeSocket?.send((clean + "\n").toByteArray(Charsets.UTF_8).toByteString())
        } else if (httpFallback && vmRunning) {
            if (clean.isEmpty() || runningExec) return
            lines.add("$ $clean")
            runningExec = true
            uiScope.launch {
                val res = onExecCommand(containerIdForWs, clean)
                runningExec = false
                res.onSuccess { (out, code) ->
                    if (out.isNotEmpty()) appendLines(out)
                    if (code != 0) lines.add("[exit $code]")
                    lines.add("@@PROMPT:${containerIdForWs?.take(8) ?: "VM"}:~")
                }.onFailure { e ->
                    lines.add("ERROR: ${e.message}")
                }
            }
        }
    }

    fun sendRawControl(seq: String) {
        if (isHostMode) activeLocal?.sendControl(seq)
        else if (connected) activeSocket?.send(seq.toByteArray(Charsets.UTF_8).toByteString())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Target tabs (sharp 4dp slightly-curved squares)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SharpTabChip("Host", selectedTarget == TERMINAL_HOST) { onSelectTarget(TERMINAL_HOST) }
                SharpTabChip("VM", selectedTarget == TERMINAL_VM, enabled = vmRunning) { onSelectTarget(TERMINAL_VM) }
                runningContainers.forEach { c ->
                    SharpTabChip(c.displayName, selectedTarget == c.Id) { onSelectTarget(c.Id) }
                }
            }
            StatusPill(
                label = when {
                    connected && isHostMode -> "HOST"
                    connected -> "LIVE"
                    httpFallback && vmRunning -> "HTTP"
                    else -> "OFF"
                },
                color = if (canSend) RunningGreen else ErrorRed
            )
            IconButton(
                onClick = {
                    val text = lines.joinToString("\n")
                    if (text.isNotEmpty()) {
                        clipboard.setText(AnnotatedString(text))
                        onShowMessage("Copied ${lines.size} terminal lines")
                    }
                },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy terminal output", modifier = Modifier.size(16.dp))
            }
            IconButton(onClick = { sessionCounter++ }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Refresh, contentDescription = "Restart session", modifier = Modifier.size(18.dp))
            }
        }

        // Git Bash color-coded monospace console (LazyColumn for crisp line alignment)
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(SharpBadgeShape)
                .background(TermBg)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            items(lines) { raw ->
                Text(
                    text = GitBashAnsi.formatLine(raw),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }

        // Compact sharp extra-keys strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            val quick = if (isHostMode) {
                listOf("status" to "pocketdock status", "help" to "pocketdock help", "ls" to "ls -la", "clear" to "clear")
            } else {
                listOf("ls" to "ls -la", "docker ps" to "docker ps", "clear" to "clear")
            }
            quick.forEach { (label, cmd) ->
                KeyCap(label, enabled = canSend && !runningExec) { sendCommandLine(cmd) }
            }
            KeyCap("↑", enabled = history.isNotEmpty()) {
                val next = if (historyIdx < 0) history.lastIndex else (historyIdx - 1).coerceAtLeast(0)
                historyIdx = next
                input = history[next]
            }
            KeyCap("↓", enabled = history.isNotEmpty()) {
                if (historyIdx >= 0 && historyIdx < history.lastIndex) {
                    historyIdx++
                    input = history[historyIdx]
                } else {
                    historyIdx = -1
                    input = ""
                }
            }
            KeyCap("Ctrl+C", enabled = connected) { sendRawControl("\u0003") }
            KeyCap("Tab", enabled = connected) { sendRawControl("\t") }
            KeyCap("/", enabled = canSend) { input += "/" }
            KeyCap("|", enabled = canSend) { input += "|" }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = {
                    Text(
                        if (isHostMode) "pocketdock help  |  ls -la" else "Enter command...",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                textStyle = MaterialTheme.typography.labelMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                singleLine = true,
                enabled = canSend,
                shape = SharpBadgeShape,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    sendCommandLine(input)
                    input = ""
                }),
                modifier = Modifier.weight(1f)
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .clip(SharpBadgeShape)
                    .background(if (canSend && !runningExec) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(enabled = canSend && !runningExec) {
                        sendCommandLine(input)
                        input = ""
                    }
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send",
                    tint = if (canSend && !runningExec) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun SharpTabChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(30.dp)
            .clip(SharpBadgeShape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .border(
                1.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                SharpBadgeShape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp)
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
            softWrap = false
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
