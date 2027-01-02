package io.lite.remote

import android.app.NotificationManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.media.MediaMetadata
import android.net.Uri
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.robolectric.RuntimeEnvironment
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServiceTest {
    internal class TestService : RemoteService() {
        var opens = 0
        override fun openRadio(): PlayerLink {
            opens++
            return Simulator()
        }
    }

    private fun until(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Service did not finish in time", condition())
    }

    @Test fun bindingAndForegroundNotificationSurviveBackgroundAndManualDisconnect() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        val notes = host.getSystemService(NotificationManager::class.java)
        val replies = mutableListOf<JSONObject>()
        try {
            val binder = host.onBind(Intent())
            assertSame(host, binder.instance)
            host.deliver = { _, data -> replies.add(JSONObject(data)) }
            host.request("first", obj("action" to "connect", "mode" to "bluetooth"))
            until { replies.isNotEmpty() }
            assertEquals("bluetooth", replies.last().getString("mode"))
            val epoch = host.volumeEpoch!!
            host.volume(1, epoch, null)
            until { replies.size == 2 }
            assertEquals(16, replies.last().getJSONObject("state").getInt("volume"))
            host.deliver = null
            host.onUnbind(Intent())
            assertFalse(shadowOf(host).isStoppedBySelf)
            val note = notes.activeNotifications.single().notification
            val stop = shadowOf(note.actions.single().actionIntent).savedIntent
            assertEquals(RemoteService.DISCONNECT, stop.action)
            host.deliver = { _, data -> replies.add(JSONObject(data)) }
            host.onStartCommand(stop, 0, 2)
            until { replies.size == 3 }
            assertTrue(replies.last().getBoolean("manualDisconnect"))
            assertNull(host.volumeEpoch)
            assertTrue(shadowOf(host).isStoppedBySelf)
            assertTrue(notes.activeNotifications.isEmpty())
        } finally { controller.destroy() }
    }

    @Test fun downloadFinishesWhileTheActivityIsUnbound() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        var reply: JSONObject? = null
        try {
            host.onBind(Intent())
            host.deliver = { id, data -> if (id == "connect") reply = JSONObject(data) }
            host.request("connect", obj("action" to "connect", "mode" to "bluetooth"))
            until { reply != null }
            val version = checkNotNull(reply).getLong("version")
            host.request("download", obj("action" to "catalogDownload", "version" to version))
            host.deliver = null
            host.onUnbind(Intent())
            val directory = host.filesDir.resolve("player/library-v1")
            until { directory.listFiles()?.any { it.extension == "bin" } == true }

            host.onBind(Intent())
            reply = null
            host.deliver = { id, data -> if (id == "poll") reply = JSONObject(data) }
            host.request("poll", obj("action" to "poll", "foreground" to true))
            until { reply != null }
            val catalog = checkNotNull(reply).getJSONObject("catalog")
            assertEquals("ready", catalog.getString("phase"))
            assertEquals(12, catalog.getInt("tracks"))
            assertEquals(1, host.opens)
        } finally { controller.destroy() }
    }

    @Test @Config(sdk = [37], shadows = [TestMediaSession::class])
    fun phoneArtworkReachesWebViewAndAndroidMediaControlsAfterLibraryDownload() {
        val app = RuntimeEnvironment.getApplication()
        val source = checkNotNull(javaClass.getResourceAsStream("/artwork.jpg")).use { it.readBytes() }
        val saved = ArtworkStore(app).use { store ->
            val tags = obj("albumArtist" to "West Pier", "album" to "Blue Hour")
            val song = obj("track" to obj("audio" to obj("tags" to tags)))
            val key = checkNotNull(ArtworkAlbums(store).decorate(song))
            val image = checkNotNull(store.save(key, source))
            assertTrue(store.choose(key, image.path, true))
            image.path
        }
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        val pages = LocalPages(host, host::cover)
        val notes = host.getSystemService(NotificationManager::class.java)
        var version = -1L
        var synced: JSONObject? = null
        fun request(action: String, vararg fields: Pair<String, Any?>): JSONObject {
            var reply: JSONObject? = null
            host.deliver = { id, data ->
                val update = JSONObject(data)
                if (id == action) reply = update
                if (id == null && update.getJSONObject("catalog").getString("phase") == "ready") synced = update
            }
            host.request(action, obj("action" to action, "version" to version, *fields))
            until { reply != null }
            val result = checkNotNull(reply)
            assertFalse(result.optString("error"), result.has("error"))
            version = result.getLong("version")
            return result
        }
        fun mediaArt() = checkNotNull(TestMediaSession.last.metadataReceived!!
            .getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART))
        try {
            request("connect", "mode" to "bluetooth")
            val started = request("catalogDownload")
            until { synced != null }
            assertTrue(checkNotNull(synced).getLong("sample") > started.getLong("sample"))
            val catalog = checkNotNull(synced).getJSONObject("catalog")
            val queue = JSONArray(listOf(1, 2, 12))
            val track = request("catalogPlay", "token" to catalog.getString("token"),
                "index" to 0, "ids" to queue).getJSONObject("track")
            val path = track.getString("cover")
            val url = Uri.parse(APP_URL.removeSuffix("/index.html") + path)
            val jpeg = pages.resource(url).data.use { it.readBytes() }
            assertEquals(saved, path)
            assertArrayEquals(host.cover(saved), jpeg)
            val first = mediaArt()
            assertTrue(first.width in 1..200)
            assertNotNull(notes.activeNotifications.single().notification.getLargeIcon())
            request("next")
            assertSame(first, mediaArt())
            request("next")
            assertNotSame(first, mediaArt())
            assertEquals(480, mediaArt().width)
            request("disconnect")
            assertEquals(200, pages.resource(url).statusCode)
        } finally { controller.destroy() }
    }

    @Test fun deniedPermissionDoesNotOpenBluetooth() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        val replies = mutableListOf<JSONObject>()
        try {
            host.deliver = { _, data -> replies.add(JSONObject(data)) }
            val connect = obj("action" to "connect", "mode" to "bluetooth")
            host.request("1", connect, "Denied")
            until { replies.size == 1 }
            assertEquals("Denied", replies.last().getString("error"))
            assertEquals(0, host.opens)
            assertTrue(host.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
        } finally { controller.destroy() }
    }

    @Test fun coverRequestsAreRestrictedToPhoneArtworkAndLocalOrigin() {
        val path = "/art/album-123.jpg"
        val bytes = javaClass.getResourceAsStream("/artwork.jpg")!!.use { it.readBytes() }
        val requests = mutableListOf<String>()
        val pages = LocalPages(RuntimeEnvironment.getApplication()) { requested ->
            requests.add(requested)
            bytes.takeIf { requested == path }
        }
        val origin = APP_URL.removeSuffix("/index.html")
        val response = pages.resource(Uri.parse(origin + path))
        assertEquals(200, response.statusCode)
        assertEquals("image/jpeg", response.mimeType)
        response.data.use { assertArrayEquals(bytes, it.readBytes()) }
        for (url in listOf("https://example.com$path", "$origin$path?other", "$origin/art/../0.jpg",
            "$origin/art/%30.jpg", "$origin/covers/10-1-123/0.jpg")) {
            assertEquals(404, pages.resource(Uri.parse(url)).statusCode)
        }
        assertEquals(listOf(path), requests)
        assertEquals(404, pages.resource(Uri.parse("$origin/art/other.jpg")).statusCode)
    }

    @Test fun connectionScreenOffersThemeAndAppLogActionsInSettings() {
        val assets = RuntimeEnvironment.getApplication().assets
        val page = assets.open("index.html").bufferedReader().use { Jsoup.parse(it.readText()) }
        assertEquals("sorting", page.expectFirst("header #openWelcomeSettings").attr("aria-controls"))
        val entries = page.select("#sorting #settingsMenu button[data-offline]")
        assertEquals(listOf("Theme", "App log"), entries.eachText())
        assertEquals("themeSettings", entries[0].attr("aria-controls"))
        assertEquals("appLogSettings", entries[1].attr("aria-controls"))
        val actions = page.select("#settingsDetail > #appLogSettings button")
        assertEquals(listOf("Share", "Clear"), actions.eachText())
        assertEquals(listOf("shareLog", "clearLog"), actions.map { it.id() })
    }

    @Test fun onlyLocalResourcesAreServedAndModulesHaveJavaScriptMimeType() {
        val context = RuntimeEnvironment.getApplication()
        val pages = LocalPages(context)
        val origin = APP_URL.removeSuffix("/index.html")
        val modules = context.assets.list("js")!!.filter { it.endsWith(".js") }.map { "js/$it" }
        assertTrue(modules.containsAll(listOf("js/audio.js", "js/player-sheet.js")))
        for (resource in listOf("index.html", "style.css", "catalog-tools.css", "player.css", "audio.css", "settings.css", "art-gallery.css") + modules) {
            val page = pages.resource(Uri.parse("$origin/$resource"))
            assertEquals(resource, 200, page.statusCode)
            if (resource.endsWith(".js")) assertEquals("text/javascript", page.mimeType)
            if (resource.endsWith(".css")) assertEquals("text/css", page.mimeType)
            page.data.use { assertTrue(it.read() >= 0) }
        }
        for (url in listOf("https://example.com/js/main.js", "file:///index.html", "$origin/js/../index.html",
            "$origin/js/missing.js", "$origin/%2E%2E/style.css")) {
            assertEquals(url, 404, pages.resource(Uri.parse(url)).statusCode)
        }
    }

    @Test @Config(sdk = [37])
    fun shareIntentHandlesColdAndWarmActivityWithoutReplacingTheWebView() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        val album = ArtAlbum("a".repeat(64), "Group", "Album", 2024)
        val sharing = CoverSharing(app)
        val uri = Uri.parse("content://test.browser/cover")
        val image = checkNotNull(javaClass.getResourceAsStream("/artwork.jpg")).use { it.readBytes() }
        fun intent() = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val matches = app.packageManager.queryIntentActivities(intent().setPackage(app.packageName), 0)
        assertTrue(matches.any { it.activityInfo.name == MainActivity::class.java.name })
        for (type in listOf("text/plain", "text/uri-list")) {
            val link = Intent(Intent.ACTION_SEND).setPackage(app.packageName).setType(type)
            assertTrue(app.packageManager.queryIntentActivities(link, 0).any {
                it.activityInfo.name == MainActivity::class.java.name
            })
        }
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, RemoteService::class.java), host.onBind(Intent()))
        val covers = mutableListOf<String>()
        sharing.remember(album)
        shadowOf(app.contentResolver).registerInputStream(uri, image.inputStream())
        val ui = Robolectric.buildActivity(MainActivity::class.java, intent()).setup()
        try {
            val activity = ui.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val page = (root.getChildAt(0) as ViewGroup).getChildAt(0) as WebView
            until { sharing.target() == null && shadowOf(page).lastLoadedUrl == APP_URL }
            val payload = shadowOf(page).lastEvaluatedJavascript.substringAfter("window.remoteArtwork(")
                .substringBeforeLast(')')
            val event = JSONObject(payload)
            assertEquals("cover", event.getString("type"))
            assertTrue(event.getString("value").startsWith("/art/${album.key}-"))
            assertNotNull(host.cover(event.getString("value")))
            host.artDeliver = { data -> if (data.optString("type") == "cover") covers.add(data.getString("key")) }
            sharing.remember(album)
            shadowOf(app.contentResolver).registerInputStream(uri, image.inputStream())
            val clip = Intent(Intent.ACTION_SEND).setType("image/png")
            clip.clipData = ClipData.newRawUri("image", uri)
            ui.newIntent(clip)
            until { covers.isNotEmpty() }
            assertEquals(listOf(album.key), covers)
            assertSame(page, (root.getChildAt(0) as ViewGroup).getChildAt(0))
        } finally {
            ui.pause().stop().destroy()
            controller.destroy()
        }
    }

    @Test @Config(sdk = [37])
    fun shareTextArrivesOnColdLaunchAndInAnExistingActivity() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        host.artwork.command(obj("action" to "settings", "enabled" to false, "wifi" to true))
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, RemoteService::class.java), host.onBind(Intent()))
        val text = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Cover\nhttps://example.com/art")
        val ui = Robolectric.buildActivity(MainActivity::class.java, text).setup()
        try {
            val disabled = app.getString(R.string.art_disabled)
            until { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == disabled }
            ui.newIntent(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Missing"))
            until { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == app.getString(R.string.art_failed) }
            ui.newIntent(text)
            until { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == disabled }
        } finally {
            ui.pause().stop().destroy()
            controller.destroy()
        }
    }

    @Test fun shareAcceptsBrowserLinksAndRejectsPrivateFilesAndUnexpectedPayloads() {
        fun share(uri: String) = Intent(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
        val own = RuntimeEnvironment.getApplication().packageName
        val image = "content://test.browser/image"
        assertEquals(Uri.parse(image), CoverSharing.image(share(image), own))
        assertNull(CoverSharing.image(share("file:///data/local/test"), own))
        val url = Uri.parse("https://images.example.com/cover?id=7&size=1000")
        val text = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Обложка альбома\n$url")
        assertEquals(url, CoverSharing.image(text, own))
        assertEquals(url, CoverSharing.image(share(url.toString()), own))
        assertEquals(Uri.parse(image), CoverSharing.image(share(image).putExtra(Intent.EXTRA_TEXT, url.toString()), own))
        assertEquals(url, CoverSharing.image(Intent(Intent.ACTION_SEND).setType("text/uri-list").apply {
            clipData = ClipData.newRawUri("image", url)
        }, own))
        assertEquals(url, CoverSharing.image(Intent(Intent.ACTION_SEND).setType("text/plain").apply {
            clipData = ClipData.newPlainText("image", "Cover ($url)")
        }, own))
        for (invalid in listOf("a title", "content://test.browser/image", "file:///test", "http://",
                "ftp://example.com/album", "$url\n$url", "https://example.com/" + "a".repeat(17000))) {
            assertNull(CoverSharing.image(text.putExtra(Intent.EXTRA_TEXT, invalid), own))
        }
        assertNull(CoverSharing.image(share("content://$own.logs/log"), own))
        assertNull(CoverSharing.image(share(image).setType("text/plain"), own))
        assertNull(CoverSharing.image(share(image).setAction(Intent.ACTION_SEND_MULTIPLE), own))
        assertNull(CoverSharing.search("other", "Band", "First", 2024))
        assertNull(CoverSharing.search("google", "", "  ", 0))
    }

    @Test fun activityBindsLocalPageAndRoutesKeysOnlyWhileConnected() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        val host = controller.get()
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, RemoteService::class.java), host.onBind(Intent()))
        val ui = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = ui.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val page = (root.getChildAt(0) as ViewGroup).getChildAt(0) as WebView
            val web = shadowOf(page)
            until { web.lastLoadedUrl == APP_URL }
            assertTrue(page.settings.javaScriptEnabled && page.settings.domStorageEnabled)
            assertFalse(page.settings.allowFileAccess || page.settings.allowContentAccess)
            val bridge = web.getJavascriptInterface("Android")
            val methods = bridge.javaClass.declaredMethods.filter { it.isAnnotationPresent(JavascriptInterface::class.java) }
            assertEquals(setOf("post", "artwork", "save", "shareLog", "clearLog", "longPressFeedback",
                "phoneSync", "setPhoneSync", "screenOffKeys", "setScreenOffKeys"),
                methods.map { it.name }.toSet())
            page.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            methods.single { it.name == "longPressFeedback" }.apply { isAccessible = true }.invoke(bridge)
            assertEquals(HapticFeedbackConstants.LONG_PRESS, web.lastHapticFeedbackPerformed())
            val post = methods.single { it.name == "post" }.apply { isAccessible = true }
            post.invoke(bridge, "ui-1", obj("action" to "connect", "mode" to "bluetooth").toString())
            until { web.lastEvaluatedJavascript?.contains("ui-1") == true }
            assertTrue(web.lastEvaluatedJavascript.contains("\"mode\":\"bluetooth\""))
            assertEquals(1, host.opens)
            val up = KeyEvent.KEYCODE_VOLUME_UP
            assertTrue(activity.onKeyDown(up, KeyEvent(KeyEvent.ACTION_DOWN, up)))
            assertTrue(web.lastEvaluatedJavascript.contains("window.remoteVolumeKey()"))
            assertTrue(activity.onKeyUp(up, KeyEvent(KeyEvent.ACTION_UP, up)))
            until { web.lastEvaluatedJavascript?.contains("\"volume\":16") == true }
            ui.pause().stop()
            assertNotNull(host.volumeEpoch)
            ui.restart().start().resume()
            post.invoke(bridge, "ui-2", obj("action" to "poll", "foreground" to true).toString())
            until { web.lastEvaluatedJavascript?.contains("ui-2") == true }
            assertTrue(web.lastEvaluatedJavascript.contains("\"volume\":16"))
            val reply = JSONObject(web.lastEvaluatedJavascript.substringAfter(',').substringBeforeLast(')'))
            post.invoke(bridge, "ui-3", obj("action" to "volume", "volume" to 64,
                "version" to reply.getLong("version")).toString())
            until { web.lastEvaluatedJavascript?.contains("ui-3") == true }
            assertTrue(web.lastEvaluatedJavascript.contains("\"volume\":64"))
            assertTrue(activity.onKeyDown(up, KeyEvent(1000, 1000, KeyEvent.ACTION_DOWN, up, 0)))
            assertTrue(web.lastEvaluatedJavascript.contains("window.remoteVolumeKey()"))
            page.evaluateJavascript("void 0", null)
            assertTrue(activity.onKeyDown(up, KeyEvent(1000, 1200, KeyEvent.ACTION_DOWN, up, 1)))
            assertTrue(web.lastEvaluatedJavascript.contains("window.remoteVolumeKey()"))
            assertTrue(activity.onKeyUp(up, KeyEvent(KeyEvent.ACTION_UP, up)))
        } finally {
            ui.pause().stop().destroy()
            controller.destroy()
        }
    }
}
