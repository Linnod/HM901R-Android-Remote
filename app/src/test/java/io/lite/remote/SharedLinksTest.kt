package io.lite.remote

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import javax.net.SocketFactory

class SharedLinksTest {
    private val calls = mutableListOf<String>()
    private fun response(request: Request, type: String, data: String, redirect: String? = null): Response {
        calls.add(request.url.toString())
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (redirect == null) 200 else 302).message("OK")
            .apply { if (redirect != null) header("Location", redirect) }
            .body(data.toByteArray().toResponseBody(type.toMediaType())).build()
    }

    @Test fun directAndSearchLinksPreserveSignedQueriesAndDoNotNeedAnExtension() {
        val links = SharedLinks { response(it, "application/octet-stream", "image bytes") }
        val url = "https://cdn.example.org/p?id=42&name=a%2Bb"
        val encoded = "https%3A%2F%2Fcdn.example.org%2Fp%3Fid%3D42%26name%3Da%252Bb"
        for (address in listOf(url, "http://cdn.example.org/p?id=42&name=a%2Bb",
                "https://www.google.com/imgres?imgurl=$encoded&other=1",
                "https://images.google.co.uk/imgres?imgurl=$encoded",
                "https://yandex.ru/images/search?text=album&img_url=$encoded")) {
            calls.clear()
            val image = links.resolve(address)
            assertEquals(listOf(url), calls)
            assertEquals("image bytes", image.bytes.decodeToString())
            assertNull(image.pageHost)
        }
    }

    @Test fun pageMetadataUsesFinalLocationAndDoesNotExecuteEmbeddedContent() {
        val links = SharedLinks {
            when (it.url.encodedPath) {
                "/short" -> response(it, "text/plain", "", "https://store.example.com/a/album")
                "/a/album" -> response(it, "text/html; charset=UTF-8", """
                    <script>document.write('bad')</script>
                    <meta name="twitter:image" content="//other.example.com/preview">
                    <meta content='../photo?size=800&amp;set=1' property='og:image'>
                    <img src='/unused.jpg'>
                """)
                "/photo" -> response(it, "image/jpeg", "image")
                else -> error("Unexpected URL")
            }
        }
        val result = links.resolve("https://example.com/short")
        assertEquals("store.example.com", result.pageHost)
        assertEquals("https://store.example.com/photo?size=800&set=1", calls.last())
        assertEquals("image", result.bytes.decodeToString())
    }

    @Test fun alternativeMetadataAndRedirectedImageWrappers() {
        for (tag in listOf("<meta name='twitter:image:src' content='/front'>",
                "<link rel='image_src' href='/front'>", "<meta property='OG:IMAGE:URL' content='/front'>")) {
            val result = SharedLinks {
                if (it.url.encodedPath == "/front") response(it, "image/webp", "webp")
                else response(it, "text/html", tag)
            }.resolve("https://example.com/album")
            assertEquals("example.com", result.pageHost)
            assertEquals("webp", result.bytes.decodeToString())
        }
        val links = SharedLinks {
            if (it.url.host == "share.google") response(it, "text/html", "",
                "https://www.google.com/imgres?imgurl=https%3A%2F%2Fexample.com%2Fcover")
            else response(it, "image/png", "png")
        }
        assertNull(links.resolve("https://share.google/abc").pageHost)
        assertEquals("https://example.com/cover", calls.last())
    }

    @Test fun rejectsUnsupportedDestinationsAndNonImages() {
        val links = SharedLinks { response(it, "text/plain", "", "http://127.0.0.1/test") }
        for (url in listOf("https://localhost/", "https://home.local", "file:///test", "https://user@site.org/",
                "https://[::1]/", "https://example.com:8080/", "https://127.0.0.1/")) {
            assertThrows(IOException::class.java) { links.resolve(url) }
        }
        assertTrue(calls.isEmpty())
        assertThrows(IOException::class.java) { links.resolve("https://example.com") }
        assertEquals(1, calls.size)
        val client = SharedLinks.client(SocketFactory.getDefault()) { arrayOf(InetAddress.getByName("192.168.0.1")) }
        assertThrows(UnknownHostException::class.java) { client.dns.lookup("example.com") }
        for ((type, data) in listOf("text/html" to "<img src='no-metadata'>",
            "text/html" to "<meta property='og:image' content='/another-page'>",
            "application/json" to "{}", "image/jpeg" to "x".repeat(ART_LIMIT + 1))) {
            assertThrows(IOException::class.java) {
                SharedLinks { response(it, type, data) }.resolve("https://example.com/check")
            }
        }
    }
}
