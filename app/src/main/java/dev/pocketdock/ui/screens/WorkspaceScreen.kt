package dev.pocketdock.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.WorkspaceEntry
import dev.pocketdock.data.model.WorkspaceJob
import dev.pocketdock.ui.components.SectionCard
import dev.pocketdock.ui.components.SectionHeader
import dev.pocketdock.ui.components.SharpBadgeShape
import dev.pocketdock.ui.components.SharpCardShape
import dev.pocketdock.ui.components.StatusPill
import dev.pocketdock.ui.theme.ErrorRed
import dev.pocketdock.ui.theme.RunningGreen
import dev.pocketdock.ui.theme.StartingAmber
import dev.pocketdock.ui.theme.TermBg
import dev.pocketdock.ui.theme.TermMuted
import dev.pocketdock.ui.theme.TermText
import kotlinx.coroutines.launch

@Composable
fun WorkspaceScreen(
    vmRunning: Boolean,
    currentPath: String,
    entries: List<WorkspaceEntry>,
    jobs: List<WorkspaceJob>,
    onRefresh: () -> Unit,
    onNavigate: (String) -> Unit,
    onCreateFolder: (String) -> Unit,
    onReadFile: suspend (String) -> Result<String>,
    onSaveFile: (path: String, content: String, runAfter: Boolean) -> Unit,
    onImportBatch: (folders: List<String>, files: List<Pair<String, String>>, skipped: List<String>) -> Unit,
    onDeleteEntry: (String) -> Unit,
    onRunFile: (String) -> Unit,
    onInstallRuntime: (String) -> Unit,
    onStartJob: (String) -> Unit,
    onStopJob: (String) -> Unit,
    onLoadJobLogs: suspend (id: String, tail: Int) -> Result<Pair<String, Boolean>>,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestPath by rememberUpdatedState(currentPath)

    var showNewFolder by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var editorOpen by remember { mutableStateOf(false) }
    var editorIsNew by remember { mutableStateOf(true) }
    var editorPath by remember { mutableStateOf("") }
    var editorContent by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var activeLogJob by remember { mutableStateOf<WorkspaceJob?>(null) }

    val importFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val collected = readMultipleDocuments(context, uris, latestPath)
                onImportBatch(emptyList(), collected.first, collected.second)
            }
        }
    }

    val importFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            scope.launch {
                val result = readDocumentTree(context, treeUri, latestPath)
                onImportBatch(result.folders, result.files, result.skipped)
            }
        }
    }

    LaunchedEffect(vmRunning) {
        if (vmRunning) {
            onRefresh()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (!vmRunning) {
            item {
                SectionCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "Host Engine Stopped",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Start the Docker Host Engine on Home to browse folders, upload scripts, install Python/Node/Go, and run bots or scrapers 24/7.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            return@LazyColumn
        }

        item {
            WorkspaceToolbarCard(
                currentPath = currentPath,
                onNavigate = onNavigate,
                onRefresh = onRefresh,
                onNewFolder = { showNewFolder = true },
                onNewFile = {
                    editorIsNew = true
                    editorPath = "bot.py"
                    editorContent = ""
                    editorOpen = true
                },
                onImport = { showImportDialog = true }
            )
        }

        item {
            SectionHeader(title = "Runtimes")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                RuntimeInstallButton(
                    label = "Python",
                    modifier = Modifier.weight(1f),
                    onClick = { onInstallRuntime("python") }
                )
                RuntimeInstallButton(
                    label = "Node",
                    modifier = Modifier.weight(1f),
                    onClick = { onInstallRuntime("node") }
                )
                RuntimeInstallButton(
                    label = "Go",
                    modifier = Modifier.weight(1f),
                    onClick = { onInstallRuntime("go") }
                )
            }
        }

        if (jobs.isNotEmpty()) {
            item {
                SectionHeader(
                    title = "Background Jobs (${jobs.size})"
                )
            }
            items(jobs, key = { it.id }) { job ->
                WorkspaceJobCard(
                    job = job,
                    onOpenLogs = { activeLogJob = job },
                    onStop = { onStopJob(job.id) }
                )
            }
        }

        item {
            SectionHeader(title = "Files (${entries.size})")
        }

        if (entries.isEmpty()) {
            item {
                SectionCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "Folder is empty",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Add or import .py, .js, .mjs, .go, .sh, requirements.txt, or package.json files. Use Run for one-shot commands or BG for 24/7 bots and scrapers.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(entries, key = { it.path }) { entry ->
                WorkspaceEntryRow(
                    entry = entry,
                    onOpen = {
                        if (entry.isDir) {
                            onNavigate(entry.path)
                        } else {
                            scope.launch {
                                onReadFile(entry.path)
                                    .onSuccess { content ->
                                        editorIsNew = false
                                        editorPath = entry.path
                                        editorContent = content
                                        editorOpen = true
                                    }
                                    .onFailure { err ->
                                        onShowMessage("Open failed: ${err.message}")
                                    }
                            }
                        }
                    },
                    onRun = { onRunFile(entry.path) },
                    onStartBg = { onStartJob(entry.path) },
                    onDelete = { pendingDelete = entry }
                )
            }
        }
    }

    if (showNewFolder) {
        NewFolderDialog(
            onDismiss = { showNewFolder = false },
            onCreate = { name ->
                showNewFolder = false
                onCreateFolder(name)
            }
        )
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            shape = SharpCardShape,
            title = { Text("Import into /${currentPath.ifBlank { "workspace" }}", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Choose multiple files or an entire folder (subfolders preserved). Binary files like .db/.session are skipped safely.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            showImportDialog = false
                            importFilesLauncher.launch(arrayOf("*/*"))
                        },
                        shape = SharpBadgeShape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import Multiple Files")
                    }
                    OutlinedButton(
                        onClick = {
                            showImportDialog = false
                            importFolderLauncher.launch(null)
                        },
                        shape = SharpBadgeShape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import Folder")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showImportDialog = false }, shape = SharpBadgeShape) {
                    Text("Cancel")
                }
            }
        )
    }

    if (editorOpen) {
        FileEditorDialog(
            isNew = editorIsNew,
            initialPath = editorPath,
            initialContent = editorContent,
            currentDir = currentPath,
            onDismiss = { editorOpen = false },
            onSave = { finalPath, content, runAfter ->
                editorOpen = false
                onSaveFile(finalPath, content, runAfter)
            }
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            shape = SharpCardShape,
            title = { Text(if (target.isDir) "Delete folder?" else "Delete file?") },
            text = {
                Text(
                    text = if (target.isDir) {
                        "Delete \"${target.path}\" and everything inside it?"
                    } else {
                        "Delete \"${target.path}\"?"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val path = target.path
                        pendingDelete = null
                        onDeleteEntry(path)
                    },
                    shape = SharpBadgeShape
                ) {
                    Text("Delete", color = ErrorRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }, shape = SharpBadgeShape) {
                    Text("Cancel")
                }
            }
        )
    }

    activeLogJob?.let { job ->
        JobLogsDialog(
            job = job,
            onLoadLogs = onLoadJobLogs,
            onDismiss = {
                activeLogJob = null
                onRefresh()
            }
        )
    }
}

@Composable
private fun WorkspaceToolbarCard(
    currentPath: String,
    onNavigate: (String) -> Unit,
    onRefresh: () -> Unit,
    onNewFolder: () -> Unit,
    onNewFile: () -> Unit,
    onImport: () -> Unit
) {
    val segments = remember(currentPath) {
        currentPath.trim('/').split('/').filter { it.isNotBlank() }
    }
    val parentPath = remember(segments) {
        if (segments.size <= 1) "" else segments.dropLast(1).joinToString("/")
    }

    SectionCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = { onNavigate(parentPath) },
                    enabled = segments.isNotEmpty(),
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.ArrowUpward,
                        contentDescription = "Parent folder",
                        modifier = Modifier.size(18.dp)
                    )
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(SharpBadgeShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "/workspace",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = if (segments.isEmpty()) FontWeight.Bold else FontWeight.Normal,
                        color = if (segments.isEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clickable { onNavigate("") }
                    )
                    segments.forEachIndexed { idx, seg ->
                        Text(
                            text = " / ",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val target = segments.take(idx + 1).joinToString("/")
                        val isLast = idx == segments.lastIndex
                        Text(
                            text = seg,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = if (isLast) FontWeight.Bold else FontWeight.Normal,
                            color = if (isLast) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.clickable { onNavigate(target) }
                        )
                    }
                }

                IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(18.dp))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = onNewFolder,
                    shape = SharpBadgeShape,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CreateNewFolder, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Folder", maxLines = 1, softWrap = false, fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onNewFile,
                    shape = SharpBadgeShape,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.NoteAdd, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("File", maxLines = 1, softWrap = false, fontSize = 11.sp)
                }
                Button(
                    onClick = onImport,
                    shape = SharpBadgeShape,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Import", maxLines = 1, softWrap = false, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun RuntimeInstallButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        shape = SharpBadgeShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        modifier = modifier
    ) {
        Text("+ $label", fontSize = 11.sp, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun WorkspaceJobCard(
    job: WorkspaceJob,
    onOpenLogs: () -> Unit,
    onStop: () -> Unit
) {
    val badgeColor = when {
        job.running -> RunningGreen
        job.exitCode == 0 -> StartingAmber
        else -> ErrorRed
    }
    val badgeLabel = if (job.running) "Running" else "Exit ${job.exitCode}"

    SectionCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = job.path,
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusPill(label = badgeLabel, color = badgeColor)
                    if (job.pid > 0) {
                        Text(
                            text = "PID ${job.pid}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = onOpenLogs,
                shape = SharpBadgeShape,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Text("Logs", fontSize = 11.sp)
            }
            IconButton(
                onClick = onStop,
                enabled = job.running,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.Default.Stop,
                    contentDescription = "Stop job",
                    tint = if (job.running) ErrorRed else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun WorkspaceEntryRow(
    entry: WorkspaceEntry,
    onOpen: () -> Unit,
    onRun: () -> Unit,
    onStartBg: () -> Unit,
    onDelete: () -> Unit
) {
    val icon = when {
        entry.isDir -> Icons.Default.Folder
        entry.ext == "sh" -> Icons.Default.Terminal
        entry.ext in setOf("py", "js", "mjs", "go") -> Icons.Default.Code
        else -> Icons.Default.Description
    }
    val iconTint = when {
        entry.isDir -> MaterialTheme.colorScheme.primary
        entry.isRunnable -> RunningGreen
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    SectionCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = onOpen
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (entry.isDir) "Folder" else formatEntrySize(entry.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (entry.isRunnable) {
                IconButton(onClick = onRun, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = "Run",
                        tint = RunningGreen,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            if (entry.supportsBackground) {
                IconButton(onClick = onStartBg, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.RocketLaunch,
                        contentDescription = "Run in background",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "Delete",
                    tint = ErrorRed,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun NewFolderDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var folderName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = SharpCardShape,
        title = { Text("New Folder") },
        text = {
            OutlinedTextField(
                value = folderName,
                onValueChange = { folderName = it },
                label = { Text("Folder name") },
                placeholder = { Text("telegram-bot") },
                singleLine = true,
                shape = SharpBadgeShape,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(folderName) },
                enabled = folderName.isNotBlank(),
                shape = SharpBadgeShape
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = SharpBadgeShape) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun FileEditorDialog(
    isNew: Boolean,
    initialPath: String,
    initialContent: String,
    currentDir: String,
    onDismiss: () -> Unit,
    onSave: (path: String, content: String, runAfter: Boolean) -> Unit
) {
    var name by remember { mutableStateOf(initialPath) }
    var content by remember { mutableStateOf(initialContent) }
    val resolvedPath = if (isNew) joinRelPath(currentDir, name.trim()) else initialPath
    val canRun = remember(resolvedPath) { isRunnableFileName(resolvedPath) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = SharpCardShape,
        title = {
            Text(
                text = if (isNew) "New File" else initialPath.substringAfterLast('/'),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isNew) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("File name") },
                        placeholder = { Text("bot.py or requirements.txt") },
                        singleLine = true,
                        shape = SharpBadgeShape,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text(
                        text = "/workspace/$initialPath",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Content") },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp),
                    minLines = 10,
                    maxLines = 16,
                    shape = SharpBadgeShape,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDismiss, shape = SharpBadgeShape) {
                    Text("Cancel")
                }
                if (canRun) {
                    TextButton(
                        onClick = { onSave(resolvedPath, content, true) },
                        enabled = resolvedPath.isNotBlank(),
                        shape = SharpBadgeShape
                    ) {
                        Text("Save & Run", color = RunningGreen)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(resolvedPath, content, false) },
                enabled = resolvedPath.isNotBlank(),
                shape = SharpBadgeShape
            ) {
                Text("Save")
            }
        }
    )
}

@Composable
private fun JobLogsDialog(
    job: WorkspaceJob,
    onLoadLogs: suspend (id: String, tail: Int) -> Result<Pair<String, Boolean>>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var logsText by remember { mutableStateOf("Loading logs...") }
    var isRunning by remember { mutableStateOf(job.running) }
    var loaded by remember { mutableStateOf(false) }

    fun fetch() {
        scope.launch {
            onLoadLogs(job.id, 300)
                .onSuccess { (text, running) ->
                    logsText = text
                    isRunning = running
                    loaded = true
                }
                .onFailure { err ->
                    logsText = "ERROR: ${err.message}"
                    loaded = true
                }
        }
    }

    LaunchedEffect(job.id) { fetch() }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = SharpCardShape,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = job.path.substringAfterLast('/'),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                StatusPill(
                    label = if (isRunning) "Running" else "Stopped",
                    color = if (isRunning) RunningGreen else StartingAmber
                )
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 360.dp)
                    .clip(SharpBadgeShape)
                    .background(TermBg)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, SharpBadgeShape)
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp)
            ) {
                Text(
                    text = if (loaded && logsText.isBlank()) "(no output yet)" else logsText,
                    color = if (loaded && logsText.isBlank()) TermMuted else TermText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    enabled = logsText.isNotBlank() && loaded,
                    onClick = {
                        clipboard.setText(AnnotatedString(logsText))
                        Toast.makeText(context, "Copied job logs", Toast.LENGTH_SHORT).show()
                    },
                    shape = SharpBadgeShape,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("Copy All")
                }
                TextButton(
                    onClick = { fetch() },
                    shape = SharpBadgeShape,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("Refresh")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shape = SharpBadgeShape) {
                Text("Close")
            }
        }
    )
}

private data class TreeImportResult(
    val folders: List<String>,
    val files: List<Pair<String, String>>,
    val skipped: List<String>
)

private const val MAX_IMPORT_BYTES = 2 * 1024 * 1024
private val IMPORT_SKIP_DIRS = setOf("__pycache__", "node_modules", ".git", ".venv", "venv")

private suspend fun readMultipleDocuments(
    context: Context,
    uris: List<Uri>,
    basePath: String
): Pair<List<Pair<String, String>>, List<String>> = withContext(Dispatchers.IO) {
    val files = mutableListOf<Pair<String, String>>()
    val skipped = mutableListOf<String>()
    for (uri in uris) {
        val fileName = resolveDocumentName(context, uri)
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        when {
            raw == null -> skipped.add("$fileName (unreadable)")
            raw.size > MAX_IMPORT_BYTES -> skipped.add("$fileName (>2 MB)")
            raw.any { it == 0.toByte() } -> skipped.add("$fileName (binary file)")
            else -> files.add(joinRelPath(basePath, fileName) to String(raw, Charsets.UTF_8))
        }
    }
    files to skipped
}

private suspend fun readDocumentTree(
    context: Context,
    treeUri: Uri,
    basePath: String
): TreeImportResult = withContext(Dispatchers.IO) {
    val folders = mutableListOf<String>()
    val files = mutableListOf<Pair<String, String>>()
    val skipped = mutableListOf<String>()
    val resolver = context.contentResolver

    val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
    val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
    val rootName = runCatching {
        resolver.query(rootDocUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.trim().orEmpty().ifBlank { "imported" }

    val rootRel = joinRelPath(basePath, rootName.replace("/", "_"))
    folders.add(rootRel)

    fun walk(parentDocId: String, currentRel: String) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    if (files.size >= 250) {
                        skipped.add("Reached 250-file import limit")
                        return@use
                    }
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.trim()?.replace("/", "_").orEmpty()
                    if (name.isBlank()) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val childRel = joinRelPath(currentRel, name)

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (name in IMPORT_SKIP_DIRS) {
                            skipped.add("$childRel/ (ignored folder)")
                            continue
                        }
                        folders.add(childRel)
                        walk(docId, childRel)
                    } else {
                        if (size > MAX_IMPORT_BYTES) {
                            skipped.add("$childRel (>2 MB)")
                            continue
                        }
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val raw = runCatching { resolver.openInputStream(docUri)?.use { it.readBytes() } }.getOrNull()
                        when {
                            raw == null -> skipped.add("$childRel (unreadable)")
                            raw.size > MAX_IMPORT_BYTES -> skipped.add("$childRel (>2 MB)")
                            raw.any { it == 0.toByte() } -> skipped.add("$childRel (binary file)")
                            else -> files.add(childRel to String(raw, Charsets.UTF_8))
                        }
                    }
                }
            }
        }.onFailure { err ->
            skipped.add("$currentRel/ (${err.message})")
        }
    }

    walk(rootDocId, rootRel)
    TreeImportResult(folders, files, skipped)
}

private fun resolveDocumentName(context: Context, uri: Uri): String {
    val queried = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
    val candidate = queried?.trim().orEmpty().ifBlank {
        uri.lastPathSegment?.substringAfterLast('/')?.trim().orEmpty()
    }
    return candidate.replace("/", "_").ifBlank { "script.py" }
}

private fun joinRelPath(base: String, child: String): String {
    val b = base.trim('/')
    val c = child.trim('/')
    return if (b.isBlank()) c else "$b/$c"
}

private fun isRunnableFileName(path: String): Boolean {
    val lower = path.substringAfterLast('/').lowercase()
    if (lower == "requirements.txt" || lower == "package.json") return true
    val ext = lower.substringAfterLast('.', missingDelimiterValue = "")
    return ext in setOf("py", "js", "mjs", "go", "sh")
}

private fun formatEntrySize(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
