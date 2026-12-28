package dev.pocketdock.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.data.remote.AgentApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupRestorePayload(
    val vmConfig: VmConfig? = null,
    val portRules: List<PortForwardRule>? = null,
    val terminalReloaded: Boolean = false,
    val stacksRestored: Int = 0,
    val workspaceFilesRestored: Int = 0
)

/**
 * Creates and restores ZIP backups directly through Android's Storage Access Framework (SAF),
 * so users can save and restore directly in Google Drive without extra OAuth configuration.
 */
object BackupManager {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val skipDirs = setOf("__pycache__", "node_modules", ".git", ".venv", "venv", ".pytest_cache")
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L // 2 MB cap per text file
    private const val MAX_WORKSPACE_FILES = 300

    fun resolveDisplayName(context: Context, uri: Uri, fallback: String = "pocketdock-backup.zip"): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        return queried?.trim().orEmpty().ifBlank { fallback }
    }

    suspend fun exportBackup(
        context: Context,
        destUri: Uri,
        vmConfig: VmConfig,
        portRules: List<PortForwardRule>,
        apiClient: AgentApiClient,
        includeWorkspace: Boolean,
        vmRunning: Boolean,
        onLog: (String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val outStream = context.contentResolver.openOutputStream(destUri)
                ?: error("Could not open destination file for writing")

            var count = 0
            ZipOutputStream(BufferedOutputStream(outStream)).use { zip ->
                fun putText(entryPath: String, content: String) {
                    zip.putNextEntry(ZipEntry(entryPath))
                    zip.write(content.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    count++
                }

                onLog("Packing VM config & port rules...")
                putText("config/vm_config.json", json.encodeToString(vmConfig))
                putText("config/port_rules.json", json.encodeToString(portRules))

                val notebookFile = File(context.filesDir, "terminal_notebook.json")
                if (notebookFile.exists() && notebookFile.length() <= MAX_FILE_BYTES) {
                    onLog("Packing terminal notebook history...")
                    putText("config/terminal_notebook.json", notebookFile.readText(Charsets.UTF_8))
                }

                if (vmRunning) {
                    onLog("Scanning Compose stacks...")
                    apiClient.listStacks()
                        .onSuccess { stackList ->
                            var stackCount = 0
                            for (stack in stackList) {
                                apiClient.getStack(stack.name)
                                    .onSuccess { detail ->
                                        if (detail.composeYaml.isNotBlank()) {
                                            putText("stacks/${detail.name}/docker-compose.yml", detail.composeYaml)
                                            if (detail.envContent.isNotBlank()) {
                                                putText("stacks/${detail.name}/.env", detail.envContent)
                                            }
                                            stackCount++
                                            onLog("Backed up stack: ${detail.name}")
                                        }
                                    }
                                    .onFailure { err ->
                                        onLog("WARN: Could not read stack '${stack.name}': ${err.message}")
                                    }
                            }
                            if (stackCount == 0) onLog("No Compose stacks found.")
                        }
                        .onFailure { err ->
                            onLog("WARN: Could not list stacks: ${err.message}")
                        }
                } else {
                    onLog("VM stopped — skipped Compose stacks.")
                }

                if (includeWorkspace && vmRunning) {
                    onLog("Scanning /var/lib/pocketdock/workspace...")
                    val relPaths = mutableListOf<String>()
                    suspend fun walk(dir: String) {
                        if (relPaths.size >= MAX_WORKSPACE_FILES) return
                        val resp = apiClient.listWorkspace(dir).getOrElse { err ->
                            onLog("WARN: Could not list '$dir': ${err.message}")
                            return
                        }
                        for (entry in resp.entries) {
                            if (relPaths.size >= MAX_WORKSPACE_FILES) break
                            if (entry.isDir) {
                                if (entry.name !in skipDirs) walk(entry.path)
                            } else {
                                val lower = entry.name.lowercase()
                                if (lower.endsWith(".session") || lower.endsWith(".db") ||
                                    lower.endsWith(".db-wal") || lower.endsWith(".db-shm") ||
                                    lower.endsWith(".session-journal")
                                ) {
                                    onLog("SKIP (binary/db): ${entry.path}")
                                    continue
                                }
                                if (entry.size > MAX_FILE_BYTES) {
                                    onLog("SKIP (>2 MB): ${entry.path}")
                                    continue
                                }
                                relPaths.add(entry.path)
                            }
                        }
                    }
                    walk("")
                    onLog("Backing up ${relPaths.size} workspace file(s)...")
                    for (rel in relPaths) {
                        apiClient.readWorkspaceFile(rel)
                            .onSuccess { text ->
                                if (!text.contains('\u0000')) {
                                    putText("workspace/${rel.trimStart('/')}", text)
                                } else {
                                    onLog("SKIP (binary): $rel")
                                }
                            }
                            .onFailure { err ->
                                onLog("WARN: Skipped $rel (${err.message})")
                            }
                    }
                } else if (includeWorkspace) {
                    onLog("VM stopped — backed up app config & history only.")
                }
            }
            onLog("Backup complete ($count items saved). Note: container volumes/DBs & .session stay on the VM disk.")
            count
        }
    }

    suspend fun importBackup(
        context: Context,
        srcUri: Uri,
        apiClient: AgentApiClient,
        vmRunning: Boolean,
        onLog: (String) -> Unit
    ): Result<BackupRestorePayload> = withContext(Dispatchers.IO) {
        runCatching {
            val inStream = context.contentResolver.openInputStream(srcUri)
                ?: error("Could not open selected backup file")

            var restoredConfig: VmConfig? = null
            var restoredRules: List<PortForwardRule>? = null
            var terminalReloaded = false
            val stackYamlByName = mutableMapOf<String, String>()
            val stackEnvByName = mutableMapOf<String, String>()
            val workspaceFiles = mutableListOf<Pair<String, String>>()
            val safeStackName = Regex("^[A-Za-z0-9_.-]+$")

            ZipInputStream(BufferedInputStream(inStream)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.replace('\\', '/').trimStart('/')
                        if (!name.contains("..")) {
                            val bytes = zip.readBytes()
                            val text = String(bytes, Charsets.UTF_8)
                            when {
                                name == "config/vm_config.json" -> {
                                    restoredConfig = runCatching { json.decodeFromString<VmConfig>(text) }.getOrNull()
                                    if (restoredConfig != null) onLog("Found VM config")
                                }
                                name == "config/port_rules.json" -> {
                                    restoredRules = runCatching {
                                        json.decodeFromString<List<PortForwardRule>>(text)
                                    }.getOrNull()
                                    if (restoredRules != null) onLog("Found ${restoredRules!!.size} port rule(s)")
                                }
                                name == "config/terminal_notebook.json" -> {
                                    val dest = File(context.filesDir, "terminal_notebook.json")
                                    dest.writeText(text, Charsets.UTF_8)
                                    terminalReloaded = true
                                    onLog("Restored terminal notebook history")
                                }
                                name.startsWith("stacks/") -> {
                                    val parts = name.removePrefix("stacks/").split("/")
                                    if (parts.size == 2 && safeStackName.matches(parts[0])) {
                                        val sName = parts[0]
                                        when (parts[1]) {
                                            "docker-compose.yml", "compose.yml", "compose.yaml" -> {
                                                stackYamlByName[sName] = text
                                            }
                                            ".env" -> {
                                                stackEnvByName[sName] = text
                                            }
                                        }
                                    }
                                }
                                name.startsWith("workspace/") -> {
                                    val rel = name.removePrefix("workspace/").trim('/')
                                    if (rel.isNotBlank() && !text.contains('\u0000')) {
                                        workspaceFiles.add(rel to text)
                                    }
                                }
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }

            var stacksCount = 0
            if (stackYamlByName.isNotEmpty()) {
                if (!vmRunning) {
                    onLog("WARN: VM stopped — skipped restoring ${stackYamlByName.size} Compose stack(s). Start Host and restore again.")
                } else {
                    for ((sName, yaml) in stackYamlByName) {
                        val env = stackEnvByName[sName].orEmpty()
                        apiClient.saveStack(sName, yaml, env)
                            .onSuccess {
                                stacksCount++
                                onLog("Restored stack: $sName (tap Up in Stacks tab to start)")
                            }
                            .onFailure { err ->
                                onLog("ERROR restoring stack $sName: ${err.message}")
                            }
                    }
                }
            }

            var wsCount = 0
            if (workspaceFiles.isNotEmpty()) {
                if (!vmRunning) {
                    onLog("WARN: VM stopped — skipped restoring ${workspaceFiles.size} workspace file(s). Start Host and restore again to upload scripts.")
                } else {
                    val createdDirs = mutableSetOf<String>()
                    for ((rel, content) in workspaceFiles) {
                        val parent = rel.substringBeforeLast('/', missingDelimiterValue = "")
                        if (parent.isNotBlank() && createdDirs.add(parent)) {
                            apiClient.mkdirWorkspace(parent)
                        }
                        apiClient.saveWorkspaceFile(rel, content)
                            .onSuccess {
                                wsCount++
                                onLog("Restored: $rel")
                            }
                            .onFailure { err ->
                                onLog("ERROR restoring $rel: ${err.message}")
                            }
                    }
                }
            }

            if (stacksCount == 0 && !restoredRules.isNullOrEmpty()) {
                onLog("Note: Port rules were restored, but this backup has no Compose stack files. Container images/volumes/DBs stay on the VM disk — redeploy stacks or remove stale rules on Containers.")
            }
            onLog("Restore complete.")
            BackupRestorePayload(
                vmConfig = restoredConfig,
                portRules = restoredRules,
                terminalReloaded = terminalReloaded,
                stacksRestored = stacksCount,
                workspaceFilesRestored = wsCount
            )
        }
    }
}
