package com.techbysh.phonebuddy.core.modelmanager

import com.techbysh.phonebuddy.core.gateway.ModelFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

class VerificationException(message: String) : IOException(message)

/**
 * Resumable HTTP-range downloader with SHA-256 verification. Model files are untrusted input:
 * size and hash must match the catalog and the format magic must be right before the file is
 * moved into place.
 */
class Downloader(private val http: OkHttpClient) {

    /**
     * Downloads [file] to [dest] via `dest.part`, resuming if a partial file exists.
     * [onProgress] receives (bytesDone, bytesTotal).
     */
    suspend fun download(
        file: CatalogFile,
        dest: File,
        expectedSha256: String,
        format: ModelFormat,
        bearer: String? = null,
        onProgress: suspend (Long, Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (dest.exists() && dest.length() == file.sizeBytes && sha256(dest) == expectedSha256) return@withContext
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        if (part.length() > file.sizeBytes) part.delete()

        var attempt = 0
        while (part.length() < file.sizeBytes) {
            ensureActive()
            try {
                fetchRange(file, part, bearer, onProgress)
                attempt = 0
            } catch (e: IOException) {
                if (e is VerificationException || ++attempt > MAX_RETRIES) throw e
                kotlinx.coroutines.delay(1_000L shl attempt)
            }
        }
        if (part.length() != file.sizeBytes) throw VerificationException("Size mismatch for ${file.name}")
        val actual = sha256(part)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            part.delete()
            throw VerificationException("SHA-256 mismatch for ${file.name}")
        }
        checkMagic(part, format, file.role)
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw IOException("Could not move ${file.name} into place")
    }

    private suspend fun fetchRange(file: CatalogFile, part: File, bearer: String?, onProgress: suspend (Long, Long) -> Unit) {
        val start = part.length()
        val req = Request.Builder().url(file.url)
            .header("Range", "bytes=$start-")
            .apply { bearer?.let { header("Authorization", "Bearer $it") } }
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) throw VerificationException("Access denied (HTTP ${resp.code}). Gated models need a Hugging Face token with the license accepted.")
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            // 206 = server honoured the range; 200 = full body, restart from zero.
            val offset = if (resp.code == 206) start else 0L
            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(offset)
                raf.seek(offset)
                val src = resp.body.byteStream()
                val buf = ByteArray(1 shl 16)
                var done = offset
                var lastReport = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    if (done + n > file.sizeBytes) throw VerificationException("Server sent more data than expected")
                    raf.write(buf, 0, n)
                    done += n
                    if (done - lastReport >= REPORT_EVERY || done == file.sizeBytes) {
                        lastReport = done
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        onProgress(done, file.sizeBytes)
                    }
                }
            }
        }
    }

    /** Resolves the SHA-256 of a gated Hugging Face file via the repo tree API (needs the token). */
    suspend fun resolveHfSha256(repo: String, fileName: String, token: String?): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("https://huggingface.co/api/models/$repo/tree/main")
            .apply { token?.let { header("Authorization", "Bearer $it") } }.build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw VerificationException("Could not read file list for $repo (HTTP ${resp.code})")
            val entries = Json.parseToJsonElement(resp.body.string()).jsonArray
            val entry = entries.map { it.jsonObject }.firstOrNull { it["path"]?.jsonPrimitive?.contentOrNull == fileName }
                ?: throw VerificationException("$fileName not found in $repo")
            val sha = (entry["lfs"] as? JsonObject)?.get("oid")?.jsonPrimitive?.contentOrNull
            if (sha == null || !Regex("^[0-9a-f]{64}$").matches(sha)) throw VerificationException("No SHA-256 published for $fileName")
            sha
        }
    }

    companion object {
        private const val MAX_RETRIES = 5
        private const val REPORT_EVERY = 1L shl 20

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(f).use { s ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** GGUF files start with ASCII "GGUF". LiteRT-LM containers are validated by the engine on load. */
        fun checkMagic(f: File, format: ModelFormat, role: String) {
            if (format != ModelFormat.GGUF && format != ModelFormat.SD_GGUF) {
                // ESRGAN .pth files are zip archives (PyTorch format).
                if (format == ModelFormat.ESRGAN) {
                    val head = ByteArray(2)
                    FileInputStream(f).use { if (it.read(head) != 2) throw VerificationException("File too short") }
                    if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) throw VerificationException("Not a PyTorch checkpoint ($role)")
                }
                return
            }
            val head = ByteArray(4)
            FileInputStream(f).use { if (it.read(head) != 4) throw VerificationException("File too short") }
            if (!head.contentEquals("GGUF".toByteArray())) throw VerificationException("Not a GGUF file ($role)")
        }
    }
}
