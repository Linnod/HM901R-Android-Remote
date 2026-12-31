package io.lite.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal const val ART_LIMIT = 12 * 1024 * 1024

internal fun InputStream.readArtwork(limit: Int = ART_LIMIT): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16384)
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val n = read(buffer)
        if (n < 0) break
        if (n > limit - result.size()) throw IOException("Artwork response too large")
        result.write(buffer, 0, n)
    }
    return result.toByteArray()
}

internal class ArtworkBusy(val waitSeconds: Long) : IOException("Artwork provider busy")
internal class ArtworkMissing : IOException("No artwork for this release")

internal interface ArtworkNetwork {
    fun available(wifiOnly: Boolean): Boolean
    fun fetch(address: String, limit: Int, wifiOnly: Boolean): ByteArray
    fun shared(address: String, wifiOnly: Boolean): SharedCover
}

internal class ArtworkHttp(context: Context) : ArtworkNetwork {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private fun network(wifiOnly: Boolean): Network? {
        val active = connectivity.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(active) ?: return null
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return null
        return active.takeIf { !wifiOnly || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
    }

    override fun available(wifiOnly: Boolean) = network(wifiOnly) != null

    override fun shared(address: String, wifiOnly: Boolean): SharedCover {
        val route = network(wifiOnly) ?: throw IOException("Offline")
        val client = SharedLinks.client(route.socketFactory) { route.getAllByName(it) }
        return SharedLinks { request ->
            if (route != network(wifiOnly)) throw IOException("Network changed")
            client.newCall(request).execute()
        }.resolve(address)
    }

    companion object {
        private val album = Regex("/album/[1-9][0-9]*")
        private val cover = Regex("""/images/cover/[a-f0-9]{32}/[0-9x-]+\.jpg""")

        fun allowed(url: URL): Boolean {
            if (url.protocol != "https" || url.userInfo != null || url.port !in listOf(-1, 443)) return false
            return when (url.host.lowercase()) {
                "musicbrainz.org" -> url.path.startsWith("/ws/2/")
                "api.deezer.com" -> url.path == "/search/album" || album.matches(url.path)
                "cdn-images.dzcdn.net", "e-cdns-images.dzcdn.net" -> cover.matches(url.path)
                "commons.wikimedia.org" -> url.path == "/w/api.php"
                "upload.wikimedia.org" -> url.path.startsWith("/wikipedia/commons/")
                "coverartarchive.org" -> url.path.startsWith("/release/") || url.path.startsWith("/release-group/")
                else -> (url.host == "archive.org" || url.host.endsWith(".archive.org")) &&
                    url.path.contains("/mbid-")
            }
        }
    }

    override fun fetch(address: String, limit: Int, wifiOnly: Boolean): ByteArray {
        // Pin even the redirect chain to this network. Losing Wi-Fi must not move
        // a large image request to cellular in the middle of a download.
        val route = network(wifiOnly) ?: throw IOException("Offline")
        var url = URL(address)
        repeat(6) {
            if (!allowed(url) || route != network(wifiOnly)) throw IOException("Artwork unavailable")
            val connection = route.openConnection(url) as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 6500
                connection.readTimeout = 11000
                connection.setRequestProperty("User-Agent", "HM901R-Remote/${BuildConfig.VERSION_NAME} (Android; ${BuildConfig.APPLICATION_ID}; album artwork)")
                connection.setRequestProperty("Accept", if (limit == ART_LIMIT) "image/*" else "application/json")
                when (connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val target = connection.getHeaderField("Location") ?: throw IOException("Missing location")
                        url = URL(url, target.replaceFirst(Regex("^http://"), "https://"))
                    }
                    404, 410 -> throw ArtworkMissing()
                    408, 429, 500, 502, 503, 504 -> throw ArtworkBusy(
                        connection.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1L, 3600L) ?: 2L
                    )
                    200 -> {
                        if (connection.contentLengthLong > limit) throw IOException("Artwork response too large")
                        return connection.inputStream.use { it.readArtwork(limit) }
                    }
                    else -> throw IOException("Artwork service returned ${connection.responseCode}")
                }
            } finally { connection.disconnect() }
        }
        throw IOException("Too many redirects")
    }
}
