package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject

private const val PAGE_SIZE = 32
private val repeats = arrayOf("off", "one", "all")
private val spaces = Regex("[\\s\\p{Z}]+")
private const val DOWNLOAD_QUEUE = "Download the current library to show the queue."

/** A local queue ID names one playback order, even when total and cursor stay the same. */
internal class PlayerQueue(private val player: Player, private val catalog: CatalogSync) {
    private var id = 0L
    private var count = 0L
    private var shuffle = false
    private var cursorNeedsRefresh = false
    private var repeat = 0
    private var cursor = 0L
    private var trackEvents = 0L
    private val readable get() = count == 0L || (catalog.snapshot != null && cursor < count)
    private val pages = mutableMapOf<Long, LongArray>()
    private val pendingChecks = mutableSetOf<Long>()
    private var words = emptyList<String>()
    private val matches = mutableMapOf<Long, Boolean>()
    private val hits = mutableListOf<Long>()
    private var scanned = 0L

    fun update(state: JSONObject) {
        val next = state.getBoolean("shuffle")
        if (next != shuffle && pages.isNotEmpty()) {
            // A settings reply can arrive without QUEUE_CHANGED. The old pages
            // are unusable and the selected track may now have a different index.
            replace(count, cursor)
            cursorNeedsRefresh = true
        }
        shuffle = next
        repeat = state.getInt("repeat")
    }

    fun setShuffle(enabled: Boolean) {
        val previous = shuffle
        val before = id
        player.call("SET_SHUFFLE", enabled)
        if (count > 0 && shuffle != previous && (id == before || cursorNeedsRefresh)) refresh()
    }

    fun trackChanged(index: Long) {
        trackEvents++
        cursor = index
    }

    private fun resetSearch(query: List<String>) {
        words = query
        matches.clear()
        hits.clear()
        scanned = 0
    }

    fun replace(total: Long, index: Long) {
        id++
        cursorNeedsRefresh = false
        count = total
        cursor = index
        pages.clear()
        pendingChecks.clear()
        resetSearch(emptyList())
    }

    fun refresh(force: Boolean = true) {
        val current = id
        val before = trackEvents
        val data = player.call("GET_QUEUE", 0, 0)
        if (id != current) return
        cursorNeedsRefresh = false
        if (before == trackEvents) cursor = data.getLong("cursor")
        val total = data.getLong("total")
        if (force || total != count) replace(total, cursor)
    }

    // The service consumes QUEUE_CHANGED continuously, including in the background.
    // Check one cached page on resume. Equal length and cursor alone cannot confirm
    // the order, so recheck other pages before browsing them or jumping into them.
    fun reconcile() {
        if (pages.isEmpty()) return refresh(force = false)
        pendingChecks.addAll(pages.keys)
        val offset = cursor / PAGE_SIZE * PAGE_SIZE
        page(if (offset in pages) offset else pages.keys.first(), verify = true)
    }

    fun play(data: JSONObject) {
        val snap = catalog.snapshot
        if (!catalog.playable || snap == null || data.opt("token") != snap.token)
            throw UserError("Library changed. Select tracks from the active library.")
        val invalid = "Select valid tracks from the current library."
        val values = data.optJSONArray("ids") ?: throw UserError(invalid)
        val index = if (data.has("index")) data.opt("index").asInteger() else 0L
        if (index == null || index !in 0L until values.length().toLong()) throw UserError(invalid)
        val ids = LongArray(values.length()) {
            values.get(it).asInteger()?.takeIf(snap.positions::containsKey) ?: throw UserError(invalid)
        }

        // Preserve the selected occurrence when repeated IDs move together under sorting.
        val selected = ids[index.toInt()]
        val occurrence = (0 until index.toInt()).count { ids[it] == selected }
        ids.sort()
        val start = ids.indexOf(selected) + occurrence
        val ranges = mutableListOf<Pair<Long, Long>>()
        var first = ids.first()
        for (i in 1 until ids.size) {
            // Ranges follow library positions, not arithmetic gaps between IDs.
            if (snap.positions.getValue(ids[i]) != snap.positions.getValue(ids[i - 1]) + 1) {
                ranges.add(first to ids[i - 1])
                first = ids[i]
            }
        }
        ranges.add(first to ids.last())
        if (ranges.size > (0xffffff - 11) / 8) throw UserError("Too many separate ranges. Select a smaller queue.")
        val current = id
        player.call("PLAY", ranges, start, shuffle, repeat)
        // Every successful PLAY replaces the order, even if its event was lost.
        if (current == id) refresh()
    }

    fun jump(data: JSONObject) {
        val current = data.opt("id").asInteger()
        val index = data.opt("index").asInteger()
        if (current != id || !readable || index == null || index !in 0L until count || !catalog.playable)
            throw UserError("Sync the library and reopen the queue.")
        val offset = index / PAGE_SIZE * PAGE_SIZE
        if (offset in pendingChecks && page(offset, verify = true) == null)
            throw UserError("The queue changed. Choose the track again.")
        if (!catalog.playable) throw UserError("Sync the library and reopen the queue.")
        val before = trackEvents
        player.call("PLAY_INDEX", index)
        if (current == id && before == trackEvents) cursor = index
    }

    private fun page(offset: Long, verify: Boolean = false): LongArray? {
        val cached = pages[offset]
        if (cached != null && (!verify || offset !in pendingChecks)) return cached
        val current = id
        val before = trackEvents
        val data = player.call("GET_QUEUE", offset, PAGE_SIZE)
        if (current != id) return null
        cursorNeedsRefresh = false
        if (before == trackEvents) cursor = data.getLong("cursor")
        val total = data.getLong("total")
        if (total != count) {
            replace(total, cursor)
            return null
        }
        val tracks = data.getJSONArray("tracks")
        if (cached != null && (cached.size != tracks.length() || cached.indices.any { cached[it] != tracks.getLong(it) })) {
            replace(total, cursor)
            return null
        }
        pendingChecks.remove(offset)
        if (cached != null) return cached
        val snap = catalog.snapshot ?: throw UserError(DOWNLOAD_QUEUE)
        val ids = LongArray(tracks.length()) {
            tracks.getLong(it).takeIf(snap.positions::containsKey) ?: throw UserError(DOWNLOAD_QUEUE)
        }
        pages[offset] = ids
        return ids
    }

    private fun matches(track: Long): Boolean {
        val row = catalog.lookup(track) ?: throw UserError(DOWNLOAD_QUEUE)
        val tags = row.getJSONObject("audio").getJSONObject("tags")
        val text = buildString {
            append(row.getString("name"))
            for (key in tags.keys()) append(' ').append(tags.getString(key))
        }.uppercase().lowercase()
        return words.all { it in text }
    }

    /** Search a contiguous prefix, yielding to playback after at most one radio read. */
    private fun search(query: List<String>) {
        if (query != words) resetSearch(query)
        var fetched = false
        while (scanned < count) {
            if (scanned !in pages) {
                if (fetched) return
                fetched = true
            }
            val ids = page(scanned) ?: return
            for (track in ids) {
                if (matches.getOrPut(track) { matches(track) }) hits.add(scanned)
                scanned++
            }
        }
    }

    fun view(data: JSONObject): JSONObject {
        if (!readable) throw UserError(DOWNLOAD_QUEUE)
        if (data.has("id") && data.opt("id").asInteger() != id) return JSONObject()
        val query = if (data.has("query")) data.opt("query") as? String
            ?: throw UserError("Invalid queue search.") else ""
        val terms = query.uppercase().lowercase().split(spaces).filter(String::isNotEmpty)
        val offset = when {
            data.has("offset") -> data.opt("offset").asInteger()
            terms.isNotEmpty() -> 0L
            else -> cursor / PAGE_SIZE * PAGE_SIZE
        }
        if (offset == null || offset !in 0L until maxOf(count, 1L) || offset % PAGE_SIZE != 0L)
            throw UserError("Invalid queue page.")
        val current = id
        val searching = terms.isNotEmpty()
        if (searching) {
            search(terms)
            if (current != id) return JSONObject()
        } else if (count > 0 && page(offset, verify = true) == null) return JSONObject()
        val total = if (searching) hits.size.toLong() else count
        val rows = JSONArray()
        for (n in offset until minOf(offset + PAGE_SIZE, total)) {
            val pos = if (searching) hits[n.toInt()] else n
            val track = pages.getValue(pos / PAGE_SIZE * PAGE_SIZE)[(pos % PAGE_SIZE).toInt()]
            val row = catalog.lookup(track) ?: throw UserError(DOWNLOAD_QUEUE)
            rows.put(obj("index" to pos, "item" to row))
        }
        return obj("view" to obj(
            "id" to id, "rows" to rows, "total" to total, "offset" to offset,
            "pageSize" to PAGE_SIZE, "scanned" to if (searching) scanned else count
        ))
    }

    fun describe() = obj(
        "shuffle" to shuffle, "repeat" to repeats[repeat], "count" to count,
        "readable" to readable, "index" to cursor, "id" to id
    )
}
