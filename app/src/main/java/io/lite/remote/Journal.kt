package io.lite.remote

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Executors

// Only structured, allowlisted fields go here. Never log payloads, names or platform exception text.
internal class LogFiles(private val directory: File, private val limit: Long = 512 * 1024L) {
    private val current = File(directory, "remote.log")
    private val older = File(directory, "previous.log")

    fun append(line: String) {
        directory.mkdirs()
        if (current.length() >= limit) {
            if (older.exists() && !older.delete()) throw IOException("Log rotation failed")
            if (!current.renameTo(older)) throw IOException("Log rotation failed")
        }
        current.appendText(line + "\n")
    }

    fun clear() {
        for (file in listOf(older, current)) {
            if (file.exists() && !file.delete()) throw IOException("Log deletion failed")
        }
    }

    fun snapshot(exports: File, header: String): File {
        exports.mkdirs()
        // Never grant another app access to the rolling log or to future entries.
        val copy = File.createTempFile("HM901R-Remote-", ".txt", exports)
        copy.outputStream().buffered().use { out ->
            out.write((header + "\n").toByteArray())
            for (file in listOf(older, current)) {
                if (file.exists()) file.inputStream().use { it.copyTo(out) }
            }
        }
        exports.listFiles()?.filter { it != copy && it.name.startsWith("HM901R-Remote-") }?.sortedByDescending {
            it.lastModified()
        }?.drop(2)?.forEach { it.delete() }
        return copy
    }
}

internal object Journal {
    fun requestLine(name: String, elapsed: Long, result: JSONObject): String {
        val prefix = "$name time=$elapsed"
        if (name == "batteryHistoryInfo") {
            val info = result.optJSONObject("history")
            if (info != null) {
                return "$prefix requestError=${result.has("error")} phase=${info.optInt("phase")}" +
                    " error=${info.optInt("error")} installation_id=${info.optLong("installation_id")}" +
                    " curve=${info.optString("curve").toULongOrNull()} health=${info.optString("health").toULongOrNull()}"
            }
            return "$prefix requestError=true"
        }
        return "$prefix error=${result.has("error")}"
    }

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HM901R diagnostics").apply { isDaemon = true }
    }
    private val dispatcher = worker.asCoroutineDispatcher()
    @Volatile private var files: LogFiles? = null
    private var dropped = 0

    @Synchronized fun start(context: Context) {
        if (files != null) return
        files = LogFiles(File(context.filesDir, "diagnostics"))
        record("process start version=${BuildConfig.VERSION_NAME} api=${Build.VERSION.SDK_INT}")
    }

    fun record(event: String) {
        val store = files ?: return
        val time = Instant.now()
        worker.execute {
            try {
                store.append("$time $event")
            } catch (_: IOException) {
                dropped++
            }
        }
    }

    fun failure(stage: String, e: Throwable) {
        val cause = e.cause ?: e
        val at = cause.stackTrace.firstOrNull { it.className.startsWith("io.lite.remote.") }
        record("ERROR $stage type=${cause.javaClass.simpleName} at=${at?.fileName}:${at?.lineNumber}")
    }

    suspend fun clear() = withContext(dispatcher) {
        checkNotNull(files).clear()
        dropped = 0
    }

    suspend fun export(context: Context): File = withContext(dispatcher) {
        val header = "HM901R Remote ${BuildConfig.VERSION_NAME} | Android API ${Build.VERSION.SDK_INT} | " +
            "UTC ${Instant.now()} | timings in ms | dropped=$dropped"
        checkNotNull(files).snapshot(File(context.cacheDir, "exports"), header)
    }

    fun share(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("HM901R Remote", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
