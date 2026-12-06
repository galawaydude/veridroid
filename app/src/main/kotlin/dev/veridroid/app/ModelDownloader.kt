package dev.veridroid.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Resumable HTTP Range downloader for GGUF weights into `filesDir/models/`
 * (plain filesystem path required for llama.cpp mmap) with SHA-256 verification.
 */
class ModelDownloader(private val modelsDir: File) {

    init {
        modelsDir.mkdirs()
    }

    suspend fun downloadAndVerify(
        url: String,
        filename: String,
        expectedSha256: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val target = File(modelsDir, filename)
        val part = File(modelsDir, "$filename.part")

        if (target.exists() && sha256(target).equals(expectedSha256, ignoreCase = true)) {
            return@withContext target
        }

        val existingBytes = if (part.exists()) part.length() else 0L
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            if (existingBytes > 0L) {
                setRequestProperty("Range", "bytes=$existingBytes-")
            }
        }

        try {
            val code = conn.responseCode
            val resuming = code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
            val contentLen = conn.contentLengthLong
            val total = if (contentLen > 0L) (if (resuming) existingBytes + contentLen else contentLen) else -1L

            RandomAccessFile(part, "rw").use { raf ->
                if (resuming) raf.seek(existingBytes) else raf.setLength(0L)
                var written = if (resuming) existingBytes else 0L
                val buf = ByteArray(64 * 1024)
                conn.inputStream.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        raf.write(buf, 0, read)
                        written += read
                        onProgress(written, total)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        val actualHash = sha256(part)
        if (!actualHash.equals(expectedSha256, ignoreCase = true)) {
            part.delete()
            error("SHA-256 mismatch for $filename: expected $expectedSha256, got $actualHash")
        }

        if (!part.renameTo(target)) {
            error("Failed to move verified model into place: $target")
        }
        target
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
