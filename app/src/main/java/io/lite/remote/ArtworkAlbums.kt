package io.lite.remote

import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

internal data class ArtAlbum(val key: String, val artist: String, val title: String, val year: Int) {
    val searchable get() = artist.isNotBlank() && title.isNotBlank() && artist.length <= 256 && title.length <= 256
}

internal fun artId(value: String): String {
    val digits = "0123456789abcdef"
    val hash = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    return buildString(64) {
        for (byte in hash) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }
}

/** Album identity survives a rebuild. No card paths or filenames are used for online lookup. */
internal class ArtworkAlbums(private val store: ArtworkStore) {
    private val byKey = ConcurrentHashMap<String, ArtAlbum>()
    private val keys = mutableMapOf<String, String>()
    private val spaces = Regex("\\s+")
    private fun normalize(text: String) = Normalizer.normalize(text.trim(), Normalizer.Form.NFC)
        .lowercase().replace(spaces, " ")

    operator fun get(key: String) = byKey[key]

    // The session worker is the sole writer. Keep its original cached track intact.
    private fun decorateTrack(track: JSONObject) {
        val tags = track.optJSONObject("audio")?.optJSONObject("tags") ?: return
        val artist = tags.optString("albumArtist").ifBlank { tags.optString("artist") }.trim()
        val title = tags.optString("album").trim()
        val identity = "library\u0000${normalize(artist)}\u0000" + if (title.isNotEmpty()) normalize(title)
            else "\u0000${track.optString("name")}\u0000${track.optLong("bytes")}"
        val key = keys.getOrPut(identity) { artId(identity) }
        val year = tags.optInt("date", 0)
        if (byKey[key] == null || (year > 0 && byKey[key]?.year == 0)) byKey[key] = ArtAlbum(key, artist, title, year)
        track.put("artKey", key)
        track.put("cover", store.selected(key)?.takeIf { it.startsWith("/art/") })
    }

    fun decorate(result: JSONObject): String? {
        val rows = result.optJSONArray("rows") ?: result.optJSONObject("view")?.optJSONArray("rows")
        if (rows != null) for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            decorateTrack(row.optJSONObject("item") ?: row)
        }
        val track = result.optJSONObject("track") ?: return null
        val copy = JSONObject().merge(track)
        decorateTrack(copy)
        result.put("track", copy)
        return copy.optString("artKey").takeIf { it.isNotEmpty() }
    }
}
