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

    fun resolvePaths(): VmPaths {
        val vmDir = File(context.filesDir, "vm")
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        return VmPaths(
            vmDir = vmDir,
            baseImage = File(vmDir, "base.qcow2"),
            userDisk = File(vmDir, "user.qcow2"),
            kernel = File(vmDir, "vmlinuz"),
            initramfs = File(vmDir, "initramfs"),
            qmpSocket = File(vmDir, "qmp.sock"),
            qemuBinary = File(nativeDir, "libqemu-system-aarch64.so"),
            nativeLibDir = nativeDir
        )
    }

    fun hasBundledAssets(): Boolean {
        val entries = runCatching { context.assets.list("vm")?.toSet() ?: emptySet() }.getOrDefault(emptySet())
        val hasBase = entries.contains("base.qcow2") || entries.contains("base.qcow2.gz")
        return entries.contains("vmlinuz") && entries.contains("initramfs") && hasBase
    }

    suspend fun ensureExtracted(onProgress: (String) -> Unit = {}): VmPaths = withContext(Dispatchers.IO) {
        val paths = resolvePaths()
        paths.vmDir.mkdirs()

        if (!paths.kernel.exists() && assetExists("vm/vmlinuz")) {
            onProgress("Extracting Linux kernel...")
            copyAsset("vm/vmlinuz", paths.kernel)
        }
        if (!paths.initramfs.exists() && assetExists("vm/initramfs")) {
            onProgress("Extracting initramfs...")
            copyAsset("vm/initramfs", paths.initramfs)
        }
        if (!paths.baseImage.exists()) {
            when {
                // aapt2 may transparently decompress .gz assets and drop the extension.
                assetExists("vm/base.qcow2") -> {
                    onProgress("Copying Alpine Docker image...")
                    copyAsset("vm/base.qcow2", paths.baseImage)
                }
                assetExists("vm/base.qcow2.gz") -> {
                    onProgress("Decompressing Alpine Docker image...")
                    gunzipAsset("vm/base.qcow2.gz", paths.baseImage)
                }
            }
        }
        // Only initialize user.qcow2 once so containers, images & volumes survive updates.
        if (!paths.userDisk.exists() && paths.baseImage.exists()) {
            onProgress("Initializing persistent disk...")
            paths.baseImage.copyTo(paths.userDisk, overwrite = false)
        }
        paths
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
