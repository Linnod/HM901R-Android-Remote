package io.lite.remote

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CoverSourcesTest {
    private fun id(number: Int) = "12345678-4321-4123-a123-" + number.toString().padStart(12, '0')

    private fun release(number: Int, date: Int, artist: String = "Группа & Друзья", album: String = "Day \"Zero\"") =
        JSONObject().put("id", id(number)).put("date", "$date-07-14")
            .put("status", "Official").put("country", "CA").put("score", "97").put("title", album)
            .put("artist-credit", JSONArray().put(JSONObject().put("artist", JSONObject().put("name", artist))))
            .put("media", JSONArray().put(JSONObject().put("format", "CD")))

    @Test fun musicRanksEditionsAndOnlyOffersConfirmedMatchesForAutomaticUse() {
        val candidates = JSONArray()
            .put(release(1, 2008, artist = "Группа & Друзья Orchestra"))
            .put(release(2, 2008, album = "Day Zero Live"))
            .put(release(3, 2008).put("cover-art-archive", JSONObject().put("front", false)))
            .put(release(4, 2008).put("id", "../../other"))
            .put(release(5, 1997))
            .put(release(6, 2008).put("score", 74))
            .put(release(7, 2008))
            .put(release(8, 2008).put("cover-art-archive", JSONObject().put("front", true)))
            .put(release(8, 2008))
            .put(release(9, 2008).put("status", "Bootleg"))
            .put(release(10, 1982))
        val sources = CoverSources { url ->
            assertTrue(url.startsWith("https://musicbrainz.org/ws/2/release/?"))
            val query = URLDecoder.decode(url.substringAfter("&query="), "UTF-8")
            assertTrue(query.contains("artist:\"Группа & Друзья\""))
            assertTrue(query.contains("release:\"Day \\\"Zero\\\"\""))
            JSONObject().put("releases", candidates).toString().encodeToByteArray()
        }
        val hits = sources.music("Группа & Друзья", "Day \"Zero\"", 2008)
        assertEquals(5, hits.size)
        assertEquals(setOf(5, 6, 7, 8, 9).map { "https://musicbrainz.org/release/" + id(it) + "/cover-art" }.toSet(),
            hits.map { it.page }.toSet())
        assertEquals(listOf(8, 7).map { "https://coverartarchive.org/release/" + id(it) + "/front-1200" },
            hits.filter { it.automatic }.map { it.url })
        assertEquals("https://coverartarchive.org/release/" + id(8) + "/front-250", hits.first().preview)
        assertEquals("2008-07-14 · CA · CD", hits.first().detail)
    }

    @Test fun musicRateLimitIsSharedAcrossWorkersAndAppliesAfterFailure() {
        val start = mutableListOf<Long>()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val calls = (1..2).map {
                pool.submit {
                    val worker = CoverSources {
                        synchronized(start) { start.add(System.nanoTime()) }
                        throw IOException("offline")
                    }
                    assertThrows(IOException::class.java) { worker.music("Example", "Test", 0) }
                }
            }
            calls.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(2, start.size)
            assertTrue(start[1] - start[0] >= TimeUnit.SECONDS.toNanos(1))
        } finally {
            pool.shutdownNow()
        }
    }

    private fun file(name: String, key: String, author: String = "<a>Eva &amp; Ben</a>",
                     license: String = "CC BY-SA 4.0", size: Int = 500): JSONObject {
        val metadata = JSONObject().put("Artist", JSONObject().put("value", author))
            .put("LicenseShortName", JSONObject().put("value", license))
        val base = "https://upload.wikimedia.org/wikipedia/commons/"
        val info = JSONObject().put("mime", "image/jpeg").put("width", size).put("height", 500)
            .put("url", base + key + ".jpg").put("thumburl", base + "thumb/" + key + ".jpg")
            .put("extmetadata", metadata)
        return JSONObject().put("title", "File:$name.jpg").put("imageinfo", JSONArray().put(info))
    }

    private fun commons(pages: JSONArray): List<CoverHit> {
        val source = CoverSources { url ->
            assertTrue(url.startsWith("https://commons.wikimedia.org/w/api.php?"))
            assertTrue(url.contains("gsrnamespace=6"))
            assertTrue(URLDecoder.decode(url, "UTF-8").contains("gsrsearch=\"Moon Tide\" \"Back Home\""))
            JSONObject().put("query", JSONObject().put("pages", pages)).toString().encodeToByteArray()
        }
        return source.commons("Moon Tide", "Back Home", 2004)
    }

    @Test fun commonsRequiresAttributionAndRejectsUnrelatedFiles() {
        val title = "Moon Tide - Back Home"
        val good = "$title (2004) album cover"
        val offsite = file(good, "x").apply {
            getJSONArray("imageinfo").getJSONObject(0).put("thumburl", "https://upload.wikimedia.org.example.org/a")
        }
        val pages = JSONArray().put(offsite)
            .put(file("Back Home album cover", "no-band"))
            .put(file("Moon Tide - Back Homes cover", "other"))
            .put(file("$title tour photo", "photo"))
            .put(file("$title back cover", "back"))
            .put(file("$title cover poster", "poster"))
            .put(file(good, "cropped", size = 1000))
            .put(file(good, "unknown", author = ""))
            .put(file(good, "restricted", license = "CC BY-NC 4.0"))
            .put(file("$title 2007 album cover", "reissue"))
            .put(file(good, "front")).put(file(good, "front"))
        val hits = commons(pages)
        assertEquals(2, hits.size)
        val best = hits.first()
        assertTrue(best.automatic)
        assertFalse(hits.last().automatic)
        assertEquals("Eva & Ben · CC BY-SA 4.0", best.detail)
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/front.jpg", best.url)
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/thumb/front.jpg", best.preview)
        assertEquals("https://commons.wikimedia.org/wiki/File:Moon_Tide_-_Back_Home_%282004%29_album_cover.jpg", best.page)
    }

    @Test fun commonsLimitsChoicesAndLeavesAmbiguousCoversForManualSelection() {
        val pages = JSONArray()
        repeat(7) { pages.put(file("Moon Tide - Back Home cover $it", it.toString(), "", "Public domain")) }
        val hits = commons(pages)
        assertEquals(4, hits.size)
        assertTrue(hits.none { it.automatic })
        assertTrue(hits.all { it.detail == "Public domain" })
    }

    @Test fun deezerMatchesLiveAndDiscSuffixesButNotDifferentAlbumsOrArtists() {
        val title = "Гость из Царства Теней"
        val image = "https://cdn-images.dzcdn.net/images/cover/5643d71ab8ec7c937503e799436d70fa/1000x1000-000000-80-0-0.jpg"
        fun album(name: String, artist: String = "Ария", cover: String = image) =
            JSONObject().put("id", 110659962).put("title", name).put("cover_xl", cover)
                .put("artist", JSONObject().put("name", artist))
        val data = JSONArray().put(album("$title. Наследие (Live)")).put(album(title, "Другой"))
            .put(album(title, cover = "https://example.org/cover.jpg"))
            .put(album("Гость из царства теней (Live)"))
        val source = CoverSources { address ->
            if (address.contains("search/album")) {
                assertEquals("Ария $title", URLDecoder.decode(address.substringAfter("&q="), "UTF-8"))
                JSONObject().put("data", data).toString().toByteArray()
            } else {
                assertEquals("https://api.deezer.com/album/110659962", address)
                """{"id":110659962,"release_date":"2019-09-27"}""".toByteArray()
            }
        }
        val hit = source.deezer("Ария", "$title (Live) [CD 1]", 2019).single()
        assertTrue(hit.automatic)
        assertEquals(image, hit.url)
        assertEquals("https://www.deezer.com/album/110659962", hit.page)
        assertTrue(source.deezer("Ария", "$title — CD2", 2019).single().automatic)
        assertFalse(source.deezer("Ария", title, 2024).single().automatic)
        assertFalse(source.deezer("Ария", title, 0).single().automatic)
    }

    @Test fun emptyTagsDoNotStartSearches() {
        val source = CoverSources { error("Unexpected request") }
        assertTrue(source.music(" ", "First", 0).isEmpty())
        assertTrue(source.commons("Band", "", 0).isEmpty())
        assertTrue(source.deezer("Band", " ", 0).isEmpty())
    }
}
