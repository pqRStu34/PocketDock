package dev.pocketdock.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.ThemePalette
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.model.WakePolicy
import dev.pocketdock.ui.components.SectionHeader
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    config: VmConfig,
    deviceRamMb: Long,
    serialLogs: List<String>,
    onSaveConfig: (VmConfig) -> Unit,
    onClearSerialLogs: () -> Unit
) {
    val maxVmRam = ((deviceRamMb * 0.6).roundToInt()).coerceIn(1024, 6144)
    var showSerialLogs by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionHeader("VM Resources")
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("vCPU Cores: ${config.vcpus}", style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = config.vcpus.toFloat(),
                        onValueChange = { onSaveConfig(config.copy(vcpus = it.roundToInt())) },
                        valueRange = 1f..4f,
                        steps = 2
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Guest RAM: ${config.ramMb} MB (safe max ${maxVmRam} MB)", style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = config.ramMb.toFloat().coerceIn(512f, maxVmRam.toFloat()),
                        onValueChange = {
                            val snapped = ((it / 256f).roundToInt() * 256).coerceIn(512, maxVmRam)
                            onSaveConfig(config.copy(ramMb = snapped))
                        },
                        valueRange = 512f..maxVmRam.toFloat()
                    )
                    Text(
                        "Tip: PocketBase & Node run well at 1024–1536 MB. Supabase Lite needs 2560+ MB.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            SectionHeader("Background Hosting")
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("WakeLock & WifiLock Policy", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        WakePolicy.entries.forEach { policy ->
                            FilterChip(
                                selected = config.wakePolicy == policy,
                                onClick = { onSaveConfig(config.copy(wakePolicy = policy)) },
                                label = {
                                    Text(
                                        when (policy) {
                                            WakePolicy.ALWAYS -> "Always"
                                            WakePolicy.CHARGING_ONLY -> "Charging"
                                            WakePolicy.OFF -> "Off"
                                        }
                                    )
                                }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-start on Boot", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "On Android 15+, posts a 1-tap resume notification if OS blocks silent FGS boot.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.autoStartOnBoot,
                            onCheckedChange = { onSaveConfig(config.copy(autoStartOnBoot = it)) }
                        )
                    }
                }
            }
        }

        // Droidspaces-inspired Appearance section
        item {
            SectionHeader("Appearance")
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("AMOLED Pure Black", style = MaterialTheme.typography.titleSmall)
                        Switch(
                            checked = config.amoledDark,
                            onCheckedChange = { onSaveConfig(config.copy(amoledDark = it)) }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Dynamic Material You Color", style = MaterialTheme.typography.titleSmall)
                        Switch(
                            checked = config.dynamicColor,
                            onCheckedChange = { onSaveConfig(config.copy(dynamicColor = it)) }
                        )
                    }
                    Text("Accent Palette", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ThemePalette.entries.forEach { pal ->
                            FilterChip(
                                selected = config.palette == pal,
                                onClick = { onSaveConfig(config.copy(palette = pal, dynamicColor = false)) },
                                label = { Text(pal.name.lowercase().replaceFirstChar(Char::uppercase)) }
                            )
                        }
                    }
                }
            }
        }

        item {
            SectionHeader("OEM Battery Saver Guide")
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Keep PocketDock running 24/7 on aggressive OEMs:", style = MaterialTheme.typography.titleSmall)
                    Text("• Samsung: Battery → Background usage limits → Never sleeping apps", style = MaterialTheme.typography.bodySmall)
                    Text("• Xiaomi / HyperOS: App info → Battery saver → No restrictions + Autostart", style = MaterialTheme.typography.bodySmall)
                    Text("• OnePlus / Oppo: Battery → Allow background activity + Lock in Recents", style = MaterialTheme.typography.bodySmall)
                    Text("• Pixel: App info → Battery → Unrestricted", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item {
            SectionHeader("Diagnostics & Legal")
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    TextButton(onClick = { showSerialLogs = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("View QEMU Serial Boot Logs (${serialLogs.size})")
                    }
                    TextButton(onClick = { showLicenses = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Open Source Licenses & GPLv2 Notice")
                    }
                }
            }
        }
    }

    if (showSerialLogs) {
        AlertDialog(
            onDismissRequest = { showSerialLogs = false },
            title = { Text("QEMU Serial Logs") },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 360.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF060A10))
                        .padding(10.dp)
                ) {
                    if (serialLogs.isEmpty()) {
                        Text("No boot logs recorded yet.", color = Color(0xFF64748B), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    } else {
                        LazyColumn {
                            items(serialLogs) { line ->
                                Text(line, color = Color(0xFFD5E1EE), fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onClearSerialLogs) { Text("Clear") }
            },
            confirmButton = {
                TextButton(onClick = { showSerialLogs = false }) { Text("Close") }
            }
        )
    }

    if (showLicenses) {
        AlertDialog(
            onDismissRequest = { showLicenses = false },
            title = { Text("Open Source Licenses") },
            text = {
                Text(
                    "PocketDock executes QEMU (qemu-system-aarch64) as a separate OS process.\n\n" +
                        "• QEMU — GNU General Public License v2.0 (see scripts/build_qemu_android.sh for source build instructions).\n" +
                        "• Alpine Linux & Linux Kernel — GPLv2 / ISC / MIT.\n" +
                        "• Docker Engine / Compose — Apache License 2.0.\n" +
                        "• UI inspired by ravindu644/Droidspaces-OSS (GPLv3).\n" +
                        "• OkHttp, Kotlinx Serialization, Jetpack Compose — Apache License 2.0.",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(onClick = { showLicenses = false }) { Text("Close") }
            }
        )
    }
}
