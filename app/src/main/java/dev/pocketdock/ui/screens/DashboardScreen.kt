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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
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
    onOpenTemplates: () -> Unit,
    onCopyUrl: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { onRefreshDiagnostics() }

    val statusColor = when (vmState.phase) {
        VmPhase.RUNNING -> RunningGreen
        VmPhase.STARTING, VmPhase.BOOTING_GUEST, VmPhase.EXTRACTING, VmPhase.STOPPING -> StartingAmber
        VmPhase.ERROR, VmPhase.ASSETS_MISSING -> ErrorRed
        VmPhase.STOPPED -> MaterialTheme.colorScheme.secondary
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Droidspaces-inspired top Status Card with backend pill & controls
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Docker Host Engine", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = vmState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusPill(
                            label = vmState.phase.name.replace("_", " "),
                            color = statusColor
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        if (vmState.phase == VmPhase.STOPPED || vmState.phase == VmPhase.ERROR || vmState.phase == VmPhase.ASSETS_MISSING) {
                            Button(onClick = onStartHost, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Start Host")
                            }
                        } else {
                            Button(
                                onClick = onStopHost,
                                colors = ButtonDefaults.buttonColors(containerColor = ErrorRed),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Stop")
                            }
                            OutlinedButton(onClick = onRestartHost, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Default.Refresh, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Restart")
                            }
                        }
                    }
                }
            }
        }

        // Quick counters row (Droidspaces-style)
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                Card(
                    onClick = onOpenContainers,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("RUNNING", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "${vmState.containersUp} / ${vmState.containersTotal}",
                            style = MaterialTheme.typography.titleLarge,
                            color = if (vmState.containersUp > 0) RunningGreen else MaterialTheme.colorScheme.onSurface
                        )
                        Text("Containers", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Card(
                    onClick = onOpenTemplates,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("NETWORK IP", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = vmState.wifiIp.ifBlank { "127.0.0.1" },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text("Tap for Templates", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // Guest VM live telemetry
        if (vmState.phase == VmPhase.RUNNING) {
            item {
                SectionHeader("Guest Telemetry")
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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

        // Active exposed services
        if (portRules.isNotEmpty()) {
            item { SectionHeader("Exposed Endpoints") }
            items(portRules.filter { it.enabled }) { rule ->
                val url = rule.url(vmState.wifiIp)
                Card(
                    shape = RoundedCornerShape(12.dp),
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
                            Text(rule.owner, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "$url  →  :${rule.guestPort}/${rule.protocol}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StatusPill(
                                label = rule.bindScope.name,
                                color = if (rule.bindScope == BindScope.LAN) LanOrange else MaterialTheme.colorScheme.secondary,
                                showDot = false
                            )
                            TextButton(onClick = {
                                clipboard.setText(AnnotatedString(url))
                                onCopyUrl("Copied $url")
                            }) {
                                Text("Copy")
                            }
                        }
                    }
                }
            }
        }

        // Background Persistence Checklist
        item {
            SectionHeader("Background Persistence")
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    DiagnosticsRow(
                        "Notifications",
                        if (diagnostics.notificationsGranted) "Granted" else "Tap to Allow",
                        if (diagnostics.notificationsGranted) RunningGreen else StartingAmber
                    )
                    if (!diagnostics.notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        TextButton(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            Text("Enable Foreground Notification")
                        }
                    }
                    DiagnosticsRow(
                        "Battery Optimization",
                        if (diagnostics.batteryOptimizationIgnored) "Unrestricted" else "Restricted",
                        if (diagnostics.batteryOptimizationIgnored) RunningGreen else StartingAmber
                    )
                    if (!diagnostics.batteryOptimizationIgnored) {
                        TextButton(onClick = {
                            runCatching {
                                val intent = Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                )
                                context.startActivity(intent)
                            }
                        }) {
                            Text("Set Battery to Unrestricted")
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

        // Device Diagnostics card (Droidspaces-OSS signature touch)
        item {
            SectionHeader("Device Diagnostics") {
                TextButton(onClick = onRefreshDiagnostics) { Text("Recheck") }
            }
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    DiagnosticsRow("Android Version", "${diagnostics.androidVersion} (API ${diagnostics.apiLevel})")
                    DiagnosticsRow("Host Kernel", diagnostics.kernelVersion)
                    DiagnosticsRow("Guest Kernel", vmState.guestKernel.ifBlank { "VM stopped" })
                    DiagnosticsRow("Architecture / ABIs", "${diagnostics.architecture} · ${diagnostics.supportedAbis}")
                    DiagnosticsRow("Device RAM", "${diagnostics.totalRamMb} MB")
                    DiagnosticsRow("Free Storage", String.format("%.1f GB", diagnostics.freeStorageGb))
                    DiagnosticsRow(
                        "QEMU Binary",
                        if (diagnostics.qemuBinaryReady) "Installed" else "Missing (run scripts/)",
                        if (diagnostics.qemuBinaryReady) RunningGreen else ErrorRed
                    )
                    DiagnosticsRow(
                        "Alpine Base Image",
                        if (diagnostics.guestImageReady) "Ready" else "Missing (run scripts/)",
                        if (diagnostics.guestImageReady) RunningGreen else ErrorRed
                    )
                }
            }
        }
    }
}
