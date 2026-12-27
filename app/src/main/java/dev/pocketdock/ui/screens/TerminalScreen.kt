package dev.pocketdock.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.engine.LocalTerminalSession
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.RunningGreen
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Target selector encoding:
 *   "host"       -> built-in local Android shell (always usable, even when VM is stopped)
 *   "vm"         -> Alpine Linux guest VM shell (over WebSocket PTY)
 *   "<cid>"      -> docker exec into running container
 */
const val TERMINAL_HOST = "host"
const val TERMINAL_VM = "vm"

@Composable
fun TerminalScreen(
    vmRunning: Boolean,
    containers: List<ContainerSummary>,
    selectedTarget: String,
    onSelectTarget: (String) -> Unit,
    createLocalSession: (onOutput: (String) -> Unit) -> LocalTerminalSession,
    openWebSocket: (containerId: String?, listener: WebSocketListener) -> WebSocket
) {
    var output by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var connected by remember { mutableStateOf(false) }
    var sessionCounter by remember { mutableStateOf(0) }
    var activeSocket by remember { mutableStateOf<WebSocket?>(null) }
    var activeLocal by remember { mutableStateOf<LocalTerminalSession?>(null) }
    val scrollState = rememberScrollState()
    val uiScope = rememberCoroutineScope()

    val runningContainers = remember(containers) { containers.filter { it.isRunning } }
    val isHostMode = selectedTarget == TERMINAL_HOST
    val containerIdForWs = if (selectedTarget == TERMINAL_HOST || selectedTarget == TERMINAL_VM) null else selectedTarget

    fun appendUi(chunk: String) {
        val cleaned = chunk.replace(ANSI_REGEX, "")
        uiScope.launch {
            output = (output + cleaned).takeLast(32_000)
        }
    }

    DisposableEffect(vmRunning, selectedTarget, sessionCounter) {
        if (isHostMode) {
            output = ""
            activeSocket = null
            val local = createLocalSession { chunk -> appendUi(chunk) }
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
            output = "VM host is stopped. Switch to Host Shell to download/update dependencies or run `pocketdock start`.\n"
            onDispose { }
        } else {
            activeLocal = null
            output = "Connecting to ${containerIdForWs ?: "Alpine VM shell"}...\n"
            val ws = openWebSocket(
                containerIdForWs,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        uiScope.launch {
                            connected = true
                            output += "Connected.\n"
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        appendUi(text)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        appendUi(bytes.utf8())
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        uiScope.launch {
                            connected = false
                            output += "\n[disconnected: ${t.message}]\n"
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        uiScope.launch {
                            connected = false
                            output += "\n[closed]\n"
                        }
                    }
                }
            )
            activeSocket = ws
            onDispose {
                connected = false
                ws.close(1000, "screen disposed")
            }
        }
    }

    LaunchedEffect(output.length) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    fun sendCommandLine(cmd: String) {
        if (isHostMode) {
            if (cmd.trim() == "clear") {
                output = "$ "
            } else {
                activeLocal?.executeLine(cmd)
            }
        } else {
            activeSocket?.send((cmd + "\n").toByteArray(Charsets.UTF_8).toByteString())
        }
    }

    fun sendRawControl(seq: String) {
        if (isHostMode) {
            activeLocal?.sendControl(seq)
        } else {
            activeSocket?.send(seq.toByteArray(Charsets.UTF_8).toByteString())
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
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
                FilterChip(
                    selected = selectedTarget == TERMINAL_HOST,
                    onClick = { onSelectTarget(TERMINAL_HOST) },
                    label = { Text("Host Shell", style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                )
                FilterChip(
                    selected = selectedTarget == TERMINAL_VM,
                    onClick = { onSelectTarget(TERMINAL_VM) },
                    enabled = vmRunning,
                    label = { Text("VM Shell", style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                )
                runningContainers.forEach { c ->
                    FilterChip(
                        selected = selectedTarget == c.Id,
                        onClick = { onSelectTarget(c.Id) },
                        label = { Text(c.displayName, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                    )
                }
            }
            StatusPill(
                label = if (connected) (if (isHostMode) "Local" else "Live") else "Offline",
                color = if (connected) RunningGreen else ErrorRed
            )
            IconButton(onClick = { sessionCounter++ }) {
                Icon(Icons.Default.Refresh, contentDescription = "Restart session")
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF060A10))
                .padding(10.dp)
                .verticalScroll(scrollState)
        ) {
            Text(
                text = output,
                color = Color(0xFFD5E1EE),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        }

        // Extra-keys & quick-command bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val quickCmds = if (isHostMode) {
                listOf(
                    "status" to "pocketdock status",
                    "help" to "pocketdock help",
                    "ls" to "ls -la",
                    "clear" to "clear"
                )
            } else {
                listOf(
                    "ls" to "ls -la",
                    "docker ps" to "docker ps"
                )
            }
            quickCmds.forEach { (label, cmd) ->
                OutlinedButton(
                    onClick = { sendCommandLine(cmd) },
                    enabled = connected,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(label, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                }
            }
            val rawKeys = listOf(
                "Ctrl+C" to "\u0003",
                "Tab" to "\t",
                "Esc" to "\u001b",
                "/" to "/",
                "|" to "|"
            )
            rawKeys.forEach { (label, seq) ->
                OutlinedButton(
                    onClick = { sendRawControl(seq) },
                    enabled = connected,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(label, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = {
                    Text(
                        if (isHostMode) "pocketdock help or shell command..." else "Enter command...",
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                singleLine = true,
                enabled = connected,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    sendCommandLine(input)
                    input = ""
                }),
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(4.dp))
            IconButton(
                onClick = {
                    sendCommandLine(input)
                    input = ""
                },
                enabled = connected
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send command")
            }
        }
    }
}

private val ANSI_REGEX = Regex("""\u001B\[[0-?]*[ -/]*[@-~]""")
