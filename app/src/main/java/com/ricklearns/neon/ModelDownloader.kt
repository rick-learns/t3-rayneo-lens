package com.ricklearns.neon

import android.content.Context
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Fetches the pinned on-phone Whisper model into app-private `filesDir/stt`.
 * Resumes interrupted downloads, and only ever exposes files whose SHA-256 matched.
 */
class ModelDownloader(private val context: Context, private val stt: SpeechTranscriber) {
    private class ModelFile(val name: String, val bytes: Long, val sha256: String)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val running = Mutex()

    val active: Boolean get() = running.isLocked

    /** Safe to call repeatedly; a second call while one is running does nothing. */
    suspend fun download() {
        if (!running.tryLock()) return
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "neon:model-download")
        try {
            publish(SttStatus.DOWNLOADING, 0)
            wake.acquire(30 * 60_000L)
            withContext(Dispatchers.IO) { fetchAll() }
            publish(SttStatus.LOADING, 100)
            stt.reloadAsync()
        } catch (e: CancellationException) {
            publish(SttStatus.MISSING, 0) // The .part file stays, so the next attempt resumes.
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Model download failed", e)
            publish(SttStatus.FAILED, 0, (e as? DownloadException)?.message ?: "Download interrupted")
        } finally {
            if (wake.isHeld) wake.release()
            running.unlock()
        }
    }

    private suspend fun fetchAll() {
        val dir = File(context.filesDir, "stt").apply { mkdirs() }
        val missing = FILES.filterNot { File(dir, it.name).matches(it) }
        val needed = missing.sumOf { it.bytes - partOf(dir, it).length().coerceAtMost(it.bytes) }
        if (dir.usableSpace < needed + SPARE_BYTES) throw DownloadException("Not enough storage")

        var done = TOTAL_BYTES - missing.sumOf { it.bytes }
        for (file in missing) {
            fetch(dir, file) { publish(SttStatus.DOWNLOADING, percent(done + it)) }
            done += file.bytes
        }
    }

    private suspend fun fetch(dir: File, file: ModelFile, onBytes: (Long) -> Unit) {
        val part = partOf(dir, file)
        if (part.length() > file.bytes) part.delete()
        if (part.length() < file.bytes) transfer(part, file, onBytes)
        if (!part.matches(file)) {
            part.delete()
            throw DownloadException("Download was corrupted")
        }
        val target = File(dir, file.name)
        if (!part.renameTo(target)) throw DownloadException("Couldn't save the voice model")
    }

    private suspend fun transfer(part: File, file: ModelFile, onBytes: (Long) -> Unit) {
        val offset = part.length()
        val request = Request.Builder().url("$BASE_URL/${file.name}")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        val call = http.newCall(request)
        coroutineScope {
            // Blocking reads don't notice cancellation; closing the call makes them fail at once.
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { response -> receive(response, part, offset, file, onBytes) }
            } catch (e: IOException) {
                ensureActive() // A cancelled call is a cancellation, not a failure.
                throw e
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun receive(response: Response, part: File, offset: Long, file: ModelFile, onBytes: (Long) -> Unit) {
        // 206 for a different offset would splice garbage in; restart instead of trusting it.
        val resumed = response.code == 206 && response.header("Content-Range")?.startsWith("bytes $offset-") == true
        if (response.code == 416 || (response.code == 206 && !resumed)) part.delete()
        if (!resumed && response.code != 200) throw DownloadException("Download failed (${response.code})")
        val source = response.body?.byteStream() ?: throw DownloadException("Download failed")

        var written = if (resumed) offset else 0L
        FileOutputStream(part, resumed).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = source.read(buffer)
                if (n < 0) break
                written += n
                if (written > file.bytes) throw DownloadException("Download was corrupted")
                out.write(buffer, 0, n)
                onBytes(written)
            }
            out.fd.sync()
        }
        if (written != file.bytes) throw DownloadException("Download interrupted")
    }

    private fun File.matches(file: ModelFile): Boolean {
        if (!isFile || length() != file.bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == file.sha256
    }

    private fun partOf(dir: File, file: ModelFile) = File(dir, "${file.name}.part")

    // 100 is reserved for "verified and loading".
    private fun percent(bytes: Long) = (bytes * 100 / TOTAL_BYTES).toInt().coerceIn(0, 99)

    private fun publish(status: SttStatus, progress: Int, error: String? = null) {
        val now = AppState.current
        if (now.sttStatus == status && now.sttDownloadProgress == progress && now.sttError == error) return
        AppState.update { it.copy(sttStatus = status, sttDownloadProgress = progress, sttError = error) }
    }

    private class DownloadException(message: String) : IOException(message)

    companion object {
        private const val TAG = "NeonModel"
        private const val SPARE_BYTES = 50L * 1024 * 1024
        private const val BASE_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base.en/resolve/" +
            "59eea950fc76df2453efb57e6c0fd334548e8ffe"

        private val FILES = listOf(
            ModelFile("base.en-tokens.txt", 835_554,
                "306cd27f03c1a714eca7108e03d66b7dc042abe8c258b44c199a7ed9838dd930"),
            ModelFile("base.en-encoder.int8.onnx", 29_120_534,
                "ef6b936f4c9b1d90a3b68634b60c4ed8576b26172b33c2535ec0e933c9edb823"),
            ModelFile("base.en-decoder.int8.onnx", 130_669_978,
                "f7162ad6db2dbef16cfaeaa7f945b9d7dd9c1b8d472f6aca82f2273d185e4d41"),
        )
        private val TOTAL_BYTES = FILES.sumOf { it.bytes }

        /** For the "Download (161 MB)" label. */
        val TOTAL_MB = ((TOTAL_BYTES + 500_000) / 1_000_000).toInt()
    }
}
