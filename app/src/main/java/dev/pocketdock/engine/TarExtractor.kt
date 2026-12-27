package dev.pocketdock.engine

import android.system.Os
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Minimal dependency-free POSIX/ustar tar and .tar.gz extractor with path-traversal protection.
 * Lets PocketDock unpack downloaded QEMU/Alpine runtime bundles directly inside the terminal
 * without requiring an external tar/gzip binary.
 */
object TarExtractor {

    fun extract(archive: File, destDir: File, onFile: (String) -> Unit = {}): Int {
        destDir.mkdirs()
        val lower = archive.name.lowercase()
        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                FileInputStream(archive).use { fis ->
                    GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                        extractTarStream(gz, destDir, onFile)
                    }
                }
            }
            lower.endsWith(".tar") -> {
                BufferedInputStream(FileInputStream(archive), 64 * 1024).use { bis ->
                    extractTarStream(bis, destDir, onFile)
                }
            }
            lower.endsWith(".gz") -> {
                val outName = archive.name.removeSuffix(".gz").removeSuffix(".GZ")
                val target = safeResolve(destDir, outName)
                target.parentFile?.mkdirs()
                FileInputStream(archive).use { fis ->
                    GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                        FileOutputStream(target).use { out -> gz.copyTo(out, 64 * 1024) }
                    }
                }
                onFile(outName)
                1
            }
            else -> throw IllegalArgumentException("Unsupported archive format: ${archive.name}")
        }
    }

    internal fun extractTarStream(
        input: InputStream,
        destDir: File,
        onFile: (String) -> Unit = {}
    ): Int {
        val header = ByteArray(512)
        val buffer = ByteArray(32 * 1024)
        var count = 0
        var pendingLongName: String? = null

        while (true) {
            val read = readFully(input, header)
            if (read == 0 || isAllZero(header)) break
            if (read < 512) throw IllegalStateException("Truncated tar header")

            val rawName = parseTarName(header)
            val name = pendingLongName ?: rawName
            pendingLongName = null

            val mode = parseOctal(header, 100, 8)
            val size = parseOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()

            // GNU long filename metadata entry
            if (typeFlag == 'L') {
                val bytes = ByteArray(size.toInt())
                readFully(input, bytes)
                pendingLongName = String(bytes, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                skipPadding(input, size)
                continue
            }

            val cleanName = name.removePrefix("./").trimStart('/')
            if (cleanName.isBlank()) {
                skipBytesAndPadding(input, size)
                continue
            }

            val target = safeResolve(destDir, cleanName)
            when (typeFlag) {
                '5' -> {
                    target.mkdirs()
                    skipBytesAndPadding(input, size)
                }
                '2' -> { // symlink
                    val linkTarget = parseCString(header, 157, 100)
                    target.parentFile?.mkdirs()
                    if (target.exists()) target.delete()
                    runCatching { Os.symlink(linkTarget, target.absolutePath) }
                    skipBytesAndPadding(input, size)
                    count++
                }
                '0', '\u0000' -> {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out ->
                        var remaining = size
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                            val n = input.read(buffer, 0, toRead)
                            if (n <= 0) throw IllegalStateException("Truncated tar entry: $cleanName")
                            out.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                    skipPadding(input, size)
                    // Preserve executable bit if set in tar mode
                    val exec = (mode and 0b001_000_000L) != 0L || (mode and 0b000_001_000L) != 0L
                    target.setExecutable(exec, false)
                    target.setReadable(true, false)
                    onFile(cleanName)
                    count++
                }
                else -> {
                    skipBytesAndPadding(input, size)
                }
            }
        }
        return count
    }

    internal fun safeResolve(destDir: File, entryName: String): File {
        val base = destDir.canonicalFile
        val resolved = File(base, entryName).canonicalFile
        if (resolved.path != base.path && !resolved.path.startsWith(base.path + File.separator)) {
            throw SecurityException("Blocked path traversal entry: $entryName")
        }
        return resolved
    }

    private fun parseTarName(header: ByteArray): String {
        val name = parseCString(header, 0, 100)
        val prefix = parseCString(header, 345, 155)
        return if (prefix.isNotEmpty()) "$prefix/$name" else name
    }

    private fun parseCString(buf: ByteArray, offset: Int, len: Int): String {
        var end = offset
        val limit = offset + len
        while (end < limit && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, len: Int): Long {
        val s = parseCString(buf, offset, len).trim()
        if (s.isEmpty()) return 0L
        return s.toLongOrNull(8) ?: 0L
    }

    private fun isAllZero(buf: ByteArray): Boolean = buf.all { it == 0.toByte() }

    private fun readFully(input: InputStream, dest: ByteArray): Int {
        var total = 0
        while (total < dest.size) {
            val n = input.read(dest, total, dest.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val rem = (512L - (size % 512L)) % 512L
        if (rem > 0) skipExact(input, rem)
    }

    private fun skipBytesAndPadding(input: InputStream, size: Long) {
        if (size > 0) skipExact(input, size)
        skipPadding(input, size)
    }

    private fun skipExact(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(4096)
        while (remaining > 0) {
            val n = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (n <= 0) break
            remaining -= n
        }
    }
}
