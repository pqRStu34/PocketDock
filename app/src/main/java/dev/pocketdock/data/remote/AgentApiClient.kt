package dev.pocketdock.data.remote

import dev.pocketdock.data.model.ContainerSummary
import dev.pocketdock.data.model.HealthResponse
import dev.pocketdock.data.model.ImageSummary
import dev.pocketdock.data.model.LogEntry
import dev.pocketdock.data.model.StackSummary
import dev.pocketdock.data.model.StatsResponse
import dev.pocketdock.data.model.VolumeSummary
import dev.pocketdock.data.model.WorkspaceJob
import dev.pocketdock.data.model.WorkspaceListResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
data class RunContainerPayload(
    val name: String = "",
    val image: String,
    val env: List<String> = emptyList(),
    val ports: Map<String, Int> = emptyMap(),
    val volumes: List<String> = emptyList(),
    val restartPolicy: String = "unless-stopped",
    val cmd: List<String> = emptyList()
)

@Serializable
private data class PullPayload(val image: String)

@Serializable
private data class SaveStackPayload(val composeYaml: String, val envContent: String)

@Serializable
private data class TerminalExecPayload(val container: String = "", val command: String, val cwd: String = "")

@Serializable
private data class MkdirPayload(val path: String)

@Serializable
private data class SaveFilePayload(val path: String, val content: String)

@Serializable
private data class RunFilePayload(val path: String, val args: List<String> = emptyList())

@Serializable
private data class InstallRuntimePayload(val runtime: String)

class AgentApiClient(
    private val baseUrl: String = "http://127.0.0.1:7080",
    private val tokenProvider: () -> String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val streamClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private fun Request.Builder.withAuth(): Request.Builder {
        val tok = tokenProvider()
        if (tok.isNotBlank()) {
            header("Authorization", "Bearer $tok")
        }
        return this
    }

    suspend fun health(): Result<HealthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("$baseUrl/health").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                json.decodeFromString<HealthResponse>(resp.body?.string().orEmpty())
            }
        }
    }

    suspend fun stats(): Result<StatsResponse> = getJson("/v1/system/stats")

    suspend fun listContainers(all: Boolean = true): Result<List<ContainerSummary>> =
        getJson("/v1/containers?all=$all")

    suspend fun containerAction(id: String, action: String): Result<Unit> =
        postEmpty("/v1/containers/$id/$action")

    suspend fun deleteContainer(id: String, force: Boolean = true): Result<Unit> =
        delete("/v1/containers/$id?force=$force")

    suspend fun runContainer(payload: RunContainerPayload): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(payload).toRequestBody(jsonMedia)
            val req = Request.Builder().url("$baseUrl/v1/containers/run").withAuth().post(body).build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: $text")
                json.decodeFromString<JsonObject>(text)["id"]?.jsonPrimitive?.content.orEmpty()
            }
        }
    }

    suspend fun listImages(): Result<List<ImageSummary>> = getJson("/v1/images")

    suspend fun deleteImage(id: String, force: Boolean = true): Result<Unit> =
        delete("/v1/images/${java.net.URLEncoder.encode(id, "UTF-8")}?force=$force")

    suspend fun listVolumes(): Result<List<VolumeSummary>> = getJson("/v1/volumes")

    suspend fun deleteVolume(name: String, force: Boolean = false): Result<Unit> =
        delete("/v1/volumes/$name?force=$force")

    suspend fun listStacks(): Result<List<StackSummary>> = getJson("/v1/stacks")

    suspend fun getStack(name: String): Result<StackSummary> = getJson("/v1/stacks/$name")

    suspend fun saveStack(name: String, composeYaml: String, envContent: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(SaveStackPayload(composeYaml, envContent)).toRequestBody(jsonMedia)
                val req = Request.Builder().url("$baseUrl/v1/stacks/$name").withAuth().put(body).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string()}")
                }
            }
        }

    suspend fun deleteStack(name: String): Result<Unit> = delete("/v1/stacks/$name")

    fun streamContainerLogs(containerId: String, tail: Int = 200): Flow<LogEntry> =
        streamSse(
            Request.Builder()
                .url("$baseUrl/v1/containers/$containerId/logs?tail=$tail&follow=true")
                .withAuth()
                .get()
                .build()
        ) { event, data ->
            when (event) {
                "log" -> runCatching {
                    val obj = json.decodeFromString<JsonObject>(data)
                    LogEntry(
                        stream = obj["stream"]?.jsonPrimitive?.content ?: "stdout",
                        line = obj["line"]?.jsonPrimitive?.content.orEmpty()
                    )
                }.getOrElse { LogEntry("stdout", data) }
                "error" -> LogEntry("stderr", "ERROR: $data")
                else -> null
            }
        }

    fun pullImageStream(image: String): Flow<String> =
        streamSse(
            Request.Builder()
                .url("$baseUrl/v1/containers/pull")
                .withAuth()
                .post(json.encodeToString(PullPayload(image)).toRequestBody(jsonMedia))
                .build()
        ) { event, data ->
            when (event) {
                "progress" -> runCatching {
                    val obj = json.decodeFromString<JsonObject>(data)
                    val status = obj["status"]?.jsonPrimitive?.content.orEmpty()
                    val prog = obj["progress"]?.jsonPrimitive?.content.orEmpty()
                    "$status $prog".trim()
                }.getOrElse { data }
                "error" -> "ERROR: $data"
                "done" -> "Pull completed."
                else -> null
            }
        }

    fun streamStackAction(name: String, action: String): Flow<String> =
        streamSse(
            Request.Builder()
                .url("$baseUrl/v1/stacks/$name/$action")
                .withAuth()
                .post("".toRequestBody(null))
                .build()
        ) { event, data ->
            when (event) {
                "output" -> runCatching {
                    json.decodeFromString<JsonObject>(data)["line"]?.jsonPrimitive?.content.orEmpty()
                }.getOrElse { data }
                "error" -> "ERROR: $data"
                "done" -> "Stack $action completed."
                else -> null
            }
        }

    fun openTerminalWebSocket(
        containerId: String?,
        listener: WebSocketListener
    ): WebSocket {
        val wsBase = baseUrl.replaceFirst("http://", "ws://").replaceFirst("https://", "wss://")
        val query = if (!containerId.isNullOrBlank()) "?container=$containerId" else ""
        val req = Request.Builder()
            .url("$wsBase/v1/terminal/ws$query")
            .withAuth()
            .build()
        return streamClient.newWebSocket(req, listener)
    }

    suspend fun execTerminalCommand(containerId: String?, command: String, cwd: String = ""): Result<Pair<String, Int>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = json.encodeToString(
                    TerminalExecPayload(
                        container = containerId.orEmpty(),
                        command = command,
                        cwd = cwd
                    )
                )
                val req = Request.Builder()
                    .url("$baseUrl/v1/terminal/exec")
                    .withAuth()
                    .post(payload.toRequestBody(jsonMedia))
                    .build()
                client.newBuilder()
                    .readTimeout(65, TimeUnit.SECONDS)
                    .build()
                    .newCall(req)
                    .execute()
                    .use { resp ->
                        val text = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) error("HTTP ${resp.code}: $text")
                        val obj = json.decodeFromString<JsonObject>(text)
                        val out = obj["output"]?.jsonPrimitive?.content.orEmpty()
                        val code = obj["exitCode"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                        out to code
                    }
            }
        }

    suspend fun listWorkspace(path: String): Result<WorkspaceListResponse> =
        getJson("/v1/workspace/list?path=${encodeQuery(path)}")

    suspend fun mkdirWorkspace(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(MkdirPayload(path)).toRequestBody(jsonMedia)
            val req = Request.Builder().url("$baseUrl/v1/workspace/mkdir").withAuth().post(body).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string()}")
            }
        }
    }

    suspend fun readWorkspaceFile(path: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/v1/workspace/file?path=${encodeQuery(path)}")
                .withAuth()
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: $text")
                json.decodeFromString<JsonObject>(text)["content"]?.jsonPrimitive?.content.orEmpty()
            }
        }
    }

    suspend fun saveWorkspaceFile(path: String, content: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(SaveFilePayload(path, content)).toRequestBody(jsonMedia)
            val req = Request.Builder().url("$baseUrl/v1/workspace/file").withAuth().put(body).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string()}")
            }
        }
    }

    suspend fun deleteWorkspaceEntry(path: String): Result<Unit> =
        delete("/v1/workspace/entry?path=${encodeQuery(path)}")

    fun streamRunWorkspaceFile(path: String, args: List<String> = emptyList()): Flow<String> =
        streamSse(
            Request.Builder()
                .url("$baseUrl/v1/workspace/run")
                .withAuth()
                .post(json.encodeToString(RunFilePayload(path, args)).toRequestBody(jsonMedia))
                .build()
        ) { event, data ->
            when (event) {
                "output" -> runCatching {
                    json.decodeFromString<JsonObject>(data)["line"]?.jsonPrimitive?.content.orEmpty()
                }.getOrElse { data }
                "error" -> runCatching {
                    val err = json.decodeFromString<JsonObject>(data)["error"]?.jsonPrimitive?.content
                    "ERROR: ${err ?: data}"
                }.getOrElse { "ERROR: $data" }
                "done" -> "Run completed."
                else -> null
            }
        }

    fun streamInstallRuntime(runtime: String): Flow<String> =
        streamSse(
            Request.Builder()
                .url("$baseUrl/v1/workspace/install-runtime")
                .withAuth()
                .post(json.encodeToString(InstallRuntimePayload(runtime)).toRequestBody(jsonMedia))
                .build()
        ) { event, data ->
            when (event) {
                "output" -> runCatching {
                    json.decodeFromString<JsonObject>(data)["line"]?.jsonPrimitive?.content.orEmpty()
                }.getOrElse { data }
                "error" -> runCatching {
                    val err = json.decodeFromString<JsonObject>(data)["error"]?.jsonPrimitive?.content
                    "ERROR: ${err ?: data}"
                }.getOrElse { "ERROR: $data" }
                "done" -> "Install completed."
                else -> null
            }
        }

    suspend fun listWorkspaceJobs(): Result<List<WorkspaceJob>> = getJson("/v1/workspace/jobs")

    suspend fun startWorkspaceJob(path: String, args: List<String> = emptyList()): Result<WorkspaceJob> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(RunFilePayload(path, args)).toRequestBody(jsonMedia)
                val req = Request.Builder().url("$baseUrl/v1/workspace/jobs").withAuth().post(body).build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: $text")
                    json.decodeFromString<WorkspaceJob>(text)
                }
            }
        }

    suspend fun stopWorkspaceJob(id: String): Result<Unit> =
        postEmpty("/v1/workspace/jobs/${encodeQuery(id)}/stop")

    suspend fun getWorkspaceJobLogs(id: String, tail: Int = 200): Result<Pair<String, Boolean>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("$baseUrl/v1/workspace/jobs/${encodeQuery(id)}/logs?tail=$tail")
                    .withAuth()
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: $text")
                    val obj = json.decodeFromString<JsonObject>(text)
                    val logs = obj["logs"]?.jsonPrimitive?.content.orEmpty()
                    val running = obj["running"]?.jsonPrimitive?.booleanOrNull ?: false
                    logs to running
                }
            }
        }

    private fun encodeQuery(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun <T> streamSse(
        request: Request,
        mapper: (event: String, data: String) -> T?
    ): Flow<T> = callbackFlow {
        val call = streamClient.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!call.isCanceled()) close(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        close(IOException("HTTP ${resp.code}: ${resp.body?.string()}"))
                        return
                    }
                    val source = resp.body?.source() ?: run {
                        close()
                        return
                    }
                    var event = "message"
                    while (!source.exhausted() && !call.isCanceled()) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> {
                                val data = line.removePrefix("data:").trim()
                                mapper(event, data)?.let { trySend(it) }
                            }
                            line.isBlank() -> event = "message"
                        }
                    }
                }
                close()
            }
        })
        awaitClose { call.cancel() }
    }

    private suspend inline fun <reified T> getJson(path: String): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("$baseUrl$path").withAuth().get().build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: $text")
                json.decodeFromString<T>(text)
            }
        }
    }

    private suspend fun postEmpty(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("$baseUrl$path").withAuth().post("".toRequestBody(null)).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string()}")
            }
        }
    }

    private suspend fun delete(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("$baseUrl$path").withAuth().delete().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.body?.string()}")
            }
        }
    }
}
