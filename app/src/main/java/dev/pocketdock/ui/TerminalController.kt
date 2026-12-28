package dev.pocketdock.ui

import android.content.Context
import dev.pocketdock.engine.LocalTerminalSession
import dev.pocketdock.ui.screens.TERMINAL_HOST
import dev.pocketdock.ui.screens.TERMINAL_VM
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.File
import java.util.concurrent.atomic.AtomicLong

@Serializable
enum class CellStatus {
    RUNNING,
    SUCCESS,
    ERROR,
    STOPPED
}

@Serializable
data class TerminalCell(
    val id: Long,
    val index: Int,
    val target: String,
    val command: String,
    val cwd: String = "",
    val lines: List<String> = emptyList(),
    val pendingLine: String = "",
    val status: CellStatus = CellStatus.RUNNING,
    val exitCode: Int? = null,
    val startedAtMs: Long = System.currentTimeMillis(),
    val finishedAtMs: Long? = null,
    val collapsed: Boolean = false,
    val isSystemNotice: Boolean = false,
    val truncatedCount: Int = 0
) {
    fun fullOutputLines(): List<String> =
        if (pendingLine.isNotEmpty()) lines + pendingLine else lines

    fun copyableOutput(): String = fullOutputLines().joinToString("\n")
}

data class TerminalTargetState(
    val connected: Boolean = false,
    val httpFallback: Boolean = false,
    val currentCwd: String = "",
    val cells: List<TerminalCell> = emptyList(),
    val activeCellId: Long? = null,
    val draftInput: String = "",
    val sendToStdinMode: Boolean = false
) {
    fun canSend(vmRunning: Boolean, isHost: Boolean): Boolean =
        connected || (httpFallback && vmRunning && !isHost)

    val hasRunningCell: Boolean
        get() = activeCellId != null && cells.any { it.id == activeCellId && it.status == CellStatus.RUNNING }
}

data class TerminalUiState(
    val sessions: Map<String, TerminalTargetState> = emptyMap(),
    val commandHistory: List<String> = emptyList()
) {
    fun forTarget(target: String): TerminalTargetState = sessions[target] ?: TerminalTargetState()
}

@Serializable
private data class PersistedNotebook(
    val nextCellId: Long = 1L,
    val commandHistory: List<String> = emptyList(),
    val cellsByTarget: Map<String, List<TerminalCell>> = emptyMap(),
    val cwdByTarget: Map<String, String> = emptyMap()
)

/**
 * ViewModel-owned persistent terminal notebook controller.
 * Keeps WebSocket/Host shells, Colab-style run blocks, command history, live cwd, and drafts
 * alive across tab switches and saves recent blocks to disk.
 */
class TerminalController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val createLocalSession: (onOutput: (String) -> Unit) -> LocalTerminalSession,
    private val openWebSocket: (containerId: String?, listener: WebSocketListener) -> WebSocket,
    private val execHttpCommand: suspend (containerId: String?, command: String, cwd: String) -> Result<Pair<String, Int>>
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val storeFile = File(context.filesDir, "terminal_notebook.json")
    private val idSeq = AtomicLong(1L)

    private val _uiState = MutableStateFlow(TerminalUiState())
    val uiState: StateFlow<TerminalUiState> = _uiState.asStateFlow()

    private val sockets = mutableMapOf<String, WebSocket>()
    private val localSessions = mutableMapOf<String, LocalTerminalSession>()
    // Suppresses 100% of PTY command echo between sending a wrapped cell and receiving @@PD_S:<id>@@.
    private val awaitingStart = mutableMapOf<String, Long>()
    private val rawPending = mutableMapOf<String, String>()
    private var saveJob: Job? = null

    init {
        loadFromDisk()
    }

    fun ensureConnected(target: String, vmRunning: Boolean) {
        val isHost = target == TERMINAL_HOST
        val alreadyOpen = synchronized(lock) {
            if (isHost) localSessions.containsKey(target) else sockets.containsKey(target)
        }
        if (alreadyOpen) return

        if (isHost) {
            startHostSession(target)
        } else if (!vmRunning) {
            updateTarget(target) { it.copy(connected = false, httpFallback = false) }
            val existing = _uiState.value.forTarget(target).cells
            if (existing.isEmpty() || !existing.last().isSystemNotice ||
                !existing.last().lines.any { it.contains("VM Stopped") }
            ) {
                appendSystemNotice(
                    target,
                    "VM Stopped",
                    listOf("[WARN] Start Host or switch to Host shell.")
                )
            }
        } else {
            startRemoteSession(target)
        }
    }

    fun reconnect(target: String, vmRunning: Boolean) {
        disconnectTarget(target)
        if (target == TERMINAL_HOST) {
            startHostSession(target)
        } else if (vmRunning) {
            startRemoteSession(target)
        } else {
            appendSystemNotice(
                target,
                "VM Stopped",
                listOf("[WARN] Start Host first, then tap Reconnect.")
            )
        }
    }

    fun onVmRunningChanged(vmRunning: Boolean) {
        if (!vmRunning) {
            val remoteTargets = synchronized(lock) { sockets.keys.toList() }
            remoteTargets.forEach { target ->
                disconnectTarget(target)
                finishActiveCell(target, CellStatus.STOPPED, null, "[WARN] VM stopped.")
            }
        }
    }

    private fun startHostSession(target: String) {
        val local = createLocalSession { chunk ->
            handleIncomingChunk(target, chunk)
        }
        synchronized(lock) {
            localSessions[target] = local
            rawPending[target] = ""
        }
        updateTarget(target) { it.copy(connected = true, httpFallback = false) }
        local.start()
    }

    private fun startRemoteSession(target: String) {
        val containerId = if (target == TERMINAL_VM) null else target
        updateTarget(target) { it.copy(connected = false, httpFallback = false) }

        val ws = openWebSocket(
            containerId,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val isCurrent = synchronized(lock) { sockets[target] === webSocket }
                    if (!isCurrent) return
                    updateTarget(target) { it.copy(connected = true, httpFallback = false) }
                    val label = containerId?.take(12) ?: "Alpine VM"
                    appendSystemNotice(target, "Connected · $label", listOf("Connected."))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val isCurrent = synchronized(lock) { sockets[target] === webSocket }
                    if (!isCurrent) return
                    handleIncomingChunk(target, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val isCurrent = synchronized(lock) { sockets[target] === webSocket }
                    if (!isCurrent) return
                    handleIncomingChunk(target, bytes.utf8())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val isCurrent = synchronized(lock) {
                        if (sockets[target] === webSocket) {
                            sockets.remove(target)
                            true
                        } else false
                    }
                    if (!isCurrent) return
                    val httpInfo = if (response != null) " HTTP ${response.code} ${response.message}" else ""
                    val errInfo = "${t.javaClass.simpleName}: ${t.message ?: "EOF"}$httpInfo"
                    updateTarget(target) { it.copy(connected = false, httpFallback = true) }
                    finishActiveCell(
                        target,
                        CellStatus.STOPPED,
                        null,
                        "[WARN] WS disconnected ($errInfo) — switched to HTTP command mode."
                    )
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val isCurrent = synchronized(lock) {
                        if (sockets[target] === webSocket) {
                            sockets.remove(target)
                            true
                        } else false
                    }
                    if (!isCurrent) return
                    val detail = if (reason.isNotBlank()) " ($code: $reason)" else " ($code)"
                    updateTarget(target) { it.copy(connected = false, httpFallback = true) }
                    finishActiveCell(
                        target,
                        CellStatus.STOPPED,
                        null,
                        "[WARN] WS closed$detail — switched to HTTP command mode."
                    )
                }
            }
        )
        synchronized(lock) {
            sockets[target] = ws
            rawPending[target] = ""
        }
    }

    private fun disconnectTarget(target: String) {
        val (oldWs, oldLocal) = synchronized(lock) {
            awaitingStart.remove(target)
            rawPending.remove(target)
            sockets.remove(target) to localSessions.remove(target)
        }
        oldWs?.close(1000, "reconnecting")
        oldLocal?.stop()
        updateTarget(target) { it.copy(connected = false) }
    }

    fun setDraftInput(target: String, text: String) {
        updateTarget(target) { it.copy(draftInput = text) }
    }

    fun setSendToStdinMode(target: String, stdinMode: Boolean) {
        updateTarget(target) { it.copy(sendToStdinMode = stdinMode) }
    }

    fun toggleCellCollapsed(target: String, cellId: Long) {
        updateTarget(target) { st ->
            st.copy(cells = st.cells.map { if (it.id == cellId) it.copy(collapsed = !it.collapsed) else it })
        }
        scheduleSave()
    }

    fun deleteCell(target: String, cellId: Long) {
        updateTarget(target) { st ->
            st.copy(
                cells = st.cells.filterNot { it.id == cellId },
                activeCellId = if (st.activeCellId == cellId) null else st.activeCellId
            )
        }
        scheduleSave()
    }

    fun clearCells(target: String) {
        updateTarget(target) { st ->
            st.copy(cells = emptyList(), activeCellId = null, sendToStdinMode = false)
        }
        scheduleSave()
    }

    fun runOrSend(target: String, rawText: String, vmRunning: Boolean, forceNewCell: Boolean = false) {
        val state = _uiState.value.forTarget(target)
        val isHost = target == TERMINAL_HOST
        if (!forceNewCell && state.hasRunningCell && state.sendToStdinMode && state.connected) {
            sendStdin(target, rawText)
            updateTarget(target) { it.copy(draftInput = "") }
            return
        }
        val clean = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (clean.isEmpty()) return
        if (!state.canSend(vmRunning, isHost)) return

        // Add to persistent command history (newest at end).
        _uiState.update { ui ->
            val nextHist = (ui.commandHistory.filterNot { it == clean } + clean).takeLast(MAX_HISTORY)
            ui.copy(commandHistory = nextHist)
        }
        updateTarget(target) { it.copy(draftInput = "") }

        if (clean == "clear") {
            clearCells(target)
            return
        }

        // If previous cell was still marked running, leave its history intact as STOPPED? No,
        // user can explicitly run a new block in HTTP mode; in WS/Host mode we chain on the shell.
        val cellId = idSeq.getAndIncrement()
        val nextIndex = (state.cells.lastOrNull { !it.isSystemNotice }?.index ?: 0) + 1
        val cellCwd = state.currentCwd.ifBlank { if (isHost) "~" else "/" }
        val newCell = TerminalCell(
            id = cellId,
            index = nextIndex,
            target = target,
            command = clean,
            cwd = cellCwd,
            status = CellStatus.RUNNING,
            startedAtMs = System.currentTimeMillis()
        )
        updateTarget(target) { st ->
            val updated = (st.cells + newCell).takeLast(MAX_CELLS_IN_MEMORY)
            st.copy(cells = updated, activeCellId = cellId, sendToStdinMode = state.connected)
        }
        scheduleSave()

        if (isHost) {
            val local = synchronized(lock) { localSessions[target] }
            if (local == null) {
                finishCellById(target, cellId, CellStatus.ERROR, 1, "ERROR: Host shell not running.")
                return
            }
            val firstToken = LocalTerminalSession.splitArgs(clean).firstOrNull()
            if (firstToken == "pocketdock") {
                local.executeLine(clean, echoCommand = false) { code ->
                    finishCellById(
                        target,
                        cellId,
                        if (code == 0) CellStatus.SUCCESS else CellStatus.ERROR,
                        code,
                        null
                    )
                }
            } else {
                val wrapped = wrapCommandWithDoneMarker(clean, cellId)
                synchronized(lock) { awaitingStart[target] = cellId }
                local.sendRawLine(wrapped)
            }
        } else if (state.connected) {
            val ws = synchronized(lock) { sockets[target] }
            if (ws == null) {
                finishCellById(target, cellId, CellStatus.ERROR, 1, "ERROR: WebSocket disconnected.")
                return
            }
            val wrapped = wrapCommandWithDoneMarker(clean, cellId)
            synchronized(lock) { awaitingStart[target] = cellId }
            ws.send(wrapped.toByteArray(Charsets.UTF_8).toByteString())
        } else if (state.httpFallback && vmRunning) {
            val containerId = if (target == TERMINAL_VM) null else target
            val httpCmd = "{\n$clean\n}; _pd_rc=${'$'}?; printf '\\n@@PD_CWD:%s@@\\n' \"${'$'}PWD\"; exit ${'$'}_pd_rc"
            scope.launch {
                val res = execHttpCommand(containerId, httpCmd, state.currentCwd)
                res.onSuccess { (out, code) ->
                    var cleanedOut = out
                    val cwdMatch = cwdOnlyMarkerRegex.find(cleanedOut)
                    if (cwdMatch != null) {
                        val newCwd = cwdMatch.groupValues[1].trim()
                        if (newCwd.isNotEmpty()) {
                            updateTarget(target) { it.copy(currentCwd = newCwd) }
                        }
                        cleanedOut = cleanedOut.replace(cwdOnlyMarkerRegex, "")
                    }
                    if (cleanedOut.isNotEmpty()) {
                        appendCleanedToCell(target, cellId, cleanedOut, flushFinal = true)
                    }
                    finishCellById(
                        target,
                        cellId,
                        if (code == 0) CellStatus.SUCCESS else CellStatus.ERROR,
                        code,
                        null
                    )
                }.onFailure { e ->
                    finishCellById(target, cellId, CellStatus.ERROR, 1, "ERROR: ${e.message}")
                }
            }
        }
    }

    fun sendStdin(target: String, text: String) {
        val state = _uiState.value.forTarget(target)
        val cellId = state.activeCellId
        val activeCell = state.cells.firstOrNull { it.id == cellId }
        val lastLine = (activeCell?.pendingLine.orEmpty().ifBlank { activeCell?.lines?.lastOrNull().orEmpty() })
        val looksSecret = lastLine.contains("password", ignoreCase = true) ||
            lastLine.contains("passphrase", ignoreCase = true)
        val display = if (looksSecret && text.isNotEmpty()) "••••••" else text

        if (cellId != null) {
            appendLinesToCell(target, cellId, listOf("> $display"))
        }

        if (target == TERMINAL_HOST) {
            synchronized(lock) { localSessions[target] }?.sendRawLine(text)
        } else {
            val ws = synchronized(lock) { sockets[target] }
            ws?.send((text + "\n").toByteArray(Charsets.UTF_8).toByteString())
        }
    }

    fun sendControl(target: String, seq: String) {
        if (target == TERMINAL_HOST) {
            synchronized(lock) { localSessions[target] }?.sendControl(seq)
            if (seq == "\u0003") {
                finishActiveCell(target, CellStatus.STOPPED, 130, "^C")
            }
        } else {
            val ws = synchronized(lock) { sockets[target] }
            ws?.send(seq.toByteArray(Charsets.UTF_8).toByteString())
            if (seq == "\u0003") {
                finishActiveCell(target, CellStatus.STOPPED, 130, "^C")
            }
        }
    }

    fun closeAll() {
        val wsList: List<WebSocket>
        val localList: List<LocalTerminalSession>
        synchronized(lock) {
            wsList = sockets.values.toList()
            localList = localSessions.values.toList()
            sockets.clear()
            localSessions.clear()
            awaitingStart.clear()
            rawPending.clear()
        }
        wsList.forEach { it.close(1000, "app closed") }
        localList.forEach { it.stop() }
        saveSync()
    }

    private fun handleIncomingChunk(target: String, rawChunk: String) {
        // Strip terminal DSR/cursor query noise like ESC[6n and raw [6n.
        val cleanedChunk = rawChunk
            .replace(cursorQueryRegex, "")
            .replace("\r\n", "\n")

        val combined: String
        synchronized(lock) {
            combined = (rawPending[target].orEmpty()) + cleanedChunk
        }

        val endsWithNewline = combined.endsWith("\n")
        val rawSegments = combined.split("\n")
        val completeLines = rawSegments.dropLast(1)
        val trailingRaw = if (endsWithNewline) "" else rawSegments.lastOrNull().orEmpty()

        // Handle carriage-return overwrites (e.g. tqdm / pip progress bars) cleanly.
        val resolvedTrailing = trailingRaw.substringAfterLast('\r')

        synchronized(lock) {
            rawPending[target] = resolvedTrailing
        }

        val linesToAppend = mutableListOf<String>()
        var doneMatch: Triple<Long, Int, String>? = null
        var syntaxFailMsg: String? = null
        var sawCwdUpdate: String? = null

        for (rawLine in completeLines) {
            val line = rawLine.substringAfterLast('\r')

            // Standalone cwd announcement (e.g. from Host shell startup)
            val cwdOnly = cwdOnlyMarkerRegex.find(line)
            if (cwdOnly != null) {
                val p = cwdOnly.groupValues[1].trim()
                if (p.isNotEmpty()) sawCwdUpdate = p
                continue
            }

            // Start marker marks the exact end of PTY command echo.
            val startMatch = startMarkerRegex.find(line)
            if (startMatch != null) {
                val sid = startMatch.groupValues[1].toLongOrNull()
                synchronized(lock) {
                    if (awaitingStart[target] == sid) {
                        awaitingStart.remove(target)
                    }
                }
                continue
            }

            // While waiting for @@PD_S:<id>@@, drop 100% of PTY command echo lines!
            val waitingId = synchronized(lock) { awaitingStart[target] }
            if (waitingId != null) {
                // If shell rejected the command syntax before printf ran, surface it instead of hanging.
                val trimmed = line.trim()
                if (syntaxErrorRegex.containsMatchIn(trimmed)) {
                    synchronized(lock) { awaitingStart.remove(target) }
                    syntaxFailMsg = trimmed
                    linesToAppend.add(trimmed)
                }
                continue
            }

            val marker = doneMarkerRegex.find(line)
            if (marker != null) {
                val cid = marker.groupValues[1].toLongOrNull()
                val code = marker.groupValues[2].toIntOrNull() ?: 0
                val cwdVal = marker.groupValues[3].trim()
                if (cid != null) {
                    doneMatch = Triple(cid, code, cwdVal)
                }
                val before = line.substring(0, marker.range.first).trimEnd()
                if (before.isNotEmpty()) {
                    linesToAppend.add(before)
                }
                continue
            }

            // Drop any stray echoed marker text or bare busybox prompt.
            if (line.contains("@@PD_DONE:") || line.contains("@@PD_S:") || line.contains("@@PD_CWD:")) {
                continue
            }
            if (barePromptRegex.matches(line)) {
                continue
            }
            linesToAppend.add(line)
        }

        if (sawCwdUpdate != null) {
            updateTarget(target) { it.copy(currentCwd = sawCwdUpdate) }
        }

        val stillWaiting = synchronized(lock) { awaitingStart.containsKey(target) }
        val displayPending = if (
            stillWaiting ||
            resolvedTrailing.contains("@@PD_DONE:") ||
            resolvedTrailing.contains("@@PD_S:") ||
            resolvedTrailing.contains("@@PD_CWD:") ||
            barePromptRegex.matches(resolvedTrailing)
        ) {
            ""
        } else {
            resolvedTrailing
        }

        val currentActive = _uiState.value.forTarget(target).activeCellId
        if (currentActive != null) {
            if (linesToAppend.isNotEmpty() || displayPending.isNotEmpty() || doneMatch != null) {
                updateCell(target, currentActive) { cell ->
                    var nextLines = if (linesToAppend.isEmpty()) cell.lines else cell.lines + linesToAppend
                    var truncated = cell.truncatedCount
                    if (nextLines.size > MAX_LINES_PER_CELL) {
                        val drop = nextLines.size - MAX_LINES_PER_CELL
                        nextLines = nextLines.subList(drop, nextLines.size)
                        truncated += drop
                    }
                    cell.copy(
                        lines = nextLines,
                        pendingLine = displayPending,
                        truncatedCount = truncated
                    )
                }
            }
        } else if (linesToAppend.isNotEmpty()) {
            // Unsolicited shell output (e.g. Host shell startup banner or async notice)
            appendSystemNotice(target, "Session output", linesToAppend)
        }

        if (doneMatch != null) {
            val (cid, code, cwdVal) = doneMatch
            synchronized(lock) {
                awaitingStart.remove(target)
                rawPending[target] = ""
            }
            if (cwdVal.isNotEmpty()) {
                updateTarget(target) { it.copy(currentCwd = cwdVal) }
            }
            finishCellById(
                target,
                cid,
                if (code == 0) CellStatus.SUCCESS else CellStatus.ERROR,
                code,
                null
            )
        } else if (syntaxFailMsg != null && currentActive != null) {
            finishCellById(target, currentActive, CellStatus.ERROR, 2, null)
        } else if (linesToAppend.isNotEmpty()) {
            scheduleSave()
        }
    }

    private fun appendCleanedToCell(target: String, cellId: Long, raw: String, flushFinal: Boolean) {
        val parts = raw.replace(cursorQueryRegex, "").replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val lines = parts.dropLastWhile { it.isEmpty() }
        if (lines.isNotEmpty()) {
            appendLinesToCell(target, cellId, lines, clearPending = flushFinal)
        }
    }

    private fun appendLinesToCell(
        target: String,
        cellId: Long,
        newLines: List<String>,
        clearPending: Boolean = false
    ) {
        updateCell(target, cellId) { cell ->
            var next = cell.lines + newLines
            var truncated = cell.truncatedCount
            if (next.size > MAX_LINES_PER_CELL) {
                val drop = next.size - MAX_LINES_PER_CELL
                next = next.subList(drop, next.size)
                truncated += drop
            }
            cell.copy(
                lines = next,
                pendingLine = if (clearPending) "" else cell.pendingLine,
                truncatedCount = truncated
            )
        }
        scheduleSave()
    }

    private fun appendSystemNotice(target: String, title: String, lines: List<String>) {
        val filtered = lines.filter { it.isNotBlank() || lines.size > 1 }
        if (filtered.isEmpty()) return
        val now = System.currentTimeMillis()
        updateTarget(target) { st ->
            // Merge into the latest notice card if it's recent and a system notice to avoid clutter.
            val last = st.cells.lastOrNull()
            val updated = if (last != null && last.isSystemNotice && last.command == title && (now - last.startedAtMs) < 5000L) {
                st.cells.dropLast(1) + last.copy(
                    lines = (last.lines + filtered).takeLast(MAX_LINES_PER_CELL),
                    finishedAtMs = now
                )
            } else {
                val notice = TerminalCell(
                    id = idSeq.getAndIncrement(),
                    index = 0,
                    target = target,
                    command = title,
                    lines = filtered.takeLast(MAX_LINES_PER_CELL),
                    status = CellStatus.SUCCESS,
                    startedAtMs = now,
                    finishedAtMs = now,
                    isSystemNotice = true
                )
                (st.cells + notice).takeLast(MAX_CELLS_IN_MEMORY)
            }
            st.copy(cells = updated)
        }
        scheduleSave()
    }

    private fun finishActiveCell(target: String, status: CellStatus, exitCode: Int?, trailingLine: String?) {
        val activeId = _uiState.value.forTarget(target).activeCellId
        if (activeId != null) {
            finishCellById(target, activeId, status, exitCode, trailingLine)
        } else if (!trailingLine.isNullOrBlank()) {
            appendSystemNotice(target, "Status", listOf(trailingLine))
        }
    }

    private fun finishCellById(
        target: String,
        cellId: Long,
        status: CellStatus,
        exitCode: Int?,
        trailingLine: String?
    ) {
        updateTarget(target) { st ->
            val nextCells = st.cells.map { cell ->
                if (cell.id != cellId) cell
                else {
                    var lines = if (cell.pendingLine.isNotEmpty()) cell.lines + cell.pendingLine else cell.lines
                    if (!trailingLine.isNullOrBlank()) lines = lines + trailingLine
                    cell.copy(
                        lines = lines.takeLast(MAX_LINES_PER_CELL),
                        pendingLine = "",
                        status = status,
                        exitCode = exitCode ?: cell.exitCode,
                        finishedAtMs = System.currentTimeMillis()
                    )
                }
            }
            st.copy(
                cells = nextCells,
                activeCellId = if (st.activeCellId == cellId) null else st.activeCellId,
                sendToStdinMode = if (st.activeCellId == cellId) false else st.sendToStdinMode
            )
        }
        scheduleSave()
    }

    private fun updateCell(target: String, cellId: Long, transform: (TerminalCell) -> TerminalCell) {
        updateTarget(target) { st ->
            st.copy(cells = st.cells.map { if (it.id == cellId) transform(it) else it })
        }
    }

    private fun updateTarget(target: String, transform: (TerminalTargetState) -> TerminalTargetState) {
        _uiState.update { ui ->
            val cur = ui.sessions[target] ?: TerminalTargetState()
            ui.copy(sessions = ui.sessions + (target to transform(cur)))
        }
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch(Dispatchers.IO) {
            delay(500)
            saveSync()
        }
    }

    private fun saveSync() {
        runCatching {
            val snap = _uiState.value
            val trimmedCells = snap.sessions.mapValues { (_, st) ->
                st.cells.takeLast(MAX_PERSISTED_CELLS).map { c ->
                    c.copy(lines = c.lines.takeLast(MAX_PERSISTED_LINES), pendingLine = "")
                }
            }
            val payload = PersistedNotebook(
                nextCellId = idSeq.get(),
                commandHistory = snap.commandHistory.takeLast(MAX_HISTORY),
                cellsByTarget = trimmedCells,
                cwdByTarget = snap.sessions.mapValues { (_, st) -> st.currentCwd }
            )
            val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
            tmp.writeText(json.encodeToString(payload), Charsets.UTF_8)
            tmp.renameTo(storeFile)
        }
    }

    fun reloadFromDisk() {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        runCatching {
            if (!storeFile.exists()) return
            val payload = json.decodeFromString<PersistedNotebook>(storeFile.readText(Charsets.UTF_8))
            idSeq.set(maxOf(1L, payload.nextCellId))
            val restored = payload.cellsByTarget.mapValues { (_, list) ->
                list.map { c ->
                    if (c.status == CellStatus.RUNNING) {
                        c.copy(status = CellStatus.STOPPED, finishedAtMs = c.finishedAtMs ?: System.currentTimeMillis())
                    } else c
                }
            }
            val allTargets = (restored.keys + payload.cwdByTarget.keys).toSet()
            _uiState.value = TerminalUiState(
                sessions = allTargets.associateWith { key ->
                    TerminalTargetState(
                        cells = restored[key].orEmpty(),
                        currentCwd = payload.cwdByTarget[key].orEmpty()
                    )
                },
                commandHistory = payload.commandHistory
            )
        }
    }

    private fun wrapCommandWithDoneMarker(cmd: String, cellId: Long): String {
        val normalized = cmd.replace("\r\n", "\n").replace("\r", "\n").trimEnd()
        // Both start & done markers use format placeholders (%d / %s) so PTY command echo
        // never matches the executed marker regexes. Keeping `}; printf ...` on the same
        // line ensures the shell parses the full AST before starting interactive stdin.
        return "{\nprintf '@@PD_S:%d@@\\n' $cellId\n$normalized\n}; printf '\\n@@PD_DONE:%d:%d:%s@@\\n' $cellId $? \"\$PWD\"\n"
    }

    companion object {
        private const val MAX_HISTORY = 60
        private const val MAX_CELLS_IN_MEMORY = 50
        private const val MAX_LINES_PER_CELL = 1500
        private const val MAX_PERSISTED_CELLS = 30
        private const val MAX_PERSISTED_LINES = 400

        private val cursorQueryRegex = Regex("""\u001B\[6n|\[6n""")
        private val startMarkerRegex = Regex("""@@PD_S:(\d+)@@""")
        private val doneMarkerRegex = Regex("""@@PD_DONE:(\d+):(-?\d+):([^@]*)@@""")
        private val cwdOnlyMarkerRegex = Regex("""@@PD_CWD:([^@\r\n]*)@@""")
        private val syntaxErrorRegex = Regex("""^(?:/bin/sh:|sh:|ash:|bash:).*syntax error""", RegexOption.IGNORE_CASE)
        private val barePromptRegex = Regex("""^\s*(?:/[^\s#\$]*|~)\s*[#\$]\s*$""")
    }
}
