package dev.pocketdock.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.BackupInfo
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.TailscaleStatus
import dev.pocketdock.data.model.ThemePalette
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.model.WakePolicy
import dev.pocketdock.service.PocketDockTileService
import dev.pocketdock.ui.components.SectionCard
import dev.pocketdock.ui.components.SectionHeader
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.components.SharpCardShape
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.RunningGreen
import dev.pocketdock.ui.theme.StartingAmber
import dev.pocketdock.ui.theme.TermBg
import dev.pocketdock.ui.theme.TermText
import dev.pocketdock.ui.theme.paletteSwatch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    config: VmConfig,
    deviceRamMb: Long,
    serialLogs: List<String>,
    backupInfo: BackupInfo,
    portRules: List<PortForwardRule>,
    tailscaleStatus: TailscaleStatus,
    tailscaleBusy: Boolean,
    vmRunning: Boolean,
    onRefreshTailscale: () -> Unit,
    onInstallTailscale: () -> Unit,
    onStartTailscaleDaemon: () -> Unit,
    onStopTailscaleDaemon: () -> Unit,
    onLoginTailscale: (authKey: String) -> Unit,
    onEnableTailscaleFunnel: (port: Int) -> Unit,
    onDisableTailscaleFunnel: () -> Unit,
    onLogoutTailscale: () -> Unit,
    onBackupToDrive: (android.net.Uri, includeWorkspace: Boolean) -> Unit,
    onRestoreFromDrive: (android.net.Uri) -> Unit,
    onSaveConfig: (VmConfig) -> Unit,
    onClearSerialLogs: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val maxVmRam = ((deviceRamMb * 0.6).roundToInt()).coerceIn(1024, 6144)
    var showSerialLogs by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var oemExpanded by remember { mutableStateOf(false) }
    var includeWorkspaceBackup by remember { mutableStateOf(true) }
    var tsAuthKey by remember { mutableStateOf("") }
    var tsPortText by remember(tailscaleStatus.funnelPort) {
        mutableStateOf(
            tailscaleStatus.funnelPort?.toString()
                ?: portRules.firstOrNull { it.enabled }?.hostPort?.toString()
                ?: "8090"
        )
    }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) onBackupToDrive(uri, includeWorkspaceBackup)
    }
    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onRestoreFromDrive(uri)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionHeader("VM Resources")
            SectionCard {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("vCPU Cores", style = MaterialTheme.typography.titleSmall)
                        Text("${config.vcpus}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = config.vcpus.toFloat(),
                        onValueChange = { onSaveConfig(config.copy(vcpus = it.roundToInt())) },
                        valueRange = 1f..4f,
                        steps = 2
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Guest RAM", style = MaterialTheme.typography.titleSmall)
                        Text("${config.ramMb} MB / ${maxVmRam} MB max", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = config.ramMb.toFloat().coerceIn(512f, maxVmRam.toFloat()),
                        onValueChange = {
                            val snapped = ((it / 256f).roundToInt() * 256).coerceIn(512, maxVmRam)
                            onSaveConfig(config.copy(ramMb = snapped))
                        },
                        valueRange = 512f..maxVmRam.toFloat()
                    )
                }
            }
        }

        item {
            SectionHeader("Background & Quick Settings")
            SectionCard {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Quick Settings Tile action (Android 13+)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("Quick Settings Tile", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Toggle PocketDock next to Wi-Fi & Bluetooth.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = { PocketDockTileService.requestPinTile(context, onShowMessage) },
                            shape = SharpBadgeShape,
                            modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                        ) {
                            Text("Add Tile", style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Text("WakeLock & WifiLock", style = MaterialTheme.typography.titleSmall)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            WakePolicy.ALWAYS to "Always",
                            WakePolicy.CHARGING_ONLY to "Charging",
                            WakePolicy.OFF to "Off"
                        ).forEach { (policy, label) ->
                            val selected = config.wakePolicy == policy
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clip(SharpBadgeShape)
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                    )
                                    .border(
                                        1.dp,
                                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                        SharpBadgeShape
                                    )
                                    .clickable { onSaveConfig(config.copy(wakePolicy = policy)) }
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    SettingsToggleRow(
                        title = "Auto-start on Boot",
                        subtitle = "Starts silently when allowed, or shows a 1-tap prompt on Android 15+.",
                        checked = config.autoStartOnBoot,
                        onCheckedChange = { onSaveConfig(config.copy(autoStartOnBoot = it)) }
                    )
                }
            }
        }

        item {
            SectionHeader("Appearance")
            SectionCard {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsToggleRow(
                        title = "AMOLED Pure Black",
                        subtitle = null,
                        checked = config.amoledDark,
                        onCheckedChange = { onSaveConfig(config.copy(amoledDark = it)) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SettingsToggleRow(
                        title = "Dynamic Color (Wallpaper)",
                        subtitle = "Off keeps crisp dark slate + border contrast.",
                        checked = config.dynamicColor,
                        onCheckedChange = { onSaveConfig(config.copy(dynamicColor = it)) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("Accent Palette", style = MaterialTheme.typography.titleSmall)
                    // Equal-width single-line buttons so "Violet" never wraps vertically!
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ThemePalette.entries.forEach { pal ->
                            val selected = !config.dynamicColor && config.palette == pal
                            val swatch = paletteSwatch(pal)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clip(SharpBadgeShape)
                                    .background(if (selected) swatch.copy(alpha = 0.16f) else Color.Transparent)
                                    .border(
                                        1.dp,
                                        if (selected) swatch else MaterialTheme.colorScheme.outlineVariant,
                                        SharpBadgeShape
                                    )
                                    .clickable { onSaveConfig(config.copy(palette = pal, dynamicColor = false)) }
                                    .padding(horizontal = 4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(SharpBadgeShape)
                                        .background(swatch)
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = pal.name.lowercase().replaceFirstChar(Char::uppercase),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (selected) swatch else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionHeader("Tailscale Funnel (HTTPS)") {
                if (vmRunning) {
                    TextButton(
                        onClick = onRefreshTailscale,
                        enabled = !tailscaleBusy,
                        shape = SharpBadgeShape,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(if (tailscaleBusy) "Checking…" else "Recheck", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            SectionCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val tsColor = when {
                        !vmRunning -> MaterialTheme.colorScheme.secondary
                        tailscaleStatus.isFunnelActive -> RunningGreen
                        tailscaleStatus.isConnected -> MaterialTheme.colorScheme.primary
                        tailscaleStatus.backendState.equals("NeedsLogin", true) -> StartingAmber
                        !tailscaleStatus.installed -> MaterialTheme.colorScheme.secondary
                        else -> ErrorRed
                    }
                    val tsLabel = when {
                        !vmRunning -> "VM OFF"
                        tailscaleStatus.isFunnelActive -> "HTTPS LIVE"
                        tailscaleStatus.isConnected -> "CONNECTED"
                        tailscaleStatus.backendState.equals("NeedsLogin", true) -> "LOGIN NEEDED"
                        tailscaleStatus.daemonRunning -> tailscaleStatus.backendState.uppercase()
                        tailscaleStatus.installed -> "STOPPED"
                        tailscaleStatus.checked -> "NOT INSTALLED"
                        else -> "UNCHECKED"
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, tint = tsColor, modifier = Modifier.size(16.dp))
                            Column {
                                Text("Public HTTPS via Tailscale", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = if (!vmRunning) {
                                        "Start the host VM to manage Tailscale Funnel."
                                    } else {
                                        tailscaleStatus.message.ifBlank { "Expose local ports over valid HTTPS." }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        StatusPill(label = tsLabel, color = tsColor)
                    }

                    if (vmRunning) {
                        if (tailscaleStatus.version.isNotBlank()) {
                            Text(
                                text = "Version ${tailscaleStatus.version}" +
                                    if (tailscaleStatus.dnsName.isNotBlank()) " · ${tailscaleStatus.dnsName}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (!tailscaleStatus.installed) {
                            Button(
                                onClick = onInstallTailscale,
                                enabled = !tailscaleBusy,
                                shape = SharpBadgeShape,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Install Tailscale (ARM64)")
                            }
                        } else if (!tailscaleStatus.daemonRunning) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = onStartTailscaleDaemon,
                                    enabled = !tailscaleBusy,
                                    shape = SharpBadgeShape,
                                    modifier = Modifier.weight(1f)
                                ) { Text("Start Daemon") }
                                OutlinedButton(
                                    onClick = onRefreshTailscale,
                                    enabled = !tailscaleBusy,
                                    shape = SharpBadgeShape
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(16.dp))
                                }
                            }
                        } else if (!tailscaleStatus.isConnected) {
                            OutlinedTextField(
                                value = tsAuthKey,
                                onValueChange = { tsAuthKey = it },
                                label = { Text("Auth Key (optional)") },
                                placeholder = { Text("tskey-auth-… (leave empty for browser link)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                shape = SharpBadgeShape,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        onLoginTailscale(tsAuthKey)
                                        tsAuthKey = ""
                                    },
                                    enabled = !tailscaleBusy,
                                    shape = SharpBadgeShape,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (tsAuthKey.isNotBlank()) "Connect with Key" else "Get Login Link")
                                }
                                OutlinedButton(
                                    onClick = onStopTailscaleDaemon,
                                    enabled = !tailscaleBusy,
                                    shape = SharpBadgeShape
                                ) { Text("Stop") }
                            }
                            if (tailscaleStatus.authUrl.isNotBlank()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(SharpBadgeShape)
                                        .background(TermBg)
                                        .border(1.dp, StartingAmber.copy(alpha = 0.5f), SharpBadgeShape)
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = tailscaleStatus.authUrl,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = StartingAmber,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(tailscaleStatus.authUrl))
                                            onShowMessage("Copied Tailscale login URL")
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy link", modifier = Modifier.size(14.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            runCatching {
                                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(tailscaleStatus.authUrl)))
                                            }.onFailure { onShowMessage("Could not open browser") }
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Default.OpenInNew, contentDescription = "Open login", modifier = Modifier.size(14.dp))
                                    }
                                }
                            }
                        } else {
                            // Connected: port picker + Funnel controls
                            val candidatePorts = remember(portRules) {
                                (portRules.filter { it.enabled }.map { it.hostPort } + listOf(8090))
                                    .distinct()
                            }
                            if (candidatePorts.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    candidatePorts.forEach { port ->
                                        val selected = tsPortText == port.toString()
                                        Box(
                                            modifier = Modifier
                                                .clip(SharpBadgeShape)
                                                .background(
                                                    if (selected) MaterialTheme.colorScheme.primaryContainer
                                                    else Color.Transparent
                                                )
                                                .border(
                                                    1.dp,
                                                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                                    SharpBadgeShape
                                                )
                                                .clickable { tsPortText = port.toString() }
                                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                ":$port",
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.sp,
                                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = tsPortText,
                                onValueChange = { tsPortText = it.filter(Char::isDigit).take(5) },
                                label = { Text("Local Port to Expose via HTTPS") },
                                singleLine = true,
                                shape = SharpBadgeShape,
                                modifier = Modifier.fillMaxWidth()
                            )

                            val parsedPort = tsPortText.toIntOrNull()
                            val portValid = parsedPort != null && parsedPort in 1..65535
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = { if (parsedPort != null) onEnableTailscaleFunnel(parsedPort) },
                                    enabled = !tailscaleBusy && portValid,
                                    shape = SharpBadgeShape,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (tailscaleStatus.isFunnelActive) "Update Funnel" else "Enable Funnel")
                                }
                                if (tailscaleStatus.isFunnelActive) {
                                    OutlinedButton(
                                        onClick = onDisableTailscaleFunnel,
                                        enabled = !tailscaleBusy,
                                        shape = SharpBadgeShape
                                    ) { Text("Disable") }
                                }
                            }

                            if (tailscaleStatus.isFunnelActive) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(SharpBadgeShape)
                                        .background(TermBg)
                                        .border(1.dp, RunningGreen.copy(alpha = 0.55f), SharpBadgeShape)
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = tailscaleStatus.funnelUrl +
                                            (tailscaleStatus.funnelPort?.let { " → :$it" } ?: ""),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.5.sp,
                                        color = RunningGreen,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(tailscaleStatus.funnelUrl))
                                            onShowMessage("Copied ${tailscaleStatus.funnelUrl}")
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy HTTPS URL", modifier = Modifier.size(14.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            runCatching {
                                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(tailscaleStatus.funnelUrl)))
                                            }.onFailure { onShowMessage("Could not open browser") }
                                        },
                                        modifier = Modifier.size(26.dp)
                                    ) {
                                        Icon(Icons.Default.OpenInNew, contentDescription = "Open HTTPS URL", modifier = Modifier.size(14.dp))
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                TextButton(
                                    onClick = onStopTailscaleDaemon,
                                    enabled = !tailscaleBusy,
                                    shape = SharpBadgeShape,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) { Text("Stop Daemon", style = MaterialTheme.typography.bodySmall) }
                                TextButton(
                                    onClick = onLogoutTailscale,
                                    enabled = !tailscaleBusy,
                                    shape = SharpBadgeShape,
                                    colors = ButtonDefaults.textButtonColors(contentColor = ErrorRed),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) { Text("Log Out", style = MaterialTheme.typography.bodySmall) }
                            }
                        }

                        Text(
                            text = "Enable MagicDNS, HTTPS Certificates, and Funnel once in your Tailscale Admin Console.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item {
            SectionHeader("Google Drive Backup")
            SectionCard {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsToggleRow(
                        title = "Include Workspace Scripts",
                        subtitle = if (vmRunning) {
                            "Saves config, port rules, Compose stacks, terminal history & /workspace text scripts (skips container volumes/DBs, images, .session, .db)."
                        } else {
                            "VM is stopped — saves app config, port rules & terminal history only. Start Host to include stacks & scripts."
                        },
                        checked = includeWorkspaceBackup,
                        onCheckedChange = { includeWorkspaceBackup = it }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val lastText = remember(backupInfo.lastBackupAtMs, backupInfo.lastBackupName) {
                        if (backupInfo.lastBackupAtMs <= 0L) {
                            "Never backed up"
                        } else {
                            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                            val ts = fmt.format(Date(backupInfo.lastBackupAtMs))
                            if (backupInfo.lastBackupName.isNotBlank()) "$ts · ${backupInfo.lastBackupName}" else ts
                        }
                    }
                    Text(
                        text = "Last backup: $lastText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                backupLauncher.launch("pocketdock-backup-$stamp.zip")
                            },
                            shape = SharpBadgeShape,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Backup to Drive", maxLines = 1, softWrap = false, fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                            },
                            shape = SharpBadgeShape,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Restore", maxLines = 1, softWrap = false, fontSize = 11.sp)
                        }
                    }
                    Text(
                        text = "Pick Google Drive in the system file picker to save or restore directly — no OAuth setup needed.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            SectionHeader("System")
            SectionCard {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { oemExpanded = !oemExpanded }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("OEM Battery Saver Tips", style = MaterialTheme.typography.titleSmall)
                        Icon(
                            if (oemExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (oemExpanded) {
                        Column(
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text("Samsung: Battery → Never sleeping apps", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Xiaomi: Battery saver → No restrictions + Autostart", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("OnePlus/Oppo: Allow background activity + Lock", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Pixel: App info → Battery → Unrestricted", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSerialLogs = true }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("QEMU Serial Boot Logs", style = MaterialTheme.typography.titleSmall)
                        Text("${serialLogs.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showLicenses = true }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Open Source Licenses", style = MaterialTheme.typography.titleSmall)
                        Text("GPLv2 / Apache", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    if (showSerialLogs) {
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { showSerialLogs = false },
            shape = SharpCardShape,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("QEMU Serial Logs", style = MaterialTheme.typography.titleMedium)
                    TextButton(
                        enabled = serialLogs.isNotEmpty(),
                        onClick = {
                            clipboard.setText(AnnotatedString(serialLogs.joinToString("\n")))
                            onShowMessage("Copied ${serialLogs.size} log lines")
                        },
                        shape = SharpBadgeShape,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("Copy All", style = MaterialTheme.typography.bodySmall) }
                }
            },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 360.dp)
                        .clip(SharpBadgeShape)
                        .background(TermBg)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                        .padding(10.dp)
                ) {
                    if (serialLogs.isEmpty()) {
                        Text("No boot logs recorded yet.", color = Color(0xFF8B949E), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    } else {
                        LazyColumn {
                            items(serialLogs) { line ->
                                Text(line, color = TermText, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                            }
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = onClearSerialLogs, shape = SharpBadgeShape) { Text("Clear") } },
            confirmButton = { TextButton(onClick = { showSerialLogs = false }, shape = SharpBadgeShape) { Text("Close") } }
        )
    }

    if (showLicenses) {
        AlertDialog(
            onDismissRequest = { showLicenses = false },
            shape = SharpCardShape,
            title = { Text("Open Source Licenses", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "PocketDock runs QEMU (GPLv2) as a separate OS process.\n\n" +
                        "• QEMU — GPLv2 (scripts/build_qemu_android.sh)\n" +
                        "• Alpine Linux & Linux Kernel — GPLv2 / ISC / MIT\n" +
                        "• Docker Engine / Compose — Apache 2.0\n" +
                        "• UI inspired by Droidspaces-OSS (GPLv3)\n" +
                        "• OkHttp, Kotlinx, Compose — Apache 2.0",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = { TextButton(onClick = { showLicenses = false }, shape = SharpBadgeShape) { Text("Close") } }
        )
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
