package dev.pocketdock.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.BindScope
import dev.pocketdock.data.model.DeviceDiagnostics
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.data.model.VmRuntimeState
import dev.pocketdock.ui.components.DiagnosticsRow
import dev.pocketdock.ui.components.MetricMeter
import dev.pocketdock.ui.components.SectionHeader
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.components.formatBytes
import dev.pocketdock.ui.components.formatUptime
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.LanOrange
import dev.pocketdock.ui.theme.RunningGreen
import dev.pocketdock.ui.theme.StartingAmber

@Composable
fun DashboardScreen(
    vmState: VmRuntimeState,
    diagnostics: DeviceDiagnostics,
    portRules: List<PortForwardRule>,
    onStartHost: () -> Unit,
    onStopHost: () -> Unit,
    onRestartHost: () -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onOpenContainers: () -> Unit,
    onOpenTerminal: () -> Unit,
    onCopyUrl: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { onRefreshDiagnostics() }
    var showSetupDialog by remember { mutableStateOf(false) }

    val statusColor = when (vmState.phase) {
        VmPhase.RUNNING -> RunningGreen
        VmPhase.STARTING, VmPhase.BOOTING_GUEST, VmPhase.EXTRACTING, VmPhase.STOPPING -> StartingAmber
        VmPhase.ERROR, VmPhase.ASSETS_MISSING -> ErrorRed
        VmPhase.STOPPED -> MaterialTheme.colorScheme.secondary
    }

    val statusLabel = when (vmState.phase) {
        VmPhase.ASSETS_MISSING -> "Setup Needed"
        VmPhase.BOOTING_GUEST -> "Booting"
        else -> vmState.phase.name.replace("_", " ")
    }

    val activeEndpoints = remember(portRules) { portRules.filter { it.enabled } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Status Card (fixed pill layout: left Column weighted so pill never crushes vertically)
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Docker Host Engine",
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = vmState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        StatusPill(label = statusLabel, color = statusColor)
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusPill(label = "QEMU VM", color = MaterialTheme.colorScheme.primary, showDot = false)
                        if (vmState.dockerVersion.isNotBlank()) {
                            StatusPill(
                                label = "Docker ${vmState.dockerVersion}",
                                color = MaterialTheme.colorScheme.secondary,
                                showDot = false
                            )
                        }
                        if (vmState.phase == VmPhase.RUNNING) {
                            StatusPill(
                                label = "Up ${formatUptime(vmState.uptimeSec)}",
                                color = RunningGreen,
                                showDot = false
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        when (vmState.phase) {
                            VmPhase.ASSETS_MISSING -> {
                                Button(
                                    onClick = onOpenTerminal,
                                    colors = ButtonDefaults.buttonColors(containerColor = StartingAmber),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Open Terminal Setup", style = MaterialTheme.typography.titleSmall)
                                }
                                OutlinedButton(
                                    onClick = { showSetupDialog = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    modifier = Modifier.height(38.dp)
                                ) {
                                    Text("Info", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                            VmPhase.STOPPED, VmPhase.ERROR -> {
                                Button(
                                    onClick = onStartHost,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Start Host", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                            else -> {
                                Button(
                                    onClick = onStopHost,
                                    colors = ButtonDefaults.buttonColors(containerColor = ErrorRed),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Stop", style = MaterialTheme.typography.titleSmall)
                                }
                                OutlinedButton(
                                    onClick = onRestartHost,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Restart", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Quick counters row
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Card(
                    onClick = onOpenContainers,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("CONTAINERS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${vmState.containersUp} / ${vmState.containersTotal}",
                            style = MaterialTheme.typography.titleLarge,
                            color = if (vmState.containersUp > 0) RunningGreen else MaterialTheme.colorScheme.onSurface
                        )
                        Text("Running", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val ipText = vmState.wifiIp.ifBlank { "127.0.0.1" }
                Card(
                    onClick = {
                        clipboard.setText(AnnotatedString(ipText))
                        onCopyUrl("Copied IP $ipText")
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("NETWORK IP", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = ipText,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text("Tap to copy", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // Guest VM live telemetry
        if (vmState.phase == VmPhase.RUNNING) {
            item {
                SectionHeader("Guest Telemetry")
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricMeter(
                            label = "CPU Usage",
                            valueText = String.format("%.1f%%", vmState.cpuPercent),
                            fraction = (vmState.cpuPercent / 100.0).toFloat()
                        )
                        MetricMeter(
                            label = "Guest Memory",
                            valueText = "${formatBytes(vmState.memUsedBytes)} / ${formatBytes(vmState.memTotalBytes)}",
                            fraction = if (vmState.memTotalBytes > 0) vmState.memUsedBytes.toFloat() / vmState.memTotalBytes else 0f
                        )
                        MetricMeter(
                            label = "Docker Disk",
                            valueText = "${formatBytes(vmState.diskUsedBytes)} / ${formatBytes(vmState.diskTotalBytes)}",
                            fraction = if (vmState.diskTotalBytes > 0) vmState.diskUsedBytes.toFloat() / vmState.diskTotalBytes else 0f,
                            color = StartingAmber
                        )
                    }
                }
            }
        }

        // Exposed Endpoints (only shown when user actually adds/runs services!)
        if (activeEndpoints.isNotEmpty()) {
            item { SectionHeader("Exposed Endpoints") }
            items(activeEndpoints, key = { it.id }) { rule ->
                val url = rule.url(vmState.wifiIp)
                Card(
                    shape = RoundedCornerShape(10.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.owner, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = "$url → :${rule.guestPort}/${rule.protocol}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        StatusPill(
                            label = rule.bindScope.name,
                            color = if (rule.bindScope == BindScope.LAN) LanOrange else MaterialTheme.colorScheme.secondary,
                            showDot = false
                        )
                        TextButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(url))
                                onCopyUrl("Copied $url")
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Copy", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Background Persistence Checklist
        item {
            SectionHeader("Background Persistence")
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    DiagnosticsRow(
                        "Notifications",
                        if (diagnostics.notificationsGranted) "Granted" else "Action needed",
                        if (diagnostics.notificationsGranted) RunningGreen else StartingAmber
                    )
                    if (!diagnostics.notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        TextButton(
                            onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text("Enable Foreground Notification", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    DiagnosticsRow(
                        "Battery Optimization",
                        if (diagnostics.batteryOptimizationIgnored) "Unrestricted" else "Restricted",
                        if (diagnostics.batteryOptimizationIgnored) RunningGreen else StartingAmber
                    )
                    if (!diagnostics.batteryOptimizationIgnored) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    val intent = Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    context.startActivity(intent)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text("Set Battery to Unrestricted", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    DiagnosticsRow(
                        "Thermal Status",
                        vmState.thermalStatus,
                        if (vmState.thermalStatus == "Normal" || vmState.thermalStatus == "Warm") RunningGreen else ErrorRed
                    )
                }
            }
        }

        // Device Diagnostics card (clean two-column layout, zero overlap)
        item {
            SectionHeader("Device Diagnostics") {
                TextButton(
                    onClick = onRefreshDiagnostics,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("Recheck", style = MaterialTheme.typography.bodySmall)
                }
            }
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    DiagnosticsRow("Android", "${diagnostics.androidVersion} (API ${diagnostics.apiLevel})")
                    DiagnosticsRow("Host Kernel", diagnostics.kernelVersion)
                    DiagnosticsRow("Guest Kernel", vmState.guestKernel.ifBlank { "VM stopped" })
                    DiagnosticsRow("ABIs", diagnostics.supportedAbis)
                    DiagnosticsRow("RAM", "${diagnostics.totalRamMb} MB")
                    DiagnosticsRow("Free Storage", String.format("%.1f GB", diagnostics.freeStorageGb))
                    DiagnosticsRow(
                        "QEMU Binary",
                        if (diagnostics.qemuBinaryReady) "Installed" else "Missing",
                        if (diagnostics.qemuBinaryReady) RunningGreen else ErrorRed
                    )
                    DiagnosticsRow(
                        "Alpine Image",
                        if (diagnostics.guestImageReady) "Ready" else "Missing",
                        if (diagnostics.guestImageReady) RunningGreen else ErrorRed
                    )
                }
            }
        }
    }

    if (showSetupDialog) {
        AlertDialog(
            onDismissRequest = { showSetupDialog = false },
            title = { Text("Install Runtime Dependencies", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "PocketDock keeps the APK lean and lets you download or update QEMU & Alpine separately right inside the built-in Terminal (no APK rebuild needed):",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "pocketdock status\npocketdock download qemu <url> [sha256]\npocketdock download image <url> [sha256]\npocketdock start",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "Status: QEMU=${if (diagnostics.qemuBinaryReady) "OK" else "MISSING"}, Image=${if (diagnostics.guestImageReady) "OK" else "MISSING"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = ErrorRed
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showSetupDialog = false }) { Text("Close") }
            },
            confirmButton = {
                TextButton(onClick = {
                    showSetupDialog = false
                    onOpenTerminal()
                }) { Text("Open Terminal") }
            }
        )
    }
}
