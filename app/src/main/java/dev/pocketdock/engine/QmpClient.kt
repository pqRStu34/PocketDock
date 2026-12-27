package dev.pocketdock.engine

import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Minimal QEMU Machine Protocol (QMP) client over a filesystem Unix domain socket.
 * Enables dynamic SLIRP port forwarding without restarting the guest VM.
 */
class QmpClient(private val socketFile: File) {

    suspend fun addHostForward(
        bindAddress: String,
        hostPort: Int,
        guestPort: Int,
        protocol: String = "tcp"
    ): Result<String> = withContext(Dispatchers.IO) {
        val hmp = formatHostFwdAdd(bindAddress, hostPort, guestPort, protocol)
        runHmpCommand(hmp)
    }

    suspend fun removeHostForward(
        bindAddress: String,
        hostPort: Int,
        protocol: String = "tcp"
    ): Result<String> = withContext(Dispatchers.IO) {
        val hmp = formatHostFwdRemove(bindAddress, hostPort, protocol)
        runHmpCommand(hmp)
    }

    suspend fun powerDown(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            withSession { reader, writer ->
                sendJson(writer, JSONObject().put("execute", "system_powerdown"))
                readResponse(reader)
            }
            Unit
        }
    }

    private fun runHmpCommand(commandLine: String): Result<String> = runCatching {
        withSession { reader, writer ->
            val cmd = JSONObject()
                .put("execute", "human-monitor-command")
                .put("arguments", JSONObject().put("command-line", commandLine))
            sendJson(writer, cmd)
            val resp = readResponse(reader)
            resp.optString("return", "")
        }
    }

    private fun <T> withSession(block: (BufferedReader, BufferedWriter) -> T): T {
        if (!socketFile.exists()) {
            error("QMP socket not found: ${socketFile.absolutePath}")
        }
        LocalSocket().use { socket ->
            socket.connect(
                LocalSocketAddress(
                    socketFile.absolutePath,
                    LocalSocketAddress.Namespace.FILESYSTEM
                )
            )
            socket.soTimeout = 4000
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            // Consume QMP greeting banner
            reader.readLine()
            sendJson(writer, JSONObject().put("execute", "qmp_capabilities"))
            readResponse(reader)
            return block(reader, writer)
        }
    }

    private fun sendJson(writer: BufferedWriter, obj: JSONObject) {
        writer.write(obj.toString())
        writer.write("\r\n")
        writer.flush()
    }

    private fun readResponse(reader: BufferedReader): JSONObject {
        repeat(16) {
            val line = reader.readLine() ?: error("QMP connection closed unexpectedly")
            if (line.isBlank()) return@repeat
            val json = JSONObject(line)
            if (json.has("event")) return@repeat
            if (json.has("error")) {
                error("QMP error: ${json.getJSONObject("error").optString("desc")}")
            }
            return json
        }
        error("Timed out waiting for QMP response")
    }

    companion object {
        const val CONTROL_PORT = 7080

        fun formatHostFwdAdd(
            bindAddress: String,
            hostPort: Int,
            guestPort: Int,
            protocol: String = "tcp"
        ): String {
            require(hostPort in 1024..65535) { "Host port must be in 1024..65535 (got $hostPort)" }
            require(guestPort in 1..65535) { "Guest port must be in 1..65535 (got $guestPort)" }
            require(hostPort != CONTROL_PORT) { "Port $CONTROL_PORT is reserved for the internal control API" }
            val safeProto = if (protocol.equals("udp", ignoreCase = true)) "udp" else "tcp"
            val safeBind = if (bindAddress == "0.0.0.0") "0.0.0.0" else "127.0.0.1"
            return "hostfwd_add $safeProto:$safeBind:$hostPort-:$guestPort"
        }

        fun formatHostFwdRemove(
            bindAddress: String,
            hostPort: Int,
            protocol: String = "tcp"
        ): String {
            require(hostPort in 1024..65535) { "Host port must be in 1024..65535 (got $hostPort)" }
            require(hostPort != CONTROL_PORT) { "Port $CONTROL_PORT is reserved" }
            val safeProto = if (protocol.equals("udp", ignoreCase = true)) "udp" else "tcp"
            val safeBind = if (bindAddress == "0.0.0.0") "0.0.0.0" else "127.0.0.1"
            return "hostfwd_remove $safeProto:$safeBind:$hostPort"
        }
    }
}
