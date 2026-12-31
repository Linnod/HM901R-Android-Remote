package io.lite.remote

import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

internal val CoverHit.id: String get() = artId(url)

/** Shared lookups let the gallery join an already running background search.
 * Candidate lists are inexpensive. Only selected JPEGs need permanent storage. */
internal class ArtworkSearch(
    private val network: ArtworkNetwork,
    private val store: ArtworkStore,
    private val policy: () -> Boolean?
) {
    private val sources = CoverSources { get(it, 1024 * 1024) }
    private val providers = listOf(sources::music, sources::commons, sources::deezer)
    private val locks = Array(providers.size) { Array(8) { Mutex() } }
    private val downloads = Semaphore(3)
    // Providers must be able to race even when two image IDs hash to the same bucket.
    private val imageLocks = Array(providers.size) { Array(8) { Mutex() } }
    private val retryAt = LongArray(providers.size)
    private val images = LruCache<String, StoredArt>(48)
    private data class Matches(val expires: Long, val items: List<CoverHit>)
    private val results = LruCache<String, Matches>(256)
    private val small = LruCache<String, StoredArt>(96)

    private fun get(url: String, limit: Int): ByteArray =
        network.fetch(url, limit, policy() ?: throw IOException("Disabled"))

    suspend fun find(album: ArtAlbum, refresh: Boolean = false, retryEmpty: (() -> Boolean)? = null,
                     found: suspend (List<CoverHit>?) -> Unit) = coroutineScope {
        for ((index, provider) in providers.withIndex()) launch {
            val name = "${provider.name}\u0000${album.artist}\u0000${album.title}\u0000${album.year}"
            suspend fun lookup(force: Boolean) = locks[index][name.hashCode() and 7].withLock {
                val now = SystemClock.elapsedRealtime()
                val cached = results.get(name)
                if (!force && cached != null && cached.expires > now) return@withLock cached.items
                val items = retry(index) {
                    runInterruptible(Dispatchers.IO) { provider(album.artist, album.title, album.year) }
                } ?: return@withLock null
                if (items.isEmpty()) results.remove(name)
                else results.put(name, Matches(now + 86_400_000, items))
                items
            }
            // Only the open gallery retries a successful but empty response.
            // Don't wait for slow providers or repeat downloads of missing art.
            var matches = lookup(refresh)
            if (matches != null && matches.isEmpty() && retryEmpty?.invoke() == true) {
                delay(800)
                if (retryEmpty()) matches = lookup(false)
            }
            found(matches)
        }
    }

    private suspend fun <T> retry(index: Int? = null, operation: suspend () -> T): T? {
        repeat(2) { attempt ->
            if (policy() == null) return null
            val wait = if (index == null) 0L else retryAt[index] - SystemClock.elapsedRealtime()
            if (wait > 5000) return null
            if (wait > 0) delay(wait)
            try {
                return operation()
            } catch (_: ArtworkMissing) {
                return null
            } catch (e: ArtworkBusy) {
                val backoff = e.waitSeconds * 1000
                if (index != null) retryAt[index] = SystemClock.elapsedRealtime() + backoff
                if (attempt > 0 || backoff > 5000) return null
                if (index == null) delay(backoff)
            } catch (_: IOException) {
                if (attempt > 0) return null
                delay(600)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { return null }
        }
        return null
    }

    private suspend fun <T> attempt(operation: () -> T): T? = try {
        runInterruptible(Dispatchers.IO, operation)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { null }

    suspend fun full(key: String, hit: CoverHit): StoredArt? {
        val id = key + hit.id
        val source = when {
            hit.url.startsWith("https://coverartarchive.org/") -> 0
            hit.url.startsWith("https://upload.wikimedia.org/") -> 1
            else -> 2
        }
        return imageLocks[source][id.hashCode() and 7].withLock {
            val cached = images.get(id)
            if (cached != null && attempt { store.read(cached.path) } != null) return@withLock cached
            retry {
                downloads.withPermit {
                    runInterruptible(Dispatchers.IO) { store.save(key, get(hit.url, ART_LIMIT)) }
                }
            }?.also { images.put(id, it) }
        }
    }

    // Commons supplies the original dimensions as well as a thumbnail. Other
    // providers need the full image to report the usable resolution.
    private suspend fun thumbnail(hit: CoverHit): StoredArt? {
        if (hit.preview == hit.url || minOf(hit.width, hit.height) <= PREVIEW_EDGE) return null
        val thumb = retry {
            downloads.withPermit {
                runInterruptible(Dispatchers.IO) { store.preview(get(hit.preview, ART_LIMIT)) }
            }
        } ?: return null
        if (maxOf(thumb.width, thumb.height) < PREVIEW_EDGE) return null
        val (width, height) = scaledSize(hit.width, hit.height, COVER_EDGE)
        return thumb.copy(width = width, height = height)
    }

    suspend fun preview(key: String, hit: CoverHit): StoredArt? {
        val cached = small.get(hit.url)
        if (cached != null && store.read(cached.path) != null) return cached
        if (images.get(key + hit.id) == null) {
            thumbnail(hit)?.let {
                small.put(hit.url, it)
                return it
            }
        }
        val image = full(key, hit) ?: return null
        return attempt {
            store.read(image.path)?.let { store.preview(it) }?.copy(width = image.width, height = image.height)
        }?.also { small.put(hit.url, it) }
    }
}
