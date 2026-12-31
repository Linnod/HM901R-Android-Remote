package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class CoverHit(
    val source: String,
    val url: String,
    val preview: String,
    val page: String,
    val detail: String,
    val automatic: Boolean,
    val width: Int = 0,
    val height: Int = 0
)

internal class CoverSources(private val get: (String) -> ByteArray) {
    private companion object {
        val mbid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val separators = Regex("[^\\p{L}\\p{M}\\p{N}]+")
        val spaces = Regex("\\s+")
        val date = Regex("\\b(?:18|19|20)[0-9]{2}\\b")
        val artwork = Regex("\\b(cover|albumcover|artwork|album art|обложка|portada|pochette|copertina)\\b")
        val unrelated = Regex("\\b(back|rear|poster|photo|photograph|concert|tour|logo|fanart|fan art|flyer|tribute|афиша|фото)\\b")
        val clearFront = setOf("album cover", "front cover", "album front cover", "album artwork", "обложка альбома")
        val cc = Regex("CC BY(?:-SA)? [1-4]\\.\\d(?: [A-Z]{2})?", RegexOption.IGNORE_CASE)
        val tags = Regex("<[^>]+>")

        // All workers, including new instances after a failed request, share the same gate.
        // Serialize the actual sends so a delayed thread cannot spend a stale reservation.
        private val musicGate = RequestGate(1050)
        private val deezerGate = RequestGate(250)
        private val disc = Regex("""(?i)[\s._–—-]*[\[(]?\s*(?:disc|disk|cd|диск)[\s.#_-]*\d{1,2}(?:\s*(?:of|/|из)\s*\d{1,2})?\s*[\])]?$""")
        private val edition = Regex("""(?i)(?:\s*[\[(]\s*(?:live|концерт|deluxe(?: edition)?|(?:\d{4} )?remaster(?:ed)?(?: \d{4})?|expanded edition|special edition)\s*[\])]|\s+[-–—]\s+live)$""")
        private val coverCdn = Regex("""https://[a-z0-9-]+\.dzcdn\.net/images/cover/[a-f0-9]{32}/[0-9x-]+\.jpg""")
    }

    private class RequestGate(intervalMs: Long) {
        private val interval = TimeUnit.MILLISECONDS.toNanos(intervalMs)
        private var lastSend: Long? = null

        @Synchronized
        fun request(get: (String) -> ByteArray, url: String): ByteArray {
            lastSend?.let { previous ->
                while (true) {
                    val remaining = interval - (System.nanoTime() - previous)
                    if (remaining <= 0L) break
                    TimeUnit.NANOSECONDS.sleep(remaining)
                }
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            lastSend = System.nanoTime()
            return get(url)
        }
    }

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")
    private fun words(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(separators, " ").trim()
    private fun quote(text: String) = "\"" + text.trim().replace(spaces, " ")
        .replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun JSONObject.text(key: String) = (opt(key) as? String).orEmpty().trim()
    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun titleOnly(name: String): String {
        var title = name.trim()
        repeat(3) {
            val next = title.replace(disc, "").replace(edition, "").trim()
            if (next.isBlank() || next == title) return title
            title = next
        }
        return title
    }

    private fun exactTitle(found: String, album: String) =
        words(found) == words(album.replace(disc, ""))

    fun music(artist: String, album: String, year: Int): List<CoverHit> {
        val by = words(artist)
        val title = words(titleOnly(album))
        if (by.isEmpty() || title.isEmpty()) return emptyList()
        val name = quote(artist)
        val query = "release:" + quote(titleOnly(album)) + " AND (artist:$name OR artistname:$name)"
        // Rank dates locally so an original release and later reissues can both supply art.
        val endpoint = "https://musicbrainz.org/ws/2/release/?fmt=json&limit=40&query=" + encode(query)
        val response = JSONObject(musicGate.request(get, endpoint).decodeToString())
        val releases = response.optJSONArray("releases") ?: throw IOException("MusicBrainz search failed")
        return releases.objects().mapNotNull { release ->
            val id = release.text("id").lowercase(Locale.ROOT)
            if (!mbid.matches(id)) return@mapNotNull null
            val art = release.optJSONObject("cover-art-archive")
            if (art?.optInt("count", -1) == 0 || art?.optBoolean("front", true) == false) return@mapNotNull null
            val exactTitle = exactTitle(release.text("title"), album)
            val sameTitle = words(titleOnly(release.text("title"))) == title
            val group = release.optJSONObject("release-group")
            if (!sameTitle && words(group?.text("title").orEmpty()) != title) return@mapNotNull null
            val credits = release.optJSONArray("artist-credit").objects()
            val credited = credits.joinToString(" ") { credit ->
                val artistName = credit.text("name").ifBlank { credit.optJSONObject("artist")?.text("name").orEmpty() }
                artistName + " " + credit.text("joinphrase")
            }
            val exactArtist = words(credited) == by
            if (!exactArtist && credits.none { credit ->
                val person = credit.optJSONObject("artist")
                words(credit.text("name")) == by || words(person?.text("name").orEmpty()) == by ||
                    person?.optJSONArray("aliases").objects().any { words(it.text("name")) == by }
            }) return@mapNotNull null

            val issued = release.text("date")
            val sameYear = year > 0 && issued.take(4).toIntOrNull() == year
            val official = release.text("status") == "Official"
            val confidence = release.optInt("score", 0).coerceIn(0, 100)
            val automatic = (exactTitle || sameTitle && sameYear) && exactArtist &&
                official && confidence >= 85 && (year == 0 || sameYear)
            var rank = confidence
            if (automatic) rank += 1000
            if (exactTitle && exactArtist) rank += 500
            if (sameYear) rank += 200
            if (art?.optBoolean("front") == true) rank += 120
            if (official) rank += 50
            val detail = listOf(issued, release.text("country"),
                release.optJSONArray("media")?.optJSONObject(0)?.text("format"),
                release.optJSONArray("label-info")?.optJSONObject(0)?.text("catalog-number"),
                release.text("disambiguation")).filterNot { it.isNullOrBlank() }.joinToString(" · ")
            val front = "https://coverartarchive.org/release/$id/front-"
            rank to CoverHit("Cover Art Archive", front + "1200", front + "250",
                "https://musicbrainz.org/release/$id/cover-art", detail.ifEmpty { release.text("title") }, automatic)
        }.sortedByDescending { it.first }.map { it.second }.distinctBy { it.url }.take(5)
    }

    fun deezer(artist: String, album: String, year: Int): List<CoverHit> {
        val by = words(artist)
        val title = titleOnly(album)
        val normalized = words(title)
        if (by.isEmpty() || normalized.isEmpty()) return emptyList()
        fun request(route: String): JSONObject {
            val body = deezerGate.request(get, "https://api.deezer.com/" + route)
            val result = JSONObject(body.decodeToString())
            val error = result.optJSONObject("error")
            if (error?.optInt("code") == 4) throw ArtworkBusy(2)
            if (error != null) throw IOException("Deezer unavailable")
            return result
        }
        val data = request("search/album?limit=15&q=" + encode(artist.trim() + " " + title))
            .optJSONArray("data") ?: throw IOException("Deezer search failed")
        val albums = data.objects().filter {
            words(it.optJSONObject("artist")?.text("name").orEmpty()) == by &&
                words(titleOnly(it.text("title"))) == normalized && it.optLong("id") > 0 &&
                coverCdn.matches(it.text("cover_xl"))
        }.distinctBy { it.text("cover_xl") }.sortedByDescending {
            exactTitle(it.text("title"), album)
        }.take(3)
        return albums.mapIndexed { index, item ->
            val id = item.getLong("id")
            // Search often omits dates. Verify the leading match before auto-selecting
            // a live edition or substituting a reissue. Other choices stay available.
            var date = item.text("release_date")
            if (index == 0 && year > 0 && date.isEmpty()) {
                try {
                    val details = request("album/$id")
                    if (details.optLong("id") == id) date = details.text("release_date")
                } catch (_: IOException) { /* Still offer the search hit for manual selection. */ }
            }
            val exact = exactTitle(item.text("title"), album)
            val auto = if (year > 0) date.take(4).toIntOrNull() == year else exact
            val image = item.text("cover_xl")
            val info = listOf(date, item.text("title")).filter { it.isNotBlank() }.joinToString(" · ")
            CoverHit("Deezer", image, image, "https://www.deezer.com/album/$id", info, auto)
        }
    }

    // CommonsMetadata wraps author names in links. Only pass plain text to the UI.
    private fun JSONObject.credit(key: String) = optJSONObject(key)?.text("value").orEmpty()
        .replace(tags, " ").replace("&nbsp;", " ").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&amp;", "&").replace(spaces, " ").trim()

    fun commons(artist: String, album: String, year: Int): List<CoverHit> {
        val by = words(artist)
        val title = words(titleOnly(album))
        if (by.isEmpty() || title.isEmpty()) return emptyList()
        val search = encode(quote(artist) + " " + quote(titleOnly(album)))
        val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&formatversion=2" +
            "&generator=search&gsrnamespace=6&gsrlimit=25&gsrsearch=$search&prop=imageinfo" +
            "&iiprop=url%7Csize%7Cmime%7Cextmetadata&iiurlwidth=$PREVIEW_EDGE&iiextmetadatalanguage=en" +
            "&iiextmetadatafilter=Artist%7CAttribution%7CLicenseShortName"
        val response = JSONObject(get(url).decodeToString())
        if (response.optJSONObject("error")?.text("code")?.contains("busy") == true) throw ArtworkBusy(2)
        if (response.has("error")) throw IOException("Wikimedia Commons search failed")
        val pages = response.optJSONObject("query")?.optJSONArray("pages")
        return pages.objects().mapNotNull { file ->
            val filename = file.text("title").removePrefix("File:")
            var rest = " " + words(filename.substringBeforeLast('.')) + " "
            // Match whole phrases, consuming each once. "Back" in an album name is legitimate.
            for (term in listOf(by, title).sortedByDescending { it.length }) {
                if (!rest.contains(" $term ")) return@mapNotNull null
                rest = rest.replaceFirst(" $term ", " ")
            }
            if (!artwork.containsMatchIn(rest) || unrelated.containsMatchIn(rest)) return@mapNotNull null
            val years = date.findAll(rest).map { it.value.toInt() }.toList()
            val caption = rest.replace(date, " ").replace(spaces, " ").trim()
            val image = file.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@mapNotNull null
            if (image.text("mime") !in setOf("image/jpeg", "image/png", "image/webp")) return@mapNotNull null
            val width = image.optInt("width")
            val height = image.optInt("height")
            val ratio = width.toDouble() / height
            if (minOf(width, height) < 100 || ratio !in 0.75..1.35) return@mapNotNull null
            if (image.optLong("size") > ART_LIMIT || width.toLong() * height > 64_000_000L) return@mapNotNull null
            val original = image.text("url")
            val preview = image.text("thumburl").ifEmpty { original }
            if (!original.startsWith("https://upload.wikimedia.org/") ||
                !preview.startsWith("https://upload.wikimedia.org/")) return@mapNotNull null
            val meta = image.optJSONObject("extmetadata") ?: return@mapNotNull null
            val license = meta.credit("LicenseShortName")
            val author = meta.credit("Attribution").ifBlank { meta.credit("Artist") }
            if (license !in setOf("CC0", "CC0 1.0", "Public domain") &&
                (!cc.matches(license) || author.isEmpty())) return@mapNotNull null
            val automatic = caption in clearFront && minOf(width, height) >= 200 && ratio in 0.9..1.1 &&
                years.all { it == year } && by != title
            val page = "https://commons.wikimedia.org/wiki/File:" + encode(filename.replace(' ', '_'))
            val detail = listOf(author, license).filter { it.isNotBlank() }.joinToString(" · ")
            CoverHit("Wikimedia Commons", original, preview, page, detail, automatic, width, height)
        }.sortedByDescending { it.automatic }.distinctBy { it.url }.take(4)
    }
}
