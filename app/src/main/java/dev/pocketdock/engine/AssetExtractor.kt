package dev.pocketdock.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

data class VmPaths(
    val vmDir: File,
    val baseImage: File,
    val userDisk: File,
    val kernel: File,
    val initramfs: File,
    val qmpSocket: File,
    val qemuBinary: File,
    val nativeLibDir: File
) {
    val qemuInstalled: Boolean get() = qemuBinary.exists() && qemuBinary.canExecute()
    val imageInstalled: Boolean get() = kernel.exists() && initramfs.exists() && (userDisk.exists() || baseImage.exists())
}

/**
 * Extracts Alpine VM kernel/initrd/base disk from APK assets/vm/ on first run
 * while keeping persistent user.qcow2 intact across app updates.
 */
class AssetExtractor(private val context: Context) {
    private val runtimeManager = RuntimeManager(context)

    fun resolvePaths(): VmPaths {
        val vmDir = File(context.filesDir, "vm")
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val rtVm = runtimeManager.vmRuntimeDir

        val kernel = File(rtVm, "vmlinuz").takeIf { it.exists() } ?: File(vmDir, "vmlinuz")
        val initramfs = File(rtVm, "initramfs").takeIf { it.exists() } ?: File(vmDir, "initramfs")
        val baseImage = File(rtVm, "base.qcow2").takeIf { it.exists() } ?: File(vmDir, "base.qcow2")
        val qemuBinary = runtimeManager.findQemuBinary() ?: File(nativeDir, "libqemu-system-aarch64.so")

        return VmPaths(
            vmDir = vmDir,
            baseImage = baseImage,
            userDisk = File(vmDir, "user.qcow2"),
            kernel = kernel,
            initramfs = initramfs,
            qmpSocket = File(vmDir, "qmp.sock"),
            qemuBinary = qemuBinary,
            nativeLibDir = nativeDir
        )
    }

    fun hasBundledAssets(): Boolean = hasBundledAssets(context)

    companion object {
        fun hasBundledAssets(context: Context): Boolean {
            val entries = runCatching { context.assets.list("vm")?.toSet() ?: emptySet() }.getOrDefault(emptySet())
            val hasBase = entries.contains("base.qcow2") || entries.contains("base.qcow2.gz")
            return entries.contains("vmlinuz") && entries.contains("initramfs") && hasBase
        }
    }

    suspend fun ensureExtracted(onProgress: (String) -> Unit = {}): VmPaths = withContext(Dispatchers.IO) {
        val vmDir = File(context.filesDir, "vm").apply { mkdirs() }
        val current = resolvePaths()

        val bundledManifest = readAssetText("vm/manifest.json")
        val localManifestFile = File(vmDir, "manifest.json")
        val localManifest = if (localManifestFile.exists()) localManifestFile.readText() else null
        val manifestChanged = bundledManifest != null && bundledManifest != localManifest

        val usingRuntimeKernel = current.kernel.startsWith(runtimeManager.vmRuntimeDir)
        if ((!current.kernel.exists() || (manifestChanged && !usingRuntimeKernel)) && assetExists("vm/vmlinuz")) {
            onProgress("Extracting Linux kernel...")
            copyAsset("vm/vmlinuz", File(vmDir, "vmlinuz"))
        }
        val usingRuntimeInitrd = current.initramfs.startsWith(runtimeManager.vmRuntimeDir)
        if ((!current.initramfs.exists() || (manifestChanged && !usingRuntimeInitrd)) && assetExists("vm/initramfs")) {
            onProgress("Extracting initramfs...")
            copyAsset("vm/initramfs", File(vmDir, "initramfs"))
        }
        if (manifestChanged && bundledManifest != null) {
            localManifestFile.writeText(bundledManifest)
        }
        if (!current.baseImage.exists()) {
            when {
                // aapt2 may transparently decompress .gz assets and drop the extension.
                assetExists("vm/base.qcow2") -> {
                    onProgress("Copying Alpine Docker image...")
                    copyAsset("vm/base.qcow2", File(vmDir, "base.qcow2"))
                }
                assetExists("vm/base.qcow2.gz") -> {
                    onProgress("Decompressing Alpine Docker image...")
                    gunzipAsset("vm/base.qcow2.gz", File(vmDir, "base.qcow2"))
                }
            }
        }
        val resolved = resolvePaths()
        // Only initialize user.qcow2 once so containers, images & volumes survive runtime/base updates.
        if (!resolved.userDisk.exists() && resolved.baseImage.exists()) {
            onProgress("Initializing persistent disk...")
            resolved.baseImage.copyTo(resolved.userDisk, overwrite = false)
        }
        resolved
    }

    private fun readAssetText(path: String): String? {
        return runCatching {
            context.assets.open(path).bufferedReader().use { it.readText() }
        }.getOrNull()
    }

    private fun assetExists(path: String): Boolean {
        return runCatching {
            context.assets.open(path).use { true }
        }.getOrDefault(false)
    }

    private fun copyAsset(assetPath: String, dest: File) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
        }
        tmp.renameTo(dest)
    }

    private fun gunzipAsset(assetPath: String, dest: File) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        context.assets.open(assetPath).use { raw ->
            GZIPInputStream(raw, 64 * 1024).use { gz ->
                FileOutputStream(tmp).use { output -> gz.copyTo(output, 64 * 1024) }
            }
        }
        tmp.renameTo(dest)
    }
}
