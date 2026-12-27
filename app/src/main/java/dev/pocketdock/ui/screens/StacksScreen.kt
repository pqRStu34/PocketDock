package dev.pocketdock.ui.screens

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.StackSummary
import dev.pocketdock.templates.ComposePortParser
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import kotlinx.coroutines.launch

@Composable
fun StacksScreen(
    vmRunning: Boolean,
    stacks: List<StackSummary>,
    onLoadDetail: suspend (String) -> StackSummary?,
    onSaveAndDeploy: (name: String, yaml: String, env: String, priority: Int) -> Unit,
    onAction: (name: String, action: String) -> Unit,
    onDelete: (name: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editorVisible by remember { mutableStateOf(false) }
    var editName by remember { mutableStateOf("my-stack") }
    var editYaml by remember { mutableStateOf(DEFAULT_COMPOSE_SNIPPET) }
    var editEnv by remember { mutableStateOf("") }
    var editPriority by remember { mutableStateOf("50") }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()?.let { editYaml = it }
        }
    }

    Scaffold(
        floatingActionButton = {
            if (vmRunning) {
                FloatingActionButton(
                    onClick = {
                        editName = "my-stack"
                        editYaml = DEFAULT_COMPOSE_SNIPPET
                        editEnv = ""
                        editPriority = "50"
                        editorVisible = true
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Import Compose Stack")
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
            if (!vmRunning) {
                item {
                    Card(
                        shape = RoundedCornerShape(6.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Text(
                            "Start the Docker Host Engine to import and deploy docker-compose.yml stacks.",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else if (stacks.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(6.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Text(
                            "No Compose stacks yet. Tap + to paste or import a docker-compose.yml file.",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(stacks, key = { it.name }) { stack ->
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
                                Text(stack.name, style = MaterialTheme.typography.titleMedium)
                                StatusPill(
                                    label = "Priority ${stack.bootPriority}",
                                    color = MaterialTheme.colorScheme.primary,
                                    showDot = false
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Button(onClick = { onAction(stack.name, "up") }, shape = RoundedCornerShape(6.dp)) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Up")
                                }
                                OutlinedButton(onClick = { onAction(stack.name, "down") }, shape = RoundedCornerShape(6.dp)) {
                                    Icon(Icons.Default.Stop, contentDescription = null)
                                    Text("Down")
                                }
                                IconButton(onClick = { onAction(stack.name, "restart") }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Restart stack")
                                }
                                IconButton(onClick = {
                                    scope.launch {
                                        val detail = onLoadDetail(stack.name)
                                        editName = stack.name
                                        editYaml = detail?.composeYaml ?: ""
                                        editEnv = detail?.envContent ?: ""
                                        editPriority = stack.bootPriority.toString()
                                        editorVisible = true
                                    }
                                }) {
                                    Icon(Icons.Default.Edit, contentDescription = "Edit stack")
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = { onDelete(stack.name) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete stack", tint = ErrorRed)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (editorVisible) {
        ComposeEditorDialog(
            name = editName,
            yaml = editYaml,
            env = editEnv,
            priority = editPriority,
            onNameChange = { editName = it },
            onYamlChange = { editYaml = it },
            onEnvChange = { editEnv = it },
            onPriorityChange = { editPriority = it.filter(Char::isDigit) },
            onPickFile = { filePicker.launch(arrayOf("*/*")) },
            onDismiss = { editorVisible = false },
            onDeploy = {
                editorVisible = false
                onSaveAndDeploy(editName, editYaml, editEnv, editPriority.toIntOrNull() ?: 50)
            }
        )
    }
}

@Composable
private fun ComposeEditorDialog(
    name: String,
    yaml: String,
    env: String,
    priority: String,
    onNameChange: (String) -> Unit,
    onYamlChange: (String) -> Unit,
    onEnvChange: (String) -> Unit,
    onPriorityChange: (String) -> Unit,
    onPickFile: () -> Unit,
    onDismiss: () -> Unit,
    onDeploy: () -> Unit
) {
    val detectedPorts = remember(yaml) {
        runCatching { ComposePortParser.detectPorts(yaml) }.getOrDefault(emptyList())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(6.dp),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Compose Stack")
                TextButton(onClick = onPickFile, shape = RoundedCornerShape(4.dp)) {
                    Icon(Icons.Default.FileOpen, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Import File")
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(value = name, onValueChange = onNameChange, label = { Text("Stack Name") }, singleLine = true, modifier = Modifier.weight(2f))
                    OutlinedTextField(value = priority, onValueChange = onPriorityChange, label = { Text("Boot #") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(
                    value = yaml,
                    onValueChange = onYamlChange,
                    label = { Text("docker-compose.yml") },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    minLines = 8,
                    maxLines = 14,
                    modifier = Modifier.fillMaxWidth()
                )
                if (detectedPorts.isNotEmpty()) {
                    val summary = detectedPorts.joinToString(", ") {
                        if (it.remappedFromPrivileged) ":${it.hostPort}→:${it.suggestedHostPort} (safe)"
                        else ":${it.suggestedHostPort}"
                    }
                    Text(
                        "Detected ports (auto-forwarded localhost): $summary",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                OutlinedTextField(
                    value = env,
                    onValueChange = onEnvChange,
                    label = { Text(".env variables (optional)") },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = onDeploy, shape = RoundedCornerShape(6.dp)) { Text("Save & Up") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = RoundedCornerShape(4.dp)) { Text("Cancel") }
        }
    )
}

private val DEFAULT_COMPOSE_SNIPPET = """
services:
  app:
    image: node:22-alpine
    restart: unless-stopped
    ports:
      - "3000:3000"
    command: ["node", "-e", "require('http').createServer((_,r)=>r.end('Hello from PocketDock')).listen(3000)"]
""".trimIndent()
