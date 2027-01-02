package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class SessionTest {
    @get:Rule val folder = TemporaryFolder()

    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun words(vararg values: Long): ByteArray = ByteBuffer.allocate(4 * values.size)
        .order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putInt(it.toInt()) } }.array()

    // Scripted Player API v1 messages. An event can interleave with a response or precede an action.
    private inner class Peer : PlayerLink {
        override var trace: ConnectionTrace? = null
        override lateinit var event: (ByteArray) -> Unit
        override var orderUncertain = false
        var state = bytes("0200 00 00000000 00000000 0f0001 000000 4c0001 01 01000000 00 00")
        var device = bytes("0100 78563412 05000000 0100 3ba0f7ff")
        val requests = mutableListOf<ByteArray>()
        val commands get() = requests.map { it[0].toInt() }
        var pending: (() -> Unit)? = null
        var respond: (Int) -> ByteArray? = { null }
        var closed = false
        override fun sync() { closed = false }
        override fun poll() {
            val action = pending
            pending = null
            action?.invoke()
        }
        override fun close() { closed = true }
        override fun exchange(raw: ByteArray): ByteArray {
            assertFalse(closed)
            requests.add(raw)
            orderUncertain = false
            val code = raw[0].toInt()
            return respond(code) ?: when (code) {
                0x3a -> bytes("3a00") + raw.copyOfRange(1, 5)
                1 -> device
                2 -> state
                6 -> bytes("0600") + words(0, 0, 0)
                18 -> bytes("1200 004c 804c 00c8 00c8 ffff ff7f") + ByteArray(12) + bytes("ffffffff") +
                    ByteArray(20) + bytes("1616")
                0x35 -> bytes("350000")
                20 -> bytes("1400") + words(6)
                else -> throw AssertionError("Unexpected command $code")
            }
        }
    }

    private val peer = Peer()
    private var now = 0L
    private val session by lazy { Session({ peer }, folder.root) { now } }
    private var version = -1L
    private fun send(name: String, vararg args: Pair<String, Any?>): JSONObject {
        val result = session.request(obj("action" to name, "version" to version, *args))
        version = result.getLong("version")
        return result
    }

    private fun connect(): JSONObject {
        val result = send("connect", "mode" to "bluetooth")
        assertFalse(result.optString("error"), result.has("error"))
        peer.requests.clear()
        return result
    }

    @Test fun clearHistoryRequiresConfirmationAndInvalidatesBothCursors() {
        connect()
        peer.respond = {
            when (it) {
                0x37 -> packet { u8(0x37, 0); u32(4, 0, 1, 0); u64(1); u64(1); u32(0, 0, 0) }
                0x28 -> bytes("2800 05000000 3ba0f7ff 444f4f47 00 01000000 00")
                0x3b -> bytes("3b00")
                else -> null
            }
        }
        send("batteryHistoryInfo")
        assertTrue(send("batteryHistoryClear").has("error"))
        assertFalse(0x3b in peer.commands)
        assertTrue(send("batteryHistoryClear", "confirmed" to true).getBoolean("clearing"))
        assertArrayEquals(bytes("3b01000000"), peer.requests.last())
        for (ring in 0..1)
            assertTrue(send("batteryHistoryPage", "ring" to ring, "position" to "1").has("error"))
    }

    @Test fun committedWindowsExcludeTheLastSixteenPositionsEvenAtUnsignedHeads() {
        connect()
        val head = ULong.MAX_VALUE
        val sectors = listOf(historySector(0, 1, 0), historySector(1, 1, 0))
        peer.respond = {
            when (it) {
                0x37 -> packet {
                    u8(0x37, 0); u32(4, 0, 1, 0); u64(-1); u64(-1); u32(0, 0, 0)
                }
                0x28 -> bytes("2800 05000000 3ba0f7ff 444f4f47 00 01000000 00")
                0x38 -> {
                    val request = ByteBuffer.wrap(peer.requests.last()).order(ByteOrder.LITTLE_ENDIAN)
                    val pos = request.getLong(2)
                    val sector = sectors[request.get(1).toInt()]
                    val data = ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN)
                    data.putLong(8, pos).putLong(16, pos - 16)
                    data.putInt(508, java.util.zip.CRC32().apply { update(sector, 0, 508) }.value.toInt())
                    bytes("3800") + sector
                }
                else -> null
            }
        }
        send("batteryHistoryInfo")
        for ((ring, window) in listOf(24528, 8144).withIndex()) {
            var position = head.toString()
            for (distance in 0 until window step 16) {
                assertEquals((head - distance.toULong()).toString(), position)
                position = send("batteryHistoryPage", "ring" to ring, "position" to position)
                    .getJSONObject("page").getString("next")
            }
            assertEquals("0", position)
        }
    }

    @Test fun historyRetriesOnlyBusyPlaybackPagesWithinTheSameSnapshot() {
        connect()
        peer.pending = { peer.event(bytes("81 01 00000000")) }
        var refusals = 9
        var failure = bytes("3803")
        peer.respond = {
            when (it) {
                0x37 -> packet { u8(0x37, 0); u32(4, 0, 1, 0); u64(2); u64(1); u32(0, 0, 0) }
                0x28 -> bytes("2800 05000000 3ba0f7ff 444f4f47 00 01000000 00")
                0x38 -> if (refusals-- > 0) failure else {
                    val request = ByteBuffer.wrap(peer.requests.last()).order(ByteOrder.LITTLE_ENDIAN)
                    val pos = request.getLong(2)
                    bytes("3800") + historySector(request.get(1).toInt(), pos, pos - 1)
                }
                else -> null
            }
        }
        fun next(ring: Int, pos: Int) = send("batteryHistoryPage", "ring" to ring, "position" to pos.toString())
        send("batteryHistoryInfo")
        repeat(9) { assertEquals(25, next(0, 2).getJSONObject("page").getInt("retryAfterMs")) }
        assertEquals("1", next(0, 2).getJSONObject("page").getString("next"))
        assertEquals(1, peer.commands.count { it == 0x37 })
        assertEquals(10, peer.commands.count { it == 0x38 })
        peer.requests.takeLast(10).forEach { assertArrayEquals(bytes("38000200000000000000"), it) }
        assertEquals("0", next(1, 1).getJSONObject("page").getString("next"))
        refusals = 10
        repeat(9) { assertEquals(25, next(0, 1).getJSONObject("page").getInt("retryAfterMs")) }
        assertTrue(next(0, 1).getString("error").contains("pull down to refresh"))
        assertTrue(next(0, 1).has("error"))
        assertEquals(21, peer.commands.count { it == 0x38 })
        for (invalid in listOf(bytes("3802"), bytes("380301"), bytes("3800") + ByteArray(512),
            bytes("3800") + historySector(1, 1, 0))) {
            send("batteryHistoryInfo")
            failure = invalid
            refusals = 1
            val before = peer.requests.size
            assertTrue(next(0, 2).has("error"))
            assertTrue(next(1, 1).has("error"))
            assertEquals(before + 1, peer.requests.size)
        }
        send("batteryHistoryInfo")
        peer.respond = { throw SocketTimeoutException() }
        val before = peer.requests.size
        assertTrue(next(0, 2).has("error"))
        assertEquals(before + 1, peer.requests.size)
    }

    @Test fun historyErrorsInvalidateBothCursorsWithoutControllingPlayback() {
        connect()
        var phase = 4
        var head = 0L
        var sector = byteArrayOf(0x38, 3)
        peer.respond = {
            when (it) {
                0x37 -> packet {
                    u8(0x37, 0); u32(phase, 0, 1, 0); u64(head); u64(head); u32(0, 0, 0)
                }
                0x28 -> bytes("2800 05000000 3ba0f7ff 444f4f47 00 01000000 00")
                0x38 -> sector
                else -> null
            }
        }
        fun start() = send("batteryHistoryInfo").getJSONObject("history")
        fun next(ring: Int) = send("batteryHistoryPage", "ring" to ring, "position" to "1")
        assertEquals("0", start().getString("curve"))
        assertTrue(next(0).has("error"))
        phase = 1
        head = 1
        assertEquals(1, start().getInt("phase"))
        assertTrue(next(1).has("error"))
        phase = 4
        peer.pending = { peer.event(bytes("81 02 00000000")) }
        start()
        assertTrue(next(0).getString("error").contains("busy"))
        assertTrue(next(1).has("error"))
        assertEquals(1, peer.commands.count { it == 0x38 })
        sector = bytes("3800") + historySector(0, 1, 0)
        sector[100]++
        start()
        assertTrue(next(0).getString("error").contains("checksum"))
        assertTrue(next(1).has("error"))
        sector[100]--
        start()
        assertEquals("0", next(0).getJSONObject("page").getString("next"))
        assertTrue(peer.commands.all { it in listOf(0x37, 0x38, 0x28) })
    }

    @Test fun dacWritesUseOnlyConfirmedValuesAndRefreshPlayback() {
        assertEquals(0, connect().getInt("dacMode"))
        send("setDacMode", "mode" to 0)
        assertTrue(peer.commands.isEmpty())
        peer.respond = { if (it == 0x36) bytes("360002") else null }
        assertEquals(2, send("setDacMode", "mode" to 2).getInt("dacMode"))
        assertArrayEquals(bytes("3602"), peer.requests.first())
        assertEquals(listOf(0x36, 2), peer.commands)
        peer.requests.clear()
        peer.respond = { if (it == 0x36) bytes("360301") else null }
        val error = send("setDacMode", "mode" to 0)
        assertTrue(error.has("error"))
        assertEquals(1, error.getInt("dacMode"))
        assertEquals(listOf(0x36), peer.commands)
        for (response in listOf("3602", "3603", "360001")) {
            peer.requests.clear()
            peer.respond = { if (it == 0x36) bytes(response) else null }
            val result = send("setDacMode", "mode" to 2)
            assertTrue(result.has("error"))
            assertEquals(0, result.getInt("dacMode"))
            assertEquals(if (response == "360001") listOf(0x36, 0x35, 2) else listOf(0x36, 0x35), peer.commands)
        }
    }

    @Test fun uncertainDacWriteIsNeverReplayed() {
        for (timeout in listOf(true, false)) {
            connect()
            val old = version
            peer.respond = { if (timeout) throw SocketTimeoutException() else bytes("360003") }
            val result = send("setDacMode", "mode" to 1)
            assertTrue(result.has("error") && result.isNull("dacMode") && peer.closed)
            peer.respond = { if (it == 0x35) bytes("350002") else null }
            assertEquals(2, send("connect", "mode" to "bluetooth").getInt("dacMode"))
            assertTrue(send("setDacMode", "version" to old, "mode" to 1).has("error"))
            assertEquals(listOf(0x36, 1, 2, 0x3a, 6, 18, 20, 0x35), peer.commands)
            send("disconnect")
            peer.respond = { null }
        }
    }

    @Test fun diagnosticsIdentifySetupFailuresAndStopLoggingSuccessfulPollsAfterSetup() {
        val lines = mutableListOf<String>()
        peer.trace = ConnectionTrace { lines.add(it) }
        peer.respond = { if (it == 2) throw SocketTimeoutException("private text") else null }
        val error = send("connect", "mode" to "bluetooth").getString("error")
        assertTrue(error.contains("GET_STATE"))
        assertTrue(lines.any { "stage=SYNC ok" in it })
        assertTrue(lines.any { "stage=GET_DEVICE_INFO ok" in it })
        assertTrue(lines.any { "stage=GET_STATE failed" in it && "cause=timeout" in it })
        assertTrue(lines.none { "private" in it || "305419896" in it || "stage=ready" in it })
        val first = lines.first().substringBefore(" ms=")
        lines.clear()
        peer.trace = ConnectionTrace { lines.add(it) }
        peer.respond = { null }
        connect()
        assertNotEquals(first, lines.first().substringBefore(" ms="))
        val stages = lines.filter { " ok " in it }.map { it.substringAfter("stage=").substringBefore(' ') }
        assertEquals(listOf("SYNC", "GET_DEVICE_INFO", "GET_STATE", "SET_TIME", "GET_QUEUE", "GET_BATTERY", "GET_SLEEP", "GET_DAC_MODE", "POLL"), stages)
        assertTrue("stage=ready connected" in lines.last())
        lines.clear()
        repeat(5) { session.poll() }
        assertTrue(lines.isEmpty())
        peer.pending = { throw java.io.IOException("private text") }
        session.poll()
        assertTrue("stage=POLL failed" in lines.single())
        assertFalse("private" in lines.single())
    }

    @Test fun physicalHoldFollowsStateAndEventsWithoutChangingPlayerSettings() {
        assertFalse(connect().getJSONObject("state").getBoolean("hold"))
        for (on in listOf(true, false)) {
            peer.pending = { peer.event(bytes(if (on) "89 01" else "89 00")) }
            val update = session.poll()!!
            assertEquals(on, update.getJSONObject("state").getBoolean("hold"))
            assertEquals(version, update.getLong("version"))
        }
        assertTrue(peer.requests.isEmpty())
        assertTrue(session.disconnect().isNull("state"))
    }

    @Test fun rebuildFailureIsTerminalOnProgressAndReconnect() {
        connect()
        peer.pending = { peer.event(bytes("8b 06") + words(1, 3, 2)) }
        val failed = checkNotNull(session.poll()).getJSONObject("catalog")
        assertEquals("error", failed.getString("phase"))
        assertFalse(failed.getBoolean("busy"))
        session.close()
        peer.state[peer.state.lastIndex - 1] = 6
        val restored = connect().getJSONObject("catalog")
        assertEquals("error", restored.getString("phase"))
        assertFalse(restored.getBoolean("rebuilding"))
        peer.state[peer.state.lastIndex - 1] = 7
        assertThrows(ProtocolError::class.java) { Api.response("GET_STATE", peer.state) }
    }

    private fun download(): String {
        // Three synthetic root tracks numbered 10, 12 and 15, with respective titles
        // Alpha, Beta and Gamma.
        val library = bytes(
            "789c6360606060666060e062800076064303bdb49cc464061688002b83634e4146221b4370665e7a" +
                "6a1144f0223b230323c3812b8c0c8c8c2e6b1818049816ece665e04198618462060b83536a095146" +
                "f0238c304573867b626e2e51660000c67621ee"
        )
        peer.respond = {
            when (it) {
                33 -> bytes("2100") + words(1, 3, 0, library.size.toLong())
                34 -> bytes("2200") + words(library.size.toLong()) + library
                else -> null
            }
        }
        send("catalogDownload")
        session.downloadStep()
        session.downloadStep()
        val catalog = checkNotNull(session.downloadStep()).getJSONObject("catalog")
        assertEquals("ready", catalog.getString("phase"))
        assertEquals(3, catalog.getInt("tracks"))
        assertEquals(listOf(33, 34, 33), peer.commands)
        peer.requests.clear()
        return catalog.getString("token")
    }

    @Test fun scheduledPollRecoversMissedHoldChangesWithoutReconnecting() {
        val first = connect()
        for (on in listOf(true, false)) {
            peer.state[14] = if (on) 1 else 0 // HOLD in the GET_STATE response, without an event
            now += 10_000_000_000L
            val reply = send("poll")
            assertEquals(on, reply.getJSONObject("state").getBoolean("hold"))
            assertEquals(first.getLong("version"), reply.getLong("version"))
            assertEquals(listOf(2, 18), peer.commands)
            peer.requests.clear()
        }
    }

    @Test fun connectionVersionForegroundAndGauge() {
        val first = connect()
        assertEquals("bluetooth", first.getString("mode"))
        assertEquals(0xfff7a03bL, first.getJSONObject("device").getLong("firmware_crc"))
        val gauge = first.getJSONObject("gauge")
        assertEquals(-0.15625, gauge.getDouble("mA"), 0.00001)
        assertEquals(4000.0, gauge.getDouble("mV"), 0.00001)
        assertTrue(gauge.isNull("toFull"))
        assertEquals("FFFF", gauge.getJSONObject("registers").getString("current"))
        assertEquals("1616", gauge.getJSONObject("registers").getString("config"))
        assertNull(session.poll())
        send("poll")
        assertEquals(listOf(18), peer.commands)
        peer.requests.clear()
        assertEquals(6, send("poll", "foreground" to true).getInt("sleepSeconds"))
        assertEquals(listOf(2, 6, 18, 0x35, 20), peer.commands)
        assertTrue(session.disconnect().getBoolean("manualDisconnect"))
        assertNull(session.volume)
        peer.device[10] = 2
        peer.requests.clear()
        assertTrue(send("connect", "mode" to "bluetooth").getString("error").contains("version 2"))
        assertEquals(listOf(1), peer.commands)
        assertTrue(peer.closed)
    }

    @Test fun playbackEventsRebaseOnlyPositionAndRejectSeekFromDuplicateOccurrence() {
        connect()
        peer.pending = {
            peer.event(bytes("8e") + words(4, 2))
            peer.event(bytes("80") + words(12, 2))
            peer.event(bytes("8101") + words(10000))
        }
        val state = session.poll()!!.getJSONObject("state")
        val revision = state.getLong("revision")
        now = 20_000_000_000L
        peer.pending = { peer.event(bytes("8413")) }
        assertEquals(30000, session.poll()!!.getJSONObject("state").getInt("position"))
        peer.pending = { peer.event(bytes("80") + words(12, 3)) }
        val stale = send("seek", "revision" to revision, "position" to 900)
        assertTrue(stale.has("error"))
        assertEquals(3, stale.getJSONObject("order").getInt("index"))
        assertEquals(0, stale.getJSONObject("state").getInt("position"))
        assertEquals(15, state.getInt("volume")) // Previously delivered snapshots remain immutable.
        assertTrue(peer.commands.isEmpty())
    }

    @Test fun resumeAckAndTrackSelectionWaitForConfirmedPlayback() {
        connect()
        peer.respond = { if (it == 8) bytes("0800") else null }
        fun event(raw: String): JSONObject {
            peer.pending = { peer.event(bytes(raw)) }
            return session.poll()!!.getJSONObject("state")
        }
        fun verify(state: JSONObject, mode: Int, position: Int) {
            assertEquals(mode, state.getInt("mode"))
            assertEquals(position, state.getInt("position"))
        }
        event("8102 e8030000")
        verify(send("resume").getJSONObject("state"), 2, 1000)
        now += 3_000_000_000L
        verify(event("8410"), 2, 1000)
        verify(event("8101 10040000"), 1, 1040)
        now += 1_000_000_000L
        verify(event("8411"), 1, 2040)
        verify(event("80 0c000000 00000000"), 2, 0)
        now += 2_000_000_000L
        verify(event("8412"), 2, 0)
        verify(event("8101 00000000"), 1, 0)
        now += 1_000_000_000L
        verify(event("8413"), 1, 1000)
        assertEquals(listOf(8), peer.commands)
    }

    @Test fun aFreshSnapshotCanRebaseTheClockAfterReconnect() {
        peer.state = bytes("0200 02 0c000000 e8030000 0f0001 000000 4c0001 01 01000000 00 00")
        connect()
        now += 3_000_000_000L
        peer.pending = { peer.event(bytes("8410")) }
        assertEquals(1000, session.poll()!!.getJSONObject("state").getInt("position"))
        session.disconnect()
        peer.state = bytes("0200 01 0c000000 d0070000 0f0001 000000 4c0001 01 01000000 00 00")
        assertEquals(2000, connect().getJSONObject("state").getInt("position"))
        now += 1_000_000_000L
        peer.pending = { peer.event(bytes("8411")) }
        assertEquals(3000, session.poll()!!.getJSONObject("state").getInt("position"))
    }

    @Test fun volumeKeysUseTheLastPhysicalLevelEvenAtTheLimits() {
        connect()
        peer.respond = { if (it == 15) bytes("0f00") + peer.requests.last()[1] else null }
        fun step(actual: Int, delta: Int, expected: Int) {
            peer.requests.clear()
            peer.pending = { peer.event(byteArrayOf(0x84.toByte(), actual.toByte())) }
            val reply = checkNotNull(session.adjustVolume(delta))
            assertEquals(expected, reply.getJSONObject("state").getInt("volume"))
            if (actual == expected) assertTrue(peer.requests.isEmpty())
            else assertArrayEquals(byteArrayOf(15, expected.toByte()), peer.requests.single())
        }
        step(8, -1, 7)
        step(0, -1, 0)
        assertNull(session.adjustVolume(-1))
        step(10, -1, 9)
        step(64, 1, 64)
        assertNull(session.adjustVolume(1))
        step(33, 1, 34)
        peer.requests.clear()
        peer.pending = { peer.event(bytes("8a01") + words(2)) }
        assertTrue(session.adjustVolume(-1)!!.has("error"))
        assertTrue(peer.requests.isEmpty())
    }

    @Test fun gainOutputAndCardChangesInvalidatePendingActions() {
        connect()
        peer.pending = { peer.event(bytes("8603")) }
        assertTrue(send("volume", "volume" to 60, "gain" to 0, "output" to 1).has("error"))
        peer.pending = { peer.event(bytes("8501")) }
        assertTrue(session.adjustVolume(1)!!.has("error"))
        peer.pending = { peer.event(bytes("8a01") + words(1) + bytes("00")) }
        assertTrue(send("next").has("error"))
        assertTrue(peer.commands.isEmpty())
        peer.respond = { if (it == 15) bytes("0f0010") else null }
        session.adjustVolume(1)
        assertArrayEquals(bytes("0f10"), peer.requests.single())
        assertEquals(16, session.volume)
    }

    private fun audio(gain: Any?, output: Any?, baseGain: Int = 0, baseOutput: Int = 1) =
        send("applyAudio", "base" to obj("gain" to baseGain, "output" to baseOutput),
            "gain" to gain, "output" to output)

    private fun acceptAudio(code: Int): ByteArray? {
        if (code !in 16..17) return null
        val requested = peer.requests.last()[1]
        peer.state[if (code == 16) 12 else 13] = requested
        return byteArrayOf(code.toByte(), 0, requested)
    }

    @Test fun applyLowersGainBeforeSwitchAndRaisesOnlyAfterConfirmedSwitch() {
        connect()
        peer.respond = ::acceptAudio
        assertFalse(audio(0, 1).has("error"))
        assertTrue(peer.requests.isEmpty())
        val high = audio(1, 2)
        assertFalse(high.has("error"))
        assertEquals(1, high.getJSONObject("state").getInt("gain"))
        assertEquals(2, high.getJSONObject("state").getInt("output"))
        assertEquals(listOf(2, 17, 2, 16, 2), peer.commands)
        peer.requests.clear()
        assertFalse(audio(0, 0, baseGain = 1, baseOutput = 2).has("error"))
        assertEquals(listOf(2, 16, 2, 17, 2), peer.commands)
        peer.requests.clear()
        assertFalse(audio(0, 3, baseOutput = 0).has("error"))
        assertFalse(audio(1, 3, baseOutput = 3).has("error"))
        assertEquals(listOf(2, 17, 2, 2, 16, 2), peer.commands)
        assertEquals(15, session.volume)
    }

    @Test fun invalidOrStaleAudioDraftNeverWrites() {
        connect()
        assertTrue(send("applyAudio", "gain" to 0, "output" to 1).has("error"))
        assertTrue(audio(1, "2").has("error"))
        assertTrue(audio(2, 2).has("error"))
        assertTrue(audio(1, 4).has("error"))
        assertTrue(audio(1, 2, baseGain = 1).has("error"))
        peer.pending = { peer.event(bytes("8603")) }
        assertTrue(audio(1, 2).has("error"))
        assertTrue(peer.requests.isEmpty())
        // The last event was overtaken by a physical change which did not reach the UI.
        val result = audio(1, 2, baseOutput = 3)
        assertTrue(result.has("error"))
        assertEquals(1, result.getJSONObject("state").getInt("output"))
        assertEquals(listOf(2), peer.commands)
    }

    @Test fun refusedGainKeepsTheNewOutputAndShowsActualLevelWithoutRollback() {
        connect()
        peer.respond = { code ->
            if (code == 16) {
                peer.state[11] = 9
                bytes("1003")
            } else acceptAudio(code)
        }
        val result = audio(1, 2)
        assertTrue(result.has("error"))
        val state = result.getJSONObject("state")
        assertEquals(2, state.getInt("output"))
        assertEquals(0, state.getInt("gain"))
        assertEquals(9, state.getInt("volume"))
        assertEquals(listOf(2, 17, 2, 16, 2), peer.commands)
        assertTrue(session.connected)
    }

    @Test fun unconfirmedOutputOrInterveningEventStopsTheSecondWrite() {
        connect()
        for (reply in listOf("110001", "110301", "1103", "110002")) {
            peer.requests.clear()
            peer.respond = { if (it == 17) bytes(reply) else null }
            val result = audio(1, 2)
            assertTrue(result.has("error"))
            assertEquals(1, result.getJSONObject("state").getInt("output"))
            assertEquals(listOf(2, 17, 2), peer.commands)
        }
        peer.requests.clear()
        peer.respond = { code ->
            if (code == 17) peer.pending = { peer.event(bytes("8603")) }
            acceptAudio(code)
        }
        assertTrue(audio(1, 2).has("error"))
        assertEquals(listOf(2, 17, 2), peer.commands)
        peer.requests.clear()
        peer.respond = { code ->
            if (code == 17) peer.pending = { peer.event(bytes("8a01") + words(1) + bytes("00")) }
            acceptAudio(code)
        }
        assertTrue(audio(1, 1, baseOutput = 2).has("error"))
        assertEquals(listOf(2, 17, 2), peer.commands)
    }

    @Test fun timedOutSwitchOrUnreadableRouteClosesWithoutFurtherWrites() {
        for (timeout in listOf(true, false)) {
            connect()
            peer.respond = { code ->
                when {
                    code == 17 && timeout -> throw SocketTimeoutException()
                    code == 2 && peer.requests.size > 1 -> bytes("0203")
                    else -> acceptAudio(code)
                }
            }
            val result = audio(1, 2)
            assertTrue(result.has("error"))
            assertTrue(result.isNull("state"))
            assertTrue(peer.closed)
            assertEquals(if (timeout) listOf(2, 17) else listOf(2, 17, 2), peer.commands)
            peer.respond = { null }
        }
    }

    @Test fun repairedWriteRefreshesStateWithoutReplayingEvenOnError() {
        connect()
        peer.respond = {
            if (it == 15) {
                peer.event(bytes("8418"))
                peer.state[11] = 24
                peer.orderUncertain = true
                bytes("0f0300")
            } else null
        }
        val result = send("volume", "volume" to 0)
        assertTrue(result.has("error"))
        assertEquals(24, session.volume)
        assertEquals(listOf(15, 2), peer.commands)
        peer.respond = { if (it == 15) bytes("0f0300") else null }
        assertTrue(send("volume", "volume" to 9).has("error"))
        assertEquals(0, session.volume)
    }

    @Test fun secondUncertainReadClosesAndTimedOutActionNeverReplays() {
        connect()
        peer.respond = {
            if (it == 2) peer.orderUncertain = true
            null
        }
        assertTrue(send("poll", "foreground" to true).isNull("mode"))
        assertEquals(listOf(2, 2), peer.commands)
        peer.respond = { if (it == 10) throw SocketTimeoutException() else null }
        connect()
        val failure = send("next")
        assertTrue(failure.getString("error").contains("unknown"))
        assertFalse(failure.getBoolean("manualDisconnect"))
        assertFalse(session.connected)
        assertTrue(peer.closed)
        send("connect", "mode" to "bluetooth")
        assertEquals(listOf(10, 1, 2, 0x3a, 6, 18, 20, 0x35), peer.commands)
        peer.pending = { throw java.io.IOException("private text") }
        val lost = session.poll()!!
        assertFalse(lost.getString("error").contains("private"))
        assertTrue(lost.isNull("mode"))
    }

    @Test fun localFailureIsReportedWithoutExposingPrivateDetailsOrBlamingBluetooth() {
        val failures = mutableListOf<Exception>()
        val remote = Session({ peer }, folder.root, onFailure = { failures.add(it) })
        remote.request(obj("action" to "connect", "mode" to "bluetooth"))
        val failure = IllegalStateException("private text")
        peer.pending = { throw failure }
        val error = checkNotNull(remote.poll()).getString("error")
        assertSame(failure, failures.single())
        assertFalse(error.contains("private"))
        assertFalse(error.contains("Connection lost"))
        assertFalse(remote.connected)
        assertTrue(peer.closed)
    }

    @Test fun repeatedSelectionUsesLibraryPositionsAndJumpUsesQueueIndex() {
        connect()
        val token = download()
        peer.respond = {
            when (it) {
                4 -> {
                    peer.event(bytes("8e") + words(4, 2))
                    peer.event(bytes("80") + words(12, 2))
                    peer.event(bytes("8101") + words(0))
                    bytes("0400")
                }
                5 -> bytes("0500")
                6 -> bytes("0600") + words(4, 2, 4, 10, 12, 12, 15)
                else -> null
            }
        }
        val selection = send("catalogPlay", "token" to token, "ids" to JSONArray(listOf(12, 10, 15, 12)), "index" to 3)
        assertArrayEquals(bytes("04") + words(2, 10, 12, 12, 15, 2) + bytes("0000"), peer.requests.single())
        assertEquals(2, selection.getJSONObject("order").getInt("index"))
        val page = send("queueView", "query" to "BETA singer").getJSONObject("view")
        assertEquals(2, page.getInt("total"))
        assertEquals(2, page.getJSONArray("rows").getJSONObject(1).getInt("index"))
        val id = page.getLong("id")
        send("queueJump", "id" to id, "index" to 1)
        assertArrayEquals(bytes("05") + words(1), peer.requests.last())
        peer.pending = { peer.event(bytes("8e") + words(4, 2)) }
        assertTrue(send("queueJump", "id" to id, "index" to 1).has("error"))
        assertEquals(listOf(4, 6, 5), peer.commands)
        send("disconnect")
        peer.respond = { null }
        assertEquals(token, connect().getJSONObject("catalog").getString("token"))
    }

    private fun queueWithPages(ids: LongArray): Long {
        connect()
        download()
        val total = ids.size.toLong()
        peer.pending = { peer.event(bytes("8e") + words(total, 0)) }
        val id = session.poll()!!.getJSONObject("order").getLong("id")
        peer.respond = { command ->
            when (command) {
                6 -> {
                    val request = ByteBuffer.wrap(peer.requests.last()).order(ByteOrder.LITTLE_ENDIAN)
                    val offset = request.getInt(1)
                    val end = minOf(ids.size, offset + request.getInt(5))
                    bytes("0600") + words(total, 0, (end - offset).toLong()) + words(*ids.copyOfRange(offset, end))
                }
                5 -> bytes("0500")
                else -> null
            }
        }
        return id
    }

    @Test fun foregroundPreservesCompleteSearchWithOnePageCheck() {
        val id = queueWithPages(LongArray(3200) { if (it % 2 == 0) 10L else 12L })
        fun search() = send("queueView", "id" to id, "query" to "Beta").getJSONObject("view")
        repeat(100) { assertEquals((it + 1) * 32, search().getInt("scanned")) }
        assertEquals(100, peer.commands.count { it == 6 })
        peer.requests.clear()
        val order = send("poll", "foreground" to true).getJSONObject("order")
        assertEquals(id, order.getLong("id"))
        val view = search()
        assertEquals(3200, view.getInt("scanned"))
        assertEquals(1600, view.getInt("total"))
        assertEquals(1, peer.commands.count { it == 6 })
        assertFalse(send("queueJump", "id" to id, "index" to 35).has("error"))
        assertEquals(listOf(6, 5), peer.commands.takeLast(2))
    }

    @Test fun shuffleReadsTheNewIndexOnlyWhenTheQueueEventWasMissing() {
        val id = queueWithPages(longArrayOf(10, 12, 12, 15))
        send("queueView")
        peer.requests.clear()
        peer.respond = {
            when (it) {
                13 -> bytes("0d00 01")
                6 -> bytes("0600") + words(4, 2, 0)
                else -> null
            }
        }
        val first = send("shuffle", "enabled" to true).getJSONObject("order")
        assertEquals(2, first.getInt("index"))
        assertNotEquals(id, first.getLong("id"))
        assertEquals(listOf(13, 6), peer.commands)
        peer.requests.clear()
        peer.respond = {
            peer.event(bytes("8e") + words(4, 3))
            bytes("0d00 00")
        }
        val second = send("shuffle", "enabled" to false).getJSONObject("order")
        assertEquals(3, second.getInt("index"))
        assertEquals(listOf(13), peer.commands)
    }

    @Test fun replacementWithSameLengthAndCursorInvalidatesCachedRows() {
        val ids = longArrayOf(10, 12, 12, 15)
        val id = queueWithPages(ids)
        send("queueView")
        ids[2] = 15
        val order = send("poll", "foreground" to true).getJSONObject("order")
        assertNotEquals(id, order.getLong("id"))
        assertTrue(send("queueJump", "id" to id, "index" to 2).has("error"))
        assertFalse(5 in peer.commands)
    }

    @Test fun aChangedPageOutsideTheResumeProbeCannotPlayTheWrongOccurrence() {
        val ids = LongArray(64) { 12L }
        val id = queueWithPages(ids)
        repeat(2) { send("queueView", "query" to "Beta") }
        ids[57] = 10
        send("poll", "foreground" to true)
        val stale = send("queueJump", "id" to id, "index" to 57)
        assertTrue(stale.has("error"))
        assertNotEquals(id, stale.getJSONObject("order").getLong("id"))
        assertFalse(5 in peer.commands)
    }

    @Test fun searchYieldsAndReplacementDuringPageReadDiscardsResults() {
        connect()
        download()
        peer.pending = { peer.event(bytes("8e") + words(64, 0)) }
        peer.respond = {
            if (it == 6) {
                if (peer.requests.size == 2) peer.event(bytes("8e") + words(64, 0))
                bytes("0600") + words(64, 0, 32) + words(*LongArray(32) { 12 })
            } else null
        }
        val page = send("queueView", "query" to "12").getJSONObject("view")
        assertEquals(32, page.getInt("scanned"))
        assertEquals(listOf(6), peer.commands)
        assertFalse(send("queueView", "query" to "12").has("view"))
        assertEquals(listOf(6, 6), peer.commands)
        peer.pending = { peer.event(bytes("8e") + words(4_000_000_003, 4_000_000_002)) }
        peer.respond = { bytes("0600") + words(4_000_000_003, 4_000_000_002, 3, 10, 12, 15) }
        val tail = send("queueView").getJSONObject("view")
        assertArrayEquals(bytes("06") + words(4_000_000_000, 32), peer.requests.last())
        assertEquals(4_000_000_002, tail.getJSONArray("rows").getJSONObject(2).getLong("index"))
    }

    @Test fun settingsTimersPowerAndDiagnosticsValidateBeforeSending() {
        connect()
        for (invalid in listOf(-1, 3, 0.1, false, "1", null)) {
            assertTrue(send("diagnostics", "source" to invalid).has("error"))
        }
        assertTrue(send("setSleep", "seconds" to 86401).has("error"))
        assertTrue(send("powerOff", "confirm" to "reboot").has("error"))
        assertTrue(send("saveSettings", "name" to "AUTO_POWER_OFF", "values" to obj("minutes" to "5")).has("error"))
        assertTrue(session.connected)
        assertTrue(peer.requests.isEmpty())
        val report = ByteArray(16384) { it.toByte() }
        peer.respond = {
            when (it) {
                21 -> bytes("1503") + words(600)
                23 -> bytes("17030a")
                39 -> bytes("2700") + words(report.size.toLong()) + report
                45 -> bytes("2d00")
                else -> null
            }
        }
        assertEquals(600, send("setSleep", "seconds" to 0).getInt("sleepSeconds"))
        val settings = send("saveSettings", "name" to "AUTO_POWER_OFF", "values" to obj("minutes" to 20))
        assertTrue(settings.has("error"))
        assertEquals(10, settings.getJSONObject("settings").getInt("minutes"))
        assertArrayEquals(report, Base64.getDecoder().decode(send("diagnostics", "source" to 2).getString("report")))
        assertTrue(send("powerOff", "confirm" to "powerOff").getBoolean("manualDisconnect"))
        assertTrue(peer.closed)
    }
}
