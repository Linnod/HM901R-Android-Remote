package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class SimulatorTest {
    @get:Rule val folder = TemporaryFolder()
    private var time = 0L
    private val simulator = Simulator { time }
    private val session by lazy { Session({ simulator }, folder.root) { time * 1_000_000L } }
    private var version = -1L
    private fun act(action: String, vararg fields: Pair<String, Any?>): JSONObject {
        val request = obj("action" to action, "version" to version, *fields)
        // Exercise the same JSON roundtrip as WebView.
        val reply = JSONObject(session.request(JSONObject(request.toString())).toString())
        assertFalse("$action " + reply.optString("error"), reply.has("error"))
        version = reply.getLong("version")
        return reply
    }

    private fun connect() = act("connect", "mode" to "bluetooth").getJSONObject("catalog")
    @Test fun automaticClockSyncAndElapsedSeconds() {
        fun read() = Api.response("GET_TIME", simulator.exchange(Api.request("GET_TIME")))
        assertEquals(0, read().getInt("source"))
        val before = System.currentTimeMillis() / 1000
        connect()
        val clock = read()
        assertTrue(clock.getLong("utc") in before..System.currentTimeMillis() / 1000)
        assertEquals(2, clock.getInt("source"))
        time += 3500
        assertEquals(clock.getLong("utc") + 3, read().getLong("utc"))
    }

    @Test fun batteryHistoryFollowsSeparateCommittedChainsAndRestartsAfterReconnect() {
        connect()
        fun start() = act("batteryHistoryInfo").getJSONObject("history")
        fun page(ring: Int, pos: String) = act("batteryHistoryPage", "ring" to ring,
            "position" to pos).getJSONObject("page")
        val info = start()
        val curve = page(0, info.getString("curve"))
        assertEquals("2", curve.getString("next"))
        assertTrue(curve.getBoolean("gap"))
        assertEquals(2, curve.getInt("lost"))
        val point = curve.getJSONArray("records").getJSONObject(0)
        assertEquals(1798762020L, point.getLong("utc"))
        assertEquals(22869, point.getInt("ticks"))
        assertEquals(-200.0, point.getDouble("ma"), 0.0)
        assertEquals(4013.75, point.getDouble("mv"), 0.0)
        val health = page(1, info.getString("health")).getJSONArray("records").getJSONObject(0)
        assertEquals(1798794000L, health.getLong("utc"))
        assertEquals(204800, health.getInt("ticks"))
        assertEquals(0x1616, health.getJSONObject("raw").getInt("config"))
        val values = health.getJSONObject("values")
        assertEquals(122.4, values.getDouble("cycles"), 0.0)
        assertEquals(1738.0, values.getDouble("nominal_capacity_mAh"), 0.0)
        assertTrue(values.getDouble("age_pct") > 100)
        val earlier = page(0, "2")
        assertEquals("1", earlier.getString("next"))
        val startup = earlier.getJSONArray("records").getJSONObject(0)
        assertEquals(0, startup.getInt("utc"))
        assertEquals(0x4001, startup.getInt("flags"))
        assertEquals("0", page(0, "1").getString("next"))
        act("disconnect")
        connect()
        assertTrue(session.request(obj("action" to "batteryHistoryPage", "version" to version,
            "ring" to 1, "position" to "5")).has("error"))
        assertEquals("5", page(1, start().getString("health")).getString("next"))
    }

    @Test fun dacModeSurvivesReconnectAndReboot() {
        connect()
        for (mode in listOf(1, 2, 0)) {
            assertEquals(mode, act("setDacMode", "mode" to mode).getInt("dacMode"))
            assertEquals(mode, act("readDacMode").getInt("dacMode"))
            assertTrue(act("reboot", "confirm" to "reboot").isNull("dacMode"))
            assertEquals(mode, act("connect", "mode" to "bluetooth").getInt("dacMode"))
        }
    }

    private fun step(): JSONObject {
        time += 150
        return checkNotNull(session.downloadStep())
    }

    private fun finish(): JSONObject {
        repeat(30) {
            val state = step().getJSONObject("catalog")
            if (!state.getBoolean("busy")) return state
        }
        fail("Library never finished")
        error("unreachable")
    }

    private fun download(): String {
        act("catalogDownload")
        val state = finish()
        assertEquals("ready", state.getString("phase"))
        assertEquals(12, state.getInt("tracks"))
        assertEquals(3, state.getInt("dirs"))
        return state.getString("token")
    }

    @Test fun downloadCoalescesProgressButPublishesCancellationRestartAndCompletion() {
        connect()
        act("catalogDownload")
        val first = checkNotNull(session.downloadStep())
        assertEquals("download", first.getJSONObject("catalog").getString("phase"))
        assertNull(session.downloadStep())
        val progress = step()
        assertTrue(progress.getJSONObject("catalog").getInt("done") > 0)
        assertTrue(progress.getLong("sample") > first.getLong("sample"))
        assertEquals("cancelled", act("catalogCancel").getJSONObject("catalog").getString("phase"))
        assertFalse(session.downloading)
        assertNull(session.downloadStep())

        act("catalogDownload")
        val restarted = checkNotNull(session.downloadStep())
        assertEquals(0, restarted.getJSONObject("catalog").getInt("done"))
        var last = restarted
        repeat(30) { session.downloadStep()?.let { last = it } }
        assertFalse(session.downloading)
        assertEquals("ready", last.getJSONObject("catalog").getString("phase"))
        assertTrue(last.getLong("sample") > restarted.getLong("sample"))
    }

    @Test fun resumableTransferKeepsPreviousSnapshotUntilVerification() {
        assertEquals("available", connect().getString("phase"))
        act("catalogDownload")
        step()
        val started = step().getJSONObject("catalog")
        val bytes = started.getInt("done")
        assertTrue(bytes > 0)
        session.close()
        assertEquals("open", connect().getString("phase"))
        assertEquals(bytes, step().getJSONObject("catalog").getInt("done"))
        val ready = finish()
        assertTrue(ready.getBoolean("playable"))
        val token = ready.getString("token")
        val root = folder.root.resolve("library-v1")
        val path = root.resolve("$token.bin")
        val original = path.readBytes()
        act("catalogDownload")
        step()
        step()
        val partial = root.resolve("download.part")
        val damaged = partial.readBytes()
        damaged[24] = 0
        partial.writeBytes(damaged)
        assertEquals("error", finish().getString("phase"))
        assertArrayEquals(original, path.readBytes())
        assertFalse(partial.exists())
        act("disconnect")
        assertEquals("ready", connect().getString("phase"))
        val one = act("catalogRows", "token" to token, "offset" to 0, "limit" to 3)
        assertTrue(one.getBoolean("more"))
        assertEquals(-10, one.getJSONArray("rows").getJSONObject(0).getInt("id"))
        val end = act("catalogRows", "token" to token, "offset" to 8, "limit" to 256)
        assertFalse(end.getBoolean("more"))
        assertEquals(7, end.getJSONArray("rows").length())
        val track = end.getJSONArray("rows").getJSONObject(0)
        assertEquals("Маяк", track.getJSONObject("audio").getJSONObject("tags").getString("title"))
        assertEquals(-12, track.getInt("parent"))
        assertFalse(track.has("cover"))
        act("disconnect")
        path.writeBytes(original.copyOf(20))
        assertEquals("available", connect().getString("phase"))
    }

    @Test fun legacyCacheIsRejectedAndCurrentTrackWorksBeforeRedownload() {
        connect()
        val token = download()
        val song = act("catalogPlay", "token" to token, "index" to 0, "ids" to JSONArray(listOf(1)))
            .getJSONObject("track")
        act("disconnect")

        // Same device and version, but one old TrackInfo with six extra bytes after bitrate.
        val path = folder.root.resolve("library-v1/$token.bin")
        val identity = path.readBytes().copyOf(12)
        val old = packet {
            u32(0, 1)
            write(DemoLibrary().tracks.getValue(12))
            u32(0)
            u16(0)
        }
        val compressed = java.io.ByteArrayOutputStream().apply {
            java.util.zip.DeflaterOutputStream(this).use { it.write(old) }
        }.toByteArray()
        path.writeBytes(identity + packet { u32(1, 0, compressed.size) } + compressed)
        val connected = act("connect", "mode" to "bluetooth")
        assertEquals("available", connected.getJSONObject("catalog").getString("phase"))
        val revision = connected.getJSONObject("state").getLong("revision")
        val current = act("current", "revision" to revision).getJSONObject("track")
        assertEquals(song.toString(), current.toString())
        assertEquals(token, download())
        act("disconnect")
        assertEquals("ready", connect().getString("phase"))
    }

    @Test fun cancellingAnActiveReloadDiscardsOnlyThePartialFile() {
        connect()
        val token = download()
        act("catalogDownload")
        step()
        assertEquals("download", step().getJSONObject("catalog").getString("phase"))
        val partial = folder.root.resolve("library-v1/download.part")
        assertTrue(partial.isFile)
        val cancelled = act("catalogCancel").getJSONObject("catalog")
        assertEquals("cancelled", cancelled.getString("phase"))
        assertEquals(token, cancelled.getString("token"))
        assertFalse(partial.exists())
        act("disconnect")
        assertEquals("ready", connect().getString("phase"))
    }

    @Test fun queueEventsDuplicatesSeekAndCardRebuild() {
        connect()
        val token = download()
        val selection = JSONArray(listOf(6, 3, 1, 3, 4))
        val started = act("catalogPlay", "token" to token, "index" to 3, "ids" to selection)
        assertEquals(2, started.getJSONObject("order").getInt("index"))
        assertEquals(3, started.getInt("catalogTrack"))
        val page = act("queueView", "query" to "West Rain").getJSONObject("view")
        assertEquals(2, page.getInt("total"))
        assertFalse(started.getJSONObject("track").has("cover"))
        assertFalse(page.getJSONArray("rows").getJSONObject(0).getJSONObject("item").has("cover"))
        assertEquals(1, page.getJSONArray("rows").getJSONObject(0).getInt("index"))
        val jump = act("queueJump", "id" to page.getLong("id"), "index" to 1)
        val state = jump.getJSONObject("state")
        assertTrue(state.getLong("revision") > started.getJSONObject("state").getLong("revision"))
        act("seek", "position" to state.getInt("duration") - 100, "revision" to state.getLong("revision"))
        time += 200
        assertEquals(2, session.poll()!!.getJSONObject("order").getInt("index"))
        val paused = act("pause").getJSONObject("state")
        time += 3000
        assertEquals(paused.getInt("position"), act("poll").getJSONObject("state").getInt("position"))
        act("resume")
        assertTrue(act("shuffle", "enabled" to true).getJSONObject("order").getBoolean("shuffle"))
        assertEquals("one", act("repeat", "repeat" to 1).getJSONObject("order").getString("repeat"))
        act("catalogBuild")
        time += 1000
        assertEquals("tags", session.poll()!!.getJSONObject("catalog").getString("phase"))
        assertEquals("cancelled", act("catalogCancel").getJSONObject("catalog").getString("phase"))
        assertEquals(5, act("poll").getJSONObject("order").getInt("count"))
        act("catalogBuild")
        time += 3000
        val progress = session.poll()!!.getJSONObject("catalog")
        assertEquals("compress", progress.getString("phase"))
        assertEquals(12, progress.getInt("done"))
        time += 1000
        val saving = session.poll()!!.getJSONObject("catalog")
        assertEquals("save", saving.getString("phase"))
        assertTrue(saving.getBoolean("rebuilding"))
        time += 1000
        val changed = session.poll()!!
        version = changed.getLong("version")
        assertEquals(0, changed.getJSONObject("order").getInt("count"))
        assertEquals("open", changed.getJSONObject("catalog").getString("phase"))
        assertNotEquals(token, finish().getString("token"))
    }

    @Test fun playerLedModesAndStatusSwitchesRoundTripIndependently() {
        connect()
        for (gain in 0..2) for (output in 0..2) for (usb in 0..2) {
            for (seconds in listOf(1, 2, 3, 5, 10)) for (flags in 0..3) {
                val values = obj(
                    "gain_mode" to gain, "output_mode" to output, "usb_mode" to usb,
                    "charge_led" to (flags and 1 != 0), "library_led" to (flags and 2 != 0),
                    "duration_s" to seconds
                )
                val saved = act("saveSettings", "name" to "LED_SETTINGS", "values" to values)
                val read = act("settings", "name" to "LED_SETTINGS")
                for (reply in listOf(saved, read)) {
                    val actual = reply.getJSONObject("settings")
                    for (key in values.keys()) assertEquals(key, values.get(key), actual.get(key))
                }
            }
        }
    }

    @Test fun idleDelayRoundTripsAndSurvivesReboot() {
        connect()
        val group = "PLAYBACK_SETTINGS"
        fun read() = act("settings", "name" to group).getJSONObject("settings")
        val settings = read()
        assertEquals(10, settings.getInt("idle_delay_seconds"))
        for (delay in listOf(0, 3600, 65535)) {
            settings.put("idle_delay_seconds", delay)
            val reply = act("saveSettings", "name" to group, "values" to settings)
            assertEquals(delay, reply.getJSONObject("settings").getInt("idle_delay_seconds"))
            assertEquals(delay, read().getInt("idle_delay_seconds"))
        }
        act("reboot", "confirm" to "reboot")
        connect()
        assertEquals(65535, read().getInt("idle_delay_seconds"))
    }

    @Test fun settingsBatterySystemAndDiagnostics() {
        connect()
        for (name in listOf("HOLD_SETTINGS", "BUTTONS", "STARTUP_SETTINGS", "AUTO_POWER_OFF", "PLAYBACK_SETTINGS", "LED_SETTINGS")) {
            val current = act("settings", "name" to name).getJSONObject("settings")
            val reply = act("saveSettings", "name" to name, "values" to current)
            assertEquals(current.toString(), reply.getJSONObject("settings").toString())
        }
        val leds = act("settings", "name" to "LED_SETTINGS").getJSONObject("settings")
        assertEquals(2, leds.getInt("duration_s"))
        leds.put("usb_mode", 0).put("duration_s", 10).put("library_led", false)
        assertEquals(10, act("saveSettings", "name" to "LED_SETTINGS", "values" to leds)
            .getJSONObject("settings").getInt("duration_s"))
        assertEquals(128L shl 30, act("system").getJSONObject("media").getLong("capacity"))
        assertEquals(120, act("stats").getJSONObject("stats").getInt("cpu_mhz"))
        assertEquals(76, act("battery").getJSONObject("gauge").getInt("rep"))
        assertFalse(act("charging", "enabled" to false).getJSONObject("state").getBoolean("charging_enabled"))
        assertEquals(640, Base64.getDecoder().decode(act("diagnostics", "source" to 0).getString("report")).size)
        assertArrayEquals(byteArrayOf(0x27, 2), simulator.exchange(byteArrayOf(0x27, 3)))
        assertTrue(act("ota", "command" to "status").getString("message").contains("GOOD"))
        assertTrue(act("reboot", "confirm" to "reboot").getBoolean("manualDisconnect"))
        connect()
        val restored = act("settings", "name" to "LED_SETTINGS").getJSONObject("settings")
        assertFalse(restored.getBoolean("library_led"))
        assertEquals(0, restored.getInt("usb_mode"))
        assertEquals(640, Base64.getDecoder().decode(act("diagnostics", "source" to 1).getString("report")).size)
        act("setSleep", "seconds" to 90)
        act("disconnect")
        time += 6500
        connect()
        assertEquals(84, act("readSleep").getInt("sleepSeconds"))
        time += 90000
        assertTrue(session.poll()!!.has("error"))
        assertFalse(session.connected)
    }
}
