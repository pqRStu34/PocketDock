package dev.pocketdock.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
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
import dev.pocketdock.data.model.RuntimeProbeItem
import dev.pocketdock.data.model.TailscaleStatus
import dev.pocketdock.data.model.VmPhase
import dev.pocketdock.data.model.VmRuntimeState
import dev.pocketdock.ui.components.DiagnosticsRow
import dev.pocketdock.ui.components.MetricMeter
import dev.pocketdock.ui.components.SectionCard
import dev.pocketdock.ui.components.SectionHeader
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.components.SharpCardShape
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
    runtimeProbes: List<RuntimeProbeItem>,
    runtimeProbing: Boolean,
    tailscaleStatus: TailscaleStatus,
    onRefreshRuntimes: () -> Unit,
    onStartHost: () -> Unit,
    onStopHost: () -> Unit,
    onRestartHost: () -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onOpenContainers: () -> Unit,
    onOpenTerminal: () -> Unit,
    onShowMessage: (String) -> Unit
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
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Host Engine status card
        item {
            SectionCard {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Docker Host Engine", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                            StatusPill(label = "Docker ${vmState.dockerVersion}", color = MaterialTheme.colorScheme.secondary, showDot = false)
                        }
                        if (vmState.phase == VmPhase.RUNNING) {
                            StatusPill(label = "Up ${formatUptime(vmState.uptimeSec)}", color = RunningGreen, showDot = false)
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        when (vmState.phase) {
                            VmPhase.ASSETS_MISSING -> {
                                Button(
                                    onClick = onOpenTerminal,
                                    shape = SharpBadgeShape,
                                    colors = ButtonDefaults.buttonColors(containerColor = StartingAmber),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f).height(36.dp)
                                ) {
                                    Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Open Terminal", style = MaterialTheme.typography.titleSmall)
                                }
                                OutlinedButton(
                                    onClick = { showSetupDialog = true },
                                    shape = SharpBadgeShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.height(36.dp)
                                ) {
                                    Text("Setup Info", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                            VmPhase.STOPPED, VmPhase.ERROR -> {
                                Button(
                                    onClick = onStartHost,
                                    shape = SharpBadgeShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f).height(36.dp)
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Start Host", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                            else -> {
                                Button(
                                    onClick = onStopHost,
                                    shape = SharpBadgeShape,
                                    colors = ButtonDefaults.buttonColors(containerColor = ErrorRed),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f).height(36.dp)
                                ) {
                                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Stop", style = MaterialTheme.typography.titleSmall)
                                }
                                OutlinedButton(
                                    onClick = onRestartHost,
                                    shape = SharpBadgeShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f).height(36.dp)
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

        // 2. Quick tiles
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SectionCard(onClick = onOpenContainers, modifier = Modifier.weight(1f)) {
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
                SectionCard(
                    onClick = {
                        clipboard.setText(AnnotatedString(ipText))
                        onShowMessage("Copied IP $ipText")
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("NETWORK IP", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(2.dp))
                        Text(ipText, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Tap to copy", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // 3. Guest Telemetry (only while running)
        if (vmState.phase == VmPhase.RUNNING) {
            item {
                SectionHeader("Guest Telemetry")
                SectionCard {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricMeter("CPU Usage", String.format("%.1f%%", vmState.cpuPercent), (vmState.cpuPercent / 100.0).toFloat())
                        MetricMeter(
                            "Guest Memory",
                            "${formatBytes(vmState.memUsedBytes)} / ${formatBytes(vmState.memTotalBytes)}",
                            if (vmState.memTotalBytes > 0) vmState.memUsedBytes.toFloat() / vmState.memTotalBytes else 0f
                        )
                        MetricMeter(
                            "Docker Disk",
                            "${formatBytes(vmState.diskUsedBytes)} / ${formatBytes(vmState.diskTotalBytes)}",
                            if (vmState.diskTotalBytes > 0) vmState.diskUsedBytes.toFloat() / vmState.diskTotalBytes else 0f,
                            color = StartingAmber
                        )
                    }
                }
            }
        }

        // 3b. Read-only Runtime Observability (no install buttons — pure availability check)
        item {
            SectionHeader("Available Runtimes") {
                if (vmState.phase == VmPhase.RUNNING) {
                    TextButton(
                        onClick = onRefreshRuntimes,
                        enabled = !runtimeProbing,
                        shape = SharpBadgeShape,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(if (runtimeProbing) "Checking…" else "Recheck", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            SectionCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    when {
                        vmState.phase != VmPhase.RUNNING -> {
                            Text(
                                "VM stopped — start the host to inspect available runtimes.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        runtimeProbes.isEmpty() -> {
                            Text(
                                if (runtimeProbing) "Checking installed runtimes…" else "Tap Recheck to inspect installed runtimes.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        else -> {
                            runtimeProbes.forEachIndexed { idx, item ->
                                if (idx > 0) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 5.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            item.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (item.available && item.version.isNotBlank()) {
                                            Text(
                                                item.version,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    StatusPill(
                                        label = if (item.available) "Available" else "Missing",
                                        color = if (item.available) RunningGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                        showDot = item.available
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Exposed Endpoints (includes active Tailscale Funnel HTTPS URL)
        if (activeEndpoints.isNotEmpty() || tailscaleStatus.isFunnelActive) {
            item { SectionHeader("Exposed Endpoints") }
            if (tailscaleStatus.isFunnelActive) {
                item {
                    SectionCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Tailscale Funnel", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = tailscaleStatus.funnelUrl + (tailscaleStatus.funnelPort?.let { " → :$it" } ?: ""),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = RunningGreen,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            StatusPill(label = "HTTPS", color = RunningGreen, showDot = true)
                            TextButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(tailscaleStatus.funnelUrl))
                                    onShowMessage("Copied ${tailscaleStatus.funnelUrl}")
                                },
                                shape = SharpBadgeShape,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text("Copy", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            items(activeEndpoints, key = { it.id }) { rule ->
                val url = rule.url(vmState.wifiIp)
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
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
                                onShowMessage("Copied $url")
                            },
                            shape = SharpBadgeShape,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Copy", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // 5. Background Persistence (Quick Settings Tile lives in Settings)
        item {
            SectionHeader("Background Health")
            SectionCard {
                Column(modifier = Modifier.padding(12.dp)) {
                    DiagnosticsRow(
                        "Notifications",
                        if (diagnostics.notificationsGranted) "Silent (minimal)" else "Action needed",
                        if (diagnostics.notificationsGranted) RunningGreen else StartingAmber
                    )
                    if (!diagnostics.notificationsGranted) {
                        TextButton(
                            onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                            shape = SharpBadgeShape,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) { Text("Allow Service Channel", style = MaterialTheme.typography.bodySmall) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow(
                        "Battery Optimization",
                        if (diagnostics.batteryOptimizationIgnored) "Unrestricted" else "Restricted",
                        if (diagnostics.batteryOptimizationIgnored) RunningGreen else StartingAmber
                    )
                    if (!diagnostics.batteryOptimizationIgnored) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                                    )
                                }
                            },
                            shape = SharpBadgeShape,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) { Text("Set Unrestricted", style = MaterialTheme.typography.bodySmall) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow(
                        "Thermal Status",
                        vmState.thermalStatus,
                        if (vmState.thermalStatus == "Normal" || vmState.thermalStatus == "Warm") RunningGreen else ErrorRed
                    )
                }
            }
        }

        // 6. Device Diagnostics
        item {
            SectionHeader("Device Diagnostics") {
                TextButton(
                    onClick = onRefreshDiagnostics,
                    shape = SharpBadgeShape,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Recheck", style = MaterialTheme.typography.bodySmall) }
            }
            SectionCard {
                Column(modifier = Modifier.padding(12.dp)) {
                    DiagnosticsRow("Android", "${diagnostics.androidVersion} (API ${diagnostics.apiLevel})")
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow("Host Kernel", diagnostics.kernelVersion)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow("Guest Kernel", vmState.guestKernel.ifBlank { "VM stopped" })
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow("ABIs", diagnostics.supportedAbis)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow("RAM", "${diagnostics.totalRamMb} MB")
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow("Free Storage", String.format("%.1f GB", diagnostics.freeStorageGb))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsRow(
                        "QEMU Binary",
                        if (diagnostics.qemuBinaryReady) "Installed" else "Missing",
                        if (diagnostics.qemuBinaryReady) RunningGreen else ErrorRed
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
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
            shape = SharpCardShape,
            title = { Text("Runtime Setup", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Android 13+ (targetSdk 35) keeps Google Play Protect clean. Bundle QEMU in jniLibs/arm64-v8a/, and download or update the Alpine VM image anytime in Terminal:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "pocketdock status\npocketdock download image <url>\npocketdock start",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "QEMU=${if (diagnostics.qemuBinaryReady) "OK" else "MISSING"}  IMAGE=${if (diagnostics.guestImageReady) "OK" else "MISSING"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = ErrorRed
                    )
                }
            },
            dismissButton = { TextButton(onClick = { showSetupDialog = false }, shape = SharpBadgeShape) { Text("Close") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSetupDialog = false
                        onOpenTerminal()
                    },
                    shape = SharpBadgeShape
                ) { Text("Open Terminal") }
            }
        )
    }
}
