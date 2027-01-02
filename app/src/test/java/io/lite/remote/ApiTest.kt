package io.lite.remote

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

// Independent examples shared with the Windows remote's tests/test_api.py.
class ApiTest {
    private fun hex(raw: String) = raw.replace(" ", "").hexToByteArray()
    private fun reply(name: String, raw: String): JSONObject {
        val bytes = hex(raw)
        for (bad in listOf(bytes.dropLast(1).toByteArray(), bytes + 0, byteArrayOf(0) + bytes.drop(1))) {
            assertThrows(name, ProtocolError::class.java) { Api.response(name, bad) }
        }
        return Api.response(name, bytes)
    }

    @Test fun journalCountersAreUnsignedAndNeverBecomeJsonNumbers() {
        val name = "GET_BATTERY_HISTORY_INFO"
        val info = reply(name, "3700 04000000 00000000 ffffffff 00000000 " +
            "ffffffffffffffff 0100000000000080 01000000 02000000 03000000")
        val result = JSONObject(info.toString())
        assertEquals("18446744073709551615", result.get("curve"))
        assertEquals("9223372036854775809", result.get("health"))
        assertEquals(1, result.getInt("pending"))
        assertEquals(2, result.getInt("commits"))
        assertEquals(3, result.getInt("max_write_us"))
        assertEquals(9, result.length())
        assertThrows(ProtocolError::class.java) {
            Api.response(name, byteArrayOf(0x37, 0) + ByteArray(52))
        }
        assertThrows(ProtocolError::class.java) { Api.request("GET_BATTERY_HISTORY", 1, 0uL) }
        assertThrows(ProtocolError::class.java) { Api.request("GET_BATTERY_HISTORY", 2, 1uL) }
        assertThrows(ProtocolError::class.java) { Api.request("GET_BATTERY_HISTORY", 0, 1.0) }
    }

    @Test fun allCommandsAndErrorStatuses() {
        fun check(name: String, raw: String, vararg args: Any) {
            val request = hex(raw)
            assertArrayEquals(name, request, Api.request(name, *args))
            val code = request[0]
            val body = request.copyOfRange(1, request.size)
            for ((i, status) in listOf("UNKNOWN_COMMAND", "INVALID_ARGUMENT", "ERROR").withIndex()) {
                val bytes = byteArrayOf(code, (i + 1).toByte())
                val error = assertThrows(Rejected::class.java) { Api.response(name, bytes) }
                assertEquals(name, error.command)
                assertEquals(status, error.status)
                assertEquals(0, error.data.length())
                if (status != "ERROR" || !name.startsWith("SET_")) {
                    assertThrows(ProtocolError::class.java) { Api.response(name, bytes + 0) }
                }
            }
            if (name.startsWith("SET_")) {
                val value = Api.response(name, byteArrayOf(code, 0) + body)
                assertArrayEquals(name, request, Api.request(name, value))
                val error = assertThrows(Rejected::class.java) { Api.response(name, byteArrayOf(code, 3) + body) }
                assertArrayEquals(name, request, Api.request(name, error.data))
            } else if (!name.startsWith("GET_") && name != "OTA_BEGIN" && name != "OTA_DATA") {
                assertEquals(0, Api.response(name, byteArrayOf(code, 0)).length())
            }
        }
        check("GET_DEVICE_INFO", "01")
        check("GET_STATE", "02")
        check("GET_TRACK_INFO", "03 03000000 7d000000 4e000000 7d000000", listOf(125L, 78L, 125L))
        check("PLAY", "04 02000000 0f000000 0a000000 0c000000 0c000000 01000000 00 00",
            listOf(15L to 10L, 12L to 12L), 1, false, 0)
        check("PLAY_INDEX", "05 03000000", 3)
        check("GET_QUEUE", "06 00000100 20000000", 65536, 32)
        check("PAUSE", "07")
        check("RESUME", "08")
        check("STOP", "09")
        check("NEXT", "0a")
        check("PREV", "0b")
        check("SEEK", "0c 0c000000 e8030000", 12L, 1000)
        check("SET_SHUFFLE", "0d 01", true)
        check("SET_REPEAT", "0e 02", 2)
        check("SET_VOLUME", "0f 20", 32)
        check("SET_GAIN", "10 00", 0)
        check("SET_OUTPUT", "11 01", 1)
        check("GET_BATTERY", "12")
        check("SET_CHARGING", "13 00", false)
        check("GET_SLEEP", "14")
        check("SET_SLEEP", "15 80510100", 86400)
        check("GET_AUTO_POWER_OFF", "16")
        check("SET_AUTO_POWER_OFF", "17 ff", 255)
        check("GET_BUTTONS", "18")
        check("SET_BUTTONS", "19 040b030c09000a0001", 4, 11, 3, 12, 9, 0, 10, 0, 1)
        check("GET_HOLD_SETTINGS", "1a")
        check("SET_HOLD_SETTINGS", "1b 010101010100", true, true, true, true, true, false)
        check("GET_PLAYBACK_SETTINGS", "1c")
        check("SET_PLAYBACK_SETTINGS", "1d 030a000a01 0a00", 3, 10, 10, true, 10)
        check("GET_STARTUP_SETTINGS", "1e")
        check("SET_STARTUP_SETTINGS", "1f 000f0fff010200", 0, 15, 15, 255, 1, 2, false)
        check("GET_CARD_INFO", "20")
        check("GET_LIBRARY_INFO", "21")
        check("GET_LIBRARY", "22 00200000 00100000", 8192, 4096)
        check("REBUILD_LIBRARY", "23")
        check("CANCEL_LIBRARY_REBUILD", "24")
        check("GET_SYSTEM_INFO", "25")
        check("GET_SYSTEM_STATS", "26")
        check("GET_DIAGNOSTICS", "27 02", 2)
        check("GET_OTA_STATUS", "28")
        check("OTA_BEGIN", "29 00800100 78563412", 98304, 0x12345678)
        check("OTA_DATA", "2a 00000000 09000000 313233343536373839", 0, "123456789".toByteArray())
        check("OTA_CANCEL", "2b")
        check("REBOOT", "2c")
        check("POWER_OFF", "2d")
        check("GET_LED_SETTINGS", "2e")
        check("GET_DAC_MODE", "35")
        check("GET_TIME", "39")
        check("SET_TIME", "3a 00562183", 2200000000L)
        assertEquals(2199999999L, reply("GET_TIME", "3900 00562183 ff552183 01").getLong("boot_utc"))
        assertThrows(ProtocolError::class.java) { reply("GET_TIME", "3900 00562183 ff552183 00") }
        assertThrows(ProtocolError::class.java) { Api.request("SET_TIME", 4102444800L) }
        check("CLEAR_BATTERY_HISTORY", "3b 78563412", 0x12345678)
        check("GET_BATTERY_HISTORY_INFO", "37")
        check("GET_BATTERY_HISTORY", "38 01 1032547698badcfe", 1, 0xfedcba9876543210uL)
        for (mode in 0..2) {
            check("SET_DAC_MODE", "360$mode", mode)
            assertEquals(mode, reply("GET_DAC_MODE", "35000$mode").getInt("mode"))
            assertEquals(mode, reply("SET_DAC_MODE", "36000$mode").getInt("mode"))
        }
        for (code in 0x30..0x34) assertNull(Api.commandName(code))
        assertThrows(ProtocolError::class.java) { Api.request("GET_DAC_MODE", 0) }
        assertThrows(ProtocolError::class.java) { Api.request("SET_DAC_MODE", 3) }
        assertThrows(ProtocolError::class.java) { Api.request("SET_DAC_MODE") }
        assertThrows(ProtocolError::class.java) { Api.response("SET_DAC_MODE", hex("360303")) }
        check("SET_LED_SETTINGS", "2f 020100010005", 2, 1, 0, true, false, 5)
    }

    @Test fun settingTypesAndRangesAreCheckedBeforeWriting() {
        for (value in listOf(-1, 65L, true, 1.0, "32", JSONObject.NULL)) {
            assertThrows(ProtocolError::class.java) { Api.request("SET_VOLUME", JSONObject().put("volume", value)) }
        }
        val missing = JSONObject().put("volume", 12)
        assertThrows(ProtocolError::class.java) { Api.request("SET_STARTUP_SETTINGS", missing) }
        assertThrows(ProtocolError::class.java) { Api.request("SET_VOLUME", missing.put("gain", 1)) }
        assertThrows(ProtocolError::class.java) { Api.request("SET_SHUFFLE", 1) }
        assertThrows(ProtocolError::class.java) { Api.request("SET_PLAYBACK_SETTINGS", 1, 0, 2, false, 10) }
        assertThrows(ProtocolError::class.java) { Api.request("PLAY_INDEX", 0x1_0000_0000L) }
        assertThrows(ProtocolError::class.java) { Api.request("PLAY", java.util.Collections.nCopies(Wire.MAX, 1 to 1), 0, false, 0) }
        assertThrows(ProtocolError::class.java) { Api.request("GET_TRACK_INFO", java.util.Collections.nCopies(Wire.MAX, 1)) }
    }

    @Test fun idleDelayUsesSecondsOrTheDisabledSentinel() {
        for ((delay, encoded) in listOf(0 to "0000", 10 to "0a00", 3600 to "100e", 65535 to "ffff")) {
            val value = reply("GET_PLAYBACK_SETTINGS", "1c00 030a000a01 $encoded")
            assertEquals(delay, value.getInt("idle_delay_seconds"))
            assertArrayEquals(hex("1d 030a000a01 $encoded"), Api.request("SET_PLAYBACK_SETTINGS", value))
        }
        for (invalid in listOf(-1, 3601, 65534, 65536)) {
            assertThrows(ProtocolError::class.java) {
                Api.request("SET_PLAYBACK_SETTINGS", 3, 10, 10, true, invalid)
            }
        }
        for (encoded in listOf("", "110e", "feff")) {
            assertThrows(ProtocolError::class.java) {
                Api.response("GET_PLAYBACK_SETTINGS", hex("1c00 030a000a01 $encoded"))
            }
        }
    }

    @Test fun allEventsAndMalformedPayloads() {
        val events = mapOf(
            "TRACK_CHANGED" to "80 0c000000 03000000", "PLAYBACK_CHANGED" to "81 02 e8030000",
            "SHUFFLE_CHANGED" to "82 01", "REPEAT_CHANGED" to "83 02", "VOLUME_CHANGED" to "84 21",
            "GAIN_CHANGED" to "85 00", "OUTPUT_CHANGED" to "86 03", "BATTERY_CHANGED" to "87 ff 00",
            "CHARGING_ENABLED_CHANGED" to "88 01", "HOLD_CHANGED" to "89 00", "CARD_CHANGED" to "8a 01 78563412 00",
            "LIBRARY_PROGRESS" to "8b 02 03000000 4e000000 07000000", "LIBRARY_CHANGED" to "8c ffffffff",
            "PLAYBACK_ERROR" to "8d 0c000000 00000000", "QUEUE_CHANGED" to "8e 01000100 00000100"
        )
        for ((name, raw) in events) {
            val bytes = hex(raw)
            assertEquals(name, Api.event(bytes).first)
            assertThrows(ProtocolError::class.java) { Api.event(bytes + 0) }
            assertThrows(ProtocolError::class.java) { Api.event(bytes.copyOf(bytes.size - 1)) }
        }
        assertEquals(0xffffffffL, Api.event(hex("8c ffffffff")).second.getLong("library_version"))
        assertEquals(5, Api.event(hex("8a 02 00000000 05")).second.getInt("card_error"))
        for (raw in listOf("", "01", "8f", "80 00000000 01000000", "81 03 00000000", "82 02",
            "83 03", "84 41", "85 ff", "86 04", "87 65 00", "87 64 02", "88 02", "89 ff",
            "8a 02 01000000 00", "8a 01 00000000 05", "8b 02 00000000 01000000 02000000", "8b 07 00000000 00000000 00000000", "8c 00000000",
            "8d 00000000 03000000", "8e 00000000 01000000", "8e 03000000 03000000")) {
            assertThrows(raw, ProtocolError::class.java) { Api.event(hex(raw)) }
        }
    }

    @Test fun snapshotsAndBinaryData() {
        val device = reply("GET_DEVICE_INFO", "01 00 78563412 04030201 0100 efcdab89")
        assertEquals(0x89abcdefL, device.getLong("firmware_crc"))
        val state = reply("GET_STATE", "02 00 02 0c000000 e8030000 40 01 03 01 00 02 ff 00 01 01 78563412 05 00")
        assertEquals(64, state.getInt("volume"))
        assertEquals(false, state.get("shuffle"))
        assertEquals(0x12345678L, state.getLong("library_version"))
        assertEquals(0, state.getInt("card_error"))
        val queue = reply("GET_QUEUE", "06 00 10000000 0f000000 03000000 0c000000 0c000000 03000000")
        assertEquals("[12,12,3]", queue.getJSONArray("tracks").toString())
        assertEquals(0xfffffffeL, reply("GET_QUEUE", "06 00 ffffffff feffffff 00000000").getLong("cursor"))
        assertEquals(0xffffffffL, reply("GET_SLEEP", "14 00 ffffffff").getLong("seconds"))
        assertFalse(reply("GET_HOLD_SETTINGS", "1a 00 010101010100").getBoolean("volume"))
        assertEquals(5, reply("GET_LED_SETTINGS", "2e 00 020100010005").getInt("duration_s"))
        assertEquals(255, reply("GET_STARTUP_SETTINGS", "1e 00 000f0fff010200").getInt("gain"))
        assertEquals(1L shl 37, reply("GET_CARD_INFO", "20 00 02 0000000020000000 0000000010000000").getLong("capacity"))
        assertEquals(56, reply("GET_LIBRARY_INFO", "21 00 78563412 38000000 06000000 10270000").getInt("track_count"))
        assertArrayEquals(hex("ab".repeat(1808)), reply("GET_LIBRARY", "22 00 10070000" + "ab".repeat(1808)).get("data") as ByteArray)
        assertArrayEquals(hex("ff04"), reply("GET_DIAGNOSTICS", "27 00 02000000 ff04").get("data") as ByteArray)
        val info = reply("GET_SYSTEM_INFO", "25 00 9000 00000700 00c80300 00190000 0000000001000000 0000004000000000")
        assertEquals(1L shl 32, info.getLong("storage_capacity"))
        val stats = reply("GET_SYSTEM_STATS", "26 00 ffffffff 64 9000 b001 01 02 03 04 05 fe 06 00010000 00020000 26")
        assertEquals(432, stats.getInt("apll_mhz"))
        assertEquals(512, stats.getInt("stack_peak"))
        assertEquals(38, stats.getInt("bb_load"))
        val prefix = byteArrayOf(0x26, 0) + ByteArray(24)
        assertEquals(255, Api.response("GET_SYSTEM_STATS", prefix + (-1).toByte()).getInt("bb_load"))
        assertThrows(ProtocolError::class.java) { Api.response("GET_SYSTEM_STATS", prefix + 101.toByte()) }
        for (slot in listOf("444f4f47", "41495254")) {
            assertEquals(2, reply("GET_OTA_STATUS", "28 00 05000000 78563412 $slot 01 04030201 02").getInt("upload_state"))
        }
        assertEquals(0xcbf43926L, reply("OTA_DATA", "2a 00 09000000 2639f4cb").getLong("crc"))
    }

    @Test fun signedGaugeRegistersAndConversions() {
        val record = reply("GET_BATTERY", "12 00 804b 004c 00c8 00c0 00fb 000a 100e 0010 2010 0011 " +
            "3930 80fd ffff 0a00 0100 0200 ffff 075f fcff 5aa0 0057 00fe 00c8 3940 1616")
        assertEquals(0x1616, record.getInt("config"))
        assertEquals(-1280, record.getInt("current"))
        assertEquals(65535, record.getInt("qh"))
        val units = Api.battery(record)
        assertTrue(units.isNull("time_to_empty_s"))
        for ((key, value) in mapOf("rep_soc_pct" to 75.5, "voltage_mV" to 4000.0, "avg_voltage_mV" to 3840.0,
            "current_mA" to -200.0, "avg_current_mA" to 400.0, "remaining_capacity_mAh" to 1800.0,
            "cycles" to 123.45, "temperature_C" to -2.5, "die_temperature_C" to -2.0, "age_pct" to 87.0,
            "time_to_full_s" to 56.25, "full_soc_threshold_pct" to 95.0, "charge_term_current_mA" to -.625,
            "empty_mV" to 3200.0, "recovery_mV" to 3600.0)) {
            assertEquals(key, value, units.getDouble(key), .00001)
        }
    }

    @Test fun malformedResponses() {
        for ((name, raw) in listOf(
            "GET_DEVICE_INFO" to "01 00 78563412 04030201 0100",
            "SET_VOLUME" to "0f0420", "SET_VOLUME" to "0f0041", "SET_GAIN" to "100302",
            "SET_OUTPUT" to "1100ff", "SET_SHUFFLE" to "0d0002", "SET_REPEAT" to "0e0003",
            "GET_SLEEP" to "140081510100", "GET_QUEUE" to "060001000000 00000000 01000000 00000000",
            "GET_QUEUE" to "060001000000 01000000 00000000",
            "GET_QUEUE" to "060041000000 00000000 41000000" + "01000000".repeat(65),
            "GET_BUTTONS" to "1800 040b030c09000a000f", "GET_HOLD_SETTINGS" to "1a00 010101010102",
            "GET_LED_SETTINGS" to "2e00 010101010104", "SET_LED_SETTINGS" to "2f00 010301010102",
            "GET_PLAYBACK_SETTINGS" to "1c00 0300000a01 0a00", "GET_STARTUP_SETTINGS" to "1e00 000f0fff040200",
            "GET_CARD_INFO" to "2000 01 0000000000000000 0100000000000000",
            "GET_LIBRARY_INFO" to "2100 00000000 38000000 06000000 10270000",
            "GET_OTA_STATUS" to "2800 05000000 78563412 00000000 01 04030201 02"
        )) assertThrows(name, ProtocolError::class.java) { Api.response(name, hex(raw)) }
    }

    private val trackFields = "00000000 0500 612e6d3461 0000000000010000 0200 d091 " +
        "0000 0000 0000 0000 cf07 0300 0500 409c0000 08 0a 44ac0000 10 02 00c40900"
    private val track = "0c000000 $trackFields"

    @Test fun trackRecordsUseStrictUtf8AndLargeSizes() {
        val tracks = reply("GET_TRACK_INFO", "03 00 02000000 $track $track").getJSONArray("tracks")
        assertEquals(2, tracks.length())
        val song = tracks.getJSONObject(1)
        assertEquals("Б", song.getString("title"))
        assertEquals(1L shl 40, song.getLong("file_size"))
        assertEquals(44100, song.getInt("sample_rate"))
        assertEquals(640000, song.getInt("bitrate"))
        assertFalse(song.has("cover_offset"))
        assertFalse(song.has("cover_size"))
        for (raw in listOf("0000", "ffffffff", "00000000 00", "01000000 " + track.replace("d091", "4100"),
            "01000000 " + track.replace("d091", "ffff"))) {
            assertThrows(ProtocolError::class.java) { Api.response("GET_TRACK_INFO", hex("03 00 $raw")) }
        }
    }

    @Test fun trackRecordsEndAfterBitrate() {
        val minimal = "01000000" + "00".repeat(46)
        val tracks = reply("GET_TRACK_INFO", "0300 02000000 $minimal $minimal").getJSONArray("tracks")
        assertEquals(2, tracks.length())
        assertThrows(ProtocolError::class.java) {
            Api.response("GET_TRACK_INFO", hex("0300 01000000 $track 00000000 0000"))
        }
    }

    private fun deflate(data: ByteArray) = ByteArrayOutputStream().apply {
        DeflaterOutputStream(this).use { it.write(data) }
    }.toByteArray()

    @Test fun libraryChecksZlibIntegrityRecordBoundariesAndFolderGraph() {
        fun compress(raw: String) = deflate(hex(raw))
        fun decode(bytes: ByteArray) = Api.library(bytes.inputStream(),
            JSONObject().put("size", bytes.size).put("folder_count", 1).put("track_count", 1))
        val folder = "01000000 03000000 00000000 0100 61"
        val child = track.replaceFirst("00000000", "03000000")
        val bytes = compress("$folder 01000000 $child")
        val (folders, tracks) = decode(bytes)
        assertEquals("a", folders.getValue(3).getString("name"))
        assertEquals("Б", tracks.getValue(12).getString("title"))
        for (bad in listOf(bytes + 1, bytes.copyOf(bytes.size - 1), bytes + bytes, byteArrayOf(1, 2, 3),
            compress("$folder 01000000 $child 00"), compress("$folder 01000000 $child 00000000 0000"), compress("$folder 00000000"),
            compress(folder.replace("00000000", "03000000") + "01000000 $child"),
            compress(folder.replace("00000000", "09000000") + "01000000 $child"),
            compress("$folder 01000000 " + child.replace("03000000", "04000000")))) {
            assertThrows(ProtocolError::class.java) { decode(bad) }
        }
    }

    // Metadata from the synthetic FAT32 sample, repacked without the old image fields.
    private fun sample(name: String) =
        checkNotNull(javaClass.getResourceAsStream("/library-sample/$name")).use { it.readBytes() }

    @Test fun trackRepliesAndLibraryAgreeAcrossShortReads() {
        val info = Api.response("GET_LIBRARY_INFO", sample("GET_LIBRARY_INFO.response"))
        val songs = Api.response("GET_TRACK_INFO", sample("GET_TRACK_INFO.response")).getJSONArray("tracks")
        val bytes = sample("library.bin")
        assertEquals(bytes.size, info.getInt("size"))
        assertEquals(info.getInt("track_count"), songs.length())
        assertEquals("Трек.flac", songs.getJSONObject(0).getString("filename"))
        fun stream(data: ByteArray, chunk: Int) = object : ByteArrayInputStream(data) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, chunk))
        }
        for (chunk in listOf(1, 7, bytes.size - 1, bytes.size, bytes.size + 1)) {
            val (folders, tracks) = Api.library(stream(bytes, chunk), info)
            assertEquals("ALBUM", folders.getValue(1L).getString("name"))
            assertEquals(songs.length(), tracks.size)
            for (i in 0 until songs.length()) {
                val song = songs.getJSONObject(i)
                val entry = tracks.getValue(song.getLong("track_id"))
                for (field in song.keys()) assertEquals(field, song.get(field), entry.get(field))
                assertEquals(i + 1, song.getInt("track_id"))
            }
            // Reject both unread and already buffered bytes past the checksum.
            assertThrows(ProtocolError::class.java) { Api.library(stream(bytes + 0, chunk), info) }
        }
        for (size in listOf(bytes.size - 1, bytes.size + 1)) {
            assertThrows(ProtocolError::class.java) { Api.library(bytes.inputStream(), info.put("size", size)) }
        }
    }
}
