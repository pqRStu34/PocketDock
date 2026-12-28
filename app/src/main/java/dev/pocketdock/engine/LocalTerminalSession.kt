package dev.pocketdock.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Built-in local Android shell session (works even when the VM host is STOPPED)
 * layered with `pocketdock` bootstrap commands so dependencies can be downloaded,
 * extracted, verified, and updated independently without recompiling the APK.
 */
class LocalTerminalSession(
    private val context: Context,
    private val runtimeManager: RuntimeManager,
    private val assetExtractor: AssetExtractor,
    private val onStartHost: () -> Unit,
    private val onStopHost: () -> Unit,
    private val onRestartHost: () -> Unit,
    private val onRuntimeChanged: () -> Unit,
    private val onOutput: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var shellProc: Process? = null
    private var shellWriter: BufferedWriter? = null
    private var activeCommandJob: Job? = null

    fun start() {
        if (shellProc?.isAlive == true) return
        runtimeManager.ensureDirs()
        val paths = assetExtractor.resolvePaths()
        onOutput("== PocketDock Host Shell ==\n")
        onOutput("  MODE       Android host (works without VM)\n")
        onOutput("  HELP       pocketdock help\n\n")
        runCatching {
            val pb = ProcessBuilder("/system/bin/sh")
                .directory(runtimeManager.homeDir)
                .redirectErrorStream(true)
            val env = pb.environment()
            env["HOME"] = runtimeManager.homeDir.absolutePath
            env["PREFIX"] = runtimeManager.runtimeDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["TERM"] = "xterm-256color"
            env["PATH"] = listOf(
                runtimeManager.binDir.absolutePath,
                runtimeManager.runtimeDir.absolutePath,
                env["PATH"] ?: "/system/bin:/system/xbin"
            ).joinToString(":")
            env["LD_LIBRARY_PATH"] = runtimeManager.librarySearchPath()
            val proc = pb.start()
            shellProc = proc
            shellWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            scope.launch {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = reader.read(buf)
                            if (n <= 0) break
                            onOutput(String(buf, 0, n))
                        }
                    }
                }
            }
            val hasImage = paths.imageInstalled || AssetExtractor.hasBundledAssets(context)
            if (!paths.qemuInstalled || !hasImage) {
                onOutput(runtimeManager.statusReport(paths) + "\n\n")
            }
            onOutput("@@PD_CWD:${runtimeManager.homeDir.absolutePath}@@\n")
        }.onFailure { e ->
            onOutput("ERROR: Failed to launch /system/bin/sh: ${e.message}\n")
        }
    }

    fun executeLine(
        rawLine: String,
        echoCommand: Boolean = true,
        onDone: ((exitCode: Int) -> Unit)? = null
    ) {
        val line = rawLine.trim()
        if (line.isEmpty()) {
            if (echoCommand) onOutput("@@PROMPT:HOST:~\n")
            onDone?.invoke(0)
            return
        }
        if (echoCommand) onOutput("$ $line\n")
        val tokens = splitArgs(line)
        if (tokens.firstOrNull() == "pocketdock") {
            handlePocketDockCommand(tokens.drop(1), onDone)
            return
        }
        sendRawLine(rawLine)
    }

    fun sendRawLine(rawLine: String) {
        scope.launch {
            runCatching {
                shellWriter?.let { w ->
                    w.write(rawLine)
                    if (!rawLine.endsWith("\n")) w.write("\n")
                    w.flush()
                } ?: onOutput("ERROR: Shell not running. Tap reconnect.\n")
            }.onFailure { e ->
                onOutput("ERROR: Shell write failed: ${e.message}\n")
            }
        }
    }

    fun sendControl(bytes: String) {
        if (bytes == "\u0003") {
            if (activeCommandJob?.isActive == true) {
                activeCommandJob?.cancel()
                onOutput("^C (cancelled)\n")
                return
            }
            // Restart shell session on Ctrl+C if idle/stuck
            stop()
            start()
            return
        }
        scope.launch {
            runCatching {
                shellWriter?.write(bytes)
                shellWriter?.flush()
            }
        }
    }

    private fun handlePocketDockCommand(args: List<String>, onDone: ((Int) -> Unit)? = null) {
        if (args.isEmpty() || args[0] == "help" || args[0] == "--help") {
            onOutput(HELP_TEXT + "\n")
            onDone?.invoke(0)
            return
        }
        when (args[0]) {
            "status" -> {
                val paths = assetExtractor.resolvePaths()
                onOutput(runtimeManager.statusReport(paths) + "\n")
                onDone?.invoke(0)
            }
            "start" -> {
                onStartHost()
                onOutput("Requested VM host start.\n")
                onDone?.invoke(0)
            }
            "stop" -> {
                onStopHost()
                onOutput("Requested VM host stop.\n")
                onDone?.invoke(0)
            }
            "restart" -> {
                onRestartHost()
                onOutput("Requested VM host restart.\n")
                onDone?.invoke(0)
            }
            "clean" -> {
                val freed = runtimeManager.cleanDownloads()
                onOutput("Cleaned ${freed / 1024} KB of cached archives (user.qcow2 kept).\n")
                onDone?.invoke(0)
            }
            "verify" -> {
                if (args.size < 3) {
                    onOutput("Usage: pocketdock verify <file> <sha256>\n")
                    onDone?.invoke(1)
                    return
                }
                activeCommandJob = scope.launch {
                    val f = resolveUserFile(args[1])
                    if (!f.exists()) {
                        onOutput("File not found: ${f.absolutePath}\n")
                        onDone?.invoke(1)
                        return@launch
                    }
                    val actual = runtimeManager.sha256(f)
                    val ok = actual.equals(args[2].trim(), ignoreCase = true)
                    onOutput(if (ok) "OK: SHA-256 matches ($actual)\n" else "MISMATCH: actual=$actual\n")
                    onDone?.invoke(if (ok) 0 else 1)
                }
            }
            "extract" -> {
                if (args.size < 2) {
                    onOutput("Usage: pocketdock extract <archive.tar.gz|.tgz|.tar|.gz> [destDir]\n")
                    onDone?.invoke(1)
                    return
                }
                activeCommandJob = scope.launch {
                    val src = resolveUserFile(args[1])
                    val dest = if (args.size >= 3) resolveUserFile(args[2]) else runtimeManager.runtimeDir
                    if (!src.exists()) {
                        onOutput("Archive not found: ${src.absolutePath}\n")
                        onDone?.invoke(1)
                        return@launch
                    }
                    runCatching {
                        val n = TarExtractor.extract(src, dest)
                        runtimeManager.markExecutables()
                        onRuntimeChanged()
                        onOutput("Extracted $n entries into ${dest.absolutePath}\n")
                        onDone?.invoke(0)
                    }.onFailure { e ->
                        onOutput("Extract failed: ${e.message}\n")
                        onDone?.invoke(1)
                    }
                }
            }
            "download" -> {
                val kind = args.getOrNull(1)
                val url = args.getOrNull(2)
                if (kind == null || url == null) {
                    onOutput("Usage:\n  pocketdock download qemu <url> [sha256]\n  pocketdock download image <url> [sha256]\n  pocketdock download file <url> <filename> [sha256]\n")
                    onDone?.invoke(1)
                    return
                }
                activeCommandJob = scope.launch {
                    val res = when (kind) {
                        "qemu" -> runtimeManager.installQemuBundle(url, args.getOrNull(3)) { onOutput("$it\n") }
                        "image" -> runtimeManager.installImageBundle(url, args.getOrNull(3)) { onOutput("$it\n") }
                        "file" -> {
                            val name = args.getOrNull(3) ?: url.substringAfterLast('/').substringBefore('?').ifBlank { "download.bin" }
                            runtimeManager.downloadFile(url, resolveUserFile(name), args.getOrNull(4)) { onOutput("$it\n") }
                                .map { Unit }
                        }
                        else -> Result.failure(IllegalArgumentException("Unknown target '$kind' (use qemu, image, or file)"))
                    }
                    res.onSuccess {
                        onRuntimeChanged()
                        onOutput("Done.\n")
                        onDone?.invoke(0)
                    }.onFailure { e ->
                        onOutput("ERROR: ${e.message}\n")
                        onDone?.invoke(1)
                    }
                }
            }
            "update-check" -> {
                val url = args.getOrNull(1)
                if (url == null) {
                    onOutput("Usage: pocketdock update-check <manifest-url>\n")
                    onDone?.invoke(1)
                    return
                }
                activeCommandJob = scope.launch {
                    runtimeManager.fetchText(url)
                        .onSuccess {
                            onOutput("Remote manifest:\n$it\n\nInstalled:\n${runtimeManager.statusReport(assetExtractor.resolvePaths())}\n")
                            onDone?.invoke(0)
                        }
                        .onFailure {
                            onOutput("ERROR: ${it.message}\n")
                            onDone?.invoke(1)
                        }
                }
            }
            else -> {
                onOutput("Unknown subcommand '${args[0]}'. Run `pocketdock help`.\n")
                onDone?.invoke(1)
            }
        }
    }

    private fun resolveUserFile(path: String): File {
        val f = File(path)
        return if (f.isAbsolute) f else File(runtimeManager.homeDir, path)
    }

    fun stop() {
        activeCommandJob?.cancel()
        runCatching { shellWriter?.close() }
        runCatching { shellProc?.destroy() }
        shellWriter = null
        shellProc = null
    }

    companion object {
        val HELP_TEXT = """
            == Commands ==
              status                  Show runtime & disk paths
              download image <url>    Download Alpine VM image
              download file <url>     Save file into ${'$'}HOME
              extract <archive>       Unpack tar.gz / tgz / gz
              verify <file> <sha>     Check SHA-256 checksum
              update-check <url>      Compare remote manifest
              clean                   Remove cached archives
              start | stop | restart  Control VM host engine
              clear                   Clear terminal output
            == Notes ==
              QEMU                    Bundle in jniLibs/arm64-v8a
              SHELL                   All /system/bin/sh cmds work
        """.trimIndent()

        fun splitArgs(input: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var quote: Char? = null
            for (ch in input) {
                when {
                    quote != null && ch == quote -> quote = null
                    quote == null && (ch == '\'' || ch == '"') -> quote = ch
                    quote == null && ch.isWhitespace() -> {
                        if (cur.isNotEmpty()) {
                            out += cur.toString()
                            cur.setLength(0)
                        }
                    }
                    else -> cur.append(ch)
                }
            }
            if (cur.isNotEmpty()) out += cur.toString()
            return out
        }
    }
}
