package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

/** A valid error reply may include the current value of a setting. */
internal class Rejected(
    val command: String,
    val status: String,
    val data: JSONObject
) : Exception("$command: $status")

/** Current Player API v1. Multi-byte integers on the wire are little endian. */
internal object Api {
    val utcRange = 1577836800L..4102444799L
    private val commands = """
        GET_DEVICE_INFO GET_STATE GET_TRACK_INFO PLAY PLAY_INDEX GET_QUEUE PAUSE RESUME STOP
        NEXT PREV SEEK SET_SHUFFLE SET_REPEAT SET_VOLUME SET_GAIN SET_OUTPUT GET_BATTERY
        SET_CHARGING GET_SLEEP SET_SLEEP GET_AUTO_POWER_OFF SET_AUTO_POWER_OFF GET_BUTTONS
        SET_BUTTONS GET_HOLD_SETTINGS SET_HOLD_SETTINGS GET_PLAYBACK_SETTINGS SET_PLAYBACK_SETTINGS
        GET_STARTUP_SETTINGS SET_STARTUP_SETTINGS GET_CARD_INFO GET_LIBRARY_INFO GET_LIBRARY
        REBUILD_LIBRARY CANCEL_LIBRARY_REBUILD GET_SYSTEM_INFO GET_SYSTEM_STATS GET_DIAGNOSTICS
        GET_OTA_STATUS OTA_BEGIN OTA_DATA OTA_CANCEL REBOOT POWER_OFF GET_LED_SETTINGS SET_LED_SETTINGS
    """.trim().split(Regex("\\s+")).mapIndexed { i, name -> name to i + 1 }.toMap() +
        mapOf("GET_DAC_MODE" to 0x35, "SET_DAC_MODE" to 0x36,
            "GET_BATTERY_HISTORY_INFO" to 0x37, "GET_BATTERY_HISTORY" to 0x38,
            "GET_TIME" to 0x39, "SET_TIME" to 0x3a, "CLEAR_BATTERY_HISTORY" to 0x3b)
    private val statuses = listOf("OK", "UNKNOWN_COMMAND", "INVALID_ARGUMENT", "ERROR")
    const val REBUILD_ERROR = 6
    val rebuildStages = 1 until REBUILD_ERROR
    private const val UINT_MAX = 0xffffffffL

    enum class CardError(val code: Int, val message: String) {
        UNSUPPORTED_FS(2, "Unsupported filesystem."),
        UNSUPPORTED_EXFAT_CLUSTER(3, "Unsupported exFAT cluster size (32 MiB)."),
        UNSUPPORTED_SECTOR_SIZE(4, "Unsupported sector size."),
        NTFS_NOT_SUPPORTED(5, "NTFS is not supported."),
        IO_ERROR(6, "Card read/init error.");

        companion object {
            fun fromCode(code: Int): CardError? = entries.firstOrNull { it.code == code }
        }
    }

    fun commandName(code: Int): String? = commands.entries.firstOrNull { it.value == code }?.key

    // B/H/I/Q = unsigned 8/16/32/64 bits, h = signed 16 bits, ? = checked boolean byte.
    private class Layout(val format: String = "", names: String = "") {
        val keys = if (names.isEmpty()) emptyList() else names.split(" ")
        init { check(format.length == keys.size) }
    }

    private val empty = Layout()
    private val settings = mapOf(
        "SHUFFLE" to Layout("?", "enabled"),
        "REPEAT" to Layout("B", "mode"),
        "VOLUME" to Layout("B", "volume"),
        "GAIN" to Layout("B", "gain"),
        "OUTPUT" to Layout("B", "output"),
        "CHARGING" to Layout("?", "enabled"),
        "SLEEP" to Layout("I", "seconds"),
        "AUTO_POWER_OFF" to Layout("B", "minutes"),
        "BUTTONS" to Layout("BBBBBBBBB", "input_short input_long output_short output_long " +
            "gain_short gain_long charge_short charge_long power_short"),
        "HOLD_SETTINGS" to Layout("??????", "input output gain charge power volume"),
        "PLAYBACK_SETTINGS" to Layout("BHB?H", "prev_restart_threshold seek_step_seconds seek_speed reshuffle_on_repeat idle_delay_seconds"),
        "DAC_MODE" to Layout("B", "mode"),
        "LED_SETTINGS" to Layout("BBB??B", "gain_mode output_mode usb_mode charge_led library_led duration_s"),
        "STARTUP_SETTINGS" to Layout("BBBBBB?", "volume_mode volume volume_limit gain output restore_mode auto_resume")
    )
    private val requests = mapOf(
        "CLEAR_BATTERY_HISTORY" to Layout("I", "installation_id"),
        "SET_TIME" to Layout("I", "utc"),
        "PLAY_INDEX" to Layout("I", "index"),
        "GET_QUEUE" to Layout("II", "offset limit"),
        "SEEK" to Layout("II", "track_id position_ms"),
        "GET_LIBRARY" to Layout("II", "offset length"),
        "GET_DIAGNOSTICS" to Layout("B", "source"),
        "OTA_BEGIN" to Layout("II", "size crc")
    ) + settings.mapKeys { "SET_" + it.key }
    private val replies = mapOf(
        "GET_TIME" to Layout("IIB", "utc boot_utc source"),
        "SET_TIME" to Layout("I", "utc"),
        "GET_DEVICE_INFO" to Layout("IIHI", "device_id firmware_version api_version firmware_crc"),
        "GET_BATTERY_HISTORY_INFO" to Layout("IIIIUUIII",
            "phase error installation_id failed_sweeps curve health pending commits max_write_us"),
        "GET_STATE" to Layout("BIIBBB??BB??BIBB", "playback track_id position_ms volume gain output hold shuffle " +
            "repeat battery charging charging_enabled card library_version library_stage card_error"),
        "GET_BATTERY" to Layout("HHHHhhHHHHHhHHHHHHHHHhHHH", "rep_soc vf_soc voltage avg_voltage current avg_current " +
            "remaining_capacity full_capacity design_capacity nominal_capacity cycles temperature " +
            "time_to_empty time_to_full fstat status qh full_soc_threshold charge_term_current " +
            "empty_voltage age die_temperature vf_ocv device_name config"),
        "GET_CARD_INFO" to Layout("BQQ", "filesystem capacity free_space"),
        "GET_LIBRARY_INFO" to Layout("IIII", "library_version track_count folder_count size"),
        "GET_SYSTEM_INFO" to Layout("HIIIQQ", "initial_cpu_mhz app_ram_total app_ram_used stack_total storage_capacity storage_free"),
        "GET_SYSTEM_STATS" to Layout("IBHHBBBBBBBIIB", "uptime_ms cpu_load cpu_mhz apll_mhz bb_source bb_divider " +
            "bb_bus_divider system_divider peripheral_divider clock_profile pll_result stack_used stack_peak bb_load"),
        "GET_OTA_STATUS" to Layout("IIIBIB", "firmware_version firmware_crc state slot installation_id upload_state"),
        "OTA_BEGIN" to Layout("II", "offset crc"),
        "OTA_DATA" to Layout("II", "offset crc")
    ) + settings.mapKeys { "SET_" + it.key } + settings.mapKeys { "GET_" + it.key }
    private val queue = Layout("II", "total cursor")
    private val events = listOf(
        "TRACK_CHANGED" to Layout("II", "track_id queue_index"),
        "PLAYBACK_CHANGED" to Layout("BI", "playback position_ms"),
        "SHUFFLE_CHANGED" to settings.getValue("SHUFFLE"),
        "REPEAT_CHANGED" to settings.getValue("REPEAT"),
        "VOLUME_CHANGED" to settings.getValue("VOLUME"),
        "GAIN_CHANGED" to settings.getValue("GAIN"),
        "OUTPUT_CHANGED" to settings.getValue("OUTPUT"),
        "BATTERY_CHANGED" to Layout("B?", "battery charging"),
        "CHARGING_ENABLED_CHANGED" to settings.getValue("CHARGING"),
        "HOLD_CHANGED" to Layout("?", "enabled"),
        "CARD_CHANGED" to Layout("BIB", "card library_version card_error"),
        "LIBRARY_PROGRESS" to Layout("BIII", "stage folder_count track_count processed"),
        "LIBRARY_CHANGED" to Layout("I", "library_version"),
        "PLAYBACK_ERROR" to Layout("II", "track_id queue_index"),
        "QUEUE_CHANGED" to queue
    )
    private val trackFields = Layout("HHHIBBIBBI",
        "year disc_number track_number duration_ms format codec sample_rate bit_depth channels bitrate")
    private val tags = listOf("title", "artist", "album", "album_artist", "genre")

    private fun verify(ok: Boolean, reason: String) {
        if (!ok) throw ProtocolError(reason)
    }

    private fun number(value: Any?, max: Long = UINT_MAX): Int {
        verify(value is Int || value is Long || value is Short || value is Byte, "Expected integer")
        val n = (value as Number).toLong()
        verify(n in 0..max, "Integer outside 0..$max")
        return n.toInt()
    }

    private fun flag(value: Any?): Byte = when (value) {
        true -> 1
        false -> 0
        else -> throw ProtocolError("Expected boolean")
    }

    fun request(name: String, vararg args: Any): ByteArray {
        val code = commands[name] ?: throw ProtocolError("Unknown command $name")
        fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).put(code.toByte())
        when (name) {
            "GET_BATTERY_HISTORY" -> {
                val position = args.getOrNull(1) as? ULong ?: throw ProtocolError("Expected u64 position")
                verify(args.size == 2 && position != 0uL, "Expected ring and nonzero u64 position")
                return buffer(10).put(number(args[0], 1).toByte()).putLong(position.toLong()).array()
            }
            "GET_TRACK_INFO" -> {
                val ids = args.singleOrNull() as? List<*> ?: throw ProtocolError("Expected track IDs")
                verify(ids.size <= (Wire.MAX - 5) / 4, "Too many IDs")
                val out = buffer(5 + ids.size * 4).putInt(ids.size)
                for (id in ids) out.putInt(number(id))
                return out.array()
            }
            "PLAY" -> {
                verify(args.size == 4, "Expected PLAY arguments")
                val ranges = args[0] as? List<*> ?: throw ProtocolError("Expected track ranges")
                verify(ranges.size <= (Wire.MAX - 11) / 8, "Too many ranges")
                val out = buffer(11 + ranges.size * 8).putInt(ranges.size)
                for (pair in ranges) {
                    if (pair !is Pair<*, *>) throw ProtocolError("Expected track range")
                    out.putInt(number(pair.first)).putInt(number(pair.second))
                }
                return out.putInt(number(args[1])).put(flag(args[2])).put(number(args[3], 2).toByte()).array()
            }
            "OTA_DATA" -> {
                verify(args.size == 2, "Expected OTA_DATA arguments")
                val bytes = args[1] as? ByteArray ?: throw ProtocolError("Expected OTA data")
                verify(bytes.size <= Wire.MAX - 9, "OTA_DATA exceeds transport limit")
                return buffer(9 + bytes.size).putInt(number(args[0])).putInt(bytes.size).put(bytes).array()
            }
        }
        val layout = requests[name] ?: empty
        val record = args.singleOrNull() as? JSONObject
        if (record != null) {
            verify(record.length() == layout.keys.size && layout.keys.all { record.has(it) }, "Wrong fields for $name")
        } else verify(args.size == layout.keys.size, "Wrong argument count for $name")
        val out = buffer(1 + layout.keys.size * 4)
        val checked = JSONObject()
        for ((i, key) in layout.keys.withIndex()) {
            val value = if (record != null) record.get(key) else args[i]
            when (layout.format[i]) {
                '?' -> out.put(flag(value))
                'B' -> out.put(number(value, 255).toByte())
                'H' -> out.putShort(number(value, 65535).toShort())
                'I' -> out.putInt(number(value))
                else -> error("Invalid request layout")
            }
            checked.put(key, value)
        }
        if (name.startsWith("SET_")) validate(name, checked)
        return out.array().copyOf(out.position())
    }

    private val limits = mapOf(
        "volume" to 64, "volume_limit" to 64, "volume_mode" to 1, "restore_mode" to 2,
        "playback" to 2, "mode" to 2, "repeat" to 2, "card" to 2, "library_stage" to REBUILD_ERROR,
        "stage" to REBUILD_ERROR, "cpu_load" to 100, "bb_source" to 1, "slot" to 1, "upload_state" to 2,
        "battery" to 100, "gain" to 1, "output" to 3
    )

    private fun validate(name: String, data: JSONObject) {
        fun n(key: String) = data.getLong(key)
        fun valid(ok: Boolean, field: String) {
            if (!ok) throw ProtocolError("$name: invalid $field")
        }
        for (key in data.keys()) {
            val max = limits[key] ?: continue
            if (data.get(key) is Boolean) continue // HOLD contains flags for gain, output and volume.
            val sentinel = key == "battery" || (name.endsWith("_STARTUP_SETTINGS") && (key == "gain" || key == "output"))
            valid(n(key) <= max || (sentinel && n(key) == 255L), key)
        }
        when (name) {
            "SET_TIME" -> valid(n("utc") in utcRange, "UTC")
            "GET_TIME" -> {
                val utc = n("utc")
                val boot = n("boot_utc")
                val source = n("source")
                valid(if (source == 0L) utc == 0L && boot == 0L
                    else source in 1L..2L && boot in 1L..utc && utc in utcRange, "clock")
            }
            "GET_BATTERY_HISTORY_INFO" -> {
                valid(n("phase") <= 6 && n("error") <= 8 && n("pending") <= 0xffffff, "history status")
                if (n("phase") == 4L) valid(n("error") == 0L && n("installation_id") != 0L, "ready journal")
            }
            "GET_BUTTONS", "SET_BUTTONS" -> for (key in data.keys()) valid(n(key) <= 14, key)
            "GET_LED_SETTINGS", "SET_LED_SETTINGS" ->
                valid(n("gain_mode") <= 2 && n("output_mode") <= 2 && n("usb_mode") <= 2 &&
                    n("duration_s") in listOf(1L, 2L, 3L, 5L, 10L), "LED settings")
            "GET_PLAYBACK_SETTINGS", "SET_PLAYBACK_SETTINGS" -> {
                valid(n("seek_step_seconds") != 0L && n("seek_speed") != 0L, "seek settings")
                val delay = n("idle_delay_seconds")
                valid(delay in 0L..3600L || delay == 65535L, "idle delay")
            }
            "GET_SLEEP", "SET_SLEEP" -> valid(n("seconds") <= 86400 || n("seconds") == UINT_MAX, "sleep timer")
            "TRACK_CHANGED", "PLAYBACK_ERROR" -> valid(n("track_id") != 0L, "track ID")
            "QUEUE_CHANGED", "GET_QUEUE" -> valid(n("cursor") < maxOf(1L, n("total")), "queue cursor")
            "LIBRARY_PROGRESS" -> valid(n("processed") <= n("track_count"), "rebuild progress")
            "GET_OTA_STATUS" -> valid(n("state") == 0x474f4f44L || n("state") == 0x54524941L, "slot state")
            "GET_CARD_INFO" -> valid(n("filesystem") in 1..2 && n("free_space") <= n("capacity"), "card information")
            "GET_LIBRARY_INFO" -> valid(n("library_version") != 0L && n("size") != 0L, "library metadata")
            "LIBRARY_CHANGED" -> valid(n("library_version") != 0L, "library version")
            "GET_STATE", "CARD_CHANGED" -> {
                valid(n("card") == 1L || n("library_version") == 0L, "unmounted card library")
                valid(n("card") == 2L || n("card_error") == 0L, "card error")
            }
            "GET_SYSTEM_STATS" -> {
                valid(n("bb_load") <= 100 || n("bb_load") == 255L, "BB load")
                valid(n("stack_used") <= n("stack_peak"), "stack statistics")
            }
            "GET_SYSTEM_INFO" -> valid(n("app_ram_used") <= n("app_ram_total") &&
                n("storage_free") <= n("storage_capacity"), "resource usage")
        }
    }

    fun event(data: ByteArray): Pair<String, JSONObject> = read(data) {
        val (name, layout) = events.getOrNull(octet() - 0x80) ?: throw ProtocolError("Unknown event")
        name to record(name, layout)
    }

    fun response(name: String, data: ByteArray): JSONObject = read(data) {
        verify(octet() == commands[name], "Invalid $name response")
        val status = statuses.getOrNull(octet()) ?: throw ProtocolError("Invalid $name status")
        if (status != "OK") {
            val confirmed = if (data.size == 2) JSONObject() else {
                verify(status == "ERROR" && name.startsWith("SET_"), "Unexpected $status data")
                record(name, replies.getValue(name)).also { finish() }
            }
            throw Rejected(name, status, confirmed)
        }
        when (name) {
            "GET_TRACK_INFO" -> {
                val n = uint()
                verify(n <= (data.size - 6) / 50, "Invalid track count")
                val tracks = JSONArray()
                repeat(n.toInt()) { tracks.put(track()) }
                JSONObject().put("tracks", tracks)
            }
            "GET_QUEUE" -> {
                val page = record(name, queue)
                val n = uint()
                verify(n <= minOf(64L, page.getLong("total")) && data.size == 14 + n.toInt() * 4, "Invalid queue page size")
                val ids = JSONArray()
                repeat(n.toInt()) {
                    val id = uint()
                    verify(id != 0L, "Zero queue track ID")
                    ids.put(id)
                }
                page.put("tracks", ids)
            }
            "GET_BATTERY_HISTORY" -> {
                val sector = bytes(508)
                val crc = uint()
                verify(CRC32().apply { update(sector) }.value == crc, "Invalid battery history CRC")
                obj("sector" to sector, "crc" to crc)
            }
            "GET_LIBRARY", "GET_DIAGNOSTICS" -> {
                val n = uint()
                verify(n == (data.size - 6).toLong(), "Invalid byte list size")
                JSONObject().put("data", bytes(n.toInt()))
            }
            else -> record(name, replies[name] ?: empty)
        }
    }

    fun batteryRecord(bytes: ByteArray) = read(bytes) { record("GET_BATTERY", replies.getValue("GET_BATTERY")) }

    /** Engineering units alongside the original unsigned and signed gauge registers. */
    fun battery(data: JSONObject): JSONObject {
        fun n(key: String) = data.getInt(key)
        val emptyVoltage = n("empty_voltage")
        val converted = JSONObject()
            .put("cycles", n("cycles") / 100.0)
            .put("age_pct", n("age") / 256.0)
            .put("full_soc_threshold_pct", (n("full_soc_threshold") and 0xfff8) / 256.0)
            .put("charge_term_current_mA", n("charge_term_current").toShort() * .15625)
            .put("empty_mV", (emptyVoltage ushr 7) * 10)
            .put("recovery_mV", (emptyVoltage and 127) * 40)
        fun convert(fields: String, unit: String, scale: Double) {
            for (key in fields.split(" ")) {
                val v = n(key)
                converted.put("${key}_$unit", if (unit == "s" && v == 65535) JSONObject.NULL else v * scale)
            }
        }
        convert("rep_soc vf_soc", "pct", 1.0 / 256)
        convert("voltage avg_voltage vf_ocv", "mV", .078125)
        convert("current avg_current", "mA", .15625)
        convert("remaining_capacity full_capacity design_capacity nominal_capacity", "mAh", .5)
        convert("temperature die_temperature", "C", 1.0 / 256)
        convert("time_to_empty time_to_full", "s", 5.625)
        return converted
    }

    private class Reader(private val input: DataInputStream) {
        fun octet() = input.read().also { verify(it >= 0, "Truncated list or record") }
        fun bytes(n: Int) = ByteArray(n).also { input.readFully(it) }
        private fun short() = java.lang.Short.reverseBytes(input.readShort())
        private fun ushort() = short().toInt() and 65535
        fun uint() = Integer.reverseBytes(input.readInt()).toLong() and UINT_MAX
        private fun size() = java.lang.Long.reverseBytes(input.readLong()).also { verify(it >= 0, "Unsupported size") }
        fun finish() = verify(input.read() < 0, "Trailing data in record stream")

        fun record(name: String, layout: Layout, result: JSONObject = JSONObject()): JSONObject {
            for ((i, key) in layout.keys.withIndex()) {
                val value: Any = when (layout.format[i]) {
                    'B' -> octet()
                    'H' -> ushort()
                    'h' -> short().toInt()
                    'I' -> uint()
                    'Q' -> size()
                    // Journal counters can exceed both Long.MAX_VALUE and JS integer precision.
                    'U' -> java.lang.Long.reverseBytes(input.readLong()).toULong().toString()
                    '?' -> when (octet()) {
                        0 -> false
                        1 -> true
                        else -> throw ProtocolError("$name: invalid boolean $key")
                    }
                    else -> error("Invalid reply layout")
                }
                result.put(key, value)
            }
            validate(name, result)
            return result
        }

        fun string(): String {
            val bytes = bytes(ushort())
            verify(bytes.lastOrNull() != 0.toByte(), "Null-terminated string")
            return bytes.decodeToString(throwOnInvalidSequence = true)
        }

        fun track(): JSONObject {
            val track = JSONObject().put("track_id", uint()).put("folder_id", uint())
                .put("filename", string()).put("file_size", size())
            for (key in tags) track.put(key, string())
            record("TrackInfo", trackFields, track)
            verify(track.getLong("track_id") != 0L && track.getInt("format") <= 11 &&
                track.getInt("codec") <= 13, "Invalid track metadata")
            return track
        }
    }

    private inline fun <T> read(stream: InputStream, block: Reader.() -> T): T {
        val reader = Reader(DataInputStream(stream))
        try {
            return reader.block().also { reader.finish() }
        } catch (_: EOFException) {
            throw ProtocolError("Truncated list or record")
        } catch (_: CharacterCodingException) {
            throw ProtocolError("Invalid UTF-8 string")
        } catch (_: ZipException) {
            throw ProtocolError("Invalid compressed library")
        }
    }

    private inline fun <T> read(data: ByteArray, block: Reader.() -> T) = read(ByteArrayInputStream(data), block)

    data class Library(
        val folders: Map<Long, JSONObject>,
        val tracks: Map<Long, JSONObject>
    )

    /** The entire library must be a single zlib stream, including its checksum. */
    fun library(stream: InputStream, info: JSONObject): Library {
        val inflater = Inflater()
        try {
            val compressed = InflaterInputStream(stream, inflater, 65536)
            val library = read(compressed.buffered(65536)) {
                fun count(field: String): Int {
                    val n = uint()
                    verify(n == info.getLong(field) && n <= Int.MAX_VALUE, "$field mismatch")
                    return n.toInt()
                }
                val folders = linkedMapOf<Long, JSONObject>()
                repeat(count("folder_count")) {
                    val id = uint()
                    verify(id != 0L && id !in folders, "Invalid or duplicate folder")
                    folders[id] = JSONObject().put("folder_id", id).put("parent_id", uint()).put("name", string())
                }
                val rooted = mutableSetOf(0L)
                for (start in folders.keys) {
                    var id = start
                    val path = mutableSetOf<Long>()
                    while (id !in rooted) {
                        val parent = folders[id] ?: throw ProtocolError("Orphan folder")
                        verify(path.add(id), "Folder cycle")
                        id = parent.getLong("parent_id")
                    }
                    rooted.addAll(path)
                }
                val tracks = linkedMapOf<Long, JSONObject>()
                repeat(count("track_count")) {
                    val track = track()
                    val id = track.getLong("track_id")
                    verify(id !in tracks && track.getLong("folder_id") in rooted, "Duplicate track or missing folder")
                    tracks[id] = track
                }
                Library(folders, tracks)
            }
            verify(inflater.finished(), "Invalid end of zlib stream")
            verify(inflater.bytesRead == info.getLong("size"), "Library size mismatch")
            verify(inflater.remaining == 0 && stream.read() == -1, "Trailing data after zlib stream")
            return library
        } finally {
            inflater.end()
        }
    }
}
