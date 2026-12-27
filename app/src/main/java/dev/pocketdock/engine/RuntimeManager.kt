package dev.pocketdock.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

@Serializable
data class RuntimeVersions(
    val qemuSource: String = "",
    val qemuSha256: String = "",
    val imageSource: String = "",
    val imageSha256: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Manages independently downloaded runtime dependencies under filesDir/runtime/
 * so QEMU, Alpine VM images, and updates work without recompiling the APK
 * (same sideload targetSdk=28 model as Termux).
 */
class RuntimeManager(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val runtimeDir: File get() = File(context.filesDir, "runtime")
    val binDir: File get() = File(runtimeDir, "bin")
    val libDir: File get() = File(runtimeDir, "lib")
    val vmRuntimeDir: File get() = File(runtimeDir, "vm")
    val downloadsDir: File get() = File(runtimeDir, "downloads")
    val homeDir: File get() = File(context.filesDir, "home")
    private val versionsFile: File get() = File(runtimeDir, "versions.json")

    fun ensureDirs() {
        runtimeDir.mkdirs()
        binDir.mkdirs()
        libDir.mkdirs()
        vmRuntimeDir.mkdirs()
        downloadsDir.mkdirs()
        homeDir.mkdirs()
    }

    fun loadVersions(): RuntimeVersions {
        if (!versionsFile.exists()) return RuntimeVersions()
        return runCatching {
            json.decodeFromString<RuntimeVersions>(versionsFile.readText())
        }.getOrDefault(RuntimeVersions())
    }

    private fun saveVersions(v: RuntimeVersions) {
        ensureDirs()
        versionsFile.writeText(json.encodeToString(v))
    }

    suspend fun downloadFile(
        url: String,
        destination: File,
        expectedSha256: String? = null,
        onLog: (String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            ensureDirs()
            require(url.startsWith("https://") || url.startsWith("http://")) {
                "URL must start with https:// or http://"
            }
            val tmp = File(destination.parentFile, "${destination.name}.part")
            destination.parentFile?.mkdirs()
            onLog("GET $url")
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} ${resp.message}")
                val body = resp.body ?: error("Empty response body")
                val total = body.contentLength()
                var downloaded = 0L
                var lastPct = -10
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloaded += n
                            if (total > 0) {
                                val pct = ((downloaded * 100) / total).toInt()
                                if (pct >= lastPct + 10 || pct == 100) {
                                    lastPct = pct
                                    onLog("  ${pct}% (${downloaded / (1024 * 1024)} / ${total / (1024 * 1024)} MB)")
                                }
                            } else if (downloaded % (5L * 1024 * 1024) < n) {
                                onLog("  downloaded ${downloaded / (1024 * 1024)} MB")
                            }
                        }
                    }
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                    tmp.delete()
                    error("SHA-256 mismatch!\n  expected: $expectedSha256\n  actual:   $actualSha")
                }
                onLog("Saved ${destination.name} (${downloaded / 1024} KB)")
                onLog("SHA-256: $actualSha")
                if (destination.exists()) destination.delete()
                if (!tmp.renameTo(destination)) error("Failed to move ${tmp.name} -> ${destination.name}")
                destination
            }
        }
    }

    suspend fun installQemuBundle(
        url: String,
        expectedSha256: String? = null,
        onLog: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val archiveName = url.substringAfterLast('/').substringBefore('?').ifBlank { "qemu-arm64.tar.gz" }
            val archive = File(downloadsDir, archiveName)
            downloadFile(url, archive, expectedSha256, onLog).getOrThrow()
            onLog("Extracting QEMU bundle into ${runtimeDir.absolutePath}...")
            val count = TarExtractor.extract(archive, runtimeDir)
            markExecutables()
            onLog("Extracted $count entries.")
            val current = loadVersions()
            saveVersions(
                current.copy(
                    qemuSource = url,
                    qemuSha256 = sha256(archive),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            val found = findQemuBinary()
            if (found != null) {
                onLog("OK: QEMU ready at ${found.absolutePath}")
            } else {
                onLog("WARN: No qemu-system-aarch64 / libqemu-system-aarch64.so found yet. Check archive layout.")
            }
        }
    }

    suspend fun installImageBundle(
        url: String,
        expectedSha256: String? = null,
        onLog: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val fileName = url.substringAfterLast('/').substringBefore('?').ifBlank { "alpine-vm.tar.gz" }
            val target = File(downloadsDir, fileName)
            downloadFile(url, target, expectedSha256, onLog).getOrThrow()
            val lower = fileName.lowercase()
            when {
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".tar") -> {
                    onLog("Extracting VM image bundle into ${vmRuntimeDir.absolutePath}...")
                    val count = TarExtractor.extract(target, vmRuntimeDir)
                    onLog("Extracted $count entries.")
                }
                lower.endsWith(".qcow2.gz") -> {
                    val out = File(vmRuntimeDir, "base.qcow2")
                    onLog("Decompressing ${target.name} -> base.qcow2...")
                    TarExtractor.extract(target, vmRuntimeDir)
                    if (!out.exists()) {
                        val extracted = File(vmRuntimeDir, target.name.removeSuffix(".gz"))
                        if (extracted.exists()) extracted.renameTo(out)
                    }
                }
                lower.endsWith(".qcow2") -> target.copyTo(File(vmRuntimeDir, "base.qcow2"), overwrite = true)
                lower.contains("vmlinuz") -> target.copyTo(File(vmRuntimeDir, "vmlinuz"), overwrite = true)
                lower.contains("initr") -> target.copyTo(File(vmRuntimeDir, "initramfs"), overwrite = true)
                else -> onLog("Downloaded to ${target.absolutePath}. Use `pocketdock extract` if archived.")
            }
            val current = loadVersions()
            saveVersions(
                current.copy(
                    imageSource = url,
                    imageSha256 = sha256(target),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            onLog("OK: VM image updated (persistent user.qcow2 is preserved).")
        }
    }

    suspend fun fetchText(url: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
        }
    }

    fun markExecutables() {
        binDir.listFiles()?.forEach {
            it.setExecutable(true, false)
            it.setReadable(true, false)
        }
        libDir.listFiles()?.forEach { f ->
            if (f.name.contains(".so")) {
                f.setExecutable(true, false)
                f.setReadable(true, false)
            }
        }
        runtimeDir.listFiles()?.forEach { f ->
            if (f.name.contains("qemu") || f.name.contains(".so")) {
                f.setExecutable(true, false)
                f.setReadable(true, false)
            }
        }
    }

    fun findQemuBinary(): File? {
        val candidates = listOf(
            File(binDir, "qemu-system-aarch64"),
            File(binDir, "libqemu-system-aarch64.so"),
            File(runtimeDir, "qemu-system-aarch64"),
            File(runtimeDir, "libqemu-system-aarch64.so"),
            File(context.applicationInfo.nativeLibraryDir, "libqemu-system-aarch64.so")
        )
        return candidates.firstOrNull { it.exists() && it.canExecute() }
            ?: candidates.firstOrNull { it.exists() }
    }

    fun librarySearchPath(): String {
        return listOf(
            libDir.absolutePath,
            runtimeDir.absolutePath,
            context.applicationInfo.nativeLibraryDir
        ).distinct().joinToString(":")
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun cleanDownloads(): Long {
        var freed = 0L
        downloadsDir.listFiles()?.forEach {
            freed += it.length()
            it.delete()
        }
        return freed
    }

    fun statusReport(paths: VmPaths): String {
        val versions = loadVersions()
        val hasBundled = AssetExtractor.hasBundledAssets(context)
        val qemuSrc = when {
            paths.qemuBinary.startsWith(runtimeDir) -> "runtime (updatable)"
            paths.qemuInstalled -> "APK bundled"
            else -> "MISSING"
        }
        val imgSrc = when {
            paths.baseImage.startsWith(vmRuntimeDir) || paths.kernel.startsWith(vmRuntimeDir) -> "runtime (updatable)"
            paths.imageInstalled -> "extracted / ready"
            hasBundled -> "APK bundled (extracts on start)"
            else -> "MISSING"
        }
        return buildString {
            appendLine("== Runtime Status ==")
            appendLine("  PREFIX     ${runtimeDir.absolutePath}")
            appendLine("  HOME       ${homeDir.absolutePath}")
            appendLine("  QEMU       $qemuSrc")
            appendLine("  EXEC_OK    ${paths.qemuInstalled}")
            appendLine("  VM_IMAGE   $imgSrc")
            appendLine("  KERNEL     ${if (paths.kernel.exists()) "OK (${paths.kernel.length() / 1024} KB)" else if (hasBundled) "bundled" else "MISSING"}")
            appendLine("  INITRAMFS  ${if (paths.initramfs.exists()) "OK (${paths.initramfs.length() / 1024} KB)" else if (hasBundled) "bundled" else "MISSING"}")
            appendLine("  BASE_IMG   ${if (paths.baseImage.exists()) "OK (${paths.baseImage.length() / (1024 * 1024)} MB)" else if (hasBundled) "bundled" else "MISSING"}")
            appendLine("  USER_DISK  ${if (paths.userDisk.exists()) "OK (${paths.userDisk.length() / (1024 * 1024)} MB)" else "pending"}")
            if (versions.qemuSource.isNotBlank()) appendLine("  QEMU_URL   ${versions.qemuSource}")
            if (versions.imageSource.isNotBlank()) appendLine("  IMAGE_URL  ${versions.imageSource}")
        }.trimEnd()
    }
}
