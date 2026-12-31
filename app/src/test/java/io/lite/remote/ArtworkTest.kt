package io.lite.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.net.toUri
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ArtworkTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val events = mutableListOf<JSONObject>()
    private var refreshes = 0

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.MILLISECONDS)
            Thread.sleep(6)
        }
        assertTrue("No matching artwork event: $events", condition())
    }

    private fun snapshot(id: Int = 1): JSONObject {
        val tags = obj("albumArtist" to "West Pier", "artist" to "Guest $id", "album" to "Daybreak", "date" to 2024)
        return obj("mode" to "bluetooth", "track" to obj("id" to id, "name" to "Song $id",
            "audio" to obj("tags" to tags)))
    }

    private class Network : ArtworkNetwork {
        var wifi = true
        val calls = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        var fail = false
        var empty = false
        var missing = false
        var commonsThumbnail = false
        var missingThumbnail = false
        var deezerOnRetry = false
        val timeoutOnce = java.util.concurrent.atomic.AtomicBoolean()
        override fun available(wifiOnly: Boolean) = wifi || !wifiOnly
        var link: SharedCover? = null
        override fun shared(address: String, wifiOnly: Boolean): SharedCover {
            check(available(wifiOnly))
            calls.add(address)
            return link ?: throw IOException("Missing image")
        }
        override fun fetch(address: String, limit: Int, wifiOnly: Boolean): ByteArray {
            check(available(wifiOnly))
            check(ArtworkHttp.allowed(URL(address)))
            calls.add(address)
            when (URL(address).host) {
                "api.deezer.com" -> {
                    if (deezerOnRetry && calls.count { it == address } > 1) {
                        val cdn = "https://cdn-images.dzcdn.net/images/cover/5643d71ab8ec7c937503e799436d70fa/"
                        val album = obj("title" to "Daybreak (Live)", "id" to 123,
                            "artist" to obj("name" to "West Pier"), "release_date" to "2024-06-07",
                            "cover_xl" to cdn + "1000x1000-000000-80-0-0.jpg")
                        return obj("data" to JSONArray().put(album)).toString().toByteArray()
                    }
                    return """{"data":[]}""".toByteArray()
                }
                "musicbrainz.org" -> {
                    gate.await(6, TimeUnit.SECONDS)
                    if (fail) throw IOException("Service unavailable")
                    if (empty) return """{"releases":[]}""".toByteArray()
                    val release = obj("id" to "00000000-0000-0000-0000-000000000001",
                        "title" to "Daybreak", "date" to "2024", "status" to "Official", "score" to 99,
                        "artist-credit" to JSONArray().put(obj("name" to "West Pier")))
                    return obj("releases" to JSONArray().put(release)).toString().toByteArray()
                }
                "commons.wikimedia.org" -> {
                    if (empty) return "{}".toByteArray()
                    val info = obj("mime" to "image/jpeg", "width" to 600, "height" to 600,
                        "url" to "https://upload.wikimedia.org/wikipedia/commons/a/a9/test.jpg",
                        "extmetadata" to obj("LicenseShortName" to obj("value" to "CC0")))
                    if (commonsThumbnail) info.put("thumburl", "https://upload.wikimedia.org/wikipedia/commons/thumb/test.jpg")
                    val file = obj("title" to "File:West Pier Daybreak album cover.jpg", "imageinfo" to JSONArray().put(info))
                    return obj("query" to obj("pages" to JSONArray().put(file))).toString().toByteArray()
                }
            }
            if (missing || missingThumbnail && "/thumb/" in address) throw ArtworkMissing()
            if (timeoutOnce.getAndSet(false)) throw java.net.SocketTimeoutException()
            val side = when {
                "coverartarchive.org" in address -> 900
                "/thumb/" in address -> 300
                else -> 600
            }
            val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            // Distinct pixels after resizing, otherwise the gallery removes duplicates.
            bitmap.eraseColor(if (side == 900) android.graphics.Color.RED else android.graphics.Color.BLUE)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            bitmap.recycle()
            return out.toByteArray()
        }
    }

    private fun controller(network: Network) = Artwork(app, { events.add(it) }, { refreshes++ }, network)

    @Test fun commonsDownloadsOnlyThePreviewUntilSelectionThenSavesTheFullImage() {
        val network = Network().apply { commonsThumbnail = true; gate.countDown() }
        fun images() = network.calls.filter { "upload.wikimedia.org" in it }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            until { !events.last().getBoolean("busy") }
            val items = events.last().getJSONArray("items")
            val item = (0 until items.length()).map(items::getJSONObject).single {
                it.getString("source") == "Wikimedia Commons"
            }
            assertTrue("/thumb/" in images().single())
            assertEquals(600, item.getInt("width"))
            assertEquals(600, item.getInt("height"))
            fun decodedWidth(path: String): Int {
                val data = checkNotNull(art.read(path))
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                return bounds.outWidth
            }
            assertEquals(300, decodedWidth(item.getString("preview")))
            art.command(obj("action" to "choose", "key" to key, "value" to item.getString("id")))
            until { events.last().optString("selected") == item.getString("id") }
            assertEquals(2, images().size)
            assertFalse("/thumb/" in images().last())
            val path = events.single { it.getString("type") == "cover" }.getString("value")
            assertEquals(600, decodedWidth(path))
        }
    }

    @Test fun missingThumbnailFallsBackToTheOriginal() {
        val network = Network().apply { commonsThumbnail = true; missingThumbnail = true; gate.countDown() }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            until { !events.last().getBoolean("busy") }
            assertEquals(2, events.last().getJSONArray("items").length())
            val images = network.calls.filter { "upload.wikimedia.org" in it }
            assertEquals(listOf(true, false), images.map { "/thumb/" in it })
        }
    }

    @Test fun firstMatchWinsAndExplicitChoiceSurvivesReindexAndColdStart() {
        val network = Network()
        val key: String
        controller(network).use { art ->
            key = checkNotNull(art.albums.decorate(snapshot()))
            art.playback(key, true)
            until { refreshes == 1 }
            val first = events.single { it.getString("type") == "cover" }.getString("value")
            assertNotNull(art.read(first))
            assertTrue(network.calls.any { it.startsWith("https://upload.wikimedia.org/") })
            art.command(obj("action" to "gallery", "key" to key))
            network.gate.countDown()
            until { events.last().optJSONArray("items")?.length() == 2 && !events.last().getBoolean("busy") }
            assertEquals(1, refreshes)
            val items = events.last().getJSONArray("items")
            val other = (0..1).map { items.getJSONObject(it) }.single { it.getString("source") == "Cover Art Archive" }
            assertEquals(900, other.getInt("width"))
            art.command(obj("action" to "choose", "key" to key, "value" to other.getString("id")))
            until { events.last().optString("selected") == other.getString("id") && !events.last().getBoolean("saving") }
            assertEquals(2, refreshes)
            assertTrue(art.viewing(key))
            assertNotNull(art.read(first))
            assertEquals(2, events.last().getJSONArray("items").length())
            assertEquals(1, network.calls.count { it.startsWith("https://musicbrainz.org/") })
        }
        val count = network.calls.size
        controller(network).use { art ->
            val copy = snapshot(44)
            val item = snapshot(99).getJSONObject("track")
            copy.put("view", obj("rows" to JSONArray().put(obj("item" to item))))
            assertEquals(key, art.albums.decorate(copy))
            val track = copy.getJSONObject("track")
            assertEquals(track.getString("cover"), item.getString("cover"))
            assertNotNull(art.read(track.getString("cover")))
            art.playback(key, true)
            assertEquals(count, network.calls.size)
            art.command(obj("action" to "settings", "enabled" to false, "wifi" to true))
            art.command(obj("action" to "gallery", "key" to key))
            assertEquals(1, events.last().getJSONArray("items").length())
            val saved = events.last().getString("selected")
            art.command(obj("action" to "choose", "key" to key, "value" to "vinyl"))
            until { refreshes == 3 }
            assertEquals("vinyl", events.last().getString("selected"))
            val vinyl = snapshot()
            art.albums.decorate(vinyl)
            assertFalse(vinyl.getJSONObject("track").has("cover"))
            art.command(obj("action" to "choose", "key" to key, "value" to "auto"))
            until { refreshes == 4 }
            val automatic = snapshot()
            art.albums.decorate(automatic)
            assertFalse(automatic.getJSONObject("track").has("cover"))
            assertEquals("auto", events.last().getString("selected"))
            art.command(obj("action" to "choose", "key" to key, "value" to saved))
            until { refreshes == 5 }
            assertEquals(saved, events.last().getString("selected"))
            assertFalse(events.last().getBoolean("saving"))
            assertTrue(art.viewing(key))
            art.command(obj("action" to "dismiss", "key" to key))
            assertFalse(art.viewing(key))
            assertEquals(count, network.calls.size)
        }
    }

    @Test fun respectsWifiAndManualChoiceWithOneUnavailableSource() {
        val network = Network().apply { wifi = false; fail = true; gate.countDown() }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.playback(key, true)
            art.command(obj("action" to "gallery", "key" to key))
            assertTrue(events.last().getString("message").contains("Wi-Fi"))
            art.command(obj("action" to "dismiss", "key" to key))
            assertTrue(network.calls.isEmpty())
            art.command(obj("action" to "settings", "enabled" to true, "wifi" to false))
            until { refreshes == 1 }
            art.command(obj("action" to "gallery", "key" to key))
            until { events.last().optJSONArray("items")?.length() == 1 && !events.last().getBoolean("busy") }
            assertEquals("Wikimedia Commons", events.last().getJSONArray("items").getJSONObject(0).getString("source"))
        }
    }

    @Test fun emptyDeezerResponseRecoversEvenWhenAnotherCatalogueIsDown() {
        val network = Network().apply { empty = true; fail = true; deezerOnRetry = true; gate.countDown() }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            until { !events.last().getBoolean("busy") }
            val items = events.last().getJSONArray("items")
            assertEquals(1, items.length())
            assertEquals("Deezer", items.getJSONObject(0).getString("source"))
            assertEquals(2, network.calls.count { it.startsWith("https://api.deezer.com/") })
            assertEquals("", events.last().getString("message"))
        }
    }

    @Test fun emptyResponseGetsOneAutomaticRetryAndUserCanRepeatWithoutEditing() {
        val network = Network().apply { empty = true; gate.countDown() }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            until { !events.last().getBoolean("busy") }
            assertEquals(2, network.calls.count { it.startsWith("https://api.deezer.com/") })
            assertTrue(events.last().getString("message").contains("No covers found"))
            network.empty = false
            art.command(obj("action" to "retry", "key" to key))
            until { !events.last().getBoolean("busy") }
            assertEquals(2, events.last().getJSONArray("items").length())
            assertEquals("", events.last().getString("message"))
        }
    }

    @Test fun imageFailureIsDistinctFromMissingTagsAndRetryRefetchesMatches() {
        val network = Network().apply { missing = true; gate.countDown() }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            until { !events.last().getBoolean("busy") }
            assertTrue(events.last().getString("message").contains("could not load"))
            assertEquals(1, network.calls.count { it.startsWith("https://upload.wikimedia.org/") })
            network.missing = false
            network.timeoutOnce.set(true)
            art.command(obj("action" to "retry", "key" to key))
            until { !events.last().getBoolean("busy") }
            assertEquals(2, events.last().getJSONArray("items").length())
            assertEquals(2, network.calls.count { it.startsWith("https://musicbrainz.org/") })
            assertEquals(5, network.calls.count { it.contains("upload.wikimedia.org/") || it.contains("coverartarchive.org/") })
        }
    }

    private fun share(art: Artwork, bytes: ByteArray, expectedSuccess: Boolean = true): CoverSharing.Target? {
        val uri = "content://test.browser/album.jpg".toUri()
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
        var result: Boolean? = null
        var target: CoverSharing.Target? = null
        art.receiveShare(uri) { status, album -> result = status == Artwork.ShareResult.SAVED; target = album }
        until { result != null }
        assertEquals(expectedSuccess, result)
        return target
    }

    private fun coverBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    // Keep the content provider blocked until navigation and any later choice
    // are complete. Wait for the actual import job before testing a stale write.
    private fun importWhileReading(art: Artwork, key: String, duringRead: () -> Unit) {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val uri = "content://test.photos/slow.jpg".toUri()
        val stream = object : ByteArrayInputStream(coverBytes()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                check(release.await(20, TimeUnit.SECONDS))
                return super.read(bytes, offset, length)
            }
        }
        shadowOf(app.contentResolver).registerInputStream(uri, stream)
        art.command(obj("action" to "gallery", "key" to key))
        val job = checkNotNull(art.importPhoto(key, uri))
        try {
            until { reading.count == 0L }
            art.command(obj("action" to "dismiss", "key" to key))
            duringRead()
        } finally {
            release.countDown()
        }
        until { job.isCompleted }
        assertFalse(job.isCancelled)
    }

    @Test fun delayedPhotoSurvivesDismissAndAChoiceForAnotherAlbum() {
        val network = Network().apply { wifi = false }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            val other = snapshot().apply {
                getJSONObject("track").getJSONObject("audio").getJSONObject("tags").put("album", "Another")
            }
            val second = checkNotNull(art.albums.decorate(other))
            importWhileReading(art, key) {
                art.playback(second, true)
                art.command(obj("action" to "gallery", "key" to second))
                art.command(obj("action" to "choose", "key" to second, "value" to "vinyl"))
                until { events.last().optString("selected") == "vinyl" }
            }
            val cover = events.last()
            assertEquals("cover", cover.getString("type"))
            assertEquals(key, cover.getString("key"))
            assertNotNull(art.read(cover.getString("value")))
            assertTrue(art.viewing(second))
            assertEquals(1, refreshes)
        }
        controller(network).use { art ->
            val track = snapshot()
            val key = art.albums.decorate(track)
            val path = track.getJSONObject("track").getString("cover")
            assertTrue(path.startsWith("/art/$key-"))
            assertNotNull(art.read(path))
            art.command(obj("action" to "gallery", "key" to key))
            assertEquals("local", events.last().getString("selected"))
        }
    }

    @Test fun newerChoiceForSameAlbumWinsOverDelayedPhotoAfterReopening() {
        controller(Network().apply { wifi = false }).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            importWhileReading(art, key) {
                art.command(obj("action" to "gallery", "key" to key))
                art.command(obj("action" to "choose", "key" to key, "value" to "vinyl"))
                until { events.last().optString("selected") == "vinyl" }
            }
            assertEquals("vinyl", events.single { it.getString("type") == "cover" }.getString("value"))
            val track = snapshot()
            art.albums.decorate(track)
            assertFalse(track.getJSONObject("track").has("cover"))
            assertEquals("vinyl", events.last().getString("selected"))
            assertFalse(events.last().getBoolean("saving"))
            assertEquals("", events.last().getString("error"))
        }
    }

    @Test fun browserLinkUsesOriginalAlbumAndPageRequiresConfirmationEvenAfterColdStart() {
        val network = Network()
        val album = ArtAlbum("a".repeat(64), "Group", "Album", 2024)
        val sharing = CoverSharing(app)
        val url = "https://example.com/cover?id=123".toUri()
        controller(network).use { art ->
            var result: Artwork.ShareResult? = null
            fun receive(host: String?) {
                sharing.remember(album)
                result = null
                events.clear()
                network.link = SharedCover(coverBytes(), host)
                art.receiveShare(url) { status, target ->
                    assertEquals(album.key, target?.key)
                    result = status
                }
            }
            network.wifi = false
            receive(null)
            until { result != null }
            assertEquals(Artwork.ShareResult.WIFI, result)
            assertTrue(network.calls.isEmpty())
            network.wifi = true
            receive(null)
            until { result != null }
            assertEquals(Artwork.ShareResult.SAVED, result)
            val original = events.single().getString("value")
            assertTrue(original.startsWith("/art/${album.key}-"))
            assertNotNull(art.read(original))
            for (accept in listOf(false, true)) {
                receive("example.com")
                until { events.any { it.optString("type") == "sharePreview" } }
                val preview = events.last()
                assertEquals("Album", preview.getString("album"))
                assertEquals("example.com", preview.getString("host"))
                val path = preview.getString("path")
                assertNotNull(art.read(path))
                art.command(obj("action" to "settings"))
                assertEquals(path, events.last().getString("path"))
                art.command(obj("action" to "confirmShare", "path" to "wrong", "accept" to true))
                assertNull(result)
                assertNotNull(art.read(original))
                art.command(obj("action" to "confirmShare", "path" to path, "accept" to accept))
                until { result != null }
                assertNull(art.read(path))
                if (!accept) {
                    assertEquals(Artwork.ShareResult.CANCELLED, result)
                    assertTrue(events.none { it.optString("type") == "cover" })
                    assertNotNull(art.read(original))
                } else {
                    assertEquals(Artwork.ShareResult.SAVED, result)
                    assertEquals(album.key, events.last().getString("key"))
                    assertNotEquals(original, events.last().getString("value"))
                    assertNull(sharing.target())
                }
            }
        }
    }

    @Test fun browserStandalonePagePreservesEarlierShareUntilAccepted() {
        val network = Network()
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            assertNull(share(art, coverBytes()))
            network.wifi = false
            art.command(obj("action" to "gallery", "key" to key))
            fun path() = events.last { it.getString("type") == "gallery" }
                .getJSONArray("items").getJSONObject(0).getString("preview")
            val first = path()
            val uri = "https://example.com/album".toUri()
            var result: Artwork.ShareResult? = null
            art.command(obj("action" to "settings", "enabled" to false, "wifi" to false))
            art.receiveShare(uri) { status, _ -> result = status }
            until { result != null }
            assertEquals(Artwork.ShareResult.DISABLED, result)
            assertTrue(network.calls.isEmpty())
            art.command(obj("action" to "settings", "enabled" to true, "wifi" to false))
            network.link = SharedCover(coverBytes(), "example.com")
            for (accept in listOf(false, true)) {
                result = null
                art.receiveShare(uri) { status, _ -> result = status }
                until { events.last().getString("type") == "sharePreview" }
                val preview = events.last()
                assertTrue(preview.isNull("album"))
                val next = preview.getString("path")
                art.command(obj("action" to "confirmShare", "path" to next, "accept" to accept))
                until { result != null }
                assertEquals(if (accept) next else first, path())
                assertNotNull(art.read(path()))
                assertNull(art.read(if (accept) first else next))
                assertTrue(events.none { it.getString("type") == "cover" })
            }
        }
    }

    @Test fun browserShareFollowsTheAlbumInsteadOfPlaybackAndKeepsGalleryOpen() {
        val network = Network().apply { wifi = false }
        controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            val search = obj("key" to key, "artist" to "Ария & A+B", "album" to "Тени #2",
                "provider" to "google")
            art.openSearch(search) { url ->
                assertEquals("www.google.com", url.host)
                assertEquals("2", url.getQueryParameter("udm"))
                assertEquals("Ария & A+B Тени #2 2024 album cover", url.getQueryParameter("q"))
                true
            }
            val another = snapshot().apply {
                getJSONObject("track").getJSONObject("audio").getJSONObject("tags").put("album", "Another")
            }
            art.playback(art.albums.decorate(another), true)
            assertEquals(key, share(art, coverBytes())?.key)
            assertEquals("shared", events.last().getString("selected"))
            assertEquals(0, refreshes)
            assertTrue(art.viewing(key))
            val changed = snapshot()
            art.albums.decorate(changed)
            val path = changed.getJSONObject("track").getString("cover")
            assertTrue(path.startsWith("/art/$key-"))
            assertNotNull(art.read(path))
            art.albums.decorate(another)
            assertFalse(another.getJSONObject("track").has("cover"))
            ShadowBitmapFactory.setAllowInvalidImageData(false)
            try { share(art, byteArrayOf(1,2,3), false) }
            finally { ShadowBitmapFactory.setAllowInvalidImageData(true) }
            assertNotNull(art.read(path))
            art.command(obj("action" to "dismiss", "key" to key))
            assertNull(CoverSharing(app).target())
            art.command(obj("action" to "gallery", "key" to key))
            assertEquals("shared", events.last().getString("selected"))
            assertEquals(path, events.last().getJSONArray("items").getJSONObject(0).getString("preview"))
            assertTrue(network.calls.isEmpty())
        }
    }

    @Test fun browserTargetSurvivesProcessRestartAndStandaloneShareWaitsForSelection() {
        val network = Network().apply { wifi = false }
        val key = controller(network).use { art ->
            val key = checkNotNull(art.albums.decorate(snapshot()))
            art.command(obj("action" to "gallery", "key" to key))
            art.openSearch(obj("key" to key, "provider" to "yandex", "artist" to "Artist", "album" to "Album")) {
                assertEquals("yandex.ru", it.host)
                assertEquals("/images/search", it.path)
                assertEquals("Artist Album 2024 album cover", it.getQueryParameter("text"))
                true
            }
            key
        }
        controller(network).use { art ->
            assertEquals(key, share(art, coverBytes())?.key)
            val first = snapshot()
            art.albums.decorate(first)
            val saved = first.getJSONObject("track").getString("cover")
            assertTrue(saved.startsWith("/art/$key-"))
            art.playback(key, true)
            assertNull(share(art, coverBytes()))
            assertEquals(0, refreshes)
            art.command(obj("action" to "gallery", "key" to key))
            val item = events.last().getJSONArray("items").getJSONObject(0)
            assertEquals("shared", item.getString("id"))
            assertNotNull(art.read(item.getString("preview")))
            art.command(obj("action" to "choose", "key" to key, "value" to "shared"))
            until { refreshes == 1 }
            assertEquals("shared", events.last().getString("selected"))
            val last = snapshot()
            art.albums.decorate(last)
            assertNotEquals(saved, last.getJSONObject("track").getString("cover"))
            assertTrue(network.calls.isEmpty())
        }
    }

    @Test fun localImagesAndRedirectsStayWithinBounds() {
        assertTrue(ArtworkHttp.allowed(URL("https://api.deezer.com/search/album?q=Aria")))
        assertTrue(ArtworkHttp.allowed(URL("https://api.deezer.com/album/110659962")))
        assertFalse(ArtworkHttp.allowed(URL("https://api.deezer.com/track/1")))
        assertFalse(ArtworkHttp.allowed(URL("https://cdn-images.dzcdn.net/another/path")))
        assertFalse(ArtworkHttp.allowed(URL("https://cdn-images.dzcdn.net.evil.com/images/cover/abc/1000.jpg")))
        assertTrue(ArtworkHttp.allowed(URL("https://dn711103.ca.archive.org/0/items/mbid-123/cover.jpg")))
        for (url in listOf("http://musicbrainz.org/ws/2/release", "https://archive.org/download/unrelated",
            "https://upload.wikimedia.org.fake/wikipedia/commons/file.jpg", "https://musicbrainz.org@evil.com/ws/2/"))
            assertFalse(url, ArtworkHttp.allowed(URL(url)))
        assertEquals(5, ByteArray(5).inputStream().readArtwork(5).size)
        assertThrows(IOException::class.java) { ByteArray(6).inputStream().readArtwork(5) }
    }
}
