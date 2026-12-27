package dev.pocketdock.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.pocketdock.data.model.AppTemplate
import dev.pocketdock.templates.BuiltInTemplates
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.LanOrange
import dev.pocketdock.ui.theme.RunningGreen
import dev.pocketdock.ui.theme.StartingAmber

@Composable
fun TemplatesScreen(
    vmRunning: Boolean,
    deviceRamMb: Long,
    getSavedSecret: (templateId: String, key: String) -> String,
    onDeployTemplate: (AppTemplate, Map<String, String>, exposeLan: Boolean) -> Unit
) {
    var category by remember { mutableStateOf("All") }
    var selected by remember { mutableStateOf<AppTemplate?>(null) }

    val categories = listOf("All", "Backend", "Runtime", "Database", "Ingress")
    val templates = remember(category) {
        if (category == "All") BuiltInTemplates.all
        else BuiltInTemplates.all.filter { it.category.equals(category, ignoreCase = true) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                categories.forEach { cat ->
                    FilterChip(
                        selected = category == cat,
                        onClick = { category = cat },
                        label = { Text(cat) }
                    )
                }
            }
        }

        items(templates, key = { it.id }) { tpl ->
            val heavyForDevice = deviceRamMb in 1..5500 && tpl.ramEstimateMb >= 1000
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(tpl.name, style = MaterialTheme.typography.titleMedium)
                        StatusPill(
                            label = tpl.category,
                            color = if (tpl.isIngress) LanOrange else MaterialTheme.colorScheme.primary,
                            showDot = false
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        tpl.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusPill(
                            label = "~${tpl.ramEstimateMb} MB RAM",
                            color = if (heavyForDevice) StartingAmber else RunningGreen,
                            showDot = false
                        )
                        StatusPill(
                            label = "~${tpl.diskEstimateMb} MB disk",
                            color = MaterialTheme.colorScheme.secondary,
                            showDot = false
                        )
                        if (tpl.defaultPorts.isNotEmpty()) {
                            StatusPill(
                                label = tpl.defaultPorts.joinToString(",") { ":${it.second}" },
                                color = MaterialTheme.colorScheme.primary,
                                showDot = false
                            )
                        }
                    }
                    if (tpl.notes.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            tpl.notes,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (heavyForDevice) StartingAmber else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { selected = tpl },
                        enabled = vmRunning,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (vmRunning) "Configure & Deploy" else "Start Host VM First")
                    }
                }
            }
        }
    }

    selected?.let { tpl ->
        val secretValues = remember(tpl.id) {
            mutableStateMapOf<String, String>().apply {
                tpl.secretFields.forEach { spec ->
                    put(spec.key, getSavedSecret(tpl.id, spec.key))
                }
            }
        }
        var exposeLan by remember(tpl.id) { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Deploy ${tpl.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tpl.description, style = MaterialTheme.typography.bodySmall)
                    tpl.secretFields.forEach { spec ->
                        OutlinedTextField(
                            value = secretValues[spec.key].orEmpty(),
                            onValueChange = { secretValues[spec.key] = it },
                            label = { Text(spec.label) },
                            placeholder = { Text(spec.hint) },
                            singleLine = true,
                            visualTransformation = if (spec.secret) PasswordVisualTransformation() else VisualTransformation.None,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (tpl.defaultPorts.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = exposeLan, onCheckedChange = { exposeLan = it })
                            Text(
                                "Expose ports on LAN (0.0.0.0) instead of localhost only",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val map = secretValues.toMap()
                    val expose = exposeLan
                    selected = null
                    onDeployTemplate(tpl, map, expose)
                }) {
                    Text("Deploy Stack")
                }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text("Cancel") }
            }
        )
    }
}
