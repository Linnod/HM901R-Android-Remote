package io.lite.remote

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

/** WebView and playback share a single album choice. All coordination is on the
 * main dispatcher, while network, image and database writes use IO workers. */
internal class Artwork(
    context: Context,
    private val emit: (JSONObject) -> Unit,
    private val refreshMedia: () -> Unit,
    private val network: ArtworkNetwork = ArtworkHttp(context)
) : Closeable {
    private val prefs = context.getSharedPreferences("album_art", Context.MODE_PRIVATE)
    private val sharing = CoverSharing(context)
    private var incoming: StoredArt? = null
    private var receiving = false
    private class Preview(val event: JSONObject, val decision: CompletableDeferred<Boolean>)
    private var preview: Preview? = null
    private val resolver = context.contentResolver
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = ArtworkStore(context)
    val albums = ArtworkAlbums(store)
    @Volatile private var enabled = prefs.getBoolean("enabled", true)
    @Volatile private var wifi = prefs.getBoolean("wifi", true)
    private val search = ArtworkSearch(network, store) { wifi.takeIf { enabled } }
    private var current: String? = null
    private var connected = false
    private var visible = emptyList<String>()
    private val background = mutableMapOf<String, Job>()
    private val retry = mutableMapOf<String, Long>()
    private var gallery: Gallery? = null

    // A choice belongs to the album, even if its gallery closes during IO.
    // Reopening the same album can start a newer choice before this one finishes.
    private class Choice(val key: String)
    private val choices = mutableMapOf<String, Choice>()
    private val writes = Mutex()
    private fun beginChoice(key: String) = Choice(key).also { choices[key] = it }

    private class Gallery(val album: ArtAlbum) {
        val key get() = album.key
        val items = linkedMapOf<String, Pair<CoverHit, StoredArt>>()
        var query = album
        var received: StoredArt? = null
        var loading: Job? = null
        var busy = false
        var saving = false
        var message = ""
        var error = ""
    }

    fun read(path: String) = store.read(path)
    fun viewing(key: String) = key == gallery?.key
    fun page(key: String, id: String): String? =
        gallery?.takeIf { it.key == key }?.items?.get(id)?.first?.page

    fun openSearch(data: JSONObject, launch: (Uri) -> Boolean) {
        val view = gallery?.takeIf { it.key == data.optString("key") && !it.saving } ?: return
        val url = CoverSharing.search(data.optString("provider"), data.optString("artist"),
            data.optString("album"), view.album.year) ?: return
        if (launch(url)) sharing.remember(view.album)
    }

    fun playback(key: String?, active: Boolean) {
        if (!active && connected) reset()
        current = key
        connected = active
        schedule()
    }

    private fun stopSearch() {
        val pending = background.values.toList()
        background.clear()
        pending.forEach { it.cancel() }
        gallery?.loading?.cancel()
    }

    private fun reset() {
        connected = false
        current = null
        visible = emptyList()
        stopSearch()
        gallery = null
    }

    private fun schedule() {
        if (!connected || !enabled) return
        val now = SystemClock.elapsedRealtime()
        var online = false
        for (key in listOfNotNull(current, gallery?.key) + visible) {
            if (background.size >= 3 || (background.size >= 2 && key != current)) break
            if (key in background || (retry[key] ?: 0L) > now || store.selected(key) != null) continue
            val album = albums[key]?.takeIf { it.searchable } ?: continue
            if (!online) {
                if (!network.available(wifi)) return
                online = true
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                var unavailable = false
                search.find(album) { hits ->
                    if (hits == null) unavailable = true
                    // Each provider runs independently. The first decoded square
                    // front cover with a reliable tag match wins the atomic write.
                    for (hit in hits.orEmpty().filter { it.automatic }) {
                        if (store.selected(key) != null) break
                        val image = search.full(key, hit)
                        if (image == null) { unavailable = true; continue }
                        if (minOf(image.width, image.height) < 400 ||
                            image.width.toDouble() / image.height !in 0.85..1.18) continue
                        commit(key, image.path, null, hit, image)
                        break
                    }
                }
                retry[key] = SystemClock.elapsedRealtime() + if (unavailable) 180_000 else 600_000
            }
            background[key] = job
            job.invokeOnCompletion {
                scope.launch { if (background.remove(key, job)) schedule() }
            }
            job.start()
        }
    }

    private fun sendPrefs() = emit(obj("type" to "settings", "enabled" to enabled, "wifi" to wifi))

    fun command(data: JSONObject) {
        val key = data.optString("key")
        val view = gallery?.takeIf { it.key == key }
        when (data.optString("action")) {
            "settings" -> {
                if (data.has("enabled") && data.has("wifi")) {
                    enabled = data.optBoolean("enabled", enabled)
                    wifi = data.optBoolean("wifi", wifi)
                    prefs.edit { putBoolean("enabled", enabled); putBoolean("wifi", wifi) }
                    stopSearch()
                    schedule()
                }
                sendPrefs()
                // A cold share can finish before the WebView has registered its callbacks.
                preview?.let { emit(it.event) }
            }
            "confirmShare" -> preview?.let {
                if (data.optString("path") == it.event.getString("path")) {
                    it.decision.complete(data.optBoolean("accept"))
                }
            }
            "visible" -> {
                val keys = data.optJSONArray("keys") ?: return
                visible = (0 until minOf(24, keys.length())).mapNotNull { albums[keys.optString(it)]?.key }.distinct()
                schedule()
            }
            "gallery" -> {
                val album = albums[key] ?: return
                gallery?.loading?.cancel()
                val next = Gallery(album)
                gallery = next
                load(next, album)
            }
            "dismiss" -> if (view != null) {
                sharing.clear(key)
                view.loading?.cancel()
                gallery = null
            }
            "search" -> if (view != null && !view.saving) {
                load(view, view.album.copy(artist = data.optString("artist").trim(),
                    title = data.optString("album").trim(), year = 0), refresh = true)
            }
            "retry" -> if (view != null && !view.busy && !view.saving) load(view, view.query, refresh = true)
            "choose" -> if (view != null && !view.saving) choose(view, data.optString("value"))
        }
    }

    private fun status(): String = when {
        !enabled -> "Enable Download artwork in Settings → Album artwork to search online."
        !network.available(wifi) -> if (wifi) "Connect to Wi-Fi to search for covers." else "Connect to the internet to search for covers."
        else -> ""
    }

    private fun show(view: Gallery) {
        if (gallery !== view) return
        val key = view.key
        val shared = incoming ?: view.received
        val selected = when {
            !store.manual(key) -> "auto"
            store.selected(key) == "vinyl" -> "vinyl"
            shared != null && shared.path == store.selected(key) -> "shared"
            else -> prefs.getString("id-$key", null) ?: "local"
        }
        val items = JSONArray()
        if (shared != null) items.put(obj("id" to "shared", "source" to "Shared image",
            "preview" to shared.path, "width" to shared.width, "height" to shared.height))
        view.items.forEach { (id, pair) ->
            val (hit, image) = pair
            items.put(obj("id" to id, "source" to hit.source, "preview" to image.path, "detail" to hit.detail,
                "page" to hit.page, "width" to image.width, "height" to image.height))
        }
        emit(obj("type" to "gallery", "key" to key, "items" to items, "selected" to selected,
            "message" to view.message, "error" to view.error, "enabled" to enabled,
            "busy" to view.busy, "saving" to view.saving))
    }

    // Preserve the credit, source link and dimensions of a saved cover even offline.
    private fun restore(view: Gallery) {
        val key = view.key
        val path = store.selected(key) ?: return
        val raw = prefs.getString("source-$key", null) ?: return
        val info = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (info.optString("path") != path) return
        if (info.optBoolean("shared")) {
            view.received = StoredArt(path, info.optInt("width"), info.optInt("height"))
            return
        }
        val hit = CoverHit(info.optString("source"), info.optString("url"), "", info.optString("page"),
            info.optString("detail"), false)
        view.items[hit.id] = hit to StoredArt(path, info.optInt("width"), info.optInt("height"))
    }

    private fun load(view: Gallery, album: ArtAlbum, refresh: Boolean = false) {
        view.loading?.cancel()
        view.query = album
        view.items.clear()
        view.error = ""
        restore(view)
        view.message = status().ifEmpty {
            if (!album.searchable) "Enter an artist and album to search." else ""
        }
        view.busy = view.message.isEmpty()
        show(view)
        if (!view.busy) return
        view.loading = scope.launch {
            var unavailable = false
            var broken = false
            val seen = mutableSetOf<String>()
            search.find(album, refresh, retryEmpty = { view.items.isEmpty() }) { hits ->
                if (hits == null) unavailable = true
                coroutineScope {
                    for (hit in hits.orEmpty()) launch {
                        if (hit.id in view.items) return@launch
                        val preview = search.preview(view.key, hit)
                        if (preview == null) { broken = true; return@launch }
                        val fingerprint = withContext(Dispatchers.IO) {
                            store.read(preview.path)?.contentHashCode()?.toString()
                        }
                        if (fingerprint != null && !seen.add(fingerprint)) return@launch
                        view.items.putIfAbsent(hit.id, hit to preview)
                        show(view)
                    }
                }
            }
            view.busy = false
            if (view.items.isEmpty() && incoming == null && view.received == null) view.message = when {
                broken -> "Found releases, but could not load their artwork. Try again later."
                unavailable -> "Some sources are unavailable. Try again later."
                else -> "No covers found. Try a different artist or album."
            }
            show(view)
        }
    }

    // Serialize the check, database write and publication. Slow image reads
    // happen before this lock and never block a more recent selection.
    private suspend fun commit(key: String, value: String, choice: Choice?,
                               hit: CoverHit? = null, image: StoredArt? = null): Boolean = writes.withLock {
        val manual = choice != null
        if (!manual && !enabled) return@withLock false
        if (manual && choices[key] !== choice) return@withLock false
        if (value == "auto" && !store.manual(key) && store.selected(key) != null) return@withLock true
        val keepPrevious = gallery?.key == key && manual
        val success = withContext(Dispatchers.IO) {
            store.choose(key, value, manual, keepPrevious)
        }
        if (!success) return@withLock false
        rememberSource(key, value, hit, image)
        emit(obj("type" to "cover", "key" to key, "value" to value))
        if (key == current) refreshMedia()
        if (!manual) gallery?.takeIf { it.key == key }?.let {
            if (hit != null && hit.id !in it.items) restore(it)
            it.message = ""
            show(it)
        }
        if (value == "auto") {
            retry.remove(key)
            schedule()
        }
        true
    }

    private fun rememberSource(key: String, value: String, hit: CoverHit?, image: StoredArt?) {
        prefs.edit {
            if (image == null) {
                remove("source-$key")
                remove("id-$key")
            } else if (hit == null) {
                remove("id-$key")
                putString("source-$key", obj("shared" to true, "path" to value,
                    "width" to image.width, "height" to image.height).toString())
            } else {
                putString("id-$key", hit.id)
                putString("source-$key", obj("source" to hit.source, "url" to hit.url, "page" to hit.page,
                    "detail" to hit.detail, "width" to image.width, "height" to image.height, "path" to value).toString())
            }
        }
    }

    private fun save(view: Gallery, error: String, operation: suspend (Choice) -> Boolean): Job? {
        if (view.saving) return null
        val choice = beginChoice(view.key)
        view.saving = true
        view.error = ""
        show(view)
        return scope.launch {
            val success = try { operation(choice) } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { false }
            view.saving = false
            if (!choices.remove(view.key, choice)) return@launch
            val open = gallery?.takeIf { it.key == view.key } ?: return@launch
            if (!success) open.error = error
            else if (open !== view) restore(open)
            show(open)
        }
    }

    fun pickerUnavailable(key: String) {
        val view = gallery?.takeIf { it.key == key } ?: return
        view.error = "No photo picker available."
        show(view)
    }

    private fun readPhoto(uri: Uri): ByteArray? {
        if (uri.scheme != "content") return null
        return resolver.openInputStream(uri)?.use { it.readArtwork() }
    }

    enum class ShareResult { SAVED, CANCELLED, FAILED, DISABLED, WIFI, OFFLINE }

    private suspend fun confirmPage(host: String, image: StoredArt, target: CoverSharing.Target?): Boolean {
        val event = obj("type" to "sharePreview", "path" to image.path, "host" to host,
            "album" to target?.title, "width" to image.width, "height" to image.height)
        val pending = Preview(event, CompletableDeferred())
        preview = pending
        return try {
            emit(event)
            pending.decision.await()
        } finally { preview = null }
    }

    private suspend fun importShare(uri: Uri, target: CoverSharing.Target?, choice: Choice?, view: Gallery?): ShareResult {
        val wifiOnly = wifi
        if (uri.scheme != "content") {
            if (!enabled) return ShareResult.DISABLED
            if (!network.available(wifiOnly)) return if (wifiOnly) ShareResult.WIFI else ShareResult.OFFLINE
        }
        val (staged, host) = withContext(Dispatchers.IO) {
            val cover = if (uri.scheme == "content") {
                SharedCover(readPhoto(uri) ?: return@withContext null)
            } else network.shared(uri.toString(), wifiOnly)
            store.receive(cover.bytes)?.let { it to cover.pageHost }
        } ?: return ShareResult.FAILED
        try {
            if (host != null && !confirmPage(host, staged, target)) return ShareResult.CANCELLED
            if (choice != null) {
                val key = choice.key
                val image = store.assign(key, staged) ?: return ShareResult.FAILED
                if (!commit(key, image.path, choice, image = image))
                    return if (choices[key] !== choice) ShareResult.CANCELLED else ShareResult.FAILED
                view?.received = image
                if (view == null || gallery !== view) sharing.clear(key)
            }
            incoming?.let(store::discard)
            incoming = staged.takeIf { target == null }
            return ShareResult.SAVED
        } finally {
            if (incoming !== staged) store.discard(staged)
        }
    }

    fun receiveShare(uri: Uri, complete: (ShareResult, CoverSharing.Target?) -> Unit) {
        // Playback may change while the browser is open or a page awaits confirmation.
        val target = sharing.target()
        val view = gallery?.takeIf { it.key == target?.key }
        if (receiving || view?.saving == true) return complete(ShareResult.FAILED, target)
        receiving = true
        val choice = target?.let { beginChoice(it.key) }
        if (view != null) {
            view.saving = true
            view.error = ""
            show(view)
        }
        scope.launch {
            val result = try {
                importShare(uri, target, choice, view)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { ShareResult.FAILED }
            receiving = false
            if (choice != null) choices.remove(choice.key, choice)
            if (view != null) view.saving = false
            gallery?.let {
                if (result == ShareResult.SAVED && (target == null || it.key == target.key)) {
                    if (target != null && it !== view) restore(it)
                    it.message = ""
                    it.error = ""
                }
                show(it)
            }
            complete(result, target)
        }
    }

    fun importPhoto(key: String, uri: Uri): Job? {
        val view = gallery?.takeIf { it.key == key } ?: return null
        return save(view, "Cannot read this photo. Choose an image up to 12 MB.") { choice ->
            val image = withContext(Dispatchers.IO) {
                readPhoto(uri)?.let { store.save(key, it) }
            }
            image != null && commit(key, image.path, choice)
        }
    }

    private fun choose(view: Gallery, value: String) {
        val key = view.key
        if (value == "shared") {
            save(view, "Could not save this image. Share it again.") { choice ->
                val staged = incoming
                val image = (if (staged != null) store.assign(key, staged) else view.received) ?: return@save false
                if (!commit(key, image.path, choice, image = image)) return@save false
                if (staged != null && incoming === staged) {
                    store.discard(staged)
                    incoming = null
                }
                view.received = image
                true
            }
            return
        }
        if (value in listOf("auto", "vinyl")) {
            save(view, "Could not save your choice.") { choice -> commit(key, value, choice) }
            return
        }
        val (hit, preview) = view.items[value] ?: return show(view)
        save(view, "Could not download this cover. Try a different one.") { choice ->
            val saved = preview.path.startsWith("/art/$key-") && withContext(Dispatchers.IO) {
                store.read(preview.path) != null
            }
            val image = if (saved) preview else search.full(key, hit) ?: return@save false
            if (!commit(key, image.path, choice, hit, image)) return@save false
            // After selection the decoded original takes precedence over provider metadata.
            view.items[value] = hit to preview.copy(width = image.width, height = image.height)
            true
        }
    }

    override fun close() {
        reset()
        scope.cancel()
        scope.coroutineContext.job.invokeOnCompletion { store.close() }
    }
}
