package io.lite.remote

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

internal data class SharedCover(val bytes: ByteArray, val pageHost: String? = null)

/** Only for an explicit Android share. Background searches keep their provider allowlist. */
internal class SharedLinks(private val request: (Request) -> Response) {
    companion object {
        private const val HEAD_LIMIT = 256 * 1024L
        private val google = Regex("""(?:www\.|images\.)?google\.(?:[a-z]{2,3}|com?\.[a-z]{2})""")
        private val yandex = Regex("""(?:www\.|images\.)?yandex\.(?:ru|com|by|kz|uz|com\.tr)""")
        private val imageTags = listOf("og:image:secure_url", "og:image", "og:image:url",
            "twitter:image", "twitter:image:src", "image_src")

        // Filter the actual addresses used to connect, including on every redirect.
        private fun publicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress) return false
            val bytes = address.address
            val first = bytes[0].toInt() and 255
            val second = bytes[1].toInt() and 255
            return if (bytes.size == 16) first in 0x20..0x3f && !(first == 0x20 && second == 2)
            else first in 1..223 && !(first == 100 && second in 64..127) &&
                !(first == 198 && second in 18..19)
        }

        fun client(sockets: SocketFactory, lookup: (String) -> Array<InetAddress>): OkHttpClient =
            OkHttpClient.Builder().socketFactory(sockets).proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        lookup.invoke(hostname).filter(::publicAddress).ifEmpty { throw UnknownHostException() }
                })
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS).build()
    }

    private fun checked(url: HttpUrl?): HttpUrl {
        // IP literals can bypass a client's DNS hook. Only accept public DNS names.
        val host = url?.host.orEmpty().trimEnd('.')
        if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.port != HttpUrl.defaultPort(url.scheme) || '.' !in host || ':' in host ||
            host.all { it.isDigit() || it == '.' } || host.endsWith(".local") ||
            host.endsWith(".localhost") || url.toString().length > 16384) throw IOException("Invalid link")
        return url.newBuilder().scheme("https").port(443).fragment(null).build()
    }

    private fun original(url: HttpUrl): HttpUrl? {
        val embedded = when {
            google.matches(url.host) -> url.queryParameter("imgurl")
            yandex.matches(url.host) -> url.queryParameter("img_url") ?: url.queryParameter("imgurl")
            else -> null
        }
        return embedded?.toHttpUrlOrNull()
    }

    private fun pageImage(page: HttpUrl, response: Response): HttpUrl {
        // Read a bounded prefix. Never load the page in the WebView or execute its scripts.
        val html = response.peekBody(HEAD_LIMIT).string()
        val document = Jsoup.parse(html, page.toString())
        val tags = document.select("meta[content], link[rel][href]")
        for (name in imageTags) {
            for (tag in tags) {
                val key = tag.attr("property").ifEmpty { tag.attr("name") }.ifEmpty { tag.attr("rel") }
                if (!name.equals(key, ignoreCase = true)) continue
                val attr = if (tag.normalName() == "link") "href" else "content"
                if (tag.attr(attr).isBlank()) continue
                tag.absUrl(attr).toHttpUrlOrNull()?.let { return it }
            }
        }
        throw ArtworkMissing()
    }

    fun resolve(address: String): SharedCover {
        var url = checked(address.toHttpUrlOrNull())
        var pageHost: String? = null
        val visited = mutableSetOf<HttpUrl>()
        repeat(7) {
            original(url)?.let { url = checked(it) }
            if (!visited.add(url)) throw IOException("Redirect loop")
            val call = Request.Builder().url(url)
                .header("Accept", "image/*,text/html;q=0.8,application/xhtml+xml;q=0.7,*/*;q=0.1")
                .build()
            request(call).use { response ->
                when (response.code) {
                    301, 302, 303, 307, 308 -> url = checked(response.header("Location")?.let(url::resolve))
                    200 -> {
                        val body = response.body
                        val type = body.contentType()?.let { it.type + "/" + it.subtype }
                        if (type == "text/html" || type == "application/xhtml+xml") {
                            if (pageHost != null) throw ArtworkMissing()
                            pageHost = url.host
                            url = checked(pageImage(url, response))
                        } else {
                            if (type != null && !type.startsWith("image/") && type != "application/octet-stream")
                                throw ArtworkMissing()
                            if (body.contentLength() > ART_LIMIT) throw IOException("Image too large")
                            return SharedCover(body.byteStream().readArtwork(), pageHost)
                        }
                    }
                    else -> throw IOException("Link unavailable")
                }
            }
        }
        throw IOException("Too many redirects")
    }
}
