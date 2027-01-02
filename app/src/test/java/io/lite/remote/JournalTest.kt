package io.lite.remote

import android.content.Intent
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JournalTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun historyLogSeparatesPlayerFaultFromRequestFailure() {
        val info = obj("phase" to 5, "error" to 3, "installation_id" to 4294967295L,
            "curve" to "18446744073709551615", "health" to "0", "extra" to "private")
        assertEquals("batteryHistoryInfo time=39 requestError=false phase=5 error=3 " +
            "installation_id=4294967295 curve=18446744073709551615 health=0",
            Journal.requestLine("batteryHistoryInfo", 39, obj("history" to info)))
        assertEquals("batteryHistoryInfo time=12 requestError=true",
            Journal.requestLine("batteryHistoryInfo", 12, obj("error" to "private")))
        assertEquals("battery time=11 error=false", Journal.requestLine("battery", 11, obj()))
    }

    @Test fun rotatedFilesSurviveRestartInOrder() {
        val storage = File(context.filesDir, "rotation")
        val log = LogFiles(storage, 3)
        log.append("one")
        log.append("two")
        log.append("three")
        val copy = LogFiles(storage).snapshot(context.cacheDir, "header")
        assertEquals(listOf("header", "two", "three"), copy.readLines())
        log.clear()
        log.clear()
        assertEquals(listOf("header"), log.snapshot(context.cacheDir, "header").readLines())
        assertEquals(listOf("header", "two", "three"), copy.readLines())
        log.append("new")
        assertEquals(listOf("header", "new"), log.snapshot(context.cacheDir, "header").readLines())
    }

    @Test fun exportIncludesLastFailureAndSharesOnlyAnImmutableCopy() = runBlocking {
        Journal.start(context)
        Journal.record("connect time=500 error=true")
        Journal.record("ERROR disconnected")
        val file = Journal.export(context)
        // FileProvider compares root + '/' literally. Windows Robolectric uses '\\'
        // for the final separator too. Simulate Android's child path on this host.
        val windows = File.separatorChar == '\\'
        val child = if (!windows) file else object : File(file.path) {
            override fun getCanonicalPath() = file.parentFile!!.canonicalPath + "/" + file.name
        }
        val intent = Journal.share(context, child)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
        val uri = intent.clipData!!.getItemAt(0).uri
        assertEquals("content", uri.scheme)
        assertEquals("${BuildConfig.APPLICATION_ID}.logs", uri.authority)
        Journal.record("next connection")
        val next = Journal.export(context)
        assertTrue(next.readText().contains("next connection"))
        assertEquals(listOf("diagnostics", file.name), uri.pathSegments)
        val text = if (windows) file.readText() else
            context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        assertTrue(text.contains("HM901R Remote ${BuildConfig.VERSION_NAME}"))
        assertTrue(text.contains("connect time=500 error=true"))
        assertTrue(text.contains("ERROR disconnected"))
        assertFalse(text.contains("next connection"))
    }
}
