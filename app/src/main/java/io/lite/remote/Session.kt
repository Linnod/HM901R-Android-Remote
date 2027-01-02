package io.lite.remote

import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * The service calls all methods on one I/O thread. Connection/card changes invalidate
 * commands (version), player changes order snapshots (sample), and a track occurrence
 * change invalidates pending seeks (revision), including consecutive identical IDs.
 */
internal class Session(
    private val openLink: () -> PlayerLink,
    cacheDir: File,
    private val onFailure: (Exception) -> Unit = {},
    private val clock: () -> Long = System::nanoTime
) : Closeable {
    private val catalog = CatalogSync(cacheDir)
    private val updater = Updater()
    private var player: Player? = null
    private var queue: PlayerQueue? = null
    private var version = 0L
    private var sample = 0L
    private var revision = 0L
    private var connections = 0L
    private var manualDisconnect = false
    private var info: JSONObject? = null
    private var trackId: Long? = null
    private var current: JSONObject? = null
    private var battery: JSONObject? = null
    private var dacMode: Int? = null
    private var warning: String? = null
    private var lastStateOrProgress = 0L
    private var lastProgress: Long? = null

    val connected: Boolean get() = player != null
    val downloading get() = connected && catalog.transferring
    val volume: Int? get() = player?.state?.getInt("volume")

    override fun close() {
        val link = player
        player = null
        queue = null
        info = null
        battery = null
        dacMode = null
        trackId = null
        current = null
        warning = null
        lastProgress = null
        catalog.bind(null, null)
        updater.reset()
        version++
        sample++
        try {
            link?.close()
        } catch (_: IOException) {
            // Connection state has already been invalidated.
        }
    }

    fun disconnect(): JSONObject {
        manualDisconnect = true
        close()
        return snapshot()
    }

    private fun changed(name: String, data: JSONObject) {
        sample++
        if (name == "PLAYBACK_ERROR") {
            val id = data.getLong("track_id")
            val title = catalog.lookup(id)?.getString("name") ?: "track $id"
            warning = "Cannot play $title (queue entry ${data.getLong("queue_index") + 1})."
            return
        }
        val link = checkNotNull(player)
        val state = link.state
        val order = checkNotNull(queue)
        when (name) {
            "GET_STATE", "CARD_CHANGED", "LIBRARY_CHANGED" -> {
                val library = state.getLong("library_version").takeIf { state.getInt("card") == 1 }
                if (name != "GET_STATE" || library != info?.getLong("library_version")) {
                    version++
                    info = library?.let { obj("library_version" to it) }
                    order.replace(0, 0)
                    current = null
                    updater.reset()
                }
                catalog.bind(link.device, state, changed = name == "CARD_CHANGED")
                lastStateOrProgress = clock()
            }
            "LIBRARY_PROGRESS" -> {
                catalog.progress(data)
                lastStateOrProgress = clock()
            }
            "QUEUE_CHANGED" -> order.replace(data.getLong("total"), data.getLong("cursor"))
            "TRACK_CHANGED" -> order.trackChanged(data.getLong("queue_index"))
        }
        if (trackId != state.getLong("track_id") || name == "TRACK_CHANGED") {
            revision++
            trackId = state.getLong("track_id")
            current = null
        }
        if (state.getInt("battery") == 255) battery = null
        order.update(state)
    }

    private fun connect(): JSONObject {
        val link = Player(openLink(), clock, ::changed)
        player = link
        queue = PlayerQueue(link, catalog)
        version++
        link.open()
        val utc = System.currentTimeMillis() / 1000
        if (utc in Api.utcRange && link.call("SET_TIME", utc).getLong("utc") != utc)
            throw ProtocolError("Clock confirmation mismatch")
        if (info != null) queue!!.refresh()
        battery = link.batteryGauge()
        val sleep = link.sleepTimer()
        readDacMode(link)
        manualDisconnect = false
        connections++
        return sleep
    }

    private fun cachedTrack() = trackId?.takeIf { it > 0 }?.let(catalog::lookup)

    private fun refresh(link: Player, data: JSONObject): JSONObject {
        val foreground = data.opt("foreground") == true
        // Reconcile physical switches such as HOLD on the existing UI poll
        // even if a change event was missed. Skip redundant reads in a burst.
        if (foreground || clock() - lastStateOrProgress >= 5_000_000_000L) {
            link.call("GET_STATE")
        }
        if (foreground && info != null) queue!!.reconcile()
        battery = link.batteryGauge()
        if (foreground || data.opt("version").asInteger() != version) {
            readDacMode(link)
            return link.sleepTimer()
        }
        return JSONObject()
    }

    private fun readDacMode(link: Player) {
        dacMode = null
        sample++
        dacMode = link.call("GET_DAC_MODE").getInt("mode")
    }

    private fun setDacMode(link: Player, mode: Int) {
        if (dacMode == null) throw UserError("Read the DAC mode first.")
        if (mode == dacMode) return
        val confirmed = try {
            link.call("SET_DAC_MODE", mode).getInt("mode")
        } catch (e: Rejected) {
            if (e.data.has("mode")) {
                dacMode = e.data.getInt("mode")
                sample++
            } else {
                readDacMode(link)
            }
            throw e
        }
        dacMode = confirmed
        sample++
        if (confirmed != mode) readDacMode(link)
        link.call("GET_STATE")
        if (confirmed != mode) throw UserError("The player did not confirm the requested DAC mode.")
    }

    private fun loadCurrent(link: Player, requested: Long?) {
        val id = trackId ?: return
        if (requested != revision || id == 0L || current != null || cachedTrack() != null) return
        val connection = version
        val record = link.call("GET_TRACK_INFO", listOf(id)).getJSONArray("tracks").getJSONObject(0)
        if (connection == version && requested == revision) {
            current = trackRow(record)
            sample++
        }
    }

    private fun seek(link: Player, data: JSONObject) {
        val id = trackId
        if (id == null || id == 0L || link.state.getInt("playback") == 0 || data.opt("revision").asInteger() != revision)
            throw UserError("Playback changed. Choose a position in the current track.")
        val position = data.number("position", 0xffffffffL)
        val duration = (cachedTrack() ?: current)?.optLong("duration") ?: 0L
        if (duration > 0 && position > duration) throw UserError("Choose a position within the current track.")
        link.call("SEEK", id, position)
    }

    private fun execute(action: String, data: JSONObject): JSONObject {
        if (action == "connect") {
            if (connected || data.opt("mode") != "bluetooth") throw UserError("Check the current connection.")
            return connect()
        }
        val link = player
        link?.poll()
        if (action == "poll") return if (link == null) JSONObject() else refresh(link, data)
        if (link == null || data.opt("version").asInteger() != version)
            throw UserError("Connection or card changed. Please try again.")
        val connection = version
        val order = checkNotNull(queue)
        when (action) {
            "disconnect" -> {
                link.trace?.record("user_disconnect")
                manualDisconnect = true
                close()
            }
            "catalogRows" -> return catalog.rows(data)
            "catalogDownload", "catalogBuild", "catalogCancel" -> {
                catalog.control(link, action)
                lastProgress = null
            }
            "catalogPlay" -> order.play(data)
            "queueView", "queueJump" -> {
                if (info == null) throw UserError("Insert a readable card first.")
                if (action == "queueView") return order.view(data)
                order.jump(data)
            }
            "current" -> loadCurrent(link, data.opt("revision").asInteger())
            "readDacMode" -> readDacMode(link)
            "setDacMode" -> setDacMode(link, data.number("mode", 2).toInt())
            "readSleep" -> return link.sleepTimer()
            "setSleep" -> return link.sleepTimer(data.number("seconds", 86400))
            "settings", "saveSettings" -> return link.settings(data, save = action == "saveSettings")
            "battery" -> battery = link.batteryGauge()
            "batteryHistoryClear" -> {
                if (data.opt("confirmed") != true) throw UserError("Confirm clearing battery history.")
                return link.history.clear(link)
            }
            "batteryHistoryInfo" -> return obj("history" to link.history.start(link))
            "batteryHistoryPage" -> return obj("page" to link.history.next(link, data.number("ring", 1).toInt(),
                data.optString("position")))
            "system" -> {
                val system = link.call("GET_SYSTEM_INFO")
                val media = if (info != null && connection == version)
                    link.call("GET_CARD_INFO") else null
                if (link.state.getLong("library_version") == 0L) media?.put("free_space", JSONObject.NULL)
                return obj("system" to system, "media" to media?.takeIf { connection == version })
            }
            "stats" -> return obj("stats" to link.call("GET_SYSTEM_STATS"))
            "diagnostics" -> return link.diagnosticReport(data.number("source", 2))
            "ota" -> return updater.run(link, data)
            "reboot", "powerOff" -> {
                if (data.opt("confirm") != action) throw UserError("Confirm the power action first.")
                manualDisconnect = true
                link.call(if (action == "reboot") "REBOOT" else "POWER_OFF")
                link.trace?.record("power_command_confirmed")
                close()
            }
            "seek" -> seek(link, data)
            "applyAudio" -> link.applyAudio(data) { connection == version }
            "volume" -> link.setVolume(data)
            "repeat" -> link.call("SET_REPEAT", data.number("repeat", 2))
            "shuffle", "charging" -> {
                val enabled = data.opt("enabled") as? Boolean ?: throw UserError("Choose on or off.")
                if (action == "shuffle") order.setShuffle(enabled) else link.call("SET_CHARGING", enabled)
            }
            "pause", "resume", "stop", "next", "prev" -> link.call(action.uppercase())
            else -> throw UserError("This action is unavailable. Reopen Remote and try again.")
        }
        return JSONObject()
    }

    fun adjustVolume(delta: Int): JSONObject? {
        val link = player ?: return null
        require(delta == -1 || delta == 1)
        val connection = version
        val route = link.state.audioRoute()
        val before = sample
        return respond("volume") {
            // A physical volume change may already be waiting on the socket. Keep
            // the key relative to the latest level, but tied to its original route.
            link.poll()
            if (version != connection || route != link.state.audioRoute())
                throw UserError("Gain or output changed. Check the volume before adjusting it.")
            val level = link.state.getInt("volume")
            val target = (level + delta).coerceIn(0, 64)
            if (target != level) link.call("SET_VOLUME", target)
            else if (sample == before) return null
            JSONObject()
        }
    }

    // A selected image changes the presentation only. No command to the player.
    fun artworkChanged(): JSONObject {
        sample++
        return snapshot()
    }

    private fun snapshot(): JSONObject {
        val link = player
        val local = cachedTrack()
        val track = local ?: current
        val state = link?.let {
            JSONObject().merge(it.state)
                .put("mode", it.state.getInt("playback")).put("position", it.positionMs())
                .put("revision", revision).put("duration", track?.optLong("duration") ?: 0L)
        }
        val mode = if (link != null) "bluetooth" else null
        val result = obj(
            "version" to version, "sample" to sample, "state" to state, "info" to info,
            "dacMode" to dacMode, "gauge" to battery, "mode" to mode, "manualDisconnect" to manualDisconnect,
            "warning" to warning, "reconnects" to (connections - 1).coerceAtLeast(0),
            "lastRequestMs" to link?.lastRequestMs, "device" to link?.diagnostics(),
            "order" to queue?.describe(), "catalog" to catalog.describe(),
            "track" to track, "catalogTrack" to local?.get("id")
        )
        warning = null
        return result
    }

    private fun failed(e: Exception, connecting: Boolean): JSONObject {
        val stage = if (connecting) player?.trace?.setupStage else null
        val message = connectionMessage(e, connecting, connected, stage)
        close()
        onFailure(e)
        return obj("error" to message)
    }

    /** Consume unsolicited events without sending a poll command or resetting deadlines. */
    fun poll(): JSONObject? {
        val link = player ?: return null
        val before = sample
        return try {
            link.poll()
            if (sample != before) snapshot() else null
        } catch (e: Exception) {
            val failure = failed(e, false)
            snapshot().merge(failure)
        }
    }

    private fun rejected(e: Rejected, action: String): JSONObject {
        if (e.command == "POWER_OFF" || e.command == "REBOOT") manualDisconnect = false
        val message = "${e.command} failed (${e.status})." + if (e.command == "SET_OUTPUT")
            " Playback may be paused. Disconnect audio equipment before switching." else ""
        val reply = obj("error" to message)
        if (e.data.length() > 0) {
            if (e.command == "SET_SLEEP") reply.put("sleepSeconds", e.data.get("seconds"))
            if (action == "saveSettings") reply.put("settings", e.data)
        }
        return reply
    }

    fun request(data: JSONObject): JSONObject {
        val action = data.optString("action")
        return respond(action) { execute(action, data) }
    }

    /** One block per worker turn. Transport events and completion are published immediately. */
    fun downloadStep(): JSONObject? {
        val link = player ?: return null
        if (!downloading) return null
        val before = sample
        val reply = command("catalogDownload") {
            link.poll()
            catalog.downloadStep(link)
            JSONObject()
        }
        val now = clock()
        val last = lastProgress
        if (downloading && before == sample && !reply.has("error") && last != null && now - last < 150_000_000L)
            return null
        lastProgress = now.takeIf { downloading }
        sample++
        return snapshot().merge(reply)
    }

    private inline fun respond(action: String, run: () -> JSONObject): JSONObject {
        val reply = command(action, run)
        return snapshot().merge(reply)
    }

    private inline fun command(action: String, run: () -> JSONObject): JSONObject {
        val connecting = action == "connect" && !connected
        return try {
            val result = run()
            player?.let { link ->
                // applyAudio already drained events as part of its last route check.
                if (action != "applyAudio") link.poll()
                if (connecting) link.trace?.ready()
                if ((action == "catalogPlay" || action == "queueJump") && link.recheckQueue) {
                    queue!!.refresh()
                    link.recheckQueue = false
                }
            }
            result
        } catch (e: Rejected) {
            if (connecting) close()
            rejected(e, action)
        } catch (e: UserError) {
            if (connecting) close()
            obj("error" to e.message)
        } catch (e: Exception) {
            failed(e, connecting)
        }
    }
}
