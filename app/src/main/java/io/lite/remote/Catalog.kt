package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipException

private val formats = listOf("", "FLAC", "WAV", "DSF", "DFF", "APE", "MPEG Audio", "ADTS", "MP4", "Ogg", "ASF", "AIFF")

internal fun trackRow(track: JSONObject): JSONObject {
    val tags = JSONObject()
    for (key in listOf("title", "artist", "album", "album_artist", "genre", "year", "disc_number", "track_number")) {
        val value = track.get(key)
        if (value == "" || (value is Number && value.toLong() == 0L)) continue
        val label = when (key) {
            "album_artist" -> "albumArtist"
            "year" -> "date"
            "disc_number" -> "disc"
            "track_number" -> "track"
            else -> key
        }
        tags.put(label, value.toString())
    }
    val audio = obj("codec" to track.getInt("codec"), "format" to formats[track.getInt("format")],
        "hz" to track.getLong("sample_rate"), "bits" to track.getInt("bit_depth"),
        "channels" to track.getInt("channels"), "bps" to track.getLong("bitrate"), "tags" to tags)
    return obj("id" to track.getLong("track_id"), "parent" to -track.getLong("folder_id"),
        "name" to track.getString("filename"), "bytes" to track.getLong("file_size"),
        "duration" to track.getLong("duration_ms"), "audio" to audio)
}

internal class CatalogSnapshot(
    val token: String,
    folders: Map<Long, JSONObject>,
    private val tracks: Map<Long, JSONObject>
) {
    // Folder and track IDs have different namespaces, even on a single card.
    val positions = tracks.keys.sorted().withIndex().associate { it.value to it.index }
    private val directories = folders.values.map {
        obj("id" to -it.getLong("folder_id"), "parent" to -it.getLong("parent_id"),
            "name" to it.getString("name"), "folder" to true)
    }
    private val records = tracks.values.toList()
    val dirs get() = directories.size
    val size get() = dirs + tracks.size

    fun lookup(id: Long) = tracks[id]?.let(::trackRow)

    fun rows(offset: Int, count: Int): JSONObject {
        val end = offset + minOf(size - offset, count)
        val rows = JSONArray()
        for (i in offset until end) rows.put(if (i < dirs) directories[i] else trackRow(records[i - dirs]))
        return obj("rows" to rows, "more" to (end < size))
    }
}

internal class CatalogSync(cacheDir: File) {
    private val store = CatalogStore(File(cacheDir, "library-v1"))
    private var key: LibraryKey? = null
    private var card = -1
    private var stage = 0
    private var phase = "unavailable"
    private var detail = JSONObject()
    private var info = JSONObject()
    private var offset = 0L
    var snapshot: CatalogSnapshot? = null
        private set
    val rebuilding get() = stage in Api.rebuildStages
    val playable get() = snapshot != null && !rebuilding
    val transferring get() = phase == "open" || phase == "download" || phase == "verify"
    private val busy get() = rebuilding || transferring

    private fun set(value: String, vararg fields: Pair<String, Any?>) {
        if (value != "download" && value != "verify") {
            // Abandoned transfers can resume only after the header and length are checked again.
            // A successful transfer closes in publish(), where a close failure must abort publication.
            try { store.close() } catch (_: IOException) { /* No publication in progress. */ }
        }
        phase = value
        detail = obj(*fields)
    }

    private fun cacheError() = set("error", "message" to "Cannot store the library. Check free space on the phone.")

    fun bind(device: JSONObject?, state: JSONObject?, changed: Boolean = false) {
        if (device == null || state == null) {
            key = null
            card = -1
            stage = 0
            snapshot = null
            set("unavailable")
            return
        }
        val mounted = state.getInt("card")
        val current = state.getInt("library_stage")
        val next = if (mounted == 1) LibraryKey(device.getLong("device_id"), device.getInt("api_version"),
            state.getLong("library_version")) else null
        if (!changed && next == key && mounted == card) {
            if (current != stage) progress(obj("stage" to current))
            return
        }
        val rebuilt = rebuilding && !changed
        key = next
        card = mounted
        stage = 0
        snapshot = null
        try {
            store.close()
            if (changed) store.discard()
            val resume = store.pending(next)
            if (next != null && next.version != 0L) snapshot = store.load(next)
            when {
                next == null -> {
                    val message = if (card == 2) {
                        Api.CardError.fromCode(state.optInt("card_error", 0))?.message ?: "Card unreadable."
                    } else "No card mounted."
                    set("unavailable", "message" to message)
                }
                next.version == 0L -> set("missing")
                resume || rebuilt -> set("open")
                snapshot != null -> set("ready")
                else -> set("available")
            }
        } catch (_: IOException) { cacheError() }
        if (current != 0) progress(obj("stage" to current))
    }

    fun progress(data: JSONObject) {
        if (key == null) return
        stage = data.getInt("stage")
        when (stage) {
            in Api.rebuildStages -> set(listOf("idle", "walk", "tags", "count", "compress", "save")[stage],
                "found" to data.opt("track_count"), "folders" to data.opt("folder_count"),
                "done" to data.opt("processed"), "total" to data.opt("track_count"))
            Api.REBUILD_ERROR -> set("error", "message" to "Library rebuild failed. Check the card and try again.")
            else -> set("cancelled", "message" to "Library rebuild cancelled.")
        }
    }

    fun describe(): JSONObject = obj("enabled" to (card == 1), "missing" to (key?.version == 0L),
        "phase" to phase, "busy" to busy, "rebuilding" to rebuilding, "playable" to playable,
        "token" to snapshot?.token, "tracks" to (snapshot?.positions?.size ?: 0), "dirs" to (snapshot?.dirs ?: 0)
    ).also { result -> detail.keys().forEach { result.put(it, detail.get(it)) } }

    fun control(player: Player, action: String) {
        val active = key ?: throw UserError("Insert a readable memory card first.")
        when (action) {
            "catalogCancel" -> if (rebuilding) {
                player.call("CANCEL_LIBRARY_REBUILD")
                if (active === key && rebuilding) progress(obj("stage" to 0))
            } else if (transferring) {
                set("cancelled", "message" to "Library download cancelled.")
                try { store.discard() } catch (_: IOException) { cacheError() }
            }
            "catalogBuild" -> {
                if (busy) throw UserError("Finish or cancel library sync first.")
                val previous = stage
                player.call("REBUILD_LIBRARY")
                if (active === key && stage == previous) progress(obj("stage" to 1))
            }
            "catalogDownload" -> {
                if (busy || active.version == 0L) throw UserError("Wait for a library on the player first.")
                set("open")
            }
        }
    }

    fun downloadStep(player: Player) {
        val active = key ?: return
        if (!transferring) return
        val started = phase
        val reply = try {
            if (started == "download") player.call("GET_LIBRARY", offset, 639)
            else player.call("GET_LIBRARY_INFO")
        } catch (e: Rejected) {
            if (active === key && phase == started) set("error", "message" to "Cannot read the library from the player.")
            throw e
        }
        // A reinserted card can have identical version numbers. Match by instance.
        if (active !== key || started != phase) return
        try {
            if (started == "download") {
                val data = reply.get("data") as ByteArray
                require(data.size.toLong() == minOf(639L, info.getLong("size") - offset))
                store.append(offset, data)
                offset += data.size
            } else {
                if (reply.getLong("library_version") != active.version) {
                    snapshot = null
                    store.discard()
                    set("error", "message" to "Library changed. Reconnect to the player.")
                    return
                }
                if (started == "verify") {
                    snapshot = store.publish(active, reply)
                    set("ready")
                    return
                }
                info = reply
                offset = store.begin(active, info)
            }
            val total = info.getLong("size")
            set(if (offset == total) "verify" else "download",
                "done" to offset, "total" to total, "found" to info.getLong("track_count"))
        } catch (e: Exception) {
            when (e) {
                is ProtocolError, is ZipException, is IllegalArgumentException, is java.io.EOFException -> {
                    set("error", "message" to "Library verification failed. Download the library again.")
                    try { store.discard() } catch (_: IOException) { cacheError() }
                }
                is IOException -> cacheError()
                else -> throw e
            }
        }
    }

    fun lookup(trackId: Long) = snapshot?.lookup(trackId)
    fun rows(data: JSONObject): JSONObject {
        val view = snapshot
        if (view == null || view.token != data.optString("token")) throw UserError("Library changed. Reopen the library.")
        val offset = data.optInt("offset", 0)
        val limit = data.optInt("limit", view.size)
        if (offset !in 0..view.size || limit < 0) throw UserError("Invalid library range.")
        return view.rows(offset, limit)
    }
}
