package dev.pocketdock.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.BindScope
import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.data.model.LogEntry
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.ui.components.LanWarningDialog
import dev.pocketdock.ui.components.SectionHeader
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.components.SharpCardShape
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.LanOrange
import dev.pocketdock.ui.theme.RunningGreen

@Composable
fun ContainersScreen(
    vmRunning: Boolean,
    containers: List<ContainerSummary>,
    portRules: List<PortForwardRule>,
    lanIp: String,
    activeLogs: List<LogEntry>,
    onRefresh: () -> Unit,
    onAction: (id: String, action: String) -> Unit,
    onDelete: (id: String) -> Unit,
    onPullAndRun: (name: String, image: String, hostPort: Int?, guestPort: Int?, envText: String) -> Unit,
    onOpenLogs: (id: String) -> Unit,
    onCloseLogs: () -> Unit,
    onOpenTerminal: (id: String) -> Unit,
    onTogglePortScope: (PortForwardRule, BindScope) -> Unit,
    onRemovePortRule: (ruleId: String) -> Unit
) {
    var filter by remember { mutableStateOf("all") }
    var showRunDialog by remember { mutableStateOf(false) }
    var logsTarget by remember { mutableStateOf<ContainerSummary?>(null) }
    var pendingLanRule by remember { mutableStateOf<PortForwardRule?>(null) }

    val filtered = remember(containers, filter) {
        when (filter) {
            "running" -> containers.filter { it.isRunning }
            "stopped" -> containers.filterNot { it.isRunning }
            else -> containers
        }
    }

    Scaffold(
        floatingActionButton = {
            if (vmRunning) {
                FloatingActionButton(onClick = { showRunDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Pull & Run Container")
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("all" to "All", "running" to "Running", "stopped" to "Stopped").forEach { (key, label) ->
                            FilterChip(
                                selected = filter == key,
                                onClick = { filter = key },
                                label = { Text(label, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                            )
                        }
                    }
                    IconButton(onClick = onRefresh, enabled = vmRunning) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh containers")
                    }
                }
            }

            if (!vmRunning) {
                item {
                    Card(
                        shape = RoundedCornerShape(6.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Text(
                            text = "Start the Docker Host Engine on Home to manage containers.",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else if (filtered.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(6.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Text(
                            text = "No containers yet. Tap + to pull and run any ARM64 Docker image.",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(filtered, key = { it.Id }) { container ->
                    ContainerCard(
                        container = container,
                        onStart = { onAction(container.Id, "start") },
                        onStop = { onAction(container.Id, "stop") },
                        onRestart = { onAction(container.Id, "restart") },
                        onDelete = { onDelete(container.Id) },
                        onLogs = {
                            logsTarget = container
                            onOpenLogs(container.Id)
                        },
                        onTerminal = { onOpenTerminal(container.Id) }
                    )
                }
            }

            // Dynamic QMP Port Forwarding section
            if (portRules.isNotEmpty()) {
                item { SectionHeader("Port Forwarding (Live QMP)") }
                items(portRules, key = { it.id }) { rule ->
                    val isLan = rule.bindScope == BindScope.LAN
                    Card(
                        shape = RoundedCornerShape(6.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${rule.owner}  (:${rule.hostPort} → :${rule.guestPort})", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = if (isLan) "LAN: ${rule.url(lanIp)}" else "Localhost only: 127.0.0.1:${rule.hostPort}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isLan) LanOrange else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("LAN", style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.width(6.dp))
                                Switch(
                                    checked = isLan,
                                    onCheckedChange = { enableLan ->
                                        if (enableLan) {
                                            pendingLanRule = rule
                                        } else {
                                            onTogglePortScope(rule, BindScope.LOCALHOST)
                                        }
                                    }
                                )
                                IconButton(onClick = { onRemovePortRule(rule.id) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Remove port forward rule",
                                        tint = ErrorRed
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRunDialog) {
        PullRunDialog(
            onDismiss = { showRunDialog = false },
            onRun = { name, img, hp, gp, env ->
                showRunDialog = false
                onPullAndRun(name, img, hp, gp, env)
            }
        )
    }

    logsTarget?.let { target ->
        ContainerLogsDialog(
            title = target.displayName,
            entries = activeLogs,
            onDismiss = {
                onCloseLogs()
                logsTarget = null
            }
        )
    }

    pendingLanRule?.let { rule ->
        LanWarningDialog(
            hostPort = rule.hostPort,
            onConfirm = {
                onTogglePortScope(rule, BindScope.LAN)
                pendingLanRule = null
            },
            onDismiss = { pendingLanRule = null }
        )
    }
}

@Composable
private fun ContainerCard(
    container: ContainerSummary,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onDelete: () -> Unit,
    onLogs: () -> Unit,
    onTerminal: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(container.displayName, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${container.Image} · ${container.shortId}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(
                    label = container.State,
                    color = if (container.isRunning) RunningGreen else MaterialTheme.colorScheme.secondary
                )
            }

            if (container.Status.isNotBlank() || container.Ports.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                val portStr = container.Ports
                    .filter { it.PublicPort > 0 }
                    .joinToString(", ") { ":${it.PublicPort}→${it.PrivatePort}/${it.Type}" }
                Text(
                    text = listOfNotNull(container.Status.takeIf { it.isNotBlank() }, portStr.takeIf { it.isNotBlank() }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (container.isRunning) {
                    OutlinedButton(onClick = onStop) {
                        Icon(Icons.Default.Stop, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Stop")
                    }
                    IconButton(onClick = onRestart) {
                        Icon(Icons.Default.Refresh, contentDescription = "Restart")
                    }
                    IconButton(onClick = onTerminal) {
                        Icon(Icons.Default.Terminal, contentDescription = "Exec shell")
                    }
                } else {
                    Button(onClick = onStart) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Start")
                    }
                }
                TextButton(onClick = onLogs) { Text("Logs") }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete", tint = ErrorRed)
                }
            }
        }
    }
}

@Composable
private fun PullRunDialog(
    onDismiss: () -> Unit,
    onRun: (name: String, image: String, hostPort: Int?, guestPort: Int?, envText: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var image by remember { mutableStateOf("nginx:alpine") }
    var hostPort by remember { mutableStateOf("8081") }
    var guestPort by remember { mutableStateOf("80") }
    var envText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pull & Run Container") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = image, onValueChange = { image = it }, label = { Text("Image (ARM64)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Container Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = hostPort, onValueChange = { hostPort = it.filter(Char::isDigit) }, label = { Text("Host Port") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = guestPort, onValueChange = { guestPort = it.filter(Char::isDigit) }, label = { Text("Guest Port") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(value = envText, onValueChange = { envText = it }, label = { Text("Env (KEY=VALUE per line)") }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(onClick = { onRun(name, image, hostPort.toIntOrNull(), guestPort.toIntOrNull(), envText) }) {
                Text("Pull & Start")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun ContainerLogsDialog(
    title: String,
    entries: List<LogEntry>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) listState.animateScrollToItem(entries.lastIndex)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = SharpCardShape,
        title = { Text("Logs · $title", style = MaterialTheme.typography.titleMedium) },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 380.dp)
                    .clip(SharpBadgeShape)
                    .background(Color(0xFF060A10))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                    .padding(10.dp)
            ) {
                if (entries.isEmpty()) {
                    Text("Streaming logs...", color = Color(0xFF64748B), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                } else {
                    LazyColumn(state = listState) {
                        items(entries) { entry ->
                            Text(
                                text = entry.line,
                                color = if (entry.stream == "stderr") Color(0xFFFCA5A5) else Color(0xFFD5E1EE),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                enabled = entries.isNotEmpty(),
                onClick = {
                    clipboard.setText(AnnotatedString(entries.joinToString("\n") { it.line }))
                    Toast.makeText(context, "Copied ${entries.size} log lines", Toast.LENGTH_SHORT).show()
                },
                shape = SharpBadgeShape
            ) { Text("Copy All") }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shape = SharpBadgeShape) { Text("Close") }
        }
    )
}
