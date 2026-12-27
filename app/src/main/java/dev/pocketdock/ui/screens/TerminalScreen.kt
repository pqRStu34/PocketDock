package dev.pocketdock.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.RunningGreen
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

@Composable
fun TerminalScreen(
    vmRunning: Boolean,
    containers: List<ContainerSummary>,
    selectedContainerId: String?,
    onSelectContainer: (String?) -> Unit,
    openWebSocket: (containerId: String?, listener: WebSocketListener) -> WebSocket
) {
    var output by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var connected by remember { mutableStateOf(false) }
    var sessionCounter by remember { mutableStateOf(0) }
    var activeSocket by remember { mutableStateOf<WebSocket?>(null) }
    val scrollState = rememberScrollState()

    val runningContainers = remember(containers) { containers.filter { it.isRunning } }

    DisposableEffect(vmRunning, selectedContainerId, sessionCounter) {
        if (!vmRunning) {
            connected = false
            activeSocket = null
            onDispose { }
        } else {
            output = "Connecting to ${selectedContainerId ?: "Alpine VM shell"}...\n"
            val ws = openWebSocket(
                selectedContainerId,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        connected = true
                        output += "Connected.\n"
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        output = (output + text).takeLast(24_000)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val cleaned = bytes.utf8().replace(ANSI_REGEX, "")
                        output = (output + cleaned).takeLast(24_000)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        connected = false
                        output += "\n[disconnected: ${t.message}]\n"
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        connected = false
                        output += "\n[closed]\n"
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

    fun sendBytes(str: String) {
        activeSocket?.send(str.toByteArray(Charsets.UTF_8).toByteString())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = selectedContainerId == null,
                    onClick = { onSelectContainer(null) },
                    label = { Text("VM Host") }
                )
                runningContainers.forEach { c ->
                    FilterChip(
                        selected = selectedContainerId == c.Id,
                        onClick = { onSelectContainer(c.Id) },
                        label = { Text(c.displayName) }
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            StatusPill(
                label = if (connected) "Live" else "Offline",
                color = if (connected) RunningGreen else ErrorRed
            )
            IconButton(onClick = { sessionCounter++ }, enabled = vmRunning) {
                Icon(Icons.Default.Refresh, contentDescription = "Reconnect")
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF060A10))
                .padding(12.dp)
                .verticalScroll(scrollState)
        ) {
            Text(
                text = if (!vmRunning) "Start the Docker Host Engine to open a shell." else output,
                color = Color(0xFFD5E1EE),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }

        // Extra-keys bar for mobile shell productivity
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val keys = listOf(
                "Tab" to "\t",
                "Esc" to "\u001b",
                "Ctrl+C" to "\u0003",
                "Ctrl+D" to "\u0004",
                "↑" to "\u001b[A",
                "↓" to "\u001b[B",
                "|" to "|",
                "/" to "/",
                "ls" to "ls -la\n",
                "docker ps" to "docker ps\n"
            )
            keys.forEach { (label, seq) ->
                OutlinedButton(
                    onClick = { sendBytes(seq) },
                    enabled = connected
                ) {
                    Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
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
                placeholder = { Text("Enter command...") },
                singleLine = true,
                enabled = connected,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    sendBytes(input + "\n")
                    input = ""
                }),
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    sendBytes(input + "\n")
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
