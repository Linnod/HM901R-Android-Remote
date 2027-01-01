package io.lite.remote

import org.json.JSONObject
import java.io.Closeable

/** A synchronized Player API v1 connection, owned by Session's single I/O thread. */
internal class Player(
    private val link: PlayerLink,
    private val clock: () -> Long = System::nanoTime,
    private val changed: (String, JSONObject) -> Unit = { _, _ -> }
) : Closeable {
    lateinit var device: JSONObject
        private set
    lateinit var state: JSONObject
        private set
    var recheckQueue = false
    val history = BatteryHistory()
    var lastRequestMs: Long? = null
        private set
    private var since = 0L
    private var requests = 0L
    private var retried = 0L
    private var latencyMs = 0L

    fun open() {
        link.event = ::event
        traced("SYNC") { link.sync() }
        val info = call("GET_DEVICE_INFO")
        val version = info.getLong("api_version")
        link.trace?.record("api=$version firmware=${info.getLong("firmware_version")} " +
            "crc=${info.getLong("firmware_crc").toString(16).padStart(8, '0')}")
        if (version != 1L) {
            link.trace?.record("unsupported_api expected=1")
            throw UserError("Unsupported Player API version $version. Version 1 is required.")
        }
        device = info
        call("GET_STATE")
    }

    override fun close() = link.close()
    val trace get() = link.trace
    fun poll() = traced("POLL") { link.poll() }

    private fun <T> traced(stage: String, action: () -> T): T {
        val trace = link.trace ?: return action()
        return trace.step(stage, link.stats, action)
    }

    private fun event(raw: ByteArray) {
        if (!::device.isInitialized) return
        val (name, data) = Api.event(raw)
        if (!::state.isInitialized) {
            // The first GET_STATE supersedes all earlier state changes.
            if (name == "PLAYBACK_ERROR") changed(name, data)
            return
        }
        when (name) {
            "LIBRARY_CHANGED", "CARD_CHANGED" -> state
                .put("track_id", 0).put("playback", 0).put("position_ms", 0).put("library_stage", 0)
                .merge(data)
            "LIBRARY_PROGRESS" -> state.put("library_stage", data.get("stage"))
            "TRACK_CHANGED" -> {
                // A new selection cannot inherit the previous entry's running clock.
                state.put("track_id", data.get("track_id")).put("position_ms", 0)
                if (state.getInt("playback") == 1) state.put("playback", 2)
            }
            "PLAYBACK_CHANGED", "BATTERY_CHANGED" -> state.merge(data)
            "QUEUE_CHANGED", "PLAYBACK_ERROR" -> Unit
            else -> state.put(name.removeSuffix("_CHANGED").lowercase(), data.get(data.keys().next()))
        }
        if (data.has("position_ms") || name == "TRACK_CHANGED") since = clock()
        changed(name, data)
    }

    fun positionMs(): Long {
        val elapsed = if (state.getInt("playback") == 1) (clock() - since) / 1_000_000L else 0
        return state.getLong("position_ms") + elapsed
    }

    private fun repairs(): Long = (link.stats["checks"] ?: 0L) + (link.stats["resent"] ?: 0L) +
        (link.stats["requested"] ?: 0L)

    private fun exchange(name: String, request: ByteArray): JSONObject {
        val start = clock()
        val before = repairs()
        val response = link.exchange(request)
        latencyMs = (clock() - start + 500_000L) / 1_000_000L
        lastRequestMs = System.currentTimeMillis()
        requests++
        if (repairs() > before) retried++
        return try {
            Api.response(name, response)
        } catch (e: ProtocolError) {
            // A complete frame with a damaged journal sector only invalidates the read cursors.
            if (name == "GET_BATTERY_HISTORY") throw UserError("Gap in history. Invalid page or checksum. Refresh to retry.")
            throw e
        }
    }

    private fun setting(name: String, data: JSONObject) {
        val key = if (name == "SET_CHARGING") "charging_enabled" else name.removePrefix("SET_").lowercase()
        if (!state.has(key)) return
        if (link.orderUncertain) {
            call("GET_STATE")
        } else if (data.length() > 0) {
            state.put(key, data.get(data.keys().next()))
            changed(name, data)
        }
    }

    fun call(name: String, vararg args: Any): JSONObject = traced(name) { execute(name, args) }

    private fun execute(name: String, args: Array<out Any>): JSONObject {
        check(::device.isInitialized || name == "GET_DEVICE_INFO") { "Player API is not connected" }
        val request = try {
            Api.request(name, *args)
        } catch (e: ProtocolError) {
            // Only invalid local settings are recoverable. A damaged response ends the session.
            if (name.startsWith("SET_")) throw UserError("Check the setting values and try again.")
            throw e
        }
        var result = try {
            exchange(name, request)
        } catch (e: Rejected) {
            if (name.startsWith("SET_")) setting(name, e.data)
            throw e
        }

        // A repaired reply can predate an event. Only repeat reads, never writes.
        if (link.orderUncertain && (name == "GET_STATE" || name == "GET_BATTERY")) {
            result = exchange(name, request)
            if (link.orderUncertain) throw ProtocolError("Ambiguous snapshot after repair")
        }
        if ((name == "PLAY" || name == "PLAY_INDEX") && link.orderUncertain) recheckQueue = true
        when (name) {
            "GET_STATE" -> {
                state = JSONObject().merge(result)
                since = clock()
                changed(name, result)
            }
            "GET_TRACK_INFO" -> {
                val ids = args[0] as List<*>
                val tracks = result.getJSONArray("tracks")
                if (tracks.length() != ids.size || ids.indices.any {
                    tracks.getJSONObject(it).getLong("track_id") != (ids[it] as Number).toLong()
                }) throw ProtocolError("Wrong track order")
            }
            "GET_QUEUE" -> {
                val remaining = (result.getLong("total") - (args[0] as Number).toLong()).coerceAtLeast(0)
                val expected = minOf(remaining, (args[1] as Number).toLong())
                if (result.getJSONArray("tracks").length().toLong() != expected)
                    throw ProtocolError("Wrong queue page length")
            }
            "GET_LIBRARY" -> {
                val size = (result.get("data") as ByteArray).size.toLong()
                if (size !in 1..(args[1] as Number).toLong()) throw ProtocolError("Invalid library slice size")
            }
            "GET_OTA_STATUS" -> {
                if (result.getLong("firmware_version") != device.getLong("firmware_version") ||
                    result.getLong("firmware_crc") != device.getLong("firmware_crc"))
                    throw ProtocolError("Firmware identity mismatch")
            }
            "PLAY" -> if (link.orderUncertain) {
                call("GET_STATE")
            } else {
                state.put("shuffle", args[2]).put("repeat", args[3])
                changed(name, result)
            }
            "SET_SLEEP" -> if (link.orderUncertain) return call("GET_SLEEP")
            else -> if (name.startsWith("SET_")) setting(name, result)
        }
        return result
    }

    fun diagnostics() = JSONObject().merge(device)
        .put("requests", requests).put("retried", retried).put("latency", latencyMs)
        .put("frames", obj("tx" to 0, "rx" to 0).merge(JSONObject(link.stats)))
}
